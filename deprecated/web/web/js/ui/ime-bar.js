// Floating Chinese & Emoji IME Input Bar
// Pauses global keyboard capture while open/focused so PICO native virtual keyboard or Bluetooth IME works cleanly.

import { ICONS } from './icons.js';

const ANDROID_KEYCODE_ENTER = 66;

export class ImeBar {
  constructor({ el, engine, toast, onStateChange }) {
    this.el = el;
    this.engine = engine;
    this.toast = toast;
    this.onStateChange = onStateChange;
    this.isOpen = false;
    this.isComposing = false;

    this._render();
    this._bindEvents();
  }

  open() {
    if (!this.isOpen) {
      this.isOpen = true;
      this.el.hidden = false;
      this.onStateChange?.(true);
    }
    requestAnimationFrame(() => {
      this.inputEl?.focus();
    });
  }

  close() {
    if (!this.isOpen) return;
    this.isOpen = false;
    this.el.hidden = true;
    this.inputEl?.blur();
    this.onStateChange?.(false);
  }

  toggle() {
    if (this.isOpen) this.close();
    else this.open();
  }

  _render() {
    this.el.innerHTML = `
      <div class="ime-bar-row">
        <input
          type="text"
          class="ime-input"
          id="ime-text-input"
          placeholder="输入中文、英文或 Emoji，按 Enter 直接发送到手机…"
          autocomplete="off"
          spellcheck="false"
        />
        <button type="button" class="btn btn-primary btn-sm" id="ime-send-btn" title="发送文字 (Enter)">
          ${ICONS.send}
          <span>发送</span>
        </button>
        <button type="button" class="icon-btn" id="ime-close-btn" aria-label="收起中文输入栏" data-tooltip="收起 (Esc)">
          ${ICONS.close}
        </button>
      </div>
      <div class="ime-bar-hint">
        <span>支持 PICO 系统键盘与蓝牙中文输入法 · 快捷键 Ctrl+Shift+Space</span>
        <div class="ime-quick-actions">
          <button type="button" class="ime-chip" id="ime-send-enter-btn">发送并回车</button>
          <button type="button" class="ime-chip" id="ime-paste-btn">粘贴并发送</button>
        </div>
      </div>
    `;
    this.inputEl = this.el.querySelector('#ime-text-input');
  }

  _bindEvents() {
    // Stop keyboard events inside IME bar from bubbling to window listeners
    this.el.addEventListener('keydown', (e) => {
      if (e.key === 'Escape') {
        e.preventDefault();
        e.stopPropagation();
        this.close();
        return;
      }
      e.stopPropagation();
    });
    this.el.addEventListener('keyup', (e) => e.stopPropagation());

    this.inputEl.addEventListener('compositionstart', () => {
      this.isComposing = true;
    });
    this.inputEl.addEventListener('compositionend', () => {
      this.isComposing = false;
    });

    this.inputEl.addEventListener('keydown', (e) => {
      if (e.key === 'Enter' && !this.isComposing && !e.isComposing) {
        e.preventDefault();
        const alsoEnter = e.ctrlKey || e.metaKey || e.shiftKey;
        this._submit(alsoEnter);
      }
    });

    this.el.querySelector('#ime-send-btn').addEventListener('click', () => {
      this._submit(false);
    });

    this.el.querySelector('#ime-send-enter-btn').addEventListener('click', () => {
      this._submit(true);
    });

    this.el.querySelector('#ime-paste-btn').addEventListener('click', async () => {
      try {
        const text = await navigator.clipboard.readText();
        if (!text) {
          this.toast.info('本机剪贴板为空');
          return;
        }
        this.engine.sendText(text);
        this.toast.success('已粘贴并发送到手机');
        this.inputEl.focus();
      } catch {
        this.toast.warn('浏览器未授权读取剪贴板，请直接粘贴到输入框后按发送');
        this.inputEl.focus();
      }
    });

    this.el.querySelector('#ime-close-btn').addEventListener('click', () => {
      this.close();
    });
  }

  _submit(sendEnterAfter = false) {
    const text = this.inputEl.value;
    if (!text) {
      if (sendEnterAfter) {
        this.engine.sendKey('down', ANDROID_KEYCODE_ENTER, 0);
        this.engine.sendKey('up', ANDROID_KEYCODE_ENTER, 0);
      }
      this.inputEl.focus();
      return;
    }

    this.engine.sendText(text);
    if (sendEnterAfter) {
      setTimeout(() => {
        this.engine.sendKey('down', ANDROID_KEYCODE_ENTER, 0);
        this.engine.sendKey('up', ANDROID_KEYCODE_ENTER, 0);
      }, 60);
    }

    this.inputEl.value = '';
    this.inputEl.focus();
  }
}
