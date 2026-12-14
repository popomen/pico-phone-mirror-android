import { EventEmitter } from 'node:events';

/**
 * Simulated Android phone session for "演示体验模式" (mode=demo).
 * Emits standard video/audio metadata, telemetry stats, clipboard echo,
 * and handles rotate / display power / text / clipboard actions without ADB.
 */
export class DemoSession extends EventEmitter {
  constructor(options = {}) {
    super();
    this.mode = 'demo';
    this.serial = 'demo-device';
    this.deviceName = options.deviceName || 'PicoPhone 演示手机';
    this.width = options.width || 1080;
    this.height = options.height || 2400;
    this.battery = options.battery ?? 87;
    this.charging = Boolean(options.charging ?? false);
    this.screenPower = true;
    this.locked = false;
    this._statsIntervalMs = options.statsIntervalMs ?? 2000;
    this._clipboardSeq = 1;
    this._statsTimer = null;
    this._started = false;
    this._closed = false;
  }

  async start() {
    if (this._started || this._closed) return;
    this._started = true;

    this.emit('status', {
      state: 'connected',
      message: '演示体验模式已就绪',
      deviceName: this.deviceName,
    });

    this.emit('video_meta', {
      deviceName: this.deviceName,
      codec: 'demo',
      width: this.width,
      height: this.height,
    });

    this.emit('audio_meta', {
      codec: 'disabled',
      sampleRate: 48000,
      channels: 2,
    });

    this._emitStats();

    if (this._statsIntervalMs > 0) {
      this._statsTimer = setInterval(() => {
        if (!this._closed) {
          this._emitStats();
        }
      }, this._statsIntervalMs);
      if (typeof this._statsTimer.unref === 'function') {
        this._statsTimer.unref();
      }
    }
  }

  _emitStats() {
    this.emit('stats', {
      fps: this.screenPower ? 60 : 0,
      bitrateKbps: 0,
      battery: this.battery,
      charging: this.charging,
      locked: this.locked,
      screenPower: this.screenPower,
      mode: 'demo',
    });
  }

  sendTouch() {
    return !this._closed;
  }

  sendScroll() {
    return !this._closed;
  }

  sendKey() {
    return !this._closed;
  }

  sendText(text) {
    if (this._closed || typeof text !== 'string') return false;
    return true;
  }

  sendClipboard(text, _paste = false) {
    if (this._closed) return false;
    const str = String(text ?? '');
    const sequence = this._clipboardSeq++;
    this.emit('ack_clipboard', { sequence });
    this.emit('clipboard', { text: str });
    return true;
  }

  sendAction(name) {
    if (this._closed) return false;
    switch (name) {
      case 'rotate': {
        const nextWidth = this.height;
        const nextHeight = this.width;
        this.width = nextWidth;
        this.height = nextHeight;
        this.emit('video_meta', {
          deviceName: this.deviceName,
          codec: 'demo',
          width: this.width,
          height: this.height,
        });
        return true;
      }
      case 'screen_off':
      case 'sleep':
        this.screenPower = false;
        this._emitStats();
        return true;
      case 'screen_on':
      case 'wake':
        this.screenPower = true;
    this.locked = false;
        this._emitStats();
        return true;
      case 'power':
        this.screenPower = !this.screenPower;
        this._emitStats();
        return true;
      case 'swipe_up':
        return true;
      case 'reset_video':
        this.emit('video_meta', {
          deviceName: this.deviceName,
          codec: 'demo',
          width: this.width,
          height: this.height,
        });
        return true;
      default:
        return true;
    }
  }

  startApp() {
    return !this._closed;
  }

  resizeDisplay(width, height) {
    if (this._closed || !width || !height) return false;
    this.width = Math.round(Number(width));
    this.height = Math.round(Number(height));
    this.emit('video_meta', {
      deviceName: this.deviceName,
      codec: 'demo',
      width: this.width,
      height: this.height,
      clientResized: true,
    });
    return true;
  }

  scanFile() {
    return !this._closed;
  }

  async close() {
    if (this._closed) return;
    this._closed = true;
    if (this._statsTimer) {
      clearInterval(this._statsTimer);
      this._statsTimer = null;
    }
    this.emit('status', { state: 'disconnected' });
    this.emit('close');
  }
}
