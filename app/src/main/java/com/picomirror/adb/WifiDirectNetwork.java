package com.picomirror.adb;

import android.content.Context;
import android.net.ConnectivityManager;
import android.net.LinkAddress;
import android.net.LinkProperties;
import android.net.Network;
import android.net.NetworkCapabilities;

import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.List;
import javax.net.SocketFactory;

/**
 * Inspects Android ConnectivityManager networks to detect active TUN/VPN proxies
 * and obtain a physical Wi-Fi SocketFactory (TRANSPORT_WIFI + NET_CAPABILITY_NOT_VPN)
 * so LAN/CGNAT ADB connections can bypass VPN proxies whenever Android allows it.
 */
public final class WifiDirectNetwork {

    public static final class RoutePlan {
        public final SocketFactory primarySocketFactory;
        public final SocketFactory fallbackSocketFactory;
        public final boolean vpnActive;
        public final boolean wifiDirectAvailable;
        public final boolean preferWifiDirect;

        public RoutePlan(
                SocketFactory primarySocketFactory,
                SocketFactory fallbackSocketFactory,
                boolean vpnActive,
                boolean wifiDirectAvailable,
                boolean preferWifiDirect
        ) {
            this.primarySocketFactory = primarySocketFactory != null ? primarySocketFactory : SocketFactory.getDefault();
            this.fallbackSocketFactory = fallbackSocketFactory;
            this.vpnActive = vpnActive;
            this.wifiDirectAvailable = wifiDirectAvailable;
            this.preferWifiDirect = preferWifiDirect;
        }
    }

    private WifiDirectNetwork() {}

    /**
     * Quick check whether a VPN (TUN/VpnService) is currently active on this device.
     */
    @SuppressWarnings("deprecation")
    public static boolean isVpnActive(Context context) {
        if (context != null) {
            try {
                ConnectivityManager cm = (ConnectivityManager) context.getSystemService(Context.CONNECTIVITY_SERVICE);
                if (cm != null) {
                    Network active = cm.getActiveNetwork();
                    if (active != null) {
                        NetworkCapabilities caps = cm.getNetworkCapabilities(active);
                        if (caps != null && caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) {
                            return true;
                        }
                    }
                    Network[] all = cm.getAllNetworks();
                    if (all != null) {
                        for (Network net : all) {
                            NetworkCapabilities caps = cm.getNetworkCapabilities(net);
                            if (caps != null && caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) {
                                return true;
                            }
                        }
                    }
                }
            } catch (Throwable ignored) {
                // Fall back to interface scan below
            }
        }
        return hasActiveTunInterface();
    }

    /**
     * Build a primary + fallback SocketFactory plan for connecting to targetHost.
     *
     * When a VPN is active and targetHost appears to reside on the physical Wi-Fi LAN
     * (RFC 1918 private IP, link-local, or RFC 6598 100.64.0.0/10 matching wlan0's subnet),
     * we try physical Wi-Fi SocketFactory first and fall back to default routing if blocked
     * (or if the phone is actually reachable over a mesh VPN like Tailscale).
     */
    @SuppressWarnings("deprecation")
    public static RoutePlan resolveRoutePlan(Context context, String targetHost) {
        SocketFactory defaultFactory = SocketFactory.getDefault();
        if (context == null) {
            return new RoutePlan(defaultFactory, null, hasActiveTunInterface(), false, false);
        }

        boolean vpnActive = false;
        Network wifiNetwork = null;
        List<Inet4Address> wifiIpv4Addrs = new ArrayList<>();

        try {
            ConnectivityManager cm = (ConnectivityManager) context.getSystemService(Context.CONNECTIVITY_SERVICE);
            if (cm != null) {
                Network active = cm.getActiveNetwork();
                if (active != null) {
                    NetworkCapabilities activeCaps = cm.getNetworkCapabilities(active);
                    if (activeCaps != null && activeCaps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) {
                        vpnActive = true;
                    }
                }

                Network[] networks = cm.getAllNetworks();
                if (networks != null) {
                    for (Network net : networks) {
                        NetworkCapabilities caps = cm.getNetworkCapabilities(net);
                        if (caps == null) continue;

                        if (caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) {
                            vpnActive = true;
                            continue;
                        }

                        if (caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
                                && caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)) {
                            if (wifiNetwork == null) {
                                wifiNetwork = net;
                            }
                            LinkProperties lp = cm.getLinkProperties(net);
                            if (lp != null) {
                                for (LinkAddress la : lp.getLinkAddresses()) {
                                    InetAddress addr = la.getAddress();
                                    if (addr instanceof Inet4Address && !addr.isLoopbackAddress()) {
                                        wifiIpv4Addrs.add((Inet4Address) addr);
                                    }
                                }
                            }
                        }
                    }
                }
            }
        } catch (Throwable ignored) {
            // Fall back safely to default socket factory
        }

        if (!vpnActive) {
            vpnActive = hasActiveTunInterface();
        }

        if (wifiNetwork == null || !vpnActive) {
            return new RoutePlan(defaultFactory, null, vpnActive, wifiNetwork != null, false);
        }

        SocketFactory wifiFactory = wifiNetwork.getSocketFactory();
        boolean preferWifi = isLocalOrSameWifiLan(targetHost, wifiIpv4Addrs);
        if (preferWifi) {
            return new RoutePlan(wifiFactory, defaultFactory, true, true, true);
        } else {
            return new RoutePlan(defaultFactory, wifiFactory, true, true, false);
        }
    }

    static boolean isLocalOrSameWifiLan(String host, List<Inet4Address> wifiAddrs) {
        int[] octets = parseIpv4(host);
        if (octets == null) {
            return false;
        }
        int a = octets[0];
        int b = octets[1];

        // RFC 1918 private LAN & link-local
        if (a == 10) return true;
        if (a == 172 && b >= 16 && b <= 31) return true;
        if (a == 192 && b == 168) return true;
        if (a == 169 && b == 254) return true;

        // RFC 6598 CGNAT (100.64.0.0/10): corporate/campus Wi-Fi (e.g. 100.82.x.x)
        // Prefer physical Wi-Fi ONLY if physical wlan0 itself has a CGNAT address in 100.64.0.0/10
        // so Tailscale users on regular 192.168.x Wi-Fi still route 100.x through Tailscale first.
        if (a == 100 && b >= 64 && b <= 127) {
            if (wifiAddrs != null) {
                for (Inet4Address wifi : wifiAddrs) {
                    byte[] wb = wifi.getAddress();
                    int wa = wb[0] & 0xff;
                    int wb1 = wb[1] & 0xff;
                    if (wa == 100 && wb1 >= 64 && wb1 <= 127) {
                        return true;
                    }
                }
            }
        }
        return false;
    }

    private static int[] parseIpv4(String host) {
        if (host == null) return null;
        String[] parts = host.trim().split("\\.");
        if (parts.length != 4) return null;
        int[] out = new int[4];
        for (int i = 0; i < 4; i++) {
            try {
                int v = Integer.parseInt(parts[i]);
                if (v < 0 || v > 255) return null;
                out[i] = v;
            } catch (NumberFormatException e) {
                return null;
            }
        }
        return out;
    }

    private static boolean hasActiveTunInterface() {
        try {
            Enumeration<NetworkInterface> ifaces = NetworkInterface.getNetworkInterfaces();
            while (ifaces != null && ifaces.hasMoreElements()) {
                NetworkInterface nif = ifaces.nextElement();
                if (!nif.isUp()) continue;
                String name = nif.getName();
                if (name != null && (name.startsWith("tun") || name.startsWith("ppp") || name.startsWith("wg"))) {
                    return true;
                }
            }
        } catch (Throwable ignored) {
        }
        return false;
    }
}
