/**
 * PicoMirrorEngine: main frontend Media & Input Engine orchestrator for PicoPhone Mirror.
 *
 * Strictly implements docs/CONTRACT.md Sections 4 & 5:
 * - WebSocket binary channel decoding (0x01 Video Meta, 0x02 Video Packet,
 *   0x03 Audio Meta, 0x04 Audio Packet, 0x05 Control/Event JSON)
 * - Hardware WebCodecs VideoDecoder + automatic MSE fMP4 fallback
 * - Low-latency Opus (WebCodecs AudioDecoder) + RAW PCM Web Audio playback
 * - VR Ray-Pointer Anti-Jitter InputController + Pinch-to-Zoom + Chinese IME
 * - Interactive 60fps Android 16 DemoRenderer (mode === 'demo')
 * - Ping/Pong RTT latency measurement, FPS telemetry, exponential-backoff reconnect
 */

import { AudioPlayer, detectPreferredAudioCodec } from './audio-player.js';
import { DemoRenderer } from './demo-renderer.js';
import { InputController } from './input-controller.js';
import { VideoDecoderPipeline } from './video-decoder.js';

export { ANDROID_KEYCODES, ANDROID_META, domEventToAndroidKey, getSystemKeycode } from './android-keycodes.js';
export { AudioPlayer, buildOpusHead, detectPreferredAudioCodec } from './audio-player.js';
export { DemoRenderer } from './demo-renderer.js';
export { Fmp4Muxer, MseVideoFallback, parseH264CodecFromSps, parseH265CodecFromSps, splitAnnexBNalus } from './fmp4-muxer.js';
export { InputController } from './input-controller.js';
export { VideoDecoderPipeline } from './video-decoder.js';

const CHANNEL_VIDEO_META = 0x01;
const CHANNEL_VIDEO_PACKET = 0x02;
const CHANNEL_AUDIO_META = 0x03;
const CHANNEL_AUDIO_PACKET = 0x04;
const CHANNEL_CONTROL = 0x05;

const PING_INTERVAL_MS = 2000;
const STATS_INTERVAL_MS = 1000;
const MAX_RECONNECT_ATTEMPTS = 6;
const RECONNECT_BASE_MS = 1000;
const RECONNECT_MAX_MS = 15000;

const textDecoder = new TextDecoder('utf-8');

function createCustomEvent(type, detail) {
  if (typeof CustomEvent === 'function') {
    return new CustomEvent(type, { detail });
  }
  const ev = new Event(type);
  ev.detail = detail;
  return ev;
}

export class PicoMirrorEngine extends EventTarget {
  /**
   * @param {HTMLCanvasElement} canvasElement
   * @param {{
   *   antiJitter?: boolean,
   *   tapDeadzonePx?: number,
   *   pinchModifier?: string,
   *   audioMuted?: boolean
   * }} [options]
   */
  constructor(canvasElement, options = {}) {
    super();
    this._canvas = canvasElement || null;
    this._options = {
      antiJitter: options.antiJitter !== undefined ? Boolean(options.antiJitter) : true,
      tapDeadzonePx:
        typeof options.tapDeadzonePx === 'number' && options.tapDeadzonePx >= 0
          ? options.tapDeadzonePx
          : 6,
      pinchModifier: options.pinchModifier || 'Control',
      audioMuted: Boolean(options.audioMuted),
    };

    // Session & telemetry state
    this._state = 'idle'; // 'idle'|'connecting'|'connected'|'reconnecting'|'disconnected'|'error'
    this._mode = 'live'; // 'live'|'demo'
    this._sessionConfig = null;
    this._deviceName = '';
    this._width = 1080;
    this._height = 2400;
    this._fps = 0;
    this._renderFps = 0;
    this._latencyMs = 0;
    this._bitrateKbps = 0;
    this._decoderMode = typeof VideoDecoder !== 'undefined' ? 'webcodecs' : 'mse';
    this._screenPower = true;
    this._locked = undefined;
    this._bouncerOpen = undefined;
    this._pocketMode = false;
    this._patternBounds = null;
    this._battery = undefined;
    this._charging = undefined;

    // Frame & bandwidth counters (1s sliding window)
    this._packetFramesInWindow = 0;
    this._renderedFramesInWindow = 0;
    this._videoBytesInWindow = 0;
    this._lastStatsWindowAt = 0;
    this._lastServerStatsAt = 0;

    // WebSocket & reconnect control
    this._ws = null;
    this._connectNonce = 0;
    this._manualDisconnect = false;
    this._fatalError = false;
    this._reconnectAttempts = 0;
    this._reconnectTimer = null;
    this._pingTimer = null;
    this._statsTimer = null;
    this._lastResetRequestAt = 0;

    // Subsystems
    this._videoDecoder = new VideoDecoderPipeline(this._canvas, {
      onFrame: () => {
        this._renderedFramesInWindow++;
      },
      onResolution: (width, height) => {
        this._updateResolution(width, height, this._deviceName);
      },
      onNeedKeyframe: () => {
        const now = Date.now();
        if (now - this._lastResetRequestAt > 1500) {
          this._lastResetRequestAt = now;
          this.sendAction('reset_video');
        }
      },
      onModeChange: (mode) => {
        this._decoderMode = mode;
        this._emitStats();
      },
      onError: (err, fatal) => {
        this._emitError(err ? err.message : '视频解码错误', Boolean(fatal));
      },
    });

    this._audioPlayer = new AudioPlayer({
      muted: this._options.audioMuted,
      onStateChange: () => {
        this._emitStats();
      },
      onError: (err) => {
        // Audio decoding errors are non-fatal; video mirroring continues cleanly
        this._emitError(err ? `音频解码异常: ${err.message}` : '音频解码异常', false);
      },
    });

    this._demoRenderer = null;

    this._input = new InputController(this._canvas, {
      antiJitter: this._options.antiJitter,
      tapDeadzonePx: this._options.tapDeadzonePx,
      pinchModifier: this._options.pinchModifier,
      onTouch: (msg) => this._handleLocalTouch(msg),
      onScroll: (msg) => this._handleLocalScroll(msg),
      onKey: (msg) => this._handleLocalKey(msg),
      onText: (text) => this.sendText(text),
      onAction: (name) => this.sendAction(name),
      onSyncClipboard: (text, paste) => this.syncClipboard(text, paste),
      onTouchRipple: (detail) => this._dispatch('touchripple', detail),
      onUserGesture: () => {
        this.resumeAudio();
      },
    });
    this._input.attach();
  }

  /* ------------------------------------------------------------------------ */
  /*  Public API (docs/CONTRACT.md Section 5)                                 */
  /* ------------------------------------------------------------------------ */

  /**
   * Connect to a live ADB scrcpy session or built-in interactive demo session.
   * @param {{
   *   mode?: 'live' | 'demo',
   *   serial?: string,
   *   maxSize?: number,
   *   maxFps?: number,
   *   bitRate?: number,
   *   audio?: boolean,
   *   audioCodec?: 'auto' | 'opus' | 'raw',
   *   videoCodec?: 'h264' | 'h265',
   *   turnScreenOff?: boolean,
   *   stayAwake?: boolean,
   *   newDisplay?: string,
   *   wsUrl?: string
   * }} [sessionConfig]
   */
  async connect(sessionConfig = {}) {
    const nonce = ++this._connectNonce;
    this._teardownConnection(false);

    this._manualDisconnect = false;
    this._fatalError = false;
    this._reconnectAttempts = 0;

    const mode = sessionConfig.mode === 'demo' ? 'demo' : 'live';
    this._mode = mode;

    // Resolve audio codec ('auto' -> probe WebCodecs AudioDecoder for Opus vs RAW PCM)
    let resolvedAudioCodec = sessionConfig.audioCodec || 'auto';
    if (resolvedAudioCodec === 'auto') {
      resolvedAudioCodec = await detectPreferredAudioCodec();
      if (nonce !== this._connectNonce) return;
    }

    this._sessionConfig = {
      mode,
      serial: sessionConfig.serial || '',
      maxSize: sessionConfig.maxSize ?? 1280,
      maxFps: sessionConfig.maxFps ?? 60,
      bitRate: sessionConfig.bitRate ?? 8000000,
      audio: sessionConfig.audio !== undefined ? Boolean(sessionConfig.audio) : true,
      audioCodec: resolvedAudioCodec,
      videoCodec: sessionConfig.videoCodec === 'h265' ? 'h265' : 'h264',
      turnScreenOff: Boolean(sessionConfig.turnScreenOff),
      stayAwake: Boolean(sessionConfig.stayAwake),
      newDisplay: sessionConfig.newDisplay || '',
      wsUrl: sessionConfig.wsUrl || '',
    };

    this._deviceName = mode === 'demo' ? 'PicoPhone 演示设备' : (this._sessionConfig.serial || 'Android 设备');
    this._screenPower = mode === 'demo' ? true : !this._sessionConfig.turnScreenOff;
    this._locked = mode === 'demo' ? false : undefined;
    this._fps = 0;
    this._renderFps = 0;
    this._latencyMs = 0;
    this._bitrateKbps = 0;
    this._battery = mode === 'demo' ? 87 : undefined;
    this._charging = undefined;

    this._videoDecoder.reset();
    this._audioPlayer.reset();
    this._locked = undefined;
    this._bouncerOpen = undefined;
    this._pocketMode = false;
    this._patternBounds = null;

    if (mode === 'demo') {
      this._decoderMode = 'demo';
      this._startDemoRenderer();
    } else {
      this._stopDemoRenderer();
      this._decoderMode = this._videoDecoder.mode;
    }

    this._setState('connecting', mode === 'demo' ? '正在启动演示体验模式…' : '正在连接手机画面…');
    this._openWebSocket(nonce);
  }

  /**
   * Cleanly disconnect the active session and stop all timers/renderers.
   */
  disconnect() {
    this._connectNonce++;
    this._manualDisconnect = true;
    this._teardownConnection(true);
    this._setState('disconnected', '已断开镜像连接');
  }

  /**
   * Send a high-level device action.
   * @param {string} name
   */
  sendAction(name) {
    if (!name) return;
    if (name === 'screen_off' || name === 'sleep') {
      this._screenPower = false;
    } else if (name === 'screen_on' || name === 'wake' || name === 'swipe_up' || name === 'unlock_bouncer') {
      this._screenPower = true;
    } else if (name === 'power') {
      this._screenPower = !this._screenPower;
    }

    this._sendJson({ type: 'action', name });

    if (this._mode === 'demo' && this._demoRenderer) {
      this._suppressDemoRotateEcho = true;
      try {
        this._demoRenderer.handleAction(name);
      } finally {
        this._suppressDemoRotateEcho = false;
      }
    }
  }

  /**
   * Inject text (supports Chinese/CJK/Emoji + ASCII via backend auto-routing).
   * @param {string} text
   */
  sendText(text) {
    if (typeof text !== 'string' || text.length === 0) return;
    this._sendJson({ type: 'text', text });

    if (this._mode === 'demo' && this._demoRenderer) {
      this._demoRenderer.handleText(text);
    }
  }

  /**
   * Sync clipboard text to the phone (optionally pasting immediately).
   * @param {string} text
   * @param {boolean} [paste=false]
   */
  syncClipboard(text, paste = false) {
    if (typeof text !== 'string') return;
    this._sendJson({ type: 'clipboard', text, paste: Boolean(paste) });

    if (this._mode === 'demo' && this._demoRenderer) {
      this._demoRenderer.handleClipboard(text, Boolean(paste));
    }
  }

  /**
   * Send an Android KeyEvent.
   * @param {'down' | 'up'} action
   * @param {number} keycode
   * @param {number} [metaState=0]
   * @param {number} [repeat=0]
   */
  sendKey(action, keycode, metaState = 0, repeat = 0) {
    const msg = {
      type: 'key',
      action: action === 'up' ? 'up' : 'down',
      keycode: Number(keycode) || 0,
      repeat: Number(repeat) || 0,
      metaState: Number(metaState) || 0,
    };
    this._sendJson(msg);

    if (this._mode === 'demo' && this._demoRenderer) {
      this._demoRenderer.handleKey(msg);
    }
  }

  /**
   * Launch an app on the phone by package/name (CONTRACT Section 4).
   * @param {string} name
   */
  sendStartApp(name) {
    if (!name) return;
    this._sendJson({ type: 'start_app', name: String(name) });
  }

  /**
   * Request dynamic virtual display resize (CONTRACT Section 4).
   * @param {number} width
   * @param {number} height
   */
  sendResizeDisplay(width, height) {
    if (width > 0 && height > 0) {
      this._sendJson({
        type: 'resize_display',
        width: Math.round(width),
        height: Math.round(height),
      });
    }
  }

  /**
   * Mute or unmute mirrored phone audio.
   * @param {boolean} muted
   */
  setAudioMuted(muted) {
    this._options.audioMuted = Boolean(muted);
    this._audioPlayer.setMuted(this._options.audioMuted);
  }

  /**
   * Unlock / resume AudioContext inside a user gesture.
   * @returns {Promise<void>}
   */
  resumeAudio() {
    return this._audioPlayer.resume();
  }

  /**
   * Configure PICO VR Ray-Pointer Anti-Jitter Tap Stabilizer.
   * @param {boolean} enabled
   * @param {number} [deadzonePx=6]
   */
  setAntiJitter(enabled, deadzonePx = 6) {
    this._options.antiJitter = Boolean(enabled);
    if (typeof deadzonePx === 'number' && deadzonePx >= 0) {
      this._options.tapDeadzonePx = deadzonePx;
    }
    this._input.setAntiJitter(this._options.antiJitter, this._options.tapDeadzonePx);
  }

  /**
   * Toggle global keyboard forwarding (set false when modals/IME bar are focused).
   * @param {boolean} enabled
   */
  setKeyboardCapture(enabled) {
    this._input.setKeyboardCapture(Boolean(enabled));
  }

  /**
   * Capture current mirrored canvas frame as a PNG Blob.
   * @returns {Promise<Blob>}
   */
  captureScreenshot() {
    return new Promise((resolve, reject) => {
      if (!this._canvas) {
        reject(new Error('Canvas element is not available'));
        return;
      }
      if (typeof this._canvas.toBlob === 'function') {
        this._canvas.toBlob((blob) => {
          if (blob) resolve(blob);
          else reject(new Error('Failed to encode screenshot PNG'));
        }, 'image/png');
        return;
      }
      reject(new Error('Canvas toBlob API is not supported'));
    });
  }

  /**
   * Return a snapshot of the engine's current state (CONTRACT Section 5).
   */
  getState() {
    return {
      state: this._state,
      mode: this._mode,
      deviceName: this._deviceName,
      width: this._width,
      height: this._height,
      fps: this._fps,
      renderFps: this._renderFps,
      latencyMs: this._latencyMs,
      bitrateKbps: this._bitrateKbps,
      decoderMode: this._decoderMode,
      audioMuted: this._audioPlayer.muted,
      audioState: this._audioPlayer.getAudioState(),
      screenPower: this._screenPower,
      locked: this._locked,
      battery: this._battery,
      charging: this._charging,
    };
  }

  /**
   * Permanently destroy engine and release all DOM listeners, WebCodecs, and audio resources.
   */
  destroy() {
    this.disconnect();
    this._input.detach();
    this._videoDecoder.close();
    this._audioPlayer.close();
  }

  /* ------------------------------------------------------------------------ */
  /*  WebSocket Lifecycle & Binary Framing                                    */
  /* ------------------------------------------------------------------------ */

  _buildWsUrl() {
    const cfg = this._sessionConfig || {};
    if (cfg.wsUrl) return cfg.wsUrl;

    const params = new URLSearchParams();
    params.set('mode', cfg.mode || 'live');
    if (cfg.serial) params.set('serial', cfg.serial);
    if (cfg.maxSize) params.set('maxSize', String(cfg.maxSize));
    if (cfg.maxFps) params.set('maxFps', String(cfg.maxFps));
    if (cfg.bitRate) params.set('bitRate', String(cfg.bitRate));
    params.set('audio', cfg.audio ? '1' : '0');
    if (cfg.audioCodec) params.set('audioCodec', cfg.audioCodec);
    params.set('turnScreenOff', cfg.turnScreenOff ? '1' : '0');
    if (cfg.stayAwake) params.set('stayAwake', '1');
    if (cfg.videoCodec) params.set('videoCodec', cfg.videoCodec);
    if (cfg.newDisplay) params.set('newDisplay', cfg.newDisplay);

    let origin = 'ws://127.0.0.1:8787';
    if (typeof location !== 'undefined' && location.host) {
      const proto = location.protocol === 'https:' ? 'wss:' : 'ws:';
      origin = `${proto}//${location.host}`;
    }
    return `${origin}/ws/session?${params.toString()}`;
  }

  _openWebSocket(nonce) {
    if (typeof WebSocket === 'undefined') {
      this._emitError('当前环境不支持 WebSocket', true);
      return;
    }

    const url = this._buildWsUrl();
    let ws;
    try {
      ws = new WebSocket(url);
    } catch (err) {
      this._emitError(`无法建立 WebSocket 连接: ${err.message}`, true);
      return;
    }

    ws.binaryType = 'arraybuffer';
    this._ws = ws;

    ws.addEventListener('open', () => {
      if (nonce !== this._connectNonce || this._ws !== ws) return;
      this._reconnectAttempts = 0;
      this._input.setEnabled(true);
      this._startTimers();
      this._sendPing();

      if (this._mode === 'demo') {
        this._setState('connected', '演示体验模式已就绪');
      }
    });

    ws.addEventListener('message', (event) => {
      if (nonce !== this._connectNonce || this._ws !== ws) return;
      if (event.data instanceof ArrayBuffer) {
        this._handleBinaryFrame(event.data);
      } else if (typeof Blob !== 'undefined' && event.data instanceof Blob) {
        event.data.arrayBuffer().then((buf) => {
          if (nonce === this._connectNonce && this._ws === ws) {
            this._handleBinaryFrame(buf);
          }
        });
      } else if (typeof event.data === 'string') {
        try {
          this._handleControlEvent(JSON.parse(event.data));
        } catch {
          // Ignore malformed text frame
        }
      }
    });

    ws.addEventListener('error', () => {
      if (nonce !== this._connectNonce || this._ws !== ws) return;
      // Detailed handling occurs in 'close' event (or via 0x05 error message)
    });

    ws.addEventListener('close', (ev) => {
      if (nonce !== this._connectNonce || this._ws !== ws) return;
      this._ws = null;
      this._stopTimers();

      if (this._manualDisconnect || this._fatalError) {
        this._input.setEnabled(false);
        return;
      }

      // Transient network drop -> exponential backoff reconnect!
      if (this._reconnectAttempts < MAX_RECONNECT_ATTEMPTS) {
        const delay = Math.min(RECONNECT_MAX_MS, RECONNECT_BASE_MS * Math.pow(2, this._reconnectAttempts));
        this._reconnectAttempts++;
        this._setState(
          'reconnecting',
          `连接已中断，${Math.round(delay / 1000)}秒后自动重连 (${this._reconnectAttempts}/${MAX_RECONNECT_ATTEMPTS})…`
        );
        this._videoDecoder.reset();
        this._audioPlayer.reset();
        this._reconnectTimer = setTimeout(() => {
          this._reconnectTimer = null;
          if (nonce === this._connectNonce && !this._manualDisconnect && !this._fatalError) {
            this._openWebSocket(nonce);
          }
        }, delay);
      } else {
        this._input.setEnabled(false);
        this._stopDemoRenderer();
        const reason = ev && ev.reason ? ` (${ev.reason})` : '';
        this._emitError(`多次重连失败${reason}，请检查手机无线调试连接`, true);
      }
    });
  }

  _handleBinaryFrame(arrayBuffer) {
    if (!arrayBuffer || arrayBuffer.byteLength < 1) return;
    const view = new Uint8Array(arrayBuffer);
    const tag = view[0];

    switch (tag) {
      case CHANNEL_VIDEO_META: {
        try {
          const meta = JSON.parse(textDecoder.decode(view.subarray(1)));
          this._handleVideoMeta(meta);
        } catch {
          // Ignore malformed JSON
        }
        break;
      }

      case CHANNEL_VIDEO_PACKET: {
        if (view.byteLength < 10) return;
        const flags = view[1];
        const isConfig = (flags & 0x01) !== 0;
        const isKeyFrame = (flags & 0x02) !== 0;
        const dv = new DataView(arrayBuffer);
        const ptsUs = dv.getBigUint64(2, false);
        const payload = view.subarray(10);

        this._videoBytesInWindow += payload.byteLength;
        if (!isConfig) this._packetFramesInWindow++;

        if (this._mode === 'live') {
          this._videoDecoder.feedPacket({
            isConfig,
            isKeyFrame,
            ptsUs,
            data: payload,
          });
        }
        break;
      }

      case CHANNEL_AUDIO_META: {
        try {
          const meta = JSON.parse(textDecoder.decode(view.subarray(1)));
          this._audioPlayer.configure(meta);
          this._emitStats();
        } catch {
          // Ignore malformed JSON
        }
        break;
      }

      case CHANNEL_AUDIO_PACKET: {
        if (view.byteLength < 10) return;
        const flags = view[1];
        const isConfig = (flags & 0x01) !== 0;
        const dv = new DataView(arrayBuffer);
        const ptsUs = dv.getBigUint64(2, false);
        const payload = view.subarray(10);

        this._audioPlayer.feedPacket({
          isConfig,
          ptsUs,
          data: payload,
        });
        break;
      }

      case CHANNEL_CONTROL: {
        try {
          const msg = JSON.parse(textDecoder.decode(view.subarray(1)));
          this._handleControlEvent(msg);
        } catch {
          // Ignore malformed JSON
        }
        break;
      }

      default:
        break;
    }
  }

  _handleVideoMeta(meta) {
    if (!meta) return;
    const deviceName = meta.deviceName || this._deviceName;
    const width = meta.width > 0 ? Math.round(meta.width) : this._width;
    const height = meta.height > 0 ? Math.round(meta.height) : this._height;

    if (meta.codec === 'demo' || this._mode === 'demo') {
      this._mode = 'demo';
      this._decoderMode = 'demo';
      this._startDemoRenderer();
      this._demoRenderer.setDimensions(width, height, false);
    } else {
      this._stopDemoRenderer();
      this._videoDecoder.configureMeta({
        codec: meta.codec,
        width,
        height,
      });
      this._decoderMode = this._videoDecoder.mode;
    }

    this._updateResolution(width, height, deviceName, true);

    if (this._state === 'connecting' || this._state === 'reconnecting') {
      this._setState('connected', `已连接到 ${deviceName}`);
    }
  }

  _handleControlEvent(msg) {
    if (!msg || !msg.type) return;

    switch (msg.type) {
      case 'status': {
        const nextState = msg.state;
        if (nextState) {
          this._setState(nextState, msg.message);
        }
        break;
      }

      case 'clipboard': {
        if (typeof msg.text === 'string') {
          this._dispatch('clipboard', { text: msg.text });
        }
        break;
      }

      case 'ack_clipboard': {
        // Acknowledgement logged silently
        break;
      }

      case 'stats': {
        this._lastServerStatsAt = Date.now();
        if (typeof msg.fps === 'number' && msg.fps >= 0) this._fps = Math.round(msg.fps);
        if (typeof msg.bitrateKbps === 'number' && msg.bitrateKbps >= 0) {
          this._bitrateKbps = Math.round(msg.bitrateKbps);
        }
        if (typeof msg.battery === 'number') this._battery = msg.battery;
        if (typeof msg.charging === 'boolean') this._charging = msg.charging;
        if (typeof msg.screenPower === 'boolean') {
          this._screenPower = msg.screenPower;
          if (this._mode === 'demo' && this._demoRenderer) {
            this._demoRenderer.setScreenPower(msg.screenPower);
          }
        }
        if (typeof msg.locked === 'boolean') {
          this._locked = msg.locked;
        }
        if (typeof msg.bouncerOpen === 'boolean') {
          this._bouncerOpen = msg.bouncerOpen;
        }
        this._pocketMode = Boolean(msg.pocketMode);
        if (msg.patternBounds && typeof msg.patternBounds.yPct === 'number' && typeof msg.patternBounds.sizePct === 'number') {
          this._patternBounds = msg.patternBounds;
        }
        this._emitStats();
        break;
      }

      case 'pong': {
        if (typeof msg.t === 'number') {
          const rtt = Math.max(0, Date.now() - msg.t);
          this._latencyMs =
            this._latencyMs === 0 ? rtt : Math.round(this._latencyMs * 0.65 + rtt * 0.35);
          if (this._demoRenderer) {
            this._demoRenderer.updateTelemetry({ latencyMs: this._latencyMs });
          }
        }
        break;
      }

      case 'error': {
        const message = msg.message || '镜像会话发生未知错误';
        const fatal = Boolean(msg.fatal);
        this._emitError(message, fatal);
        break;
      }

      default:
        break;
    }
  }

  /* ------------------------------------------------------------------------ */
  /*  Demo Renderer Integration                                               */
  /* ------------------------------------------------------------------------ */

  _startDemoRenderer() {
    if (!this._demoRenderer) {
      this._demoRenderer = new DemoRenderer(this._canvas, {
        onFrame: () => {
          this._renderedFramesInWindow++;
        },
        onResolutionChange: (width, height) => {
          this._updateResolution(width, height, this._deviceName, true);
          if (!this._suppressDemoRotateEcho) {
            this._sendJson({ type: 'action', name: 'rotate' });
          }
        },
        onClipboard: (text) => {
          this._dispatch('clipboard', { text });
        },
        onScreenPowerChange: (on) => {
          this._screenPower = on;
          this._emitStats();
        },
      });
    }
    this._demoRenderer.start();
    this._input.setEnabled(true);
    this._input.setDeviceSize(this._demoRenderer.width, this._demoRenderer.height);
  }

  _stopDemoRenderer() {
    if (this._demoRenderer) {
      this._demoRenderer.stop();
      this._demoRenderer = null;
    }
  }

  /* ------------------------------------------------------------------------ */
  /*  Local Input Forwarding                                                  */
  /* ------------------------------------------------------------------------ */

  _handleLocalTouch(msg) {
    this._sendJson(msg);
    if (this._mode === 'demo' && this._demoRenderer) {
      this._demoRenderer.handleTouch(msg);
    }
  }

  _handleLocalScroll(msg) {
    this._sendJson(msg);
    if (this._mode === 'demo' && this._demoRenderer) {
      this._demoRenderer.handleScroll(msg);
    }
  }

  _handleLocalKey(msg) {
    this._sendJson(msg);
    if (this._mode === 'demo' && this._demoRenderer) {
      this._demoRenderer.handleKey(msg);
    }
  }

  /* ------------------------------------------------------------------------ */
  /*  Timers, Telemetry & State Helpers                                       */
  /* ------------------------------------------------------------------------ */

  _startTimers() {
    this._stopTimers();
    this._lastStatsWindowAt = Date.now();
    this._packetFramesInWindow = 0;
    this._renderedFramesInWindow = 0;
    this._videoBytesInWindow = 0;

    this._pingTimer = setInterval(() => this._sendPing(), PING_INTERVAL_MS);
    this._statsTimer = setInterval(() => this._sampleClientStats(), STATS_INTERVAL_MS);
  }

  _stopTimers() {
    if (this._pingTimer) {
      clearInterval(this._pingTimer);
      this._pingTimer = null;
    }
    if (this._statsTimer) {
      clearInterval(this._statsTimer);
      this._statsTimer = null;
    }
  }

  _sendPing() {
    this._sendJson({ type: 'ping', t: Date.now() });
  }

  _sampleClientStats() {
    const now = Date.now();
    const elapsedSec = Math.max(0.25, (now - this._lastStatsWindowAt) / 1000);

    this._renderFps = Math.round(this._renderedFramesInWindow / elapsedSec);
    const clientPacketFps = Math.round(this._packetFramesInWindow / elapsedSec);
    const clientBitrateKbps = Math.round((this._videoBytesInWindow * 8) / 1000 / elapsedSec);

    if (this._mode === 'demo') {
      this._fps = this._renderFps || 60;
      if (this._demoRenderer) {
        this._demoRenderer.updateTelemetry({
          fps: this._fps,
          latencyMs: this._latencyMs || 8,
          audioState: this._audioPlayer.getAudioState(),
          battery: this._battery,
        });
      }
    } else if (now - this._lastServerStatsAt > 2500) {
      this._fps = clientPacketFps || this._renderFps;
      this._bitrateKbps = clientBitrateKbps;
    } else if (this._bitrateKbps === 0 && clientBitrateKbps > 0) {
      this._bitrateKbps = clientBitrateKbps;
    }

    this._packetFramesInWindow = 0;
    this._renderedFramesInWindow = 0;
    this._videoBytesInWindow = 0;
    this._lastStatsWindowAt = now;

    this._emitStats();
  }

  _updateResolution(width, height, deviceName, forceEmit = false) {
    const changed =
      width !== this._width ||
      height !== this._height ||
      (deviceName && deviceName !== this._deviceName);

    this._width = width;
    this._height = height;
    if (deviceName) this._deviceName = deviceName;
    this._input.setDeviceSize(width, height);

    if (changed || forceEmit) {
      this._dispatch('resolution', {
        width: this._width,
        height: this._height,
        orientation: this._width > this._height ? 'landscape' : 'portrait',
        deviceName: this._deviceName,
      });
    }
  }

  _setState(state, message) {
    const prev = this._state;
    this._state = state;
    if (state !== prev || message) {
      this._dispatch('statechange', {
        state,
        message,
        mode: this._mode,
      });
    }
  }

  _emitStats() {
    this._dispatch('stats', {
      fps: this._fps,
      renderFps: this._renderFps,
      latencyMs: this._latencyMs,
      bitrateKbps: this._bitrateKbps,
      decoderMode: this._decoderMode,
      audioState: this._audioPlayer.getAudioState(),
      battery: this._battery,
      charging: this._charging,
      screenPower: this._screenPower,
      locked: this._locked,
      bouncerOpen: this._bouncerOpen,
      pocketMode: this._pocketMode,
      ...(this._patternBounds ? { patternBounds: this._patternBounds } : {}),
    });
  }

  _emitError(message, fatal) {
    if (fatal) {
      this._fatalError = true;
      this._setState('error', message);
    }
    this._dispatch('error', { message, fatal: Boolean(fatal) });
  }

  _sendJson(payload) {
    if (!this._ws || this._ws.readyState !== 1 /* WebSocket.OPEN */) return false;
    try {
      this._ws.send(JSON.stringify(payload));
      return true;
    } catch {
      return false;
    }
  }

  _teardownConnection(stopDemo) {
    if (this._reconnectTimer) {
      clearTimeout(this._reconnectTimer);
      this._reconnectTimer = null;
    }
    this._stopTimers();
    this._input.setEnabled(false);

    if (this._ws) {
      try {
        this._ws.close(1000, 'client disconnect');
      } catch {
        // Ignore
      }
      this._ws = null;
    }

    this._videoDecoder.reset();
    this._audioPlayer.reset();
    this._locked = undefined;
    this._bouncerOpen = undefined;
    this._pocketMode = false;
    this._patternBounds = null;

    if (stopDemo) {
      this._stopDemoRenderer();
    }
  }

  _dispatch(type, detail) {
    this.dispatchEvent(createCustomEvent(type, detail));
  }
}
