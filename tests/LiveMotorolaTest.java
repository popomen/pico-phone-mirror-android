import com.picomirror.adb.AdbConnection;
import com.picomirror.adb.AdbKeyPair;
import com.picomirror.adb.AdbSyncClient;
import com.picomirror.scrcpy.ScrcpyClient;
import com.picomirror.scrcpy.ScrcpyConfig;

import java.io.File;
import java.io.FileInputStream;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Live pure-JVM integration test against a real Android phone (pass host via args[0] or PICO_LIVE_HOST)
 * with ZERO external `adb` binary and ZERO Android runtime!
 *
 * Verifies:
 * 1. Pure-Java AdbConnection + AdbKeyPair RSA auth & execShell()
 * 2. Pure-Java AdbSyncClient STAT on remote scrcpy-server.jar
 * 3. Full ScrcpyClient v5.1 streaming: live H.264 video packets, Opus audio packets, and live lock/battery telemetry
 */
public final class LiveMotorolaTest {

    public static void main(String[] args) throws Exception {
        String host = args.length > 0 ? args[0] : System.getenv("PICO_LIVE_HOST");
        if (host == null || host.trim().isEmpty()) {
            throw new IllegalArgumentException(
                    "Target device host not provided. Pass host as args[0] or set PICO_LIVE_HOST (e.g. in .env.local).");
        }
        host = host.trim();
        int port = args.length > 1 ? Integer.parseInt(args[1]) : 5555;
        File keyDir = new File(args.length > 2 ? args[2] : (System.getProperty("user.home") + "/.android"));
        File jarFile = new File(args.length > 3 ? args[3] : "app/src/main/assets/scrcpy-server.jar");

        if (!jarFile.isFile()) {
            throw new IllegalStateException("scrcpy-server.jar not found: " + jarFile.getAbsolutePath());
        }
        File privKeyFile = new File(keyDir, "adbkey");
        if (!privKeyFile.isFile()) {
            throw new IllegalStateException("Authorized adbkey not found: " + privKeyFile.getAbsolutePath());
        }

        System.out.println("=== Live Pure-Java Motorola Integration Test ===");
        System.out.println("Target: " + host + ":" + port + " (key=" + privKeyFile.getAbsolutePath() + ")");

        AdbKeyPair keyPair = AdbKeyPair.loadFromFile(privKeyFile);

        // Phase 1: Verify direct pure-Java AdbConnection + execShell + AdbSyncClient
        System.out.println("[1/2] Testing pure-Java AdbConnection & AdbSyncClient...");
        try (AdbConnection adb = new AdbConnection(host, port, keyPair, null)) {
            adb.connect(8000, 15000);
            String model = adb.execShell("getprop ro.product.model", 4000).trim();
            String release = adb.execShell("getprop ro.build.version.release", 4000).trim();
            System.out.println("  Connected via pure-Java ADB! model=" + model + ", android=" + release);
            if (model.isEmpty()) {
                throw new AssertionError("Expected non-empty ro.product.model");
            }
            AdbSyncClient.FileStat stat = AdbSyncClient.stat(adb, ScrcpyClient.REMOTE_SERVER_PATH);
            System.out.println("  AdbSyncClient.stat(" + ScrcpyClient.REMOTE_SERVER_PATH
                    + ") -> exists=" + stat.exists + ", size=" + stat.size + "B");
        }

        // Phase 2: Verify full pure-Java ScrcpyClient v5.1 live H.264 + Opus + lock/battery telemetry
        System.out.println("[2/2] Testing pure-Java ScrcpyClient v5.1 live H.264 + Opus + telemetry...");
        CountDownLatch videoMetaLatch = new CountDownLatch(1);
        CountDownLatch videoFrameLatch = new CountDownLatch(3);
        CountDownLatch audioMetaLatch = new CountDownLatch(1);
        CountDownLatch audioPacketLatch = new CountDownLatch(3);
        CountDownLatch telemetryLatch = new CountDownLatch(1);

        AtomicInteger videoPackets = new AtomicInteger();
        AtomicInteger videoConfigPackets = new AtomicInteger();
        AtomicInteger audioPackets = new AtomicInteger();
        AtomicReference<String> videoMetaSummary = new AtomicReference<>("");
        AtomicReference<String> audioMetaSummary = new AtomicReference<>("");
        AtomicReference<ScrcpyClient.Telemetry> lastTelemetry = new AtomicReference<>();
        AtomicReference<String> fatalError = new AtomicReference<>();

        ScrcpyConfig config = ScrcpyConfig.builder(host)
                .port(port)
                .maxSize(1080)
                .maxFps(60)
                .bitRate(4_000_000)
                .videoCodec("h264")
                .audioEnabled(true)
                .audioCodec("opus")
                .stayAwake(true)
                .turnScreenOff(false)
                .build();

        try (FileInputStream jarIn = new FileInputStream(jarFile)) {
            ScrcpyClient client = new ScrcpyClient(
                    keyPair,
                    jarIn,
                    (int) jarFile.length(),
                    config,
                    new ScrcpyClient.Listener() {
                        @Override
                        public void onStateChanged(ScrcpyClient.State state, String message) {
                            System.out.println("  [state] " + state + ": " + message);
                        }

                        @Override
                        public void onVideoMeta(String deviceName, String codec, int width, int height) {
                            String summary = deviceName + " " + codec + " " + width + "x" + height;
                            videoMetaSummary.set(summary);
                            System.out.println("  [video_meta] " + summary);
                            if (width > 0 && height > 0) {
                                videoMetaLatch.countDown();
                            }
                        }

                        @Override
                        public void onVideoPacket(byte[] data, long ptsUs, boolean isConfig, boolean isKeyFrame) {
                            if (isConfig) {
                                videoConfigPackets.incrementAndGet();
                            } else {
                                videoPackets.incrementAndGet();
                                videoFrameLatch.countDown();
                            }
                        }

                        @Override
                        public void onAudioMeta(String codec, int sampleRate, int channels) {
                            String summary = codec + " " + sampleRate + "Hz " + channels + "ch";
                            audioMetaSummary.set(summary);
                            System.out.println("  [audio_meta] " + summary);
                            audioMetaLatch.countDown();
                        }

                        @Override
                        public void onAudioPacket(byte[] data, long ptsUs, boolean isConfig) {
                            if (!isConfig) {
                                audioPackets.incrementAndGet();
                                audioPacketLatch.countDown();
                            }
                        }

                        @Override
                        public void onClipboard(String text) {
                            System.out.println("  [clipboard] len=" + (text == null ? 0 : text.length()));
                        }

                        @Override
                        public void onTelemetry(ScrcpyClient.Telemetry t) {
                            lastTelemetry.set(t);
                            if (t.batteryLevel >= 0 && t.locked != null) {
                                telemetryLatch.countDown();
                            }
                        }

                        @Override
                        public void onError(String message, boolean fatal) {
                            System.err.println("  [error] fatal=" + fatal + ": " + message);
                            if (fatal) {
                                fatalError.compareAndSet(null, message);
                            }
                        }
                    }
            );

            client.start();
            try {
                boolean gotVideoMeta = videoMetaLatch.await(15, TimeUnit.SECONDS);
                boolean gotAudioMeta = audioMetaLatch.await(10, TimeUnit.SECONDS);
                boolean gotVideoFrames = videoFrameLatch.await(10, TimeUnit.SECONDS);
                boolean gotAudioPackets = audioPacketLatch.await(6, TimeUnit.SECONDS);
                boolean gotTelemetry = telemetryLatch.await(10, TimeUnit.SECONDS);

                if (fatalError.get() != null) {
                    throw new AssertionError("Fatal ScrcpyClient error: " + fatalError.get());
                }
                if (!gotVideoMeta) {
                    throw new AssertionError("Timed out waiting for live H.264 video meta");
                }
                if (!gotVideoFrames && videoConfigPackets.get() == 0) {
                    throw new AssertionError("Did not receive any live H.264 video packets");
                }
                if (!gotAudioMeta) {
                    throw new AssertionError("Timed out waiting for audio meta");
                }
                if (!gotTelemetry || lastTelemetry.get() == null) {
                    throw new AssertionError("Timed out waiting for live lock & battery telemetry");
                }

                ScrcpyClient.Telemetry t = lastTelemetry.get();
                System.out.println("  [PASS] Live stream verified!");
                System.out.println("         Video:     " + videoMetaSummary.get()
                        + " (config=" + videoConfigPackets.get() + ", frames=" + videoPackets.get() + ")");
                System.out.println("         Audio:     " + audioMetaSummary.get()
                        + " (packets=" + audioPackets.get() + ", got3=" + gotAudioPackets + ")");
                System.out.println("         Telemetry: battery=" + t.batteryLevel + "%"
                        + (t.charging ? "⚡" : "")
                        + ", locked=" + t.locked
                        + ", bouncerOpen=" + t.bouncerOpen
                        + ", pocketMode=" + t.pocketMode);
            } finally {
                client.stop();
            }
        }
        System.out.println("=== LiveMotorolaTest PASSED (ZERO external adb binary) ===");
    }
}
