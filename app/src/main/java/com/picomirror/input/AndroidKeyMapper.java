package com.picomirror.input;

import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.view.KeyEvent;

import com.picomirror.scrcpy.ScrcpyClient;

/**
 * Maps physical / Bluetooth keyboard Android KeyEvents directly to {@link ScrcpyClient}.
 *
 * Handles:
 * - KEYCODE_ESCAPE -> remote Android "back" action (wakes screen if off & navigates back)
 * - Ctrl+V / Meta+V -> clipboard sync & paste helper (supports Chinese/CJK/Emoji via ClipboardManager)
 * - Ctrl+C / Ctrl+A / Ctrl+X / Ctrl+Z -> normalized CTRL metaState (supports macOS Cmd Bluetooth keyboards)
 * - Direct Unicode/Chinese character bursts (ACTION_MULTIPLE / KEYCODE_UNKNOWN) -> client.sendText(...)
 * - All standard keys (A-Z, 0-9, Enter, Backspace, Tab, Arrows, Punctuation, Numpad, F1-F12, Modifiers)
 * - Leaves headset hardware keys (Volume, Home, Power, App Switch) untouched for PICO OS
 */
public final class AndroidKeyMapper {

    private static final int SCRCPY_KEY_ACTION_DOWN = 0;
    private static final int SCRCPY_KEY_ACTION_UP = 1;

    private AndroidKeyMapper() {
    }

    /**
     * Map and forward a KeyEvent to {@link ScrcpyClient}.
     *
     * @return true if the event was handled and forwarded to the remote phone
     */
    public static boolean handleKeyEvent(KeyEvent event, ScrcpyClient client) {
        return handleKeyEvent(event, client, null);
    }

    /**
     * Map and forward a KeyEvent to {@link ScrcpyClient}, with optional {@link Context}
     * enabling local Android {@link ClipboardManager} read on Ctrl+V / Cmd+V for instant
     * Chinese & Unicode paste into the remote phone.
     *
     * @return true if the event was handled and forwarded to the remote phone
     */
    @SuppressWarnings("deprecation")
    public static boolean handleKeyEvent(KeyEvent event, ScrcpyClient client, Context context) {
        if (event == null || client == null) {
            return false;
        }

        int action = event.getAction();
        int keyCode = event.getKeyCode();

        // Direct Unicode/CJK text input (e.g. from IME or ACTION_MULTIPLE)
        if (action == KeyEvent.ACTION_MULTIPLE) {
            String chars = event.getCharacters();
            if (chars != null && !chars.isEmpty()) {
                client.sendText(chars);
                return true;
            }
            return false;
        }

        if (action != KeyEvent.ACTION_DOWN && action != KeyEvent.ACTION_UP) {
            return false;
        }

        // Never hijack PICO headset hardware system buttons
        if (isHeadsetSystemKey(keyCode)) {
            return false;
        }

        // Ignore unknown keycodes unless carrying direct characters
        if (keyCode == KeyEvent.KEYCODE_UNKNOWN) {
            if (action == KeyEvent.ACTION_DOWN) {
                int unicode = event.getUnicodeChar();
                if (unicode > 0) {
                    client.sendText(new String(Character.toChars(unicode)));
                    return true;
                }
            }
            return false;
        }

        int rawMeta = KeyEvent.normalizeMetaState(event.getMetaState());
        boolean ctrlOrMeta = (rawMeta & (KeyEvent.META_CTRL_ON | KeyEvent.META_META_ON)) != 0;
        boolean altPressed = (rawMeta & KeyEvent.META_ALT_ON) != 0;
        boolean shiftPressed = (rawMeta & KeyEvent.META_SHIFT_ON) != 0;

        // Escape without modifiers -> remote Back (or wake screen)
        if (keyCode == KeyEvent.KEYCODE_ESCAPE && !ctrlOrMeta && !altPressed && !shiftPressed) {
            if (action == KeyEvent.ACTION_DOWN && event.getRepeatCount() == 0) {
                client.sendAction("back");
            }
            return true;
        }

        // Ctrl+V / Cmd+V -> sync local clipboard and paste immediately (handles Chinese & Emoji!)
        if (keyCode == KeyEvent.KEYCODE_V && ctrlOrMeta && !altPressed) {
            if (action == KeyEvent.ACTION_DOWN && event.getRepeatCount() == 0 && context != null) {
                String clip = readLocalClipboardText(context);
                if (clip != null && !clip.isEmpty()) {
                    client.sendClipboard(clip, true);
                    return true;
                }
            }
            int normalizedMeta = normalizePrimaryShortcutMeta(rawMeta);
            client.sendKey(
                    action == KeyEvent.ACTION_UP ? SCRCPY_KEY_ACTION_UP : SCRCPY_KEY_ACTION_DOWN,
                    KeyEvent.KEYCODE_V,
                    event.getRepeatCount(),
                    normalizedMeta
            );
            return true;
        }

        // Normalize macOS Bluetooth Cmd+C/A/X/Z to Android CTRL
        int sendMeta = rawMeta;
        if (ctrlOrMeta && !altPressed && isCommonClipboardOrEditKey(keyCode)) {
            sendMeta = normalizePrimaryShortcutMeta(rawMeta);
        }

        // Non-ASCII single printable character from a hardware keyboard layout
        if (action == KeyEvent.ACTION_DOWN && !ctrlOrMeta && !altPressed) {
            int unicode = event.getUnicodeChar();
            if (unicode > 127 && !Character.isISOControl(unicode)) {
                client.sendText(new String(Character.toChars(unicode)));
                return true;
            }
        }

        int scrcpyAction = (action == KeyEvent.ACTION_UP) ? SCRCPY_KEY_ACTION_UP : SCRCPY_KEY_ACTION_DOWN;
        client.sendKey(scrcpyAction, keyCode, event.getRepeatCount(), sendMeta);
        return true;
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

    private static boolean isCommonClipboardOrEditKey(int keyCode) {
        return keyCode == KeyEvent.KEYCODE_C
                || keyCode == KeyEvent.KEYCODE_A
                || keyCode == KeyEvent.KEYCODE_X
                || keyCode == KeyEvent.KEYCODE_Z;
    }

    private static int normalizePrimaryShortcutMeta(int rawMeta) {
        int meta = KeyEvent.META_CTRL_ON | KeyEvent.META_CTRL_LEFT_ON;
        if ((rawMeta & KeyEvent.META_SHIFT_ON) != 0) {
            meta |= KeyEvent.META_SHIFT_ON | KeyEvent.META_SHIFT_LEFT_ON;
        }
        return meta;
    }

    private static String readLocalClipboardText(Context context) {
        try {
            ClipboardManager cm = (ClipboardManager) context.getSystemService(Context.CLIPBOARD_SERVICE);
            if (cm == null || !cm.hasPrimaryClip()) {
                return null;
            }
            ClipData clip = cm.getPrimaryClip();
            if (clip == null || clip.getItemCount() == 0) {
                return null;
            }
            CharSequence text = clip.getItemAt(0).coerceToText(context);
            return (text != null) ? text.toString() : null;
        } catch (Exception ignored) {
            return null;
        }
    }
}
