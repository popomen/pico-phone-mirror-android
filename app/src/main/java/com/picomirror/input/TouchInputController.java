package com.picomirror.input;

import android.os.SystemClock;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;

import com.picomirror.scrcpy.ScrcpyClient;

import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

/**
 * Maps Android MotionEvent touch/mouse/VR ray-pointer and scroll events on a TextureView
 * into scrcpy 5.1 control messages via {@link ScrcpyClient}.
 *
 * Features:
 * - Aspect-fit coordinate projection to (videoWidth, videoHeight)
 * - Multi-touch finger tracking (ACTION_DOWN / POINTER_DOWN / MOVE / POINTER_UP / UP / CANCEL)
 * - PICO VR Ray-Pointer Anti-Jitter Tap Stabilizer (configurable deadzonePx; bypassable during pattern draw)
 * - Mouse right-click -> Android Back, middle-click -> Android Home
 * - Ctrl / Alt + drag multi-touch pinch-to-zoom via mirrored virtual 2nd finger (pointerId = -3)
 * - Mouse wheel / trackpad scroll via onGenericMotionEvent (AXIS_VSCROLL / AXIS_HSCROLL in [-16, 16])
 */
public class TouchInputController {

    public static final long POINTER_ID_GENERIC_FINGER = -2L;
    public static final long POINTER_ID_VIRTUAL_FINGER = -3L;

    private static final int SCRCPY_ACTION_DOWN = MotionEvent.ACTION_DOWN;     // 0
    private static final int SCRCPY_ACTION_UP = MotionEvent.ACTION_UP;         // 1
    private static final int SCRCPY_ACTION_MOVE = MotionEvent.ACTION_MOVE;     // 2
    private static final int SCRCPY_ACTION_CANCEL = MotionEvent.ACTION_CANCEL; // 3

    private static final long DRAG_RIPPLE_INTERVAL_MS = 75L;

    public interface RippleListener {
        void onTouchRipple(float viewX, float viewY, int deviceX, int deviceY, String type);
    }

    private static final class PointerState {
        final long scrcpyPointerId;
        final float startViewX;
        final float startViewY;
        final int startDevX;
        final int startDevY;
        final boolean pinch;

        int lastDevX;
        int lastDevY;
        boolean brokenDeadzone;
        long lastRippleTimeMs;

        PointerState(
                long scrcpyPointerId,
                float startViewX,
                float startViewY,
                int startDevX,
                int startDevY,
                boolean brokenDeadzone,
                boolean pinch,
                long nowMs
        ) {
            this.scrcpyPointerId = scrcpyPointerId;
            this.startViewX = startViewX;
            this.startViewY = startViewY;
            this.startDevX = startDevX;
            this.startDevY = startDevY;
            this.lastDevX = startDevX;
            this.lastDevY = startDevY;
            this.brokenDeadzone = brokenDeadzone;
            this.pinch = pinch;
            this.lastRippleTimeMs = nowMs;
        }
    }

    private final View targetView;
    private volatile ScrcpyClient client;
    private volatile RippleListener rippleListener;

    private volatile int videoWidth = 1080;
    private volatile int videoHeight = 2400;
    private volatile boolean antiJitter = true;
    private volatile float deadzonePx = 12f;

    private final Map<Integer, PointerState> activePointers = new HashMap<>();
    private boolean ignoredMouseGesture = false;

    // Reusable scratch buffer for coordinate projection (UI thread only)
    private final int[] projectedCoords = new int[3]; // [devX, devY, inside(0|1)]

    public TouchInputController(View targetView) {
        this(targetView, null, null);
    }

    public TouchInputController(View targetView, RippleListener rippleListener) {
        this(targetView, null, rippleListener);
    }

    public TouchInputController(View targetView, ScrcpyClient client, RippleListener rippleListener) {
        this.targetView = targetView;
        this.client = client;
        this.rippleListener = rippleListener;
    }

    public void setClient(ScrcpyClient client) {
        if (this.client != client) {
            cancelActivePointers();
            this.client = client;
        }
    }

    public void setRippleListener(RippleListener rippleListener) {
        this.rippleListener = rippleListener;
    }

    public void setVideoSize(int width, int height) {
        if (width > 0 && height > 0) {
            this.videoWidth = width;
            this.videoHeight = height;
        }
    }

    public void setAntiJitter(boolean enabled, float deadzonePx) {
        this.antiJitter = enabled;
        this.deadzonePx = Math.max(0f, deadzonePx);
    }

    public boolean isAntiJitterEnabled() {
        return antiJitter;
    }

    public float getDeadzonePx() {
        return deadzonePx;
    }

    /**
     * Cancel and release any currently held remote touch pointers cleanly.
     */
    public void cancelActivePointers() {
        ScrcpyClient c = this.client;
        if (c != null && !activePointers.isEmpty()) {
            int vw = this.videoWidth;
            int vh = this.videoHeight;
            for (PointerState st : activePointers.values()) {
                c.sendTouch(SCRCPY_ACTION_CANCEL, st.scrcpyPointerId, st.lastDevX, st.lastDevY, vw, vh, 0f, 0, 0);
                if (st.pinch) {
                    int mx = clamp(vw - st.lastDevX, 0, Math.max(0, vw - 1));
                    int my = clamp(vh - st.lastDevY, 0, Math.max(0, vh - 1));
                    c.sendTouch(SCRCPY_ACTION_CANCEL, POINTER_ID_VIRTUAL_FINGER, mx, my, vw, vh, 0f, 0, 0);
                }
            }
        }
        activePointers.clear();
        ignoredMouseGesture = false;
    }

    /**
     * Process touch / mouse / VR ray-pointer MotionEvents from targetView.
     */
    public boolean onTouchEvent(MotionEvent event) {
        ScrcpyClient c = this.client;
        if (event == null || c == null || targetView == null) {
            return false;
        }

        int actionMasked = event.getActionMasked();
        int buttons = event.getButtonState();
        int actionButton = event.getActionButton();

        switch (actionMasked) {
            case MotionEvent.ACTION_DOWN: {
                ignoredMouseGesture = false;

                // Mouse right-click -> Android Back; middle-click -> Android Home
                boolean isSecondary = actionButton == MotionEvent.BUTTON_SECONDARY
                        || (buttons & MotionEvent.BUTTON_SECONDARY) != 0;
                if (isSecondary) {
                    ignoredMouseGesture = true;
                    c.sendAction("back");
                    return true;
                }
                boolean isTertiary = actionButton == MotionEvent.BUTTON_TERTIARY
                        || (buttons & MotionEvent.BUTTON_TERTIARY) != 0;
                if (isTertiary) {
                    ignoredMouseGesture = true;
                    c.sendAction("home");
                    return true;
                }

                float vx = event.getX(0);
                float vy = event.getY(0);
                if (!projectViewToDevice(vx, vy, projectedCoords) || projectedCoords[2] == 0) {
                    return false;
                }

                int devX = projectedCoords[0];
                int devY = projectedCoords[1];
                int androidId = event.getPointerId(0);

                boolean isPinch = activePointers.isEmpty() && isPinchModifierPressed(event);
                long scrcpyId = isPinch ? POINTER_ID_GENERIC_FINGER : allocateScrcpyPointerId();
                boolean brokenDeadzone = isPinch || !antiJitter || deadzonePx <= 0f;
                float pressure = normalizedPressure(event.getPressure(0));
                long nowMs = SystemClock.uptimeMillis();

                PointerState state = new PointerState(
                        scrcpyId, vx, vy, devX, devY, brokenDeadzone, isPinch, nowMs
                );
                activePointers.put(androidId, state);

                int vw = this.videoWidth;
                int vh = this.videoHeight;
                c.sendTouch(SCRCPY_ACTION_DOWN, scrcpyId, devX, devY, vw, vh, pressure, actionButton, buttons);

                if (isPinch) {
                    int mx = clamp(vw - devX, 0, Math.max(0, vw - 1));
                    int my = clamp(vh - devY, 0, Math.max(0, vh - 1));
                    c.sendTouch(SCRCPY_ACTION_DOWN, POINTER_ID_VIRTUAL_FINGER, mx, my, vw, vh, pressure, 0, buttons);
                }

                notifyRipple(vx, vy, devX, devY, isPinch ? "pinch" : "tap");
                return true;
            }

            case MotionEvent.ACTION_POINTER_DOWN: {
                if (ignoredMouseGesture) {
                    return true;
                }
                int idx = event.getActionIndex();
                float vx = event.getX(idx);
                float vy = event.getY(idx);
                if (!projectViewToDevice(vx, vy, projectedCoords)) {
                    return true;
                }

                int devX = projectedCoords[0];
                int devY = projectedCoords[1];
                int androidId = event.getPointerId(idx);
                long scrcpyId = allocateScrcpyPointerId();
                float pressure = normalizedPressure(event.getPressure(idx));
                long nowMs = SystemClock.uptimeMillis();

                // Genuine multi-touch bypasses tap deadzone for immediate pinch/gesture response
                PointerState state = new PointerState(
                        scrcpyId, vx, vy, devX, devY, true, false, nowMs
                );
                activePointers.put(androidId, state);

                c.sendTouch(SCRCPY_ACTION_DOWN, scrcpyId, devX, devY, videoWidth, videoHeight, pressure, 0, buttons);
                notifyRipple(vx, vy, devX, devY, "pinch");
                return true;
            }

            case MotionEvent.ACTION_MOVE: {
                if (ignoredMouseGesture || activePointers.isEmpty()) {
                    return ignoredMouseGesture;
                }

                int vw = this.videoWidth;
                int vh = this.videoHeight;
                long nowMs = SystemClock.uptimeMillis();
                int count = event.getPointerCount();

                for (int i = 0; i < count; i++) {
                    int androidId = event.getPointerId(i);
                    PointerState state = activePointers.get(androidId);
                    if (state == null) {
                        continue;
                    }

                    float vx = event.getX(i);
                    float vy = event.getY(i);

                    // PICO VR Ray-Pointer Anti-Jitter Tap Stabilizer
                    if (!state.brokenDeadzone) {
                        float dist = (float) Math.hypot(vx - state.startViewX, vy - state.startViewY);
                        if (dist < deadzonePx) {
                            continue;
                        }
                        state.brokenDeadzone = true;
                    }

                    if (!projectViewToDevice(vx, vy, projectedCoords)) {
                        continue;
                    }
                    int devX = projectedCoords[0];
                    int devY = projectedCoords[1];

                    if (devX == state.lastDevX && devY == state.lastDevY) {
                        continue;
                    }
                    state.lastDevX = devX;
                    state.lastDevY = devY;

                    float pressure = normalizedPressure(event.getPressure(i));
                    c.sendTouch(SCRCPY_ACTION_MOVE, state.scrcpyPointerId, devX, devY, vw, vh, pressure, 0, buttons);

                    if (state.pinch) {
                        int mx = clamp(vw - devX, 0, Math.max(0, vw - 1));
                        int my = clamp(vh - devY, 0, Math.max(0, vh - 1));
                        c.sendTouch(SCRCPY_ACTION_MOVE, POINTER_ID_VIRTUAL_FINGER, mx, my, vw, vh, pressure, 0, buttons);
                    }

                    if (nowMs - state.lastRippleTimeMs >= DRAG_RIPPLE_INTERVAL_MS) {
                        state.lastRippleTimeMs = nowMs;
                        notifyRipple(vx, vy, devX, devY, state.pinch ? "pinch" : "drag");
                    }
                }
                return true;
            }

            case MotionEvent.ACTION_POINTER_UP: {
                if (ignoredMouseGesture) {
                    return true;
                }
                int idx = event.getActionIndex();
                int androidId = event.getPointerId(idx);
                PointerState state = activePointers.remove(androidId);
                if (state != null) {
                    int devX = state.startDevX;
                    int devY = state.startDevY;
                    if (state.brokenDeadzone && projectViewToDevice(event.getX(idx), event.getY(idx), projectedCoords)) {
                        devX = projectedCoords[0];
                        devY = projectedCoords[1];
                    }
                    c.sendTouch(SCRCPY_ACTION_UP, state.scrcpyPointerId, devX, devY, videoWidth, videoHeight, 0f, 0, buttons);
                }
                return true;
            }

            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_CANCEL: {
                if (ignoredMouseGesture) {
                    ignoredMouseGesture = false;
                    return true;
                }
                if (activePointers.isEmpty()) {
                    return false;
                }

                int scrcpyAction = (actionMasked == MotionEvent.ACTION_CANCEL)
                        ? SCRCPY_ACTION_CANCEL
                        : SCRCPY_ACTION_UP;
                int vw = this.videoWidth;
                int vh = this.videoHeight;

                for (Map.Entry<Integer, PointerState> entry : activePointers.entrySet()) {
                    PointerState state = entry.getValue();
                    int devX = state.startDevX;
                    int devY = state.startDevY;

                    // Crisp anti-jitter tap: if never left deadzone, release at exact start coordinate!
                    if (state.brokenDeadzone) {
                        int idx = event.findPointerIndex(entry.getKey());
                        if (idx >= 0 && projectViewToDevice(event.getX(idx), event.getY(idx), projectedCoords)) {
                            devX = projectedCoords[0];
                            devY = projectedCoords[1];
                        } else {
                            devX = state.lastDevX;
                            devY = state.lastDevY;
                        }
                    }

                    c.sendTouch(scrcpyAction, state.scrcpyPointerId, devX, devY, vw, vh, 0f, actionButton, buttons);
                    if (state.pinch) {
                        int mx = clamp(vw - devX, 0, Math.max(0, vw - 1));
                        int my = clamp(vh - devY, 0, Math.max(0, vh - 1));
                        c.sendTouch(scrcpyAction, POINTER_ID_VIRTUAL_FINGER, mx, my, vw, vh, 0f, 0, buttons);
                    }
                }
                activePointers.clear();
                return true;
            }

            default:
                return false;
        }
    }

    /**
     * Process mouse wheel / trackpad scroll events (MotionEvent.ACTION_SCROLL).
     */
    public boolean onGenericMotionEvent(MotionEvent event) {
        ScrcpyClient c = this.client;
        if (event == null || c == null || targetView == null) {
            return false;
        }

        if (event.getActionMasked() == MotionEvent.ACTION_SCROLL) {
            float vScroll = clampFloat(event.getAxisValue(MotionEvent.AXIS_VSCROLL), -16f, 16f);
            float hScroll = clampFloat(event.getAxisValue(MotionEvent.AXIS_HSCROLL), -16f, 16f);
            if (vScroll == 0f && hScroll == 0f) {
                return false;
            }
            if (!projectViewToDevice(event.getX(), event.getY(), projectedCoords) || projectedCoords[2] == 0) {
                return false;
            }
            c.sendScroll(
                    projectedCoords[0],
                    projectedCoords[1],
                    videoWidth,
                    videoHeight,
                    hScroll,
                    vScroll,
                    event.getButtonState()
            );
            return true;
        }

        return false;
    }

    /**
     * Project view-local (vx, vy) coordinates into Android device pixel coordinates,
     * accounting for aspect-fit letterboxing if targetView aspect differs from video aspect.
     *
     * @param out length >= 3 array receiving [devX, devY, inside(0|1)]
     * @return true if projection succeeded
     */
    boolean projectViewToDevice(float vx, float vy, int[] out) {
        int viewW = targetView.getWidth();
        int viewH = targetView.getHeight();
        int vw = this.videoWidth;
        int vh = this.videoHeight;

        if (viewW <= 0 || viewH <= 0 || vw <= 0 || vh <= 0) {
            return false;
        }

        float contentLeft = 0f;
        float contentTop = 0f;
        float contentW = viewW;
        float contentH = viewH;

        float videoAspect = (float) vw / (float) vh;
        float viewAspect = (float) viewW / (float) viewH;

        if (Math.abs(videoAspect - viewAspect) > 0.005f) {
            if (viewAspect > videoAspect) {
                contentH = viewH;
                contentW = contentH * videoAspect;
                contentLeft = (viewW - contentW) * 0.5f;
            } else {
                contentW = viewW;
                contentH = contentW / videoAspect;
                contentTop = (viewH - contentH) * 0.5f;
            }
        }

        float nx = (vx - contentLeft) / contentW;
        float ny = (vy - contentTop) / contentH;
        boolean inside = nx >= 0f && nx <= 1f && ny >= 0f && ny <= 1f;

        out[0] = clamp(Math.round(nx * vw), 0, Math.max(0, vw - 1));
        out[1] = clamp(Math.round(ny * vh), 0, Math.max(0, vh - 1));
        out[2] = inside ? 1 : 0;
        return true;
    }

    private long allocateScrcpyPointerId() {
        Set<Long> used = new HashSet<>();
        for (PointerState st : activePointers.values()) {
            used.add(st.scrcpyPointerId);
            if (st.pinch) {
                used.add(POINTER_ID_VIRTUAL_FINGER);
            }
        }
        if (!used.contains(POINTER_ID_GENERIC_FINGER)) {
            return POINTER_ID_GENERIC_FINGER;
        }
        long candidate = -4L;
        while (used.contains(candidate)) {
            candidate--;
        }
        return candidate;
    }

    private static boolean isPinchModifierPressed(MotionEvent event) {
        int meta = event.getMetaState();
        return (meta & (KeyEvent.META_CTRL_ON | KeyEvent.META_ALT_ON)) != 0;
    }

    private static float normalizedPressure(float rawPressure) {
        if (Float.isNaN(rawPressure) || rawPressure <= 0f) {
            return 1.0f;
        }
        return Math.min(1.0f, rawPressure);
    }

    private void notifyRipple(float viewX, float viewY, int devX, int devY, String type) {
        RippleListener rl = this.rippleListener;
        if (rl != null) {
            rl.onTouchRipple(viewX, viewY, devX, devY, type);
        }
    }

    private static int clamp(int val, int min, int max) {
        return Math.max(min, Math.min(max, val));
    }

    private static float clampFloat(float val, float min, float max) {
        return Math.max(min, Math.min(max, val));
    }
}
