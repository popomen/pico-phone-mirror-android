package com.picomirror.input;

import android.view.InputDevice;
import android.view.KeyEvent;

import com.picomirror.scrcpy.ScrcpyClient;

import java.util.Arrays;

/**
 * Standard USB HID Boot Keyboard bridge over scrcpy 5.1 UHID control messages.
 *
 * Registers a virtual physical keyboard on the remote phone using the standard 63-byte
 * USB HID Boot Keyboard report descriptor and transmits 8-byte input reports:
 *   [modifierMask, 0x00, key1, key2, key3, key4, key5, key6]
 *
 * Allows seamless hardware keyboard typing on the phone (including native Chinese IME
 * switching and physical keyboard shortcuts) while leaving headset hardware keys untouched.
 */
public class UhidKeyboardBridge {

    public static final int UHID_KEYBOARD_ID = 1;

    private static final String UHID_DEVICE_NAME = "PicoPhone Keyboard";
    private static final int MAX_PRESSED_KEYS = 6;

    // Standard USB HID 1.11 Appendix B.1 Boot Keyboard Report Descriptor (exact 63 bytes)
    private static final byte[] HID_KEYBOARD_REPORT_DESC = new byte[] {
            0x05, 0x01,        // Usage Page (Generic Desktop)
            0x09, 0x06,        // Usage (Keyboard)
            (byte) 0xA1, 0x01, // Collection (Application)

            // Modifier byte (8 bits: LCtrl, LShift, LAlt, LGui, RCtrl, RShift, RAlt, RGui)
            0x05, 0x07,        //   Usage Page (Keyboard/Keypad)
            0x19, (byte) 0xE0, //   Usage Minimum (224 / Left Control)
            0x29, (byte) 0xE7, //   Usage Maximum (231 / Right GUI)
            0x15, 0x00,        //   Logical Minimum (0)
            0x25, 0x01,        //   Logical Maximum (1)
            0x75, 0x01,        //   Report Size (1)
            (byte) 0x95, 0x08, //   Report Count (8)
            (byte) 0x81, 0x02, //   Input (Data, Variable, Absolute)

            // Reserved byte
            (byte) 0x95, 0x01, //   Report Count (1)
            0x75, 0x08,        //   Report Size (8)
            (byte) 0x81, 0x01, //   Input (Constant)

            // LED output report (5 bits + 3 bits padding)
            (byte) 0x95, 0x05, //   Report Count (5)
            0x75, 0x01,        //   Report Size (1)
            0x05, 0x08,        //   Usage Page (LEDs)
            0x19, 0x01,        //   Usage Minimum (Num Lock)
            0x29, 0x05,        //   Usage Maximum (Kana)
            (byte) 0x91, 0x02, //   Output (Data, Variable, Absolute)
            (byte) 0x95, 0x01, //   Report Count (1)
            0x75, 0x03,        //   Report Size (3)
            (byte) 0x91, 0x01, //   Output (Constant)

            // 6-key rollover array (Usage 0x00..0x65)
            (byte) 0x95, 0x06, //   Report Count (6)
            0x75, 0x08,        //   Report Size (8)
            0x15, 0x00,        //   Logical Minimum (0)
            0x25, 0x65,        //   Logical Maximum (101)
            0x05, 0x07,        //   Usage Page (Keyboard/Keypad)
            0x19, 0x00,        //   Usage Minimum (0)
            0x29, 0x65,        //   Usage Maximum (101)
            (byte) 0x81, 0x00, //   Input (Data, Array)

            (byte) 0xC0        // End Collection
    };

    private static final int MOD_LEFT_CTRL = 0x01;
    private static final int MOD_LEFT_SHIFT = 0x02;
    private static final int MOD_LEFT_ALT = 0x04;
    private static final int MOD_LEFT_META = 0x08;
    private static final int MOD_RIGHT_CTRL = 0x10;
    private static final int MOD_RIGHT_SHIFT = 0x20;
    private static final int MOD_RIGHT_ALT = 0x40;
    private static final int MOD_RIGHT_META = 0x80;

    private ScrcpyClient client;
    private volatile boolean attached = false;

    private int modifierMask = 0;
    private final byte[] pressedKeys = new byte[MAX_PRESSED_KEYS];
    private int pressedCount = 0;
    private final byte[] lastReport = new byte[8];

    public UhidKeyboardBridge(ScrcpyClient client) {
        this.client = client;
    }

    public synchronized void setClient(ScrcpyClient client) {
        if (this.client == client) {
            return;
        }
        if (attached) {
            detach();
        }
        this.client = client;
    }

    public synchronized void attach() {
        if (client == null || attached) {
            return;
        }
        resetStateLocked();
        client.sendUhidCreate(
                UHID_KEYBOARD_ID,
                0,
                0,
                UHID_DEVICE_NAME,
                HID_KEYBOARD_REPORT_DESC.clone()
        );
        attached = true;
    }

    public synchronized void detach() {
        boolean wasAttached = attached;
        ScrcpyClient c = client;
        attached = false;
        resetStateLocked();

        if (wasAttached && c != null) {
            // Release all held keys before destroying the virtual HID keyboard
            c.sendUhidInput(UHID_KEYBOARD_ID, new byte[8]);
            c.sendUhidDestroy(UHID_KEYBOARD_ID);
        }
    }

    public boolean isAttached() {
        return attached;
    }

    /**
     * Translate an Android {@link KeyEvent} into an 8-byte USB HID Boot Keyboard report.
     *
     * @return true if the key event was handled and sent over UHID
     */
    public synchronized boolean handleKeyEvent(KeyEvent event) {
        if (event == null || !attached || client == null) {
            return false;
        }

        int action = event.getAction();
        if (action != KeyEvent.ACTION_DOWN && action != KeyEvent.ACTION_UP) {
            return false;
        }

        int keyCode = event.getKeyCode();
        if (isHeadsetSystemKey(keyCode)) {
            return false;
        }

        // Let GamepadInputController handle gamepad / joystick button events
        int source = event.getSource();
        if (KeyEvent.isGamepadButton(keyCode)
                || ((source & (InputDevice.SOURCE_GAMEPAD | InputDevice.SOURCE_JOYSTICK)) != 0
                        && (source & InputDevice.SOURCE_KEYBOARD) == 0)) {
            return false;
        }

        boolean isDown = (action == KeyEvent.ACTION_DOWN);

        int modBit = mapModifierBit(keyCode);
        if (modBit != 0) {
            if (isDown && event.getRepeatCount() > 0) {
                return true;
            }
            if (isDown) {
                modifierMask |= modBit;
            } else {
                modifierMask &= ~modBit;
            }
            sendCurrentReportLocked(modifierMask);
            return true;
        }

        int hidUsage = mapAndroidKeyToHidUsage(keyCode);
        if (hidUsage == 0) {
            return false;
        }

        // Host OS handles repeat for held USB HID keys; consume local repeats without re-sending
        if (isDown && event.getRepeatCount() > 0) {
            return true;
        }

        byte usageByte = (byte) hidUsage;
        if (isDown) {
            addPressedKeyLocked(usageByte);
        } else {
            removePressedKeyLocked(usageByte);
        }

        int effectiveMods = syncModifiersWithEvent(modifierMask, event);
        modifierMask = effectiveMods;
        sendCurrentReportLocked(effectiveMods);
        return true;
    }

    private void resetStateLocked() {
        modifierMask = 0;
        pressedCount = 0;
        Arrays.fill(pressedKeys, (byte) 0);
        Arrays.fill(lastReport, (byte) 0);
    }

    private void addPressedKeyLocked(byte usage) {
        for (int i = 0; i < pressedCount; i++) {
            if (pressedKeys[i] == usage) {
                return;
            }
        }
        if (pressedCount < MAX_PRESSED_KEYS) {
            pressedKeys[pressedCount++] = usage;
        }
    }

    private void removePressedKeyLocked(byte usage) {
        for (int i = 0; i < pressedCount; i++) {
            if (pressedKeys[i] == usage) {
                int remaining = pressedCount - i - 1;
                if (remaining > 0) {
                    System.arraycopy(pressedKeys, i + 1, pressedKeys, i, remaining);
                }
                pressedKeys[--pressedCount] = 0;
                return;
            }
        }
    }

    private void sendCurrentReportLocked(int mods) {
        byte[] report = new byte[8];
        report[0] = (byte) (mods & 0xFF);
        report[1] = 0;
        for (int i = 0; i < pressedCount && i < MAX_PRESSED_KEYS; i++) {
            report[2 + i] = pressedKeys[i];
        }
        if (!Arrays.equals(report, lastReport)) {
            System.arraycopy(report, 0, lastReport, 0, 8);
            client.sendUhidInput(UHID_KEYBOARD_ID, report);
        }
    }

    private static int syncModifiersWithEvent(int currentMods, KeyEvent event) {
        int mods = currentMods;
        int meta = event.getMetaState();

        if ((meta & KeyEvent.META_CTRL_ON) != 0) {
            if ((mods & (MOD_LEFT_CTRL | MOD_RIGHT_CTRL)) == 0) {
                mods |= ((meta & KeyEvent.META_CTRL_RIGHT_ON) != 0) ? MOD_RIGHT_CTRL : MOD_LEFT_CTRL;
            }
        } else {
            mods &= ~(MOD_LEFT_CTRL | MOD_RIGHT_CTRL);
        }

        if ((meta & KeyEvent.META_SHIFT_ON) != 0) {
            if ((mods & (MOD_LEFT_SHIFT | MOD_RIGHT_SHIFT)) == 0) {
                mods |= ((meta & KeyEvent.META_SHIFT_RIGHT_ON) != 0) ? MOD_RIGHT_SHIFT : MOD_LEFT_SHIFT;
            }
        } else {
            mods &= ~(MOD_LEFT_SHIFT | MOD_RIGHT_SHIFT);
        }

        if ((meta & KeyEvent.META_ALT_ON) != 0) {
            if ((mods & (MOD_LEFT_ALT | MOD_RIGHT_ALT)) == 0) {
                mods |= ((meta & KeyEvent.META_ALT_RIGHT_ON) != 0) ? MOD_RIGHT_ALT : MOD_LEFT_ALT;
            }
        } else {
            mods &= ~(MOD_LEFT_ALT | MOD_RIGHT_ALT);
        }

        if ((meta & KeyEvent.META_META_ON) != 0) {
            if ((mods & (MOD_LEFT_META | MOD_RIGHT_META)) == 0) {
                mods |= ((meta & KeyEvent.META_META_RIGHT_ON) != 0) ? MOD_RIGHT_META : MOD_LEFT_META;
            }
        } else {
            mods &= ~(MOD_LEFT_META | MOD_RIGHT_META);
        }

        return mods;
    }

    private static boolean isHeadsetSystemKey(int keyCode) {
        switch (keyCode) {
            case KeyEvent.KEYCODE_VOLUME_UP:
            case KeyEvent.KEYCODE_VOLUME_DOWN:
            case KeyEvent.KEYCODE_VOLUME_MUTE:
            case KeyEvent.KEYCODE_HOME:
            case KeyEvent.KEYCODE_APP_SWITCH:
            case KeyEvent.KEYCODE_POWER:
            case KeyEvent.KEYCODE_SLEEP:
            case KeyEvent.KEYCODE_WAKEUP:
            case KeyEvent.KEYCODE_BACK:
                return true;
            default:
                return false;
        }
    }

    private static int mapModifierBit(int keyCode) {
        switch (keyCode) {
            case KeyEvent.KEYCODE_CTRL_LEFT:
                return MOD_LEFT_CTRL;
            case KeyEvent.KEYCODE_SHIFT_LEFT:
                return MOD_LEFT_SHIFT;
            case KeyEvent.KEYCODE_ALT_LEFT:
                return MOD_LEFT_ALT;
            case KeyEvent.KEYCODE_META_LEFT:
                return MOD_LEFT_META;
            case KeyEvent.KEYCODE_CTRL_RIGHT:
                return MOD_RIGHT_CTRL;
            case KeyEvent.KEYCODE_SHIFT_RIGHT:
                return MOD_RIGHT_SHIFT;
            case KeyEvent.KEYCODE_ALT_RIGHT:
                return MOD_RIGHT_ALT;
            case KeyEvent.KEYCODE_META_RIGHT:
                return MOD_RIGHT_META;
            default:
                return 0;
        }
    }

    /**
     * Map Android KeyEvent keycodes to USB HID Usage Page 0x07 (Keyboard/Keypad) IDs.
     */
    private static int mapAndroidKeyToHidUsage(int keyCode) {
        if (keyCode >= KeyEvent.KEYCODE_A && keyCode <= KeyEvent.KEYCODE_Z) {
            return 0x04 + (keyCode - KeyEvent.KEYCODE_A);
        }
        if (keyCode >= KeyEvent.KEYCODE_1 && keyCode <= KeyEvent.KEYCODE_9) {
            return 0x1E + (keyCode - KeyEvent.KEYCODE_1);
        }
        if (keyCode >= KeyEvent.KEYCODE_F1 && keyCode <= KeyEvent.KEYCODE_F12) {
            return 0x3A + (keyCode - KeyEvent.KEYCODE_F1);
        }
        if (keyCode >= KeyEvent.KEYCODE_NUMPAD_1 && keyCode <= KeyEvent.KEYCODE_NUMPAD_9) {
            return 0x59 + (keyCode - KeyEvent.KEYCODE_NUMPAD_1);
        }

        switch (keyCode) {
            case KeyEvent.KEYCODE_0:
                return 0x27;
            case KeyEvent.KEYCODE_ENTER:
                return 0x28;
            case KeyEvent.KEYCODE_ESCAPE:
                return 0x29;
            case KeyEvent.KEYCODE_DEL:
                return 0x2A; // Backspace
            case KeyEvent.KEYCODE_TAB:
                return 0x2B;
            case KeyEvent.KEYCODE_SPACE:
                return 0x2C;
            case KeyEvent.KEYCODE_MINUS:
                return 0x2D;
            case KeyEvent.KEYCODE_EQUALS:
                return 0x2E;
            case KeyEvent.KEYCODE_LEFT_BRACKET:
                return 0x2F;
            case KeyEvent.KEYCODE_RIGHT_BRACKET:
                return 0x30;
            case KeyEvent.KEYCODE_BACKSLASH:
                return 0x31;
            case KeyEvent.KEYCODE_SEMICOLON:
                return 0x33;
            case KeyEvent.KEYCODE_APOSTROPHE:
                return 0x34;
            case KeyEvent.KEYCODE_GRAVE:
                return 0x35;
            case KeyEvent.KEYCODE_COMMA:
                return 0x36;
            case KeyEvent.KEYCODE_PERIOD:
                return 0x37;
            case KeyEvent.KEYCODE_SLASH:
                return 0x38;
            case KeyEvent.KEYCODE_CAPS_LOCK:
                return 0x39;
            case KeyEvent.KEYCODE_SYSRQ:
                return 0x46; // Print Screen
            case KeyEvent.KEYCODE_SCROLL_LOCK:
                return 0x47;
            case KeyEvent.KEYCODE_BREAK:
                return 0x48; // Pause
            case KeyEvent.KEYCODE_INSERT:
                return 0x49;
            case KeyEvent.KEYCODE_MOVE_HOME:
                return 0x4A;
            case KeyEvent.KEYCODE_PAGE_UP:
                return 0x4B;
            case KeyEvent.KEYCODE_FORWARD_DEL:
                return 0x4C; // Delete Forward
            case KeyEvent.KEYCODE_MOVE_END:
                return 0x4D;
            case KeyEvent.KEYCODE_PAGE_DOWN:
                return 0x4E;
            case KeyEvent.KEYCODE_DPAD_RIGHT:
                return 0x4F;
            case KeyEvent.KEYCODE_DPAD_LEFT:
                return 0x50;
            case KeyEvent.KEYCODE_DPAD_DOWN:
                return 0x51;
            case KeyEvent.KEYCODE_DPAD_UP:
                return 0x52;
            case KeyEvent.KEYCODE_NUM_LOCK:
                return 0x53;
            case KeyEvent.KEYCODE_NUMPAD_DIVIDE:
                return 0x54;
            case KeyEvent.KEYCODE_NUMPAD_MULTIPLY:
                return 0x55;
            case KeyEvent.KEYCODE_NUMPAD_SUBTRACT:
                return 0x56;
            case KeyEvent.KEYCODE_NUMPAD_ADD:
                return 0x57;
            case KeyEvent.KEYCODE_NUMPAD_ENTER:
                return 0x58;
            case KeyEvent.KEYCODE_NUMPAD_0:
                return 0x62;
            case KeyEvent.KEYCODE_NUMPAD_DOT:
                return 0x63;
            case KeyEvent.KEYCODE_MENU:
                return 0x65;
            default:
                return 0;
        }
    }
}
