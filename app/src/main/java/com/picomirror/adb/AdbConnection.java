package com.picomirror.adb;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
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

/**
 * Pure-Java multiplexed TCP ADB client connection (ZERO android.* imports).
 *
 * Implements ADB CNXN + RSA AUTH (SIGNATURE -> RSAPUBLICKEY fallback) handshake,
 * full-duplex multiplexed streams, flow control (A_OKAY), and execShell() helper.
 */
public final class AdbConnection implements Closeable {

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
        this(host, port, keyPair, null);
    }

    public AdbConnection(String host, int port, AdbKeyPair keyPair, AuthListener authListener) {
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
     */
    public void connect(int connectTimeoutMs, int authTimeoutMs) throws IOException, GeneralSecurityException {
        if (closed.get()) {
            throw new IOException("AdbConnection is already closed");
        }
        if (connected.get()) {
            return;
        }

        Socket sock = new Socket();
        try {
            sock.connect(new InetSocketAddress(host, port), connectTimeoutMs);
            sock.setTcpNoDelay(true);
            sock.setSoTimeout(Math.max(connectTimeoutMs, 10_000));

            this.socket = sock;
            this.rawIn = new BufferedInputStream(sock.getInputStream(), 64 * 1024);
            this.rawOut = sock.getOutputStream();

            // Send CNXN
            sendRawPacket(AdbProtocol.buildConnect());

            boolean sentSignature = false;
            boolean sentPublicKey = false;

            while (true) {
                AdbProtocol.Packet pkt = AdbProtocol.readPacket(rawIn);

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
                        sendRawPacket(AdbProtocol.buildAuth(AdbProtocol.AUTH_SIGNATURE, sig));
                    } else if (!sentPublicKey) {
                        sentPublicKey = true;
                        // Give user time to tap "Allow" on the phone screen
                        sock.setSoTimeout(Math.max(authTimeoutMs, 15_000));
                        if (authListener != null) {
                            authListener.onAuthorizing();
                        }
                        sendRawPacket(AdbProtocol.buildAuth(
                                AdbProtocol.AUTH_RSAPUBLICKEY, keyPair.getAdbPublicKeyPayload()));
                    } else {
                        throw new IOException("ADB authentication rejected by device");
                    }
                } else if (pkt.command == AdbProtocol.A_STLS) {
                    throw new IOException("Device requires ADB TLS (port " + port + " is TLS-only; use tcpip:5555 or pair first)");
                } else {
                    throw new IOException("Unexpected ADB handshake command: " + AdbProtocol.commandName(pkt.command));
                }
            }

            // Connected! Remove read timeout for multiplexed long-lived streams
            sock.setSoTimeout(0);
            connected.set(true);

            readerThread = new Thread(this::readerLoop, "adb-reader-" + host + ":" + port);
            readerThread.setDaemon(true);
            readerThread.start();
        } catch (IOException | GeneralSecurityException e) {
            close();
            throw e;
        }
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
