/**
 * InputController: maps DOM Pointer, Wheel, and Keyboard events on the mirror canvas
 * into Android device coordinates and scrcpy control payloads.
 *
 * Highlights:
 * - PICO VR Ray-Pointer Anti-Jitter Tap Stabilizer (configurable deadzone, default 6px)
 * - Multi-Touch Pinch-to-Zoom (Ctrl / Alt + drag mirrors virtual 2nd finger pointerId = -3)
 * - Letterbox / object-fit: contain aware coordinate projection
 * - Natural throttled wheel scrolling in scrcpy [-16, 16] range
 * - Hardware keyboard + Chinese IME cooperation (auto-pauses on focused inputs)
 */

import {
  ANDROID_KEYCODES,
  ANDROID_META,
  domEventToAndroidKey,
} from './android-keycodes.js';

const PRIMARY_POINTER_ID = -2;
const PINCH_VIRTUAL_POINTER_ID = -3;

function clamp(val, min, max) {
  return val < min ? min : val > max ? max : val;
}

function isEditableElement(el) {
  if (!el) return false;
  const tag = (el.tagName || '').toUpperCase();
  if (tag === 'INPUT' || tag === 'TEXTAREA' || tag === 'SELECT') return true;
  if (el.isContentEditable) return true;
  return false;
}

export class InputController {
  /**
   * @param {HTMLCanvasElement | null} canvas
   * @param {{
   *   antiJitter?: boolean,
   *   tapDeadzonePx?: number,
   *   pinchModifier?: string,
   *   onTouch?: (msg: Object) => void,
   *   onScroll?: (msg: Object) => void,
   *   onKey?: (msg: Object) => void,
   *   onText?: (text: string) => void,
   *   onAction?: (name: string) => void,
   *   onSyncClipboard?: (text: string, paste: boolean) => void,
   *   onTouchRipple?: (detail: Object) => void,
   *   onUserGesture?: () => void
   * }} [options]
   */
  constructor(canvas, options = {}) {
    this._canvas = canvas;
    this._antiJitter = options.antiJitter !== undefined ? Boolean(options.antiJitter) : true;
    this._tapDeadzonePx =
      typeof options.tapDeadzonePx === 'number' && options.tapDeadzonePx >= 0
        ? options.tapDeadzonePx
        : 6;
    this._pinchModifier = options.pinchModifier || 'Control';

    this._onTouch = options.onTouch || null;
    this._onScroll = options.onScroll || null;
    this._onKey = options.onKey || null;
    this._onText = options.onText || null;
    this._onAction = options.onAction || null;
    this._onSyncClipboard = options.onSyncClipboard || null;
    this._onTouchRipple = options.onTouchRipple || null;
    this._onUserGesture = options.onUserGesture || null;

    this._deviceWidth = 1080;
    this._deviceHeight = 2400;
    this._enabled = false;
    this._keyboardCapture = true;
    this._attached = false;

    // Active pointer tracking: domPointerId -> state
    this._pointers = new Map();
    this._pressedKeycodes = new Set();

    // Coalesced smooth wheel scroll state
    this._pendingScroll = null;
    this._scrollRafId = 0;

    // Bind DOM handlers
    this._boundPointerDown = (e) => this._handlePointerDown(e);
    this._boundPointerMove = (e) => this._handlePointerMove(e);
    this._boundPointerUp = (e) => this._handlePointerUp(e, 'up');
    this._boundPointerCancel = (e) => this._handlePointerUp(e, 'cancel');
    this._boundContextMenu = (e) => this._handleContextMenu(e);
    this._boundWheel = (e) => this._handleWheel(e);
    this._boundKeyDown = (e) => this._handleKeyDown(e);
    this._boundKeyUp = (e) => this._handleKeyUp(e);
    this._boundWindowBlur = () => this._handleWindowBlur();
  }

  /**
   * Attach DOM listeners to canvas and window. Safe in non-DOM environments.
   */
  attach() {
    if (this._attached || !this._canvas) return;
    this._attached = true;

    this._canvas.addEventListener('pointerdown', this._boundPointerDown);
    this._canvas.addEventListener('pointermove', this._boundPointerMove);
    this._canvas.addEventListener('pointerup', this._boundPointerUp);
    this._canvas.addEventListener('pointercancel', this._boundPointerCancel);
    this._canvas.addEventListener('contextmenu', this._boundContextMenu);
    this._canvas.addEventListener('wheel', this._boundWheel, { passive: false });

    if (typeof window !== 'undefined') {
      window.addEventListener('keydown', this._boundKeyDown);
      window.addEventListener('keyup', this._boundKeyUp);
      window.addEventListener('blur', this._boundWindowBlur);
    }
  }

  /**
   * Remove all DOM listeners and release active pointers/keys.
   */
  detach() {
    if (!this._attached) return;
    this._attached = false;

    this._releaseAllPointers();
    this._releaseAllKeys();
    this._cancelPendingScroll();

    if (this._canvas) {
      this._canvas.removeEventListener('pointerdown', this._boundPointerDown);
      this._canvas.removeEventListener('pointermove', this._boundPointerMove);
      this._canvas.removeEventListener('pointerup', this._boundPointerUp);
      this._canvas.removeEventListener('pointercancel', this._boundPointerCancel);
      this._canvas.removeEventListener('contextmenu', this._boundContextMenu);
      this._canvas.removeEventListener('wheel', this._boundWheel);
    }

    if (typeof window !== 'undefined') {
      window.removeEventListener('keydown', this._boundKeyDown);
      window.removeEventListener('keyup', this._boundKeyUp);
      window.removeEventListener('blur', this._boundWindowBlur);
    }
  }

  setEnabled(enabled) {
    this._enabled = Boolean(enabled);
    if (!this._enabled) {
      this._releaseAllPointers();
      this._releaseAllKeys();
      this._cancelPendingScroll();
    }
  }

  setDeviceSize(width, height) {
    if (width > 0 && height > 0) {
      this._deviceWidth = Math.round(width);
      this._deviceHeight = Math.round(height);
    }
  }

  setAntiJitter(enabled, deadzonePx = 6) {
    this._antiJitter = Boolean(enabled);
    if (typeof deadzonePx === 'number' && Number.isFinite(deadzonePx) && deadzonePx >= 0) {
      this._tapDeadzonePx = deadzonePx;
    }
  }

  setKeyboardCapture(enabled) {
    const next = Boolean(enabled);
    if (this._keyboardCapture && !next) {
      this._releaseAllKeys();
    }
    this._keyboardCapture = next;
  }

  /**
   * Inject Unicode / Chinese IME / Emoji text through the engine.
   * @param {string} text
   */
  sendText(text) {
    if (typeof text === 'string' && text.length > 0 && this._onText) {
      this._onText(text);
    }
  }

  /**
   * Project browser client coordinates (clientX, clientY) to Android device pixel coordinates,
   * accurately accounting for CSS object-fit: contain letterboxing and canvas aspect ratio.
   * @param {number} clientX
   * @param {number} clientY
   * @returns {{ x: number, y: number, inside: boolean }}
   */
  clientToDevice(clientX, clientY) {
    if (!this._canvas) {
      return { x: 0, y: 0, inside: false };
    }

    const rect = this._canvas.getBoundingClientRect();
    if (rect.width <= 0 || rect.height <= 0) {
      return { x: 0, y: 0, inside: false };
    }

    let contentLeft = rect.left;
    let contentTop = rect.top;
    let contentWidth = rect.width;
    let contentHeight = rect.height;

    const devAspect = this._deviceWidth / this._deviceHeight;
    const boxAspect = rect.width / rect.height;

    // Account for object-fit: contain letterboxing when container aspect differs from video aspect
    let objectFit = 'contain';
    if (typeof getComputedStyle === 'function') {
      try {
        objectFit = getComputedStyle(this._canvas).objectFit || 'contain';
      } catch {
        objectFit = 'contain';
      }
    }

    if (objectFit === 'contain' && Math.abs(devAspect - boxAspect) > 0.005) {
      if (boxAspect > devAspect) {
        // Pillarboxed left/right
        contentHeight = rect.height;
        contentWidth = contentHeight * devAspect;
        contentLeft = rect.left + (rect.width - contentWidth) / 2;
      } else {
        // Letterboxed top/bottom
        contentWidth = rect.width;
        contentHeight = contentWidth / devAspect;
        contentTop = rect.top + (rect.height - contentHeight) / 2;
      }
    }

    const normX = (clientX - contentLeft) / contentWidth;
    const normY = (clientY - contentTop) / contentHeight;
    const inside = normX >= 0 && normX <= 1 && normY >= 0 && normY <= 1;

    const x = clamp(Math.round(normX * this._deviceWidth), 0, Math.max(0, this._deviceWidth - 1));
    const y = clamp(Math.round(normY * this._deviceHeight), 0, Math.max(0, this._deviceHeight - 1));

    return { x, y, inside };
  }

  _mirrorPoint(x, y) {
    const cx = this._deviceWidth / 2;
    const cy = this._deviceHeight / 2;
    return {
      x: clamp(Math.round(2 * cx - x), 0, Math.max(0, this._deviceWidth - 1)),
      y: clamp(Math.round(2 * cy - y), 0, Math.max(0, this._deviceHeight - 1)),
    };
  }

  _isPinchModifierPressed(e) {
    if (!e) return false;
    if (this._pinchModifier === 'Alt') return Boolean(e.altKey || e.ctrlKey);
    if (this._pinchModifier === 'Shift') return Boolean(e.shiftKey);
    return Boolean(e.ctrlKey || e.altKey);
  }

  _allocateScrcpyPointerId() {
    const used = new Set();
    for (const st of this._pointers.values()) {
      used.add(st.scrcpyPointerId);
      if (st.pinch) used.add(PINCH_VIRTUAL_POINTER_ID);
    }
    if (!used.has(PRIMARY_POINTER_ID)) return PRIMARY_POINTER_ID;
    let candidate = -4;
    while (used.has(candidate)) candidate--;
    return candidate;
  }

  _handleContextMenu(e) {
    if (!this._enabled) return;
    e.preventDefault();
  }

  _handlePointerDown(e) {
    if (!this._enabled) return;

    if (this._onUserGesture) {
      this._onUserGesture();
    }

    // Right-click -> Android Back; Middle-click -> Android Home
    if (e.pointerType === 'mouse' && e.button === 2) {
      e.preventDefault();
      if (this._onAction) this._onAction('back');
      return;
    }
    if (e.pointerType === 'mouse' && e.button === 1) {
      e.preventDefault();
      if (this._onAction) this._onAction('home');
      return;
    }
    if (e.button !== 0 && e.pointerType === 'mouse') {
      return;
    }

    const pos = this.clientToDevice(e.clientX, e.clientY);
    if (!pos.inside) return;

    e.preventDefault();
    try {
      this._canvas.setPointerCapture(e.pointerId);
    } catch {
      // Synthetic events or detached canvas
    }

    const isPinch = this._pointers.size === 0 && this._isPinchModifierPressed(e);
    const scrcpyPointerId = isPinch ? PRIMARY_POINTER_ID : this._allocateScrcpyPointerId();
    const pressure = e.pressure > 0 ? Math.min(1, e.pressure) : 1.0;

    // Anti-jitter tap deadzone applies to single-finger interactions (disabled during pinch)
    const brokenDeadzone = isPinch || !this._antiJitter || this._tapDeadzonePx <= 0;

    const state = {
      domPointerId: e.pointerId,
      scrcpyPointerId,
      startClientX: e.clientX,
      startClientY: e.clientY,
      startX: pos.x,
      startY: pos.y,
      lastX: pos.x,
      lastY: pos.y,
      brokenDeadzone,
      pinch: isPinch,
      lastRippleAt: performance.now(),
    };
    this._pointers.set(e.pointerId, state);

    this._emitTouch('down', scrcpyPointerId, pos.x, pos.y, pressure);

    if (isPinch) {
      const m = this._mirrorPoint(pos.x, pos.y);
      this._emitTouch('down', PINCH_VIRTUAL_POINTER_ID, m.x, m.y, pressure);
    }

    this._emitTouchRipple(e.clientX, e.clientY, pos.x, pos.y, isPinch ? 'pinch' : 'tap');
  }

  _handlePointerMove(e) {
    if (!this._enabled) return;
    const state = this._pointers.get(e.pointerId);
    if (!state) return;

    e.preventDefault();

    // PICO VR Ray-Pointer Anti-Jitter Tap Stabilizer
    if (!state.brokenDeadzone) {
      const dist = Math.hypot(e.clientX - state.startClientX, e.clientY - state.startClientY);
      if (dist < this._tapDeadzonePx) {
        return; // Hold micro-jitter cleanly until deliberate drag exceeds deadzone
      }
      state.brokenDeadzone = true;
    }

    const pos = this.clientToDevice(e.clientX, e.clientY);
    if (pos.x === state.lastX && pos.y === state.lastY) return;

    state.lastX = pos.x;
    state.lastY = pos.y;
    const pressure = e.pressure > 0 ? Math.min(1, e.pressure) : 1.0;

    this._emitTouch('move', state.scrcpyPointerId, pos.x, pos.y, pressure);

    if (state.pinch) {
      const m = this._mirrorPoint(pos.x, pos.y);
      this._emitTouch('move', PINCH_VIRTUAL_POINTER_ID, m.x, m.y, pressure);
    }

    const now = performance.now();
    if (now - state.lastRippleAt > 75) {
      state.lastRippleAt = now;
      this._emitTouchRipple(e.clientX, e.clientY, pos.x, pos.y, state.pinch ? 'pinch' : 'drag');
    }
  }

  _handlePointerUp(e, action) {
    const state = this._pointers.get(e.pointerId);
    if (!state) return;

    this._pointers.delete(e.pointerId);
    try {
      if (this._canvas && this._canvas.hasPointerCapture && this._canvas.hasPointerCapture(e.pointerId)) {
        this._canvas.releasePointerCapture(e.pointerId);
      }
    } catch {
      // Ignore
    }

    // If tap stayed within VR anti-jitter deadzone, release on the exact crisp tap coordinate!
    const pos = state.brokenDeadzone
      ? this.clientToDevice(e.clientX, e.clientY)
      : { x: state.startX, y: state.startY };

    this._emitTouch(action, state.scrcpyPointerId, pos.x, pos.y, 0);

    if (state.pinch) {
      const m = this._mirrorPoint(pos.x, pos.y);
      this._emitTouch(action, PINCH_VIRTUAL_POINTER_ID, m.x, m.y, 0);
    }
  }

  _handleWheel(e) {
    if (!this._enabled) return;
    const pos = this.clientToDevice(e.clientX, e.clientY);
    if (!pos.inside) return;

    e.preventDefault();
    if (this._onUserGesture) {
      this._onUserGesture();
    }

    // Normalize wheel deltas across mouse wheels (lines), trackpads (pixels), and pages
    let scale = 1 / 100; // DOM_DELTA_PIXEL
    if (e.deltaMode === 1) scale = 1 / 2.5; // DOM_DELTA_LINE
    else if (e.deltaMode === 2) scale = 4; // DOM_DELTA_PAGE

    // Android AXIS_VSCROLL: positive = scroll up (deltaY < 0), negative = scroll down (deltaY > 0)
    const dh = e.deltaX * scale;
    const dv = -e.deltaY * scale;

    if (!this._pendingScroll) {
      this._pendingScroll = {
        x: pos.x,
        y: pos.y,
        hScroll: dh,
        vScroll: dv,
      };
    } else {
      this._pendingScroll.x = pos.x;
      this._pendingScroll.y = pos.y;
      this._pendingScroll.hScroll += dh;
      this._pendingScroll.vScroll += dv;
    }

    if (!this._scrollRafId && typeof requestAnimationFrame === 'function') {
      this._scrollRafId = requestAnimationFrame(() => this._flushScroll());
    } else if (typeof requestAnimationFrame !== 'function') {
      this._flushScroll();
    }
  }

  _flushScroll() {
    this._scrollRafId = 0;
    const pending = this._pendingScroll;
    this._pendingScroll = null;
    if (!pending || !this._enabled || !this._onScroll) return;

    const hScroll = clamp(Number(pending.hScroll.toFixed(3)), -16, 16);
    const vScroll = clamp(Number(pending.vScroll.toFixed(3)), -16, 16);
    if (hScroll === 0 && vScroll === 0) return;

    this._onScroll({
      type: 'scroll',
      x: pending.x,
      y: pending.y,
      width: this._deviceWidth,
      height: this._deviceHeight,
      hScroll,
      vScroll,
    });
  }

  _cancelPendingScroll() {
    this._pendingScroll = null;
    if (this._scrollRafId && typeof cancelAnimationFrame === 'function') {
      cancelAnimationFrame(this._scrollRafId);
      this._scrollRafId = 0;
    }
  }

  _shouldIgnoreKeyboardEvent(e) {
    if (!this._enabled || !this._keyboardCapture) return true;
    if (e.isComposing || e.keyCode === 229) return true;
    if (typeof document !== 'undefined' && isEditableElement(document.activeElement)) {
      return true;
    }
    if (isEditableElement(e.target)) return true;
    return false;
  }

  _isBrowserOrUiShortcut(e) {
    // Allow Spatial UI's floating Chinese IME shortcut (Ctrl+Shift+Space)
    if (e.ctrlKey && e.shiftKey && (e.code === 'Space' || e.key === ' ')) return true;
    // Allow browser DevTools / Reload / Fullscreen
    if (e.code === 'F5' || e.code === 'F11' || e.code === 'F12') return true;
    if ((e.ctrlKey || e.metaKey) && e.shiftKey && ['KeyI', 'KeyJ', 'KeyC', 'KeyR'].includes(e.code)) {
      return true;
    }
    if ((e.ctrlKey || e.metaKey) && !e.altKey && e.code === 'KeyR') return true;
    return false;
  }

  _handleKeyDown(e) {
    if (this._shouldIgnoreKeyboardEvent(e)) return;
    if (this._isBrowserOrUiShortcut(e)) return;

    if (this._onUserGesture) {
      this._onUserGesture();
    }

    // Escape -> Android Back (wakes screen if off & backs out of apps cleanly)
    if (e.code === 'Escape' && !e.ctrlKey && !e.altKey && !e.metaKey && !e.shiftKey) {
      e.preventDefault();
      if (!e.repeat && this._onAction) {
        this._onAction('back');
      }
      return;
    }

    // Ctrl+V / Cmd+V -> sync browser clipboard into phone and paste (works for Chinese & Emoji!)
    const modPrimary = e.ctrlKey || e.metaKey;
    if (modPrimary && !e.altKey && (e.code === 'KeyV' || (e.key && e.key.toLowerCase() === 'v'))) {
      e.preventDefault();
      if (!e.repeat) {
        this._handlePasteShortcut();
      }
      return;
    }

    // Ctrl+C / Ctrl+A / Ctrl+X / Ctrl+Z -> normalize macOS Meta to Android CTRL
    if (modPrimary && !e.altKey && ['KeyC', 'KeyA', 'KeyX', 'KeyZ'].includes(e.code)) {
      e.preventDefault();
      const { keycode } = domEventToAndroidKey(e);
      if (keycode) {
        const meta =
          ANDROID_META.META_CTRL_ON |
          ANDROID_META.META_CTRL_LEFT_ON |
          (e.shiftKey ? ANDROID_META.META_SHIFT_ON | ANDROID_META.META_SHIFT_LEFT_ON : 0);
        this._pressedKeycodes.add(keycode);
        this._emitKey('down', keycode, e.repeat ? 1 : 0, meta);
      }
      return;
    }

    // Direct non-ASCII printable character (e.g. CJK / accented char emitted directly)
    if (
      !e.ctrlKey &&
      !e.altKey &&
      !e.metaKey &&
      e.key &&
      e.key.length === 1 &&
      e.key.charCodeAt(0) > 127
    ) {
      e.preventDefault();
      this.sendText(e.key);
      return;
    }

    const { keycode, metaState } = domEventToAndroidKey(e);
    if (!keycode) return;

    e.preventDefault();
    this._pressedKeycodes.add(keycode);
    this._emitKey('down', keycode, e.repeat ? 1 : 0, metaState);
  }

  _handleKeyUp(e) {
    if (this._shouldIgnoreKeyboardEvent(e)) return;
    if (this._isBrowserOrUiShortcut(e)) return;

    if (e.code === 'Escape' && !e.ctrlKey && !e.altKey && !e.metaKey && !e.shiftKey) {
      e.preventDefault();
      return;
    }

    const { keycode, metaState } = domEventToAndroidKey(e);
    if (!keycode) return;

    if (!this._pressedKeycodes.has(keycode)) return;
    this._pressedKeycodes.delete(keycode);

    e.preventDefault();
    const modPrimary = e.ctrlKey || e.metaKey;
    const normalizedMeta =
      modPrimary && ['KeyC', 'KeyA', 'KeyX', 'KeyZ'].includes(e.code)
        ? ANDROID_META.META_CTRL_ON | ANDROID_META.META_CTRL_LEFT_ON
        : metaState;
    this._emitKey('up', keycode, 0, normalizedMeta);
  }

  async _handlePasteShortcut() {
    if (
      typeof navigator !== 'undefined' &&
      navigator.clipboard &&
      typeof navigator.clipboard.readText === 'function'
    ) {
      try {
        const text = await navigator.clipboard.readText();
        if (text && this._onSyncClipboard) {
          this._onSyncClipboard(text, true);
          return;
        }
      } catch {
        // Permission denied or unavailable; fall through to native Android Ctrl+V
      }
    }

    const ctrlMeta = ANDROID_META.META_CTRL_ON | ANDROID_META.META_CTRL_LEFT_ON;
    this._emitKey('down', ANDROID_KEYCODES.KEYCODE_V, 0, ctrlMeta);
    this._emitKey('up', ANDROID_KEYCODES.KEYCODE_V, 0, ctrlMeta);
  }

  _handleWindowBlur() {
    this._releaseAllPointers();
    this._releaseAllKeys();
  }

  _releaseAllPointers() {
    for (const state of this._pointers.values()) {
      this._emitTouch('cancel', state.scrcpyPointerId, state.lastX, state.lastY, 0);
      if (state.pinch) {
        const m = this._mirrorPoint(state.lastX, state.lastY);
        this._emitTouch('cancel', PINCH_VIRTUAL_POINTER_ID, m.x, m.y, 0);
      }
    }
    this._pointers.clear();
  }

  _releaseAllKeys() {
    for (const keycode of this._pressedKeycodes) {
      this._emitKey('up', keycode, 0, 0);
    }
    this._pressedKeycodes.clear();
  }

  _emitTouch(action, pointerId, x, y, pressure) {
    if (!this._onTouch) return;
    this._onTouch({
      type: 'touch',
      action,
      pointerId,
      x,
      y,
      width: this._deviceWidth,
      height: this._deviceHeight,
      pressure,
    });
  }

  _emitKey(action, keycode, repeat, metaState) {
    if (!this._onKey) return;
    this._onKey({
      type: 'key',
      action,
      keycode,
      repeat,
      metaState,
    });
  }

  _emitTouchRipple(clientX, clientY, x, y, type) {
    if (!this._onTouchRipple) return;
    this._onTouchRipple({ clientX, clientY, x, y, type });
  }
}
