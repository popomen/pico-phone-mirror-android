import { spawn } from 'node:child_process';
import crypto from 'node:crypto';
import { EventEmitter } from 'node:events';
import net from 'node:net';
import {
  DEVICE_SCRCPY_SERVER_PATH,
  forwardTcpToAbstract,
  getAdbEnv,
  getAdbPath,
  getDeviceBattery,
  getDeviceLockState,
  getPatternViewBounds,
  pushScrcpyServer,
  removeForward,
  validateSerial,
} from './adb.js';
import {
  ANDROID_KEYCODE,
  AudioStreamParser,
  DEVICE_NAME_FIELD_LENGTH,
  DeviceMessageParser,
  KEY_EVENT_ACTION,
  POINTER_ID_GENERIC_FINGER,
  SCRCPY_VERSION,
  VideoStreamParser,
  backOrScreenOn,
  collapsePanels,
  expandNotificationPanel,
  expandSettingsPanel,
  injectKeycode,
  injectScrollEvent,
  injectText,
  injectTouchEvent,
  isDirectInjectableAscii,
  parseDeviceName,
  resetVideo,
  resizeDisplay,
  rotateDevice,
  scanFile,
  setClipboard,
  setDisplayPower,
  startApp,
} from './scrcpy-protocol.js';

const VALID_VIDEO_CODECS = new Set(['h264', 'h265']);
const VALID_AUDIO_CODECS = new Set(['auto', 'opus', 'raw']);

/**
 * Wraps a net.Socket so chunks arriving during the handshake are buffered
 * instead of dropped before stream parsers attach.
 */
class BufferedSocket {
  constructor(socket) {
    this.socket = socket;
    this.chunks = [];
    this.totalBytes = 0;
    this.ended = false;
    this.error = null;
    this._waiters = [];
    this._detached = false;

    this._onData = (chunk) => {
      if (this._detached) return;
      this.chunks.push(chunk);
      this.totalBytes += chunk.length;
      this._flushWaiters();
    };
    this._onEnd = () => {
      this.ended = true;
      this._flushWaiters();
    };
    this._onClose = () => {
      this.ended = true;
      this._flushWaiters();
    };
    this._onError = (err) => {
      this.error = err;
      this.ended = true;
      this._flushWaiters();
    };

    socket.on('data', this._onData);
    socket.on('end', this._onEnd);
    socket.on('close', this._onClose);
    socket.on('error', this._onError);
  }

  _flushWaiters() {
    while (this._waiters.length > 0) {
      const waiter = this._waiters[0];
      if (this.totalBytes >= waiter.needed) {
        this._waiters.shift();
        waiter.resolve(this._consume(waiter.needed));
      } else if (this.ended) {
        this._waiters.shift();
        waiter.reject(this.error || new Error('Socket closed before expected bytes arrived'));
      } else {
        break;
      }
    }
  }

  _consume(n) {
    const out = Buffer.allocUnsafe(n);
    let written = 0;
    while (written < n && this.chunks.length > 0) {
      const head = this.chunks[0];
      const take = Math.min(n - written, head.length);
      head.copy(out, written, 0, take);
      written += take;
      this.totalBytes -= take;
      if (take === head.length) {
        this.chunks.shift();
      } else {
        this.chunks[0] = head.subarray(take);
      }
    }
    return out;
  }

  readExact(n, timeoutMs = 10000) {
    if (this.totalBytes >= n) {
      return Promise.resolve(this._consume(n));
    }
    if (this.ended) {
      return Promise.reject(this.error || new Error('Socket already closed'));
    }
    return new Promise((resolve, reject) => {
      const timer = setTimeout(() => {
        const idx = this._waiters.indexOf(entry);
        if (idx !== -1) this._waiters.splice(idx, 1);
        reject(new Error(`Timed out waiting for ${n} bytes from scrcpy-server`));
      }, timeoutMs);
      if (typeof timer.unref === 'function') timer.unref();

      const entry = {
        needed: n,
        resolve: (buf) => {
          clearTimeout(timer);
          resolve(buf);
        },
        reject: (err) => {
          clearTimeout(timer);
          reject(err);
        },
      };
      this._waiters.push(entry);
    });
  }

  detachAndDrain() {
    this._detached = true;
    this.socket.off('data', this._onData);
    this.socket.off('end', this._onEnd);
    this.socket.off('close', this._onClose);
    this.socket.off('error', this._onError);
    const remaining = this.chunks.length > 0 ? Buffer.concat(this.chunks) : Buffer.alloc(0);
    this.chunks = [];
    this.totalBytes = 0;
    return remaining;
  }
}

function connectTcp(host, port, timeoutMs = 5000) {
  return new Promise((resolve, reject) => {
    const socket = net.createConnection({ host, port });
    let settled = false;

    const timer = setTimeout(() => {
      if (settled) return;
      settled = true;
      socket.destroy();
      reject(new Error(`TCP connect timeout to ${host}:${port}`));
    }, timeoutMs);
    if (typeof timer.unref === 'function') timer.unref();

    const onConnect = () => {
      if (settled) return;
      settled = true;
      clearTimeout(timer);
      socket.off('error', onError);
      resolve(socket);
    };

    const onError = (err) => {
      if (settled) return;
      settled = true;
      clearTimeout(timer);
      socket.off('connect', onConnect);
      socket.destroy();
      reject(err);
    };

    socket.once('connect', onConnect);
    socket.once('error', onError);
  });
}

export class ScrcpySession extends EventEmitter {
  constructor(options = {}) {
    super();
    const audioEnabled = options.audio !== false;
    const videoCodec = VALID_VIDEO_CODECS.has(options.videoCodec) ? options.videoCodec : 'h264';
    const rawAudioCodec = VALID_AUDIO_CODECS.has(options.audioCodec) ? options.audioCodec : 'opus';
    const audioCodec = rawAudioCodec === 'auto' ? 'opus' : rawAudioCodec;

    this.options = {
      serial: options.serial ? String(options.serial).trim() : '',
      maxSize: Number.isFinite(Number(options.maxSize)) ? Math.max(0, Math.round(Number(options.maxSize))) : 1280,
      maxFps: Number.isFinite(Number(options.maxFps)) ? Math.max(0, Math.round(Number(options.maxFps))) : 60,
      bitRate: Number.isFinite(Number(options.bitRate)) && Number(options.bitRate) > 0
        ? Math.round(Number(options.bitRate))
        : 8000000,
      videoCodec,
      audio: audioEnabled,
      audioCodec,
      turnScreenOff: Boolean(options.turnScreenOff),
      powerOffOnClose: Boolean(options.powerOffOnClose),
      stayAwake: Boolean(options.stayAwake),
      newDisplay: typeof options.newDisplay === 'string' ? options.newDisplay.trim() : '',
      mockServerHost: options.mockServerHost || '127.0.0.1',
      mockServerPort: options.mockServerPort ? Number(options.mockServerPort) : 0,
      statsIntervalMs: options.statsIntervalMs ?? 2000,
      batteryIntervalMs: options.batteryIntervalMs ?? 15000,
      lockPollIntervalMs: options.lockPollIntervalMs ?? 2500,
    };

    this.mode = 'live';
    this.serial = this.options.serial;
    this.deviceName = '';
    this.width = 0;
    this.height = 0;
    this.videoCodec = videoCodec;
    this.audioCodec = audioEnabled ? audioCodec : 'disabled';
    this.screenPower = true;
    this.battery = undefined;
    this.charging = undefined;
    this.locked = undefined;
    this.bouncerOpen = undefined;
    this.pocketMode = false;
    this.patternBounds = null;
    this._patternDetecting = false;

    this._serverProc = null;
    this._serverLogs = [];
    this._serverExited = false;
    this._serverExitError = null;
    this._forwardedPort = 0;
    this._videoSocket = null;
    this._audioSocket = null;
    this._controlSocket = null;

    this._videoParser = new VideoStreamParser({ prependConfigToKeyframes: true });
    this._audioParser = new AudioStreamParser();
    this._deviceMsgParser = new DeviceMessageParser();

    this._clipboardSeq = 1n;
    this._frameCount = 0;
    this._byteCount = 0;
    this._lastFps = 0;
    this._lastBitrateKbps = 0;
    this._lastStatsTs = Date.now();
    this._statsTimer = null;
    this._batteryTimer = null;
    this._lockTimer = null;
    this._lockPolling = false;
    this._pendingTimers = new Set();
    this._started = false;
    this._closed = false;
  }

  _buildServerArgs(scid) {
    const args = [
      '-s',
      this.serial,
      'shell',
      `CLASSPATH=${DEVICE_SCRCPY_SERVER_PATH}`,
      'app_process',
      '/',
      'com.genymobile.scrcpy.Server',
      SCRCPY_VERSION,
      `scid=${scid}`,
      'log_level=info',
      'tunnel_forward=true',
    ];

    if (this.options.bitRate > 0) {
      args.push(`video_bit_rate=${this.options.bitRate}`);
    }
    if (this.options.maxSize > 0) {
      args.push(`max_size=${this.options.maxSize}`);
    }
    if (this.options.maxFps > 0) {
      args.push(`max_fps=${this.options.maxFps}`);
    }
    if (this.options.videoCodec && this.options.videoCodec !== 'h264') {
      args.push(`video_codec=${this.options.videoCodec}`);
    }
    if (!this.options.audio) {
      args.push('audio=false');
    } else if (this.options.audioCodec && this.options.audioCodec !== 'opus') {
      args.push(`audio_codec=${this.options.audioCodec}`);
    }
    if (this.options.powerOffOnClose) {
      args.push('power_off_on_close=true');
    }
    if (this.options.stayAwake) {
      args.push('stay_awake=true');
    }
    if (this.options.newDisplay) {
      if (!/^[0-9x/+-]+$/i.test(this.options.newDisplay)) {
        throw new Error(`无效的 newDisplay 参数: ${this.options.newDisplay}`);
      }
      args.push(`new_display=${this.options.newDisplay}`);
    }

    return args;
  }

  async _connectFirstSocketWithRetry(host, port) {
    const isMock = this.options.mockServerPort > 0;
    const maxAttempts = isMock ? 40 : 100;
    const retryDelayMs = isMock ? 25 : 100;

    for (let attempt = 1; attempt <= maxAttempts; attempt++) {
      if (this._closed) {
        throw new Error('会话已关闭');
      }
      if (this._serverExited) {
        const msg = this._serverLogs.slice(-6).join('\n').trim();
        throw new Error(msg || this._serverExitError || 'scrcpy-server 在连接建立前退出');
      }

      let sock = null;
      try {
        sock = await connectTcp(host, port, 3000);
        const buffered = new BufferedSocket(sock);
        // Must receive the 1 dummy byte to verify scrcpy-server accepted behind adb forward
        await buffered.readExact(1, isMock ? 2000 : 1500);
        return buffered;
      } catch {
        if (sock) {
          sock.destroy();
        }
        if (attempt < maxAttempts && !this._closed && !this._serverExited) {
          await new Promise((r) => setTimeout(r, retryDelayMs));
        }
      }
    }

    const tail = this._serverLogs.slice(-6).join('\n').trim();
    throw new Error(tail ? `连接 scrcpy-server 超时: ${tail}` : '连接手机 scrcpy-server 超时，请确认手机已解锁并允许调试');
  }

  async start() {
    if (this._started || this._closed) return;
    this._started = true;

    const isMock = this.options.mockServerPort > 0;
    if (!isMock) {
      this.serial = validateSerial(this.serial);
    }

    this.emit('status', { state: 'connecting', message: '正在启动手机投屏服务...' });

    const scid = (crypto.randomBytes(4).readUInt32BE(0) & 0x7fffffff).toString(16).padStart(8, '0');
    const socketName = `scrcpy_${scid}`;

    let connectHost = this.options.mockServerHost;
    let connectPort = this.options.mockServerPort;

    try {
      if (!isMock) {
        await pushScrcpyServer(this.serial);
        if (this._closed) return;

        this._forwardedPort = await forwardTcpToAbstract(this.serial, socketName);
        connectHost = '127.0.0.1';
        connectPort = this._forwardedPort;

        const args = this._buildServerArgs(scid);
        const proc = spawn(getAdbPath(), args, {
          env: getAdbEnv(),
          stdio: ['ignore', 'pipe', 'pipe'],
        });
        this._serverProc = proc;

        const captureLog = (chunk) => {
          const text = chunk.toString('utf8').trim();
          if (!text) return;
          for (const line of text.split(/\r?\n/)) {
            if (line) {
              this._serverLogs.push(line);
              if (this._serverLogs.length > 50) this._serverLogs.shift();
            }
          }
        };
        proc.stdout?.on('data', captureLog);
        proc.stderr?.on('data', captureLog);
        proc.on('error', (err) => {
          this._serverExited = true;
          this._serverExitError = err.message;
        });
        proc.on('exit', (code, signal) => {
          this._serverExited = true;
          if (!this._closed && this._videoSocket) {
            this.emit('status', {
              state: 'disconnected',
              message: `手机投屏服务已退出 (code=${code ?? signal ?? 'unknown'})`,
            });
            this.close();
          }
        });
      }

      // 1. Connect video socket with retry + 1 dummy byte handshake
      const bufferedVideo = await this._connectFirstSocketWithRetry(connectHost, connectPort);
      if (this._closed) {
        bufferedVideo.socket.destroy();
        return;
      }

      // 2. Connect audio socket (if enabled) — NO dummy byte
      let bufferedAudio = null;
      if (this.options.audio) {
        const audioSock = await connectTcp(connectHost, connectPort, 5000);
        bufferedAudio = new BufferedSocket(audioSock);
      }

      // 3. Connect control socket — NO dummy byte, TCP_NODELAY enabled
      const controlSock = await connectTcp(connectHost, connectPort, 5000);
      controlSock.setNoDelay(true);
      const bufferedControl = new BufferedSocket(controlSock);

      // 4. Remove adb forward immediately (tunnel no longer needed once sockets accepted)
      if (!isMock && this._forwardedPort) {
        const portToRemove = this._forwardedPort;
        this._forwardedPort = 0;
        removeForward(this.serial, portToRemove).catch(() => {});
      }

      // 5. Read 64-byte UTF-8 null-padded deviceName from video socket
      const nameBuf = await bufferedVideo.readExact(DEVICE_NAME_FIELD_LENGTH, 8000);
      this.deviceName = parseDeviceName(nameBuf) || this.serial || 'Android 设备';

      if (this._closed) {
        bufferedVideo.socket.destroy();
        bufferedAudio?.socket.destroy();
        bufferedControl.socket.destroy();
        return;
      }

      // Store sockets and drain buffered bytes into streaming parsers
      this._videoSocket = bufferedVideo.socket;
      this._audioSocket = bufferedAudio ? bufferedAudio.socket : null;
      this._controlSocket = bufferedControl.socket;

      const videoRemainder = bufferedVideo.detachAndDrain();
      const audioRemainder = bufferedAudio ? bufferedAudio.detachAndDrain() : Buffer.alloc(0);
      const controlRemainder = bufferedControl.detachAndDrain();

      this._attachParsers();

      // Notify connected before streaming packets
      this.emit('status', {
        state: 'connected',
        message: `已连接到 ${this.deviceName}`,
        deviceName: this.deviceName,
      });

      if (!this.options.audio) {
        this.emit('audio_meta', { codec: 'disabled', sampleRate: 48000, channels: 2 });
      }

      // Optional turnScreenOff immediately after control socket connects
      if (this.options.turnScreenOff) {
        this.sendControl(setDisplayPower(false));
        this.screenPower = false;
      }

      // Replay any already-received bytes into parsers
      if (videoRemainder.length > 0) {
        this._handleVideoData(videoRemainder);
      }
      if (this._audioSocket && audioRemainder.length > 0) {
        this._handleAudioData(audioRemainder);
      }
      if (controlRemainder.length > 0) {
        this._handleControlData(controlRemainder);
      }

      // Start stats & battery polling
      this._startTelemetry(isMock);
    } catch (err) {
      await this.close();
      throw err;
    }
  }

  _attachParsers() {
    this._videoParser.on('codec', (ev) => {
      this.videoCodec = ev.codec;
    });

    this._videoParser.on('session', (ev) => {
      this.width = ev.width;
      this.height = ev.height;
      this.videoCodec = ev.codec;
      this.emit('video_meta', {
        deviceName: this.deviceName,
        codec: ev.codec,
        width: ev.width,
        height: ev.height,
        clientResized: ev.clientResized,
      });
    });

    this._videoParser.on('packet', (ev) => {
      if (!ev.isConfig) {
        this._frameCount++;
      }
      this._byteCount += ev.data.length;
      this.emit('video_packet', ev);
    });

    this._videoParser.on('error', (err) => {
      this.emit('error', { message: err.message, fatal: true });
      this.close();
    });

    this._videoParser.on('disabled', () => {
      this.emit('error', { message: '设备端禁用了视频流', fatal: true });
      this.close();
    });

    this._videoSocket.on('data', (chunk) => this._handleVideoData(chunk));
    this._videoSocket.on('error', (err) => {
      if (!this._closed) {
        this.emit('error', { message: `视频连接错误: ${err.message}`, fatal: true });
        this.close();
      }
    });
    this._videoSocket.on('close', () => {
      if (!this._closed) {
        this.close();
      }
    });

    if (this._audioSocket) {
      this._audioParser.on('codec', (ev) => {
        this.audioCodec = ev.codec;
        this.emit('audio_meta', {
          codec: ev.codec,
          sampleRate: ev.sampleRate,
          channels: ev.channels,
        });
      });

      this._audioParser.on('disabled', () => {
        this.audioCodec = 'disabled';
        this.emit('audio_meta', { codec: 'disabled', sampleRate: 48000, channels: 2 });
        if (this._audioSocket) {
          this._audioSocket.destroy();
          this._audioSocket = null;
        }
      });

      this._audioParser.on('error', () => {
        // Audio failure degrades cleanly to video-only
        this.audioCodec = 'disabled';
        this.emit('audio_meta', { codec: 'disabled', sampleRate: 48000, channels: 2 });
        if (this._audioSocket) {
          this._audioSocket.destroy();
          this._audioSocket = null;
        }
      });

      this._audioParser.on('packet', (ev) => {
        this._byteCount += ev.data.length;
        this.emit('audio_packet', ev);
      });

      this._audioSocket.on('data', (chunk) => this._handleAudioData(chunk));
      this._audioSocket.on('error', () => {
        // Non-fatal: continue mirroring video-only
        if (this._audioSocket) {
          this._audioSocket.destroy();
          this._audioSocket = null;
        }
      });
    }

    this._deviceMsgParser.on('clipboard', (msg) => {
      this.emit('clipboard', { text: msg.text });
    });
    this._deviceMsgParser.on('ack_clipboard', (msg) => {
      this.emit('ack_clipboard', { sequence: Number(msg.sequence) });
    });
    this._deviceMsgParser.on('uhid_output', (msg) => {
      this.emit('uhid_output', msg);
    });
    this._deviceMsgParser.on('error', (err) => {
      if (!this._closed) {
        this.emit('error', { message: `控制通道解析错误: ${err.message}`, fatal: false });
      }
    });

    this._controlSocket.on('data', (chunk) => this._handleControlData(chunk));
    this._controlSocket.on('error', (err) => {
      if (!this._closed) {
        this.emit('error', { message: `控制通道连接错误: ${err.message}`, fatal: false });
      }
    });
  }

  _handleVideoData(chunk) {
    if (this._closed) return;
    try {
      this._videoParser.push(chunk);
    } catch (err) {
      this.emit('error', { message: err.message, fatal: true });
      this.close();
    }
  }

  _handleAudioData(chunk) {
    if (this._closed) return;
    try {
      this._audioParser.push(chunk);
    } catch {
      this.audioCodec = 'disabled';
      this.emit('audio_meta', { codec: 'disabled', sampleRate: 48000, channels: 2 });
      if (this._audioSocket) {
        this._audioSocket.destroy();
        this._audioSocket = null;
      }
    }
  }

  _handleControlData(chunk) {
    if (this._closed) return;
    try {
      this._deviceMsgParser.push(chunk);
    } catch {
      // Handled via parser error event
    }
  }

  _emitStats(fps = this._lastFps, bitrateKbps = this._lastBitrateKbps) {
    this.emit('stats', {
      fps,
      bitrateKbps,
      ...(this.battery !== undefined ? { battery: this.battery } : {}),
      ...(this.charging !== undefined ? { charging: this.charging } : {}),
      ...(typeof this.locked === 'boolean' ? { locked: this.locked } : {}),
      ...(typeof this.bouncerOpen === 'boolean' ? { bouncerOpen: this.bouncerOpen } : {}),
      ...(this.pocketMode ? { pocketMode: true } : {}),
      ...(this.patternBounds ? { patternBounds: this.patternBounds } : {}),
      screenPower: this.screenPower,
      mode: 'live',
    });
  }

  _scheduleTimer(fn, delayMs) {
    const timer = setTimeout(() => {
      this._pendingTimers.delete(timer);
      if (!this._closed) {
        fn();
      }
    }, delayMs);
    if (typeof timer.unref === 'function') timer.unref();
    this._pendingTimers.add(timer);
    return timer;
  }

  async _pollLockState() {
    if (this._closed || this._lockPolling || this.options.mockServerPort > 0 || !this.serial) {
      return;
    }
    this._lockPolling = true;
    try {
      const state = await getDeviceLockState(this.serial);
      if (this._closed || typeof state.locked !== 'boolean') {
        return;
      }
      const nextBouncer = typeof state.bouncerOpen === 'boolean' ? state.bouncerOpen : false;
      const nextPocket = Boolean(state.pocketMode);
      const changed =
        this.locked !== state.locked ||
        this.bouncerOpen !== nextBouncer ||
        this.pocketMode !== nextPocket;
      this.locked = state.locked;
      this.bouncerOpen = nextBouncer;
      this.pocketMode = nextPocket;
      if (changed) {
        this._emitStats();
      }
    } catch {
      // Ignore transient lock state polling failures
    } finally {
      this._lockPolling = false;
    }
  }

  _scheduleLockRepoll(delayMs = 600) {
    if (this._closed || this.options.mockServerPort > 0 || !this.serial) {
      return;
    }
    this._scheduleTimer(() => {
      this._pollLockState();
    }, delayMs);
  }

  async _detectPatternBounds() {
    if (this._closed || this._patternDetecting || this.patternBounds || this.options.mockServerPort > 0 || !this.serial) {
      return;
    }
    this._patternDetecting = true;
    try {
      const bounds = await getPatternViewBounds(this.serial);
      if (!this._closed && bounds) {
        this.patternBounds = bounds;
        this._emitStats();
      }
    } catch {
      // Best-effort only
    } finally {
      this._patternDetecting = false;
    }
  }

  _injectSwipeRightPocketExit() {
    if (this._closed) return false;
    const width = this.width || 1080;
    const height = this.height || 2400;
    const startX = Math.round(width * 0.24);
    const endX = Math.round(width * 0.84);
    const y = Math.round(height * 0.84);
    const steps = 12;
    const stepDelayMs = 28;

    const ok = this.sendControl(
      injectTouchEvent({
        action: 'down',
        pointerId: POINTER_ID_GENERIC_FINGER,
        x: startX,
        y,
        width,
        height,
        pressure: 1.0,
      })
    );
    if (!ok) return false;

    for (let i = 1; i <= steps; i++) {
      const x = Math.round(startX + ((endX - startX) * i) / steps);
      this._scheduleTimer(() => {
        this.sendControl(
          injectTouchEvent({
            action: 'move',
            pointerId: POINTER_ID_GENERIC_FINGER,
            x,
            y,
            width,
            height,
            pressure: 1.0,
          })
        );
      }, i * stepDelayMs);
    }

    this._scheduleTimer(() => {
      this.sendControl(
        injectTouchEvent({
          action: 'up',
          pointerId: POINTER_ID_GENERIC_FINGER,
          x: endX,
          y,
          width,
          height,
          pressure: 0.0,
        })
      );
    }, (steps + 1) * stepDelayMs);

    return true;
  }

  _injectSwipeUp() {
    if (this._closed) return false;
    const width = this.width || 1080;
    const height = this.height || 2400;
    const x = Math.round(width * 0.5);
    const startY = Math.round(height * 0.86);
    const endY = Math.round(height * 0.28);
    const steps = 8;
    const stepDelayMs = 20;

    const ok = this.sendControl(
      injectTouchEvent({
        action: 'down',
        pointerId: POINTER_ID_GENERIC_FINGER,
        x,
        y: startY,
        width,
        height,
        pressure: 1.0,
      })
    );
    if (!ok) return false;

    for (let i = 1; i <= steps; i++) {
      const y = Math.round(startY + ((endY - startY) * i) / steps);
      this._scheduleTimer(() => {
        this.sendControl(
          injectTouchEvent({
            action: 'move',
            pointerId: POINTER_ID_GENERIC_FINGER,
            x,
            y,
            width,
            height,
            pressure: 1.0,
          })
        );
      }, i * stepDelayMs);
    }

    this._scheduleTimer(() => {
      this.sendControl(
        injectTouchEvent({
          action: 'up',
          pointerId: POINTER_ID_GENERIC_FINGER,
          x,
          y: endY,
          width,
          height,
          pressure: 0.0,
        })
      );
    }, (steps + 1) * stepDelayMs);

    return true;
  }

  _startTelemetry(isMock) {
    this._lastStatsTs = Date.now();
    this._frameCount = 0;
    this._byteCount = 0;
    this._lastFps = 0;
    this._lastBitrateKbps = 0;

    if (this.options.statsIntervalMs > 0) {
      this._statsTimer = setInterval(() => {
        if (this._closed) return;
        const now = Date.now();
        const elapsedSec = Math.max(0.1, (now - this._lastStatsTs) / 1000);
        const fps = Math.round(this._frameCount / elapsedSec);
        const bitrateKbps = Math.round((this._byteCount * 8) / 1000 / elapsedSec);
        this._frameCount = 0;
        this._byteCount = 0;
        this._lastStatsTs = now;
        this._lastFps = fps;
        this._lastBitrateKbps = bitrateKbps;

        this._emitStats(fps, bitrateKbps);
      }, this.options.statsIntervalMs);
      if (typeof this._statsTimer.unref === 'function') this._statsTimer.unref();
    }

    if (!isMock && this.options.batteryIntervalMs > 0) {
      const pollBattery = async () => {
        if (this._closed) return;
        try {
          const info = await getDeviceBattery(this.serial);
          if (this._closed) return;
          if (info.level !== null) this.battery = info.level;
          this.charging = info.charging;
        } catch {
          // Ignore transient battery query failures
        }
      };
      pollBattery();
      this._batteryTimer = setInterval(pollBattery, this.options.batteryIntervalMs);
      if (typeof this._batteryTimer.unref === 'function') this._batteryTimer.unref();
    }

    if (!isMock && this.options.lockPollIntervalMs > 0) {
      this._pollLockState();
      this._lockTimer = setInterval(() => {
        this._pollLockState();
      }, this.options.lockPollIntervalMs);
      if (typeof this._lockTimer.unref === 'function') this._lockTimer.unref();
    }
  }

  // ==========================================================================
  // Control Methods (Client -> Phone)
  // ==========================================================================

  sendControl(buffer) {
    if (this._closed || !this._controlSocket || this._controlSocket.destroyed || !this._controlSocket.writable) {
      return false;
    }
    try {
      return this._controlSocket.write(buffer);
    } catch {
      return false;
    }
  }

  sendTouch(msg) {
    const pointerId =
      msg.pointerId === undefined || msg.pointerId === null
        ? POINTER_ID_GENERIC_FINGER
        : msg.pointerId;
    return this.sendControl(
      injectTouchEvent({
        action: msg.action,
        pointerId,
        x: msg.x,
        y: msg.y,
        width: msg.width || this.width,
        height: msg.height || this.height,
        pressure: msg.pressure,
        actionButton: msg.actionButton ?? 0,
        buttons: msg.buttons ?? 0,
      })
    );
  }

  sendScroll(msg) {
    return this.sendControl(
      injectScrollEvent({
        x: msg.x,
        y: msg.y,
        width: msg.width || this.width,
        height: msg.height || this.height,
        hScroll: msg.hScroll ?? 0,
        vScroll: msg.vScroll ?? 0,
        buttons: msg.buttons ?? 0,
      })
    );
  }

  sendKey(msg) {
    return this.sendControl(
      injectKeycode({
        action: msg.action,
        keycode: msg.keycode,
        repeat: msg.repeat ?? 0,
        metaState: msg.metaState ?? 0,
      })
    );
  }

  sendText(text) {
    if (typeof text !== 'string' || text.length === 0) {
      return false;
    }
    if (isDirectInjectableAscii(text)) {
      return this.sendControl(injectText(text));
    }
    // Unicode / CJK / Chinese / Emoji / >300B: set clipboard with paste=true
    const sequence = this._clipboardSeq++;
    return this.sendControl(setClipboard({ sequence, text, paste: true }));
  }

  sendClipboard(text, paste = false) {
    const sequence = this._clipboardSeq++;
    return this.sendControl(setClipboard({ sequence, text: String(text ?? ''), paste: Boolean(paste) }));
  }

  _sendKeyTap(keycode) {
    const ok1 = this.sendControl(injectKeycode(KEY_EVENT_ACTION.DOWN, keycode, 0, 0));
    const ok2 = this.sendControl(injectKeycode(KEY_EVENT_ACTION.UP, keycode, 0, 0));
    return ok1 && ok2;
  }

  sendAction(name) {
    switch (name) {
      case 'home':
        return this._sendKeyTap(ANDROID_KEYCODE.HOME);
      case 'back': {
        const ok1 = this.sendControl(backOrScreenOn(KEY_EVENT_ACTION.DOWN));
        const ok2 = this.sendControl(backOrScreenOn(KEY_EVENT_ACTION.UP));
        return ok1 && ok2;
      }
      case 'recents':
        return this._sendKeyTap(ANDROID_KEYCODE.APP_SWITCH);
      case 'power': {
        const ok = this._sendKeyTap(ANDROID_KEYCODE.POWER);
        this._scheduleLockRepoll(600);
        return ok;
      }
      case 'wake': {
        this.screenPower = true;
        const ok = this._sendKeyTap(ANDROID_KEYCODE.WAKEUP);
        this._scheduleLockRepoll(600);
        return ok;
      }
      case 'swipe_up': {
        const ok = this._injectSwipeUp();
        this._scheduleLockRepoll(600);
        return ok;
      }
      case 'unlock_bouncer': {
        this.screenPower = true;
        // Wake phone cleanly (Motorola Android 16 wake animation takes ~500ms before accepting input/MENU)
        const ok = this._sendKeyTap(ANDROID_KEYCODE.WAKEUP);
        this._scheduleTimer(async () => {
          await this._pollLockState();
          if (this._closed) return;
          // If Motorola Pocket Mistouch Prevention (ProximityFalsingCover) is blocking touch, slide right to exit it first!
          if (this.pocketMode) {
            this._injectSwipeRightPocketExit();
            this._scheduleTimer(() => {
              this._sendKeyTap(ANDROID_KEYCODE.MENU);
              this._scheduleLockRepoll(500);
            }, 520);
            return;
          }
          this._sendKeyTap(ANDROID_KEYCODE.MENU);
          this._scheduleTimer(async () => {
            await this._pollLockState();
            if (!this._closed && this.locked === true && !this.bouncerOpen) {
              this._sendKeyTap(ANDROID_KEYCODE.WAKEUP);
              this._scheduleTimer(() => {
                this._sendKeyTap(ANDROID_KEYCODE.MENU);
                this._scheduleLockRepoll(450);
              }, 300);
            } else if (!this._closed && this.bouncerOpen) {
              this._detectPatternBounds();
            }
          }, 550);
        }, 550);
        return ok;
      }
      case 'sleep':
        this.screenPower = false;
        return this._sendKeyTap(ANDROID_KEYCODE.SLEEP);
      case 'volume_up':
        return this._sendKeyTap(ANDROID_KEYCODE.VOLUME_UP);
      case 'volume_down':
        return this._sendKeyTap(ANDROID_KEYCODE.VOLUME_DOWN);
      case 'rotate':
        return this.sendControl(rotateDevice());
      case 'expand_notifications':
        return this.sendControl(expandNotificationPanel());
      case 'expand_settings':
        return this.sendControl(expandSettingsPanel());
      case 'collapse_panels':
        return this.sendControl(collapsePanels());
      case 'screen_off':
        this.screenPower = false;
        this._emitStats();
        return this.sendControl(setDisplayPower(false));
      case 'screen_on':
        this.screenPower = true;
        this._emitStats();
        return this.sendControl(setDisplayPower(true));
      case 'reset_video':
        return this.sendControl(resetVideo());
      default:
        return false;
    }
  }

  startApp(name) {
    if (!name) return false;
    return this.sendControl(startApp(String(name)));
  }

  resizeDisplay(width, height) {
    if (!width || !height) return false;
    return this.sendControl(resizeDisplay(width, height));
  }

  scanFile(remotePath) {
    if (!remotePath) return false;
    return this.sendControl(scanFile(String(remotePath)));
  }

  async close() {
    if (this._closed) return;
    this._closed = true;

    if (this._statsTimer) {
      clearInterval(this._statsTimer);
      this._statsTimer = null;
    }
    if (this._batteryTimer) {
      clearInterval(this._batteryTimer);
      this._batteryTimer = null;
    }
    if (this._lockTimer) {
      clearInterval(this._lockTimer);
      this._lockTimer = null;
    }
    for (const timer of this._pendingTimers) {
      clearTimeout(timer);
    }
    this._pendingTimers.clear();

    for (const sock of [this._videoSocket, this._audioSocket, this._controlSocket]) {
      if (sock) {
        try {
          sock.removeAllListeners();
          sock.destroy();
        } catch {
          // Ignore
        }
      }
    }
    this._videoSocket = null;
    this._audioSocket = null;
    this._controlSocket = null;

    if (this._forwardedPort && this.serial) {
      const port = this._forwardedPort;
      this._forwardedPort = 0;
      await removeForward(this.serial, port);
    }

    if (this._serverProc) {
      const proc = this._serverProc;
      this._serverProc = null;
      if (proc.exitCode === null && !proc.killed) {
        try {
          proc.kill('SIGTERM');
          const killTimer = setTimeout(() => {
            try {
              if (proc.exitCode === null) proc.kill('SIGKILL');
            } catch {
              // Ignore
            }
          }, 800);
          if (typeof killTimer.unref === 'function') killTimer.unref();
        } catch {
          // Ignore
        }
      }
    }

    this.emit('status', { state: 'disconnected' });
    this.emit('close');
  }
}
