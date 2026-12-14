// Settings Drawer & localStorage Preference Manager

import { ICONS } from './icons.js';

const STORAGE_KEY = 'picophone_mirror_settings_v2';

export const DEFAULT_SETTINGS = Object.freeze({
  maxSize: 1280,
  maxFps: 60,
  bitRateMbps: 8,
  videoCodec: 'h264',
  audio: true,
  audioCodec: 'auto',
  turnScreenOff: false,
  stayAwake: true,
  autoShowPatternGuide: true,
  antiJitter: true,
  tapDeadzonePx: 6,
  showTouchRipple: true,
  autoHideTitlebar: true,
  newDisplayEnabled: false,
  newDisplay: '1080x2400/420',
});

const STREAM_KEYS = new Set([
  'maxSize',
  'maxFps',
  'bitRateMbps',
  'videoCodec',
  'audio',
  'audioCodec',
  'turnScreenOff',
  'stayAwake',
  'newDisplayEnabled',
  'newDisplay',
]);

export function loadSettings() {
  try {
    const raw = localStorage.getItem(STORAGE_KEY);
    if (!raw) return { ...DEFAULT_SETTINGS };
    const parsed = JSON.parse(raw);
    return {
      ...DEFAULT_SETTINGS,
      ...parsed,
      maxSize: [720, 1080, 1280, 1600].includes(Number(parsed.maxSize))
        ? Number(parsed.maxSize)
        : DEFAULT_SETTINGS.maxSize,
      maxFps: [30, 60, 90, 120].includes(Number(parsed.maxFps))
        ? Number(parsed.maxFps)
        : DEFAULT_SETTINGS.maxFps,
      bitRateMbps: Math.min(20, Math.max(2, Number(parsed.bitRateMbps) || DEFAULT_SETTINGS.bitRateMbps)),
      tapDeadzonePx: Math.min(14, Math.max(0, Number(parsed.tapDeadzonePx ?? DEFAULT_SETTINGS.tapDeadzonePx))),
    };
  } catch {
    return { ...DEFAULT_SETTINGS };
  }
}

export function saveSettings(settings) {
  try {
    localStorage.setItem(STORAGE_KEY, JSON.stringify(settings));
  } catch {
    // Ignore storage quota errors in restricted browsing modes
  }
}

export function buildSessionConfig(settings, target) {
  const mode = target.mode || 'live';
  return {
    mode,
    ...(target.serial ? { serial: target.serial } : {}),
    maxSize: settings.maxSize,
    maxFps: settings.maxFps,
    bitRate: settings.bitRateMbps * 1_000_000,
    audio: Boolean(settings.audio),
    audioCodec: settings.audioCodec || 'auto',
    videoCodec: settings.videoCodec || 'h264',
    turnScreenOff: mode === 'demo' ? false : Boolean(settings.turnScreenOff),
    stayAwake: mode === 'demo' ? false : Boolean(settings.stayAwake),
    newDisplay: settings.newDisplayEnabled ? (settings.newDisplay || '1080x2400/420') : '',
  };
}

export class SettingsPanel {
  constructor({ backdropEl, drawerEl, settings, onChange, onReconnect, onOpenChange }) {
    this.backdropEl = backdropEl;
    this.drawerEl = drawerEl;
    this.settings = { ...settings };
    this.onChange = onChange;
    this.onReconnect = onReconnect;
    this.onOpenChange = onOpenChange;
    this.isOpen = false;
    this.isLiveSession = false;
    this.pendingReconnect = false;

    this._render();
    this._bindEvents();
  }

  setLiveSession(isLive) {
    this.isLiveSession = Boolean(isLive);
    if (!this.isLiveSession) {
      this.pendingReconnect = false;
    }
    this._updateReconnectButton();
  }

  open() {
    this.isOpen = true;
    this._syncInputs();
    this.backdropEl.classList.add('is-open');
    this.drawerEl.classList.add('is-open');
    this.drawerEl.setAttribute('aria-hidden', 'false');
    this.onOpenChange?.(true);
  }

  close() {
    if (!this.isOpen) return;
    this.isOpen = false;
    this.backdropEl.classList.remove('is-open');
    this.drawerEl.classList.remove('is-open');
    this.drawerEl.setAttribute('aria-hidden', 'true');
    this.onOpenChange?.(false);
  }

  _render() {
    this.drawerEl.innerHTML = `
      <div class="drawer-header">
        <h2>${ICONS.sliders} <span>镜像与空间操控设置</span></h2>
        <button type="button" class="icon-btn" id="settings-close-btn" aria-label="关闭设置">
          ${ICONS.close}
        </button>
      </div>

      <div class="drawer-body">
        <section class="setting-group">
          <div class="setting-group-title">画面与传输质量</div>
          <div class="setting-card">
            <div class="setting-label">
              <strong>分辨率预设</strong>
              <span>影响画面清晰度与解码负载</span>
            </div>
            <div class="segmented" data-setting="maxSize">
              <button type="button" class="segmented-btn" data-value="720">720p<br><small>流畅</small></button>
              <button type="button" class="segmented-btn" data-value="1080">1080p<br><small>均衡</small></button>
              <button type="button" class="segmented-btn" data-value="1280">1280p<br><small>高清</small></button>
              <button type="button" class="segmented-btn" data-value="1600">1600p<br><small>超清</small></button>
            </div>

            <div class="setting-label">
              <strong>目标帧率 (FPS)</strong>
              <span>高刷手机推荐 60 或 90 FPS</span>
            </div>
            <div class="segmented" data-setting="maxFps">
              <button type="button" class="segmented-btn tabular-nums" data-value="30">30</button>
              <button type="button" class="segmented-btn tabular-nums" data-value="60">60</button>
              <button type="button" class="segmented-btn tabular-nums" data-value="90">90</button>
              <button type="button" class="segmented-btn tabular-nums" data-value="120">120</button>
            </div>

            <div class="form-field">
              <div class="range-header">
                <span>视频码率</span>
                <span class="range-value tabular-nums" id="setting-bitrate-val">8 Mbps</span>
              </div>
              <input type="range" class="spatial-range" id="setting-bitrate" min="2" max="20" step="1" value="8" />
            </div>

            <div class="setting-label">
              <strong>视频编码格式</strong>
            </div>
            <div class="segmented" data-setting="videoCodec">
              <button type="button" class="segmented-btn" data-value="h264">H.264 兼容性最佳</button>
              <button type="button" class="segmented-btn" data-value="h265">H.265 省带宽</button>
            </div>
          </div>
        </section>

        <section class="setting-group">
          <div class="setting-group-title">音频同步</div>
          <div class="setting-card">
            <label class="setting-row">
              <div class="setting-label">
                <strong>传输手机音频</strong>
                <span>将手机媒体声音低延迟同步至 PICO 扬声器</span>
              </div>
              <span class="toggle-switch">
                <input type="checkbox" id="setting-audio" />
                <span class="toggle-track"></span>
              </span>
            </label>

            <div class="setting-label">
              <strong>音频解码模式</strong>
            </div>
            <div class="segmented" data-setting="audioCodec">
              <button type="button" class="segmented-btn" data-value="auto">自动</button>
              <button type="button" class="segmented-btn" data-value="opus">Opus</button>
              <button type="button" class="segmented-btn" data-value="raw">PCM</button>
            </div>
          </div>
        </section>

        <section class="setting-group">
          <div class="setting-group-title">iPhone 镜像级空间体验</div>
          <div class="setting-card">
            <label class="setting-row">
              <div class="setting-label">
                <strong>镜像时关闭手机屏幕</strong>
                <span>类 MacBook iPhone 镜像：息屏省电、保护隐私</span>
              </div>
              <span class="toggle-switch">
                <input type="checkbox" id="setting-turn-screen-off" />
                <span class="toggle-track"></span>
              </span>
            </label>

            <label class="setting-row">
              <div class="setting-label">
                <strong>充电时保持不锁屏 (stay_awake)</strong>
                <span>充电状态下镜像期间保持手机唤醒，减少重复解锁</span>
              </div>
              <span class="toggle-switch">
                <input type="checkbox" id="setting-stay-awake" />
                <span class="toggle-track"></span>
              </span>
            </label>

            <label class="setting-row">
              <div class="setting-label">
                <strong>锁屏自动显示九宫格解锁辅助</strong>
                <span>检测到锁屏时自动显示 3×3 点阵引导（适配 Android 16 防截屏锁屏）</span>
              </div>
              <span class="toggle-switch">
                <input type="checkbox" id="setting-auto-pattern-guide" />
                <span class="toggle-track"></span>
              </span>
            </label>

            <label class="setting-row">
              <div class="setting-label">
                <strong>VR 射线防抖动点击</strong>
                <span>过滤手柄射线与手势捏合的微小抖动，点击图标更精准</span>
              </div>
              <span class="toggle-switch">
                <input type="checkbox" id="setting-anti-jitter" />
                <span class="toggle-track"></span>
              </span>
            </label>

            <div class="form-field" id="deadzone-field">
              <div class="range-header">
                <span>防抖死区半径</span>
                <span class="range-value tabular-nums" id="setting-deadzone-val">6 px</span>
              </div>
              <input type="range" class="spatial-range" id="setting-deadzone" min="0" max="14" step="1" value="6" />
            </div>

            <label class="setting-row">
              <div class="setting-label">
                <strong>显示点击波纹反馈</strong>
                <span>在触控落点显示柔和空间光环，确认点击生效</span>
              </div>
              <span class="toggle-switch">
                <input type="checkbox" id="setting-ripple" />
                <span class="toggle-track"></span>
              </span>
            </label>

            <label class="setting-row">
              <div class="setting-label">
                <strong>自动隐藏顶部工具栏</strong>
                <span>操作画面 2.5 秒后自动淡出，移至顶部边缘自动唤出</span>
              </div>
              <span class="toggle-switch">
                <input type="checkbox" id="setting-autohide" />
                <span class="toggle-track"></span>
              </span>
            </label>
          </div>
        </section>

        <section class="setting-group">
          <div class="setting-group-title">实验性功能</div>
          <div class="setting-card">
            <label class="setting-row">
              <div class="setting-label">
                <strong>独立虚拟屏模式 (Android 10+)</strong>
                <span>在后台创建独立虚拟显示屏，不影响手机当前操作</span>
              </div>
              <span class="toggle-switch">
                <input type="checkbox" id="setting-virtual-display" />
                <span class="toggle-track"></span>
              </span>
            </label>

            <div class="form-field" id="virtual-display-field" hidden>
              <label class="form-label" for="setting-virtual-spec">虚拟屏分辨率与 DPI</label>
              <input
                type="text"
                class="input-field tabular-nums"
                id="setting-virtual-spec"
                placeholder="1080x2400/420"
              />
            </div>
          </div>
        </section>
      </div>

      <div class="drawer-footer">
        <button type="button" class="btn btn-ghost btn-sm" id="settings-reset-btn">恢复默认</button>
        <button type="button" class="btn btn-primary btn-sm" id="settings-reconnect-btn" hidden>
          ${ICONS.refresh} <span>立即重连生效</span>
        </button>
      </div>
    `;
  }

  _bindEvents() {
    this.backdropEl.addEventListener('click', () => this.close());
    this.drawerEl.querySelector('#settings-close-btn').addEventListener('click', () => this.close());

    // Segmented button groups
    this.drawerEl.querySelectorAll('.segmented').forEach((group) => {
      const key = group.dataset.setting;
      group.addEventListener('click', (e) => {
        const btn = e.target.closest('.segmented-btn');
        if (!btn) return;
        const rawVal = btn.dataset.value;
        const val = ['maxSize', 'maxFps'].includes(key) ? Number(rawVal) : rawVal;
        this._update(key, val);
      });
    });

    // Sliders
    const bitrateInput = this.drawerEl.querySelector('#setting-bitrate');
    bitrateInput.addEventListener('input', () => {
      this._update('bitRateMbps', Number(bitrateInput.value));
    });

    const deadzoneInput = this.drawerEl.querySelector('#setting-deadzone');
    deadzoneInput.addEventListener('input', () => {
      this._update('tapDeadzonePx', Number(deadzoneInput.value));
    });

    // Toggles
    const toggleMap = [
      ['#setting-audio', 'audio'],
      ['#setting-turn-screen-off', 'turnScreenOff'],
      ['#setting-stay-awake', 'stayAwake'],
      ['#setting-auto-pattern-guide', 'autoShowPatternGuide'],
      ['#setting-anti-jitter', 'antiJitter'],
      ['#setting-ripple', 'showTouchRipple'],
      ['#setting-autohide', 'autoHideTitlebar'],
      ['#setting-virtual-display', 'newDisplayEnabled'],
    ];
    for (const [selector, key] of toggleMap) {
      const el = this.drawerEl.querySelector(selector);
      el.addEventListener('change', () => this._update(key, el.checked));
    }

    const vSpec = this.drawerEl.querySelector('#setting-virtual-spec');
    vSpec.addEventListener('change', () => {
      const val = vSpec.value.trim() || '1080x2400/420';
      this._update('newDisplay', val);
    });

    // Reset defaults
    this.drawerEl.querySelector('#settings-reset-btn').addEventListener('click', () => {
      this.settings = { ...DEFAULT_SETTINGS };
      saveSettings(this.settings);
      this._syncInputs();
      if (this.isLiveSession) this.pendingReconnect = true;
      this._updateReconnectButton();
      this.onChange?.({ ...this.settings }, { key: 'reset', needsReconnect: this.isLiveSession });
    });

    // Apply & Reconnect button
    this.drawerEl.querySelector('#settings-reconnect-btn').addEventListener('click', () => {
      this.pendingReconnect = false;
      this._updateReconnectButton();
      this.close();
      this.onReconnect?.({ ...this.settings });
    });
  }

  _update(key, value) {
    if (this.settings[key] === value) return;
    this.settings[key] = value;
    saveSettings(this.settings);
    this._syncInputs();
    const needsReconnect = STREAM_KEYS.has(key);
    if (needsReconnect && this.isLiveSession) {
      this.pendingReconnect = true;
      this._updateReconnectButton();
    }
    this.onChange?.({ ...this.settings }, { key, needsReconnect });
  }

  _syncInputs() {
    const s = this.settings;
    this.drawerEl.querySelectorAll('.segmented').forEach((group) => {
      const key = group.dataset.setting;
      const cur = String(s[key]);
      group.querySelectorAll('.segmented-btn').forEach((btn) => {
        btn.classList.toggle('is-selected', btn.dataset.value === cur);
      });
    });

    const bitrateInput = this.drawerEl.querySelector('#setting-bitrate');
    bitrateInput.value = String(s.bitRateMbps);
    this.drawerEl.querySelector('#setting-bitrate-val').textContent = `${s.bitRateMbps} Mbps`;

    const deadzoneInput = this.drawerEl.querySelector('#setting-deadzone');
    deadzoneInput.value = String(s.tapDeadzonePx);
    deadzoneInput.disabled = !s.antiJitter;
    this.drawerEl.querySelector('#setting-deadzone-val').textContent = `${s.tapDeadzonePx} px`;
    this.drawerEl.querySelector('#deadzone-field').style.opacity = s.antiJitter ? '1' : '0.45';

    this.drawerEl.querySelector('#setting-audio').checked = Boolean(s.audio);
    this.drawerEl.querySelector('#setting-turn-screen-off').checked = Boolean(s.turnScreenOff);
    this.drawerEl.querySelector('#setting-stay-awake').checked = Boolean(s.stayAwake);
    this.drawerEl.querySelector('#setting-auto-pattern-guide').checked = Boolean(s.autoShowPatternGuide);
    this.drawerEl.querySelector('#setting-anti-jitter').checked = Boolean(s.antiJitter);
    this.drawerEl.querySelector('#setting-ripple').checked = Boolean(s.showTouchRipple);
    this.drawerEl.querySelector('#setting-autohide').checked = Boolean(s.autoHideTitlebar);
    this.drawerEl.querySelector('#setting-virtual-display').checked = Boolean(s.newDisplayEnabled);

    const vField = this.drawerEl.querySelector('#virtual-display-field');
    vField.hidden = !s.newDisplayEnabled;
    this.drawerEl.querySelector('#setting-virtual-spec').value = s.newDisplay || '1080x2400/420';

    this._updateReconnectButton();
  }

  _updateReconnectButton() {
    const btn = this.drawerEl.querySelector('#settings-reconnect-btn');
    if (btn) {
      btn.hidden = !(this.isLiveSession && this.pendingReconnect);
    }
  }
}
