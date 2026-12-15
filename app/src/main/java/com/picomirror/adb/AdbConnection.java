package com.picomirror.adb;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import javax.net.SocketFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLException;
import javax.net.ssl.SSLSocket;

/**
 * Pure-Java multiplexed TCP ADB client connection (ZERO android.* imports).
 *
 * Implements ADB CNXN + RSA AUTH (SIGNATURE -> RSAPUBLICKEY fallback) handshake,
 * optional Wi-Fi direct SocketFactory + fallback routing, transient EOF retry,
 * full-duplex multiplexed streams, flow control (A_OKAY), and execShell() helper.
 */
public final class AdbConnection implements Closeable {

    public enum HandshakeStage {
        CONNECTING_TCP,
        AWAITING_CNXN_OR_AUTH,
        AWAITING_SIGNATURE_REPLY,
        AWAITING_USER_APPROVAL
    }

    public static final class AdbHandshakeException extends IOException {
        public final HandshakeStage stage;
        public final boolean vpnActiveHint;
        public final boolean triedWifiDirectBypass;
        public final long tcpConnectMs;

        public AdbHandshakeException(
                String message,
                Throwable cause,
                HandshakeStage stage,
                boolean vpnActiveHint,
                boolean triedWifiDirectBypass,
                long tcpConnectMs
        ) {
            super(message, cause);
            this.stage = stage;
            this.vpnActiveHint = vpnActiveHint;
            this.triedWifiDirectBypass = triedWifiDirectBypass;
            this.tcpConnectMs = tcpConnectMs;
        }
    }

    public interface AuthListener {
        /**
         * Invoked when the device did not recognize our signature and we sent our RSA public key,
         * triggering the "Allow USB/Wireless debugging?" dialog on the phone.
         */
        void onAuthorizing();
    }

    public interface DisconnectListener {
        void onDisconnected(Exception error);
    }

    private final String host;
    private final int port;
    private final AdbKeyPair keyPair;
    private final AuthListener authListener;
    private final SocketFactory primarySocketFactory;
    private final SocketFactory fallbackSocketFactory;
    private final boolean vpnActiveHint;
    private final AdbTransport customTransport;
    private volatile DisconnectListener disconnectListener;

    private Socket socket;
    private InputStream rawIn;
    private OutputStream rawOut;
    private final Object writeLock = new Object();

    private volatile int peerVersion = AdbProtocol.CONNECT_VERSION;
    private volatile int peerMaxData = AdbProtocol.MAXDATA;
    private volatile String deviceBanner = "";

    private final AtomicInteger nextLocalId = new AtomicInteger(1);
    private final ConcurrentHashMap<Integer, AdbStream> streams = new ConcurrentHashMap<>();
    private final AtomicBoolean connected = new AtomicBoolean(false);
    private final AtomicBoolean closed = new AtomicBoolean(false);

    private Thread readerThread;
    private final ScheduledExecutorService timeoutExec = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "adb-timeout");
        t.setDaemon(true);
        return t;
    });

    public AdbConnection(String host, int port, AdbKeyPair keyPair) {
        this(host, port, keyPair, null, null, null, false);
    }

    public AdbConnection(String host, int port, AdbKeyPair keyPair, AuthListener authListener) {
        this(host, port, keyPair, authListener, null, null, false);
    }

    public AdbConnection(
            String host,
            int port,
            AdbKeyPair keyPair,
            AuthListener authListener,
            SocketFactory primarySocketFactory,
            SocketFactory fallbackSocketFactory,
            boolean vpnActiveHint
    ) {
        if (host == null || host.trim().isEmpty()) {
            throw new IllegalArgumentException("host must not be empty");
        }
        if (port < 1 || port > 65535) {
            throw new IllegalArgumentException("Invalid port: " + port);
        }
        if (keyPair == null) {
            throw new IllegalArgumentException("keyPair must not be null");
        }
        this.host = host.trim();
        this.port = port;
        this.keyPair = keyPair;
        this.authListener = authListener;
        this.primarySocketFactory = primarySocketFactory != null ? primarySocketFactory : SocketFactory.getDefault();
        this.fallbackSocketFactory = fallbackSocketFactory;
        this.vpnActiveHint = vpnActiveHint;
        this.customTransport = null;
    }

    /**
     * Create an ADB connection backed by a custom {@link AdbTransport} (such as USB-C Host ADB).
     */
    public AdbConnection(AdbTransport transport, AdbKeyPair keyPair, AuthListener authListener) {
        if (transport == null) {
            throw new IllegalArgumentException("transport must not be null");
        }
        if (keyPair == null) {
            throw new IllegalArgumentException("keyPair must not be null");
        }
        String target = transport.getDisplayTarget();
        this.host = (target != null && !target.trim().isEmpty()) ? target.trim() : "usb";
        this.port = 0;
        this.keyPair = keyPair;
        this.authListener = authListener;
        this.primarySocketFactory = null;
        this.fallbackSocketFactory = null;
        this.vpnActiveHint = false;
        this.customTransport = transport;
    }

    public void setDisconnectListener(DisconnectListener listener) {
        this.disconnectListener = listener;
    }

    public String getHost() {
        return host;
    }

    public int getPort() {
        return port;
    }

    public int getPeerVersion() {
        return peerVersion;
    }

    public int getPeerMaxData() {
        return peerMaxData;
    }

    public String getDeviceBanner() {
        return deviceBanner;
    }

    public boolean isConnected() {
        return connected.get() && !closed.get();
    }

    /**
     * Connect over TCP and complete ADB CNXN + RSA AUTH handshake.
     * Supports automatic primary->fallback SocketFactory switching (e.g. Wi-Fi direct bypass when VPN is active)
     * and one transient retry when adbd drops the first CNXN while tearing down a stale session.
     */
    public void connect(int connectTimeoutMs, int authTimeoutMs) throws IOException, GeneralSecurityException {
        if (closed.get()) {
            throw new IOException("AdbConnection is already closed");
        }
        if (connected.get()) {
            return;
        }

        if (customTransport != null) {
            connectOverTransport(connectTimeoutMs, authTimeoutMs);
            return;
        }

        List<SocketFactory> candidates = new ArrayList<>(2);
        candidates.add(primarySocketFactory);
        if (fallbackSocketFactory != null && fallbackSocketFactory != primarySocketFactory) {
            candidates.add(fallbackSocketFactory);
        }

        boolean triedWifiDirect = (primarySocketFactory != SocketFactory.getDefault())
                || (fallbackSocketFactory != null && fallbackSocketFactory != SocketFactory.getDefault());
        IOException lastIoError = null;
        HandshakeStage lastStage = HandshakeStage.CONNECTING_TCP;
        long lastTcpConnectMs = -1L;

        try {
            for (int idx = 0; idx < candidates.size(); idx++) {
                SocketFactory sf = candidates.get(idx);
                // Allow 1 transient retry on the final candidate if adbd kicks an old transport with early EOF
                int maxAttempts = (idx == candidates.size() - 1) ? 2 : 1;

                for (int attempt = 1; attempt <= maxAttempts; attempt++) {
                    if (closed.get()) {
                        throw new IOException("AdbConnection was closed during connect");
                    }
                    AttemptResult res = tryConnectWithFactory(sf, connectTimeoutMs, authTimeoutMs);
                    if (res.success) {
                        connected.set(true);
                        readerThread = new Thread(this::readerLoop, "adb-reader-" + host + ":" + port);
                        readerThread.setDaemon(true);
                        readerThread.start();
                        return;
                    }
                    if (res.securityError != null) {
                        throw res.securityError;
                    }
                    lastIoError = res.ioError;
                    lastStage = res.stage;
                    lastTcpConnectMs = res.tcpConnectMs;

                    // Do not retry if user explicitly cancelled/timed out auth or device requires TLS
                    if (res.stage == HandshakeStage.AWAITING_USER_APPROVAL || res.nonRetryable) {
                        throw formatHandshakeException(
                                lastIoError, lastStage, vpnActiveHint, triedWifiDirect, lastTcpConnectMs);
                    }

                    // If more attempts remain on this factory, only retry on early EOF (stale adbd handoff)
                    if (attempt < maxAttempts) {
                        if (res.stage == HandshakeStage.AWAITING_CNXN_OR_AUTH && res.ioError instanceof EOFException) {
                            try {
                                Thread.sleep(350L);
                            } catch (InterruptedException ie) {
                                Thread.currentThread().interrupt();
                                throw new IOException("连接已取消", ie);
                            }
                        } else {
                            break;
                        }
                    }
                }
            }

            throw formatHandshakeException(
                    lastIoError != null ? lastIoError : new IOException("ADB 连接失败"),
                    lastStage,
                    vpnActiveHint,
                    triedWifiDirect,
                    lastTcpConnectMs
            );
        } catch (IOException | GeneralSecurityException e) {
            close();
            throw e;
        }
    }

    private static final class AttemptResult {
        final boolean success;
        final IOException ioError;
        final GeneralSecurityException securityError;
        final HandshakeStage stage;
        final long tcpConnectMs;
        final boolean nonRetryable;

        private AttemptResult(
                boolean success,
                IOException ioError,
                GeneralSecurityException securityError,
                HandshakeStage stage,
                long tcpConnectMs,
                boolean nonRetryable
        ) {
            this.success = success;
            this.ioError = ioError;
            this.securityError = securityError;
            this.stage = stage;
            this.tcpConnectMs = tcpConnectMs;
            this.nonRetryable = nonRetryable;
        }

        static AttemptResult ok() {
            return new AttemptResult(true, null, null, HandshakeStage.AWAITING_CNXN_OR_AUTH, 0L, false);
        }

        static AttemptResult fail(IOException err, HandshakeStage stage, long tcpConnectMs, boolean nonRetryable) {
            return new AttemptResult(false, err, null, stage, tcpConnectMs, nonRetryable);
        }

        static AttemptResult failSecurity(GeneralSecurityException err, HandshakeStage stage, long tcpConnectMs) {
            return new AttemptResult(false, null, err, stage, tcpConnectMs, true);
        }
    }

    private void connectOverTransport(int connectTimeoutMs, int authTimeoutMs)
            throws IOException, GeneralSecurityException {
        HandshakeStage stage = HandshakeStage.AWAITING_CNXN_OR_AUTH;
        try {
            customTransport.setSoTimeout(Math.max(connectTimeoutMs, 10_000));
            InputStream in = customTransport.getInputStream();
            OutputStream out = customTransport.getOutputStream();

            synchronized (writeLock) {
                if (closed.get()) {
                    throw new IOException("ADB connection closed");
                }
                this.rawIn = in;
                this.rawOut = out;
            }

            sendRawPacket(AdbProtocol.buildConnect());

            boolean sentSignature = false;
            boolean sentPublicKey = false;

            while (true) {
                AdbProtocol.Packet pkt = AdbProtocol.readPacket(in);

                if (pkt.command == AdbProtocol.A_CNXN) {
                    this.peerVersion = pkt.arg0;
                    if (pkt.arg1 > 0) {
                        this.peerMaxData = Math.min(AdbProtocol.MAXDATA, pkt.arg1);
                    }
                    this.deviceBanner = decodeNullTerminatedUtf8(pkt.payload);
                    break;
                } else if (pkt.command == AdbProtocol.A_AUTH && pkt.arg0 == AdbProtocol.AUTH_TOKEN) {
                    if (!sentSignature) {
                        byte[] sig = keyPair.signToken(pkt.payload);
                        sentSignature = true;
                        stage = HandshakeStage.AWAITING_SIGNATURE_REPLY;
                        sendRawPacket(AdbProtocol.buildAuth(AdbProtocol.AUTH_SIGNATURE, sig));
                    } else if (!sentPublicKey) {
                        sentPublicKey = true;
                        stage = HandshakeStage.AWAITING_USER_APPROVAL;
                        customTransport.setSoTimeout(Math.max(authTimeoutMs, 15_000));
                        if (authListener != null) {
                            authListener.onAuthorizing();
                        }
                        sendRawPacket(AdbProtocol.buildAuth(
                                AdbProtocol.AUTH_RSAPUBLICKEY, keyPair.getAdbPublicKeyPayload()));
                    } else {
                        throw new IOException("手机端拒绝了 ADB 身份认证");
                    }
                } else if (pkt.command == AdbProtocol.A_STLS) {
                    throw new IOException("当前传输通道不支持 ADB TLS 升级");
                } else {
                    throw new IOException("收到异常的 ADB 握手指令: " + AdbProtocol.commandName(pkt.command));
                }
            }

            customTransport.setSoTimeout(0);
            connected.set(true);
            readerThread = new Thread(this::readerLoop, "adb-reader-" + host);
            readerThread.setDaemon(true);
            readerThread.start();
        } catch (IOException e) {
            close();
            throw formatHandshakeException(e, stage, false, false, 0L);
        } catch (GeneralSecurityException e) {
            close();
            throw e;
        }
    }

    private AttemptResult tryConnectWithFactory(SocketFactory factory, int connectTimeoutMs, int authTimeoutMs) {
        HandshakeStage stage = HandshakeStage.CONNECTING_TCP;
        long tcpConnectMs = -1L;
        Socket sock = null;
        boolean tlsUpgraded = false;
        try {
            long t0 = System.nanoTime();
            sock = factory.createSocket();
            sock.connect(new InetSocketAddress(host, port), connectTimeoutMs);
            tcpConnectMs = Math.max(0L, (System.nanoTime() - t0) / 1_000_000L);
            sock.setTcpNoDelay(true);
            sock.setKeepAlive(true);
            sock.setSoTimeout(Math.max(connectTimeoutMs, 10_000));

            // Keep raw unbuffered stream during handshake so A_STLS TLS upgrade never loses buffered bytes
            InputStream in = sock.getInputStream();
            OutputStream out = sock.getOutputStream();

            synchronized (writeLock) {
                if (closed.get()) {
                    closeQuietly(sock);
                    return AttemptResult.fail(new IOException("ADB connection closed"), stage, tcpConnectMs, true);
                }
                this.socket = sock;
                this.rawIn = in;
                this.rawOut = out;
            }

            // Send CNXN
            stage = HandshakeStage.AWAITING_CNXN_OR_AUTH;
            sendRawPacket(AdbProtocol.buildConnect());

            boolean sentSignature = false;
            boolean sentPublicKey = false;

            while (true) {
                AdbProtocol.Packet pkt = AdbProtocol.readPacket(in);

                if (pkt.command == AdbProtocol.A_CNXN) {
                    this.peerVersion = pkt.arg0;
                    if (pkt.arg1 > 0) {
                        this.peerMaxData = Math.min(AdbProtocol.MAXDATA, pkt.arg1);
                    }
                    this.deviceBanner = decodeNullTerminatedUtf8(pkt.payload);
                    break;
                } else if (pkt.command == AdbProtocol.A_AUTH && pkt.arg0 == AdbProtocol.AUTH_TOKEN) {
                    if (!sentSignature) {
                        byte[] sig = keyPair.signToken(pkt.payload);
                        sentSignature = true;
                        stage = HandshakeStage.AWAITING_SIGNATURE_REPLY;
                        sendRawPacket(AdbProtocol.buildAuth(AdbProtocol.AUTH_SIGNATURE, sig));
                    } else if (!sentPublicKey) {
                        sentPublicKey = true;
                        stage = HandshakeStage.AWAITING_USER_APPROVAL;
                        // Give user time to tap "Allow" on the phone screen
                        sock.setSoTimeout(Math.max(authTimeoutMs, 15_000));
                        if (authListener != null) {
                            authListener.onAuthorizing();
                        }
                        sendRawPacket(AdbProtocol.buildAuth(
                                AdbProtocol.AUTH_RSAPUBLICKEY, keyPair.getAdbPublicKeyPayload()));
                    } else {
                        clearAttemptSocket(sock);
                        return AttemptResult.fail(
                                new IOException("手机端拒绝了 ADB 身份认证"),
                                stage,
                                tcpConnectMs,
                                true
                        );
                    }
                } else if (pkt.command == AdbProtocol.A_STLS) {
                    if (tlsUpgraded) {
                        clearAttemptSocket(sock);
                        return AttemptResult.fail(
                                new IOException("收到重复的 ADB TLS 升级指令"),
                                stage,
                                tcpConnectMs,
                                true
                        );
                    }
                    // Transparently upgrade to TLSv1.3 for Android 11+ _adb-tls-connect._tcp
                    sendRawPacket(AdbProtocol.buildStls());
                    SSLContext sslContext = keyPair.createClientSslContext();
                    SSLSocket sslSock = (SSLSocket) sslContext.getSocketFactory()
                            .createSocket(sock, host, port, true);
                    sslSock.setUseClientMode(true);
                    sslSock.setEnabledProtocols(new String[] { "TLSv1.3" });
                    sslSock.setSoTimeout(Math.max(connectTimeoutMs, 10_000));
                    sslSock.startHandshake();

                    sock = sslSock;
                    in = sslSock.getInputStream();
                    out = sslSock.getOutputStream();
                    synchronized (writeLock) {
                        if (closed.get()) {
                            closeQuietly(sslSock);
                            return AttemptResult.fail(new IOException("ADB connection closed"), stage, tcpConnectMs, true);
                        }
                        this.socket = sslSock;
                        this.rawIn = in;
                        this.rawOut = out;
                    }
                    tlsUpgraded = true;
                } else {
                    clearAttemptSocket(sock);
                    return AttemptResult.fail(
                            new IOException("收到异常的 ADB 握手指令: " + AdbProtocol.commandName(pkt.command)),
                            stage,
                            tcpConnectMs,
                            true
                    );
                }
            }

            // Connected! Buffer incoming stream for multiplexed streaming and clear read timeout
            synchronized (writeLock) {
                if (closed.get()) {
                    closeQuietly(sock);
                    return AttemptResult.fail(new IOException("ADB connection closed"), stage, tcpConnectMs, true);
                }
                this.rawIn = new BufferedInputStream(in, 64 * 1024);
            }
            sock.setSoTimeout(0);
            return AttemptResult.ok();
        } catch (GeneralSecurityException e) {
            clearAttemptSocket(sock);
            return AttemptResult.failSecurity(e, stage, tcpConnectMs);
        } catch (SSLException e) {
            clearAttemptSocket(sock);
            return AttemptResult.fail(
                    new IOException("无线调试 TLS 握手失败：该设备尚未信任本机密钥，请先通过「无线配对」完成配对后再连接", e),
                    stage,
                    tcpConnectMs,
                    true
            );
        } catch (IOException e) {
            clearAttemptSocket(sock);
            if (tlsUpgraded) {
                return AttemptResult.fail(
                        new IOException("无线调试 TLS 认证未通过：该设备尚未信任本机密钥，请先通过「无线配对」完成配对后再连接", e),
                        stage,
                        tcpConnectMs,
                        true
                );
            }
            return AttemptResult.fail(e, stage, tcpConnectMs, false);
        }
    }

    private void clearAttemptSocket(Socket sock) {
        synchronized (writeLock) {
            if (this.socket == sock) {
                this.socket = null;
                this.rawIn = null;
                this.rawOut = null;
            }
        }
        closeQuietly(sock);
    }

    private static void closeQuietly(Socket s) {
        if (s != null) {
            try {
                s.close();
            } catch (IOException ignored) {}
        }
    }

    private AdbHandshakeException formatHandshakeException(
            IOException err,
            HandshakeStage stage,
            boolean vpnActive,
            boolean triedWifiBypass,
            long tcpConnectMs
    ) {
        if (err instanceof AdbHandshakeException) {
            return (AdbHandshakeException) err;
        }
        String rawMsg = err != null && err.getMessage() != null ? err.getMessage() : "";
        String friendly;

        if (stage == HandshakeStage.AWAITING_USER_APPROVAL) {
            if (err instanceof SocketTimeoutException) {
                friendly = "等待手机点击「允许调试」超时，请亮屏解锁手机后重试";
            } else if (err instanceof EOFException) {
                friendly = "手机端未完成调试授权（可能点击了取消、弹窗超时或手机处于锁屏状态），请解锁手机后点击「重新连接」并勾选「一律允许」";
            } else {
                friendly = "手机端调试授权中断：" + rawMsg;
            }
        } else if (stage == HandshakeStage.AWAITING_CNXN_OR_AUTH && err instanceof EOFException) {
            if (vpnActive) {
                friendly = "连接在 ADB 握手前被立即断开，疑似被本机 VPN/代理拦截"
                        + (triedWifiBypass ? "（已尝试 Wi-Fi 直连绕过但 VPN 未放行）" : "")
                        + "\n\n解决方法：\n"
                        + "1. 在 VPN/代理软件中将「PicoPhone 镜像」加入分流白名单（绕过代理）\n"
                        + "2. 或放行局域网 / 100.64.0.0/10 直连，或暂时关闭 VPN 后重试\n"
                        + "3. 同时确认手机无线 ADB（" + host + ":" + port + "）仍处于开启状态";
            } else {
                friendly = "手机端 ADB 未返回握手数据即断开连接（EOF）\n"
                        + "请确认：\n"
                        + "1. 手机 IP 与端口（" + host + ":" + port + "）正确且无线调试已开启\n"
                        + "2. 没有其他设备或电脑正在占用该手机的无线 ADB\n"
                        + "3. 如果开启了代理/VPN，请将本应用加入绕过列表后点击「重新连接」";
            }
        } else if (rawMsg.contains("Connection refused") || rawMsg.contains("ECONNREFUSED")) {
            friendly = "连接被拒绝：请确认手机 " + host + ":" + port + " 已开启无线 ADB";
        } else if (err instanceof SocketTimeoutException || rawMsg.contains("timed out") || rawMsg.contains("Timeout")) {
            friendly = "连接超时：请确认 PICO 与手机处于同一网络"
                    + (vpnActive ? "，并检查 VPN 是否拦截了局域网流量" : "");
        } else {
            friendly = rawMsg.isEmpty() ? ("ADB 连接失败: " + (err != null ? err.getClass().getSimpleName() : "unknown")) : rawMsg;
        }

        return new AdbHandshakeException(friendly, err, stage, vpnActive, triedWifiBypass, tcpConnectMs);
    }

    /**
     * Open a multiplexed ADB stream (e.g. "shell:...", "localabstract:scrcpy_...", "sync:").
     */
    public AdbStream open(String destination, int timeoutMs) throws IOException {
        if (!isConnected()) {
            throw new IOException("ADB connection is not open");
        }
        int localId = nextLocalId.getAndIncrement();
        if (localId <= 0) {
            nextLocalId.set(1);
            localId = nextLocalId.getAndIncrement();
        }
        AdbStream stream = new AdbStream(this, localId, destination);
        streams.put(localId, stream);
        try {
            sendRawPacket(AdbProtocol.buildOpen(localId, destination));
            stream.awaitOpen(timeoutMs);
            return stream;
        } catch (IOException e) {
            streams.remove(localId, stream);
            stream.close();
            throw e;
        }
    }

    /**
     * Request adbd to restart in TCP/IP mode on the specified port (opens "tcpip:<port>")
     * and return the daemon's response message.
     */
    public String enableTcpip(int targetPort, int timeoutMs) throws IOException {
        if (!isConnected()) {
            throw new IOException("ADB connection is not open");
        }
        if (targetPort < 1 || targetPort > 65535) {
            throw new IllegalArgumentException("Invalid TCP/IP port: " + targetPort);
        }
        int effTimeout = Math.max(500, timeoutMs);
        AdbStream stream = open("tcpip:" + targetPort, Math.min(effTimeout, 5000));
        AtomicBoolean timedOut = new AtomicBoolean(false);
        ScheduledFuture<?> watchdog = timeoutExec.schedule(() -> {
            timedOut.set(true);
            stream.close();
        }, effTimeout, TimeUnit.MILLISECONDS);

        try {
            InputStream in = stream.getInputStream();
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[512];
            int r;
            try {
                while ((r = in.read(buf)) != -1) {
                    out.write(buf, 0, r);
                }
            } catch (IOException readErr) {
                if (out.size() == 0 && !timedOut.get()) {
                    throw readErr;
                }
            }
            if (timedOut.get() && out.size() == 0) {
                throw new IOException("ADB tcpip:" + targetPort + " timed out");
            }
            return out.toString(StandardCharsets.UTF_8.name()).trim();
        } finally {
            watchdog.cancel(false);
            stream.close();
        }
    }

    /**
     * Execute a shell command on the connected Android device and collect stdout/stderr.
     */
    public String execShell(String cmd, int timeoutMs) throws IOException {
        if (!isConnected()) {
            throw new IOException("ADB connection is not open");
        }
        AdbStream stream = open("shell:" + cmd, Math.min(timeoutMs, 5000));
        AtomicBoolean timedOut = new AtomicBoolean(false);
        ScheduledFuture<?> watchdog = timeoutExec.schedule(() -> {
            timedOut.set(true);
            stream.close();
        }, Math.max(200, timeoutMs), TimeUnit.MILLISECONDS);

        try {
            InputStream in = stream.getInputStream();
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[4096];
            int r;
            while ((r = in.read(buf)) != -1) {
                out.write(buf, 0, r);
            }
            if (timedOut.get() && out.size() == 0) {
                throw new IOException("ADB shell command timed out: " + cmd);
            }
            return out.toString(StandardCharsets.UTF_8.name());
        } finally {
            watchdog.cancel(false);
            stream.close();
        }
    }

    private void readerLoop() {
        Exception disconnectError = null;
        try {
            while (!closed.get()) {
                AdbProtocol.Packet pkt = AdbProtocol.readPacket(rawIn);
                switch (pkt.command) {
                    case AdbProtocol.A_OKAY: {
                        // arg0 = remoteId, arg1 = localId
                        AdbStream stream = streams.get(pkt.arg1);
                        if (stream != null) {
                            stream.onOkay(pkt.arg0);
                        }
                        break;
                    }
                    case AdbProtocol.A_WRTE: {
                        // arg0 = remoteId, arg1 = localId
                        AdbStream stream = streams.get(pkt.arg1);
                        if (stream != null) {
                            stream.onWrite(pkt.payload);
                        } else {
                            // Stream already closed locally; inform remote
                            try {
                                sendClose(pkt.arg1, pkt.arg0);
                            } catch (IOException ignored) {}
                        }
                        break;
                    }
                    case AdbProtocol.A_CLSE: {
                        // arg0 = remoteId, arg1 = localId
                        AdbStream stream = streams.remove(pkt.arg1);
                        if (stream != null) {
                            stream.onRemoteClose();
                        }
                        break;
                    }
                    case AdbProtocol.A_OPEN: {
                        // Device-initiated reverse streams are not used; reject cleanly
                        try {
                            sendClose(0, pkt.arg0);
                        } catch (IOException ignored) {}
                        break;
                    }
                    default:
                        break;
                }
            }
        } catch (Exception e) {
            if (!closed.get()) {
                disconnectError = e;
            }
        } finally {
            boolean wasOpen = closed.compareAndSet(false, true);
            connected.set(false);
            failAllStreams();
            closeSocketQuietly();
            timeoutExec.shutdownNow();
            if (wasOpen) {
                DisconnectListener dl = this.disconnectListener;
                if (dl != null) {
                    dl.onDisconnected(disconnectError);
                }
            }
        }
    }

    void sendOkay(int localId, int remoteId) throws IOException {
        sendRawPacket(AdbProtocol.buildOkay(localId, remoteId));
    }

    void sendWrite(int localId, int remoteId, byte[] data, int offset, int length) throws IOException {
        sendRawPacket(AdbProtocol.buildWrite(localId, remoteId, data, offset, length));
    }

    void sendClose(int localId, int remoteId) throws IOException {
        sendRawPacket(AdbProtocol.buildClose(localId, remoteId));
    }

    void unregisterStream(int localId, AdbStream stream) {
        streams.remove(localId, stream);
    }

    private void sendRawPacket(byte[] bytes) throws IOException {
        synchronized (writeLock) {
            if (rawOut == null || closed.get()) {
                throw new IOException("ADB connection closed");
            }
            AdbProtocol.writePacket(rawOut, bytes);
        }
    }

    private void failAllStreams() {
        List<AdbStream> snapshot = new ArrayList<>(streams.values());
        streams.clear();
        for (AdbStream s : snapshot) {
            s.onConnectionError();
        }
    }

    private void closeSocketQuietly() {
        Socket s = this.socket;
        this.socket = null;
        if (s != null) {
            try {
                s.close();
            } catch (IOException ignored) {}
        }
        AdbTransport t = this.customTransport;
        if (t != null) {
            try {
                t.close();
            } catch (IOException ignored) {}
        }
    }

    @Override
    public void close() {
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        connected.set(false);
        failAllStreams();
        closeSocketQuietly();
        timeoutExec.shutdownNow();
    }

    private static String decodeNullTerminatedUtf8(byte[] data) {
        if (data == null || data.length == 0) return "";
        int end = data.length;
        for (int i = 0; i < data.length; i++) {
            if (data[i] == 0) {
                end = i;
                break;
            }
        }
        return new String(data, 0, end, StandardCharsets.UTF_8);
    }
}
