package com.picomirror.ui;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Outline;
import android.graphics.Paint;
import android.os.SystemClock;
import android.util.AttributeSet;
import android.view.MotionEvent;
import android.view.TextureView;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewOutlineProvider;
import android.widget.FrameLayout;

import com.picomirror.app.R;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;

/**
 * Realistic Dark Titanium Phone Bezel wrapping an aspect-fitted TextureView
 * clipped to 28dp OLED rounded corners via ViewOutlineProvider, plus a
 * lightweight spatial touch ripple feedback overlay.
 */
public final class PhoneBezelLayout extends FrameLayout {
    private final FrameLayout screenContainer;
    private final TextureView textureView;
    private final SpatialRippleView rippleView;

    private final int bezelPaddingPx;
    private final float portraitCornerPx;
    private final float landscapeCornerPx;

    private int videoWidth = 1080;
    private int videoHeight = 2400;
    private float currentCornerPx;

    public PhoneBezelLayout(Context context) {
        this(context, null);
    }

    public PhoneBezelLayout(Context context, AttributeSet attrs) {
        super(context, attrs);
        float density = context.getResources().getDisplayMetrics().density;
        this.bezelPaddingPx = Math.round(7.5f * density);
        this.portraitCornerPx = 28f * density;
        this.landscapeCornerPx = 22f * density;
        this.currentCornerPx = portraitCornerPx;

        setBackgroundResource(R.drawable.bg_titanium_bezel);
        setPadding(bezelPaddingPx, bezelPaddingPx, bezelPaddingPx, bezelPaddingPx);
        setElevation(18f * density);

        // Rounded OLED screen container
        this.screenContainer = new FrameLayout(context);
        this.screenContainer.setBackgroundColor(0xFF030406);
        this.screenContainer.setClipToOutline(true);
        this.screenContainer.setOutlineProvider(new ViewOutlineProvider() {
            @Override
            public void getOutline(View view, Outline outline) {
                outline.setRoundRect(0, 0, view.getWidth(), view.getHeight(), currentCornerPx);
            }
        });

        // Live hardware-decoded video surface
        this.textureView = new TextureView(context);
        this.textureView.setOpaque(true);
        this.screenContainer.addView(
                textureView,
                new FrameLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.MATCH_PARENT
                )
        );

        // Non-interactive spatial touch ripple ring layer
        this.rippleView = new SpatialRippleView(context);
        this.screenContainer.addView(
                rippleView,
                new FrameLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.MATCH_PARENT
                )
        );

        addView(
                screenContainer,
                new FrameLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.MATCH_PARENT
                )
        );
    }

    public TextureView getTextureView() {
        return textureView;
    }

    public FrameLayout getScreenContainer() {
        return screenContainer;
    }

    public int getVideoWidth() {
        return videoWidth;
    }

    public int getVideoHeight() {
        return videoHeight;
    }

    /**
     * Smoothly updates bezel aspect ratio & corner radius when video orientation/resolution changes.
     */
    public void setVideoSize(int width, int height) {
        if (width <= 0 || height <= 0) return;
        if (this.videoWidth == width && this.videoHeight == height) return;
        this.videoWidth = width;
        this.videoHeight = height;
        boolean landscape = width > height;
        this.currentCornerPx = landscape ? landscapeCornerPx : portraitCornerPx;
        this.screenContainer.invalidateOutline();
        requestLayout();
    }

    /**
     * Displays a soft glowing cyan spatial ripple at TextureView local coordinates.
     */
    public void showTouchRipple(float x, float y, boolean isDrag) {
        rippleView.addRipple(x, y, isDrag);
    }

    @Override
    protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
        int availW = MeasureSpec.getSize(widthMeasureSpec);
        int availH = MeasureSpec.getSize(heightMeasureSpec);

        int pad = bezelPaddingPx * 2;
        int maxScreenW = Math.max(120, availW - pad);
        int maxScreenH = Math.max(160, availH - pad);

        float aspect = (float) videoWidth / Math.max(1f, (float) videoHeight);
        int screenW = maxScreenW;
        int screenH = Math.round(screenW / aspect);

        if (screenH > maxScreenH) {
            screenH = maxScreenH;
            screenW = Math.round(screenH * aspect);
        }

        int totalW = Math.max(120, screenW + pad);
        int totalH = Math.max(160, screenH + pad);

        int childWSpec = MeasureSpec.makeMeasureSpec(screenW, MeasureSpec.EXACTLY);
        int childHSpec = MeasureSpec.makeMeasureSpec(screenH, MeasureSpec.EXACTLY);
        screenContainer.measure(childWSpec, childHSpec);

        setMeasuredDimension(totalW, totalH);
    }

    /**
     * Lightweight pass-through overlay rendering glowing spatial tap ripples.
     */
    private static final class SpatialRippleView extends View {
        private static final long TAP_DURATION_MS = 380L;
        private static final long DRAG_DURATION_MS = 220L;

        private static final class Ripple {
            final float x;
            final float y;
            final long startMs;
            final long durationMs;
            final float maxRadiusPx;

            Ripple(float x, float y, long startMs, long durationMs, float maxRadiusPx) {
                this.x = x;
                this.y = y;
                this.startMs = startMs;
                this.durationMs = durationMs;
                this.maxRadiusPx = maxRadiusPx;
            }
        }

        private final List<Ripple> ripples = new ArrayList<>();
        private final Paint ringPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint fillPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final float density;
        private long lastDragMs = 0L;

        SpatialRippleView(Context context) {
            super(context);
            this.density = context.getResources().getDisplayMetrics().density;
            setClickable(false);
            setFocusable(false);

            ringPaint.setStyle(Paint.Style.STROKE);
            ringPaint.setStrokeWidth(2f * density);
            ringPaint.setColor(0xFF7DD3FC);

            fillPaint.setStyle(Paint.Style.FILL);
            fillPaint.setColor(0xFF38BDF8);
        }

        void addRipple(float x, float y, boolean isDrag) {
            long now = SystemClock.uptimeMillis();
            if (isDrag) {
                if (now - lastDragMs < 65L) return;
                lastDragMs = now;
            }
            if (ripples.size() > 14) {
                ripples.remove(0);
            }
            ripples.add(new Ripple(
                    x,
                    y,
                    now,
                    isDrag ? DRAG_DURATION_MS : TAP_DURATION_MS,
                    (isDrag ? 14f : 26f) * density
            ));
            postInvalidateOnAnimation();
        }

        @Override
        public boolean onTouchEvent(MotionEvent event) {
            return false; // Strictly pass-through
        }

        @Override
        protected void onDraw(Canvas canvas) {
            if (ripples.isEmpty()) return;
            long now = SystemClock.uptimeMillis();
            Iterator<Ripple> it = ripples.iterator();
            while (it.hasNext()) {
                Ripple r = it.next();
                float t = (now - r.startMs) / (float) r.durationMs;
                if (t >= 1f) {
                    it.remove();
                    continue;
                }
                float eased = 1f - (1f - t) * (1f - t);
                float radius = (6f * density) + eased * r.maxRadiusPx;
                int alpha = Math.round((1f - t) * 210f);
                ringPaint.setAlpha(alpha);
                fillPaint.setAlpha(Math.round(alpha * 0.25f));
                canvas.drawCircle(r.x, r.y, radius, fillPaint);
                canvas.drawCircle(r.x, r.y, radius, ringPaint);
            }
            if (!ripples.isEmpty()) {
                postInvalidateOnAnimation();
            }
        }
    }
}
