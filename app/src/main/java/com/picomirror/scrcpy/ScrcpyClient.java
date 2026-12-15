package com.picomirror.scrcpy;

import com.picomirror.adb.AdbConnection;
import com.picomirror.adb.AdbKeyPair;
import com.picomirror.adb.AdbStream;
import com.picomirror.adb.AdbSyncClient;
import com.picomirror.adb.AdbTransport;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import javax.net.SocketFactory;

/**
 * Pure-Java native scrcpy v5.1 client over direct TCP ADB (ZERO android.* imports).
 *
 * Lifecycle:
 * - Connects via {@link AdbConnection} (RSA-2048 auth, zero external adb binary)
 * - Pushes bundled scrcpy-server.jar only if missing or size mismatch ({@link AdbSyncClient})
 * - Launches scrcpy-server 5.1 via ADB shell and connects video/audio/control localabstract streams
 * - Streams video/audio packets, bidirectional clipboard, telemetry, lock/bouncer/pocket detection,
 *   Motorola Android 16 unlock_bouncer workflow, and file push + SCAN_FILE
 */
public class ScrcpyClient {

    public static final String REMOTE_SERVER_PATH = "/data/local/tmp/scrcpy-server.jar";

    private static final byte[] TX_POISON = new byte[0];

    public enum State {
        IDLE,
        CONNECTING,
        AUTHORIZING,
        CONNECTED,
        DISCONNECTED,
        ERROR
    }

    public static final class Telemetry {
        public final int fps;
        public final int bitrateKbps;
        public final int batteryLevel;      // -1 if unknown
        public final boolean charging;
        public final boolean screenPower;
        public final Boolean locked;        // null if unknown
        public final boolean bouncerOpen;
        public final boolean pocketMode;
        public final float patternYPct;     // -1f if unknown, else e.g. 55.6f
        public final float patternSizePct;  // -1f if unknown, else e.g. 80.0f

        public Telemetry(
                int fps,
                int bitrateKbps,
                int batteryLevel,
                boolean charging,
                boolean screenPower,
                Boolean locked,
                boolean bouncerOpen,
                boolean pocketMode,
                float patternYPct,
                float patternSizePct
        ) {
            this.fps = fps;
            this.bitrateKbps = bitrateKbps;
            this.batteryLevel = batteryLevel;
            this.charging = charging;
            this.screenPower = screenPower;
            this.locked = locked;
            this.bouncerOpen = bouncerOpen;
            this.pocketMode = pocketMode;
            this.patternYPct = patternYPct;
            this.patternSizePct = patternSizePct;
        }
    }

    public interface Listener {
        void onStateChanged(State state, String message);
        void onVideoMeta(String deviceName, String codec, int width, int height);
        void onVideoPacket(byte[] data, long ptsUs, boolean isConfig, boolean isKeyFrame);
        void onAudioMeta(String codec, int sampleRate, int channels);
        void onAudioPacket(byte[] data, long ptsUs, boolean isConfig);
        void onClipboard(String text);
        void onTelemetry(Telemetry telemetry);
        void onError(String message, boolean fatal);
    }

    public interface InputSink {
        void sendTouch(
                int action,
                long pointerId,
                int x,
                int y,
                int width,
                int height,
                float pressure,
                int actionButton,
                int buttons
        );

        void sendScroll(int x, int y, int width, int height, float hScroll, float vScroll, int buttons);

        void sendKey(int action, int keycode, int repeat, int metaState);

        void sendAction(String name);
    }

    public interface FilePushCallback {
        void onProgress(long sentBytes, long totalBytes);
        void onComplete(String remotePath, long size);
        void onError(String message);
    }

    private final File keyDir;
    private final AdbKeyPair providedKeyPair;
    private final InputStream serverJarStream;
    private final int serverJarSize;
    private final ScrcpyConfig config;
    private final Listener listener;

    private final AtomicBoolean started = new AtomicBoolean(false);
    private final AtomicBoolean stopped = new AtomicBoolean(false);
    private final AtomicBoolean serverShellExited = new AtomicBoolean(false);
    private final AtomicBoolean lockPolling = new AtomicBoolean(false);
    private final AtomicBoolean patternDetecting = new AtomicBoolean(false);

    private final AtomicLong clipboardSeq = new AtomicLong(1L);
    private final AtomicLong frameCounter = new AtomicLong(0L);
    private final AtomicLong byteCounter = new AtomicLong(0L);
    private final LinkedBlockingQueue<byte[]> controlTxQueue = new LinkedBlockingQueue<>();

    private final Deque<String> serverLogs = new ArrayDeque<>();

    private volatile State state = State.IDLE;
    private volatile String deviceName = "";
    private volatile int videoWidth = 0;
    private volatile int videoHeight = 0;
    private volatile String activeVideoCodec;
    private volatile boolean screenPower = true;
    private volatile int batteryLevel = -1;
    private volatile boolean charging = false;
    private volatile Boolean locked = null;
    private volatile boolean bouncerOpen = false;
    private volatile boolean pocketMode = false;
    private volatile float patternYPct = -1f;
    private volatile float patternSizePct = -1f;
    private volatile int lastFps = 0;
    private volatile int lastBitrateKbps = 0;
    private volatile long lastStatsTs = 0L;

    private volatile AdbConnection adbConnection;
    private volatile AdbStream shellStream;
    private volatile AdbStream videoStream;
    private volatile AdbStream audioStream;
    private volatile AdbStream controlStream;

    private volatile SocketFactory primarySocketFactory;
    private volatile SocketFactory fallbackSocketFactory;
    private volatile boolean vpnActiveHint = false;
    private volatile AdbTransport customTransport;

    private ScheduledExecutorService scheduler;
    private ExecutorService filePushExecutor;

    public ScrcpyClient(
            File keyDir,
            InputStream serverJarStream,
            int serverJarSize,
            ScrcpyConfig config,
            Listener listener
    ) {
        this(keyDir, null, serverJarStream, serverJarSize, config, listener);
    }

    public ScrcpyClient(
            AdbKeyPair keyPair,
            InputStream serverJarStream,
            int serverJarSize,
            ScrcpyConfig config,
            Listener listener
    ) {
        this(null, keyPair, serverJarStream, serverJarSize, config, listener);
    }

    private ScrcpyClient(
            File keyDir,
            AdbKeyPair keyPair,
            InputStream serverJarStream,
            int serverJarSize,
            ScrcpyConfig config,
            Listener listener
    ) {
        if (config == null) {
            throw new IllegalArgumentException("ScrcpyConfig must not be null");
        }
        if (keyDir == null && keyPair == null) {
            throw new IllegalArgumentException("Either keyDir or keyPair must be provided");
        }
        this.keyDir = keyDir;
        this.providedKeyPair = keyPair;
        this.serverJarStream = serverJarStream;
        this.serverJarSize = serverJarSize;
        this.config = config;
        this.listener = listener;
        this.activeVideoCodec = config.videoCodec;
    }

    public State getState() {
        return state;
    }

    public int getVideoWidth() {
        return videoWidth;
    }

    public int getVideoHeight() {
        return videoHeight;
    }

    public String getDeviceName() {
        return deviceName;
    }

    public ScrcpyConfig getConfig() {
        return config;
    }

    /**
     * Configure optional primary/fallback SocketFactory (e.g., physical Wi-Fi direct bypass when VPN is active).
     */
    public void setNetworkRoute(SocketFactory primary, SocketFactory fallback, boolean vpnActiveHint) {
        this.primarySocketFactory = primary;
        this.fallbackSocketFactory = fallback;
        this.vpnActiveHint = vpnActiveHint;
    }

    /**
     * Configure a custom ADB transport (e.g. USB-C direct transport) instead of TCP sockets.
     */
    public void setCustomTransport(AdbTransport transport) {
        this.customTransport = transport;
    }

    public void start() {
        if (!started.compareAndSet(false, true) || stopped.get()) {
            return;
        }
        Thread connectThread = new Thread(this::runConnectAndStart, "scrcpy-connect");
        connectThread.setDaemon(true);
        connectThread.start();
    }

    public String buildServerCommand(String scid) {
        StringBuilder sb = new StringBuilder();
        sb.append("CLASSPATH=").append(REMOTE_SERVER_PATH)
                .append(" app_process / com.genymobile.scrcpy.Server ")
                .append(ScrcpyProtocol.SCRCPY_VERSION)
                .append(" scid=").append(scid)
                .append(" log_level=info")
                .append(" tunnel_forward=true");

        boolean isCamera = "camera".equalsIgnoreCase(config.videoSource);
        boolean hasExplicitVirtualSize = !isCamera
                && config.newDisplay != null
                && config.newDisplay.contains("x");

        if (config.bitRate > 0) {
            sb.append(" video_bit_rate=").append(config.bitRate);
        }
        if (config.maxSize > 0 && !hasExplicitVirtualSize) {
            sb.append(" max_size=").append(config.maxSize);
        }
        if (config.maxFps > 0) {
            sb.append(" max_fps=").append(config.maxFps);
        }
        if (config.videoCodec != null && !"h264".equalsIgnoreCase(config.videoCodec)) {
            sb.append(" video_codec=").append(config.videoCodec);
        }
        if (!config.audioEnabled) {
            sb.append(" audio=false");
        } else {
            if (config.audioCodec != null && !"opus".equalsIgnoreCase(config.audioCodec)) {
                sb.append(" audio_codec=").append(config.audioCodec);
            }
            if ("mic".equalsIgnoreCase(config.audioSource) || "playback".equalsIgnoreCase(config.audioSource)) {
                sb.append(" audio_source=").append(config.audioSource.toLowerCase(Locale.US));
            }
        }
        if (isCamera) {
            sb.append(" video_source=camera");
            sb.append(" camera_facing=").append(config.cameraFacing);
            if (config.cameraSize != null && !config.cameraSize.isEmpty()) {
                sb.append(" camera_size=").append(config.cameraSize);
            }
        } else {
            if (config.newDisplay != null && !config.newDisplay.isEmpty()) {
                sb.append(" new_display=").append(config.newDisplay);
                sb.append(" vd_destroy_content=").append(config.vdDestroyContent);
            }
            if (config.stayAwake) {
                sb.append(" stay_awake=true");
            }
        }
        return sb.toString();
    }

    private void runConnectAndStart() {
        try {
            AdbTransport transport = this.customTransport;
            String displayTarget = (transport != null && transport.getDisplayTarget() != null
                    && !transport.getDisplayTarget().trim().isEmpty())
                    ? transport.getDisplayTarget().trim()
                    : (config.host + ":" + config.port);
            updateState(State.CONNECTING, "正在连接 " + displayTarget + "...");

            AdbKeyPair keyPair = (providedKeyPair != null)
                    ? providedKeyPair
                    : AdbKeyPair.loadOrCreate(keyDir);

            AdbConnection.AuthListener authCb = () -> {
                if (!stopped.get()) {
                    String authMsg = (transport != null)
                            ? "请在手机屏幕上点击「允许 USB 调试」"
                            : "请在手机屏幕上点击「允许无线调试」";
                    updateState(State.AUTHORIZING, authMsg);
                }
            };

            AdbConnection conn = (transport != null)
                    ? new AdbConnection(transport, keyPair, authCb)
                    : new AdbConnection(
                            config.host,
                            config.port,
                            keyPair,
                            authCb,
                            primarySocketFactory,
                            fallbackSocketFactory,
                            vpnActiveHint
                    );
            conn.setDisconnectListener(err -> {
                if (!stopped.get()) {
                    String msg = formatDisconnectError(err);
                    emitError(msg, true);
                    stopInternal(true, msg);
                }
            });
            this.adbConnection = conn;

            conn.connect(8_000, 60_000);
            if (stopped.get()) return;

            updateState(State.CONNECTING, "正在准备手机端投屏组件...");
            if (serverJarStream != null) {
                try (InputStream jarIn = serverJarStream) {
                    AdbSyncClient.pushIfNeeded(
                            conn,
                            jarIn,
                            serverJarSize,
                            REMOTE_SERVER_PATH,
                            AdbSyncClient.DEFAULT_FILE_MODE,
                            null
                    );
                }
            }
            if (stopped.get()) return;

            String scid = String.format("%08x", new SecureRandom().nextInt() & 0x7fffffff);
            String socketName = "scrcpy_" + scid;
            String serverCmd = buildServerCommand(scid);

            updateState(State.CONNECTING, "正在启动 scrcpy 5.1 服务...");
            AdbStream procStream = conn.open("shell:" + serverCmd, 8_000);
            this.shellStream = procStream;

            Thread logThread = new Thread(() -> drainServerShellLogs(procStream), "scrcpy-server-log");
            logThread.setDaemon(true);
            logThread.start();

            // 1. Connect video stream with retry + 1 dummy byte handshake
            AdbStream vStream = openFirstStreamWithDummyByte(conn, "localabstract:" + socketName);
            if (stopped.get()) {
                vStream.close();
                return;
            }
            this.videoStream = vStream;

            // 2. Connect audio stream (if enabled) — no dummy byte
            AdbStream aStream = null;
            if (config.audioEnabled) {
                aStream = conn.open("localabstract:" + socketName, 6_000);
                this.audioStream = aStream;
            }

            // 3. Connect control stream — no dummy byte
            AdbStream cStream = conn.open("localabstract:" + socketName, 6_000);
            this.controlStream = cStream;

            // 4. Read 64-byte UTF-8 null-padded device name from video stream
            byte[] nameBuf = new byte[ScrcpyProtocol.DEVICE_NAME_FIELD_LENGTH];
            vStream.readFully(nameBuf, 0, nameBuf.length);
            String parsedName = ScrcpyProtocol.parseDeviceName(nameBuf);
            this.deviceName = parsedName.isEmpty() ? displayTarget : parsedName;

            if (stopped.get()) return;

            // Start control writer thread before sending initial messages
            startThread(() -> controlWriteLoop(cStream), "scrcpy-control-tx");
            startThread(() -> controlReadLoop(cStream), "scrcpy-control-rx");

            updateState(State.CONNECTED, "已连接到 " + this.deviceName);

            if (config.launchApp != null && !config.launchApp.trim().isEmpty()) {
                enqueueControl(ScrcpyProtocol.serializeStartApp(config.launchApp.trim()));
            }

            if (!config.audioEnabled) {
                emitAudioMeta("disabled", 48000, 2);
            } else if (aStream != null) {
                AdbStream finalAudioStream = aStream;
                startThread(() -> audioReadLoop(finalAudioStream), "scrcpy-audio");
            }

            boolean isCamera = "camera".equalsIgnoreCase(config.videoSource);
            if (config.turnScreenOff && !isCamera) {
                this.screenPower = false;
                enqueueControl(ScrcpyProtocol.serializeSetDisplayPower(false));
            }

            startTelemetryLoops();

            // Video stream runs on dedicated high-priority reader thread
            startThread(() -> videoReadLoop(vStream), "scrcpy-video");

        } catch (Throwable t) {
            if (!stopped.get()) {
                String msg = formatConnectError(t);
                emitError(msg, true);
                stopInternal(true, msg);
            }
        }
    }

    private AdbStream openFirstStreamWithDummyByte(AdbConnection conn, String destination) throws IOException {
        int maxAttempts = 80;
        for (int attempt = 1; attempt <= maxAttempts; attempt++) {
            if (stopped.get()) {
                throw new IOException("会话已取消");
            }
            if (serverShellExited.get()) {
                String tail = getServerLogTail();
                throw new IOException(tail.isEmpty() ? "scrcpy-server 在握手前退出" : tail);
            }

            AdbStream candidate = null;
            try {
                candidate = conn.open(destination, 2_000);
                int dummy = candidate.readByteWithTimeout(2_000);
                if (dummy >= 0) {
                    return candidate;
                }
                candidate.close();
            } catch (IOException ignored) {
                if (candidate != null) {
                    candidate.close();
                }
            }

            if (attempt < maxAttempts && !stopped.get() && !serverShellExited.get()) {
                sleepQuietly(100);
            }
        }
        String tail = getServerLogTail();
        throw new IOException(tail.isEmpty()
                ? "连接手机 scrcpy-server 超时，请确认手机允许调试并保持网络畅通"
                : "连接手机 scrcpy-server 超时: " + tail);
    }

    private void drainServerShellLogs(AdbStream stream) {
        try (BufferedReader br = new BufferedReader(
                new InputStreamReader(stream.getInputStream(), StandardCharsets.UTF_8))) {
            String line;
            while ((line = br.readLine()) != null) {
                String trimmed = line.trim();
                if (!trimmed.isEmpty()) {
                    synchronized (serverLogs) {
                        serverLogs.addLast(trimmed);
                        while (serverLogs.size() > 30) {
                            serverLogs.removeFirst();
                        }
                    }
                }
            }
        } catch (IOException ignored) {
            // Stream closed on shutdown
        } finally {
            serverShellExited.set(true);
        }
    }

    private String getServerLogTail() {
        synchronized (serverLogs) {
            StringBuilder sb = new StringBuilder();
            int skip = Math.max(0, serverLogs.size() - 6);
            int idx = 0;
            for (String s : serverLogs) {
                if (idx++ >= skip) {
                    if (sb.length() > 0) sb.append('\n');
                    sb.append(s);
                }
            }
            return sb.toString();
        }
    }

    private void videoReadLoop(AdbStream stream) {
        try {
            InputStream in = stream.getInputStream();
            int codecId = ScrcpyProtocol.readCodecId(in);
            if (codecId == ScrcpyProtocol.CODEC_ID_DISABLED) {
                emitError("设备端禁用了视频流", true);
                stopInternal(true, "设备端禁用了视频流");
                return;
            }
            if (codecId == ScrcpyProtocol.CODEC_ID_ERROR) {
                emitError("设备端视频编码器初始化失败", true);
                stopInternal(true, "设备端视频编码器初始化失败");
                return;
            }
            String codecName = ScrcpyProtocol.codecIdToName(codecId);
            if (codecName == null) {
                String msg = String.format("不支持的视频编码格式: 0x%08x", codecId);
                emitError(msg, true);
                stopInternal(true, msg);
                return;
            }
            this.activeVideoCodec = codecName;

            while (!stopped.get()) {
                ScrcpyProtocol.VideoEvent ev = ScrcpyProtocol.readVideoEvent(in);
                if (ev == null) {
                    break;
                }
                if (ev.isSessionMeta) {
                    this.videoWidth = ev.width;
                    this.videoHeight = ev.height;
                    if (listener != null) {
                        listener.onVideoMeta(this.deviceName, codecName, ev.width, ev.height);
                    }
                } else {
                    if (!ev.isConfig) {
                        frameCounter.incrementAndGet();
                    }
                    byteCounter.addAndGet(ev.data.length);
                    if (listener != null) {
                        listener.onVideoPacket(ev.data, ev.ptsUs, ev.isConfig, ev.isKeyFrame);
                    }
                }
            }
        } catch (IOException e) {
            if (!stopped.get()) {
                String msg = "视频流已断开: " + e.getMessage();
                emitError(msg, true);
                stopInternal(true, msg);
                return;
            }
        }
        if (!stopped.get()) {
            stop();
        }
    }

    private void audioReadLoop(AdbStream stream) {
        try {
            InputStream in = stream.getInputStream();
            int codecId = ScrcpyProtocol.readCodecId(in);
            if (codecId == ScrcpyProtocol.CODEC_ID_DISABLED || codecId == ScrcpyProtocol.CODEC_ID_ERROR) {
                emitAudioMeta("disabled", 48000, 2);
                stream.close();
                return;
            }
            String codecName = ScrcpyProtocol.codecIdToName(codecId);
            if (codecName == null) {
                emitAudioMeta("disabled", 48000, 2);
                stream.close();
                return;
            }
            emitAudioMeta(codecName, 48000, 2);

            while (!stopped.get()) {
                ScrcpyProtocol.AudioPacket pkt = ScrcpyProtocol.readAudioPacket(in);
                if (pkt == null) {
                    break;
                }
                byteCounter.addAndGet(pkt.data.length);
                if (listener != null) {
                    listener.onAudioPacket(pkt.data, pkt.ptsUs, pkt.isConfig);
                }
            }
        } catch (IOException ignored) {
            // Audio stream errors degrade cleanly to video-only
            if (!stopped.get()) {
                emitAudioMeta("disabled", 48000, 2);
            }
        } finally {
            stream.close();
        }
    }

    private void controlReadLoop(AdbStream stream) {
        try {
            InputStream in = stream.getInputStream();
            while (!stopped.get()) {
                ScrcpyProtocol.DeviceMessage msg = ScrcpyProtocol.readDeviceMessage(in);
                if (msg == null) {
                    break;
                }
                if (msg.type == ScrcpyProtocol.DEVICE_MSG_TYPE_CLIPBOARD && listener != null) {
                    listener.onClipboard(msg.clipboardText);
                }
            }
        } catch (IOException ignored) {
            // Non-fatal or shutdown
        }
    }

    private void controlWriteLoop(AdbStream stream) {
        try {
            while (!stopped.get()) {
                byte[] msg = controlTxQueue.take();
                if (msg == TX_POISON || stopped.get()) {
                    break;
                }
                if (msg.length > 0) {
                    stream.write(msg);
                }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (IOException ignored) {
            // Connection closing
        }
    }

    private void enqueueControl(byte[] packet) {
        if (stopped.get() || packet == null || packet.length == 0 || controlStream == null) {
            return;
        }
        controlTxQueue.offer(packet);
    }

    private void startTelemetryLoops() {
        lastStatsTs = System.currentTimeMillis();
        frameCounter.set(0L);
        byteCounter.set(0L);

        scheduler = Executors.newScheduledThreadPool(2, r -> {
            Thread t = new Thread(r, "scrcpy-telemetry");
            t.setDaemon(true);
            return t;
        });

        // Periodic FPS + bitrate telemetry every 2s
        scheduler.scheduleAtFixedRate(() -> {
            if (stopped.get()) return;
            long now = System.currentTimeMillis();
            double elapsedSec = Math.max(0.1, (now - lastStatsTs) / 1000.0);
            long frames = frameCounter.getAndSet(0L);
            long bytes = byteCounter.getAndSet(0L);
            lastStatsTs = now;
            lastFps = (int) Math.round(frames / elapsedSec);
            lastBitrateKbps = (int) Math.round((bytes * 8.0) / 1000.0 / elapsedSec);
            emitTelemetry();
        }, 2000, 2000, TimeUnit.MILLISECONDS);

        // Battery poll every 15s (initial immediate run)
        scheduler.scheduleAtFixedRate(this::pollBatteryOnce, 100, 15000, TimeUnit.MILLISECONDS);

        // Lock / bouncer / pocket-mode poll every 2.5s (non-overlapping; skipped in camera mode)
        if (!"camera".equalsIgnoreCase(config.videoSource)) {
            scheduler.scheduleAtFixedRate(this::pollLockStateOnce, 250, 2500, TimeUnit.MILLISECONDS);
        }
    }

    private void pollBatteryOnce() {
        if (stopped.get()) return;
        AdbConnection conn = this.adbConnection;
        if (conn == null || !conn.isConnected()) return;
        try {
            String out = conn.execShell(DeviceStateParser.CMD_BATTERY, 3500);
            if (stopped.get()) return;
            DeviceStateParser.BatteryState bs = DeviceStateParser.parseBattery(out);
            boolean changed = (bs.level >= 0 && bs.level != this.batteryLevel) || (bs.charging != this.charging);
            if (bs.level >= 0) {
                this.batteryLevel = bs.level;
            }
            this.charging = bs.charging;
            if (changed) {
                emitTelemetry();
            }
        } catch (IOException ignored) {
            // Transient poll error
        }
    }

    private void pollLockStateOnce() {
        if (stopped.get() || !lockPolling.compareAndSet(false, true)) {
            return;
        }
        try {
            AdbConnection conn = this.adbConnection;
            if (conn == null || !conn.isConnected()) return;
            String out = conn.execShell(DeviceStateParser.CMD_LOCK_STATE, 2400);
            if (stopped.get()) return;

            DeviceStateParser.LockState ls = DeviceStateParser.parseLockState(out);
            if (ls.locked == null) return;

            boolean changed = !ls.locked.equals(this.locked)
                    || ls.bouncerOpen != this.bouncerOpen
                    || ls.pocketMode != this.pocketMode;
            this.locked = ls.locked;
            this.bouncerOpen = ls.bouncerOpen;
            this.pocketMode = ls.pocketMode;

            if (changed) {
                emitTelemetry();
            }
            if (Boolean.TRUE.equals(ls.locked) && ls.bouncerOpen && this.patternYPct < 0f) {
                detectPatternBoundsAsync();
            }
        } catch (IOException ignored) {
            // Transient poll error
        } finally {
            lockPolling.set(false);
        }
    }

    private void scheduleLockRepoll(long delayMs) {
        ScheduledExecutorService exec = this.scheduler;
        if (exec == null || exec.isShutdown() || stopped.get()) return;
        exec.schedule(this::pollLockStateOnce, delayMs, TimeUnit.MILLISECONDS);
    }

    private void detectPatternBoundsAsync() {
        if (stopped.get() || this.patternYPct >= 0f || !patternDetecting.compareAndSet(false, true)) {
            return;
        }
        ScheduledExecutorService exec = this.scheduler;
        if (exec == null || exec.isShutdown()) {
            patternDetecting.set(false);
            return;
        }
        exec.execute(() -> {
            try {
                AdbConnection conn = this.adbConnection;
                if (conn == null || !conn.isConnected() || stopped.get()) return;
                String out = conn.execShell(DeviceStateParser.CMD_PATTERN_BOUNDS, 3500);
                if (stopped.get()) return;
                DeviceStateParser.PatternBounds bounds = DeviceStateParser.parsePatternBounds(out);
                if (bounds != null) {
                    this.patternYPct = bounds.yPct;
                    this.patternSizePct = bounds.sizePct;
                    emitTelemetry();
                }
            } catch (IOException ignored) {
                // Best effort only
            } finally {
                patternDetecting.set(false);
            }
        });
    }

    private void emitTelemetry() {
        if (listener == null || stopped.get()) return;
        listener.onTelemetry(new Telemetry(
                lastFps,
                lastBitrateKbps,
                batteryLevel,
                charging,
                screenPower,
                locked,
                bouncerOpen,
                pocketMode,
                patternYPct,
                patternSizePct
        ));
    }

    // =========================================================================
    // Public Input & Control API (safe to call from any thread incl. UI thread)
    // =========================================================================

    public void sendTouch(
            int action,
            long pointerId,
            int x,
            int y,
            int width,
            int height,
            float pressure,
            int actionButton,
            int buttons
    ) {
        int w = width > 0 ? width : this.videoWidth;
        int h = height > 0 ? height : this.videoHeight;
        enqueueControl(ScrcpyProtocol.serializeInjectTouchEvent(
                action, pointerId, x, y, w, h, pressure, actionButton, buttons
        ));
    }

    public void sendScroll(int x, int y, int width, int height, float hScroll, float vScroll, int buttons) {
        int w = width > 0 ? width : this.videoWidth;
        int h = height > 0 ? height : this.videoHeight;
        enqueueControl(ScrcpyProtocol.serializeInjectScrollEvent(x, y, w, h, hScroll, vScroll, buttons));
    }

    public void sendKey(int action, int keycode, int repeat, int metaState) {
        enqueueControl(ScrcpyProtocol.serializeInjectKeycode(action, keycode, repeat, metaState));
    }

    public void sendText(String text) {
        if (text == null || text.isEmpty()) return;
        if (ScrcpyProtocol.isDirectInjectableAscii(text)) {
            enqueueControl(ScrcpyProtocol.serializeInjectText(text));
        } else {
            long seq = clipboardSeq.getAndIncrement();
            enqueueControl(ScrcpyProtocol.serializeSetClipboard(seq, text, true));
        }
    }

    public void sendClipboard(String text, boolean paste) {
        long seq = clipboardSeq.getAndIncrement();
        enqueueControl(ScrcpyProtocol.serializeSetClipboard(seq, text == null ? "" : text, paste));
    }

    public void startApp(String packageName) {
        if (packageName == null || packageName.trim().isEmpty() || stopped.get()) {
            return;
        }
        enqueueControl(ScrcpyProtocol.serializeStartApp(packageName.trim()));
    }

    public void sendUhidCreate(int id, int vendorId, int productId, String name, byte[] reportDesc) {
        if (stopped.get()) {
            return;
        }
        enqueueControl(ScrcpyProtocol.serializeUhidCreate(id, vendorId, productId, name, reportDesc));
    }

    public void sendUhidInput(int id, byte[] data) {
        if (stopped.get() || data == null) {
            return;
        }
        enqueueControl(ScrcpyProtocol.serializeUhidInput(id, data));
    }

    public void sendUhidDestroy(int id) {
        if (stopped.get()) {
            return;
        }
        enqueueControl(ScrcpyProtocol.serializeUhidDestroy(id));
    }

    public void setCameraTorch(boolean on) {
        if (stopped.get()) {
            return;
        }
        enqueueControl(ScrcpyProtocol.serializeCameraSetTorch(on));
    }

    public void cameraZoomIn() {
        if (stopped.get()) {
            return;
        }
        enqueueControl(ScrcpyProtocol.serializeCameraZoomIn());
    }

    public void cameraZoomOut() {
        if (stopped.get()) {
            return;
        }
        enqueueControl(ScrcpyProtocol.serializeCameraZoomOut());
    }

    // =========================================================================
    // Public ADB Utility API (blocking I/O — call from background thread)
    // =========================================================================

    private AdbConnection requireConnectedAdb() throws IOException {
        AdbConnection conn = this.adbConnection;
        if (stopped.get() || conn == null || !conn.isConnected()) {
            throw new IOException("设备未连接");
        }
        return conn;
    }

    public List<RemoteAppInfo> listInstalledApps() throws IOException {
        AdbConnection conn = requireConnectedAdb();
        String out = conn.execShell("pm list packages -3 2>/dev/null", 8_000);
        return RemoteAppInfo.parsePackageList(out);
    }

    public List<AdbSyncClient.RemoteFile> listRemoteFiles(String remoteDir) throws IOException {
        AdbConnection conn = requireConnectedAdb();
        String dir = (remoteDir == null || remoteDir.trim().isEmpty()) ? "/sdcard" : remoteDir.trim();
        return AdbSyncClient.list(conn, dir);
    }

    public long pullRemoteFile(
            String remotePath,
            OutputStream out,
            AdbSyncClient.ProgressListener cb
    ) throws IOException {
        if (remotePath == null || remotePath.trim().isEmpty()) {
            throw new IllegalArgumentException("remotePath must not be empty");
        }
        if (out == null) {
            throw new IllegalArgumentException("out must not be null");
        }
        AdbConnection conn = requireConnectedAdb();
        return AdbSyncClient.recv(conn, remotePath.trim(), out, cb);
    }

    public List<NotificationParser.PhoneNotification> pollNotifications() throws IOException {
        AdbConnection conn = requireConnectedAdb();
        String raw = conn.execShell(NotificationParser.CMD_DUMPSYS_NOTIFICATION, 5_000);
        return NotificationParser.parseDumpsysNotification(raw);
    }

    public byte[] captureScreencapPng() throws IOException {
        AdbConnection conn = requireConnectedAdb();
        try {
            byte[] raw = execBinaryStream(conn, "exec:screencap -p", 10_000);
            if (isPngHeader(raw)) {
                return raw;
            }
        } catch (IOException ignored) {
            // Fallback below if exec: service is unavailable
        }

        String tmpRemote = "/data/local/tmp/pico_cap.png";
        conn.execShell("screencap -p " + tmpRemote + " 2>/dev/null", 8_000);
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        try {
            AdbSyncClient.recv(conn, tmpRemote, baos, null);
        } finally {
            try {
                conn.execShell("rm -f " + tmpRemote, 2_000);
            } catch (IOException ignored) {}
        }
        byte[] png = baos.toByteArray();
        if (!isPngHeader(png)) {
            throw new IOException("未能获取有效的手机截图数据");
        }
        return png;
    }

    public String dumpUiHierarchyXml() throws IOException {
        AdbConnection conn = requireConnectedAdb();
        String cmd = "uiautomator dump /data/local/tmp/pico_ui.xml >/dev/null 2>&1 "
                + "&& cat /data/local/tmp/pico_ui.xml; "
                + "rm -f /data/local/tmp/pico_ui.xml";
        String out = conn.execShell(cmd, 10_000);
        if (out == null || out.trim().isEmpty()) {
            return "";
        }
        int xmlStart = out.indexOf("<?xml");
        if (xmlStart < 0) {
            xmlStart = out.indexOf("<hierarchy");
        }
        int xmlEnd = out.lastIndexOf("</hierarchy>");
        if (xmlStart >= 0 && xmlEnd > xmlStart) {
            return out.substring(xmlStart, xmlEnd + "</hierarchy>".length());
        }
        return out.trim();
    }

    public String execShellCommand(String cmd, int timeoutMs) throws IOException {
        if (cmd == null) {
            throw new IllegalArgumentException("cmd must not be null");
        }
        AdbConnection conn = requireConnectedAdb();
        return conn.execShell(cmd, timeoutMs > 0 ? timeoutMs : 5_000);
    }

    public String enableTcpip5555() throws IOException {
        AdbConnection conn = requireConnectedAdb();
        return conn.enableTcpip(5555, 5_000);
    }

    private byte[] execBinaryStream(AdbConnection conn, String destination, int timeoutMs) throws IOException {
        AdbStream stream = conn.open(destination, Math.min(timeoutMs, 5_000));
        ScheduledFuture<?> watchdog = null;
        ScheduledExecutorService exec = this.scheduler;
        if (exec != null && !exec.isShutdown()) {
            watchdog = exec.schedule(stream::close, Math.max(500, timeoutMs), TimeUnit.MILLISECONDS);
        }
        try {
            InputStream in = stream.getInputStream();
            ByteArrayOutputStream out = new ByteArrayOutputStream(64 * 1024);
            byte[] buf = new byte[16 * 1024];
            int r;
            while ((r = in.read(buf)) != -1) {
                out.write(buf, 0, r);
            }
            return out.toByteArray();
        } finally {
            if (watchdog != null) {
                watchdog.cancel(false);
            }
            stream.close();
        }
    }

    private static boolean isPngHeader(byte[] data) {
        return data != null
                && data.length > 8
                && (data[0] & 0xff) == 0x89
                && data[1] == 0x50
                && data[2] == 0x4e
                && data[3] == 0x47
                && data[4] == 0x0d
                && data[5] == 0x0a
                && data[6] == 0x1a
                && data[7] == 0x0a;
    }

    private void sendKeyTap(int keycode) {
        enqueueControl(ScrcpyProtocol.serializeInjectKeycode(ScrcpyProtocol.KEY_ACTION_DOWN, keycode, 0, 0));
        enqueueControl(ScrcpyProtocol.serializeInjectKeycode(ScrcpyProtocol.KEY_ACTION_UP, keycode, 0, 0));
    }

    public void sendAction(String name) {
        if (name == null || stopped.get()) return;
        switch (name) {
            case "home":
                sendKeyTap(ScrcpyProtocol.KEYCODE_HOME);
                break;
            case "back":
                enqueueControl(ScrcpyProtocol.serializeBackOrScreenOn(ScrcpyProtocol.KEY_ACTION_DOWN));
                enqueueControl(ScrcpyProtocol.serializeBackOrScreenOn(ScrcpyProtocol.KEY_ACTION_UP));
                break;
            case "recents":
                sendKeyTap(ScrcpyProtocol.KEYCODE_APP_SWITCH);
                break;
            case "power":
                sendKeyTap(ScrcpyProtocol.KEYCODE_POWER);
                scheduleLockRepoll(600);
                break;
            case "wake":
                this.screenPower = true;
                sendKeyTap(ScrcpyProtocol.KEYCODE_WAKEUP);
                scheduleLockRepoll(600);
                break;
            case "sleep":
                this.screenPower = false;
                sendKeyTap(ScrcpyProtocol.KEYCODE_SLEEP);
                break;
            case "volume_up":
                sendKeyTap(ScrcpyProtocol.KEYCODE_VOLUME_UP);
                break;
            case "volume_down":
                sendKeyTap(ScrcpyProtocol.KEYCODE_VOLUME_DOWN);
                break;
            case "rotate":
                enqueueControl(ScrcpyProtocol.serializeRotateDevice());
                break;
            case "expand_notifications":
                enqueueControl(ScrcpyProtocol.serializeExpandNotificationPanel());
                break;
            case "expand_settings":
                enqueueControl(ScrcpyProtocol.serializeExpandSettingsPanel());
                break;
            case "collapse_panels":
                enqueueControl(ScrcpyProtocol.serializeCollapsePanels());
                break;
            case "screen_off":
                this.screenPower = false;
                enqueueControl(ScrcpyProtocol.serializeSetDisplayPower(false));
                emitTelemetry();
                break;
            case "screen_on":
                this.screenPower = true;
                enqueueControl(ScrcpyProtocol.serializeSetDisplayPower(true));
                emitTelemetry();
                break;
            case "reset_video":
                enqueueControl(ScrcpyProtocol.serializeResetVideo());
                break;
            case "swipe_up":
                injectSwipeUp();
                scheduleLockRepoll(600);
                break;
            case "unlock_bouncer":
                runUnlockBouncerWorkflow();
                break;
            default:
                break;
        }
    }

    private void injectSwipeUp() {
        ScheduledExecutorService exec = this.scheduler;
        if (exec == null || exec.isShutdown() || stopped.get()) return;
        int w = this.videoWidth > 0 ? this.videoWidth : 1080;
        int h = this.videoHeight > 0 ? this.videoHeight : 2400;
        int x = Math.round(w * 0.5f);
        int startY = Math.round(h * 0.86f);
        int endY = Math.round(h * 0.28f);
        int steps = 8;
        long stepDelayMs = 20L;

        sendTouch(ScrcpyProtocol.MOTION_ACTION_DOWN, ScrcpyProtocol.POINTER_ID_GENERIC_FINGER,
                x, startY, w, h, 1.0f, 0, 0);
        for (int i = 1; i <= steps; i++) {
            final int y = Math.round(startY + ((endY - startY) * (float) i) / steps);
            exec.schedule(() -> {
                if (!stopped.get()) {
                    sendTouch(ScrcpyProtocol.MOTION_ACTION_MOVE, ScrcpyProtocol.POINTER_ID_GENERIC_FINGER,
                            x, y, w, h, 1.0f, 0, 0);
                }
            }, i * stepDelayMs, TimeUnit.MILLISECONDS);
        }
        exec.schedule(() -> {
            if (!stopped.get()) {
                sendTouch(ScrcpyProtocol.MOTION_ACTION_UP, ScrcpyProtocol.POINTER_ID_GENERIC_FINGER,
                        x, endY, w, h, 0.0f, 0, 0);
            }
        }, (steps + 1) * stepDelayMs, TimeUnit.MILLISECONDS);
    }

    private void injectSwipeRightPocketExit() {
        ScheduledExecutorService exec = this.scheduler;
        if (exec == null || exec.isShutdown() || stopped.get()) return;
        int w = this.videoWidth > 0 ? this.videoWidth : 1080;
        int h = this.videoHeight > 0 ? this.videoHeight : 2400;
        int startX = Math.round(w * 0.24f);
        int endX = Math.round(w * 0.84f);
        int y = Math.round(h * 0.84f);
        int steps = 12;
        long stepDelayMs = 28L;

        sendTouch(ScrcpyProtocol.MOTION_ACTION_DOWN, ScrcpyProtocol.POINTER_ID_GENERIC_FINGER,
                startX, y, w, h, 1.0f, 0, 0);
        for (int i = 1; i <= steps; i++) {
            final int x = Math.round(startX + ((endX - startX) * (float) i) / steps);
            exec.schedule(() -> {
                if (!stopped.get()) {
                    sendTouch(ScrcpyProtocol.MOTION_ACTION_MOVE, ScrcpyProtocol.POINTER_ID_GENERIC_FINGER,
                            x, y, w, h, 1.0f, 0, 0);
                }
            }, i * stepDelayMs, TimeUnit.MILLISECONDS);
        }
        exec.schedule(() -> {
            if (!stopped.get()) {
                sendTouch(ScrcpyProtocol.MOTION_ACTION_UP, ScrcpyProtocol.POINTER_ID_GENERIC_FINGER,
                        endX, y, w, h, 0.0f, 0, 0);
            }
        }, (steps + 1) * stepDelayMs, TimeUnit.MILLISECONDS);
    }

    /**
     * Motorola Android 16 verified unlock_bouncer workflow:
     * 1. Send KEYCODE_WAKEUP (224), wait 550ms, poll lock/bouncer/pocket state
     * 2. If ProximityFalsingCover (pocketMode) is active, slide right (24%->84%, y=84%) over ~364ms,
     *    wait 520ms, send KEYCODE_MENU (82), re-poll
     * 3. Otherwise send KEYCODE_MENU (82), wait 550ms, poll; retry once if still locked && !bouncerOpen;
     *    auto-detect lockPatternView bounds once bouncerOpen
     */
    private void runUnlockBouncerWorkflow() {
        this.screenPower = true;
        sendKeyTap(ScrcpyProtocol.KEYCODE_WAKEUP);

        ScheduledExecutorService exec = this.scheduler;
        if (exec == null || exec.isShutdown() || stopped.get()) return;

        exec.schedule(() -> {
            if (stopped.get()) return;
            pollLockStateOnce();
            if (stopped.get()) return;

            if (this.pocketMode) {
                injectSwipeRightPocketExit();
                exec.schedule(() -> {
                    if (stopped.get()) return;
                    sendKeyTap(ScrcpyProtocol.KEYCODE_MENU);
                    exec.schedule(() -> {
                        if (stopped.get()) return;
                        pollLockStateOnce();
                        if (this.bouncerOpen && this.patternYPct < 0f) {
                            detectPatternBoundsAsync();
                        }
                    }, 500, TimeUnit.MILLISECONDS);
                }, 520, TimeUnit.MILLISECONDS);
                return;
            }

            sendKeyTap(ScrcpyProtocol.KEYCODE_MENU);
            exec.schedule(() -> {
                if (stopped.get()) return;
                pollLockStateOnce();
                if (stopped.get()) return;

                if (Boolean.TRUE.equals(this.locked) && !this.bouncerOpen) {
                    sendKeyTap(ScrcpyProtocol.KEYCODE_WAKEUP);
                    exec.schedule(() -> {
                        if (stopped.get()) return;
                        sendKeyTap(ScrcpyProtocol.KEYCODE_MENU);
                        exec.schedule(() -> {
                            if (stopped.get()) return;
                            pollLockStateOnce();
                            if (this.bouncerOpen && this.patternYPct < 0f) {
                                detectPatternBoundsAsync();
                            }
                        }, 450, TimeUnit.MILLISECONDS);
                    }, 300, TimeUnit.MILLISECONDS);
                } else if (this.bouncerOpen && this.patternYPct < 0f) {
                    detectPatternBoundsAsync();
                }
            }, 550, TimeUnit.MILLISECONDS);
        }, 550, TimeUnit.MILLISECONDS);
    }

    /**
     * Push a file asynchronously to /sdcard/Download/<safeName> over ADB sync: and trigger SCAN_FILE.
     */
    public void pushFile(InputStream in, long size, String remoteFileName, FilePushCallback cb) {
        if (in == null) {
            if (cb != null) cb.onError("无效的文件输入流");
            return;
        }
        AdbConnection conn = this.adbConnection;
        if (stopped.get() || conn == null || !conn.isConnected()) {
            closeQuietly(in);
            if (cb != null) cb.onError("设备未连接，无法传输文件");
            return;
        }

        String safeName = sanitizeRemoteFileName(remoteFileName);
        String remotePath = "/sdcard/Download/" + safeName;

        synchronized (this) {
            if (filePushExecutor == null || filePushExecutor.isShutdown()) {
                filePushExecutor = Executors.newSingleThreadExecutor(r -> {
                    Thread t = new Thread(r, "scrcpy-file-push");
                    t.setDaemon(true);
                    return t;
                });
            }
        }

        filePushExecutor.execute(() -> {
            try (InputStream stream = in) {
                long pushed = AdbSyncClient.send(
                        conn,
                        stream,
                        size,
                        remotePath,
                        AdbSyncClient.DEFAULT_FILE_MODE,
                        (sent, total) -> {
                            if (cb != null) cb.onProgress(sent, total);
                        }
                );
                // Notify Android MediaStore via scrcpy 5.1 SCAN_FILE control message
                enqueueControl(ScrcpyProtocol.serializeScanFile(remotePath));
                if (cb != null) {
                    cb.onComplete(remotePath, pushed);
                }
            } catch (Throwable t) {
                if (cb != null) {
                    cb.onError("文件传输失败: " + (t.getMessage() != null ? t.getMessage() : t.toString()));
                }
            }
        });
    }

    public static String sanitizeRemoteFileName(String name) {
        if (name == null || name.trim().isEmpty()) {
            return "upload.bin";
        }
        String normalized = name.replace('\\', '/');
        int slash = normalized.lastIndexOf('/');
        String base = slash >= 0 ? normalized.substring(slash + 1) : normalized;
        String cleaned = base
                .replaceAll("[\\x00-\\x1f\\x7f]", "")
                .replaceAll("[/:*?\"<>|\\\\]", "_")
                .replaceAll("^\\.+", "")
                .trim();
        if (cleaned.length() > 180) {
            cleaned = cleaned.substring(0, 180);
        }
        return cleaned.isEmpty() ? "upload.bin" : cleaned;
    }

    public void stop() {
        stopInternal(false, "已断开连接");
    }

    private void stopInternal(boolean isError, String message) {
        if (!stopped.compareAndSet(false, true)) {
            return;
        }

        controlTxQueue.clear();
        controlTxQueue.offer(TX_POISON);

        if (scheduler != null) {
            scheduler.shutdownNow();
        }
        if (filePushExecutor != null) {
            filePushExecutor.shutdownNow();
        }

        closeQuietly(videoStream);
        closeQuietly(audioStream);
        closeQuietly(controlStream);
        closeQuietly(shellStream);
        closeQuietly(adbConnection);
        closeQuietly(serverJarStream);

        videoStream = null;
        audioStream = null;
        controlStream = null;
        shellStream = null;
        adbConnection = null;

        updateState(isError ? State.ERROR : State.DISCONNECTED, message);
    }

    private void updateState(State nextState, String message) {
        this.state = nextState;
        if (listener != null) {
            listener.onStateChanged(nextState, message);
        }
    }

    private void emitAudioMeta(String codec, int sampleRate, int channels) {
        if (listener != null) {
            listener.onAudioMeta(codec, sampleRate, channels);
        }
    }

    private void emitError(String message, boolean fatal) {
        if (listener != null) {
            listener.onError(message, fatal);
        }
    }

    private static String formatDisconnectError(Exception err) {
        if (err == null) {
            return "ADB 连接已断开";
        }
        if (err instanceof EOFException) {
            return "与手机的 ADB 连接已中断（手机可能切换网络、关闭无线调试，或被其他设备抢占了 ADB 连接）";
        }
        String msg = err.getMessage();
        if (msg == null || msg.isEmpty()) {
            return "ADB 连接已断开: " + err.getClass().getSimpleName();
        }
        if (msg.contains("Unexpected EOF")) {
            return "与手机的 ADB 连接已中断（手机可能切换网络、关闭无线调试，或被其他设备抢占了 ADB 连接）";
        }
        return "ADB 连接已断开: " + msg;
    }

    private static String formatConnectError(Throwable t) {
        if (t instanceof AdbConnection.AdbHandshakeException) {
            return t.getMessage();
        }
        String msg = t.getMessage();
        if (msg == null || msg.isEmpty()) {
            return "连接失败: " + t.getClass().getSimpleName();
        }
        if (msg.contains("Connection refused") || msg.contains("ECONNREFUSED")) {
            return "连接被拒绝：请确认手机 IP 与端口 (" + msg + ") 是否已开启无线 ADB";
        }
        if (msg.contains("timed out") || msg.contains("Timeout")) {
            return "连接超时：请确认 PICO 与手机处于同一 Wi-Fi 且未被 VPN 拦截";
        }
        return msg;
    }

    private static void startThread(Runnable r, String name) {
        Thread t = new Thread(r, name);
        t.setDaemon(true);
        t.start();
    }

    private static void sleepQuietly(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private static void closeQuietly(AutoCloseable c) {
        if (c != null) {
            try {
                c.close();
            } catch (Throwable ignored) {}
        }
    }
}
