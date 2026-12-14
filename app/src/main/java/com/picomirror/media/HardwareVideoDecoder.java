package com.picomirror.media;

import android.media.MediaCodec;
import android.media.MediaFormat;
import android.os.Build;
import android.view.Surface;

import java.nio.Buffer;
import java.nio.ByteBuffer;

/**
 * Zero-copy hardware-accelerated Android MediaCodec video decoder rendering directly
 * onto a Surface (TextureView / SurfaceView).
 *
 * Supports H.264 (video/avc) and H.265 (video/hevc) Annex-B streams from scrcpy-server 5.1:
 * - Configures KEY_LOW_LATENCY=1 (API 30+) and KEY_PRIORITY=0 for minimal XR glass-to-glass lag
 * - Caches SPS/PPS/VPS config packets and prepends/submits codec config on configure & rotation
 * - Waits for first IDR keyframe after configure/reconfigure to prevent corruption
 * - Drains output buffers immediately on a dedicated high-priority thread with zero-copy render
 * - Handles dynamic rotation/resolution changes and late Surface attachment cleanly without leaks
 */
public class HardwareVideoDecoder {

    public interface Listener {
        void onFrameRendered();
        void onError(String msg);
    }

    private static final long DEQUEUE_INPUT_TIMEOUT_US = 10_000L;
    private static final long DEQUEUE_OUTPUT_TIMEOUT_US = 10_000L;
    private static final long DRAIN_JOIN_TIMEOUT_MS = 300L;

    private final Listener listener;
    private final Object codecLock = new Object();

    private Surface surface;
    private String codecName = "h264";
    private String mimeType = MediaFormat.MIMETYPE_VIDEO_AVC;
    private int width = 0;
    private int height = 0;

    private MediaCodec mediaCodec;
    private Thread drainThread;
    private volatile boolean drainRunning = false;
    private volatile boolean released = false;

    private byte[] cachedConfig;
    private boolean configSubmitted = false;
    private boolean waitingForKeyframe = true;

    // Cache latest keyframe arriving before Surface becomes ready so first frame appears instantly
    private byte[] pendingKeyframeData;
    private long pendingKeyframePtsUs;

    private long lastSubmittedPtsUs = 0L;
    private int consecutiveErrors = 0;

    public HardwareVideoDecoder(Listener listener) {
        this.listener = listener;
    }

    /**
     * Attach or update the output rendering Surface.
     * Safe to call either before or after {@link #configure(String, int, int)}.
     * Passing null stops decoding without releasing cached configuration so a new
     * Surface can seamlessly resume decoding.
     */
    public void setSurface(Surface newSurface) {
        synchronized (codecLock) {
            if (released) {
                return;
            }
            if (this.surface == newSurface) {
                return;
            }
            this.surface = newSurface;

            if (newSurface == null || !newSurface.isValid()) {
                stopCodecLocked();
                return;
            }

            if (width > 0 && height > 0) {
                startOrReconfigureLocked();
            }
        }
    }

    /**
     * Configure or dynamically reconfigure the decoder for codec and dimensions.
     *
     * @param codec  "h264" or "h265"
     * @param width  video width in pixels
     * @param height video height in pixels
     */
    public void configure(String codec, int width, int height) {
        if (width <= 0 || height <= 0) {
            return;
        }
        synchronized (codecLock) {
            if (released) {
                return;
            }

            String normalizedCodec = "h265".equalsIgnoreCase(codec) ? "h265" : "h264";
            String nextMime = "h265".equals(normalizedCodec)
                    ? MediaFormat.MIMETYPE_VIDEO_HEVC
                    : MediaFormat.MIMETYPE_VIDEO_AVC;

            boolean codecChanged = !normalizedCodec.equals(this.codecName);
            boolean sizeChanged = (width != this.width || height != this.height);

            this.codecName = normalizedCodec;
            this.mimeType = nextMime;
            this.width = width;
            this.height = height;

            if (codecChanged || sizeChanged) {
                // SPS encodes exact frame dimensions; clear stale config on codec or rotation/size change
                this.cachedConfig = null;
                this.pendingKeyframeData = null;
            }

            if (this.surface != null && this.surface.isValid()) {
                if (this.mediaCodec == null || codecChanged || sizeChanged) {
                    startOrReconfigureLocked();
                }
            }
        }
    }

    /**
     * Queue an Annex-B encoded video packet from scrcpy-server 5.1.
     */
    public void queuePacket(byte[] data, long ptsUs, boolean isConfig, boolean isKeyFrame) {
        if (data == null || data.length == 0) {
            return;
        }

        synchronized (codecLock) {
            if (released) {
                return;
            }

            boolean isHevc = "h265".equals(codecName);
            boolean packetHasConfigNalu = hasConfigNalu(data, isHevc);
            boolean packetHasIdr = hasIdrNalu(data, isHevc);
            boolean packetHasVcl = hasVclNalu(data, isHevc);

            if (isConfig && !packetHasVcl) {
                cachedConfig = data.clone();
                if (mediaCodec != null) {
                    submitBufferLocked(cachedConfig, 0L, MediaCodec.BUFFER_FLAG_CODEC_CONFIG);
                    configSubmitted = true;
                }
                return;
            }

            if (isConfig && packetHasConfigNalu) {
                byte[] extracted = extractConfigNalus(data, isHevc);
                if (extracted != null && extracted.length > 0) {
                    cachedConfig = extracted;
                }
            } else if (packetHasConfigNalu) {
                byte[] extracted = extractConfigNalus(data, isHevc);
                if (extracted != null && extracted.length > 0) {
                    cachedConfig = extracted;
                }
            }

            boolean key = isKeyFrame || packetHasIdr;

            // If Surface or MediaCodec is not ready yet, keep the freshest keyframe for instant start
            if (mediaCodec == null) {
                if (key) {
                    pendingKeyframeData = data.clone();
                    pendingKeyframePtsUs = ptsUs;
                }
                return;
            }

            // Wait for first keyframe after configure/reconfigure to prevent garbled frames
            if (waitingForKeyframe) {
                if (!key) {
                    return;
                }
                if (!configSubmitted && cachedConfig != null && !packetHasConfigNalu) {
                    submitBufferLocked(cachedConfig, 0L, MediaCodec.BUFFER_FLAG_CODEC_CONFIG);
                    configSubmitted = true;
                }
                waitingForKeyframe = false;
            }

            // Ensure keyframes always carry config headers if not already submitted
            byte[] payload = data;
            if (key && !configSubmitted && cachedConfig != null && !packetHasConfigNalu) {
                payload = concat(cachedConfig, data);
                configSubmitted = true;
            }

            long normalizedPtsUs = normalizePtsUs(ptsUs);
            int flags = key ? MediaCodec.BUFFER_FLAG_KEY_FRAME : 0;

            boolean ok = submitBufferLocked(payload, normalizedPtsUs, flags);
            if (!ok) {
                // Recover cleanly on codec error by recreating codec and awaiting next keyframe
                handleCodecFailureLocked("Failed to queue video input buffer");
            }
        }
    }

    /**
     * Permanently stop and release the MediaCodec and background drain thread.
     */
    public void release() {
        synchronized (codecLock) {
            released = true;
            stopCodecLocked();
            surface = null;
            cachedConfig = null;
            pendingKeyframeData = null;
        }
    }

    private void startOrReconfigureLocked() {
        stopCodecLocked();

        if (surface == null || !surface.isValid() || width <= 0 || height <= 0) {
            return;
        }

        MediaCodec codec = null;
        try {
            codec = MediaCodec.createDecoderByType(mimeType);
            MediaFormat format = buildMediaFormat(true);
            try {
                codec.configure(format, surface, null, 0);
            } catch (IllegalArgumentException | MediaCodec.CodecException lowLatencyErr) {
                // Retry without KEY_LOW_LATENCY on devices whose HAL rejects the key
                codec.reset();
                codec.configure(buildMediaFormat(false), surface, null, 0);
            }

            codec.start();
            this.mediaCodec = codec;
            this.configSubmitted = false;
            this.waitingForKeyframe = true;
            this.consecutiveErrors = 0;

            startDrainThreadLocked(codec);

            if (cachedConfig != null && cachedConfig.length > 0) {
                if (submitBufferLocked(cachedConfig, 0L, MediaCodec.BUFFER_FLAG_CODEC_CONFIG)) {
                    configSubmitted = true;
                }
            }

            // Feed cached keyframe immediately if one arrived before Surface attached
            if (pendingKeyframeData != null) {
                byte[] kf = pendingKeyframeData;
                long kfPts = pendingKeyframePtsUs;
                pendingKeyframeData = null;
                waitingForKeyframe = false;
                submitBufferLocked(kf, normalizePtsUs(kfPts), MediaCodec.BUFFER_FLAG_KEY_FRAME);
            }
        } catch (Exception e) {
            if (codec != null) {
                try {
                    codec.release();
                } catch (Exception ignored) {
                }
            }
            this.mediaCodec = null;
            notifyError("硬件视频解码器初始化失败 (" + mimeType + "): " + e.getMessage());
        }
    }

    private MediaFormat buildMediaFormat(boolean includeLowLatency) {
        MediaFormat format = MediaFormat.createVideoFormat(mimeType, width, height);
        format.setInteger(MediaFormat.KEY_PRIORITY, 0);
        if (includeLowLatency && Build.VERSION.SDK_INT >= 30) {
            format.setInteger(MediaFormat.KEY_LOW_LATENCY, 1);
        }
        return format;
    }

    private void startDrainThreadLocked(final MediaCodec codec) {
        drainRunning = true;
        Thread t = new Thread(() -> drainOutputLoop(codec), "PicoVideoDrain");
        t.setPriority(Thread.MAX_PRIORITY - 1);
        drainThread = t;
        t.start();
    }

    private void drainOutputLoop(MediaCodec codec) {
        MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
        while (drainRunning && !released) {
            try {
                int outIndex = codec.dequeueOutputBuffer(info, DEQUEUE_OUTPUT_TIMEOUT_US);
                if (outIndex >= 0) {
                    boolean isCodecConfig = (info.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0;
                    boolean render = !isCodecConfig && info.size > 0 && drainRunning && !released;
                    // Zero-copy direct GPU render onto Surface on next vsync
                    codec.releaseOutputBuffer(outIndex, render);
                    if (render && listener != null) {
                        listener.onFrameRendered();
                    }
                }
            } catch (IllegalStateException e) {
                // Codec stopped or reset during reconfigure/release
                if (!drainRunning || released) {
                    break;
                }
                synchronized (codecLock) {
                    if (mediaCodec == codec && drainRunning && !released) {
                        handleCodecFailureLocked("Decoder output state error: " + e.getMessage());
                    }
                }
                break;
            } catch (Exception e) {
                if (!drainRunning || released) {
                    break;
                }
                notifyError("视频帧输出异常: " + e.getMessage());
                break;
            }
        }
    }

    private boolean submitBufferLocked(byte[] data, long ptsUs, int flags) {
        MediaCodec codec = this.mediaCodec;
        if (codec == null) {
            return false;
        }
        try {
            int inIndex = codec.dequeueInputBuffer(DEQUEUE_INPUT_TIMEOUT_US);
            if (inIndex < 0) {
                // Input queue momentarily full; drop delta or wait for next keyframe
                if ((flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0) {
                    waitingForKeyframe = true;
                }
                return true;
            }
            ByteBuffer inBuf = codec.getInputBuffer(inIndex);
            if (inBuf == null) {
                return false;
            }
            ((Buffer) inBuf).clear();
            if (data.length > inBuf.capacity()) {
                codec.queueInputBuffer(inIndex, 0, 0, 0L, 0);
                waitingForKeyframe = true;
                return true;
            }
            inBuf.put(data);
            codec.queueInputBuffer(inIndex, 0, data.length, ptsUs, flags);
            consecutiveErrors = 0;
            return true;
        } catch (IllegalStateException e) {
            return false;
        } catch (Exception e) {
            return false;
        }
    }

    private void handleCodecFailureLocked(String reason) {
        consecutiveErrors++;
        stopCodecLocked();
        waitingForKeyframe = true;
        if (consecutiveErrors <= 3 && surface != null && surface.isValid() && width > 0 && height > 0) {
            startOrReconfigureLocked();
        } else {
            notifyError(reason);
        }
    }

    private void stopCodecLocked() {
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

        MediaCodec codec = mediaCodec;
        mediaCodec = null;
        configSubmitted = false;
        waitingForKeyframe = true;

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

    private long normalizePtsUs(long ptsUs) {
        if (ptsUs > 0L) {
            lastSubmittedPtsUs = ptsUs;
            return ptsUs;
        }
        lastSubmittedPtsUs += 16_666L;
        return lastSubmittedPtsUs;
    }

    private void notifyError(String msg) {
        if (listener != null && msg != null) {
            listener.onError(msg);
        }
    }

    /* ---------------------------------------------------------------------- */
    /*  Annex-B NAL Unit Inspection Helpers                                   */
    /* ---------------------------------------------------------------------- */

    private static boolean hasConfigNalu(byte[] data, boolean isHevc) {
        int i = 0;
        while (i <= data.length - 4) {
            int startLen = startCodeLen(data, i);
            if (startLen > 0) {
                int hdrIdx = i + startLen;
                if (hdrIdx < data.length) {
                    if (isHevc) {
                        int type = (data[hdrIdx] >> 1) & 0x3F;
                        if (type == 32 || type == 33 || type == 34) return true;
                    } else {
                        int type = data[hdrIdx] & 0x1F;
                        if (type == 7 || type == 8) return true;
                    }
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

    private static byte[] extractConfigNalus(byte[] data, boolean isHevc) {
        int totalLen = 0;
        int pos = findNextStartCode(data, 0);
        if (pos < 0) return null;

        // First pass: calculate total length of config NAL units
        int cur = pos;
        while (cur >= 0 && cur < data.length) {
            int scLen = startCodeLen(data, cur);
            int hdrIdx = cur + scLen;
            int next = findNextStartCode(data, hdrIdx);
            int end = (next < 0) ? data.length : next;

            if (hdrIdx < end && isConfigNaluHeader(data[hdrIdx], isHevc)) {
                totalLen += (end - cur);
            }
            cur = next;
        }
        if (totalLen == 0) return null;

        // Second pass: copy config NAL units verbatim
        byte[] out = new byte[totalLen];
        int outPos = 0;
        cur = pos;
        while (cur >= 0 && cur < data.length) {
            int scLen = startCodeLen(data, cur);
            int hdrIdx = cur + scLen;
            int next = findNextStartCode(data, hdrIdx);
            int end = (next < 0) ? data.length : next;

            if (hdrIdx < end && isConfigNaluHeader(data[hdrIdx], isHevc)) {
                int len = end - cur;
                System.arraycopy(data, cur, out, outPos, len);
                outPos += len;
            }
            cur = next;
        }
        return out;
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

    private static byte[] concat(byte[] a, byte[] b) {
        byte[] out = new byte[a.length + b.length];
        System.arraycopy(a, 0, out, 0, a.length);
        System.arraycopy(b, 0, out, a.length, b.length);
        return out;
    }
}
