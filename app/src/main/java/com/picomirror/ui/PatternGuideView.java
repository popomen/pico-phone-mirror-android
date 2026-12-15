package com.picomirror.ui;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.DashPathEffect;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

import com.picomirror.app.R;
import com.picomirror.storage.DeviceStore;

import java.util.ArrayList;
import java.util.List;

/**
 * Native 3x3 Android 16 Lock-Screen Pattern Unlock Guide Overlay.
 *
 * Strictly passes ALL touches on the 3x3 grid and trace area straight through to TextureView
 * while passively drawing ephemeral glowing cyan trace lines cleared immediately on ACTION_UP
 * (never logged or stored). Only the compact floating calibration bar above the grid accepts clicks.
 */
public final class PatternGuideView extends FrameLayout {
    public interface Listener {
        void onUnlockBouncer();
        void onUnlocked();
        void onVisibilityChanged(boolean visible);
    }

    private static final float Y_MIN = 35f;
    private static final float Y_MAX = 84f;
    private static final float Y_STEP = 2f;
    private static final float SIZE_MIN = 44f;
    private static final float SIZE_MAX = 92f;
    private static final float SIZE_STEP = 3f;

    private final DeviceStore store;
    private final Listener listener;
    private final float density;

    private final PatternCanvasView canvasView;
    private final LinearLayout calibrationBar;
    private final TextView statusText;

    private float yPct;
    private float sizePct;
    private float autoDetectedYPct = -1f;
    private float autoDetectedSizePct = -1f;
    private boolean userCustomized;
    private String activeDeviceHost = "";
    private int activeDevicePort = 5555;

    private Boolean lockedState = null;
    private boolean bouncerOpen = false;
    private boolean pocketMode = false;

    public PatternGuideView(Context context, DeviceStore store, Listener listener) {
        super(context);
        this.store = store;
        this.listener = listener;
        this.density = context.getResources().getDisplayMetrics().density;

        this.yPct = clamp(store.getPatternYPct(), Y_MIN, Y_MAX);
        this.sizePct = clamp(store.getPatternSizePct(), SIZE_MIN, SIZE_MAX);
        this.userCustomized = store.isPatternCustomized();

        setVisibility(View.GONE);
        setClickable(false);
        setFocusable(false);

        // 1. Full-screen pass-through 3x3 pattern & trace canvas
        this.canvasView = new PatternCanvasView(context);
        addView(
                canvasView,
                new LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        );

        // 2. Compact floating calibration bar (ONLY interactive child)
        this.calibrationBar = new LinearLayout(context);
        this.calibrationBar.setOrientation(LinearLayout.VERTICAL);
        this.calibrationBar.setGravity(Gravity.CENTER_HORIZONTAL);
        this.calibrationBar.setBackgroundResource(R.drawable.bg_floating_bar);
        int padH = dp(10);
        int padV = dp(7);
        this.calibrationBar.setPadding(padH, padV, padH, padV);
        this.calibrationBar.setClickable(true); // Stop clicks from leaking into TextureView

        this.statusText = new TextView(context);
        this.statusText.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f);
        this.statusText.setTextColor(0xFFE0F2FE);
        this.statusText.setGravity(Gravity.CENTER);
        this.calibrationBar.addView(statusText, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        LinearLayout row = new LinearLayout(context);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams rowLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        rowLp.topMargin = dp(6);
        this.calibrationBar.addView(row, rowLp);

        row.addView(makeBarButton("唤出九宫格", true, v -> {
            if (this.listener != null) this.listener.onUnlockBouncer();
        }));
        row.addView(makeBarButton("↑", false, v -> adjust(yPct - Y_STEP, sizePct)));
        row.addView(makeBarButton("↓", false, v -> adjust(yPct + Y_STEP, sizePct)));
        row.addView(makeBarButton("−", false, v -> adjust(yPct, sizePct - SIZE_STEP)));
        row.addView(makeBarButton("+", false, v -> adjust(yPct, sizePct + SIZE_STEP)));
        row.addView(makeBarButton("重置", false, v -> resetCalibration()));
        row.addView(makeBarButton("隐藏", false, v -> hide()));

        LayoutParams barLp = new LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
        );
        barLp.leftMargin = dp(10);
        barLp.rightMargin = dp(10);
        barLp.gravity = Gravity.TOP | Gravity.CENTER_HORIZONTAL;
        addView(calibrationBar, barLp);

        updateStatusText();
    }

    public boolean isGuideVisible() {
        return getVisibility() == View.VISIBLE;
    }

    public void show() {
        if (isGuideVisible()) return;
        canvasView.clearTrace();
        setVisibility(View.VISIBLE);
        updateStatusText();
        post(this::positionCalibrationBar);
        if (listener != null) listener.onVisibilityChanged(true);
    }

    public void hide() {
        if (!isGuideVisible()) return;
        canvasView.clearTrace();
        setVisibility(View.GONE);
        if (listener != null) listener.onVisibilityChanged(false);
    }

    public void toggle() {
        if (isGuideVisible()) hide();
        else show();
    }

    public void setActiveDevice(String host, int port) {
        this.activeDeviceHost = host == null ? "" : host.trim();
        this.activeDevicePort = (port >= 1 && port <= 65535) ? port : 5555;
        if (!activeDeviceHost.isEmpty()) {
            this.yPct = clamp(store.getDevicePatternYPct(activeDeviceHost, activeDevicePort), Y_MIN, Y_MAX);
            this.sizePct = clamp(store.getDevicePatternSizePct(activeDeviceHost, activeDevicePort), SIZE_MIN, SIZE_MAX);
        } else {
            this.yPct = clamp(store.getPatternYPct(), Y_MIN, Y_MAX);
            this.sizePct = clamp(store.getPatternSizePct(), SIZE_MIN, SIZE_MAX);
        }
        canvasView.invalidate();
        positionCalibrationBar();
    }

    public void resetSessionState() {
        lockedState = null;
        bouncerOpen = false;
        pocketMode = false;
        hide();
    }

    /**
     * Updates live lock-screen / bouncer / pocket-mode / auto-detected bounds from ScrcpyClient telemetry.
     */
    public void updateTelemetry(
            Boolean locked,
            boolean bouncerOpen,
            boolean pocketMode,
            float patternYPct,
            float patternSizePct,
            boolean autoShow
    ) {
        this.bouncerOpen = bouncerOpen;
        this.pocketMode = pocketMode;

        if (patternYPct > 0f && patternSizePct > 0f) {
            this.autoDetectedYPct = clamp(patternYPct, Y_MIN, Y_MAX);
            this.autoDetectedSizePct = clamp(patternSizePct, SIZE_MIN, SIZE_MAX);
            if (!userCustomized) {
                this.yPct = this.autoDetectedYPct;
                this.sizePct = this.autoDetectedSizePct;
                canvasView.invalidate();
                positionCalibrationBar();
            }
        }

        if (locked != null) {
            Boolean prev = this.lockedState;
            this.lockedState = locked;
            if (Boolean.TRUE.equals(locked) && !Boolean.TRUE.equals(prev)) {
                if (autoShow) {
                    show();
                }
            } else if (Boolean.TRUE.equals(prev) && Boolean.FALSE.equals(locked)) {
                hide();
                if (listener != null) listener.onUnlocked();
            }
        }

        if (isGuideVisible()) {
            updateStatusText();
        }
    }

    /**
     * Passively receives TextureView touch events without consuming or blocking them.
     */
    public void onPassiveTouchEvent(MotionEvent event) {
        if (!isGuideVisible() || event == null) return;
        canvasView.handlePassiveTouch(event);
    }

    @Override
    public boolean onTouchEvent(MotionEvent event) {
        // Never intercept touches outside the compact calibration bar
        return false;
    }

    @Override
    protected void onSizeChanged(int w, int h, int oldw, int oldh) {
        super.onSizeChanged(w, h, oldw, oldh);
        post(this::positionCalibrationBar);
    }

    private void adjust(float newY, float newSize) {
        this.yPct = clamp(newY, Y_MIN, Y_MAX);
        this.sizePct = clamp(newSize, SIZE_MIN, SIZE_MAX);
        this.userCustomized = true;
        store.savePatternCalibration(yPct, sizePct, true);
        if (!activeDeviceHost.isEmpty()) {
            store.saveDevicePatternCalibration(activeDeviceHost, activeDevicePort, yPct, sizePct);
        }
        canvasView.invalidate();
        positionCalibrationBar();
    }

    private void resetCalibration() {
        this.userCustomized = false;
        store.resetPatternCalibration();
        if (!activeDeviceHost.isEmpty()) {
            store.saveDevicePatternCalibration(activeDeviceHost, activeDevicePort, -1f, -1f);
        }
        this.yPct = autoDetectedYPct > 0f ? autoDetectedYPct : DeviceStore.DEFAULT_PATTERN_Y_PCT;
        this.sizePct = autoDetectedSizePct > 0f ? autoDetectedSizePct : DeviceStore.DEFAULT_PATTERN_SIZE_PCT;
        canvasView.invalidate();
        positionCalibrationBar();
    }

    private void updateStatusText() {
        if (pocketMode) {
            statusText.setText("📵 口袋防误触模式 · 点「唤出九宫格」自动滑出");
            statusText.setTextColor(0xFFFDE68A);
        } else if (bouncerOpen) {
            statusText.setText("🟢 九宫格已就绪 · 照下方点阵划动即可解锁");
            statusText.setTextColor(0xFFA7F3D0);
        } else if (Boolean.TRUE.equals(lockedState)) {
            statusText.setText("🔒 尚未进入手势页 · 点「唤出九宫格」唤起");
            statusText.setTextColor(0xFFE0F2FE);
        } else {
            statusText.setText("Android 16 九宫格辅助点阵 · 触控直接穿透至手机");
            statusText.setTextColor(0xFFE0F2FE);
        }
    }

    private void positionCalibrationBar() {
        int h = getHeight();
        int w = getWidth();
        if (h <= 0 || w <= 0) return;

        RectF gridRect = computeGridRect(w, h);
        int barH = calibrationBar.getHeight();
        if (barH <= 0) barH = dp(76);
        int minTop = dp(58);
        int desiredTop = Math.round(gridRect.top - barH - dp(10));
        int top = Math.max(minTop, Math.min(desiredTop, Math.max(minTop, h - barH - dp(16))));

        LayoutParams lp = (LayoutParams) calibrationBar.getLayoutParams();
        if (lp.topMargin != top) {
            lp.topMargin = top;
            calibrationBar.setLayoutParams(lp);
        }
    }

    private RectF computeGridRect(int w, int h) {
        float maxSquare = Math.min(w * 0.94f, h * 0.60f);
        float gridSize = Math.min(maxSquare, w * (sizePct / 100f));
        float centerY = h * (yPct / 100f);
        float top = clamp(centerY - gridSize / 2f, dp(122), Math.max(dp(122), h - gridSize - dp(20)));
        float left = (w - gridSize) / 2f;
        return new RectF(left, top, left + gridSize, top + gridSize);
    }

    private TextView makeBarButton(String label, boolean accent, OnClickListener clickListener) {
        TextView btn = new TextView(getContext());
        btn.setText(label);
        btn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f);
        btn.setTextColor(accent ? 0xFFE0F2FE : 0xFFF2F6FF);
        btn.setGravity(Gravity.CENTER);
        btn.setBackgroundResource(accent ? R.drawable.bg_pill_cyan : R.drawable.bg_btn_secondary);
        int hPad = label.length() == 1 ? dp(8) : dp(9);
        btn.setPadding(hPad, dp(5), hPad, dp(5));
        btn.setMinWidth(dp(30));
        btn.setMinHeight(dp(30));
        btn.setOnClickListener(clickListener);

        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.leftMargin = dp(2);
        lp.rightMargin = dp(2);
        btn.setLayoutParams(lp);
        return btn;
    }

    private int dp(float v) {
        return Math.round(v * density);
    }

    private static float clamp(float val, float min, float max) {
        return Math.max(min, Math.min(max, val));
    }

    private static int getMidpointDot(int fromIdx, int toIdx) {
        int r1 = fromIdx / 3;
        int c1 = fromIdx % 3;
        int r2 = toIdx / 3;
        int c2 = toIdx % 3;
        int dr = r2 - r1;
        int dc = c2 - c1;
        if (Math.abs(dr) % 2 == 0 && Math.abs(dc) % 2 == 0 && (dr != 0 || dc != 0)) {
            return (r1 + dr / 2) * 3 + (c1 + dc / 2);
        }
        return -1;
    }

    private final class PatternCanvasView extends View {
        private final Paint frameBgPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint frameBorderPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint dotRingPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint dotFillPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint dotCorePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint dotHitRingPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint dotHitFillPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint dotHitCorePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint traceGlowPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint traceLinePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Path tracePath = new Path();

        // Ephemeral in-memory trace only — cleared immediately on ACTION_UP/CANCEL
        private int activePointerId = -1;
        private final List<Integer> visitedDots = new ArrayList<>();
        private float liveX = -1f;
        private float liveY = -1f;

        PatternCanvasView(Context context) {
            super(context);
            setClickable(false);
            setFocusable(false);

            frameBgPaint.setStyle(Paint.Style.FILL);
            frameBgPaint.setColor(0x220A1222);

            frameBorderPaint.setStyle(Paint.Style.STROKE);
            frameBorderPaint.setStrokeWidth(1.2f * density);
            frameBorderPaint.setColor(0x3D7DD3FC);
            frameBorderPaint.setPathEffect(new DashPathEffect(new float[]{6f * density, 5f * density}, 0f));

            dotFillPaint.setStyle(Paint.Style.FILL);
            dotFillPaint.setColor(0x16FFFFFF);

            dotRingPaint.setStyle(Paint.Style.STROKE);
            dotRingPaint.setStrokeWidth(1.6f * density);
            dotRingPaint.setColor(0x52FFFFFF);

            dotCorePaint.setStyle(Paint.Style.FILL);
            dotCorePaint.setColor(0xDCE8F4FF);

            dotHitFillPaint.setStyle(Paint.Style.FILL);
            dotHitFillPaint.setColor(0x4038BDF8);

            dotHitRingPaint.setStyle(Paint.Style.STROKE);
            dotHitRingPaint.setStrokeWidth(2.4f * density);
            dotHitRingPaint.setColor(0xF07DD3FC);

            dotHitCorePaint.setStyle(Paint.Style.FILL);
            dotHitCorePaint.setColor(0xFF38BDF8);

            traceGlowPaint.setStyle(Paint.Style.STROKE);
            traceGlowPaint.setStrokeCap(Paint.Cap.ROUND);
            traceGlowPaint.setStrokeJoin(Paint.Join.ROUND);
            traceGlowPaint.setStrokeWidth(10f * density);
            traceGlowPaint.setColor(0x4D38BDF8);

            traceLinePaint.setStyle(Paint.Style.STROKE);
            traceLinePaint.setStrokeCap(Paint.Cap.ROUND);
            traceLinePaint.setStrokeJoin(Paint.Join.ROUND);
            traceLinePaint.setStrokeWidth(3.2f * density);
            traceLinePaint.setColor(0xEB7DD3FC);
        }

        @Override
        public boolean onTouchEvent(MotionEvent event) {
            return false; // Strictly pass-through
        }

        void clearTrace() {
            activePointerId = -1;
            visitedDots.clear();
            liveX = -1f;
            liveY = -1f;
            invalidate();
        }

        void handlePassiveTouch(MotionEvent ev) {
            int w = getWidth();
            int h = getHeight();
            if (w <= 0 || h <= 0) return;

            int action = ev.getActionMasked();
            RectF grid = computeGridRect(w, h);

            if (action == MotionEvent.ACTION_DOWN) {
                clearTrace();
                float x = ev.getX();
                float y = ev.getY();
                int hit = hitTestDot(grid, x, y);
                float margin = grid.width() * 0.08f;
                if (hit >= 0 || (x >= grid.left - margin && x <= grid.right + margin
                        && y >= grid.top - margin && y <= grid.bottom + margin)) {
                    activePointerId = ev.getPointerId(0);
                    liveX = x;
                    liveY = y;
                    if (hit >= 0) visitDot(hit);
                    invalidate();
                }
            } else if (action == MotionEvent.ACTION_MOVE && activePointerId != -1) {
                int idx = ev.findPointerIndex(activePointerId);
                if (idx >= 0) {
                    liveX = ev.getX(idx);
                    liveY = ev.getY(idx);
                    int hit = hitTestDot(grid, liveX, liveY);
                    if (hit >= 0) visitDot(hit);
                    invalidate();
                }
            } else if (action == MotionEvent.ACTION_UP
                    || action == MotionEvent.ACTION_CANCEL
                    || action == MotionEvent.ACTION_POINTER_UP) {
                if (action == MotionEvent.ACTION_POINTER_UP) {
                    int upId = ev.getPointerId(ev.getActionIndex());
                    if (upId != activePointerId) return;
                }
                clearTrace();
            }
        }

        private float dotCenterX(RectF grid, int idx) {
            int col = idx % 3;
            return grid.left + (col + 0.5f) * (grid.width() / 3f);
        }

        private float dotCenterY(RectF grid, int idx) {
            int row = idx / 3;
            return grid.top + (row + 0.5f) * (grid.height() / 3f);
        }

        private int hitTestDot(RectF grid, float x, float y) {
            float cell = grid.width() / 3f;
            float hitRadius = cell * 0.40f;
            int bestIdx = -1;
            float bestDist = hitRadius;
            for (int i = 0; i < 9; i++) {
                float dx = x - dotCenterX(grid, i);
                float dy = y - dotCenterY(grid, i);
                float d = (float) Math.hypot(dx, dy);
                if (d <= bestDist) {
                    bestDist = d;
                    bestIdx = i;
                }
            }
            return bestIdx;
        }

        private void visitDot(int idx) {
            if (idx < 0 || idx > 8 || visitedDots.contains(idx)) return;
            if (!visitedDots.isEmpty()) {
                int prev = visitedDots.get(visitedDots.size() - 1);
                int mid = getMidpointDot(prev, idx);
                if (mid >= 0 && !visitedDots.contains(mid)) {
                    visitedDots.add(mid);
                }
            }
            visitedDots.add(idx);
        }

        @Override
        protected void onDraw(Canvas canvas) {
            int w = getWidth();
            int h = getHeight();
            if (w <= 0 || h <= 0) return;

            RectF grid = computeGridRect(w, h);
            float corner = dp(22);
            canvas.drawRoundRect(grid, corner, corner, frameBgPaint);
            canvas.drawRoundRect(grid, corner, corner, frameBorderPaint);

            // Draw glowing cyan trace line behind active dot cores
            if (!visitedDots.isEmpty()) {
                tracePath.reset();
                int first = visitedDots.get(0);
                tracePath.moveTo(dotCenterX(grid, first), dotCenterY(grid, first));
                for (int i = 1; i < visitedDots.size(); i++) {
                    int idx = visitedDots.get(i);
                    tracePath.lineTo(dotCenterX(grid, idx), dotCenterY(grid, idx));
                }
                if (liveX >= 0f && liveY >= 0f) {
                    tracePath.lineTo(liveX, liveY);
                }
                canvas.drawPath(tracePath, traceGlowPaint);
                canvas.drawPath(tracePath, traceLinePaint);
            }

            // Draw 9 frosted-glass nodes
            float cell = grid.width() / 3f;
            float ringR = Math.min(dp(22), cell * 0.24f);
            float coreR = dp(5);

            for (int i = 0; i < 9; i++) {
                float cx = dotCenterX(grid, i);
                float cy = dotCenterY(grid, i);
                boolean hit = visitedDots.contains(i);
                if (hit) {
                    canvas.drawCircle(cx, cy, ringR * 1.18f, dotHitFillPaint);
                    canvas.drawCircle(cx, cy, ringR * 1.18f, dotHitRingPaint);
                    canvas.drawCircle(cx, cy, coreR * 1.3f, dotHitCorePaint);
                } else {
                    canvas.drawCircle(cx, cy, ringR, dotFillPaint);
                    canvas.drawCircle(cx, cy, ringR, dotRingPaint);
                    canvas.drawCircle(cx, cy, coreR, dotCorePaint);
                }
            }
        }
    }
}
