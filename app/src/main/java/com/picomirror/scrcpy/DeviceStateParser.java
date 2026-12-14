package com.picomirror.scrcpy;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Pure-Java parsers for Android dumpsys lock/bouncer/pocket/battery/pattern-bounds telemetry
 * (verified on Android 16).
 */
public final class DeviceStateParser {

    public static final String CMD_LOCK_STATE =
            "dumpsys trust 2>/dev/null | grep -m1 deviceLocked; "
                    + "dumpsys window policy 2>/dev/null | grep -m3 -E 'showing=|mIsShowing=|interactiveState='; "
                    + "dumpsys window windows 2>/dev/null | grep -A 8 'NotificationShade' | grep -m1 'fl='; "
                    + "P=$(dumpsys window windows 2>/dev/null | grep -A 25 'ProximityFalsingCover' | grep -m1 'isVisible=' | grep -oE 'true|false'); "
                    + "[ -n \"$P\" ] && echo \"POCKET_VISIBLE=$P\" || true";

    public static final String CMD_BATTERY = "dumpsys battery 2>/dev/null";

    public static final String CMD_PATTERN_BOUNDS =
            "wm size 2>/dev/null; "
                    + "uiautomator dump /data/local/tmp/_pico_pat.xml >/dev/null 2>&1; "
                    + "grep -oE 'resource-id=\"[^\"]*lockPatternView\"[^>]*bounds=\"\\[[0-9,]+\\]\\[[0-9,]+\\]\"|bounds=\"\\[[0-9,]+\\]\\[[0-9,]+\\]\"[^>]*resource-id=\"[^\"]*lockPatternView\"' /data/local/tmp/_pico_pat.xml 2>/dev/null; "
                    + "rm -f /data/local/tmp/_pico_pat.xml; true";

    private static final Pattern DEVICE_LOCKED_PATTERN =
            Pattern.compile("\\bdeviceLocked=(1|0|true|false)\\b", Pattern.CASE_INSENSITIVE);
    private static final Pattern SHOWING_PATTERN =
            Pattern.compile("\\b(?:mIsShowing|showing)=(true|false)\\b", Pattern.CASE_INSENSITIVE);
    private static final Pattern INTERACTIVE_PATTERN =
            Pattern.compile("\\binteractiveState=(\\S+)", Pattern.CASE_INSENSITIVE);
    private static final Pattern FLAGS_PATTERN =
            Pattern.compile("\\bfl=([^\\r\\n]+)", Pattern.CASE_INSENSITIVE);
    private static final Pattern POCKET_PATTERN =
            Pattern.compile("\\bPOCKET_VISIBLE=(true|false)\\b", Pattern.CASE_INSENSITIVE);
    private static final Pattern SECURE_TOKEN_PATTERN =
            Pattern.compile("\\bSECURE\\b");

    private static final Pattern BATTERY_LEVEL_PATTERN =
            Pattern.compile("^\\s*level:\\s*(\\d+)", Pattern.MULTILINE);
    private static final Pattern BATTERY_POWERED_PATTERN =
            Pattern.compile("^\\s*(?:AC|USB|Wireless|Dock)\\s+powered:\\s*true", Pattern.MULTILINE | Pattern.CASE_INSENSITIVE);
    private static final Pattern BATTERY_STATUS_PATTERN =
            Pattern.compile("^\\s*status:\\s*(\\d+)", Pattern.MULTILINE);

    private static final Pattern OVERRIDE_SIZE_PATTERN =
            Pattern.compile("Override size:\\s*(\\d+)x(\\d+)");
    private static final Pattern PHYSICAL_SIZE_PATTERN =
            Pattern.compile("Physical size:\\s*(\\d+)x(\\d+)");
    private static final Pattern BOUNDS_PATTERN =
            Pattern.compile("bounds=\"\\[(\\d+),(\\d+)\\]\\[(\\d+),(\\d+)\\]\"");

    private DeviceStateParser() {}

    public static final class LockState {
        public final Boolean locked;      // null if unknown
        public final boolean bouncerOpen;
        public final boolean pocketMode;

        public LockState(Boolean locked, boolean bouncerOpen, boolean pocketMode) {
            this.locked = locked;
            this.bouncerOpen = bouncerOpen;
            this.pocketMode = pocketMode;
        }
    }

    public static final class BatteryState {
        public final int level;           // -1 if unknown
        public final boolean charging;

        public BatteryState(int level, boolean charging) {
            this.level = level;
            this.charging = charging;
        }
    }

    public static final class PatternBounds {
        public final float yPct;
        public final float sizePct;

        public PatternBounds(float yPct, float sizePct) {
            this.yPct = yPct;
            this.sizePct = sizePct;
        }
    }

    public static LockState parseLockState(String stdout) {
        if (stdout == null || stdout.trim().isEmpty()) {
            return new LockState(null, false, false);
        }

        Matcher lockedMatcher = DEVICE_LOCKED_PATTERN.matcher(stdout);
        String deviceLockedVal = lockedMatcher.find() ? lockedMatcher.group(1).toLowerCase() : null;

        Matcher showingMatcher = SHOWING_PATTERN.matcher(stdout);
        int showingCount = 0;
        boolean anyShowingTrue = false;
        while (showingMatcher.find()) {
            showingCount++;
            if ("true".equalsIgnoreCase(showingMatcher.group(1))) {
                anyShowingTrue = true;
            }
        }
        boolean allShowingFalse = showingCount > 0 && !anyShowingTrue;

        Boolean locked = null;
        if ("1".equals(deviceLockedVal) || "true".equals(deviceLockedVal) || anyShowingTrue) {
            locked = Boolean.TRUE;
        } else if ("0".equals(deviceLockedVal) || "false".equals(deviceLockedVal) || allShowingFalse) {
            locked = Boolean.FALSE;
        }

        Matcher pocketMatcher = POCKET_PATTERN.matcher(stdout);
        boolean pocketMode = pocketMatcher.find() && "true".equalsIgnoreCase(pocketMatcher.group(1));

        Matcher interactiveMatcher = INTERACTIVE_PATTERN.matcher(stdout);
        Matcher flMatcher = FLAGS_PATTERN.matcher(stdout);
        boolean hasInteractive = interactiveMatcher.find();
        boolean hasFl = flMatcher.find();

        boolean bouncerOpen = false;
        if (hasInteractive || hasFl) {
            boolean awake = !hasInteractive
                    || interactiveMatcher.group(1).toUpperCase().contains("AWAKE");
            boolean hasSecure = hasFl && SECURE_TOKEN_PATTERN.matcher(flMatcher.group(1)).find();
            bouncerOpen = Boolean.TRUE.equals(locked) && awake && hasSecure && !pocketMode;
        }

        return new LockState(locked, bouncerOpen, pocketMode);
    }

    public static BatteryState parseBattery(String stdout) {
        if (stdout == null || stdout.isEmpty()) {
            return new BatteryState(-1, false);
        }
        int level = -1;
        Matcher lm = BATTERY_LEVEL_PATTERN.matcher(stdout);
        if (lm.find()) {
            try {
                level = Integer.parseInt(lm.group(1));
            } catch (NumberFormatException ignored) {}
        }
        boolean powered = BATTERY_POWERED_PATTERN.matcher(stdout).find();
        int status = 0;
        Matcher sm = BATTERY_STATUS_PATTERN.matcher(stdout);
        if (sm.find()) {
            try {
                status = Integer.parseInt(sm.group(1));
            } catch (NumberFormatException ignored) {}
        }
        return new BatteryState(level, powered || status == 2);
    }

    public static PatternBounds parsePatternBounds(String stdout) {
        if (stdout == null || stdout.isEmpty()) {
            return null;
        }
        Matcher sizeMatcher = OVERRIDE_SIZE_PATTERN.matcher(stdout);
        if (!sizeMatcher.find()) {
            sizeMatcher = PHYSICAL_SIZE_PATTERN.matcher(stdout);
            if (!sizeMatcher.find()) {
                return null;
            }
        }
        Matcher boundsMatcher = BOUNDS_PATTERN.matcher(stdout);
        if (!boundsMatcher.find()) {
            return null;
        }

        int sw = Integer.parseInt(sizeMatcher.group(1));
        int sh = Integer.parseInt(sizeMatcher.group(2));
        int left = Integer.parseInt(boundsMatcher.group(1));
        int top = Integer.parseInt(boundsMatcher.group(2));
        int right = Integer.parseInt(boundsMatcher.group(3));
        int bottom = Integer.parseInt(boundsMatcher.group(4));
        if (sw <= 0 || sh <= 0 || right <= left || bottom <= top) {
            return null;
        }

        float sizePct = Math.round(((right - left) * 1000.0f) / sw) / 10.0f;
        float yPct = Math.round((((top + bottom) / 2.0f) * 1000.0f) / sh) / 10.0f;
        if (sizePct < 35.0f || sizePct > 98.0f || yPct < 25.0f || yPct > 90.0f) {
            return null;
        }
        return new PatternBounds(yPct, sizePct);
    }
}
