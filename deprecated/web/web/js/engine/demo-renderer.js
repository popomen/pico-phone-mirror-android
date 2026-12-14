/**
 * DemoRenderer: 60fps interactive simulated Android 16 phone rendered onto <canvas>
 * for PicoPhone Mirror's "演示体验模式" (mode === 'demo').
 *
 * Features:
 * - Realistic Android 16 Material You aurora wallpaper + live status bar (clock, 5G, Wi-Fi, battery)
 * - 6 fully interactive apps:
 *     1. 备忘录 (Notes) — live English + Chinese/Emoji text editing, Backspace/Enter, copy to host clipboard
 *     2. 音乐 (Music) — interactive tracks, play/pause, scrubbing progress bar, 60fps animated equalizer
 *     3. 天气 (Weather) — animated clouds & sun glow, scrollable hourly + 5-day forecast
 *     4. 相册 (Gallery) — 6 procedural spatial artworks, full-screen lightbox with pinch-to-zoom & pan!
 *     5. 设置 (Settings) — real-time PICO Mirror diagnostics & interactive toggles (theme, screen-off demo)
 *     6. 计算器 (Calculator) — working calculator with touch & physical keyboard input
 * - Swipe-down notification shade & quick settings
 * - Bottom navigation/gesture bar + Recents app switcher
 * - Volume HUD overlay, smooth screen-off OLED dark mode, portrait <-> landscape rotation
 */

import { ANDROID_KEYCODES, ANDROID_META } from './android-keycodes.js';

const PORTRAIT_SIZE = { width: 1080, height: 2400 };
const LANDSCAPE_SIZE = { width: 2400, height: 1080 };

const APP_LIST = [
  { id: 'notes', name: '备忘录', subtitle: '支持中英文输入', accent: '#f59e0b', bg: ['#fbbf24', '#d97706'] },
  { id: 'music', name: '音乐', subtitle: '空间音频均衡器', accent: '#ec4899', bg: ['#f472b6', '#db2777'] },
  { id: 'weather', name: '天气', subtitle: '北京 22° 多云', accent: '#38bdf8', bg: ['#38bdf8', '#2563eb'] },
  { id: 'gallery', name: '相册', subtitle: '支持双指捏合缩放', accent: '#a855f7', bg: ['#c084fc', '#7c3aed'] },
  { id: 'settings', name: '设置', subtitle: 'PICO 镜像状态', accent: '#64748b', bg: ['#94a3b8', '#475569'] },
  { id: 'calculator', name: '计算器', subtitle: '快捷空间计算', accent: '#10b981', bg: ['#34d399', '#059669'] },
];

const MUSIC_TRACKS = [
  { title: 'Spatial Horizon', artist: 'PICO Studio · 杜比空间音频', duration: 224, colors: ['#ec4899', '#6366f1'] },
  { title: '云端漫步 (Midnight Drift)', artist: 'Aurora Synth Collective', duration: 198, colors: ['#06b6d4', '#3b82f6'] },
  { title: '星际玻璃 (Glass Orbit)', artist: 'XR Ambient Lab', duration: 256, colors: ['#a855f7', '#ec4899'] },
];

const GALLERY_PHOTOS = [
  { title: '冰川极光', tag: 'PICO 空间摄影', palette: ['#0f172a', '#06b6d4', '#10b981', '#a855f7'] },
  { title: '霓虹雨夜', tag: '赛博都市', palette: ['#1e1b4b', '#ec4899', '#f43f5e', '#38bdf8'] },
  { title: '金色沙丘', tag: '日落时刻', palette: ['#451a03', '#f59e0b', '#fb7185', '#fde047'] },
  { title: '深海微光', tag: '蔚蓝秘境', palette: ['#082f49', '#0284c7', '#2dd4bf', '#bae6fd'] },
  { title: '星云深处', tag: '深空望远镜', palette: ['#090b10', '#7c3aed', '#f472b6', '#60a5fa'] },
  { title: '钛金棱镜', tag: '空间材质', palette: ['#18181b', '#71717a', '#38bdf8', '#e4e4e7'] },
];

function clamp(v, min, max) {
  return v < min ? min : v > max ? max : v;
}

function roundRectPath(ctx, x, y, w, h, r) {
  const radius = Math.min(r, w / 2, h / 2);
  ctx.beginPath();
  ctx.moveTo(x + radius, y);
  ctx.arcTo(x + w, y, x + w, y + h, radius);
  ctx.arcTo(x + w, y + h, x, y + h, radius);
  ctx.arcTo(x, y + h, x, y, radius);
  ctx.arcTo(x, y, x + w, y, radius);
  ctx.closePath();
}

function formatDuration(sec) {
  const s = Math.max(0, Math.floor(sec));
  const m = Math.floor(s / 60);
  const rem = s % 60;
  return `${m}:${String(rem).padStart(2, '0')}`;
}

function wrapMultilineText(ctx, text, maxWidth) {
  const paragraphs = String(text || '').split('\n');
  const lines = [];
  for (const para of paragraphs) {
    if (para.length === 0) {
      lines.push('');
      continue;
    }
    let line = '';
    for (const ch of para) {
      const candidate = line + ch;
      if (ctx.measureText(candidate).width > maxWidth && line.length > 0) {
        lines.push(line);
        line = ch;
      } else {
        line = candidate;
      }
    }
    lines.push(line);
  }
  return lines;
}

export class DemoRenderer {
  /**
   * @param {HTMLCanvasElement} canvas
   * @param {{
   *   onFrame?: () => void,
   *   onResolutionChange?: (width: number, height: number) => void,
   *   onClipboard?: (text: string) => void,
   *   onScreenPowerChange?: (on: boolean) => void
   * }} [callbacks]
   */
  constructor(canvas, callbacks = {}) {
    this._canvas = canvas;
    this._ctx = canvas ? canvas.getContext('2d', { alpha: false }) : null;
    this._onFrame = callbacks.onFrame || null;
    this._onResolutionChange = callbacks.onResolutionChange || null;
    this._onClipboard = callbacks.onClipboard || null;
    this._onScreenPowerChange = callbacks.onScreenPowerChange || null;

    this._width = PORTRAIT_SIZE.width;
    this._height = PORTRAIT_SIZE.height;
    this._running = false;
    this._rafId = 0;
    this._lastTime = 0;
    this._elapsed = 0;

    // Navigation & OS state
    this._activeApp = null; // null = Home, or app id, or 'recents'
    this._recentApps = ['notes', 'music', 'gallery', 'weather'];
    this._appTransition = 0; // 0..1 open animation
    this._shadeProgress = 0; // 0..1 notification shade
    this._shadeTarget = 0;
    this._draggingShade = false;
    this._screenPower = true;
    this._screenOffAlpha = 0;
    this._darkAccent = true;
    this._battery = 87;
    this._volume = 72;
    this._volumeHudUntil = 0;
    this._toast = null; // { text, until }
    this._liveTelemetry = { fps: 60, latencyMs: 12, audioState: 'active' };

    // Quick settings toggles
    this._qsToggles = {
      wifi: true,
      bluetooth: true,
      mirror: true,
      dnd: false,
      torch: false,
      autoRotate: true,
    };

    // Hit-regions refreshed each frame for crisp coordinate-independent taps
    this._hitRegions = [];

    // Active pointer tracking (supports swipe + pinch-to-zoom!)
    this._touches = new Map();
    this._primaryDown = null;
    this._pinchStartDist = 0;
    this._pinchStartZoom = 1;

    // App 1: Notes
    this._noteText =
      '欢迎体验 PicoPhone 空间手机镜像！\n\n' +
      '你可以：\n' +
      '• 直接使用蓝牙键盘输入英文\n' +
      '• 点击侧边栏「中文输入」发送中文与 Emoji ✨\n' +
      '• 点击右上角「复制」测试双向剪贴板同步\n\n' +
      '在此继续输入内容：';

    // App 2: Music
    this._musicPlaying = true;
    this._musicTrackIdx = 0;
    this._musicPosSec = 68;
    this._eqBars = new Float32Array(24);

    // App 3: Weather
    this._weatherScrollX = 0;

    // App 4: Gallery
    this._gallerySelected = -1; // -1 = grid, 0..5 = lightbox
    this._galleryZoom = 1;
    this._galleryPanX = 0;
    this._galleryPanY = 0;

    // App 6: Calculator
    this._calcDisplay = '0';
    this._calcExpr = '';
    this._calcAcc = null;
    this._calcOp = null;
    this._calcFresh = true;

    this._syncCanvasSize();
  }

  get width() {
    return this._width;
  }

  get height() {
    return this._height;
  }

  get screenPower() {
    return this._screenPower;
  }

  updateTelemetry(info) {
    if (!info) return;
    if (typeof info.fps === 'number') this._liveTelemetry.fps = info.fps;
    if (typeof info.latencyMs === 'number') this._liveTelemetry.latencyMs = info.latencyMs;
    if (info.audioState) this._liveTelemetry.audioState = info.audioState;
    if (typeof info.battery === 'number') this._battery = info.battery;
  }

  start() {
    if (this._running) return;
    this._running = true;
    this._syncCanvasSize();
    this._lastTime = typeof performance !== 'undefined' ? performance.now() : Date.now();

    if (typeof requestAnimationFrame === 'function') {
      const loop = (now) => {
        if (!this._running) return;
        this._rafId = requestAnimationFrame(loop);
        const dt = Math.min(0.05, Math.max(0.001, (now - this._lastTime) / 1000));
        this._lastTime = now;
        this._update(dt);
        this._render();
        if (this._onFrame) this._onFrame();
      };
      this._rafId = requestAnimationFrame(loop);
    }
  }

  stop() {
    this._running = false;
    if (this._rafId && typeof cancelAnimationFrame === 'function') {
      cancelAnimationFrame(this._rafId);
      this._rafId = 0;
    }
  }

  setDimensions(width, height, notify = false) {
    if (width <= 0 || height <= 0) return;
    const changed = width !== this._width || height !== this._height;
    this._width = Math.round(width);
    this._height = Math.round(height);
    this._syncCanvasSize();
    if (changed && notify && this._onResolutionChange) {
      this._onResolutionChange(this._width, this._height);
    }
  }

  rotate() {
    const isPortrait = this._height >= this._width;
    const next = isPortrait ? LANDSCAPE_SIZE : PORTRAIT_SIZE;
    this.setDimensions(next.width, next.height, true);
    this._showToast(isPortrait ? '已切换至横屏模式' : '已切换至竖屏模式');
  }

  setScreenPower(on) {
    const next = Boolean(on);
    if (this._screenPower === next) return;
    this._screenPower = next;
    if (this._onScreenPowerChange) this._onScreenPowerChange(next);
  }

  /* ------------------------------------------------------------------------ */
  /*  Input Handlers                                                          */
  /* ------------------------------------------------------------------------ */

  handleTouch(msg) {
    if (!msg) return;
    const { action, pointerId, x, y } = msg;

    if (action === 'down') {
      this._touches.set(pointerId, { x, y, startX: x, startY: y });

      // Two-finger pinch detection for Gallery lightbox!
      if (this._touches.size === 2 && this._activeApp === 'gallery' && this._gallerySelected >= 0) {
        const pts = [...this._touches.values()];
        this._pinchStartDist = Math.max(10, Math.hypot(pts[0].x - pts[1].x, pts[0].y - pts[1].y));
        this._pinchStartZoom = this._galleryZoom;
        return;
      }

      this._primaryDown = { pointerId, x, y, startX: x, startY: y, moved: false };

      // Pull down notification shade from top 110px
      if (this._screenPower && y < 110 && this._shadeProgress < 0.2) {
        this._draggingShade = true;
      }
      return;
    }

    if (action === 'move') {
      const prev = this._touches.get(pointerId);
      if (prev) {
        const dx = x - prev.x;
        const dy = y - prev.y;
        prev.x = x;
        prev.y = y;

        // Pinch-to-zoom inside Gallery lightbox
        if (this._touches.size >= 2 && this._activeApp === 'gallery' && this._gallerySelected >= 0) {
          const pts = [...this._touches.values()];
          const dist = Math.hypot(pts[0].x - pts[1].x, pts[0].y - pts[1].y);
          if (this._pinchStartDist > 0) {
            this._galleryZoom = clamp(this._pinchStartZoom * (dist / this._pinchStartDist), 1, 4.2);
          }
          return;
        }

        if (this._primaryDown && this._primaryDown.pointerId === pointerId) {
          if (Math.hypot(x - this._primaryDown.startX, y - this._primaryDown.startY) > 16) {
            this._primaryDown.moved = true;
          }
          this._primaryDown.x = x;
          this._primaryDown.y = y;

          if (this._draggingShade) {
            this._shadeProgress = clamp(y / (this._height * 0.55), 0, 1);
            this._shadeTarget = this._shadeProgress > 0.35 ? 1 : 0;
            return;
          }

          if (this._shadeProgress > 0.5 && dy < -12) {
            this._shadeProgress = clamp(this._shadeProgress + dy / (this._height * 0.5), 0, 1);
            this._shadeTarget = this._shadeProgress > 0.5 ? 1 : 0;
            return;
          }

          // Gallery pan when zoomed
          if (this._activeApp === 'gallery' && this._gallerySelected >= 0 && this._galleryZoom > 1.05) {
            this._galleryPanX = clamp(this._galleryPanX + dx, -450, 450);
            this._galleryPanY = clamp(this._galleryPanY + dy, -450, 450);
          }

          // Weather hourly horizontal drag
          if (this._activeApp === 'weather') {
            this._weatherScrollX = clamp(this._weatherScrollX - dx, 0, 720);
          }
        }
      }
      return;
    }

    if (action === 'up' || action === 'cancel') {
      this._touches.delete(pointerId);

      if (this._draggingShade) {
        this._draggingShade = false;
        this._shadeTarget = this._shadeProgress > 0.3 ? 1 : 0;
        this._primaryDown = null;
        return;
      }

      if (this._primaryDown && this._primaryDown.pointerId === pointerId) {
        const down = this._primaryDown;
        this._primaryDown = null;

        // Tap anywhere while screen off wakes up gently
        if (!this._screenPower) {
          this.setScreenPower(true);
          this._showToast('屏幕已唤醒');
          return;
        }

        const dx = x - down.startX;
        const dy = y - down.startY;

        // Swipe up from bottom edge -> Home
        if (down.startY > this._height - 130 && dy < -100) {
          this.handleAction('home');
          return;
        }

        // Swipe up to dismiss open notification shade
        if (this._shadeProgress > 0.5 && dy < -90) {
          this._shadeTarget = 0;
          return;
        }

        // Horizontal swipe inside Gallery lightbox switches photo when not zoomed
        if (
          this._activeApp === 'gallery' &&
          this._gallerySelected >= 0 &&
          this._galleryZoom <= 1.05 &&
          Math.abs(dx) > 90 &&
          Math.abs(dx) > Math.abs(dy)
        ) {
          const dir = dx < 0 ? 1 : -1;
          this._gallerySelected =
            (this._gallerySelected + dir + GALLERY_PHOTOS.length) % GALLERY_PHOTOS.length;
          return;
        }

        if (!down.moved) {
          this._handleTap(x, y);
        }
      }
    }
  }

  handleScroll(msg) {
    if (!msg || !this._screenPower) return;
    if (this._activeApp === 'weather') {
      this._weatherScrollX = clamp(this._weatherScrollX - msg.vScroll * 55 + msg.hScroll * 55, 0, 720);
    } else if (this._activeApp === 'gallery' && this._gallerySelected >= 0) {
      this._galleryZoom = clamp(this._galleryZoom + msg.vScroll * 0.14, 1, 4.2);
      if (this._galleryZoom <= 1.02) {
        this._galleryPanX = 0;
        this._galleryPanY = 0;
      }
    }
  }

  handleText(text) {
    if (!text) return;
    if (!this._screenPower) this.setScreenPower(true);

    if (this._activeApp === 'notes') {
      this._noteText += text;
      return;
    }
    if (this._activeApp === 'calculator') {
      for (const ch of text) this._calcInput(ch);
      return;
    }

    // Automatically open Notes when user sends text from home screen so it feels magical!
    this._openApp('notes');
    this._noteText += text;
    this._showToast('已输入至备忘录');
  }

  handleClipboard(text, paste = false) {
    if (!text) return;
    if (paste) {
      this.handleText(text);
    } else {
      this._showToast(`剪贴板已同步 (${text.slice(0, 14)}${text.length > 14 ? '…' : ''})`);
    }
  }

  handleKey(msg) {
    if (!msg || msg.action !== 'down') return;
    if (!this._screenPower) {
      this.setScreenPower(true);
      return;
    }

    const { keycode, metaState = 0 } = msg;
    const isCtrl = (metaState & ANDROID_META.META_CTRL_ON) !== 0;
    const isShift = (metaState & ANDROID_META.META_SHIFT_ON) !== 0;

    if (keycode === ANDROID_KEYCODES.KEYCODE_BACK || keycode === ANDROID_KEYCODES.KEYCODE_ESCAPE) {
      this.handleAction('back');
      return;
    }
    if (keycode === ANDROID_KEYCODES.KEYCODE_HOME) {
      this.handleAction('home');
      return;
    }

    // Ctrl+C copies current Notes content back to host clipboard!
    if (isCtrl && keycode === ANDROID_KEYCODES.KEYCODE_C) {
      if (this._activeApp === 'notes' && this._onClipboard) {
        this._onClipboard(this._noteText);
        this._showToast('已复制备忘录内容到本机');
      }
      return;
    }

    if (this._activeApp === 'notes') {
      if (keycode === ANDROID_KEYCODES.KEYCODE_DEL) {
        this._noteText = this._noteText.slice(0, -1);
        return;
      }
      if (keycode === ANDROID_KEYCODES.KEYCODE_ENTER || keycode === ANDROID_KEYCODES.KEYCODE_NUMPAD_ENTER) {
        this._noteText += '\n';
        return;
      }
      if (keycode === ANDROID_KEYCODES.KEYCODE_SPACE) {
        this._noteText += ' ';
        return;
      }
      const ch = this._keycodeToAscii(keycode, isShift);
      if (ch) this._noteText += ch;
      return;
    }

    if (this._activeApp === 'calculator') {
      if (keycode === ANDROID_KEYCODES.KEYCODE_DEL) {
        this._calcInput('⌫');
        return;
      }
      if (keycode === ANDROID_KEYCODES.KEYCODE_ENTER || keycode === ANDROID_KEYCODES.KEYCODE_NUMPAD_ENTER) {
        this._calcInput('=');
        return;
      }
      const ch = this._keycodeToAscii(keycode, isShift);
      if (ch) this._calcInput(ch);
      return;
    }

    if (this._activeApp === 'music' && keycode === ANDROID_KEYCODES.KEYCODE_SPACE) {
      this._musicPlaying = !this._musicPlaying;
    }
  }

  handleAction(name) {
    switch (name) {
      case 'home':
        this._shadeTarget = 0;
        this._gallerySelected = -1;
        this._activeApp = null;
        break;
      case 'back':
        if (!this._screenPower) {
          this.setScreenPower(true);
          break;
        }
        if (this._shadeProgress > 0.25) {
          this._shadeTarget = 0;
        } else if (this._activeApp === 'gallery' && this._gallerySelected >= 0) {
          this._gallerySelected = -1;
          this._galleryZoom = 1;
          this._galleryPanX = 0;
          this._galleryPanY = 0;
        } else if (this._activeApp !== null) {
          this._activeApp = null;
        }
        break;
      case 'recents':
        this._shadeTarget = 0;
        this._activeApp = this._activeApp === 'recents' ? null : 'recents';
        break;
      case 'power':
        this.setScreenPower(!this._screenPower);
        break;
      case 'wake':
      case 'screen_on':
        this.setScreenPower(true);
        break;
      case 'sleep':
      case 'screen_off':
        this.setScreenPower(false);
        break;
      case 'volume_up':
        this._volume = clamp(this._volume + 10, 0, 100);
        this._volumeHudUntil = this._elapsed + 2.0;
        break;
      case 'volume_down':
        this._volume = clamp(this._volume - 10, 0, 100);
        this._volumeHudUntil = this._elapsed + 2.0;
        break;
      case 'rotate':
        this.rotate();
        break;
      case 'expand_notifications':
      case 'expand_settings':
        if (!this._screenPower) this.setScreenPower(true);
        this._shadeTarget = 1;
        break;
      case 'collapse_panels':
        this._shadeTarget = 0;
        break;
      case 'swipe_up':
        if (!this._screenPower) {
          this.setScreenPower(true);
        }
        if (this._shadeProgress > 0.25) {
          this._shadeTarget = 0;
        }
        this._showToast('已上滑唤醒');
        break;
      default:
        break;
    }
  }

  _keycodeToAscii(keycode, shift) {
    if (keycode >= ANDROID_KEYCODES.KEYCODE_A && keycode <= ANDROID_KEYCODES.KEYCODE_Z) {
      const base = shift ? 65 : 97;
      return String.fromCharCode(base + (keycode - ANDROID_KEYCODES.KEYCODE_A));
    }
    if (keycode >= ANDROID_KEYCODES.KEYCODE_0 && keycode <= ANDROID_KEYCODES.KEYCODE_9) {
      const idx = keycode - ANDROID_KEYCODES.KEYCODE_0;
      return shift ? ')!@#$%^&*('[idx] : String(idx);
    }
    if (keycode >= ANDROID_KEYCODES.KEYCODE_NUMPAD_0 && keycode <= ANDROID_KEYCODES.KEYCODE_NUMPAD_9) {
      return String(keycode - ANDROID_KEYCODES.KEYCODE_NUMPAD_0);
    }
    const punct = {
      [ANDROID_KEYCODES.KEYCODE_PERIOD]: shift ? '>' : '.',
      [ANDROID_KEYCODES.KEYCODE_COMMA]: shift ? '<' : ',',
      [ANDROID_KEYCODES.KEYCODE_MINUS]: shift ? '_' : '-',
      [ANDROID_KEYCODES.KEYCODE_EQUALS]: shift ? '+' : '=',
      [ANDROID_KEYCODES.KEYCODE_SLASH]: shift ? '?' : '/',
      [ANDROID_KEYCODES.KEYCODE_SEMICOLON]: shift ? ':' : ';',
      [ANDROID_KEYCODES.KEYCODE_APOSTROPHE]: shift ? '"' : "'",
      [ANDROID_KEYCODES.KEYCODE_NUMPAD_ADD]: '+',
      [ANDROID_KEYCODES.KEYCODE_NUMPAD_SUBTRACT]: '-',
      [ANDROID_KEYCODES.KEYCODE_NUMPAD_MULTIPLY]: '*',
      [ANDROID_KEYCODES.KEYCODE_NUMPAD_DIVIDE]: '/',
      [ANDROID_KEYCODES.KEYCODE_NUMPAD_DOT]: '.',
    };
    return punct[keycode] || null;
  }

  _handleTap(x, y) {
    // Check hit regions from top-most (last registered) to bottom-most
    for (let i = this._hitRegions.length - 1; i >= 0; i--) {
      const r = this._hitRegions[i];
      if (x >= r.x && x <= r.x + r.w && y >= r.y && y <= r.y + r.h) {
        r.onTap(x, y);
        return;
      }
    }
  }

  _openApp(appId) {
    this._activeApp = appId;
    this._appTransition = 0.01;
    this._recentApps = [appId, ...this._recentApps.filter((id) => id !== appId)].slice(0, 6);
  }

  _showToast(text) {
    this._toast = { text, until: this._elapsed + 2.2 };
  }

  /* ------------------------------------------------------------------------ */
  /*  Calculator Logic                                                        */
  /* ------------------------------------------------------------------------ */

  _calcInput(token) {
    if (token === 'AC' || token === 'C') {
      this._calcDisplay = '0';
      this._calcExpr = '';
      this._calcAcc = null;
      this._calcOp = null;
      this._calcFresh = true;
      return;
    }
    if (token === '⌫') {
      if (this._calcFresh) return;
      this._calcDisplay = this._calcDisplay.length > 1 ? this._calcDisplay.slice(0, -1) : '0';
      return;
    }
    if (token === '%') {
      const v = parseFloat(this._calcDisplay);
      if (!Number.isNaN(v)) this._calcDisplay = String(Number((v / 100).toPrecision(10)));
      return;
    }
    if (token === '±') {
      if (this._calcDisplay !== '0') {
        this._calcDisplay = this._calcDisplay.startsWith('-')
          ? this._calcDisplay.slice(1)
          : '-' + this._calcDisplay;
      }
      return;
    }
    if (/^[0-9]$/.test(token)) {
      if (this._calcFresh || this._calcDisplay === '0') {
        this._calcDisplay = token;
        this._calcFresh = false;
      } else if (this._calcDisplay.length < 12) {
        this._calcDisplay += token;
      }
      return;
    }
    if (token === '.') {
      if (this._calcFresh) {
        this._calcDisplay = '0.';
        this._calcFresh = false;
      } else if (!this._calcDisplay.includes('.')) {
        this._calcDisplay += '.';
      }
      return;
    }

    const opMap = { '+': '+', '-': '-', '*': '×', '×': '×', '/': '÷', '÷': '÷' };
    if (opMap[token]) {
      const normalizedOp = opMap[token];
      const cur = parseFloat(this._calcDisplay);
      if (this._calcAcc !== null && this._calcOp && !this._calcFresh) {
        this._calcAcc = this._computeCalc(this._calcAcc, cur, this._calcOp);
        this._calcDisplay = this._formatCalcNumber(this._calcAcc);
      } else {
        this._calcAcc = cur;
      }
      this._calcOp = normalizedOp;
      this._calcExpr = `${this._formatCalcNumber(this._calcAcc)} ${normalizedOp}`;
      this._calcFresh = true;
      return;
    }

    if (token === '=') {
      if (this._calcAcc !== null && this._calcOp) {
        const cur = parseFloat(this._calcDisplay);
        const result = this._computeCalc(this._calcAcc, cur, this._calcOp);
        this._calcExpr = `${this._formatCalcNumber(this._calcAcc)} ${this._calcOp} ${this._formatCalcNumber(cur)} =`;
        this._calcDisplay = this._formatCalcNumber(result);
        this._calcAcc = null;
        this._calcOp = null;
        this._calcFresh = true;
      }
    }
  }

  _computeCalc(a, b, op) {
    switch (op) {
      case '+': return a + b;
      case '-': return a - b;
      case '×': return a * b;
      case '÷': return b === 0 ? NaN : a / b;
      default: return b;
    }
  }

  _formatCalcNumber(n) {
    if (!Number.isFinite(n)) return '错误';
    return String(Number(n.toPrecision(10)));
  }

  /* ------------------------------------------------------------------------ */
  /*  Update & Render Loop                                                    */
  /* ------------------------------------------------------------------------ */

  _syncCanvasSize() {
    if (this._canvas && (this._canvas.width !== this._width || this._canvas.height !== this._height)) {
      this._canvas.width = this._width;
      this._canvas.height = this._height;
    }
  }

  _update(dt) {
    this._elapsed += dt;

    // Smooth springs
    if (!this._draggingShade) {
      this._shadeProgress += (this._shadeTarget - this._shadeProgress) * Math.min(1, dt * 12);
      if (Math.abs(this._shadeTarget - this._shadeProgress) < 0.002) {
        this._shadeProgress = this._shadeTarget;
      }
    }

    const screenTarget = this._screenPower ? 0 : 1;
    this._screenOffAlpha += (screenTarget - this._screenOffAlpha) * Math.min(1, dt * 10);

    if (this._activeApp && this._appTransition < 1) {
      this._appTransition = Math.min(1, this._appTransition + dt * 7);
    }

    // Music playback & equalizer bars
    const track = MUSIC_TRACKS[this._musicTrackIdx];
    if (this._musicPlaying) {
      this._musicPosSec += dt;
      if (this._musicPosSec >= track.duration) {
        this._musicPosSec = 0;
        this._musicTrackIdx = (this._musicTrackIdx + 1) % MUSIC_TRACKS.length;
      }
    }
    for (let i = 0; i < this._eqBars.length; i++) {
      const target = this._musicPlaying
        ? 0.18 +
          0.42 * Math.abs(Math.sin(this._elapsed * (3.2 + (i % 5) * 0.7) + i * 0.6)) +
          0.35 * Math.abs(Math.cos(this._elapsed * 2.1 - i * 0.45))
        : 0.08;
      this._eqBars[i] += (target - this._eqBars[i]) * Math.min(1, dt * 14);
    }
  }

  _render() {
    const ctx = this._ctx;
    if (!ctx) return;

    const w = this._width;
    const h = this._height;
    const isLandscape = w > h;
    this._hitRegions = [];

    // 1. Aurora Material You wallpaper
    this._drawWallpaper(ctx, w, h);

    // 2. Home screen or active app
    if (this._activeApp === null) {
      this._drawHomeScreen(ctx, w, h, isLandscape);
    } else if (this._activeApp === 'recents') {
      this._drawRecentsView(ctx, w, h, isLandscape);
    } else {
      ctx.save();
      const s = 0.94 + 0.06 * this._appTransition;
      ctx.globalAlpha = clamp(this._appTransition * 1.4, 0.2, 1);
      ctx.translate(w / 2, h / 2);
      ctx.scale(s, s);
      ctx.translate(-w / 2, -h / 2);
      this._drawActiveApp(ctx, w, h, isLandscape);
      ctx.restore();
    }

    // 3. Status bar
    this._drawStatusBar(ctx, w, h);

    // 4. Bottom gesture / navigation bar
    this._drawNavBar(ctx, w, h);

    // 5. Notification shade & Quick Settings overlay
    if (this._shadeProgress > 0.01) {
      this._drawNotificationShade(ctx, w, h, isLandscape);
    }

    // 6. Volume HUD
    if (this._elapsed < this._volumeHudUntil) {
      this._drawVolumeHud(ctx, w, h);
    }

    // 7. Toast pill
    if (this._toast && this._elapsed < this._toast.until) {
      this._drawToast(ctx, w, h, this._toast.text);
    }

    // 8. Smooth OLED screen-off overlay
    if (this._screenOffAlpha > 0.01) {
      this._drawScreenOffOverlay(ctx, w, h);
    }
  }

  _drawWallpaper(ctx, w, h) {
    const t = this._elapsed * 0.35;
    const grad = ctx.createLinearGradient(0, 0, w, h);
    if (this._darkAccent) {
      grad.addColorStop(0, '#070b16');
      grad.addColorStop(0.45, '#111b36');
      grad.addColorStop(1, '#090d1a');
    } else {
      grad.addColorStop(0, '#0c1d33');
      grad.addColorStop(0.5, '#1e2b58');
      grad.addColorStop(1, '#12182b');
    }
    ctx.fillStyle = grad;
    ctx.fillRect(0, 0, w, h);

    // Soft floating aurora orbs
    const orbs = [
      { x: w * (0.25 + 0.1 * Math.sin(t)), y: h * (0.22 + 0.05 * Math.cos(t * 0.8)), r: Math.max(w, h) * 0.36, color: 'rgba(56, 189, 248, 0.22)' },
      { x: w * (0.78 + 0.08 * Math.cos(t * 0.9)), y: h * (0.48 + 0.07 * Math.sin(t * 1.1)), r: Math.max(w, h) * 0.38, color: 'rgba(168, 85, 247, 0.20)' },
      { x: w * (0.35 + 0.12 * Math.sin(t * 0.6 + 2)), y: h * (0.8 + 0.05 * Math.cos(t)), r: Math.max(w, h) * 0.32, color: 'rgba(236, 72, 153, 0.14)' },
    ];
    for (const orb of orbs) {
      const rg = ctx.createRadialGradient(orb.x, orb.y, 0, orb.x, orb.y, orb.r);
      rg.addColorStop(0, orb.color);
      rg.addColorStop(1, 'rgba(0,0,0,0)');
      ctx.fillStyle = rg;
      ctx.fillRect(0, 0, w, h);
    }
  }

  _drawStatusBar(ctx, w) {
    const now = new Date();
    const hh = String(now.getHours()).padStart(2, '0');
    const mm = String(now.getMinutes()).padStart(2, '0');
    const barH = 88;

    ctx.save();
    ctx.fillStyle = 'rgba(255,255,255,0.95)';
    ctx.font = '600 32px -apple-system, BlinkMacSystemFont, "Segoe UI", "PingFang SC", sans-serif';
    ctx.textBaseline = 'middle';
    ctx.textAlign = 'left';
    ctx.fillText(`${hh}:${mm}`, 56, barH / 2 + 4);

    // PICO Mirror subtle badge in center-left
    const pillX = 186;
    const pillY = 26;
    roundRectPath(ctx, pillX, pillY, 178, 40, 20);
    ctx.fillStyle = 'rgba(56, 189, 248, 0.22)';
    ctx.fill();
    ctx.strokeStyle = 'rgba(125, 211, 252, 0.4)';
    ctx.lineWidth = 1.5;
    ctx.stroke();

    ctx.fillStyle = '#38bdf8';
    ctx.beginPath();
    ctx.arc(pillX + 22, pillY + 20, 6, 0, Math.PI * 2);
    ctx.fill();
    ctx.fillStyle = '#e0f2fe';
    ctx.font = '600 21px "PingFang SC", sans-serif';
    ctx.fillText('空间镜像', pillX + 38, pillY + 21);

    // Right status indicators: 5G + Wi-Fi + Battery
    const rightX = w - 56;
    ctx.textAlign = 'right';
    ctx.fillStyle = 'rgba(255,255,255,0.92)';
    ctx.font = '600 26px -apple-system, sans-serif';
    ctx.fillText(`${this._battery}%`, rightX - 78, barH / 2 + 4);

    // Battery outline
    const bx = rightX - 64;
    const by = 32;
    roundRectPath(ctx, bx, by, 54, 28, 7);
    ctx.strokeStyle = 'rgba(255,255,255,0.85)';
    ctx.lineWidth = 2.5;
    ctx.stroke();
    ctx.fillStyle = '#34d399';
    roundRectPath(ctx, bx + 4, by + 4, Math.max(6, (46 * this._battery) / 100), 20, 4);
    ctx.fill();
    ctx.fillStyle = 'rgba(255,255,255,0.85)';
    ctx.fillRect(bx + 56, by + 8, 4, 12);

    // 5G label
    ctx.fillStyle = 'rgba(255,255,255,0.85)';
    ctx.font = '700 24px -apple-system, sans-serif';
    ctx.fillText('5G', rightX - 156, barH / 2 + 4);

    // Status bar tap pulls down shade
    this._hitRegions.push({
      x: 0,
      y: 0,
      w,
      h: barH + 10,
      onTap: () => {
        this._shadeTarget = this._shadeProgress > 0.5 ? 0 : 1;
      },
    });
    ctx.restore();
  }

  _drawNavBar(ctx, w, h) {
    const navH = 110;
    const y = h - navH;

    ctx.save();
    // Subtle Back / Home Pill / Recents targets for effortless VR ray clicks
    const pillW = Math.min(340, w * 0.34);
    const pillX = (w - pillW) / 2;
    const pillY = h - 38;

    roundRectPath(ctx, pillX, pillY, pillW, 12, 6);
    ctx.fillStyle = 'rgba(255, 255, 255, 0.72)';
    ctx.fill();

    // Subtle flanking icons (Back ◀ and Recents ▢)
    ctx.fillStyle = 'rgba(255,255,255,0.42)';
    ctx.font = '600 28px sans-serif';
    ctx.textAlign = 'center';
    ctx.textBaseline = 'middle';
    ctx.fillText('◀', pillX - 100, pillY + 4);
    ctx.fillText('▢', pillX + pillW + 100, pillY + 4);

    // Hit regions for nav buttons
    this._hitRegions.push({
      x: pillX - 160,
      y: y + 20,
      w: 130,
      h: navH - 20,
      onTap: () => this.handleAction('back'),
    });
    this._hitRegions.push({
      x: pillX - 20,
      y: y + 20,
      w: pillW + 40,
      h: navH - 20,
      onTap: () => this.handleAction('home'),
    });
    this._hitRegions.push({
      x: pillX + pillW + 30,
      y: y + 20,
      w: 130,
      h: navH - 20,
      onTap: () => this.handleAction('recents'),
    });
    ctx.restore();
  }

  _drawHomeScreen(ctx, w, h, isLandscape) {
    const now = new Date();
    const hh = String(now.getHours()).padStart(2, '0');
    const mm = String(now.getMinutes()).padStart(2, '0');
    const days = ['星期日', '星期一', '星期二', '星期三', '星期四', '星期五', '星期六'];
    const dateStr = `${now.getMonth() + 1}月${now.getDate()}日 ${days[now.getDay()]} · 多云 22°C`;

    ctx.save();
    // Hero clock & date widget
    const clockX = isLandscape ? 110 : 88;
    const clockY = isLandscape ? 185 : 230;
    ctx.fillStyle = '#ffffff';
    ctx.font = `300 ${isLandscape ? 124 : 152}px -apple-system, BlinkMacSystemFont, "Segoe UI", sans-serif`;
    ctx.textAlign = 'left';
    ctx.textBaseline = 'top';
    ctx.fillText(`${hh}:${mm}`, clockX, clockY);

    ctx.fillStyle = 'rgba(226, 232, 240, 0.85)';
    ctx.font = '500 34px "PingFang SC", -apple-system, sans-serif';
    ctx.fillText(dateStr, clockX + 6, clockY + (isLandscape ? 136 : 168));

    // PICO Spatial Hero Status Card
    const cardX = isLandscape ? 620 : 72;
    const cardY = isLandscape ? 165 : 490;
    const cardW = isLandscape ? w - 700 : w - 144;
    const cardH = isLandscape ? 210 : 210;

    roundRectPath(ctx, cardX, cardY, cardW, cardH, 36);
    ctx.fillStyle = 'rgba(255, 255, 255, 0.08)';
    ctx.fill();
    ctx.strokeStyle = 'rgba(255, 255, 255, 0.16)';
    ctx.lineWidth = 2;
    ctx.stroke();

    ctx.fillStyle = '#38bdf8';
    ctx.font = '600 28px "PingFang SC", sans-serif';
    ctx.fillText('PICO SPACE PRO · 演示体验设备 (Android 16)', cardX + 38, cardY + 38);

    ctx.fillStyle = '#f8fafc';
    ctx.font = '500 32px "PingFang SC", sans-serif';
    ctx.fillText('点击下方任意应用即可零延迟交互体验', cardX + 38, cardY + 90);

    ctx.fillStyle = 'rgba(203, 213, 225, 0.78)';
    ctx.font = '400 26px "PingFang SC", sans-serif';
    ctx.fillText('下拉顶部查看控制中心 · 在相册中按住 Ctrl 拖拽体验双指缩放', cardX + 38, cardY + 144);

    // 6 Interactive App Icons Grid
    const cols = isLandscape ? 6 : 3;
    const padX = isLandscape ? 100 : 84;
    const gridW = w - padX * 2;
    const cellW = gridW / cols;
    const iconSize = isLandscape ? 156 : 186;
    const startY = isLandscape ? 470 : 810;
    const rowGap = isLandscape ? 250 : 320;

    APP_LIST.forEach((app, idx) => {
      const col = idx % cols;
      const row = Math.floor(idx / cols);
      const cx = padX + col * cellW + cellW / 2;
      const ix = cx - iconSize / 2;
      const iy = startY + row * rowGap;

      // Squircle tile with rich gradient
      ctx.save();
      roundRectPath(ctx, ix, iy, iconSize, iconSize, iconSize * 0.26);
      const ig = ctx.createLinearGradient(ix, iy, ix + iconSize, iy + iconSize);
      ig.addColorStop(0, app.bg[0]);
      ig.addColorStop(1, app.bg[1]);
      ctx.fillStyle = ig;
      ctx.shadowColor = 'rgba(0,0,0,0.35)';
      ctx.shadowBlur = 26;
      ctx.shadowOffsetY = 12;
      ctx.fill();
      ctx.restore();

      // Specular inner rim
      roundRectPath(ctx, ix + 1.5, iy + 1.5, iconSize - 3, iconSize - 3, iconSize * 0.255);
      ctx.strokeStyle = 'rgba(255,255,255,0.28)';
      ctx.lineWidth = 2;
      ctx.stroke();

      // Clean vector glyph for each app
      this._drawAppIconGlyph(ctx, app.id, cx, iy + iconSize / 2, iconSize * 0.36);

      // App label
      ctx.fillStyle = '#f8fafc';
      ctx.font = '500 32px "PingFang SC", -apple-system, sans-serif';
      ctx.textAlign = 'center';
      ctx.textBaseline = 'top';
      ctx.fillText(app.name, cx, iy + iconSize + 20);

      this._hitRegions.push({
        x: ix - 16,
        y: iy - 16,
        w: iconSize + 32,
        h: iconSize + 72,
        onTap: () => this._openApp(app.id),
      });
    });

    // Bottom floating dock (portrait only, gives authentic flagship look)
    if (!isLandscape) {
      const dockW = w - 120;
      const dockH = 166;
      const dockX = 60;
      const dockY = h - 310;
      roundRectPath(ctx, dockX, dockY, dockW, dockH, 48);
      ctx.fillStyle = 'rgba(255, 255, 255, 0.10)';
      ctx.fill();
      ctx.strokeStyle = 'rgba(255, 255, 255, 0.16)';
      ctx.lineWidth = 2;
      ctx.stroke();

      const quickIds = ['notes', 'music', 'gallery', 'settings'];
      const slotW = dockW / quickIds.length;
      quickIds.forEach((id, idx) => {
        const app = APP_LIST.find((a) => a.id === id);
        const cx = dockX + slotW * idx + slotW / 2;
        const size = 108;
        const ix = cx - size / 2;
        const iy = dockY + (dockH - size) / 2;
        roundRectPath(ctx, ix, iy, size, size, 28);
        const ig = ctx.createLinearGradient(ix, iy, ix + size, iy + size);
        ig.addColorStop(0, app.bg[0]);
        ig.addColorStop(1, app.bg[1]);
        ctx.fillStyle = ig;
        ctx.fill();
        this._drawAppIconGlyph(ctx, id, cx, iy + size / 2, size * 0.36);
        this._hitRegions.push({
          x: ix - 10,
          y: iy - 10,
          w: size + 20,
          h: size + 20,
          onTap: () => this._openApp(id),
        });
      });
    }

    ctx.restore();
  }

  _drawAppIconGlyph(ctx, id, cx, cy, r) {
    ctx.save();
    ctx.strokeStyle = '#ffffff';
    ctx.fillStyle = '#ffffff';
    ctx.lineWidth = Math.max(4, r * 0.12);
    ctx.lineCap = 'round';
    ctx.lineJoin = 'round';

    switch (id) {
      case 'notes':
        roundRectPath(ctx, cx - r * 0.72, cy - r * 0.82, r * 1.44, r * 1.64, r * 0.22);
        ctx.stroke();
        for (let i = -1; i <= 1; i++) {
          ctx.beginPath();
          ctx.moveTo(cx - r * 0.4, cy + i * r * 0.36);
          ctx.lineTo(cx + r * (i === 1 ? 0.15 : 0.42), cy + i * r * 0.36);
          ctx.stroke();
        }
        break;
      case 'music':
        ctx.beginPath();
        ctx.moveTo(cx - r * 0.25, cy + r * 0.55);
        ctx.lineTo(cx - r * 0.25, cy - r * 0.55);
        ctx.lineTo(cx + r * 0.55, cy - r * 0.75);
        ctx.lineTo(cx + r * 0.55, cy + r * 0.35);
        ctx.stroke();
        ctx.beginPath();
        ctx.arc(cx - r * 0.46, cy + r * 0.55, r * 0.24, 0, Math.PI * 2);
        ctx.arc(cx + r * 0.34, cy + r * 0.35, r * 0.24, 0, Math.PI * 2);
        ctx.fill();
        break;
      case 'weather':
        ctx.beginPath();
        ctx.arc(cx - r * 0.22, cy - r * 0.22, r * 0.38, 0, Math.PI * 2);
        ctx.fillStyle = '#fde047';
        ctx.fill();
        ctx.fillStyle = '#ffffff';
        ctx.beginPath();
        ctx.arc(cx - r * 0.15, cy + r * 0.24, r * 0.36, 0, Math.PI * 2);
        ctx.arc(cx + r * 0.3, cy + r * 0.28, r * 0.3, 0, Math.PI * 2);
        ctx.arc(cx + r * 0.08, cy + r * 0.04, r * 0.34, 0, Math.PI * 2);
        ctx.fill();
        break;
      case 'gallery':
        roundRectPath(ctx, cx - r * 0.8, cy - r * 0.65, r * 1.6, r * 1.3, r * 0.2);
        ctx.stroke();
        ctx.beginPath();
        ctx.arc(cx - r * 0.32, cy - r * 0.2, r * 0.16, 0, Math.PI * 2);
        ctx.fill();
        ctx.beginPath();
        ctx.moveTo(cx - r * 0.65, cy + r * 0.48);
        ctx.lineTo(cx - r * 0.1, cy - r * 0.02);
        ctx.lineTo(cx + r * 0.22, cy + r * 0.26);
        ctx.lineTo(cx + r * 0.46, cy + r * 0.04);
        ctx.lineTo(cx + r * 0.68, cy + r * 0.48);
        ctx.closePath();
        ctx.fill();
        break;
      case 'settings':
        ctx.beginPath();
        ctx.arc(cx, cy, r * 0.42, 0, Math.PI * 2);
        ctx.stroke();
        for (let i = 0; i < 8; i++) {
          const a = (i * Math.PI) / 4;
          ctx.beginPath();
          ctx.moveTo(cx + Math.cos(a) * r * 0.56, cy + Math.sin(a) * r * 0.56);
          ctx.lineTo(cx + Math.cos(a) * r * 0.82, cy + Math.sin(a) * r * 0.82);
          ctx.stroke();
        }
        break;
      case 'calculator':
        ctx.beginPath();
        ctx.moveTo(cx - r * 0.55, cy - r * 0.32);
        ctx.lineTo(cx - r * 0.15, cy - r * 0.32);
        ctx.moveTo(cx - r * 0.35, cy - r * 0.52);
        ctx.lineTo(cx - r * 0.35, cy - r * 0.12);
        ctx.moveTo(cx + r * 0.15, cy - r * 0.32);
        ctx.lineTo(cx + r * 0.55, cy - r * 0.32);
        ctx.moveTo(cx - r * 0.5, cy + r * 0.32);
        ctx.lineTo(cx - r * 0.2, cy + r * 0.32);
        ctx.moveTo(cx + r * 0.15, cy + r * 0.22);
        ctx.lineTo(cx + r * 0.55, cy + r * 0.22);
        ctx.moveTo(cx + r * 0.15, cy + r * 0.44);
        ctx.lineTo(cx + r * 0.55, cy + r * 0.44);
        ctx.stroke();
        break;
    }
    ctx.restore();
  }

  /* ------------------------------------------------------------------------ */
  /*  App Chrome & Individual Apps                                            */
  /* ------------------------------------------------------------------------ */

  _drawAppHeader(ctx, w, title, accent, rightButtons = []) {
    const headerY = 104;
    const headerH = 96;

    // Back button
    roundRectPath(ctx, 44, headerY + 14, 136, 68, 34);
    ctx.fillStyle = 'rgba(255,255,255,0.09)';
    ctx.fill();
    ctx.fillStyle = '#f8fafc';
    ctx.font = '600 30px "PingFang SC", sans-serif';
    ctx.textAlign = 'center';
    ctx.textBaseline = 'middle';
    ctx.fillText('‹ 返回', 112, headerY + 48);

    this._hitRegions.push({
      x: 34,
      y: headerY + 4,
      w: 156,
      h: 88,
      onTap: () => this.handleAction('back'),
    });

    // Title
    ctx.fillStyle = '#ffffff';
    ctx.font = '700 40px "PingFang SC", -apple-system, sans-serif';
    ctx.textAlign = 'left';
    ctx.fillText(title, 206, headerY + 48);

    // Optional right action pills
    let rx = w - 44;
    for (let i = rightButtons.length - 1; i >= 0; i--) {
      const btn = rightButtons[i];
      const bw = btn.width || 148;
      rx -= bw;
      roundRectPath(ctx, rx, headerY + 14, bw, 68, 34);
      ctx.fillStyle = btn.primary ? accent : 'rgba(255,255,255,0.1)';
      ctx.fill();
      ctx.fillStyle = '#ffffff';
      ctx.font = '600 28px "PingFang SC", sans-serif';
      ctx.textAlign = 'center';
      ctx.fillText(btn.label, rx + bw / 2, headerY + 48);
      this._hitRegions.push({
        x: rx,
        y: headerY + 8,
        w: bw,
        h: 80,
        onTap: btn.onTap,
      });
      rx -= 18;
    }

    return headerY + headerH + 16;
  }

  _drawActiveApp(ctx, w, h, isLandscape) {
    // Rich obsidian app surface
    ctx.fillStyle = '#0b101d';
    ctx.fillRect(0, 0, w, h);

    switch (this._activeApp) {
      case 'notes':
        this._drawNotesApp(ctx, w, h);
        break;
      case 'music':
        this._drawMusicApp(ctx, w, h, isLandscape);
        break;
      case 'weather':
        this._drawWeatherApp(ctx, w, h, isLandscape);
        break;
      case 'gallery':
        this._drawGalleryApp(ctx, w, h, isLandscape);
        break;
      case 'settings':
        this._drawSettingsApp(ctx, w, h, isLandscape);
        break;
      case 'calculator':
        this._drawCalculatorApp(ctx, w, h, isLandscape);
        break;
      default:
        break;
    }
  }

  _drawNotesApp(ctx, w, h) {
    const top = this._drawAppHeader(ctx, w, '备忘录', '#d97706', [
      {
        label: '清空',
        width: 120,
        onTap: () => {
          this._noteText = '';
          this._showToast('已清空备忘录');
        },
      },
      {
        label: '复制全部',
        width: 164,
        primary: true,
        onTap: () => {
          if (this._onClipboard) this._onClipboard(this._noteText);
          this._showToast('已同步至本机剪贴板');
        },
      },
    ]);

    // Editor paper card
    const pad = 48;
    const cardW = w - pad * 2;
    const cardH = h - top - 140;
    roundRectPath(ctx, pad, top, cardW, cardH, 36);
    ctx.fillStyle = 'rgba(255, 255, 255, 0.05)';
    ctx.fill();
    ctx.strokeStyle = 'rgba(245, 158, 11, 0.35)';
    ctx.lineWidth = 2;
    ctx.stroke();

    // Subtitle metadata
    ctx.fillStyle = '#fbbf24';
    ctx.font = '600 28px "PingFang SC", sans-serif';
    ctx.textAlign = 'left';
    ctx.textBaseline = 'top';
    ctx.fillText(`空间笔记 · ${this._noteText.length} 字 · 直接打字或使用「中文输入」`, pad + 38, top + 34);

    // Wrapped text + blinking caret
    ctx.fillStyle = '#f1f5f9';
    ctx.font = '400 36px "PingFang SC", -apple-system, BlinkMacSystemFont, sans-serif';
    const textX = pad + 38;
    const textY = top + 98;
    const maxTextW = cardW - 76;
    const lineH = 54;
    const lines = wrapMultilineText(ctx, this._noteText, maxTextW);
    const maxVisibleLines = Math.max(1, Math.floor((cardH - 140) / lineH));
    const startLine = Math.max(0, lines.length - maxVisibleLines);
    const visible = lines.slice(startLine);

    visible.forEach((line, idx) => {
      ctx.fillText(line, textX, textY + idx * lineH);
    });

    // Blinking cursor
    if (Math.floor(this._elapsed * 2) % 2 === 0) {
      const lastLine = visible[visible.length - 1] || '';
      const caretX = textX + ctx.measureText(lastLine).width + 3;
      const caretY = textY + Math.max(0, visible.length - 1) * lineH + 4;
      ctx.fillStyle = '#fbbf24';
      ctx.fillRect(caretX, caretY, 4, 42);
    }
  }

  _drawMusicApp(ctx, w, h, isLandscape) {
    const track = MUSIC_TRACKS[this._musicTrackIdx];
    const top = this._drawAppHeader(ctx, w, '空间音乐', '#db2777');

    // Subtle colored ambience
    const bg = ctx.createRadialGradient(w * 0.5, top + 320, 40, w * 0.5, top + 320, Math.max(w, h) * 0.65);
    bg.addColorStop(0, `${track.colors[0]}33`);
    bg.addColorStop(1, 'rgba(11,16,29,0)');
    ctx.fillStyle = bg;
    ctx.fillRect(0, top, w, h - top);

    const artSize = isLandscape ? 430 : 620;
    const artX = isLandscape ? 120 : (w - artSize) / 2;
    const artY = isLandscape ? top + 60 : top + 40;

    // Album cover card
    roundRectPath(ctx, artX, artY, artSize, artSize, 48);
    const ag = ctx.createLinearGradient(artX, artY, artX + artSize, artY + artSize);
    ag.addColorStop(0, track.colors[0]);
    ag.addColorStop(1, track.colors[1]);
    ctx.fillStyle = ag;
    ctx.fill();

    // Animated vinyl/orbit rings inside album art
    ctx.save();
    ctx.beginPath();
    roundRectPath(ctx, artX, artY, artSize, artSize, 48);
    ctx.clip();
    const acx = artX + artSize / 2;
    const acy = artY + artSize / 2;
    for (let r = 60; r <= artSize * 0.48; r += 48) {
      ctx.beginPath();
      ctx.arc(acx, acy, r, 0, Math.PI * 2);
      ctx.strokeStyle = 'rgba(255,255,255,0.16)';
      ctx.lineWidth = 2;
      ctx.stroke();
    }
    const orbAngle = this._elapsed * (this._musicPlaying ? 1.4 : 0.15);
    ctx.beginPath();
    ctx.arc(acx + Math.cos(orbAngle) * 140, acy + Math.sin(orbAngle) * 140, 26, 0, Math.PI * 2);
    ctx.fillStyle = 'rgba(255,255,255,0.85)';
    ctx.fill();
    ctx.restore();

    // Right / Bottom control zone
    const ctrlX = isLandscape ? artX + artSize + 110 : 90;
    const ctrlW = isLandscape ? w - ctrlX - 110 : w - 180;
    const ctrlY = isLandscape ? top + 80 : artY + artSize + 64;

    ctx.fillStyle = '#ffffff';
    ctx.font = '700 48px "PingFang SC", -apple-system, sans-serif';
    ctx.textAlign = 'left';
    ctx.textBaseline = 'top';
    ctx.fillText(track.title, ctrlX, ctrlY);

    ctx.fillStyle = 'rgba(203,213,225,0.78)';
    ctx.font = '400 32px "PingFang SC", sans-serif';
    ctx.fillText(track.artist, ctrlX, ctrlY + 64);

    // 24-bar 60fps Animated Equalizer!
    const eqY = ctrlY + 148;
    const eqH = 160;
    const barGap = 10;
    const barW = (ctrlW - barGap * (this._eqBars.length - 1)) / this._eqBars.length;
    for (let i = 0; i < this._eqBars.length; i++) {
      const bh = Math.max(12, this._eqBars[i] * eqH);
      const bx = ctrlX + i * (barW + barGap);
      const by = eqY + (eqH - bh);
      roundRectPath(ctx, bx, by, barW, bh, barW / 2);
      const bgGrad = ctx.createLinearGradient(bx, by, bx, eqY + eqH);
      bgGrad.addColorStop(0, track.colors[0]);
      bgGrad.addColorStop(1, track.colors[1]);
      ctx.fillStyle = bgGrad;
      ctx.fill();
    }

    // Interactive Progress Bar
    const progY = eqY + eqH + 54;
    const ratio = clamp(this._musicPosSec / track.duration, 0, 1);
    roundRectPath(ctx, ctrlX, progY, ctrlW, 14, 7);
    ctx.fillStyle = 'rgba(255,255,255,0.14)';
    ctx.fill();
    roundRectPath(ctx, ctrlX, progY, Math.max(14, ctrlW * ratio), 14, 7);
    ctx.fillStyle = '#ffffff';
    ctx.fill();

    this._hitRegions.push({
      x: ctrlX,
      y: progY - 26,
      w: ctrlW,
      h: 66,
      onTap: (tx) => {
        this._musicPosSec = clamp((tx - ctrlX) / ctrlW, 0, 1) * track.duration;
      },
    });

    ctx.fillStyle = 'rgba(203,213,225,0.75)';
    ctx.font = '500 26px -apple-system, monospace';
    ctx.textAlign = 'left';
    ctx.fillText(formatDuration(this._musicPosSec), ctrlX, progY + 26);
    ctx.textAlign = 'right';
    ctx.fillText(formatDuration(track.duration), ctrlX + ctrlW, progY + 26);

    // Transport buttons (Prev / Play-Pause / Next)
    const btnY = progY + 148;
    const centerBtnX = ctrlX + ctrlW / 2;

    const drawCircleBtn = (cx, cy, radius, label, filled, onTap) => {
      ctx.beginPath();
      ctx.arc(cx, cy, radius, 0, Math.PI * 2);
      ctx.fillStyle = filled ? '#ffffff' : 'rgba(255,255,255,0.12)';
      ctx.fill();
      ctx.fillStyle = filled ? '#0f172a' : '#ffffff';
      ctx.font = `700 ${Math.round(radius * 0.72)}px sans-serif`;
      ctx.textAlign = 'center';
      ctx.textBaseline = 'middle';
      ctx.fillText(label, cx, cy + 2);
      this._hitRegions.push({
        x: cx - radius - 10,
        y: cy - radius - 10,
        w: (radius + 10) * 2,
        h: (radius + 10) * 2,
        onTap,
      });
    };

    drawCircleBtn(centerBtnX - 180, btnY, 54, '⏮', false, () => {
      this._musicTrackIdx = (this._musicTrackIdx - 1 + MUSIC_TRACKS.length) % MUSIC_TRACKS.length;
      this._musicPosSec = 0;
    });
    drawCircleBtn(centerBtnX, btnY, 72, this._musicPlaying ? '⏸' : '▶', true, () => {
      this._musicPlaying = !this._musicPlaying;
    });
    drawCircleBtn(centerBtnX + 180, btnY, 54, '⏭', false, () => {
      this._musicTrackIdx = (this._musicTrackIdx + 1) % MUSIC_TRACKS.length;
      this._musicPosSec = 0;
    });
  }

  _drawWeatherApp(ctx, w, h, isLandscape) {
    // Rich sky gradient
    const sky = ctx.createLinearGradient(0, 0, 0, h);
    sky.addColorStop(0, '#0c4a6e');
    sky.addColorStop(0.55, '#1d4ed8');
    sky.addColorStop(1, '#0f172a');
    ctx.fillStyle = sky;
    ctx.fillRect(0, 0, w, h);

    // Animated floating translucent clouds
    ctx.save();
    for (let i = 0; i < 3; i++) {
      const cx = ((this._elapsed * (18 + i * 11) + i * 420) % (w + 460)) - 230;
      const cy = 220 + i * 110;
      ctx.fillStyle = `rgba(255,255,255,${0.09 - i * 0.02})`;
      ctx.beginPath();
      ctx.arc(cx, cy, 95, 0, Math.PI * 2);
      ctx.arc(cx + 85, cy - 16, 115, 0, Math.PI * 2);
      ctx.arc(cx + 175, cy + 6, 85, 0, Math.PI * 2);
      ctx.fill();
    }
    ctx.restore();

    const top = this._drawAppHeader(ctx, w, '天气', '#38bdf8');

    // Hero Temperature
    const heroX = isLandscape ? 120 : w / 2;
    ctx.textAlign = isLandscape ? 'left' : 'center';
    ctx.textBaseline = 'top';
    ctx.fillStyle = '#ffffff';
    ctx.font = '600 44px "PingFang SC", sans-serif';
    ctx.fillText('北京 · 空间观测站', heroX, top + 20);

    ctx.font = '200 184px -apple-system, sans-serif';
    ctx.fillText('22°', heroX, top + 84);

    ctx.fillStyle = 'rgba(224, 242, 254, 0.9)';
    ctx.font = '500 34px "PingFang SC", sans-serif';
    ctx.fillText('晴转多云 · 最高 26°  最低 15° · 空气优 32', heroX, top + 286);

    // Scrollable Hourly Strip
    const stripX = isLandscape ? 760 : 54;
    const stripY = isLandscape ? top + 30 : top + 380;
    const stripW = isLandscape ? w - 820 : w - 108;
    const stripH = 260;

    roundRectPath(ctx, stripX, stripY, stripW, stripH, 36);
    ctx.fillStyle = 'rgba(15, 23, 42, 0.38)';
    ctx.fill();

    ctx.save();
    roundRectPath(ctx, stripX, stripY, stripW, stripH, 36);
    ctx.clip();
    const hours = ['现在', '15时', '16时', '17时', '18时', '19时', '20时', '21时', '22时', '23时'];
    const temps = [22, 24, 25, 24, 22, 20, 19, 18, 17, 16];
    const icons = ['⛅', '☀️', '☀️', '⛅', '🌤️', '🌙', '🌙', '🌙', '☁️', '☁️'];
    const colW = 152;
    hours.forEach((hr, idx) => {
      const hx = stripX + 42 + idx * colW - this._weatherScrollX;
      ctx.textAlign = 'center';
      ctx.fillStyle = 'rgba(224,242,254,0.8)';
      ctx.font = '500 28px "PingFang SC", sans-serif';
      ctx.fillText(hr, hx + 40, stripY + 34);
      ctx.font = '44px sans-serif';
      ctx.fillText(icons[idx], hx + 40, stripY + 98);
      ctx.fillStyle = '#ffffff';
      ctx.font = '700 34px -apple-system, sans-serif';
      ctx.fillText(`${temps[idx]}°`, hx + 40, stripY + 178);
    });
    ctx.restore();

    // 5-Day Forecast Card
    const listX = stripX;
    const listY = stripY + stripH + 36;
    const listW = stripW;
    const listH = isLandscape ? h - listY - 120 : 560;
    roundRectPath(ctx, listX, listY, listW, listH, 36);
    ctx.fillStyle = 'rgba(15, 23, 42, 0.38)';
    ctx.fill();

    const days = [
      { day: '今天', icon: '⛅', low: 15, high: 26 },
      { day: '明天', icon: '☀️', low: 16, high: 28 },
      { day: '周三', icon: '🌤️', low: 14, high: 24 },
      { day: '周四', icon: '🌧️', low: 12, high: 19 },
      { day: '周五', icon: '☀️', low: 13, high: 23 },
    ];
    const rowH = Math.min(96, (listH - 40) / days.length);
    days.forEach((d, idx) => {
      const ry = listY + 30 + idx * rowH;
      ctx.textAlign = 'left';
      ctx.fillStyle = '#ffffff';
      ctx.font = '600 32px "PingFang SC", sans-serif';
      ctx.fillText(d.day, listX + 42, ry + 18);
      ctx.font = '38px sans-serif';
      ctx.fillText(d.icon, listX + 180, ry + 14);
      ctx.fillStyle = 'rgba(186,230,253,0.8)';
      ctx.font = '500 30px -apple-system, sans-serif';
      ctx.fillText(`${d.low}°`, listX + 290, ry + 20);

      // Temperature range bar
      const barX = listX + 380;
      const barW = Math.max(120, listW - 520);
      roundRectPath(ctx, barX, ry + 30, barW, 14, 7);
      ctx.fillStyle = 'rgba(255,255,255,0.16)';
      ctx.fill();
      const fillStart = ((d.low - 10) / 22) * barW;
      const fillEnd = ((d.high - 10) / 22) * barW;
      roundRectPath(ctx, barX + fillStart, ry + 30, Math.max(24, fillEnd - fillStart), 14, 7);
      const tg = ctx.createLinearGradient(barX, 0, barX + barW, 0);
      tg.addColorStop(0, '#38bdf8');
      tg.addColorStop(1, '#fbbf24');
      ctx.fillStyle = tg;
      ctx.fill();

      ctx.textAlign = 'right';
      ctx.fillStyle = '#ffffff';
      ctx.fillText(`${d.high}°`, listX + listW - 42, ry + 20);
    });
  }

  _drawGalleryApp(ctx, w, h, isLandscape) {
    if (this._gallerySelected >= 0) {
      this._drawGalleryLightbox(ctx, w, h);
      return;
    }

    const top = this._drawAppHeader(ctx, w, '相册', '#9333ea');
    const pad = 48;
    const cols = isLandscape ? 3 : 2;
    const gap = 28;
    const cardW = (w - pad * 2 - gap * (cols - 1)) / cols;
    const cardH = isLandscape ? (h - top - 160 - gap) / 2 : 440;

    GALLERY_PHOTOS.forEach((photo, idx) => {
      const col = idx % cols;
      const row = Math.floor(idx / cols);
      const x = pad + col * (cardW + gap);
      const y = top + 16 + row * (cardH + gap);

      ctx.save();
      roundRectPath(ctx, x, y, cardW, cardH, 32);
      ctx.clip();
      this._paintProceduralArtwork(ctx, idx, x, y, cardW, cardH);

      // Caption scrim
      const scrim = ctx.createLinearGradient(x, y + cardH - 130, x, y + cardH);
      scrim.addColorStop(0, 'rgba(0,0,0,0)');
      scrim.addColorStop(1, 'rgba(0,0,0,0.72)');
      ctx.fillStyle = scrim;
      ctx.fillRect(x, y + cardH - 130, cardW, 130);

      ctx.fillStyle = '#ffffff';
      ctx.font = '700 32px "PingFang SC", sans-serif';
      ctx.textAlign = 'left';
      ctx.textBaseline = 'bottom';
      ctx.fillText(photo.title, x + 28, y + cardH - 50);
      ctx.fillStyle = 'rgba(226,232,240,0.8)';
      ctx.font = '400 24px "PingFang SC", sans-serif';
      ctx.fillText(photo.tag, x + 28, y + cardH - 18);
      ctx.restore();

      this._hitRegions.push({
        x,
        y,
        w: cardW,
        h: cardH,
        onTap: () => {
          this._gallerySelected = idx;
          this._galleryZoom = 1;
          this._galleryPanX = 0;
          this._galleryPanY = 0;
        },
      });
    });
  }

  _drawGalleryLightbox(ctx, w, h) {
    const photo = GALLERY_PHOTOS[this._gallerySelected];
    ctx.fillStyle = '#05070c';
    ctx.fillRect(0, 0, w, h);

    // Zoomable / pannable canvas viewport
    const pad = 40;
    const viewY = 220;
    const viewH = h - 380;
    ctx.save();
    roundRectPath(ctx, pad, viewY, w - pad * 2, viewH, 36);
    ctx.clip();

    const cx = w / 2 + this._galleryPanX;
    const cy = viewY + viewH / 2 + this._galleryPanY;
    ctx.translate(cx, cy);
    ctx.scale(this._galleryZoom, this._galleryZoom);
    this._paintProceduralArtwork(ctx, this._gallerySelected, -(w - pad * 2) / 2, -viewH / 2, w - pad * 2, viewH);
    ctx.restore();

    this._drawAppHeader(ctx, w, `${photo.title} (${Math.round(this._galleryZoom * 100)}%)`, '#9333ea', [
      {
        label: '重置缩放',
        width: 164,
        onTap: () => {
          this._galleryZoom = 1;
          this._galleryPanX = 0;
          this._galleryPanY = 0;
        },
      },
    ]);

    ctx.fillStyle = 'rgba(203,213,225,0.8)';
    ctx.font = '400 28px "PingFang SC", sans-serif';
    ctx.textAlign = 'center';
    ctx.fillText('滚轮或按住 Ctrl + 拖拽体验双指捏合缩放 · 左右滑动切换照片', w / 2, h - 134);
  }

  _paintProceduralArtwork(ctx, idx, x, y, w, h) {
    const p = GALLERY_PHOTOS[idx].palette;
    const g = ctx.createLinearGradient(x, y, x + w, y + h);
    g.addColorStop(0, p[0]);
    g.addColorStop(0.55, p[1]);
    g.addColorStop(1, p[2]);
    ctx.fillStyle = g;
    ctx.fillRect(x, y, w, h);

    // Luminous sun/moon disc
    ctx.fillStyle = p[3];
    ctx.globalAlpha = 0.82;
    ctx.beginPath();
    ctx.arc(x + w * (0.28 + (idx % 3) * 0.22), y + h * 0.32, Math.min(w, h) * 0.16, 0, Math.PI * 2);
    ctx.fill();
    ctx.globalAlpha = 1;

    // Stylized layered horizon silhouettes
    for (let layer = 0; layer < 3; layer++) {
      ctx.beginPath();
      const baseY = y + h * (0.58 + layer * 0.14);
      ctx.moveTo(x, y + h);
      ctx.lineTo(x, baseY);
      for (let step = 1; step <= 6; step++) {
        const px = x + (w * step) / 6;
        const py = baseY + Math.sin(step * 1.4 + idx * 1.7 + layer * 2.1) * (h * 0.08);
        ctx.lineTo(px, py);
      }
      ctx.lineTo(x + w, y + h);
      ctx.closePath();
      ctx.fillStyle = layer === 2 ? 'rgba(5, 8, 16, 0.72)' : layer === 1 ? 'rgba(15, 23, 42, 0.45)' : 'rgba(255,255,255,0.14)';
      ctx.fill();
    }
  }

  _drawSettingsApp(ctx, w, h, isLandscape) {
    const top = this._drawAppHeader(ctx, w, '设置', '#38bdf8');
    const pad = 48;
    const colW = isLandscape ? (w - pad * 2 - 36) / 2 : w - pad * 2;

    // Status summary card
    roundRectPath(ctx, pad, top + 12, colW, 290, 36);
    ctx.fillStyle = 'rgba(56, 189, 248, 0.12)';
    ctx.fill();
    ctx.strokeStyle = 'rgba(56, 189, 248, 0.32)';
    ctx.lineWidth = 2;
    ctx.stroke();

    ctx.textAlign = 'left';
    ctx.textBaseline = 'top';
    ctx.fillStyle = '#38bdf8';
    ctx.font = '700 32px "PingFang SC", sans-serif';
    ctx.fillText('● 已连接到 PICO Space Pro', pad + 36, top + 46);
    ctx.fillStyle = '#ffffff';
    ctx.font = '600 38px "PingFang SC", sans-serif';
    ctx.fillText('PicoPhone 演示设备 (Android 16)', pad + 36, top + 100);
    ctx.fillStyle = 'rgba(203,213,225,0.85)';
    ctx.font = '400 28px "PingFang SC", sans-serif';
    ctx.fillText(
      `分辨率 ${this._width}×${this._height} · ${this._liveTelemetry.fps} FPS · 延迟 ${this._liveTelemetry.latencyMs}ms`,
      pad + 36,
      top + 168
    );
    ctx.fillText('协议：scrcpy 5.1 空间桥接 · WebCodecs 硬件加速就绪', pad + 36, top + 218);

    // Interactive setting rows
    const rows = [
      {
        title: '深邃空间暗色壁纸',
        desc: '切换模拟手机系统的桌面色彩风格',
        value: this._darkAccent,
        onToggle: () => {
          this._darkAccent = !this._darkAccent;
        },
      },
      {
        title: '测试息屏镜像模式',
        desc: '模拟类 iPhone 镜像关闭实体手机屏幕',
        value: !this._screenPower,
        onToggle: () => this.setScreenPower(!this._screenPower),
      },
      {
        title: '无线调试 (ADB TLS)',
        desc: 'Android 11+ 免数据线局域网自动发现',
        value: this._qsToggles.wifi,
        onToggle: () => {
          this._qsToggles.wifi = !this._qsToggles.wifi;
        },
      },
      {
        title: '屏幕自动旋转演示',
        desc: '点击立即在竖屏与横屏之间切换',
        value: this._width > this._height,
        onToggle: () => this.rotate(),
      },
    ];

    const listX = isLandscape ? pad + colW + 36 : pad;
    let ry = isLandscape ? top + 12 : top + 340;
    const rowH = 148;

    for (const row of rows) {
      roundRectPath(ctx, listX, ry, colW, rowH - 18, 30);
      ctx.fillStyle = 'rgba(255,255,255,0.06)';
      ctx.fill();

      ctx.fillStyle = '#ffffff';
      ctx.font = '600 32px "PingFang SC", sans-serif';
      ctx.fillText(row.title, listX + 34, ry + 26);

      ctx.fillStyle = 'rgba(148,163,184,0.9)';
      ctx.font = '400 25px "PingFang SC", sans-serif';
      ctx.fillText(row.desc, listX + 34, ry + 76);

      // Material You pill toggle
      const sw = 104;
      const sh = 56;
      const sx = listX + colW - sw - 34;
      const sy = ry + (rowH - 18 - sh) / 2;
      roundRectPath(ctx, sx, sy, sw, sh, sh / 2);
      ctx.fillStyle = row.value ? '#38bdf8' : 'rgba(148,163,184,0.35)';
      ctx.fill();
      ctx.beginPath();
      ctx.arc(row.value ? sx + sw - 28 : sx + 28, sy + sh / 2, 21, 0, Math.PI * 2);
      ctx.fillStyle = '#ffffff';
      ctx.fill();

      this._hitRegions.push({
        x: listX,
        y: ry,
        w: colW,
        h: rowH - 18,
        onTap: row.onToggle,
      });

      ry += rowH;
    }
  }

  _drawCalculatorApp(ctx, w, h, isLandscape) {
    const top = this._drawAppHeader(ctx, w, '计算器', '#10b981');
    const pad = 48;

    const dispX = pad;
    const dispY = top + 16;
    const dispW = isLandscape ? w * 0.38 : w - pad * 2;
    const dispH = isLandscape ? h - dispY - 140 : 420;

    roundRectPath(ctx, dispX, dispY, dispW, dispH, 36);
    ctx.fillStyle = 'rgba(255,255,255,0.05)';
    ctx.fill();

    ctx.textAlign = 'right';
    ctx.textBaseline = 'bottom';
    ctx.fillStyle = 'rgba(148,163,184,0.85)';
    ctx.font = '400 38px -apple-system, sans-serif';
    ctx.fillText(this._calcExpr, dispX + dispW - 40, dispY + dispH - 156);

    const fontSize = this._calcDisplay.length > 9 ? 76 : 118;
    ctx.fillStyle = '#ffffff';
    ctx.font = `300 ${fontSize}px -apple-system, sans-serif`;
    ctx.fillText(this._calcDisplay, dispX + dispW - 40, dispY + dispH - 36);

    const keys = [
      ['AC', '±', '%', '÷'],
      ['7', '8', '9', '×'],
      ['4', '5', '6', '-'],
      ['1', '2', '3', '+'],
      ['0', '.', '⌫', '='],
    ];

    const gridX = isLandscape ? dispX + dispW + 40 : pad;
    const gridY = isLandscape ? dispY : dispY + dispH + 40;
    const gridW = isLandscape ? w - gridX - pad : w - pad * 2;
    const gridH = h - gridY - 140;
    const gap = 22;
    const btnW = (gridW - gap * 3) / 4;
    const btnH = (gridH - gap * 4) / 5;

    keys.forEach((row, r) => {
      row.forEach((label, c) => {
        const bx = gridX + c * (btnW + gap);
        const by = gridY + r * (btnH + gap);

        let bg = 'rgba(255,255,255,0.08)';
        let fg = '#ffffff';
        if (['AC', '±', '%'].includes(label)) {
          bg = 'rgba(148,163,184,0.28)';
          fg = '#e2e8f0';
        } else if (['÷', '×', '-', '+'].includes(label)) {
          bg = 'rgba(56,189,248,0.28)';
          fg = '#7dd3fc';
        } else if (label === '=') {
          bg = '#10b981';
          fg = '#ffffff';
        }

        roundRectPath(ctx, bx, by, btnW, btnH, Math.min(btnW, btnH) * 0.42);
        ctx.fillStyle = bg;
        ctx.fill();

        ctx.fillStyle = fg;
        ctx.font = '600 46px -apple-system, "PingFang SC", sans-serif';
        ctx.textAlign = 'center';
        ctx.textBaseline = 'middle';
        ctx.fillText(label, bx + btnW / 2, by + btnH / 2);

        this._hitRegions.push({
          x: bx,
          y: by,
          w: btnW,
          h: btnH,
          onTap: () => this._calcInput(label),
        });
      });
    });
  }

  _drawRecentsView(ctx, w, h, isLandscape) {
    ctx.fillStyle = 'rgba(7, 11, 22, 0.86)';
    ctx.fillRect(0, 0, w, h);

    ctx.fillStyle = '#ffffff';
    ctx.font = '700 42px "PingFang SC", sans-serif';
    ctx.textAlign = 'center';
    ctx.textBaseline = 'top';
    ctx.fillText('最近使用的应用', w / 2, 132);

    const list = this._recentApps.slice(0, 4);
    const cols = isLandscape ? list.length : 2;
    const pad = 64;
    const gap = 36;
    const cardW = (w - pad * 2 - gap * (cols - 1)) / cols;
    const cardH = isLandscape ? 540 : 620;
    const startY = 240;

    list.forEach((appId, idx) => {
      const app = APP_LIST.find((a) => a.id === appId);
      if (!app) return;
      const col = idx % cols;
      const row = Math.floor(idx / cols);
      const x = pad + col * (cardW + gap);
      const y = startY + row * (cardH + gap);

      roundRectPath(ctx, x, y, cardW, cardH, 38);
      const g = ctx.createLinearGradient(x, y, x + cardW, y + cardH);
      g.addColorStop(0, `${app.bg[0]}44`);
      g.addColorStop(1, 'rgba(15, 23, 42, 0.92)');
      ctx.fillStyle = g;
      ctx.fill();
      ctx.strokeStyle = 'rgba(255,255,255,0.22)';
      ctx.lineWidth = 2;
      ctx.stroke();

      this._drawAppIconGlyph(ctx, app.id, x + cardW / 2, y + cardH * 0.42, 74);

      ctx.fillStyle = '#ffffff';
      ctx.font = '700 36px "PingFang SC", sans-serif';
      ctx.textAlign = 'center';
      ctx.fillText(app.name, x + cardW / 2, y + cardH * 0.68);
      ctx.fillStyle = 'rgba(203,213,225,0.75)';
      ctx.font = '400 26px "PingFang SC", sans-serif';
      ctx.fillText(app.subtitle, x + cardW / 2, y + cardH * 0.78);

      this._hitRegions.push({
        x,
        y,
        w: cardW,
        h: cardH,
        onTap: () => this._openApp(app.id),
      });
    });
  }

  _drawNotificationShade(ctx, w, h, isLandscape) {
    const p = this._shadeProgress;
    ctx.save();
    ctx.fillStyle = `rgba(6, 10, 20, ${0.88 * p})`;
    ctx.fillRect(0, 0, w, h);

    const offsetY = (p - 1) * h * 0.6;
    ctx.translate(0, offsetY);

    const pad = 54;
    const panelW = w - pad * 2;
    const cols = isLandscape ? 6 : 2;
    const gap = 24;
    const tileW = (panelW - gap * (cols - 1)) / cols;
    const tileH = 124;
    const startY = 136;

    const tiles = [
      { key: 'wifi', label: 'WLAN · 5GHz', active: this._qsToggles.wifi },
      { key: 'bluetooth', label: '蓝牙已开启', active: this._qsToggles.bluetooth },
      { key: 'mirror', label: 'PICO 空间镜像', active: this._qsToggles.mirror },
      { key: 'dnd', label: '勿扰模式', active: this._qsToggles.dnd },
      { key: 'torch', label: '手电筒', active: this._qsToggles.torch },
      { key: 'autoRotate', label: '自动旋转', active: this._qsToggles.autoRotate },
    ];

    tiles.forEach((tile, idx) => {
      const col = idx % cols;
      const row = Math.floor(idx / cols);
      const tx = pad + col * (tileW + gap);
      const ty = startY + row * (tileH + gap);

      roundRectPath(ctx, tx, ty, tileW, tileH, 34);
      ctx.fillStyle = tile.active ? '#0284c7' : 'rgba(255,255,255,0.1)';
      ctx.fill();

      ctx.fillStyle = '#ffffff';
      ctx.font = '600 28px "PingFang SC", sans-serif';
      ctx.textAlign = 'left';
      ctx.textBaseline = 'middle';
      ctx.fillText(tile.label, tx + 32, ty + tileH / 2);

      if (p > 0.7) {
        this._hitRegions.push({
          x: tx,
          y: ty,
          w: tileW,
          h: tileH,
          onTap: () => {
            this._qsToggles[tile.key] = !this._qsToggles[tile.key];
          },
        });
      }
    });

    // Notification cards
    const notifY = startY + Math.ceil(tiles.length / cols) * (tileH + gap) + 32;
    const notifs = [
      { title: 'PicoPhone Mirror', body: '已连接到 PICO Space Pro · 60 FPS 低延迟空间投屏' },
      { title: '备忘录 · 双向剪贴板就绪', body: '在顶部悬停栏或侧边栏可一键同步剪贴板与发送文件' },
    ];
    notifs.forEach((n, idx) => {
      const ny = notifY + idx * 176;
      roundRectPath(ctx, pad, ny, panelW, 152, 34);
      ctx.fillStyle = 'rgba(255,255,255,0.09)';
      ctx.fill();
      ctx.fillStyle = '#38bdf8';
      ctx.font = '600 28px "PingFang SC", sans-serif';
      ctx.textAlign = 'left';
      ctx.textBaseline = 'top';
      ctx.fillText(n.title, pad + 34, ny + 30);
      ctx.fillStyle = 'rgba(226,232,240,0.88)';
      ctx.font = '400 26px "PingFang SC", sans-serif';
      ctx.fillText(n.body, pad + 34, ny + 82);
    });

    // Tap empty lower area to dismiss shade
    if (p > 0.7) {
      this._hitRegions.push({
        x: 0,
        y: notifY + 370,
        w,
        h: Math.max(120, h - (notifY + 370)),
        onTap: () => {
          this._shadeTarget = 0;
        },
      });
    }

    ctx.restore();
  }

  _drawVolumeHud(ctx, w, h) {
    const hudW = 92;
    const hudH = 380;
    const x = w - hudW - 38;
    const y = h * 0.28;

    ctx.save();
    roundRectPath(ctx, x, y, hudW, hudH, 46);
    ctx.fillStyle = 'rgba(15, 23, 42, 0.85)';
    ctx.fill();
    ctx.strokeStyle = 'rgba(255,255,255,0.2)';
    ctx.lineWidth = 2;
    ctx.stroke();

    const trackH = hudH - 120;
    const fillH = (trackH * this._volume) / 100;
    roundRectPath(ctx, x + 28, y + 36, 36, trackH, 18);
    ctx.fillStyle = 'rgba(255,255,255,0.14)';
    ctx.fill();
    roundRectPath(ctx, x + 28, y + 36 + (trackH - fillH), 36, Math.max(12, fillH), 18);
    ctx.fillStyle = '#38bdf8';
    ctx.fill();

    ctx.fillStyle = '#ffffff';
    ctx.font = '600 26px sans-serif';
    ctx.textAlign = 'center';
    ctx.fillText(`${this._volume}`, x + hudW / 2, y + hudH - 42);
    ctx.restore();
  }

  _drawToast(ctx, w, h, text) {
    ctx.save();
    ctx.font = '500 30px "PingFang SC", sans-serif';
    const tw = Math.min(w - 120, ctx.measureText(text).width + 88);
    const th = 78;
    const x = (w - tw) / 2;
    const y = h - 220;
    roundRectPath(ctx, x, y, tw, th, 39);
    ctx.fillStyle = 'rgba(15, 23, 42, 0.92)';
    ctx.fill();
    ctx.strokeStyle = 'rgba(56, 189, 248, 0.45)';
    ctx.lineWidth = 2;
    ctx.stroke();

    ctx.fillStyle = '#f8fafc';
    ctx.textAlign = 'center';
    ctx.textBaseline = 'middle';
    ctx.fillText(text, w / 2, y + th / 2);
    ctx.restore();
  }

  _drawScreenOffOverlay(ctx, w, h) {
    ctx.save();
    ctx.globalAlpha = this._screenOffAlpha;
    ctx.fillStyle = '#020306';
    ctx.fillRect(0, 0, w, h);

    ctx.fillStyle = 'rgba(148, 163, 184, 0.72)';
    ctx.font = '500 34px "PingFang SC", sans-serif';
    ctx.textAlign = 'center';
    ctx.textBaseline = 'middle';
    ctx.fillText('手机实体屏幕已关闭', w / 2, h / 2 - 28);

    ctx.fillStyle = 'rgba(100, 116, 139, 0.75)';
    ctx.font = '400 26px "PingFang SC", sans-serif';
    ctx.fillText('轻触画面或点击「电源 / 亮屏」即可唤醒', w / 2, h / 2 + 28);
    ctx.restore();
  }
}
