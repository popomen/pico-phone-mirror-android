package com.picomirror.media;

import android.media.MediaCodec;
import android.media.MediaFormat;
import android.media.MediaMuxer;
import android.os.SystemClock;

import java.io.ByteArrayOutputStream;
import java.io.FileDescriptor;
import java.io.IOException;
import java.nio.Buffer;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/**
 * Zero-reencode MP4 stream recorder backed by Android {@link MediaMuxer}.
 *
 * Records incoming scrcpy-server H.264 / H.265 Annex-B video packets directly without
 * transcoding (plus Opus audio when supported by the device's MediaMuxer, transparently
 * falling back to video-only if audio track registration fails).
 *
 * Thread-safe across UI thread (start/stop/state), scrcpy video thread, and scrcpy audio thread.
 */
public class StreamMp4Recorder {

    public interface Listener {
        void onRecordingStarted();
        void onRecordingStopped(String displayName, long durationMs, long bytesWritten);
        void onRecordingError(String message);
    }

    private static final int DEFAULT_AUDIO_SAMPLE_RATE = 48_000;
    private static final int DEFAULT_AUDIO_CHANNELS = 2;
    private static final int DEFAULT_OPUS_PRE_SKIP_SAMPLES = 312; // 6.5ms @ 48kHz
    private static final long OPUS_SEEK_PRE_ROLL_NS = 80_000_000L; // 80ms RFC 7845
    private static final long AUDIO_SAME_CLOCK_THRESHOLD_US = 10_000_000L;

    private final Listener listener;
    private final Object lock = new Object();

    // Latest stream metadata (updated even while idle so mid-session recording starts immediately)
    private String videoCodec = "h264";
    private int videoWidth = 0;
    private int videoHeight = 0;

    // Cached video codec-specific config NALUs (normalized with 4-byte 0x00000001 start codes)
    private byte[] cachedAvcSps;
    private byte[] cachedAvcPps;
    private byte[] cachedHevcVps;
    private byte[] cachedHevcSps;
    private byte[] cachedHevcPps;

    // Latest audio metadata & cached RFC 7845 OpusHead
    private String audioCodec = "disabled";
    private int audioSampleRate = DEFAULT_AUDIO_SAMPLE_RATE;
    private int audioChannels = DEFAULT_AUDIO_CHANNELS;
    private byte[] cachedOpusHead;

    // Active recording session state
    private volatile boolean recording = false;
    private MediaMuxer muxer;
    private String activeDisplayName = "";
    private boolean muxerStarted = false;
    private int videoTrackIndex = -1;
    private int audioTrackIndex = -1;

    private long recordingStartWallMs = 0L;
    private long muxerStartWallMs = 0L;
    private long firstVideoPtsUs = -1L;
    private boolean hasRealVideoPtsBase = false;
    private long lastVideoPtsUs = -1L;
    private long firstAudioPtsUs = -1L;
    private long audioStartOffsetUs = 0L;
    private long lastAudioPtsUs = -1L;
    private long bytesWritten = 0L;

    private final MediaCodec.BufferInfo videoBufInfo = new MediaCodec.BufferInfo();
    private final MediaCodec.BufferInfo audioBufInfo = new MediaCodec.BufferInfo();

    public StreamMp4Recorder(Listener listener) {
        this.listener = listener;
    }

    /**
     * Store video codec & dimensions. Safe to call before or during a session.
     * Clears cached SPS/PPS/VPS only when codec or dimensions actually change.
     */
    public void configureVideo(String codec, int width, int height) {
        if (width <= 0 || height <= 0) {
            return;
        }
        synchronized (lock) {
            String normalized = "h265".equalsIgnoreCase(codec) ? "h265" : "h264";
            boolean changed = !normalized.equals(this.videoCodec)
                    || width != this.videoWidth
                    || height != this.videoHeight;

            this.videoCodec = normalized;
            this.videoWidth = width;
            this.videoHeight = height;

            if (changed) {
                clearVideoConfigLocked();
            }
        }
    }

    /**
     * Store audio codec & stream parameters.
     */
    public void configureAudio(String codec, int sampleRate, int channels) {
        synchronized (lock) {
            String normalized = (codec == null) ? "disabled" : codec.toLowerCase();
            boolean changed = !normalized.equals(this.audioCodec)
                    || (sampleRate > 0 && sampleRate != this.audioSampleRate)
                    || ((channels == 1 || channels == 2) && channels != this.audioChannels);

            this.audioCodec = normalized;
            if (sampleRate > 0) {
                this.audioSampleRate = sampleRate;
            }
            if (channels == 1 || channels == 2) {
                this.audioChannels = channels;
            }
            if (changed) {
                this.cachedOpusHead = null;
            }
        }
    }

    /**
     * Begin recording into the given FileDescriptor (e.g. from MediaStore.Video via ParcelFileDescriptor).
     *
     * @return true if recording started; false if already recording or fd is invalid
     */
    public boolean start(FileDescriptor fd, String displayName) throws IOException {
        if (fd == null || !fd.valid()) {
            return false;
        }

        synchronized (lock) {
            if (recording) {
                return false;
            }

            MediaMuxer newMuxer = new MediaMuxer(fd, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);
            this.muxer = newMuxer;
            this.activeDisplayName = (displayName == null) ? "" : displayName;
            this.muxerStarted = false;
            this.videoTrackIndex = -1;
            this.audioTrackIndex = -1;
            this.recordingStartWallMs = SystemClock.elapsedRealtime();
            this.muxerStartWallMs = 0L;
            this.firstVideoPtsUs = -1L;
            this.hasRealVideoPtsBase = false;
            this.lastVideoPtsUs = -1L;
            this.firstAudioPtsUs = -1L;
            this.audioStartOffsetUs = 0L;
            this.lastAudioPtsUs = -1L;
            this.bytesWritten = 0L;
            this.recording = true;
        }

        if (listener != null) {
            listener.onRecordingStarted();
        }
        return true;
    }

    /**
     * Process an incoming video packet from scrcpy.
     * Always caches SPS/PPS/VPS config NALUs even when idle so mid-session recording
     * immediately has valid CSD on the first IDR keyframe.
     */
    public void onVideoPacket(byte[] data, long ptsUs, boolean isConfig, boolean isKeyFrame) {
        if (data == null || data.length == 0) {
            return;
        }

        String errorMsg = null;

        synchronized (lock) {
            boolean isHevc = "h265".equals(videoCodec);

            // Always cache SPS/PPS (AVC) or VPS/SPS/PPS (HEVC) even when not recording
            boolean packetHasConfig = hasConfigNalu(data, isHevc);
            if (isConfig || packetHasConfig) {
                cacheConfigNalusLocked(data, isHevc);
            }

            boolean packetHasVcl = hasVclNalu(data, isHevc);
            if (isConfig && !packetHasVcl) {
                return;
            }

            if (!recording || muxer == null) {
                return;
            }

            boolean key = isKeyFrame || hasIdrNalu(data, isHevc);

            if (!muxerStarted) {
                // Start muxer strictly on the first IDR keyframe once dimensions & CSD are ready
                if (!key || videoWidth <= 0 || videoHeight <= 0 || !hasValidVideoConfigLocked(isHevc)) {
                    return;
                }
                try {
                    startMuxerLocked(isHevc);
                } catch (Throwable t) {
                    errorMsg = "录屏启动失败: " + safeErrorMessage(t);
                    abortMuxerLocked();
                }
            }

            if (errorMsg == null && muxerStarted && videoTrackIndex >= 0 && muxer != null) {
                try {
                    byte[] sampleData = packetHasConfig ? stripConfigNalus(data, isHevc) : data;
                    if (sampleData == null || sampleData.length == 0) {
                        return;
                    }

                    long normPtsUs = normalizeVideoPtsLocked(ptsUs);
                    videoBufInfo.offset = 0;
                    videoBufInfo.size = sampleData.length;
                    videoBufInfo.presentationTimeUs = normPtsUs;
                    videoBufInfo.flags = key ? MediaCodec.BUFFER_FLAG_KEY_FRAME : 0;

                    muxer.writeSampleData(videoTrackIndex, ByteBuffer.wrap(sampleData), videoBufInfo);
                    bytesWritten += sampleData.length;
                } catch (Throwable t) {
                    errorMsg = "录屏写入视频帧失败: " + safeErrorMessage(t);
                    abortMuxerLocked();
                }
            }
        }

        if (errorMsg != null && listener != null) {
            listener.onRecordingError(errorMsg);
        }
    }

    /**
     * Process an incoming audio packet from scrcpy.
     * Never throws or disrupts video recording.
     */
    public void onAudioPacket(byte[] data, long ptsUs, boolean isConfig) {
        if (data == null || data.length == 0) {
            return;
        }

        synchronized (lock) {
            if (isConfig) {
                if (isValidOpusHead(data)) {
                    this.cachedOpusHead = data.clone();
                }
                return;
            }

            if (!recording || !muxerStarted || audioTrackIndex < 0 || muxer == null) {
                return;
            }

            try {
                long normPtsUs = normalizeAudioPtsLocked(ptsUs);
                if (normPtsUs < 0L) {
                    // Frame predates video start on shared clock; skip cleanly
                    return;
                }

                audioBufInfo.offset = 0;
                audioBufInfo.size = data.length;
                audioBufInfo.presentationTimeUs = normPtsUs;
                audioBufInfo.flags = 0;

                muxer.writeSampleData(audioTrackIndex, ByteBuffer.wrap(data), audioBufInfo);
                bytesWritten += data.length;
            } catch (Throwable ignored) {
                // Disable audio track on write failure so video recording stays intact
                audioTrackIndex = -1;
            }
        }
    }

    /**
     * Stop recording (idempotent), finalize & release MediaMuxer, and notify listener.
     */
    public void stop() {
        String name;
        long durationMs;
        long written;
        boolean wasRecording;

        synchronized (lock) {
            wasRecording = recording;
            if (!wasRecording && muxer == null) {
                return;
            }

            recording = false;
            name = activeDisplayName;
            written = bytesWritten;
            durationMs = (written > 0L && recordingStartWallMs > 0L)
                    ? Math.max(1L, SystemClock.elapsedRealtime() - recordingStartWallMs)
                    : 0L;

            MediaMuxer m = this.muxer;
            boolean started = this.muxerStarted;
            this.muxer = null;
            this.muxerStarted = false;
            this.videoTrackIndex = -1;
            this.audioTrackIndex = -1;
            this.recordingStartWallMs = 0L;
            this.muxerStartWallMs = 0L;

            if (m != null) {
                if (started) {
                    try {
                        m.stop();
                    } catch (Throwable ignored) {
                    }
                }
                try {
                    m.release();
                } catch (Throwable ignored) {
                }
            }
        }

        if (wasRecording && listener != null) {
            listener.onRecordingStopped(name, durationMs, written);
        }
    }

    public boolean isRecording() {
        return recording;
    }

    public long getElapsedMs() {
        synchronized (lock) {
            if (!recording || recordingStartWallMs <= 0L) {
                return 0L;
            }
            return Math.max(0L, SystemClock.elapsedRealtime() - recordingStartWallMs);
        }
    }

    /* ---------------------------------------------------------------------- */
    /*  Internal Muxer Setup & Timestamp Normalization (called under lock)    */
    /* ---------------------------------------------------------------------- */

    private void startMuxerLocked(boolean isHevc) {
        MediaFormat videoFormat;
        if (isHevc) {
            videoFormat = MediaFormat.createVideoFormat(
                    MediaFormat.MIMETYPE_VIDEO_HEVC, videoWidth, videoHeight);
            byte[] hevcCsd = buildHevcCsdLocked();
            videoFormat.setByteBuffer("csd-0", ByteBuffer.wrap(hevcCsd));
        } else {
            videoFormat = MediaFormat.createVideoFormat(
                    MediaFormat.MIMETYPE_VIDEO_AVC, videoWidth, videoHeight);
            videoFormat.setByteBuffer("csd-0", ByteBuffer.wrap(cachedAvcSps));
            videoFormat.setByteBuffer("csd-1", ByteBuffer.wrap(cachedAvcPps));
        }

        videoTrackIndex = muxer.addTrack(videoFormat);
        audioTrackIndex = -1;

        // Optionally add Opus audio track; fall back silently to video-only if rejected
        if ("opus".equals(audioCodec)) {
            try {
                byte[] opusHead = (cachedOpusHead != null && isValidOpusHead(cachedOpusHead))
                        ? cachedOpusHead
                        : NativeAudioPlayer.buildOpusHead(
                                audioSampleRate, audioChannels, DEFAULT_OPUS_PRE_SKIP_SAMPLES);
                int headChannels = (opusHead.length >= 10 && opusHead[9] > 0)
                        ? (opusHead[9] & 0xFF)
                        : audioChannels;
                int preSkipSamples = extractOpusPreSkip(opusHead);
                long preSkipNs = (preSkipSamples * 1_000_000_000L) / 48_000L;

                MediaFormat audioFormat = MediaFormat.createAudioFormat(
                        MediaFormat.MIMETYPE_AUDIO_OPUS, audioSampleRate, headChannels);
                audioFormat.setByteBuffer("csd-0", ByteBuffer.wrap(opusHead));
                audioFormat.setByteBuffer("csd-1", leLongBuffer(preSkipNs));
                audioFormat.setByteBuffer("csd-2", leLongBuffer(OPUS_SEEK_PRE_ROLL_NS));

                audioTrackIndex = muxer.addTrack(audioFormat);
            } catch (Throwable ignored) {
                audioTrackIndex = -1;
            }
        }

        muxer.start();
        muxerStarted = true;
        muxerStartWallMs = SystemClock.elapsedRealtime();
    }

    private void abortMuxerLocked() {
        recording = false;
        MediaMuxer m = this.muxer;
        boolean started = this.muxerStarted;
        this.muxer = null;
        this.muxerStarted = false;
        this.videoTrackIndex = -1;
        this.audioTrackIndex = -1;
        this.recordingStartWallMs = 0L;
        this.muxerStartWallMs = 0L;

        if (m != null) {
            if (started) {
                try {
                    m.stop();
                } catch (Throwable ignored) {
                }
            }
            try {
                m.release();
            } catch (Throwable ignored) {
            }
        }
    }

    private long normalizeVideoPtsLocked(long ptsUs) {
        if (firstVideoPtsUs < 0L) {
            if (ptsUs > 0L) {
                firstVideoPtsUs = ptsUs;
                hasRealVideoPtsBase = true;
            } else {
                firstVideoPtsUs = 0L;
                hasRealVideoPtsBase = false;
            }
            lastVideoPtsUs = 0L;
            return 0L;
        }

        if (!hasRealVideoPtsBase && ptsUs > 0L) {
            if (ptsUs > 1_000_000L) {
                long elapsedUs = Math.max(16_666L, (SystemClock.elapsedRealtime() - muxerStartWallMs) * 1000L);
                firstVideoPtsUs = Math.max(0L, ptsUs - elapsedUs);
            } else {
                firstVideoPtsUs = 0L;
            }
            hasRealVideoPtsBase = true;
        }

        long norm;
        if (ptsUs > 0L && ptsUs >= firstVideoPtsUs) {
            norm = ptsUs - firstVideoPtsUs;
        } else {
            long wallUs = Math.max(0L, (SystemClock.elapsedRealtime() - muxerStartWallMs) * 1000L);
            norm = Math.max(wallUs, lastVideoPtsUs + 16_666L);
        }

        if (norm <= lastVideoPtsUs) {
            norm = lastVideoPtsUs + 1_000L;
        }
        lastVideoPtsUs = norm;
        return norm;
    }

    private long normalizeAudioPtsLocked(long ptsUs) {
        if (firstAudioPtsUs < 0L) {
            if (firstVideoPtsUs > 0L && ptsUs > 0L
                    && Math.abs(ptsUs - firstVideoPtsUs) <= AUDIO_SAME_CLOCK_THRESHOLD_US) {
                if (ptsUs < firstVideoPtsUs) {
                    return -1L;
                }
                firstAudioPtsUs = firstVideoPtsUs;
                audioStartOffsetUs = 0L;
            } else {
                firstAudioPtsUs = (ptsUs > 0L) ? ptsUs : 0L;
                audioStartOffsetUs = Math.max(0L, (SystemClock.elapsedRealtime() - muxerStartWallMs) * 1000L);
            }
        }

        long norm;
        if (ptsUs > 0L && ptsUs >= firstAudioPtsUs) {
            norm = audioStartOffsetUs + (ptsUs - firstAudioPtsUs);
        } else {
            norm = (lastAudioPtsUs >= 0L) ? (lastAudioPtsUs + 20_000L) : audioStartOffsetUs;
        }

        if (lastAudioPtsUs >= 0L && norm <= lastAudioPtsUs) {
            norm = lastAudioPtsUs + 20_000L;
        }
        lastAudioPtsUs = norm;
        return norm;
    }

    private void clearVideoConfigLocked() {
        cachedAvcSps = null;
        cachedAvcPps = null;
        cachedHevcVps = null;
        cachedHevcSps = null;
        cachedHevcPps = null;
    }

    private boolean hasValidVideoConfigLocked(boolean isHevc) {
        if (isHevc) {
            return cachedHevcVps != null && cachedHevcSps != null && cachedHevcPps != null;
        }
        return cachedAvcSps != null && cachedAvcPps != null;
    }

    private byte[] buildHevcCsdLocked() {
        int len = cachedHevcVps.length + cachedHevcSps.length + cachedHevcPps.length;
        byte[] out = new byte[len];
        int pos = 0;
        System.arraycopy(cachedHevcVps, 0, out, pos, cachedHevcVps.length);
        pos += cachedHevcVps.length;
        System.arraycopy(cachedHevcSps, 0, out, pos, cachedHevcSps.length);
        pos += cachedHevcSps.length;
        System.arraycopy(cachedHevcPps, 0, out, pos, cachedHevcPps.length);
        return out;
    }

    /* ---------------------------------------------------------------------- */
    /*  Annex-B NALU & Opus Helpers                                           */
    /* ---------------------------------------------------------------------- */

    private void cacheConfigNalusLocked(byte[] data, boolean isHevc) {
        int cur = findNextStartCode(data, 0);
        while (cur >= 0 && cur < data.length) {
            int scLen = startCodeLen(data, cur);
            int hdrIdx = cur + scLen;
            int next = findNextStartCode(data, hdrIdx);
            int end = (next < 0) ? data.length : next;

            if (hdrIdx < end) {
                int payloadLen = end - hdrIdx;
                if (isHevc) {
                    int type = (data[hdrIdx] >> 1) & 0x3F;
                    if (type == 32) {
                        cachedHevcVps = wrapWith4ByteStartCode(data, hdrIdx, payloadLen);
                    } else if (type == 33) {
                        cachedHevcSps = wrapWith4ByteStartCode(data, hdrIdx, payloadLen);
                    } else if (type == 34) {
                        cachedHevcPps = wrapWith4ByteStartCode(data, hdrIdx, payloadLen);
                    }
                } else {
                    int type = data[hdrIdx] & 0x1F;
                    if (type == 7) {
                        cachedAvcSps = wrapWith4ByteStartCode(data, hdrIdx, payloadLen);
                    } else if (type == 8) {
                        cachedAvcPps = wrapWith4ByteStartCode(data, hdrIdx, payloadLen);
                    }
                }
            }
            cur = next;
        }
    }

    private static byte[] stripConfigNalus(byte[] data, boolean isHevc) {
        int cur = findNextStartCode(data, 0);
        if (cur < 0) {
            return data;
        }
        ByteArrayOutputStream baos = new ByteArrayOutputStream(data.length);
        while (cur >= 0 && cur < data.length) {
            int scLen = startCodeLen(data, cur);
            int hdrIdx = cur + scLen;
            int next = findNextStartCode(data, hdrIdx);
            int end = (next < 0) ? data.length : next;
            if (hdrIdx < end && !isConfigNaluHeader(data[hdrIdx], isHevc)) {
                baos.write(data, cur, end - cur);
            }
            cur = next;
        }
        return baos.toByteArray();
    }

    private static byte[] wrapWith4ByteStartCode(byte[] src, int offset, int length) {
        byte[] out = new byte[4 + length];
        out[0] = 0;
        out[1] = 0;
        out[2] = 0;
        out[3] = 1;
        System.arraycopy(src, offset, out, 4, length);
        return out;
    }

    private static boolean hasConfigNalu(byte[] data, boolean isHevc) {
        int i = 0;
        while (i <= data.length - 4) {
            int startLen = startCodeLen(data, i);
            if (startLen > 0) {
                int hdrIdx = i + startLen;
                if (hdrIdx < data.length && isConfigNaluHeader(data[hdrIdx], isHevc)) {
                    return true;
                }
                i = hdrIdx;
            } else {
                i++;
            }
        }
        return false;
    }

    private static boolean hasIdrNalu(byte[] data, boolean isHevc) {
        int i = 0;
        while (i <= data.length - 4) {
            int startLen = startCodeLen(data, i);
            if (startLen > 0) {
                int hdrIdx = i + startLen;
                if (hdrIdx < data.length) {
                    if (isHevc) {
                        int type = (data[hdrIdx] >> 1) & 0x3F;
                        if (type == 19 || type == 20 || type == 21) return true;
                    } else {
                        int type = data[hdrIdx] & 0x1F;
                        if (type == 5) return true;
                    }
                }
                i = hdrIdx;
            } else {
                i++;
            }
        }
        return false;
    }

    private static boolean hasVclNalu(byte[] data, boolean isHevc) {
        int i = 0;
        while (i <= data.length - 4) {
            int startLen = startCodeLen(data, i);
            if (startLen > 0) {
                int hdrIdx = i + startLen;
                if (hdrIdx < data.length) {
                    if (isHevc) {
                        int type = (data[hdrIdx] >> 1) & 0x3F;
                        if (type <= 31) return true;
                    } else {
                        int type = data[hdrIdx] & 0x1F;
                        if (type >= 1 && type <= 5) return true;
                    }
                }
                i = hdrIdx;
            } else {
                i++;
            }
        }
        return false;
    }

    private static boolean isConfigNaluHeader(byte hdr, boolean isHevc) {
        if (isHevc) {
            int type = (hdr >> 1) & 0x3F;
            return type == 32 || type == 33 || type == 34;
        }
        int type = hdr & 0x1F;
        return type == 7 || type == 8;
    }

    private static int startCodeLen(byte[] data, int i) {
        if (i + 3 < data.length && data[i] == 0 && data[i + 1] == 0 && data[i + 2] == 0 && data[i + 3] == 1) {
            return 4;
        }
        if (i + 2 < data.length && data[i] == 0 && data[i + 1] == 0 && data[i + 2] == 1) {
            return 3;
        }
        return 0;
    }

    private static int findNextStartCode(byte[] data, int from) {
        for (int i = from; i <= data.length - 3; i++) {
            if (startCodeLen(data, i) > 0) {
                return i;
            }
        }
        return -1;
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

    private static int extractOpusPreSkip(byte[] opusHead) {
        if (opusHead == null || opusHead.length < 12) {
            return DEFAULT_OPUS_PRE_SKIP_SAMPLES;
        }
        return (opusHead[10] & 0xFF) | ((opusHead[11] & 0xFF) << 8);
    }

    private static ByteBuffer leLongBuffer(long value) {
        ByteBuffer buf = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN);
        buf.putLong(value);
        ((Buffer) buf).flip();
        return buf;
    }

    private static String safeErrorMessage(Throwable t) {
        if (t == null) return "unknown error";
        String msg = t.getMessage();
        return (msg != null && !msg.isEmpty()) ? msg : t.getClass().getSimpleName();
    }
}
