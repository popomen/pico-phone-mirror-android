package com.picomirror.storage;

import org.json.JSONException;
import org.json.JSONObject;

import java.util.UUID;

/**
 * Saved Android phone connection profile.
 */
public final class DeviceProfile {
    public final String id;
    public String name;
    public String host;
    public int port;
    public String model;
    public long lastConnectedAt;
    public MirrorSettings customSettings; // nullable; null means inherit global settings
    public float patternYPct = -1f;       // < 0 means inherit global default
    public float patternSizePct = -1f;    // < 0 means inherit global default

    public DeviceProfile(String id, String name, String host, int port, String model, long lastConnectedAt) {
        this.id = (id == null || id.isEmpty()) ? UUID.randomUUID().toString() : id;
        this.name = name == null ? "" : name.trim();
        this.host = host == null ? "" : host.trim();
        this.port = (port >= 1 && port <= 65535) ? port : 5555;
        this.model = model == null ? "" : model.trim();
        this.lastConnectedAt = lastConnectedAt;
    }

    public String getEndpoint() {
        return host + ":" + port;
    }

    public String getDisplayName() {
        if (!name.isEmpty()) return name;
        if (!model.isEmpty()) return model;
        return getEndpoint();
    }

    public JSONObject toJson() throws JSONException {
        JSONObject obj = new JSONObject();
        obj.put("id", id);
        obj.put("name", name);
        obj.put("host", host);
        obj.put("port", port);
        obj.put("model", model);
        obj.put("lastConnectedAt", lastConnectedAt);
        if (customSettings != null) {
            obj.put("customSettings", customSettings.toJson());
        }
        if (patternYPct >= 0f) {
            obj.put("patternYPct", (double) patternYPct);
        }
        if (patternSizePct >= 0f) {
            obj.put("patternSizePct", (double) patternSizePct);
        }
        return obj;
    }

    public static DeviceProfile fromJson(JSONObject obj) {
        if (obj == null) return null;
        String host = obj.optString("host", "").trim();
        if (host.isEmpty()) return null;
        DeviceProfile profile = new DeviceProfile(
                obj.optString("id", ""),
                obj.optString("name", ""),
                host,
                obj.optInt("port", 5555),
                obj.optString("model", ""),
                obj.optLong("lastConnectedAt", 0L)
        );
        JSONObject customObj = obj.optJSONObject("customSettings");
        if (customObj != null) {
            profile.customSettings = MirrorSettings.fromJson(customObj);
        }
        double py = obj.optDouble("patternYPct", -1.0);
        if (!Double.isNaN(py) && py >= 0.0) {
            profile.patternYPct = (float) py;
        }
        double ps = obj.optDouble("patternSizePct", -1.0);
        if (!Double.isNaN(ps) && ps >= 0.0) {
            profile.patternSizePct = (float) ps;
        }
        return profile;
    }
}
