// Active Mirroring Stage Controller
// Manages the Realistic Dark Titanium Phone Bezel, macOS Hover Titlebar, Spatial Touch Ripples,
// Bottom Gesture Pill, and Side Floating Compact Action Rail.

import { ICONS } from './icons.js';

export class MirrorStage {
  constructor({
    rootEl,
    onAction,
    onToggleMute,
    onSyncClipboardToPhone,
    onScreenshot,
    onOpenSettings,
    onToggleIme,
    onTogglePatternGuide,
    onOpenPatternGuide,
    onSendFile,
    onDisconnect,
    onUserGesture,
  }) {
    this.rootEl = rootEl;
    this.onAction = onAction;
    this.onToggleMute = onToggleMute;
    this.onSyncClipboardToPhone = onSyncClipboardToPhone;
    this.onScreenshot = onScreenshot;
    this.onOpenSettings = onOpenSettings;
    this.onToggleIme = onToggleIme;
    this.onTogglePatternGuide = onTogglePatternGuide;
    this.onOpenPatternGuide = onOpenPatternGuide;
    this.onSendFile = onSendFile;
    this.onDisconnect = onDisconnect;
    this.onUserGesture = onUserGesture;

    this.videoWidth = 1080;
    this.videoHeight = 2400;
    this.autoHideTitlebar = true;
    this.showTouchRipple = true;
    this.imeOpen = false;
    this.screenOffActive = false;
    this.lockedIndicatorWanted = false;
    this.audioMuted = false;
    this.connectionState = 'idle';
    this.deviceName = 'Android 手机';

    this.hideTimer = null;
    this.isHoveringChrome = false;
    this.lastDragRippleTime = 0;

    this._render();
    this._bindEvents();
    this._setupResizeObserver();
  }

  getCanvas() {
    return this.rootEl.querySelector('#mirror-canvas');
  }

  getDropElements() {
    return {
      dropTargetEl: this.rootEl,
      overlayEl: this.rootEl.querySelector('#file-drop-overlay'),
      progressEl: this.rootEl.querySelector('#upload-progress-pill'),
      fileInputEl: this.rootEl.querySelector('#hidden-file-input'),
    };
  }

  getImeContainer() {
    return this.rootEl.querySelector('#ime-bar');
  }

  getPatternGuideContainer() {
    return this.rootEl.querySelector('#pattern-guide-layer');
  }

  setPatternGuideActive(active) {
    const btn = this.rootEl.querySelector('#rail-pattern-btn');
    btn?.classList.toggle('is-active', Boolean(active));
  }

  setLockedIndicator(visible) {
    this.lockedIndicatorWanted = Boolean(visible);
    const pill = this.rootEl.querySelector('#lock-status-pill');
    if (pill) {
      pill.classList.toggle('is-visible', this.lockedIndicatorWanted && this.connectionState === 'connected');
    }
  }

  setPreferences({ autoHideTitlebar, showTouchRipple }) {
    if (typeof autoHideTitlebar === 'boolean') {
      this.autoHideTitlebar = autoHideTitlebar;
      if (!autoHideTitlebar) {
        this.revealTitlebar({ sticky: true });
      } else {
        this._scheduleTitlebarHide();
      }
    }
    if (typeof showTouchRipple === 'boolean') {
      this.showTouchRipple = showTouchRipple;
    }
  }

  setDeviceName(name) {
    this.deviceName = name || 'Android 手机';
    const el = this.rootEl.querySelector('#titlebar-device-name');
    if (el) el.textContent = this.deviceName;
  }

  setImeActive(open) {
    this.imeOpen = Boolean(open);
    const railImeBtn = this.rootEl.querySelector('#rail-ime-btn');
    railImeBtn?.classList.toggle('is-active', this.imeOpen);
    this.updateBezelLayout();
  }

  setScreenOffState(isOff) {
    this.screenOffActive = Boolean(isOff);
    const tbBtn = this.rootEl.querySelector('#tb-screen-off-btn');
    const railBtn = this.rootEl.querySelector('#rail-screen-btn');
    const pill = this.rootEl.querySelector('#screen-off-pill');

    if (tbBtn) {
      tbBtn.classList.toggle('is-active', this.screenOffActive);
      tbBtn.innerHTML = this.screenOffActive ? ICONS.screenOff : ICONS.screenOn;
      tbBtn.dataset.tooltip = this.screenOffActive ? '点亮手机屏幕' : '关闭手机物理屏幕';
    }
    if (railBtn) {
      railBtn.classList.toggle('is-active', this.screenOffActive);
      railBtn.innerHTML = this.screenOffActive ? ICONS.screenOff : ICONS.screenOn;
      railBtn.dataset.tooltip = this.screenOffActive ? '点亮手机屏幕' : '息屏运行';
    }
    if (pill) {
      pill.classList.toggle('is-visible', this.screenOffActive && this.connectionState === 'connected');
    }
  }

  setAudioState(muted, audioDisabled = false) {
    this.audioMuted = Boolean(muted);
    const btn = this.rootEl.querySelector('#tb-mute-btn');
    if (!btn) return;
    btn.disabled = audioDisabled;
    btn.classList.toggle('is-active', !this.audioMuted && !audioDisabled);
    btn.innerHTML = this.audioMuted || audioDisabled ? ICONS.volumeMute : ICONS.volumeOn;
    btn.dataset.tooltip = audioDisabled
      ? '音频已关闭'
      : (this.audioMuted ? '取消静音' : '静音');
  }

  updateConnectionState({ state, message, mode }) {
    this.connectionState = state;
    const dot = this.rootEl.querySelector('#titlebar-status-dot');
    const overlay = this.rootEl.querySelector('#stage-status-overlay');
    const titleEl = this.rootEl.querySelector('#stage-status-title');
    const detailEl = this.rootEl.querySelector('#stage-status-detail');
    const spinner = this.rootEl.querySelector('#stage-spinner');

    if (state === 'connected') {
      dot.className = 'status-dot is-connected';
      overlay.hidden = true;
      this.setScreenOffState(this.screenOffActive);
      this.setLockedIndicator(this.lockedIndicatorWanted);
      this._scheduleTitlebarHide();
      return;
    }

    this.rootEl.querySelector('#lock-status-pill')?.classList.remove('is-visible');
    this.revealTitlebar({ sticky: true });
    if (state === 'connecting' || state === 'reconnecting') {
      dot.className = 'status-dot is-connecting';
      overlay.hidden = false;
      spinner.hidden = false;
      titleEl.textContent = state === 'reconnecting'
        ? '正在重新连接手机…'
        : (mode === 'demo' ? '正在启动空间演示手机…' : '正在连接手机镜像…');
      detailEl.textContent = message || '正在建立低延迟视频与触控通道';
    } else if (state === 'error') {
      dot.className = 'status-dot is-error';
      overlay.hidden = false;
      spinner.hidden = true;
      titleEl.textContent = '镜像连接中断';
      detailEl.textContent = message || '请检查手机 Wi-Fi 连接或无线调试状态';
    } else if (state === 'disconnected' || state === 'idle') {
      dot.className = 'status-dot';
      overlay.hidden = true;
    }
  }

  updateResolution({ width, height, deviceName }) {
    if (width > 0 && height > 0) {
      this.videoWidth = width;
      this.videoHeight = height;
    }
    if (deviceName) {
      this.setDeviceName(deviceName);
    }
    this.updateBezelLayout();
  }

  updateStats(stats = {}) {
    const el = this.rootEl.querySelector('#titlebar-telemetry');
    if (!el) return;

    const parts = [];
    const fps = Math.round(stats.renderFps || stats.fps || 0);
    parts.push(`${fps} FPS`);

    if (typeof stats.latencyMs === 'number' && Number.isFinite(stats.latencyMs)) {
      parts.push(`${Math.max(1, Math.round(stats.latencyMs))}ms`);
    }

    if (typeof stats.battery === 'number' && Number.isFinite(stats.battery)) {
      parts.push(`${Math.round(stats.battery)}%电量${stats.charging ? '⚡' : ''}`);
    } else if (stats.decoderMode === 'demo') {
      parts.push('演示模式');
    }

    el.textContent = parts.join(' · ');

    if (typeof stats.screenPower === 'boolean') {
      this.setScreenOffState(!stats.screenPower);
    }

    if (stats.audioState === 'disabled') {
      this.setAudioState(true, true);
    } else if (stats.audioState === 'muted') {
      this.setAudioState(true, false);
    } else if (stats.audioState === 'active') {
      this.setAudioState(false, false);
    }
  }

  showRipple(detail) {
    if (!this.showTouchRipple || !detail) return;
    const now = performance.now();
    if (detail.type === 'drag') {
      if (now - this.lastDragRippleTime < 65) return;
      this.lastDragRippleTime = now;
    }

    const screenEl = this.rootEl.querySelector('#phone-screen');
    const layerEl = this.rootEl.querySelector('#touch-ripple-layer');
    if (!screenEl || !layerEl) return;

    const rect = screenEl.getBoundingClientRect();
    let localX;
    let localY;
    if (typeof detail.clientX === 'number' && typeof detail.clientY === 'number') {
      localX = detail.clientX - rect.left;
      localY = detail.clientY - rect.top;
    } else if (typeof detail.x === 'number' && typeof detail.y === 'number') {
      localX = (detail.x / Math.max(1, this.videoWidth)) * rect.width;
      localY = (detail.y / Math.max(1, this.videoHeight)) * rect.height;
    } else {
      return;
    }

    const ring = document.createElement('span');
    ring.className = `touch-ripple ${detail.type ? `is-${detail.type}` : ''}`;
    ring.style.left = `${localX}px`;
    ring.style.top = `${localY}px`;
    layerEl.appendChild(ring);

    const ttl = detail.type === 'drag' ? 320 : 500;
    setTimeout(() => ring.remove(), ttl);
  }

  revealTitlebar({ sticky = false } = {}) {
    const tb = this.rootEl.querySelector('#mirror-titlebar');
    tb?.classList.remove('is-hidden');
    if (this.hideTimer) {
      clearTimeout(this.hideTimer);
      this.hideTimer = null;
    }
    if (!sticky) {
      this._scheduleTitlebarHide();
    }
  }

  updateBezelLayout() {
    const bezel = this.rootEl.querySelector('#phone-bezel');
    if (!bezel) return;

    const vw = this.rootEl.clientWidth || window.innerWidth;
    const vh = this.rootEl.clientHeight || window.innerHeight;
    const isNarrowViewport = vw <= 560;
    const isLandscape = this.videoWidth > this.videoHeight;

    const bezelPad = isLandscape ? 18 : 20;
    const railReserve = isNarrowViewport ? 0 : 78;
    const dockReserve = 46;
    const imeReserve = this.imeOpen ? 104 : 0;
    const padX = isNarrowViewport ? 16 : 44;
    const padY = isNarrowViewport ? 14 : 26;

    const availW = Math.max(220, vw - padX - railReserve);
    const availH = Math.max(260, vh - padY - dockReserve - imeReserve);

    const aspect = this.videoWidth / Math.max(1, this.videoHeight);
    let screenW = availW - bezelPad;
    let screenH = screenW / aspect;

    if (screenH > availH - bezelPad) {
      screenH = availH - bezelPad;
      screenW = screenH * aspect;
    }

    const totalW = Math.round(screenW + bezelPad);
    const totalH = Math.round(screenH + bezelPad);

    bezel.style.width = `${totalW}px`;
    bezel.style.height = `${totalH}px`;
    bezel.classList.toggle('is-landscape', isLandscape);
    bezel.classList.toggle('is-narrow', totalW < 410);
  }

  _scheduleTitlebarHide() {
    if (this.hideTimer) {
      clearTimeout(this.hideTimer);
      this.hideTimer = null;
    }
    if (!this.autoHideTitlebar || this.isHoveringChrome || this.connectionState !== 'connected') {
      return;
    }
    this.hideTimer = setTimeout(() => {
      if (!this.isHoveringChrome && this.connectionState === 'connected' && this.autoHideTitlebar) {
        this.rootEl.querySelector('#mirror-titlebar')?.classList.add('is-hidden');
      }
    }, 2500);
  }

  _setupResizeObserver() {
    if (typeof ResizeObserver !== 'undefined') {
      this._ro = new ResizeObserver(() => this.updateBezelLayout());
      this._ro.observe(this.rootEl);
    } else {
      window.addEventListener('resize', () => this.updateBezelLayout());
    }
    // Collapse rail automatically on narrow PICO portrait floating windows so phone screen gets full width
    if (window.innerWidth <= 560) {
      this.rootEl.querySelector('#action-rail')?.classList.add('is-collapsed');
    }
    requestAnimationFrame(() => this.updateBezelLayout());
  }

  _render() {
    this.rootEl.innerHTML = `
      <div class="mirror-workspace">
        <div class="mirror-center-row">
          <!-- Realistic Dark Titanium Phone Frame -->
          <div class="phone-frame-wrapper">
            <div class="phone-bezel" id="phone-bezel">
              <!-- Clickable Titanium Side Hardware Buttons -->
              <button type="button" class="hw-btn hw-btn-vol-up" data-action="volume_up" title="音量增大" aria-label="音量增大"></button>
              <button type="button" class="hw-btn hw-btn-vol-down" data-action="volume_down" title="音量减小" aria-label="音量减小"></button>
              <button type="button" class="hw-btn hw-btn-power" data-action="power" title="电源 / 锁屏键" aria-label="电源键"></button>

              <div class="phone-screen" id="phone-screen">
                <!-- Live Mirrored Display Canvas -->
                <canvas id="mirror-canvas" tabindex="0" aria-label="手机实时镜像画面"></canvas>

                <!-- Spatial Touch Ripple Feedback Layer -->
                <div class="touch-ripple-layer" id="touch-ripple-layer" aria-hidden="true"></div>

                <!-- Android 16 Lock-Screen 3x3 Pattern Unlock Visual Guide Overlay -->
                <div class="pattern-guide-layer" id="pattern-guide-layer" hidden></div>

                <!-- Top Hover/Tap Reveal Strip -->
                <div class="titlebar-reveal-zone" id="titlebar-reveal-zone"></div>

                <!-- macOS iPhone-Mirroring Floating Hover Titlebar -->
                <header class="mirror-titlebar" id="mirror-titlebar">
                  <div class="titlebar-left">
                    <span class="status-dot is-connecting" id="titlebar-status-dot"></span>
                    <div class="titlebar-identity">
                      <span class="titlebar-device-name" id="titlebar-device-name">Android 手机</span>
                      <span class="titlebar-telemetry tabular-nums" id="titlebar-telemetry">等待画面…</span>
                    </div>
                  </div>
                  <div class="titlebar-actions">
                    <button type="button" class="icon-btn" id="tb-screen-off-btn" aria-label="息屏操作开关" data-tooltip="关闭手机物理屏幕">
                      ${ICONS.screenOn}
                    </button>
                    <button type="button" class="icon-btn" id="tb-mute-btn" aria-label="静音开关" data-tooltip="静音">
                      ${ICONS.volumeOn}
                    </button>
                    <button type="button" class="icon-btn hide-on-narrow" id="tb-clipboard-btn" aria-label="发送剪贴板到手机" data-tooltip="发送本机剪贴板到手机">
                      ${ICONS.clipboard}
                    </button>
                    <button type="button" class="icon-btn hide-on-narrow" id="tb-rotate-btn" aria-label="旋转屏幕" data-tooltip="旋转屏幕">
                      ${ICONS.rotate}
                    </button>
                    <button type="button" class="icon-btn hide-on-narrow" id="tb-screenshot-btn" aria-label="截屏保存" data-tooltip="截屏保存">
                      ${ICONS.camera}
                    </button>
                    <button type="button" class="icon-btn" id="tb-settings-btn" aria-label="镜像设置" data-tooltip="设置面板">
                      ${ICONS.settings}
                    </button>
                    <button type="button" class="icon-btn hide-on-narrow" id="tb-fullscreen-btn" aria-label="全屏显示" data-tooltip="全屏">
                      ${ICONS.fullscreen}
                    </button>
                    <button type="button" class="icon-btn is-danger" id="tb-disconnect-btn" aria-label="断开镜像" data-tooltip="断开连接">
                      ${ICONS.power}
                    </button>
                  </div>
                </header>

                <!-- Screen-Off Clickable Floating Indicator -->
                <button type="button" class="screen-off-pill" id="screen-off-pill" title="点击点亮手机屏幕">
                  <span>手机已息屏 · 点此亮屏</span>
                </button>

                <!-- Live Lock-Screen Clickable Indicator -->
                <button type="button" class="lock-status-pill" id="lock-status-pill" title="展开九宫格解锁辅助点阵">
                  ${ICONS.lock}
                  <span>手机已锁屏 · 点此展开九宫格解锁</span>
                </button>

                <!-- Connecting / Reconnecting / Error Glass Overlay -->
                <div class="stage-status-overlay" id="stage-status-overlay" hidden>
                  <div class="stage-spinner" id="stage-spinner"></div>
                  <h3 class="stage-status-title" id="stage-status-title">正在连接手机镜像…</h3>
                  <p class="stage-status-detail" id="stage-status-detail">正在建立低延迟传输通道</p>
                  <button type="button" class="btn btn-secondary btn-sm" id="stage-cancel-btn">返回连接中心</button>
                </div>
              </div>

              <!-- Drag & Drop File Overlay -->
              <div class="file-drop-overlay" id="file-drop-overlay"></div>

              <!-- File Upload Progress Pill -->
              <div class="upload-progress-pill" id="upload-progress-pill" hidden></div>
            </div>

            <!-- Bottom Gesture & Navigation Pill (Mounted Below Bezel — Never Obstructs Screen Swipes!) -->
            <nav class="gesture-dock" id="gesture-dock" aria-label="底部导航手势栏">
              <div class="gesture-flank">
                <button type="button" class="gesture-btn" data-action="back" aria-label="返回" data-tooltip="返回">
                  ${ICONS.back}
                </button>
                <button type="button" class="gesture-btn" data-action="expand_notifications" aria-label="展开通知栏" data-tooltip="通知栏">
                  ${ICONS.bell}
                </button>
              </div>
              <button type="button" class="gesture-home-pill" id="gesture-home-btn" aria-label="回到主页" title="点击返回主页 · 悬停展开导航"></button>
              <div class="gesture-flank">
                <button type="button" class="gesture-btn" data-action="recents" aria-label="多任务" data-tooltip="最近任务">
                  ${ICONS.recents}
                </button>
              </div>
            </nav>
          </div>

          <!-- Side Floating Compact Action Rail -->
          <div class="action-rail-wrap">
            <aside class="action-rail" id="action-rail" aria-label="侧边快捷操控栏">
              <button type="button" class="icon-btn rail-btn" id="rail-collapse-btn" aria-label="折叠或展开快捷操控栏" data-tooltip="折叠/展开工具栏">
                ${ICONS.panelToggle}
              </button>
              <div class="rail-items">
                <div class="rail-divider"></div>
                <button type="button" class="icon-btn rail-btn" data-action="back" aria-label="返回" data-tooltip="返回 (Esc)">
                  ${ICONS.back}
                </button>
                <button type="button" class="icon-btn rail-btn" data-action="home" aria-label="主页" data-tooltip="回到主页">
                  ${ICONS.home}
                </button>
                <button type="button" class="icon-btn rail-btn" data-action="recents" aria-label="多任务" data-tooltip="最近任务">
                  ${ICONS.recents}
                </button>
                <div class="rail-divider"></div>
                <button type="button" class="icon-btn rail-btn" data-action="volume_up" aria-label="音量加" data-tooltip="音量 +">
                  ${ICONS.volumeUp}
                </button>
                <button type="button" class="icon-btn rail-btn" data-action="volume_down" aria-label="音量减" data-tooltip="音量 -">
                  ${ICONS.volumeDown}
                </button>
                <button type="button" class="icon-btn rail-btn" id="rail-screen-btn" aria-label="息屏或亮屏" data-tooltip="息屏运行">
                  ${ICONS.screenOn}
                </button>
                <button type="button" class="icon-btn rail-btn" id="rail-pattern-btn" aria-label="九宫格解锁辅助" data-tooltip="九宫格解锁辅助">
                  ${ICONS.patternGuide}
                </button>
                <div class="rail-divider"></div>
                <button type="button" class="icon-btn rail-btn" id="rail-ime-btn" aria-label="中文输入栏" data-tooltip="中文输入 (Ctrl+Shift+Space)">
                  ${ICONS.keyboard}
                </button>
                <button type="button" class="icon-btn rail-btn" id="rail-file-btn" aria-label="发送文件到手机" data-tooltip="传文件到手机">
                  ${ICONS.upload}
                </button>
                <button type="button" class="icon-btn rail-btn" id="rail-clip-btn" aria-label="同步剪贴板到手机" data-tooltip="发送剪贴板">
                  ${ICONS.clipboard}
                </button>
                <button type="button" class="icon-btn rail-btn" id="rail-rotate-btn" data-action="rotate" aria-label="旋转屏幕" data-tooltip="旋转屏幕">
                  ${ICONS.rotate}
                </button>
                <button type="button" class="icon-btn rail-btn" id="rail-shot-btn" aria-label="截屏保存" data-tooltip="截屏保存">
                  ${ICONS.camera}
                </button>
                <button type="button" class="icon-btn rail-btn" id="rail-settings-btn" aria-label="打开设置" data-tooltip="设置">
                  ${ICONS.settings}
                </button>
              </div>
            </aside>
          </div>
        </div>

        <!-- Floating Chinese IME Input Bar -->
        <div class="ime-bar" id="ime-bar" hidden></div>

        <!-- Hidden file input for "传文件" button -->
        <input type="file" id="hidden-file-input" multiple hidden />
      </div>
    `;
  }

  _bindEvents() {
    const canvas = this.getCanvas();
    const titlebar = this.rootEl.querySelector('#mirror-titlebar');
    const revealZone = this.rootEl.querySelector('#titlebar-reveal-zone');

    // Unlock audio on any pointer/click inside mirroring stage
    this.rootEl.addEventListener('pointerdown', () => {
      this.onUserGesture?.();
    }, { passive: true });

    // macOS Hover Titlebar reveal/auto-hide logic
    const enterChrome = () => {
      this.isHoveringChrome = true;
      this.revealTitlebar({ sticky: true });
    };
    const leaveChrome = () => {
      this.isHoveringChrome = false;
      this._scheduleTitlebarHide();
    };

    const screenEl = this.rootEl.querySelector('#phone-screen');
    // Reveal titlebar only on passive hover near top edge (never steals top-screen clicks or swipe-downs!)
    screenEl.addEventListener('pointermove', (e) => {
      if (e.buttons !== 0 || e.pointerType === 'touch') return;
      const rect = screenEl.getBoundingClientRect();
      if (e.clientY - rect.top <= 20) {
        this.revealTitlebar({ sticky: false });
      }
    });
    titlebar.addEventListener('pointerenter', enterChrome);
    titlebar.addEventListener('pointerleave', leaveChrome);

    // Interacting with canvas starts/resets the 2.5s auto-hide timer
    canvas.addEventListener('pointerdown', () => {
      this.isHoveringChrome = false;
      this._scheduleTitlebarHide();
      // Collapse gesture dock when user taps main screen
      this.rootEl.querySelector('#gesture-dock')?.classList.remove('is-expanded');
    });

    // Generic [data-action] buttons (hardware side buttons, gesture dock, rail)
    this.rootEl.addEventListener('click', (e) => {
      const btn = e.target.closest('[data-action]');
      if (!btn) return;
      const action = btn.dataset.action;
      if (action) {
        this.onAction?.(action);
      }
    });

    // Bottom gesture home bar: click = Home, also smoothly reveals flanking controls on touch/VR tap
    const gestureDock = this.rootEl.querySelector('#gesture-dock');
    this.rootEl.querySelector('#gesture-home-btn').addEventListener('click', () => {
      this.onAction?.('home');
      gestureDock.classList.add('is-expanded');
    });

    // Screen-off toggle (both titlebar & rail)
    const toggleScreenPower = () => {
      const nextOff = !this.screenOffActive;
      this.setScreenOffState(nextOff);
      this.onAction?.(nextOff ? 'screen_off' : 'screen_on');
    };
    this.rootEl.querySelector('#tb-screen-off-btn').addEventListener('click', toggleScreenPower);
    this.rootEl.querySelector('#rail-screen-btn').addEventListener('click', toggleScreenPower);
    this.rootEl.querySelector('#screen-off-pill').addEventListener('click', () => {
      if (this.screenOffActive) {
        this.setScreenOffState(false);
        this.onAction?.('screen_on');
      }
    });

    // Audio mute toggle
    this.rootEl.querySelector('#tb-mute-btn').addEventListener('click', () => {
      this.onToggleMute?.();
    });

    // Clipboard sync (PICO -> Phone)
    this.rootEl.querySelector('#tb-clipboard-btn').addEventListener('click', () => {
      this.onSyncClipboardToPhone?.();
    });
    this.rootEl.querySelector('#rail-clip-btn').addEventListener('click', () => {
      this.onSyncClipboardToPhone?.();
    });

    // Rotate
    this.rootEl.querySelector('#tb-rotate-btn').addEventListener('click', () => {
      this.onAction?.('rotate');
    });

    // Screenshot
    this.rootEl.querySelector('#tb-screenshot-btn').addEventListener('click', () => {
      this.onScreenshot?.();
    });
    this.rootEl.querySelector('#rail-shot-btn').addEventListener('click', () => {
      this.onScreenshot?.();
    });

    // Settings
    this.rootEl.querySelector('#tb-settings-btn').addEventListener('click', () => {
      this.onOpenSettings?.();
    });
    this.rootEl.querySelector('#rail-settings-btn').addEventListener('click', () => {
      this.onOpenSettings?.();
    });

    // Fullscreen toggle
    const fsBtn = this.rootEl.querySelector('#tb-fullscreen-btn');
    const syncFsIcon = () => {
      const isFs = Boolean(document.fullscreenElement);
      fsBtn.innerHTML = isFs ? ICONS.exitFullscreen : ICONS.fullscreen;
      fsBtn.dataset.tooltip = isFs ? '退出全屏' : '全屏';
    };
    fsBtn.addEventListener('click', async () => {
      try {
        if (!document.fullscreenElement) {
          await document.documentElement.requestFullscreen();
        } else {
          await document.exitFullscreen();
        }
      } catch {
        // Ignore if PICO browser restricts fullscreen API
      }
      syncFsIcon();
    });
    document.addEventListener('fullscreenchange', syncFsIcon);

    // Disconnect / Cancel
    this.rootEl.querySelector('#tb-disconnect-btn').addEventListener('click', () => {
      this.onDisconnect?.();
    });
    this.rootEl.querySelector('#stage-cancel-btn').addEventListener('click', () => {
      this.onDisconnect?.();
    });

    // Rail collapse toggle
    const rail = this.rootEl.querySelector('#action-rail');
    this.rootEl.querySelector('#rail-collapse-btn').addEventListener('click', () => {
      rail.classList.toggle('is-collapsed');
      rail.classList.toggle('is-pinned', !rail.classList.contains('is-collapsed'));
    });

    // Rail Chinese IME, Pattern Guide & File Transfer
    this.rootEl.querySelector('#rail-ime-btn').addEventListener('click', () => {
      this.onToggleIme?.();
    });
    this.rootEl.querySelector('#rail-pattern-btn').addEventListener('click', () => {
      this.onTogglePatternGuide?.();
    });
    this.rootEl.querySelector('#lock-status-pill').addEventListener('click', () => {
      this.onOpenPatternGuide?.();
    });
    this.rootEl.querySelector('#rail-file-btn').addEventListener('click', () => {
      this.onSendFile?.();
    });
  }
}
