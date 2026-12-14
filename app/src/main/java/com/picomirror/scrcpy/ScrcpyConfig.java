package com.picomirror.scrcpy;

/**
 * Immutable mirror session configuration passed to {@link ScrcpyClient}.
 */
public final class ScrcpyConfig {

    public static final int DEFAULT_PORT = 5555;
    public static final int DEFAULT_MAX_SIZE = 1280;
    public static final int DEFAULT_MAX_FPS = 60;
    public static final int DEFAULT_BIT_RATE = 8_000_000;
    public static final String DEFAULT_VIDEO_CODEC = "h264";
    public static final boolean DEFAULT_AUDIO_ENABLED = true;
    public static final String DEFAULT_AUDIO_CODEC = "opus";
    public static final boolean DEFAULT_STAY_AWAKE = true;
    public static final boolean DEFAULT_TURN_SCREEN_OFF = false;

    public final String host;
    public final int port;
    public final int maxSize;
    public final int maxFps;
    public final int bitRate;
    public final String videoCodec;    // "h264" | "h265"
    public final boolean audioEnabled;
    public final String audioCodec;    // "opus" | "raw"
    public final boolean stayAwake;
    public final boolean turnScreenOff;

    public ScrcpyConfig(
            String host,
            int port,
            int maxSize,
            int maxFps,
            int bitRate,
            String videoCodec,
            boolean audioEnabled,
            String audioCodec,
            boolean stayAwake,
            boolean turnScreenOff
    ) {
        if (host == null || host.trim().isEmpty()) {
            throw new IllegalArgumentException("host must not be empty");
        }
        this.host = host.trim();
        this.port = (port >= 1 && port <= 65535) ? port : DEFAULT_PORT;
        this.maxSize = Math.max(0, maxSize);
        this.maxFps = Math.max(0, maxFps);
        this.bitRate = bitRate > 0 ? bitRate : DEFAULT_BIT_RATE;
        this.videoCodec = "h265".equalsIgnoreCase(videoCodec) ? "h265" : "h264";
        this.audioEnabled = audioEnabled;
        this.audioCodec = "raw".equalsIgnoreCase(audioCodec) ? "raw" : "opus";
        this.stayAwake = stayAwake;
        this.turnScreenOff = turnScreenOff;
    }

    public static Builder builder(String host) {
        return new Builder(host);
    }

    public static final class Builder {
        private final String host;
        private int port = DEFAULT_PORT;
        private int maxSize = DEFAULT_MAX_SIZE;
        private int maxFps = DEFAULT_MAX_FPS;
        private int bitRate = DEFAULT_BIT_RATE;
        private String videoCodec = DEFAULT_VIDEO_CODEC;
        private boolean audioEnabled = DEFAULT_AUDIO_ENABLED;
        private String audioCodec = DEFAULT_AUDIO_CODEC;
        private boolean stayAwake = DEFAULT_STAY_AWAKE;
        private boolean turnScreenOff = DEFAULT_TURN_SCREEN_OFF;

        public Builder(String host) {
            this.host = host;
        }

        public Builder port(int port) {
            this.port = port;
            return this;
        }

        public Builder maxSize(int maxSize) {
            this.maxSize = maxSize;
            return this;
        }

        public Builder maxFps(int maxFps) {
            this.maxFps = maxFps;
            return this;
        }

        public Builder bitRate(int bitRate) {
            this.bitRate = bitRate;
            return this;
        }

        public Builder videoCodec(String videoCodec) {
            this.videoCodec = videoCodec;
            return this;
        }

        public Builder audioEnabled(boolean audioEnabled) {
            this.audioEnabled = audioEnabled;
            return this;
        }

        public Builder audioCodec(String audioCodec) {
            this.audioCodec = audioCodec;
            return this;
        }

        public Builder stayAwake(boolean stayAwake) {
            this.stayAwake = stayAwake;
            return this;
        }

        public Builder turnScreenOff(boolean turnScreenOff) {
            this.turnScreenOff = turnScreenOff;
            return this;
        }

        public ScrcpyConfig build() {
            return new ScrcpyConfig(
                    host, port, maxSize, maxFps, bitRate,
                    videoCodec, audioEnabled, audioCodec, stayAwake, turnScreenOff
            );
        }
    }
}
