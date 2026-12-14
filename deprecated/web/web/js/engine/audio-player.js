/**
 * Low-latency Web Audio player supporting:
 * 1. Opus (48kHz stereo) via WebCodecs AudioDecoder -> drift-corrected AudioBufferSourceNode
 * 2. RAW PCM S16LE (48kHz stereo) direct Float32 conversion -> AudioBufferSourceNode
 *
 * Targets < 60ms playhead jitter and snaps forward if drift exceeds 120ms.
 */

const DEFAULT_SAMPLE_RATE = 48000;
const DEFAULT_CHANNELS = 2;
const TARGET_LEAD_SEC = 0.035; // 35ms target buffer lead (< 60ms jitter budget)
const MAX_DRIFT_SEC = 0.120; // Snap playhead if buffered lag > 120ms

/**
 * Build a standard RFC 7845 19-byte OpusHead extradata header.
 * @param {number} [sampleRate=48000]
 * @param {number} [channels=2]
 * @returns {Uint8Array}
 */
export function buildOpusHead(sampleRate = DEFAULT_SAMPLE_RATE, channels = DEFAULT_CHANNELS) {
  const head = new Uint8Array(19);
  const magic = 'OpusHead';
  for (let i = 0; i < magic.length; i++) {
    head[i] = magic.charCodeAt(i);
  }
  const dv = new DataView(head.buffer);
  head[8] = 1; // Version
  head[9] = channels & 0xff; // Channel count
  dv.setUint16(10, 312, true); // Pre-skip (312 samples = 6.5ms @ 48kHz)
  dv.setUint32(12, sampleRate, true); // Input sample rate
  dv.setInt16(16, 0, true); // Output gain
  head[18] = 0; // Channel mapping family 0 (mono/stereo)
  return head;
}

/**
 * Check whether the browser supports WebCodecs Opus decoding; returns 'opus' or 'raw'.
 * @returns {Promise<'opus' | 'raw'>}
 */
export async function detectPreferredAudioCodec() {
  if (typeof AudioDecoder === 'undefined' || typeof AudioDecoder.isConfigSupported !== 'function') {
    return 'raw';
  }
  try {
    const support = await AudioDecoder.isConfigSupported({
      codec: 'opus',
      sampleRate: DEFAULT_SAMPLE_RATE,
      numberOfChannels: DEFAULT_CHANNELS,
      description: buildOpusHead(DEFAULT_SAMPLE_RATE, DEFAULT_CHANNELS),
    });
    if (support && support.supported) {
      return 'opus';
    }
    // Also check without description in case Chromium accepts bare Opus config
    const bareSupport = await AudioDecoder.isConfigSupported({
      codec: 'opus',
      sampleRate: DEFAULT_SAMPLE_RATE,
      numberOfChannels: DEFAULT_CHANNELS,
    });
    return bareSupport && bareSupport.supported ? 'opus' : 'raw';
  } catch {
    return 'raw';
  }
}

/**
 * Low-latency streaming audio player for PicoPhone Mirror.
 */
export class AudioPlayer {
  /**
   * @param {{ muted?: boolean, onStateChange?: (state: 'active'|'muted'|'disabled') => void, onError?: (err: Error) => void }} [options]
   */
  constructor(options = {}) {
    this._muted = Boolean(options.muted);
    this._onStateChange = options.onStateChange || null;
    this._onError = options.onError || null;

    this._codec = 'disabled'; // 'opus' | 'raw' | 'disabled'
    this._sampleRate = DEFAULT_SAMPLE_RATE;
    this._channels = DEFAULT_CHANNELS;
    this._opusDescription = null;

    this._audioCtx = null;
    this._gainNode = null;
    this._decoder = null;
    this._decoderConfigured = false;
    this._nextPlayTime = 0;
    this._activeSources = new Set();
    this._destroyed = false;
  }

  get muted() {
    return this._muted;
  }

  get codec() {
    return this._codec;
  }

  /**
   * Current audio state matching CONTRACT.md Section 5 stats.audioState.
   * @returns {'active' | 'muted' | 'disabled'}
   */
  getAudioState() {
    if (this._codec === 'disabled') return 'disabled';
    if (this._muted) return 'muted';
    return 'active';
  }

  /**
   * Configure from 0x03 Audio Meta JSON packet.
   * @param {{ codec?: 'opus'|'raw'|'disabled', sampleRate?: number, channels?: number }} meta
   */
  configure(meta) {
    if (this._destroyed || !meta) return;

    const prevState = this.getAudioState();
    this._closeDecoder();
    this._stopAllSources();
    this._nextPlayTime = 0;

    const codec = meta.codec === 'opus' || meta.codec === 'raw' ? meta.codec : 'disabled';
    this._codec = codec;
    this._sampleRate = meta.sampleRate > 0 ? meta.sampleRate : DEFAULT_SAMPLE_RATE;
    this._channels = meta.channels > 0 ? meta.channels : DEFAULT_CHANNELS;
    this._opusDescription = null;

    if (codec === 'opus') {
      if (typeof AudioDecoder === 'undefined') {
        this._codec = 'disabled';
      } else {
        this._initOpusDecoder(buildOpusHead(this._sampleRate, this._channels));
      }
    }

    if (codec !== 'disabled') {
      this._ensureAudioContext();
    }

    const nextState = this.getAudioState();
    if (nextState !== prevState && this._onStateChange) {
      this._onStateChange(nextState);
    }
  }

  /**
   * Unlock / resume AudioContext (must be invoked inside a user gesture for browser autoplay policy).
   * @returns {Promise<void>}
   */
  async resume() {
    if (this._destroyed) return;
    this._ensureAudioContext();
    if (this._audioCtx && this._audioCtx.state === 'suspended') {
      try {
        await this._audioCtx.resume();
        this._nextPlayTime = 0;
      } catch {
        // Browser may still require a direct click gesture
      }
    }
  }

  /**
   * Mute or unmute audio playback smoothly.
   * @param {boolean} muted
   */
  setMuted(muted) {
    const nextMuted = Boolean(muted);
    if (this._muted === nextMuted) return;
    this._muted = nextMuted;

    if (this._gainNode && this._audioCtx && this._audioCtx.state !== 'closed') {
      const now = this._audioCtx.currentTime;
      try {
        this._gainNode.gain.cancelScheduledValues(now);
        this._gainNode.gain.setTargetAtTime(this._muted ? 0 : 1, now, 0.008);
      } catch {
        this._gainNode.gain.value = this._muted ? 0 : 1;
      }
    }

    if (!this._muted) {
      this.resume();
    }

    if (this._onStateChange) {
      this._onStateChange(this.getAudioState());
    }
  }

  /**
   * Feed a 0x04 Audio Packet.
   * @param {{ isConfig: boolean, ptsUs: number | bigint, data: Uint8Array }} packet
   */
  feedPacket(packet) {
    if (this._destroyed || this._codec === 'disabled' || !packet || !packet.data || packet.data.byteLength === 0) {
      return;
    }

    if (this._codec === 'opus') {
      this._feedOpusPacket(packet);
    } else if (this._codec === 'raw') {
      if (packet.isConfig) return;
      this._feedRawPcmPacket(packet.data);
    }
  }

  _feedOpusPacket(packet) {
    if (packet.isConfig) {
      // Check if server sent an OpusHead config payload; use it if valid
      const d = packet.data;
      if (
        d.byteLength >= 19 &&
        d[0] === 0x4f && // 'O'
        d[1] === 0x70 && // 'p'
        d[2] === 0x75 && // 'u'
        d[3] === 0x73    // 's'
      ) {
        this._opusDescription = new Uint8Array(d);
        this._initOpusDecoder(this._opusDescription);
      }
      return;
    }

    // Do not waste CPU decoding Opus packets while AudioContext is locked/suspended
    if (!this._audioCtx || this._audioCtx.state !== 'running') {
      return;
    }

    if (!this._decoder || !this._decoderConfigured || this._decoder.state !== 'configured') {
      this._initOpusDecoder(this._opusDescription || buildOpusHead(this._sampleRate, this._channels));
      if (!this._decoder || this._decoder.state !== 'configured') return;
    }

    // Drop stale audio packets if decoder queue builds up
    if (this._decoder.decodeQueueSize > 6) {
      return;
    }

    const timestampUs =
      typeof packet.ptsUs === 'bigint' ? Number(packet.ptsUs) : Math.max(0, Math.round(packet.ptsUs || 0));

    try {
      const chunk = new EncodedAudioChunk({
        type: 'key',
        timestamp: timestampUs,
        data: packet.data,
      });
      this._decoder.decode(chunk);
    } catch {
      // Skip malformed Opus frame cleanly
    }
  }

  _initOpusDecoder(description) {
    this._closeDecoder();
    if (typeof AudioDecoder === 'undefined') return;

    try {
      const decoder = new AudioDecoder({
        output: (audioData) => this._handleDecodedAudioData(audioData),
        error: (err) => {
          this._decoderConfigured = false;
          if (this._onError) {
            this._onError(err instanceof Error ? err : new Error(String(err)));
          }
        },
      });

      const config = {
        codec: 'opus',
        sampleRate: this._sampleRate,
        numberOfChannels: this._channels,
      };
      if (description && description.byteLength >= 19) {
        config.description = description;
      }

      decoder.configure(config);
      this._decoder = decoder;
      this._decoderConfigured = true;
    } catch (err) {
      this._decoderConfigured = false;
      if (this._onError) {
        this._onError(err instanceof Error ? err : new Error(String(err)));
      }
    }
  }

  _handleDecodedAudioData(audioData) {
    try {
      if (this._destroyed || !this._audioCtx || this._audioCtx.state !== 'running') {
        return;
      }

      const numFrames = audioData.numberOfFrames;
      const numChannels = audioData.numberOfChannels || this._channels;
      const sampleRate = audioData.sampleRate || this._sampleRate;
      if (numFrames <= 0 || numChannels <= 0) return;

      const audioBuffer = this._audioCtx.createBuffer(numChannels, numFrames, sampleRate);
      const format = audioData.format || 'f32-planar';

      if (format === 'f32-planar') {
        for (let ch = 0; ch < numChannels; ch++) {
          audioData.copyTo(audioBuffer.getChannelData(ch), { planeIndex: ch });
        }
      } else {
        // Attempt direct f32-planar conversion via WebCodecs AudioDataCopyToOptions first
        let copied = false;
        try {
          for (let ch = 0; ch < numChannels; ch++) {
            audioData.copyTo(audioBuffer.getChannelData(ch), {
              planeIndex: ch,
              format: 'f32-planar',
            });
          }
          copied = true;
        } catch {
          copied = false;
        }

        if (!copied) {
          this._copyFallbackAudioData(audioData, audioBuffer, numChannels, numFrames, format);
        }
      }

      this._scheduleBuffer(audioBuffer);
    } finally {
      try {
        audioData.close();
      } catch {
        // Ignore double-close
      }
    }
  }

  _copyFallbackAudioData(audioData, audioBuffer, numChannels, numFrames, format) {
    if (format === 'f32') {
      const interleaved = new Float32Array(numFrames * numChannels);
      audioData.copyTo(interleaved, { planeIndex: 0 });
      for (let ch = 0; ch < numChannels; ch++) {
        const dest = audioBuffer.getChannelData(ch);
        for (let i = 0; i < numFrames; i++) {
          dest[i] = interleaved[i * numChannels + ch];
        }
      }
    } else if (format === 's16-planar') {
      const tmp = new Int16Array(numFrames);
      for (let ch = 0; ch < numChannels; ch++) {
        audioData.copyTo(tmp, { planeIndex: ch });
        const dest = audioBuffer.getChannelData(ch);
        for (let i = 0; i < numFrames; i++) {
          dest[i] = tmp[i] / 32768;
        }
      }
    } else if (format === 's16') {
      const interleaved = new Int16Array(numFrames * numChannels);
      audioData.copyTo(interleaved, { planeIndex: 0 });
      for (let ch = 0; ch < numChannels; ch++) {
        const dest = audioBuffer.getChannelData(ch);
        for (let i = 0; i < numFrames; i++) {
          dest[i] = interleaved[i * numChannels + ch] / 32768;
        }
      }
    }
  }

  /**
   * Decode RAW PCM S16LE interleaved stereo samples into an AudioBuffer and schedule playback.
   * @param {Uint8Array} data
   */
  _feedRawPcmPacket(data) {
    if (!this._audioCtx || this._audioCtx.state !== 'running') return;

    const channels = this._channels;
    const bytesPerFrame = channels * 2;
    const numFrames = Math.floor(data.byteLength / bytesPerFrame);
    if (numFrames <= 0) return;

    const audioBuffer = this._audioCtx.createBuffer(channels, numFrames, this._sampleRate);
    const dv = new DataView(data.buffer, data.byteOffset, data.byteLength);

    const channelData = [];
    for (let ch = 0; ch < channels; ch++) {
      channelData.push(audioBuffer.getChannelData(ch));
    }

    let byteOffset = 0;
    for (let i = 0; i < numFrames; i++) {
      for (let ch = 0; ch < channels; ch++) {
        channelData[ch][i] = dv.getInt16(byteOffset, true) / 32768;
        byteOffset += 2;
      }
    }

    this._scheduleBuffer(audioBuffer);
  }

  /**
   * Schedule an AudioBuffer on the Web Audio playhead with tight drift correction.
   * @param {AudioBuffer} audioBuffer
   */
  _scheduleBuffer(audioBuffer) {
    if (!this._audioCtx || !this._gainNode || this._audioCtx.state !== 'running') return;

    const now = this._audioCtx.currentTime;
    const drift = this._nextPlayTime - now;

    // Underrun (behind currentTime) OR excessive latency drift (> 120ms): snap playhead tightly!
    if (this._nextPlayTime < now + 0.004 || drift > MAX_DRIFT_SEC) {
      this._nextPlayTime = now + TARGET_LEAD_SEC;
    }

    const source = this._audioCtx.createBufferSource();
    source.buffer = audioBuffer;
    source.connect(this._gainNode);

    this._activeSources.add(source);
    source.onended = () => {
      this._activeSources.delete(source);
      try {
        source.disconnect();
      } catch {
        // Ignore
      }
    };

    try {
      source.start(this._nextPlayTime);
      this._nextPlayTime += audioBuffer.duration;
    } catch {
      this._activeSources.delete(source);
      this._nextPlayTime = now + TARGET_LEAD_SEC;
    }
  }

  _ensureAudioContext() {
    if (this._audioCtx && this._audioCtx.state !== 'closed') return;
    const AudioCtx =
      typeof AudioContext !== 'undefined'
        ? AudioContext
        : typeof webkitAudioContext !== 'undefined'
          ? webkitAudioContext
          : null;
    if (!AudioCtx) return;

    try {
      this._audioCtx = new AudioCtx({
        latencyHint: 'interactive',
        sampleRate: this._sampleRate,
      });
      this._gainNode = this._audioCtx.createGain();
      this._gainNode.gain.value = this._muted ? 0 : 1;
      this._gainNode.connect(this._audioCtx.destination);
    } catch {
      this._audioCtx = null;
      this._gainNode = null;
    }
  }

  _stopAllSources() {
    for (const src of this._activeSources) {
      try {
        src.stop();
        src.disconnect();
      } catch {
        // Ignore already-stopped sources
      }
    }
    this._activeSources.clear();
  }

  _closeDecoder() {
    if (this._decoder) {
      try {
        if (this._decoder.state !== 'closed') {
          this._decoder.close();
        }
      } catch {
        // Ignore
      }
      this._decoder = null;
    }
    this._decoderConfigured = false;
  }

  /**
   * Reset audio buffers & decoder (e.g. between sessions) while preserving mute preference.
   */
  reset() {
    this._closeDecoder();
    this._stopAllSources();
    this._nextPlayTime = 0;
    this._codec = 'disabled';
    this._opusDescription = null;
  }

  /**
   * Permanently tear down AudioContext and decoder.
   */
  close() {
    this._destroyed = true;
    this.reset();
    if (this._audioCtx) {
      try {
        if (this._audioCtx.state !== 'closed') {
          this._audioCtx.close().catch(() => {});
        }
      } catch {
        // Ignore
      }
      this._audioCtx = null;
      this._gainNode = null;
    }
  }
}
