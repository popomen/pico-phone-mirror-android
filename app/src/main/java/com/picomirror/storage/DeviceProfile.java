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
        return obj;
    }

    public static DeviceProfile fromJson(JSONObject obj) {
        if (obj == null) return null;
        String host = obj.optString("host", "").trim();
        if (host.isEmpty()) return null;
        return new DeviceProfile(
                obj.optString("id", ""),
                obj.optString("name", ""),
                host,
                obj.optInt("port", 5555),
                obj.optString("model", ""),
                obj.optLong("lastConnectedAt", 0L)
        );
    }
}
