package com.picomirror.media;

import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioTrack;
import android.media.MediaCodec;
import android.media.MediaFormat;

import java.nio.Buffer;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Arrays;

/**
 * Low-latency native Android audio player supporting:
 * 1. Opus (48kHz stereo) decoded via Android MediaCodec ("audio/opus") with RFC 7845
 *    19-byte OpusHead (csd-0) + pre-skip (csd-1) + seek pre-roll (csd-2) -> AudioTrack
 * 2. RAW PCM S16LE direct passthrough -> AudioTrack (PERFORMANCE_MODE_LOW_LATENCY)
 *
 * Thread-safe lifecycle with instant click-free mute/unmute and leak-free release().
 */
public class NativeAudioPlayer {

    private static final int DEFAULT_SAMPLE_RATE = 48_000;
    private static final int DEFAULT_CHANNELS = 2;
    private static final int DEFAULT_PRE_SKIP_SAMPLES = 312; // 6.5ms @ 48kHz
    private static final long SEEK_PRE_ROLL_NS = 80_000_000L; // 80ms RFC 7845 standard

    private static final long DEQUEUE_INPUT_TIMEOUT_US = 8_000L;
    private static final long DEQUEUE_OUTPUT_TIMEOUT_US = 10_000L;
    private static final long DRAIN_JOIN_TIMEOUT_MS = 300L;

    private final Object audioLock = new Object();

    private String codecMode = "disabled"; // "opus" | "raw" | "disabled"
    private int sampleRate = DEFAULT_SAMPLE_RATE;
    private int channels = DEFAULT_CHANNELS;

    private AudioTrack audioTrack;
    private MediaCodec opusDecoder;
    private Thread drainThread;
    private byte[] activeOpusHead;

    private volatile boolean drainRunning = false;
    private volatile boolean muted = false;
    private volatile boolean released = false;

    private long lastPtsUs = 0L;

    public NativeAudioPlayer() {
    }

    /**
     * Configure the audio pipeline from scrcpy Audio Meta.
     *
     * @param codec      "opus", "raw", or "disabled"
     * @param sampleRate sample rate in Hz (typically 48000)
     * @param channels   channel count (typically 2)
     */
    public void configure(String codec, int sampleRate, int channels) {
        synchronized (audioLock) {
            if (released) {
                return;
            }
            stopPipelineLocked();

            String mode = (codec == null) ? "disabled" : codec.toLowerCase();
            if (!"opus".equals(mode) && !"raw".equals(mode)) {
                this.codecMode = "disabled";
                return;
            }

            this.codecMode = mode;
            this.sampleRate = (sampleRate > 0) ? sampleRate : DEFAULT_SAMPLE_RATE;
            this.channels = (channels == 1) ? 1 : DEFAULT_CHANNELS;
            this.lastPtsUs = 0L;

            if (!initAudioTrackLocked(this.sampleRate, this.channels)) {
                this.codecMode = "disabled";
                return;
            }

            if ("opus".equals(mode)) {
                byte[] defaultHead = buildOpusHead(this.sampleRate, this.channels, DEFAULT_PRE_SKIP_SAMPLES);
                if (!initOpusDecoderLocked(defaultHead)) {
                    stopPipelineLocked();
                    this.codecMode = "disabled";
                }
            }
        }
    }

    /**
     * Queue an incoming audio packet from scrcpy-server 5.1.
     */
    public void queuePacket(byte[] data, long ptsUs, boolean isConfig) {
        if (data == null || data.length == 0) {
            return;
        }

        synchronized (audioLock) {
            if (released || "disabled".equals(codecMode)) {
                return;
            }

            if ("raw".equals(codecMode)) {
                if (isConfig || audioTrack == null) {
                    return;
                }
                if (!muted) {
                    writePcmLocked(data, data.length);
                }
                return;
            }

            // Opus mode
            if (isConfig) {
                if (isValidOpusHead(data) && !Arrays.equals(activeOpusHead, data)) {
                    stopOpusDecoderLocked();
                    initOpusDecoderLocked(data.clone());
                }
                return;
            }

            if (opusDecoder == null) {
                return;
            }

            try {
                int inIndex = opusDecoder.dequeueInputBuffer(DEQUEUE_INPUT_TIMEOUT_US);
                if (inIndex < 0) {
                    return;
                }
                ByteBuffer inBuf = opusDecoder.getInputBuffer(inIndex);
                if (inBuf == null) {
                    return;
                }
                ((Buffer) inBuf).clear();
                if (data.length > inBuf.capacity()) {
                    opusDecoder.queueInputBuffer(inIndex, 0, 0, 0L, 0);
                    return;
                }
                inBuf.put(data);
                long ts = (ptsUs > 0L) ? ptsUs : (lastPtsUs += 20_000L);
                lastPtsUs = ts;
                opusDecoder.queueInputBuffer(inIndex, 0, data.length, ts, 0);
            } catch (Exception ignored) {
                // Skip transient malformed packet cleanly
            }
        }
    }

    public void setMuted(boolean muted) {
        this.muted = muted;
        synchronized (audioLock) {
            if (audioTrack != null && audioTrack.getState() == AudioTrack.STATE_INITIALIZED) {
                try {
                    audioTrack.setVolume(muted ? 0.0f : 1.0f);
                } catch (Exception ignored) {
                }
            }
        }
    }

    public boolean isMuted() {
        return muted;
    }

    /**
     * Stop and permanently release AudioTrack and MediaCodec resources.
     */
    public void release() {
        synchronized (audioLock) {
            released = true;
            stopPipelineLocked();
            codecMode = "disabled";
        }
    }

    private boolean initAudioTrackLocked(int rate, int ch) {
        int channelMask = (ch == 1)
                ? AudioFormat.CHANNEL_OUT_MONO
                : AudioFormat.CHANNEL_OUT_STEREO;
        int minBuf = AudioTrack.getMinBufferSize(rate, channelMask, AudioFormat.ENCODING_PCM_16BIT);
        if (minBuf <= 0) {
            return false;
        }
        // Target ~80ms ring buffer (absorbs Wi-Fi bursts without crackles while capping worst-case lag)
        int targetBuf = rate * ch * 2 * 80 / 1000;
        int bufferBytes = Math.max(minBuf * 2, targetBuf);

        AudioAttributes attrs = new AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_UNKNOWN)
                .build();
        AudioFormat format = new AudioFormat.Builder()
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setSampleRate(rate)
                .setChannelMask(channelMask)
                .build();

        try {
            AudioTrack track = new AudioTrack.Builder()
                    .setAudioAttributes(attrs)
                    .setAudioFormat(format)
                    .setBufferSizeInBytes(bufferBytes)
                    .setTransferMode(AudioTrack.MODE_STREAM)
                    .setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY)
                    .build();

            if (track.getState() != AudioTrack.STATE_INITIALIZED) {
                track.release();
                return false;
            }
            track.setVolume(muted ? 0.0f : 1.0f);
            track.play();
            this.audioTrack = track;
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    private boolean initOpusDecoderLocked(byte[] opusHead) {
        MediaCodec codec = null;
        try {
            int headChannels = (opusHead.length >= 10 && opusHead[9] > 0) ? (opusHead[9] & 0xFF) : this.channels;
            int preSkipSamples = extractPreSkipSamples(opusHead);
            long preSkipNs = (preSkipSamples * 1_000_000_000L) / 48_000L;

            MediaFormat format = MediaFormat.createAudioFormat(
                    MediaFormat.MIMETYPE_AUDIO_OPUS,
                    this.sampleRate,
                    headChannels
            );
            format.setByteBuffer("csd-0", ByteBuffer.wrap(opusHead));
            format.setByteBuffer("csd-1", leLongBuffer(preSkipNs));
            format.setByteBuffer("csd-2", leLongBuffer(SEEK_PRE_ROLL_NS));

            codec = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_AUDIO_OPUS);
            codec.configure(format, null, null, 0);
            codec.start();

            this.opusDecoder = codec;
            this.activeOpusHead = opusHead;

            startDrainThreadLocked(codec);
            return true;
        } catch (Exception e) {
            if (codec != null) {
                try {
                    codec.release();
                } catch (Exception ignored) {
                }
            }
            this.opusDecoder = null;
            return false;
        }
    }

    private void startDrainThreadLocked(final MediaCodec codec) {
        drainRunning = true;
        Thread t = new Thread(() -> drainOpusLoop(codec), "PicoAudioDrain");
        t.setPriority(Thread.MAX_PRIORITY - 2);
        drainThread = t;
        t.start();
    }

    private void drainOpusLoop(MediaCodec codec) {
        MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
        byte[] pcmScratch = new byte[8192];

        while (drainRunning && !released) {
            try {
                int outIndex = codec.dequeueOutputBuffer(info, DEQUEUE_OUTPUT_TIMEOUT_US);
                if (outIndex >= 0) {
                    try {
                        if (info.size > 0 && !muted) {
                            ByteBuffer outBuf = codec.getOutputBuffer(outIndex);
                            if (outBuf != null) {
                                ((Buffer) outBuf).position(info.offset);
                                ((Buffer) outBuf).limit(info.offset + info.size);
                                if (pcmScratch.length < info.size) {
                                    pcmScratch = new byte[info.size];
                                }
                                outBuf.get(pcmScratch, 0, info.size);
                                AudioTrack track = this.audioTrack;
                                if (track != null && drainRunning && !released) {
                                    track.write(pcmScratch, 0, info.size, AudioTrack.WRITE_NON_BLOCKING);
                                }
                            }
                        }
                    } finally {
                        codec.releaseOutputBuffer(outIndex, false);
                    }
                } else if (outIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    MediaFormat outFmt = codec.getOutputFormat();
                    int outRate = outFmt.containsKey(MediaFormat.KEY_SAMPLE_RATE)
                            ? outFmt.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                            : this.sampleRate;
                    int outCh = outFmt.containsKey(MediaFormat.KEY_CHANNEL_COUNT)
                            ? outFmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                            : this.channels;
                    if (outRate != this.sampleRate || outCh != this.channels) {
                        synchronized (audioLock) {
                            if (drainRunning && !released) {
                                releaseAudioTrackLocked();
                                this.sampleRate = outRate;
                                this.channels = outCh;
                                initAudioTrackLocked(outRate, outCh);
                            }
                        }
                    }
                }
            } catch (IllegalStateException e) {
                if (!drainRunning || released) {
                    break;
                }
                break;
            } catch (Exception e) {
                if (!drainRunning || released) {
                    break;
                }
                break;
            }
        }
    }

    private void writePcmLocked(byte[] pcm, int len) {
        if (audioTrack == null || len <= 0) return;
        try {
            audioTrack.write(pcm, 0, len, AudioTrack.WRITE_NON_BLOCKING);
        } catch (Exception ignored) {
        }
    }

    private void stopOpusDecoderLocked() {
        drainRunning = false;
        Thread t = drainThread;
        drainThread = null;
        if (t != null && t != Thread.currentThread()) {
            t.interrupt();
            try {
                t.join(DRAIN_JOIN_TIMEOUT_MS);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
        }

        MediaCodec codec = opusDecoder;
        opusDecoder = null;
        activeOpusHead = null;
        if (codec != null) {
            try {
                codec.stop();
            } catch (Exception ignored) {
            }
            try {
                codec.release();
            } catch (Exception ignored) {
            }
        }
    }

    private void releaseAudioTrackLocked() {
        AudioTrack track = audioTrack;
        audioTrack = null;
        if (track != null) {
            try {
                track.pause();
                track.flush();
                track.stop();
            } catch (Exception ignored) {
            }
            try {
                track.release();
            } catch (Exception ignored) {
            }
        }
    }

    private void stopPipelineLocked() {
        stopOpusDecoderLocked();
        releaseAudioTrackLocked();
    }

    /**
     * Build a standard RFC 7845 19-byte OpusHead header.
     */
    public static byte[] buildOpusHead(int sampleRate, int channels, int preSkipSamples) {
        ByteBuffer buf = ByteBuffer.allocate(19).order(ByteOrder.LITTLE_ENDIAN);
        buf.put((byte) 'O');
        buf.put((byte) 'p');
        buf.put((byte) 'u');
        buf.put((byte) 's');
        buf.put((byte) 'H');
        buf.put((byte) 'e');
        buf.put((byte) 'a');
        buf.put((byte) 'd');
        buf.put((byte) 1); // Version
        buf.put((byte) (channels & 0xFF));
        buf.putShort((short) (preSkipSamples & 0xFFFF));
        buf.putInt(sampleRate);
        buf.putShort((short) 0); // Output gain
        buf.put((byte) 0); // Channel mapping family 0
        return buf.array();
    }

    private static boolean isValidOpusHead(byte[] data) {
        return data != null
                && data.length >= 19
                && data[0] == 'O'
                && data[1] == 'p'
                && data[2] == 'u'
                && data[3] == 's'
                && data[4] == 'H'
                && data[5] == 'e'
                && data[6] == 'a'
                && data[7] == 'd';
    }

    private static int extractPreSkipSamples(byte[] opusHead) {
        if (opusHead == null || opusHead.length < 12) {
            return DEFAULT_PRE_SKIP_SAMPLES;
        }
        return (opusHead[10] & 0xFF) | ((opusHead[11] & 0xFF) << 8);
    }

    private static ByteBuffer leLongBuffer(long value) {
        ByteBuffer buf = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN);
        buf.putLong(value);
        ((Buffer) buf).flip();
        return buf;
    }
}
