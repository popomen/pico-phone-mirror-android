package com.picomirror.storage;

import org.json.JSONException;
import org.json.JSONObject;

/**
 * Persistent user preferences for video/audio streaming and PICO VR spatial interaction.
 */
public final class MirrorSettings {
    public int maxSize = 1280;            // 720 | 1080 | 1280 | 1600
    public int maxFps = 60;               // 30 | 60 | 90 | 120
    public int bitRateMbps = 8;           // 2..20 Mbps
    public String videoCodec = "h264";    // "h264" | "h265"
    public boolean audio = true;
    public String audioCodec = "opus";    // "opus" | "raw"
    public boolean stayAwake = true;
    public boolean turnScreenOff = false;
    public boolean antiJitter = true;
    public int tapDeadzoneDp = 6;         // 0..14 dp
    public boolean autoShowPatternGuide = true;

    public String audioSource = "output"; // "output" | "mic" | "playback"
    public boolean autoReconnect = true;
    public boolean privacyPauseOnBackground = false;
    public boolean uhidKeyboard = false;
    public boolean notificationSync = true;
    public boolean agentBridgeEnabled = false;
    public int agentBridgePort = 18765;   // 1024..65535
    public boolean adaptiveQualityHint = true;

    public MirrorSettings copy() {
        MirrorSettings s = new MirrorSettings();
        s.maxSize = this.maxSize;
        s.maxFps = this.maxFps;
        s.bitRateMbps = this.bitRateMbps;
        s.videoCodec = this.videoCodec;
        s.audio = this.audio;
        s.audioCodec = this.audioCodec;
        s.stayAwake = this.stayAwake;
        s.turnScreenOff = this.turnScreenOff;
        s.antiJitter = this.antiJitter;
        s.tapDeadzoneDp = this.tapDeadzoneDp;
        s.autoShowPatternGuide = this.autoShowPatternGuide;
        s.audioSource = normalizeAudioSource(this.audioSource);
        s.autoReconnect = this.autoReconnect;
        s.privacyPauseOnBackground = this.privacyPauseOnBackground;
        s.uhidKeyboard = this.uhidKeyboard;
        s.notificationSync = this.notificationSync;
        s.agentBridgeEnabled = this.agentBridgeEnabled;
        s.agentBridgePort = normalizeAgentBridgePort(this.agentBridgePort);
        s.adaptiveQualityHint = this.adaptiveQualityHint;
        return s;
    }

    public JSONObject toJson() throws JSONException {
        JSONObject o = new JSONObject();
        o.put("maxSize", maxSize);
        o.put("maxFps", maxFps);
        o.put("bitRateMbps", bitRateMbps);
        o.put("videoCodec", videoCodec);
        o.put("audio", audio);
        o.put("audioCodec", audioCodec);
        o.put("stayAwake", stayAwake);
        o.put("turnScreenOff", turnScreenOff);
        o.put("antiJitter", antiJitter);
        o.put("tapDeadzoneDp", tapDeadzoneDp);
        o.put("autoShowPatternGuide", autoShowPatternGuide);
        o.put("audioSource", normalizeAudioSource(audioSource));
        o.put("autoReconnect", autoReconnect);
        o.put("privacyPauseOnBackground", privacyPauseOnBackground);
        o.put("uhidKeyboard", uhidKeyboard);
        o.put("notificationSync", notificationSync);
        o.put("agentBridgeEnabled", agentBridgeEnabled);
        o.put("agentBridgePort", normalizeAgentBridgePort(agentBridgePort));
        o.put("adaptiveQualityHint", adaptiveQualityHint);
        return o;
    }

    public static MirrorSettings fromJson(JSONObject o) {
        MirrorSettings s = new MirrorSettings();
        if (o == null) return s;

        int ms = o.optInt("maxSize", s.maxSize);
        if (ms == 720 || ms == 1080 || ms == 1280 || ms == 1600) {
            s.maxSize = ms;
        }
        int fps = o.optInt("maxFps", s.maxFps);
        if (fps == 30 || fps == 60 || fps == 90 || fps == 120) {
            s.maxFps = fps;
        }
        s.bitRateMbps = Math.max(2, Math.min(20, o.optInt("bitRateMbps", s.bitRateMbps)));

        String vc = o.optString("videoCodec", s.videoCodec);
        s.videoCodec = "h265".equals(vc) ? "h265" : "h264";

        s.audio = o.optBoolean("audio", s.audio);
        String ac = o.optString("audioCodec", s.audioCodec);
        s.audioCodec = "raw".equals(ac) ? "raw" : "opus";

        s.stayAwake = o.optBoolean("stayAwake", s.stayAwake);
        s.turnScreenOff = o.optBoolean("turnScreenOff", s.turnScreenOff);
        s.antiJitter = o.optBoolean("antiJitter", s.antiJitter);
        s.tapDeadzoneDp = Math.max(0, Math.min(14, o.optInt("tapDeadzoneDp", s.tapDeadzoneDp)));
        s.autoShowPatternGuide = o.optBoolean("autoShowPatternGuide", s.autoShowPatternGuide);

        s.audioSource = normalizeAudioSource(o.optString("audioSource", s.audioSource));
        s.autoReconnect = o.optBoolean("autoReconnect", s.autoReconnect);
        s.privacyPauseOnBackground = o.optBoolean("privacyPauseOnBackground", s.privacyPauseOnBackground);
        s.uhidKeyboard = o.optBoolean("uhidKeyboard", s.uhidKeyboard);
        s.notificationSync = o.optBoolean("notificationSync", s.notificationSync);
        s.agentBridgeEnabled = o.optBoolean("agentBridgeEnabled", s.agentBridgeEnabled);
        s.agentBridgePort = normalizeAgentBridgePort(o.optInt("agentBridgePort", s.agentBridgePort));
        s.adaptiveQualityHint = o.optBoolean("adaptiveQualityHint", s.adaptiveQualityHint);
        return s;
    }

    private static String normalizeAudioSource(String raw) {
        if ("mic".equals(raw) || "playback".equals(raw)) {
            return raw;
        }
        return "output";
    }

    private static int normalizeAgentBridgePort(int port) {
        return (port >= 1024 && port <= 65535) ? port : 18765;
    }
}
