/**
 * Hardware-accelerated WebCodecs VideoDecoder pipeline (H.264 & H.265 Annex-B)
 * with automatic SPS/PPS codec string parsing, config prepending on keyframes,
 * ultra-low-latency queue dropping, zero-leak VideoFrame.close(), dynamic
 * resolution reconfiguration, and automatic MSE fMP4 fallback.
 */

import {
  MseVideoFallback,
  parseH264CodecFromSps,
  parseH265CodecFromSps,
  splitAnnexBNalus,
} from './fmp4-muxer.js';

const ANNEX_B_START_CODE = new Uint8Array([0x00, 0x00, 0x00, 0x01]);
const MAX_DECODE_QUEUE_RENDER = 3;
const MAX_DECODE_QUEUE_RESET = 10;

/**
 * Rebuild an Annex-B byte buffer from an array of bare NAL units.
 * @param {Uint8Array[]} nalus
 * @returns {Uint8Array}
 */
function joinAnnexBNalus(nalus) {
  let total = 0;
  for (const n of nalus) total += 4 + n.byteLength;
  const out = new Uint8Array(total);
  let offset = 0;
  for (const n of nalus) {
    out.set(ANNEX_B_START_CODE, offset);
    offset += 4;
    out.set(n, offset);
    offset += n.byteLength;
  }
  return out;
}

/**
 * Inspect Annex-B NAL units for H.264 or H.265 metadata (config NALs, keyframe, VCL slice, codec string).
 * @param {'h264' | 'h265'} codec
 * @param {Uint8Array} data
 */
export function inspectAnnexBPacket(codec, data) {
  const nalus = splitAnnexBNalus(data);
  const configNalus = [];
  let hasSps = false;
  let hasPps = false;
  let hasVps = false;
  let hasIdr = false;
  let hasVcl = false;
  let codecString = null;

  if (codec === 'h265') {
    for (const nalu of nalus) {
      if (nalu.byteLength < 2) continue;
      const type = (nalu[0] >> 1) & 0x3f;
      if (type === 32) {
        hasVps = true;
        configNalus.push(nalu);
      } else if (type === 33) {
        hasSps = true;
        configNalus.push(nalu);
        codecString = parseH265CodecFromSps(nalu);
      } else if (type === 34) {
        hasPps = true;
        configNalus.push(nalu);
      } else if (type === 19 || type === 20 || type === 21) {
        // IDR_W_RADL, IDR_N_LP, CRA_NUT
        hasIdr = true;
        hasVcl = true;
      } else if (type <= 31) {
        hasVcl = true;
      }
    }
  } else {
    for (const nalu of nalus) {
      if (nalu.byteLength < 1) continue;
      const type = nalu[0] & 0x1f;
      if (type === 7) {
        hasSps = true;
        configNalus.push(nalu);
        codecString = parseH264CodecFromSps(nalu);
      } else if (type === 8) {
        hasPps = true;
        configNalus.push(nalu);
      } else if (type === 5) {
        hasIdr = true;
        hasVcl = true;
      } else if (type >= 1 && type <= 4) {
        hasVcl = true;
      }
    }
  }

  return {
    nalus,
    configNalus,
    hasSps,
    hasPps,
    hasVps,
    hasCompleteConfig: codec === 'h265' ? hasSps && hasPps : hasSps && hasPps,
    hasIdr,
    hasVcl,
    codecString,
  };
}

/**
 * Primary VideoDecoderPipeline managing WebCodecs + automatic MSE fallback.
 */
export class VideoDecoderPipeline {
  /**
   * @param {HTMLCanvasElement} canvas
   * @param {{
   *   onFrame?: () => void,
   *   onResolution?: (width: number, height: number) => void,
   *   onNeedKeyframe?: () => void,
   *   onModeChange?: (mode: 'webcodecs' | 'mse') => void,
   *   onError?: (err: Error, fatal: boolean) => void
   * }} [callbacks]
   */
  constructor(canvas, callbacks = {}) {
    this._canvas = canvas;
    this._ctx = canvas ? canvas.getContext('2d', { alpha: false, desynchronized: true }) : null;
    this._onFrame = callbacks.onFrame || null;
    this._onResolution = callbacks.onResolution || null;
    this._onNeedKeyframe = callbacks.onNeedKeyframe || null;
    this._onModeChange = callbacks.onModeChange || null;
    this._onError = callbacks.onError || null;

    this._codec = 'h264';
    this._codecString = 'avc1.64002a';
    this._width = 1080;
    this._height = 2400;

    this._mode = typeof VideoDecoder !== 'undefined' ? 'webcodecs' : 'mse';
    this._decoder = null;
    this._mseFallback = null;

    this._cachedConfig = null;
    this._configured = false;
    this._configuring = false;
    this._configGeneration = 0;
    this._pendingPackets = [];
    this._waitingForKeyframe = true;
    this._webCodecsErrorCount = 0;
    this._droppedFrames = 0;
    this._renderedFrames = 0;
    this._destroyed = false;
    this._hwAccelPref = 'prefer-hardware';
  }

  get mode() {
    return this._mode;
  }

  get codecString() {
    return this._codecString;
  }

  get stats() {
    return {
      mode: this._mode,
      codecString: this._codecString,
      renderedFrames: this._renderedFrames,
      droppedFrames: this._droppedFrames,
      decodeQueueSize: this._decoder ? this._decoder.decodeQueueSize : 0,
    };
  }

  /**
   * Handle 0x01 Video Meta packet (initial setup or rotation/resolution change).
   * @param {{ codec?: string, width?: number, height?: number }} meta
   */
  configureMeta(meta) {
    if (this._destroyed || !meta) return;

    const nextCodec = meta.codec === 'h265' ? 'h265' : 'h264';
    const nextWidth = meta.width > 0 ? Math.round(meta.width) : this._width;
    const nextHeight = meta.height > 0 ? Math.round(meta.height) : this._height;

    const codecChanged = nextCodec !== this._codec;
    const sizeChanged = nextWidth !== this._width || nextHeight !== this._height;

    this._codec = nextCodec;
    this._width = nextWidth;
    this._height = nextHeight;

    if (codecChanged) {
      this._cachedConfig = null;
      this._codecString = nextCodec === 'h265' ? 'hvc1.1.6.L120.90' : 'avc1.64002a';
    }

    if (this._canvas && (this._canvas.width !== nextWidth || this._canvas.height !== nextHeight)) {
      this._canvas.width = nextWidth;
      this._canvas.height = nextHeight;
    }

    if (this._mode === 'mse') {
      this._ensureMseFallback();
      this._mseFallback.configureMeta({ width: nextWidth, height: nextHeight });
      return;
    }

    if (codecChanged || sizeChanged) {
      // Reconfigure cleanly on resolution/orientation change; wait for next IDR keyframe
      this._resetWebCodecs(false);
    }
  }

  /**
   * Feed a 0x02 Video Packet into the decoder.
   * @param {{ isConfig: boolean, isKeyFrame: boolean, ptsUs: number | bigint, data: Uint8Array }} packet
   */
  feedPacket(packet) {
    if (this._destroyed || !packet || !packet.data || packet.data.byteLength === 0) return;

    // Fallback immediately if WebCodecs is unavailable
    if (this._mode === 'mse') {
      this._ensureMseFallback();
      this._mseFallback.feedPacket(packet);
      return;
    }

    if (typeof VideoDecoder === 'undefined') {
      this._switchToMse('WebCodecs VideoDecoder unavailable', packet);
      return;
    }

    const info = inspectAnnexBPacket(this._codec, packet.data);

    // Update cached config bytes and exact SPS codec string whenever SPS/PPS(/VPS) arrive
    if (info.configNalus.length > 0) {
      const nextConfigBytes = joinAnnexBNalus(info.configNalus);
      const prevCodecString = this._codecString;
      if (info.codecString) {
        this._codecString = info.codecString;
      }

      const configChanged = !this._bytesEqual(this._cachedConfig, nextConfigBytes);
      this._cachedConfig = nextConfigBytes;

      if (configChanged && this._configured && this._codecString !== prevCodecString) {
        this._resetWebCodecs(false);
      }
    } else if (packet.isConfig) {
      this._cachedConfig = new Uint8Array(packet.data);
    }

    // Config-only packet (no slice NAL units): proactively configure decoder and stop
    if (packet.isConfig && !info.hasVcl) {
      if (!this._configured && !this._configuring) {
        this._configureWebCodecs();
      }
      return;
    }

    const isKey = Boolean(packet.isKeyFrame || info.hasIdr);

    // Ensure decoder is configured before calling decode()
    if (!this._configured) {
      if (!this._configuring) {
        this._configureWebCodecs();
      }
      // Keep only from the latest keyframe while async isConfigSupported settles
      if (isKey) {
        this._pendingPackets = [packet];
      } else if (this._pendingPackets.length > 0 && this._pendingPackets.length < 30) {
        this._pendingPackets.push(packet);
      }
      return;
    }

    this._decodePacketNow(packet, info, isKey);
  }

  _decodePacketNow(packet, preInspectedInfo, isKey) {
    if (this._destroyed || this._mode !== 'webcodecs' || !this._decoder) return;
    if (this._decoder.state !== 'configured') return;

    const info = preInspectedInfo || inspectAnnexBPacket(this._codec, packet.data);
    const key = isKey !== undefined ? isKey : Boolean(packet.isKeyFrame || info.hasIdr);

    // Wait for first keyframe after configure/reconfigure to prevent WebCodecs DataError
    if (this._waitingForKeyframe) {
      if (!key) return;
      this._waitingForKeyframe = false;
    }

    // Extreme backlog recovery: if decode queue backs up badly, jump to next keyframe
    if (this._decoder.decodeQueueSize > MAX_DECODE_QUEUE_RESET) {
      if (!key) {
        this._waitingForKeyframe = true;
        if (this._onNeedKeyframe) this._onNeedKeyframe();
        return;
      }
    }

    // Guarantee every keyframe has SPS/PPS(/VPS) Annex-B headers prepended
    let chunkData = packet.data;
    if (key && this._cachedConfig && !info.hasCompleteConfig) {
      const merged = new Uint8Array(this._cachedConfig.byteLength + packet.data.byteLength);
      merged.set(this._cachedConfig, 0);
      merged.set(packet.data, this._cachedConfig.byteLength);
      chunkData = merged;
    }

    const timestampUs =
      typeof packet.ptsUs === 'bigint' ? Number(packet.ptsUs) : Math.max(0, Math.round(packet.ptsUs || 0));

    try {
      const chunk = new EncodedVideoChunk({
        type: key ? 'key' : 'delta',
        timestamp: timestampUs,
        data: chunkData,
      });
      this._decoder.decode(chunk);
    } catch (err) {
      this._handleDecoderError(err instanceof Error ? err : new Error(String(err)));
    }
  }

  async _configureWebCodecs() {
    if (this._destroyed || this._mode !== 'webcodecs') return;
    this._configuring = true;
    const gen = ++this._configGeneration;

    const candidates = this._buildConfigCandidates();
    let chosenConfig = null;

    for (const cfg of candidates) {
      try {
        if (typeof VideoDecoder.isConfigSupported === 'function') {
          const support = await VideoDecoder.isConfigSupported(cfg);
          if (gen !== this._configGeneration || this._destroyed) return;
          if (support && support.supported) {
            chosenConfig = support.config || cfg;
            break;
          }
        } else {
          chosenConfig = cfg;
          break;
        }
      } catch {
        // Try next candidate
      }
    }

    if (gen !== this._configGeneration || this._destroyed) return;

    if (!chosenConfig) {
      this._configuring = false;
      this._switchToMse(`No supported WebCodecs config for ${this._codecString}`);
      return;
    }

    try {
      this._closeWebCodecsInstance();

      const decoder = new VideoDecoder({
        output: (frame) => this._handleDecodedFrame(frame),
        error: (err) => this._handleDecoderError(err),
      });

      decoder.configure(chosenConfig);

      this._decoder = decoder;
      this._configured = true;
      this._configuring = false;
      this._waitingForKeyframe = true;
      this._codecString = chosenConfig.codec;
      this._hwAccelPref = chosenConfig.hardwareAcceleration || 'no-preference';

      // Flush packets queued while probing support
      const queued = this._pendingPackets;
      this._pendingPackets = [];
      for (const pkt of queued) {
        if (this._destroyed || !this._configured) break;
        this._decodePacketNow(pkt);
      }
    } catch (err) {
      this._configuring = false;
      this._handleDecoderError(err instanceof Error ? err : new Error(String(err)));
    }
  }

  _buildConfigCandidates() {
    const codecStrings = [this._codecString];
    if (this._codec === 'h265') {
      for (const fallback of ['hvc1.1.6.L120.90', 'hev1.1.6.L120.90', 'hvc1.1.6.L93.B0']) {
        if (!codecStrings.includes(fallback)) codecStrings.push(fallback);
      }
    } else {
      for (const fallback of ['avc1.64002a', 'avc1.4d402a', 'avc1.42e01f']) {
        if (!codecStrings.includes(fallback)) codecStrings.push(fallback);
      }
    }

    const base = {
      codedWidth: this._width,
      codedHeight: this._height,
      optimizeForLatency: true,
    };

    const configs = [];
    // Prefer hardware acceleration first (Qualcomm XR Adreno / Venus hardware decoder)
    for (const codec of codecStrings) {
      configs.push({ ...base, codec, hardwareAcceleration: 'prefer-hardware' });
    }
    // Fallback to browser preference / software before dropping to MSE
    for (const codec of codecStrings) {
      configs.push({ ...base, codec, hardwareAcceleration: 'no-preference' });
    }
    return configs;
  }

  _handleDecodedFrame(frame) {
    try {
      if (this._destroyed || !this._ctx || !this._canvas) {
        return;
      }

      // Drop stale backlog frames if decode queue backs up > 3 to guarantee ultra-low latency
      if (this._decoder && this._decoder.decodeQueueSize > MAX_DECODE_QUEUE_RENDER) {
        this._droppedFrames++;
        return;
      }

      const fw = frame.displayWidth || frame.codedWidth || this._width;
      const fh = frame.displayHeight || frame.codedHeight || this._height;
      if (fw > 0 && fh > 0 && (this._canvas.width !== fw || this._canvas.height !== fh)) {
        this._canvas.width = fw;
        this._canvas.height = fh;
        this._width = fw;
        this._height = fh;
        if (this._onResolution) this._onResolution(fw, fh);
      }

      this._ctx.drawImage(frame, 0, 0, this._canvas.width, this._canvas.height);
      this._renderedFrames++;
      this._webCodecsErrorCount = 0;

      if (this._onFrame) this._onFrame();
    } finally {
      // ALWAYS close VideoFrame to prevent GPU texture memory leaks!
      try {
        frame.close();
      } catch {
        // Ignore double-close
      }
    }
  }

  _handleDecoderError(err) {
    if (this._destroyed) return;
    this._webCodecsErrorCount++;

    // After repeated failures or fatal unsupported codec on H.264, fall back seamlessly to MSE
    const isUnsupported = err && (err.name === 'NotSupportedError' || /unsupported/i.test(err.message || ''));
    if ((isUnsupported || this._webCodecsErrorCount >= 3) && this._codec === 'h264') {
      this._switchToMse(err ? err.message : 'WebCodecs VideoDecoder failed');
      return;
    }

    // Transient decode glitch: recreate decoder and request fresh keyframe
    this._resetWebCodecs(false);
    if (this._onNeedKeyframe) this._onNeedKeyframe();
    if (this._onError && this._webCodecsErrorCount >= 3) {
      this._onError(err instanceof Error ? err : new Error(String(err)), false);
    }
  }

  _switchToMse(reason, initialPacket = null) {
    if (this._destroyed) return;
    if (this._codec === 'h265') {
      if (this._onError) {
        this._onError(new Error(`H.265 解码失败 (${reason})，请在设置中切换为 H.264 编码`), true);
      }
      return;
    }

    this._closeWebCodecsInstance();
    this._configured = false;
    this._configuring = false;
    this._pendingPackets = [];
    this._mode = 'mse';

    this._ensureMseFallback();
    this._mseFallback.configureMeta({ width: this._width, height: this._height });

    if (this._cachedConfig) {
      this._mseFallback.feedPacket({
        isConfig: true,
        isKeyFrame: false,
        ptsUs: 0,
        data: this._cachedConfig,
      });
    }
    if (initialPacket) {
      this._mseFallback.feedPacket(initialPacket);
    }

    if (this._onModeChange) this._onModeChange('mse');
    if (this._onNeedKeyframe) this._onNeedKeyframe();
  }

  _ensureMseFallback() {
    if (!this._mseFallback) {
      this._mseFallback = new MseVideoFallback(this._canvas, {
        onFrame: () => {
          this._renderedFrames++;
          if (this._onFrame) this._onFrame();
        },
        onError: (err) => {
          if (this._onError) this._onError(err, false);
        },
      });
    }
  }

  _resetWebCodecs(clearCachedConfig = false) {
    this._configGeneration++;
    this._closeWebCodecsInstance();
    this._configured = false;
    this._configuring = false;
    this._pendingPackets = [];
    this._waitingForKeyframe = true;
    if (clearCachedConfig) {
      this._cachedConfig = null;
    }
  }

  _closeWebCodecsInstance() {
    if (this._decoder) {
      try {
        if (this._decoder.state !== 'closed') {
          this._decoder.close();
        }
      } catch {
        // Ignore close errors
      }
      this._decoder = null;
    }
  }

  _bytesEqual(a, b) {
    if (!a || !b || a.byteLength !== b.byteLength) return false;
    for (let i = 0; i < a.byteLength; i++) {
      if (a[i] !== b[i]) return false;
    }
    return true;
  }

  /**
   * Reset pipeline state for a reconnect or new stream.
   */
  reset() {
    this._resetWebCodecs(true);
    this._webCodecsErrorCount = 0;
    this._mode = typeof VideoDecoder !== 'undefined' ? 'webcodecs' : 'mse';
    if (this._mseFallback) {
      this._mseFallback.reset();
    }
  }

  /**
   * Release all GPU/media resources permanently.
   */
  close() {
    this._destroyed = true;
    this._resetWebCodecs(true);
    if (this._mseFallback) {
      this._mseFallback.close();
      this._mseFallback = null;
    }
  }
}
