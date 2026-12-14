// Android 16 Lock-Screen 3x3 Pattern Unlock Visual Guide Overlay
// Mounts above #mirror-canvas with pointer-events: none on the grid & trace SVG
// so every real touch/drag passes straight through to the phone while providing
// ephemeral visual feedback over FLAG_SECURE blacked-out lock bouncers.

export const PATTERN_GUIDE_STORAGE_KEY = 'picophone_pattern_guide_v2';

export const DEFAULT_PATTERN_GUIDE_CALIBRATION = Object.freeze({
  yPct: 55.6,
  sizePct: 80,
});

const Y_MIN = 40;
const Y_MAX = 84;
const Y_STEP = 2;
const SIZE_MIN = 46;
const SIZE_MAX = 88;
const SIZE_STEP = 3;

function clamp(val, min, max) {
  return Math.min(max, Math.max(min, val));
}

function loadCalibration() {
  try {
    if (typeof localStorage === 'undefined') {
      return { ...DEFAULT_PATTERN_GUIDE_CALIBRATION };
    }
    const raw = localStorage.getItem(PATTERN_GUIDE_STORAGE_KEY);
    if (!raw) return { ...DEFAULT_PATTERN_GUIDE_CALIBRATION };
    const parsed = JSON.parse(raw);
    return {
      yPct: clamp(
        Number.isFinite(Number(parsed?.yPct)) ? Number(parsed.yPct) : DEFAULT_PATTERN_GUIDE_CALIBRATION.yPct,
        Y_MIN,
        Y_MAX
      ),
      sizePct: clamp(
        Number.isFinite(Number(parsed?.sizePct)) ? Number(parsed.sizePct) : DEFAULT_PATTERN_GUIDE_CALIBRATION.sizePct,
        SIZE_MIN,
        SIZE_MAX
      ),
    };
  } catch {
    return { ...DEFAULT_PATTERN_GUIDE_CALIBRATION };
  }
}

function saveCalibration(cal) {
  try {
    if (typeof localStorage !== 'undefined') {
      localStorage.setItem(PATTERN_GUIDE_STORAGE_KEY, JSON.stringify({
        yPct: cal.yPct,
        sizePct: cal.sizePct,
      }));
    }
  } catch {
    // Ignore storage quota / privacy mode errors
  }
}

// Compute intermediate dot index when dragging directly across a collinear midpoint (Android LockPatternView behavior)
function getMidpointDot(fromIdx, toIdx) {
  const r1 = Math.floor(fromIdx / 3);
  const c1 = fromIdx % 3;
  const r2 = Math.floor(toIdx / 3);
  const c2 = toIdx % 3;
  const dr = r2 - r1;
  const dc = c2 - c1;
  if (Math.abs(dr) % 2 === 0 && Math.abs(dc) % 2 === 0 && (dr !== 0 || dc !== 0)) {
    const mr = r1 + dr / 2;
    const mc = c1 + dc / 2;
    return mr * 3 + mc;
  }
  return -1;
}

export class PatternGuideOverlay {
  constructor({
    containerEl,
    canvasEl,
    onSwipeUp,
    onUnlocked,
    onVisibilityChange,
  } = {}) {
    this.containerEl = containerEl || null;
    this.canvasEl = canvasEl || null;
    this.onSwipeUp = onSwipeUp;
    this.onUnlocked = onUnlocked;
    this.onVisibilityChange = onVisibilityChange;

    this.calibration = loadCalibration();
    this._manualOverride = false;
    this.visible = false;
    this.locked = null;
    this.bouncerOpen = false;
    this.pocketMode = false;

    // Ephemeral in-memory trace state only — immediately cleared on pointerup/cancel/hide
    this._activePointerId = null;
    this._visitedDots = [];
    this._livePoint = null;
    this._dotEls = [];

    this._onPointerDown = this._handlePointerDown.bind(this);
    this._onPointerMove = this._handlePointerMove.bind(this);
    this._onPointerUp = this._handlePointerUp.bind(this);

    if (this.containerEl) {
      this._render();
      this._bindCalibrationControls();
      this._applyLayout();
      if (typeof ResizeObserver !== 'undefined') {
        this._ro = new ResizeObserver(() => {
          if (this.visible) this._applyLayout();
        });
        this._ro.observe(this.containerEl);
      }
    }
    this._bindCanvasListeners();
  }

  isVisible() {
    return this.visible;
  }

  show() {
    if (this.visible) return;
    this.visible = true;
    this._clearTrace();
    if (this.containerEl) {
      this.containerEl.hidden = false;
      this._applyLayout();
    }
    this.onVisibilityChange?.(true);
  }

  hide() {
    if (!this.visible) return;
    this.visible = false;
    this._clearTrace();
    if (this.containerEl) {
      this.containerEl.hidden = true;
    }
    this.onVisibilityChange?.(false);
  }

  toggle() {
    if (this.visible) this.hide();
    else this.show();
  }

  /**
   * Update live Android lock state from server telemetry.
   * Auto-shows on transition into locked state (when autoShow is enabled),
   * and auto-hides + invokes onUnlocked() when transitioning locked (true) -> unlocked (false).
   */
  setLockedState(locked, autoShow = true) {
    if (typeof locked !== 'boolean') return;
    const prevLocked = this.locked;
    this.locked = locked;
    if (locked === false) {
      this.bouncerOpen = false;
    }
    this._updateBouncerHint();

    if (locked === true && prevLocked !== true) {
      if (autoShow) {
        this.show();
      }
    } else if (prevLocked === true && locked === false) {
      this.hide();
      this.onUnlocked?.();
    }
  }

  resetLockState() {
    this.locked = null;
    this.bouncerOpen = false;
    this.pocketMode = false;
    this._updateBouncerHint();
    this.hide();
  }

  setBouncerState(isOpen, pocketMode = false) {
    const next = Boolean(isOpen);
    const nextPocket = Boolean(pocketMode);
    if (this.bouncerOpen === next && this.pocketMode === nextPocket) return;
    this.bouncerOpen = next;
    this.pocketMode = nextPocket;
    this._updateBouncerHint();
  }

  _updateBouncerHint() {
    if (!this._hintEl || !this._stageEl) return;
    if (this.pocketMode) {
      this._hintEl.textContent = '📵 手机触发「口袋防误触模式」（屏幕被遮挡）· 点「唤出九宫格」自动右滑退出';
      this._hintEl.classList.remove('is-ready');
      this._stageEl.classList.add('is-waiting-bouncer');
    } else if (this.locked === true && !this.bouncerOpen) {
      this._hintEl.textContent = '🔒 尚未进入手势页 · 请先点「唤出九宫格」变绿后再划';
      this._hintEl.classList.remove('is-ready');
      this._stageEl.classList.add('is-waiting-bouncer');
    } else if (this.locked === true && this.bouncerOpen) {
      this._hintEl.textContent = '🟢 九宫格已就绪 · 请直接照点阵划动解锁';
      this._hintEl.classList.add('is-ready');
      this._stageEl.classList.remove('is-waiting-bouncer');
    } else {
      this._hintEl.textContent = 'Android 16 九宫格辅助 · 点「唤出九宫格」后划动解锁';
      this._hintEl.classList.remove('is-ready');
      this._stageEl.classList.remove('is-waiting-bouncer');
    }
  }

  applyAutoBounds(bounds) {
    if (!bounds || this._manualOverride) return;
    const yPct = Number(bounds.yPct);
    const sizePct = Number(bounds.sizePct);
    if (!Number.isFinite(yPct) || !Number.isFinite(sizePct)) return;
    const nextY = clamp(yPct, Y_MIN, Y_MAX);
    const nextSize = clamp(sizePct, SIZE_MIN, SIZE_MAX);
    if (Math.abs(nextY - this.calibration.yPct) < 0.2 && Math.abs(nextSize - this.calibration.sizePct) < 0.2) {
      return;
    }
    this.calibration = { yPct: nextY, sizePct: nextSize };
    saveCalibration(this.calibration);
    if (this.visible) {
      this._applyLayout();
    }
  }

  destroy() {
    this._clearTrace();
    if (this.canvasEl) {
      this.canvasEl.removeEventListener('pointerdown', this._onPointerDown);
      this.canvasEl.removeEventListener('pointermove', this._onPointerMove);
      this.canvasEl.removeEventListener('pointerup', this._onPointerUp);
      this.canvasEl.removeEventListener('pointercancel', this._onPointerUp);
    }
    this._ro?.disconnect();
  }

  _render() {
    const dotsHtml = Array.from({ length: 9 }, (_, i) => `
      <div class="pattern-dot" data-dot-index="${i}">
        <span class="pattern-dot-ring"></span>
        <span class="pattern-dot-core"></span>
      </div>
    `).join('');

    this.containerEl.hidden = true;
    this.containerEl.innerHTML = `
      <div class="pattern-guide-bar" id="pattern-guide-bar" role="region" aria-label="九宫格解锁校准栏">
        <div class="pattern-guide-hint" id="pattern-guide-hint">🔒 尚未进入手势页 · 请先点「唤出九宫格」变绿后再划</div>
        <div class="pattern-guide-controls">
          <button type="button" class="pg-btn pg-btn-accent" data-pg="swipe_up" title="唤醒手机并直接打开九宫格手势解锁页">唤出九宫格</button>
          <span class="pg-sep" aria-hidden="true"></span>
          <button type="button" class="pg-btn pg-btn-icon" data-pg="up" aria-label="点阵上移" title="上移点阵">↑</button>
          <button type="button" class="pg-btn pg-btn-icon" data-pg="down" aria-label="点阵下移" title="下移点阵">↓</button>
          <button type="button" class="pg-btn pg-btn-icon" data-pg="shrink" aria-label="缩小点阵" title="缩小点阵">−</button>
          <button type="button" class="pg-btn pg-btn-icon" data-pg="grow" aria-label="放大点阵" title="放大点阵">+</button>
          <span class="pg-sep" aria-hidden="true"></span>
          <button type="button" class="pg-btn" data-pg="reset" title="恢复默认点阵位置和大小">重置</button>
          <button type="button" class="pg-btn" data-pg="hide" title="隐藏九宫格引导">隐藏</button>
        </div>
      </div>

      <div class="pattern-grid-stage" id="pattern-grid-stage" aria-hidden="true">
        <svg class="pattern-trace-svg" id="pattern-trace-svg" viewBox="0 0 100 100" preserveAspectRatio="none">
          <polyline class="pattern-trace-glow" id="pattern-trace-glow" points="" />
          <polyline class="pattern-trace-line" id="pattern-trace-line" points="" />
        </svg>
        <div class="pattern-grid-cells">
          ${dotsHtml}
        </div>
      </div>
    `;

    this._barEl = this.containerEl.querySelector('#pattern-guide-bar');
    this._hintEl = this.containerEl.querySelector('#pattern-guide-hint');
    this._stageEl = this.containerEl.querySelector('#pattern-grid-stage');
    this._traceGlowEl = this.containerEl.querySelector('#pattern-trace-glow');
    this._traceLineEl = this.containerEl.querySelector('#pattern-trace-line');
    this._dotEls = Array.from(this.containerEl.querySelectorAll('.pattern-dot'));
  }

  _bindCalibrationControls() {
    if (!this._barEl) return;
    // Prevent pointer events on calibration buttons from leaking into canvas/screen listeners
    this._barEl.addEventListener('pointerdown', (e) => e.stopPropagation());
    this._barEl.addEventListener('pointerup', (e) => e.stopPropagation());

    this._barEl.addEventListener('click', (e) => {
      const btn = e.target.closest('[data-pg]');
      if (!btn) return;
      e.stopPropagation();
      const cmd = btn.dataset.pg;

      switch (cmd) {
        case 'swipe_up':
          this.onSwipeUp?.();
          break;
        case 'up':
          this._manualOverride = true;
          this._adjustCalibration({ yPct: this.calibration.yPct - Y_STEP });
          break;
        case 'down':
          this._manualOverride = true;
          this._adjustCalibration({ yPct: this.calibration.yPct + Y_STEP });
          break;
        case 'shrink':
          this._manualOverride = true;
          this._adjustCalibration({ sizePct: this.calibration.sizePct - SIZE_STEP });
          break;
        case 'grow':
          this._manualOverride = true;
          this._adjustCalibration({ sizePct: this.calibration.sizePct + SIZE_STEP });
          break;
        case 'reset':
          this._manualOverride = false;
          this._adjustCalibration({ ...DEFAULT_PATTERN_GUIDE_CALIBRATION });
          break;
        case 'hide':
          this.hide();
          break;
        default:
          break;
      }
    });
  }

  _adjustCalibration(patch) {
    this.calibration = {
      yPct: clamp(patch.yPct ?? this.calibration.yPct, Y_MIN, Y_MAX),
      sizePct: clamp(patch.sizePct ?? this.calibration.sizePct, SIZE_MIN, SIZE_MAX),
    };
    saveCalibration(this.calibration);
    this._applyLayout();
  }

  _applyLayout() {
    if (!this.containerEl || !this._stageEl) return;
    const w = this.containerEl.clientWidth || 360;
    const h = this.containerEl.clientHeight || 780;

    // Keep the 3x3 pattern grid a true square sized as sizePct% of screen width (clamped to screen height)
    const maxSquare = Math.min(w * 0.92, h * 0.58);
    const gridPx = Math.round(Math.min(maxSquare, (w * this.calibration.sizePct) / 100));
    const centerY = Math.round((h * this.calibration.yPct) / 100);
    const gridTop = Math.round(clamp(centerY - gridPx / 2, 124, Math.max(124, h - gridPx - 36)));

    this._stageEl.style.width = `${gridPx}px`;
    this._stageEl.style.height = `${gridPx}px`;
    this._stageEl.style.top = `${gridTop}px`;

    if (this._barEl) {
      const barH = this._barEl.offsetHeight || 78;
      const barTop = Math.max(14, gridTop - barH - 10);
      this._barEl.style.top = `${barTop}px`;
    }
  }

  _bindCanvasListeners() {
    if (!this.canvasEl) return;
    // Strictly passive listeners: never intercept or cancel real touch input to #mirror-canvas
    this.canvasEl.addEventListener('pointerdown', this._onPointerDown, { passive: true });
    this.canvasEl.addEventListener('pointermove', this._onPointerMove, { passive: true });
    this.canvasEl.addEventListener('pointerup', this._onPointerUp, { passive: true });
    this.canvasEl.addEventListener('pointercancel', this._onPointerUp, { passive: true });
  }

  _getNormalizedPoint(ev) {
    if (!this._stageEl) return null;
    const rect = this._stageEl.getBoundingClientRect();
    if (rect.width <= 0 || rect.height <= 0) return null;
    const nx = ((ev.clientX - rect.left) / rect.width) * 100;
    const ny = ((ev.clientY - rect.top) / rect.height) * 100;
    return { nx, ny };
  }

  _dotCenterNorm(idx) {
    const row = Math.floor(idx / 3);
    const col = idx % 3;
    // Centers of 3 equal columns/rows inside 0..100 SVG viewBox: 16.67, 50, 83.33
    return {
      x: (col + 0.5) * (100 / 3),
      y: (row + 0.5) * (100 / 3),
    };
  }

  _hitTestDot(nx, ny) {
    const hitRadius = 13.5; // ~40% of 33.33% cell spacing, matching Android LockPatternView slop
    let bestIdx = -1;
    let bestDist = hitRadius;
    for (let i = 0; i < 9; i += 1) {
      const c = this._dotCenterNorm(i);
      const d = Math.hypot(nx - c.x, ny - c.y);
      if (d <= bestDist) {
        bestDist = d;
        bestIdx = i;
      }
    }
    return bestIdx;
  }

  _visitDot(idx) {
    if (idx < 0 || idx > 8) return;
    if (this._visitedDots.includes(idx)) return;

    if (this._visitedDots.length > 0) {
      const prev = this._visitedDots[this._visitedDots.length - 1];
      const mid = getMidpointDot(prev, idx);
      if (mid >= 0 && !this._visitedDots.includes(mid)) {
        this._visitedDots.push(mid);
        this._dotEls[mid]?.classList.add('is-hit');
      }
    }
    this._visitedDots.push(idx);
    this._dotEls[idx]?.classList.add('is-hit');
  }

  _handlePointerDown(ev) {
    if (!this.visible) return;
    if (ev.button !== undefined && ev.button !== 0 && ev.pointerType === 'mouse') return;

    const pt = this._getNormalizedPoint(ev);
    if (!pt) return;

    this._clearTrace();
    const hit = this._hitTestDot(pt.nx, pt.ny);
    // Start tracking if user touches inside or near the 3x3 grid bounds
    if (hit >= 0 || (pt.nx >= -8 && pt.nx <= 108 && pt.ny >= -8 && pt.ny <= 108)) {
      this._activePointerId = ev.pointerId;
      this._livePoint = pt;
      if (hit >= 0) {
        this._visitDot(hit);
      }
      this._updateTraceSvg();
    }
  }

  _handlePointerMove(ev) {
    if (!this.visible || this._activePointerId === null || ev.pointerId !== this._activePointerId) {
      return;
    }
    const pt = this._getNormalizedPoint(ev);
    if (!pt) return;

    this._livePoint = {
      nx: clamp(pt.nx, -6, 106),
      ny: clamp(pt.ny, -6, 106),
    };
    const hit = this._hitTestDot(pt.nx, pt.ny);
    if (hit >= 0) {
      this._visitDot(hit);
    }
    this._updateTraceSvg();
  }

  _handlePointerUp(ev) {
    if (this._activePointerId === null) return;
    if (ev && ev.pointerId !== undefined && ev.pointerId !== this._activePointerId) return;
    this._clearTrace();
  }

  _updateTraceSvg() {
    if (!this._traceLineEl || !this._traceGlowEl) return;
    if (this._visitedDots.length === 0) {
      this._traceLineEl.setAttribute('points', '');
      this._traceGlowEl.setAttribute('points', '');
      return;
    }

    const pts = this._visitedDots.map((idx) => {
      const c = this._dotCenterNorm(idx);
      return `${c.x.toFixed(2)},${c.y.toFixed(2)}`;
    });

    if (this._livePoint) {
      pts.push(`${this._livePoint.nx.toFixed(2)},${this._livePoint.ny.toFixed(2)}`);
    }

    const attr = pts.join(' ');
    this._traceLineEl.setAttribute('points', attr);
    this._traceGlowEl.setAttribute('points', attr);
  }

  _clearTrace() {
    this._activePointerId = null;
    this._visitedDots = [];
    this._livePoint = null;
    for (const el of this._dotEls) {
      el.classList.remove('is-hit');
    }
    if (this._traceLineEl) this._traceLineEl.setAttribute('points', '');
    if (this._traceGlowEl) this._traceGlowEl.setAttribute('points', '');
  }
}
