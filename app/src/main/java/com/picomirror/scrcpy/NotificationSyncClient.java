package com.picomirror.scrcpy;

import com.picomirror.adb.AdbConnection;
import com.picomirror.adb.AdbKeyPair;

import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import javax.net.SocketFactory;

/**
 * Ultra-lightweight no-video companion client over TCP ADB.
 * Polls phone notifications every 4 seconds and emits callbacks only for new
 * notifications and newly detected verification / OTP codes.
 */
public final class NotificationSyncClient {

    private static final long POLL_INTERVAL_MS = 4_000L;
    private static final long INITIAL_OTP_WINDOW_MS = 90_000L;
    private static final int MAX_SEEN_FINGERPRINTS = 512;

    public interface Listener {
        void onConnected(String deviceName);
        void onNotifications(List<NotificationParser.PhoneNotification> newItems);
        void onOtpDetected(NotificationParser.PhoneNotification notif);
        void onDisconnected(String reason);
    }

    private final File keyDir;
    private final AdbKeyPair providedKeyPair;
    private final String host;
    private final int port;
    private final Listener listener;

    private final AtomicBoolean started = new AtomicBoolean(false);
    private final AtomicBoolean stopped = new AtomicBoolean(false);
    private final AtomicBoolean disconnectedNotified = new AtomicBoolean(false);

    private volatile SocketFactory primarySocketFactory;
    private volatile SocketFactory fallbackSocketFactory;
    private volatile boolean vpnActiveHint = false;

    private volatile AdbConnection adbConnection;
    private volatile Thread workerThread;

    public NotificationSyncClient(File keyDir, String host, int port, Listener listener) {
        this(keyDir, null, host, port, listener);
    }

    public NotificationSyncClient(AdbKeyPair keyPair, String host, int port, Listener listener) {
        this(null, keyPair, host, port, listener);
    }

    private NotificationSyncClient(
            File keyDir,
            AdbKeyPair keyPair,
            String host,
            int port,
            Listener listener
    ) {
        if (host == null || host.trim().isEmpty()) {
            throw new IllegalArgumentException("host must not be empty");
        }
        if (keyDir == null && keyPair == null) {
            throw new IllegalArgumentException("Either keyDir or keyPair must be provided");
        }
        this.keyDir = keyDir;
        this.providedKeyPair = keyPair;
        this.host = host.trim();
        this.port = (port >= 1 && port <= 65535) ? port : ScrcpyConfig.DEFAULT_PORT;
        this.listener = listener;
    }

    public void setNetworkRoute(SocketFactory primary, SocketFactory fallback, boolean vpnActiveHint) {
        this.primarySocketFactory = primary;
        this.fallbackSocketFactory = fallback;
        this.vpnActiveHint = vpnActiveHint;
    }

    public void start() {
        if (!started.compareAndSet(false, true) || stopped.get()) {
            return;
        }
        Thread t = new Thread(this::runLoop, "pico-notif-sync");
        t.setDaemon(true);
        this.workerThread = t;
        t.start();
    }

    public void stop() {
        stopInternal("已停止通知监听");
    }

    public boolean isRunning() {
        return started.get() && !stopped.get();
    }

    private void runLoop() {
        String disconnectReason = "连接已断开";
        try {
            AdbKeyPair keyPair = providedKeyPair != null
                    ? providedKeyPair
                    : AdbKeyPair.loadOrCreate(keyDir);

            AdbConnection conn = new AdbConnection(
                    host,
                    port,
                    keyPair,
                    null,
                    primarySocketFactory,
                    fallbackSocketFactory,
                    vpnActiveHint
            );
            conn.setDisconnectListener(err -> {
                String msg = (err != null && err.getMessage() != null && !err.getMessage().isEmpty())
                        ? err.getMessage()
                        : "手机 ADB 连接已中断";
                stopInternal(msg);
            });
            this.adbConnection = conn;

            conn.connect(8_000, 60_000);
            if (stopped.get()) {
                return;
            }

            String deviceName = extractDeviceName(conn.getDeviceBanner(), host);
            if (listener != null && !stopped.get()) {
                listener.onConnected(deviceName);
            }

            LinkedHashSet<String> seenFingerprints = new LinkedHashSet<>();
            boolean firstPoll = true;

            while (!stopped.get() && conn.isConnected()) {
                try {
                    String raw = conn.execShell(NotificationParser.CMD_DUMPSYS_NOTIFICATION, 4_500);
                    if (stopped.get()) {
                        break;
                    }
                    List<NotificationParser.PhoneNotification> parsed =
                            NotificationParser.parseDumpsysNotification(raw);

                    if (firstPoll) {
                        firstPoll = false;
                        long now = System.currentTimeMillis();
                        List<NotificationParser.PhoneNotification> recentOtps = new ArrayList<>();
                        for (NotificationParser.PhoneNotification n : parsed) {
                            rememberFingerprint(seenFingerprints, fingerprint(n));
                            if (!n.otpCode.isEmpty()
                                    && n.postTime > 0L
                                    && Math.abs(now - n.postTime) <= INITIAL_OTP_WINDOW_MS) {
                                recentOtps.add(n);
                            }
                        }
                        if (!recentOtps.isEmpty() && listener != null && !stopped.get()) {
                            listener.onNotifications(recentOtps);
                            for (NotificationParser.PhoneNotification otpNotif : recentOtps) {
                                if (!stopped.get()) {
                                    listener.onOtpDetected(otpNotif);
                                }
                            }
                        }
                    } else {
                        List<NotificationParser.PhoneNotification> newItems = new ArrayList<>();
                        for (NotificationParser.PhoneNotification n : parsed) {
                            String fp = fingerprint(n);
                            if (seenFingerprints.contains(fp)) {
                                continue;
                            }
                            rememberFingerprint(seenFingerprints, fp);
                            newItems.add(n);
                        }
                        if (!newItems.isEmpty() && listener != null && !stopped.get()) {
                            listener.onNotifications(newItems);
                            for (NotificationParser.PhoneNotification n : newItems) {
                                if (!n.otpCode.isEmpty() && !stopped.get()) {
                                    listener.onOtpDetected(n);
                                }
                            }
                        }
                    }
                } catch (IOException e) {
                    if (stopped.get() || !conn.isConnected()) {
                        disconnectReason = e.getMessage() != null ? e.getMessage() : "通知轮询中断";
                        break;
                    }
                }

                if (stopped.get() || !conn.isConnected()) {
                    break;
                }
                try {
                    Thread.sleep(POLL_INTERVAL_MS);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
        } catch (Throwable t) {
            disconnectReason = (t.getMessage() != null && !t.getMessage().isEmpty())
                    ? t.getMessage()
                    : ("连接失败: " + t.getClass().getSimpleName());
        } finally {
            stopInternal(disconnectReason);
        }
    }

    private void stopInternal(String reason) {
        stopped.set(true);
        AdbConnection conn = this.adbConnection;
        this.adbConnection = null;
        if (conn != null) {
            try {
                conn.close();
            } catch (Throwable ignored) {}
        }
        Thread t = this.workerThread;
        if (t != null && t != Thread.currentThread()) {
            t.interrupt();
        }
        if (disconnectedNotified.compareAndSet(false, true) && listener != null) {
            listener.onDisconnected(reason != null ? reason : "已断开连接");
        }
    }

    private static String fingerprint(NotificationParser.PhoneNotification n) {
        return n.key + "|" + n.text;
    }

    private static void rememberFingerprint(LinkedHashSet<String> seen, String fp) {
        seen.add(fp);
        if (seen.size() > MAX_SEEN_FINGERPRINTS) {
            Iterator<String> it = seen.iterator();
            while (seen.size() > MAX_SEEN_FINGERPRINTS && it.hasNext()) {
                it.next();
                it.remove();
            }
        }
    }

    private static String extractDeviceName(String banner, String fallback) {
        if (banner != null && !banner.isEmpty()) {
            String[] keys = { "ro.product.model=", "ro.product.device=", "ro.product.name=" };
            for (String k : keys) {
                int idx = banner.indexOf(k);
                if (idx >= 0) {
                    int start = idx + k.length();
                    int end = banner.indexOf(';', start);
                    String val = (end >= 0 ? banner.substring(start, end) : banner.substring(start)).trim();
                    if (!val.isEmpty()) {
                        return val;
                    }
                }
            }
        }
        return fallback;
    }
}
