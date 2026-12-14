package com.picomirror.adb;

import android.content.Context;
import android.net.nsd.NsdManager;
import android.net.nsd.NsdServiceInfo;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Android NsdManager-based LAN discovery for Android Wireless Debugging services:
 * - _adb-tls-connect._tcp. (type = "connect")
 * - _adb-tls-pairing._tcp. (type = "pairing")
 */
public final class MdnsDiscovery {

    public static final String SERVICE_TYPE_CONNECT = "_adb-tls-connect._tcp.";
    public static final String SERVICE_TYPE_PAIRING = "_adb-tls-pairing._tcp.";

    public interface Listener {
        void onServicesUpdated(List<DiscoveredDevice> devices);
    }

    public static final class DiscoveredDevice {
        public final String name;
        public final String host;
        public final String type; // "connect" or "pairing"
        public final int port;

        public DiscoveredDevice(String name, String host, String type, int port) {
            this.name = name;
            this.host = host;
            this.type = type;
            this.port = port;
        }
    }

    private static final class PendingResolve {
        final NsdServiceInfo serviceInfo;
        final String type;

        PendingResolve(NsdServiceInfo serviceInfo, String type) {
            this.serviceInfo = serviceInfo;
            this.type = type;
        }
    }

    private final NsdManager nsdManager;
    private final Listener listener;
    private final ConcurrentHashMap<String, DiscoveredDevice> devices = new ConcurrentHashMap<>();
    private final ConcurrentLinkedQueue<PendingResolve> resolveQueue = new ConcurrentLinkedQueue<>();
    private final AtomicBoolean resolving = new AtomicBoolean(false);
    private final AtomicBoolean started = new AtomicBoolean(false);

    private NsdManager.DiscoveryListener connectDiscoveryListener;
    private NsdManager.DiscoveryListener pairingDiscoveryListener;

    public MdnsDiscovery(Context context, Listener listener) {
        this.nsdManager = context != null
                ? (NsdManager) context.getApplicationContext().getSystemService(Context.NSD_SERVICE)
                : null;
        this.listener = listener;
    }

    public synchronized void start() {
        if (nsdManager == null || !started.compareAndSet(false, true)) {
            return;
        }
        connectDiscoveryListener = createDiscoveryListener("connect");
        pairingDiscoveryListener = createDiscoveryListener("pairing");

        try {
            nsdManager.discoverServices(SERVICE_TYPE_CONNECT, NsdManager.PROTOCOL_DNS_SD, connectDiscoveryListener);
        } catch (Throwable ignored) {
            connectDiscoveryListener = null;
        }
        try {
            nsdManager.discoverServices(SERVICE_TYPE_PAIRING, NsdManager.PROTOCOL_DNS_SD, pairingDiscoveryListener);
        } catch (Throwable ignored) {
            pairingDiscoveryListener = null;
        }
    }

    public synchronized void stop() {
        if (!started.compareAndSet(true, false)) {
            return;
        }
        resolveQueue.clear();
        resolving.set(false);

        if (nsdManager != null) {
            if (connectDiscoveryListener != null) {
                try {
                    nsdManager.stopServiceDiscovery(connectDiscoveryListener);
                } catch (Throwable ignored) {}
                connectDiscoveryListener = null;
            }
            if (pairingDiscoveryListener != null) {
                try {
                    nsdManager.stopServiceDiscovery(pairingDiscoveryListener);
                } catch (Throwable ignored) {}
                pairingDiscoveryListener = null;
            }
        }
    }

    public synchronized void refresh() {
        stop();
        devices.clear();
        notifyListener();
        start();
    }

    public List<DiscoveredDevice> getDevices() {
        List<DiscoveredDevice> list = new ArrayList<>(devices.values());
        list.sort(Comparator.comparing((DiscoveredDevice d) -> d.type).thenComparing(d -> d.name));
        return Collections.unmodifiableList(list);
    }

    private NsdManager.DiscoveryListener createDiscoveryListener(String type) {
        return new NsdManager.DiscoveryListener() {
            @Override
            public void onStartDiscoveryFailed(String serviceType, int errorCode) {
                // Ignore gracefully if multicast/NSD is restricted
            }

            @Override
            public void onStopDiscoveryFailed(String serviceType, int errorCode) {
            }

            @Override
            public void onDiscoveryStarted(String serviceType) {
            }

            @Override
            public void onDiscoveryStopped(String serviceType) {
            }

            @Override
            public void onServiceFound(NsdServiceInfo serviceInfo) {
                if (!started.get() || serviceInfo == null) return;
                resolveQueue.offer(new PendingResolve(serviceInfo, type));
                drainResolveQueue();
            }

            @Override
            public void onServiceLost(NsdServiceInfo serviceInfo) {
                if (serviceInfo == null) return;
                String key = type + ":" + serviceInfo.getServiceName();
                if (devices.remove(key) != null) {
                    notifyListener();
                }
            }
        };
    }

    @SuppressWarnings("deprecation")
    private void drainResolveQueue() {
        if (!started.get() || nsdManager == null) {
            resolving.set(false);
            return;
        }
        if (!resolving.compareAndSet(false, true)) {
            return;
        }
        PendingResolve next = resolveQueue.poll();
        if (next == null) {
            resolving.set(false);
            return;
        }
        try {
            nsdManager.resolveService(next.serviceInfo, new NsdManager.ResolveListener() {
                @Override
                public void onResolveFailed(NsdServiceInfo serviceInfo, int errorCode) {
                    resolving.set(false);
                    drainResolveQueue();
                }

                @Override
                public void onServiceResolved(NsdServiceInfo resolved) {
                    try {
                        InetAddress addr = resolved.getHost();
                        String host = extractHostAddress(resolved, addr);
                        int port = resolved.getPort();
                        String name = resolved.getServiceName();
                        if (host != null && !host.isEmpty() && port > 0) {
                            String key = next.type + ":" + name;
                            devices.put(key, new DiscoveredDevice(name, host, next.type, port));
                            notifyListener();
                        }
                    } finally {
                        resolving.set(false);
                        drainResolveQueue();
                    }
                }
            });
        } catch (Throwable ignored) {
            resolving.set(false);
            drainResolveQueue();
        }
    }

    private static String extractHostAddress(NsdServiceInfo resolved, InetAddress primary) {
        if (primary instanceof Inet4Address) {
            return primary.getHostAddress();
        }
        if (primary != null && primary.getHostAddress() != null) {
            return primary.getHostAddress();
        }
        return null;
    }

    private void notifyListener() {
        if (listener != null) {
            listener.onServicesUpdated(getDevices());
        }
    }
}
