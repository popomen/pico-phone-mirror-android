// PicoPhone Mirror — Spatial UI Application Entry Point
// Connects the Apple iPhone-Mirroring-inspired PICO Spatial UI to PicoMirrorEngine & REST API.

import { PicoMirrorEngine } from '/js/engine/index.js';
import { ToastManager } from './toast.js';
import {
  loadSettings,
  buildSessionConfig,
  SettingsPanel,
} from './settings-panel.js';
import { PairingWizard } from './pairing-wizard.js';
import { ImeBar } from './ime-bar.js';
import { FileDropController } from './file-drop.js';
import { ConnectionHub } from './hub.js';
import { MirrorStage } from './mirror-stage.js';
import { PatternGuideOverlay } from './pattern-guide.js';

async function copyTextSafe(text) {
  if (!text) return false;
  try {
    if (navigator.clipboard?.writeText) {
      await navigator.clipboard.writeText(text);
      return true;
    }
  } catch {
    // Fallback below
  }
  try {
    const ta = document.createElement('textarea');
    ta.value = text;
    ta.style.position = 'fixed';
    ta.style.opacity = '0';
    ta.style.pointerEvents = 'none';
    document.body.appendChild(ta);
    ta.focus();
    ta.select();
    const ok = document.execCommand('copy');
    ta.remove();
    return ok;
  } catch {
    return false;
  }
}

function registerServiceWorker() {
  if ('serviceWorker' in navigator) {
    navigator.serviceWorker.register('/sw.js').catch(() => {});
  }
}

function bootstrap() {
  registerServiceWorker();

  const hubViewEl = document.getElementById('hub-view');
  const mirrorViewEl = document.getElementById('mirror-view');
  const toastContainerEl = document.getElementById('toast-container');
  const wizardBackdropEl = document.getElementById('wizard-backdrop');
  const drawerBackdropEl = document.getElementById('drawer-backdrop');
  const settingsDrawerEl = document.getElementById('settings-drawer');

  let settings = loadSettings();
  let activeView = 'hub'; // 'hub' | 'mirror'
  let activeTarget = null; // { mode: 'live'|'demo', serial?: string, deviceName?: string }
  let audioMuted = false;
  let deviceLocked = false;

  const toast = new ToastManager(toastContainerEl);

  // Initialize Mirror Stage first so we can grab its <canvas> for PicoMirrorEngine
  const stage = new MirrorStage({
    rootEl: mirrorViewEl,
    onAction(actionName) {
      engine.resumeAudio();
      engine.sendAction(actionName);
    },
    onToggleMute() {
      engine.resumeAudio();
      audioMuted = !audioMuted;
      engine.setAudioMuted(audioMuted);
      stage.setAudioState(audioMuted, !settings.audio);
      toast.info(audioMuted ? '已静音手机音频' : '已恢复手机音频');
    },
    async onSyncClipboardToPhone() {
      try {
        if (!navigator.clipboard?.readText) {
          throw new Error('unsupported');
        }
        const text = await navigator.clipboard.readText();
        if (!text) {
          toast.info('本机剪贴板为空');
          return;
        }
        engine.syncClipboard(text, false);
        toast.success('已发送本机剪贴板到手机', {
          subtext: text.length > 36 ? `${text.slice(0, 36)}…` : text,
        });
      } catch {
        toast.info('请使用下方中文输入栏粘贴并发送到手机');
        imeBar.open();
      }
    },
    async onScreenshot() {
      try {
        const blob = await engine.captureScreenshot();
        if (!blob) {
          toast.warn('当前画面尚未就绪，暂无法截屏');
          return;
        }
        const url = URL.createObjectURL(blob);
        const ts = new Date().toISOString().replace(/[:.]/g, '-').slice(0, 19);
        const a = document.createElement('a');
        a.href = url;
        a.download = `picophone-${ts}.png`;
        document.body.appendChild(a);
        a.click();
        a.remove();
        setTimeout(() => URL.revokeObjectURL(url), 4000);
        toast.success('截屏已保存为 PNG 图片');
      } catch (err) {
        toast.error(err?.message || '截屏保存失败');
      }
    },
    onOpenSettings() {
      settingsPanel.open();
    },
    onToggleIme() {
      imeBar.toggle();
    },
    onTogglePatternGuide() {
      patternGuide.toggle();
    },
    onOpenPatternGuide() {
      patternGuide.show();
    },
    onSendFile() {
      fileDrop.openFilePicker();
    },
    onDisconnect() {
      stopMirroring();
    },
    onUserGesture() {
      engine.resumeAudio();
    },
  });

  // Instantiate PicoMirrorEngine strictly conforming to CONTRACT.md Section 5
  const engine = new PicoMirrorEngine(stage.getCanvas(), {
    antiJitter: settings.antiJitter,
    tapDeadzonePx: settings.tapDeadzonePx,
    pinchModifier: 'Control',
    audioMuted,
  });

  // Apply initial UI preferences to stage
  stage.setPreferences({
    autoHideTitlebar: settings.autoHideTitlebar,
    showTouchRipple: settings.showTouchRipple,
  });
  stage.setAudioState(audioMuted, !settings.audio);

  // Coordinate keyboard forwarding capture across all modals & IME bar
  function syncKeyboardCapture() {
    const shouldCapture =
      activeView === 'mirror' &&
      !settingsPanel.isOpen &&
      !pairingWizard.isOpen &&
      !imeBar.isOpen;
    engine.setKeyboardCapture(shouldCapture);
  }

  // Floating Chinese IME Input Bar
  const imeBar = new ImeBar({
    el: stage.getImeContainer(),
    engine,
    toast,
    onStateChange(isOpen) {
      stage.setImeActive(isOpen);
      syncKeyboardCapture();
    },
  });

  // Android 16 Lock-Screen 3x3 Pattern Unlock Visual Guide Overlay
  const patternGuide = new PatternGuideOverlay({
    containerEl: stage.getPatternGuideContainer(),
    canvasEl: stage.getCanvas(),
    onSwipeUp() {
      engine.resumeAudio();
      engine.sendAction('unlock_bouncer');
    },
    onUnlocked() {
      deviceLocked = false;
      stage.setLockedIndicator(false);
      toast.success('手机已解锁');
    },
    onVisibilityChange(visible) {
      stage.setPatternGuideActive(visible);
      stage.setLockedIndicator(deviceLocked && !visible);
      // Bypass VR tap-deadzone while drawing an unlock pattern for silky-smooth drags
      if (visible) {
        engine.setAntiJitter(false, 0);
      } else {
        engine.setAntiJitter(settings.antiJitter, settings.tapDeadzonePx);
      }
    },
  });

  // Drag & Drop File Transfer
  const dropEls = stage.getDropElements();
  const fileDrop = new FileDropController({
    ...dropEls,
    getSessionInfo: () => ({
      mode: activeTarget?.mode || 'idle',
      serial: activeTarget?.serial || '',
    }),
    toast,
  });

  // Settings Slide-Over Drawer
  const settingsPanel = new SettingsPanel({
    backdropEl: drawerBackdropEl,
    drawerEl: settingsDrawerEl,
    settings,
    onChange(nextSettings, { key, needsReconnect }) {
      settings = nextSettings;
      engine.setAntiJitter(settings.antiJitter, settings.tapDeadzonePx);
      stage.setPreferences({
        autoHideTitlebar: settings.autoHideTitlebar,
        showTouchRipple: settings.showTouchRipple,
      });

      if (key === 'turnScreenOff' && activeView === 'mirror') {
        stage.setScreenOffState(settings.turnScreenOff);
        engine.sendAction(settings.turnScreenOff ? 'screen_off' : 'screen_on');
      } else if (key === 'reset') {
        toast.info('已恢复默认画质与空间设置');
      } else if (needsReconnect && activeView === 'mirror' && activeTarget?.mode === 'live') {
        toast.info('画质参数已保存，点击底部「立即重连生效」即可应用');
      }
    },
    onReconnect(nextSettings) {
      settings = nextSettings;
      if (activeTarget) {
        startMirroring(activeTarget);
      }
    },
    onOpenChange() {
      syncKeyboardCapture();
    },
  });

  // Android 11+ Wireless Debugging Pairing Wizard
  const pairingWizard = new PairingWizard({
    backdropEl: wizardBackdropEl,
    toast,
    onConnected(result) {
      hub.refreshAll({ silent: true });
      const serial = result?.serial || result?.device?.serial;
      if (serial) {
        startMirroring({
          mode: 'live',
          serial,
          deviceName: result?.device?.model || serial,
        });
      }
    },
    onOpenChange() {
      syncKeyboardCapture();
    },
  });

  // Idle / Connection Hub
  const hub = new ConnectionHub({
    rootEl: hubViewEl,
    toast,
    onStartMirror(target) {
      startMirroring(target);
    },
    onOpenWizard(prefill) {
      pairingWizard.open(prefill);
    },
    onOpenSettings() {
      settingsPanel.open();
    },
    onMdnsUpdate(services) {
      pairingWizard.updateMdnsServices(services);
    },
  });

  // Switch cleanly between Hub and Mirror views
  function setView(view) {
    activeView = view;
    hubViewEl.classList.toggle('is-active', view === 'hub');
    mirrorViewEl.classList.toggle('is-active', view === 'mirror');
    hub.setActive(view === 'hub');
    settingsPanel.setLiveSession(view === 'mirror' && activeTarget?.mode === 'live');
    if (view === 'mirror') {
      requestAnimationFrame(() => stage.updateBezelLayout());
    } else {
      imeBar.close();
    }
    syncKeyboardCapture();
  }

  function startMirroring(target) {
    activeTarget = target;
    deviceLocked = false;
    patternGuide.resetLockState();
    stage.setLockedIndicator(false);
    const isDemo = target.mode === 'demo';
    stage.setDeviceName(target.deviceName || (isDemo ? '演示手机 · Android 16' : target.serial));
    stage.setScreenOffState(!isDemo && Boolean(settings.turnScreenOff));
    stage.setAudioState(audioMuted, !settings.audio);
    stage.updateConnectionState({
      state: 'connecting',
      mode: target.mode,
      message: isDemo ? '正在初始化 60 FPS 空间交互手机…' : `正在连接 ${target.serial || ''}…`,
    });

    setView('mirror');
    engine.resumeAudio();

    const config = buildSessionConfig(settings, target);
    engine.connect(config);
  }

  function stopMirroring() {
    imeBar.close();
    deviceLocked = false;
    patternGuide.resetLockState();
    stage.setLockedIndicator(false);
    engine.disconnect();
    activeTarget = null;
    stage.updateConnectionState({ state: 'idle' });
    setView('hub');
    toast.info('已断开镜像连接');
  }

  // ---------- Bind PicoMirrorEngine CustomEvents (CONTRACT.md Section 5) ----------
  engine.addEventListener('statechange', (e) => {
    const detail = e.detail || {};
    stage.updateConnectionState(detail);
    if (detail.state === 'connected') {
      const stateSnapshot = engine.getState?.();
      if (stateSnapshot?.deviceName) {
        stage.setDeviceName(stateSnapshot.deviceName);
      }
      syncKeyboardCapture();
    }
  });

  engine.addEventListener('resolution', (e) => {
    const detail = e.detail || {};
    stage.updateResolution(detail);
  });

  engine.addEventListener('stats', (e) => {
    const detail = e.detail || {};
    stage.updateStats(detail);
    if (detail.patternBounds) {
      patternGuide.applyAutoBounds(detail.patternBounds);
    }
    if (typeof detail.locked === 'boolean') {
      deviceLocked = detail.locked;
      patternGuide.setLockedState(detail.locked, settings.autoShowPatternGuide);
      stage.setLockedIndicator(deviceLocked && !patternGuide.isVisible());
    }
    if (typeof detail.bouncerOpen === 'boolean' || detail.pocketMode) {
      patternGuide.setBouncerState(Boolean(detail.bouncerOpen), Boolean(detail.pocketMode));
    }
  });

  engine.addEventListener('touchripple', (e) => {
    stage.showRipple(e.detail);
  });

  engine.addEventListener('clipboard', async (e) => {
    const text = e.detail?.text;
    if (!text) return;
    const copied = await copyTextSafe(text);
    const preview = text.length > 42 ? `${text.slice(0, 42)}…` : text;
    toast.info(copied ? '已同步手机剪贴板' : '收到手机剪贴板内容', {
      subtext: preview,
      duration: 4600,
      action: {
        label: '复制',
        onClick: async () => {
          const ok = await copyTextSafe(text);
          if (ok) toast.success('已复制到本机剪贴板', { duration: 2000 });
        },
      },
    });
  });

  engine.addEventListener('error', (e) => {
    const { message, fatal } = e.detail || {};
    toast.error(message || '镜像会话发生异常');
    if (fatal) {
      stage.updateConnectionState({ state: 'error', message });
    }
  });

  // ---------- Global Keyboard Shortcuts ----------
  window.addEventListener('keydown', (e) => {
    // Ctrl+Shift+Space -> Toggle Floating Chinese IME Input Bar
    if (e.ctrlKey && e.shiftKey && e.code === 'Space' && activeView === 'mirror') {
      e.preventDefault();
      imeBar.toggle();
      return;
    }

    // Escape closes open drawers/modals first
    if (e.key === 'Escape') {
      if (settingsPanel.isOpen) {
        e.preventDefault();
        settingsPanel.close();
      } else if (pairingWizard.isOpen) {
        e.preventDefault();
        pairingWizard.close();
      } else if (imeBar.isOpen) {
        e.preventDefault();
        imeBar.close();
      }
    }
  });

  // Start in Hub view, or jump straight into Demo Mode when opened with ?mode=demo
  const initialMode = new URLSearchParams(window.location.search).get('mode');
  if (initialMode === 'demo') {
    startMirroring({
      mode: 'demo',
      deviceName: '演示手机 · Android 16',
    });
  } else {
    setView('hub');
  }
}

if (document.readyState === 'loading') {
  document.addEventListener('DOMContentLoaded', bootstrap);
} else {
  bootstrap();
}
