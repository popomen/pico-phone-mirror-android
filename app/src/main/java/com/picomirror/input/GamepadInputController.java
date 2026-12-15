package com.picomirror.input;

import android.os.SystemClock;
import android.view.InputDevice;
import android.view.KeyEvent;
import android.view.MotionEvent;

import com.picomirror.scrcpy.ScrcpyClient;

/**
 * PICO VR controller & Bluetooth gamepad bridge for smooth one-handed scrolling and navigation.
 *
 * - Thumbsticks (AXIS_Y / AXIS_RZ and AXIS_X / AXIS_Z) -> throttled smooth scrcpy scroll
 * - BUTTON_B -> remote Back
 * - BUTTON_START / BUTTON_SELECT -> remote Home
 * - BUTTON_L1 / BUTTON_R1 -> remote Volume Down / Up
 * - BUTTON_A -> remote Enter
 * - Gamepad DPAD_UP / DOWN / LEFT / RIGHT / CENTER -> remote DPAD keycodes
 */
public class GamepadInputController {

    private static final float STICK_DEADZONE = 0.24f;
    private static final long SCROLL_INTERVAL_MS = 45L;
    private static final float SCROLL_GAIN = 2.0f;

    private static final int SCRCPY_KEY_ACTION_DOWN = 0;
    private static final int SCRCPY_KEY_ACTION_UP = 1;

    private volatile ScrcpyClient client;
    private volatile int videoWidth = 1080;
    private volatile int videoHeight = 2400;

    private long lastScrollMs = 0L;

    public GamepadInputController(ScrcpyClient client) {
        this.client = client;
    }

    public void setClient(ScrcpyClient client) {
        this.client = client;
        this.lastScrollMs = 0L;
    }

    public void setVideoSize(int width, int height) {
        if (width > 0 && height > 0) {
            this.videoWidth = width;
            this.videoHeight = height;
        }
    }

    /**
     * Convert thumbstick motion into smooth, throttled scroll events centered on the phone display.
     */
    public boolean onGenericMotionEvent(MotionEvent event) {
        ScrcpyClient c = this.client;
        if (event == null || c == null || event.getActionMasked() != MotionEvent.ACTION_MOVE) {
            return false;
        }

        int source = event.getSource();
        boolean isJoystickOrGamepad = (source & InputDevice.SOURCE_CLASS_JOYSTICK) != 0
                || (source & InputDevice.SOURCE_GAMEPAD) == InputDevice.SOURCE_GAMEPAD;
        if (!isJoystickOrGamepad) {
            return false;
        }

        float ly = applyDeadzone(event.getAxisValue(MotionEvent.AXIS_Y));
        float ry = applyDeadzone(event.getAxisValue(MotionEvent.AXIS_RZ));
        float rawY = (Math.abs(ly) >= Math.abs(ry)) ? ly : ry;

        float lx = applyDeadzone(event.getAxisValue(MotionEvent.AXIS_X));
        float rx = applyDeadzone(event.getAxisValue(MotionEvent.AXIS_Z));
        float rawX = (Math.abs(lx) >= Math.abs(rx)) ? lx : rx;

        if (rawX == 0f && rawY == 0f) {
            lastScrollMs = 0L;
            return false;
        }

        long now = SystemClock.uptimeMillis();
        if (now - lastScrollMs < SCROLL_INTERVAL_MS) {
            return true;
        }
        lastScrollMs = now;

        // Stick down (+Y) scrolls content down (-vScroll); stick up (-Y) scrolls up (+vScroll)
        float vScroll = clamp(-rawY * SCROLL_GAIN, -16f, 16f);
        float hScroll = clamp(rawX * SCROLL_GAIN, -16f, 16f);

        int vw = Math.max(1, this.videoWidth);
        int vh = Math.max(1, this.videoHeight);
        c.sendScroll(vw / 2, vh / 2, vw, vh, hScroll, vScroll, 0);
        return true;
    }

    /**
     * Map gamepad buttons & gamepad DPAD events to remote Android actions/keycodes.
     */
    public boolean onKeyEvent(KeyEvent event) {
        ScrcpyClient c = this.client;
        if (event == null || c == null) {
            return false;
        }

        int action = event.getAction();
        if (action != KeyEvent.ACTION_DOWN && action != KeyEvent.ACTION_UP) {
            return false;
        }

        boolean isDown = (action == KeyEvent.ACTION_DOWN);
        int scrcpyAction = isDown ? SCRCPY_KEY_ACTION_DOWN : SCRCPY_KEY_ACTION_UP;
        int keyCode = event.getKeyCode();

        switch (keyCode) {
            case KeyEvent.KEYCODE_BUTTON_B:
                if (isDown && event.getRepeatCount() == 0) {
                    c.sendAction("back");
                }
                return true;

            case KeyEvent.KEYCODE_BUTTON_START:
            case KeyEvent.KEYCODE_BUTTON_SELECT:
                if (isDown && event.getRepeatCount() == 0) {
                    c.sendAction("home");
                }
                return true;

            case KeyEvent.KEYCODE_BUTTON_L1:
                if (isDown) {
                    c.sendAction("volume_down");
                }
                return true;

            case KeyEvent.KEYCODE_BUTTON_R1:
                if (isDown) {
                    c.sendAction("volume_up");
                }
                return true;

            case KeyEvent.KEYCODE_BUTTON_A:
                c.sendKey(scrcpyAction, KeyEvent.KEYCODE_ENTER, event.getRepeatCount(), 0);
                return true;

            case KeyEvent.KEYCODE_DPAD_UP:
            case KeyEvent.KEYCODE_DPAD_DOWN:
            case KeyEvent.KEYCODE_DPAD_LEFT:
            case KeyEvent.KEYCODE_DPAD_RIGHT:
            case KeyEvent.KEYCODE_DPAD_CENTER:
                if (!isGamepadOrDpadSource(event.getSource())) {
                    return false;
                }
                c.sendKey(scrcpyAction, keyCode, event.getRepeatCount(), 0);
                return true;

            default:
                return false;
        }
    }

    private static boolean isGamepadOrDpadSource(int source) {
        return source == InputDevice.SOURCE_UNKNOWN
                || (source & InputDevice.SOURCE_GAMEPAD) == InputDevice.SOURCE_GAMEPAD
                || (source & InputDevice.SOURCE_CLASS_JOYSTICK) != 0
                || (source & InputDevice.SOURCE_DPAD) == InputDevice.SOURCE_DPAD;
    }

    private static float applyDeadzone(float value) {
        if (Float.isNaN(value)) {
            return 0f;
        }
        float abs = Math.abs(value);
        if (abs < STICK_DEADZONE) {
            return 0f;
        }
        float norm = Math.min(1f, (abs - STICK_DEADZONE) / (1f - STICK_DEADZONE));
        // Gentle acceleration curve: fine scroll near center, brisk scroll at full tilt
        float curved = norm * (0.45f + 0.55f * norm);
        return Math.copySign(curved, value);
    }

    private static float clamp(float value, float min, float max) {
        return Math.max(min, Math.min(max, value));
    }
}
