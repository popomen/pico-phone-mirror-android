package com.picomirror.storage;

import android.content.Context;
import android.content.SharedPreferences;

import org.json.JSONArray;
import org.json.JSONObject;

import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * SharedPreferences-backed JSON persistence for saved devices, streaming settings,
 * quick-connect endpoint history, and 3x3 pattern guide calibration.
 */
public final class DeviceStore {
    public static final String DEFAULT_QUICK_ENDPOINT = "";
    public static final float DEFAULT_PATTERN_Y_PCT = 55.6f;
    public static final float DEFAULT_PATTERN_SIZE_PCT = 80.0f;

    private static final String PREFS_NAME = "picophone_mirror_store_v1";
    private static final String KEY_PROFILES = "profiles_json";
    private static final String KEY_SETTINGS = "settings_json";
    private static final String KEY_LAST_ENDPOINT = "last_endpoint";
    private static final String KEY_PATTERN_Y = "pattern_y_pct";
    private static final String KEY_PATTERN_SIZE = "pattern_size_pct";
    private static final String KEY_PATTERN_CUSTOMIZED = "pattern_customized";
    private static final String KEY_AGENT_TOKEN = "agent_bridge_token";
    private static final String KEY_PINNED_APPS = "pinned_apps_json";

    private static final char[] HEX_CHARS = "0123456789abcdef".toCharArray();

    private final SharedPreferences prefs;

    public DeviceStore(Context context) {
        this.prefs = context.getApplicationContext()
                .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
    }

    public List<DeviceProfile> loadProfiles() {
        List<DeviceProfile> list = new ArrayList<>();
        String raw = prefs.getString(KEY_PROFILES, "");
        if (raw == null || raw.isEmpty()) {
            return list;
        }
        try {
            JSONArray arr = new JSONArray(raw);
            for (int i = 0; i < arr.length(); i++) {
                DeviceProfile p = DeviceProfile.fromJson(arr.optJSONObject(i));
                if (p != null) {
                    list.add(p);
                }
            }
        } catch (Exception ignored) {
            // Fall back to empty list on corrupt JSON
        }
        Collections.sort(list, Comparator.comparingLong((DeviceProfile p) -> p.lastConnectedAt).reversed());
        return list;
    }

    public void saveProfiles(List<DeviceProfile> profiles) {
        JSONArray arr = new JSONArray();
        if (profiles != null) {
            for (DeviceProfile p : profiles) {
                try {
                    arr.put(p.toJson());
                } catch (Exception ignored) {
                }
            }
        }
        prefs.edit().putString(KEY_PROFILES, arr.toString()).apply();
    }

    public DeviceProfile upsertProfile(String host, int port, String alias, String model) {
        List<DeviceProfile> list = loadProfiles();
        String cleanHost = host == null ? "" : host.trim();
        int cleanPort = (port >= 1 && port <= 65535) ? port : 5555;
        String cleanAlias = alias == null ? "" : alias.trim();
        String cleanModel = model == null ? "" : model.trim();
        long now = System.currentTimeMillis();

        DeviceProfile matched = null;
        for (DeviceProfile p : list) {
            if (p.host.equalsIgnoreCase(cleanHost) && p.port == cleanPort) {
                matched = p;
                break;
            }
        }
        if (matched == null) {
            matched = new DeviceProfile("", cleanAlias, cleanHost, cleanPort, cleanModel, now);
            list.add(0, matched);
        } else {
            if (!cleanAlias.isEmpty()) matched.name = cleanAlias;
            if (!cleanModel.isEmpty()) matched.model = cleanModel;
            matched.lastConnectedAt = now;
        }
        saveProfiles(list);
        setLastEndpoint(matched.getEndpoint());
        return matched;
    }

    public void deleteProfile(String id) {
        if (id == null || id.isEmpty()) return;
        List<DeviceProfile> list = loadProfiles();
        list.removeIf(p -> id.equals(p.id));
        saveProfiles(list);
    }

    public void renameProfile(String id, String newName) {
        if (id == null || id.isEmpty()) return;
        List<DeviceProfile> list = loadProfiles();
        for (DeviceProfile p : list) {
            if (id.equals(p.id)) {
                p.name = newName == null ? "" : newName.trim();
                break;
            }
        }
        saveProfiles(list);
    }

    public MirrorSettings loadSettings() {
        String raw = prefs.getString(KEY_SETTINGS, "");
        if (raw == null || raw.isEmpty()) {
            return new MirrorSettings();
        }
        try {
            return MirrorSettings.fromJson(new JSONObject(raw));
        } catch (Exception ignored) {
            return new MirrorSettings();
        }
    }

    public void saveSettings(MirrorSettings settings) {
        if (settings == null) return;
        try {
            prefs.edit().putString(KEY_SETTINGS, settings.toJson().toString()).apply();
        } catch (Exception ignored) {
        }
    }

    public String getLastEndpoint() {
        String saved = prefs.getString(KEY_LAST_ENDPOINT, "");
        if (saved == null || saved.trim().isEmpty()) {
            return DEFAULT_QUICK_ENDPOINT;
        }
        return saved.trim();
    }

    public void setLastEndpoint(String endpoint) {
        if (endpoint == null || endpoint.trim().isEmpty()) return;
        prefs.edit().putString(KEY_LAST_ENDPOINT, endpoint.trim()).apply();
    }

    public float getPatternYPct() {
        return prefs.getFloat(KEY_PATTERN_Y, DEFAULT_PATTERN_Y_PCT);
    }

    public float getPatternSizePct() {
        return prefs.getFloat(KEY_PATTERN_SIZE, DEFAULT_PATTERN_SIZE_PCT);
    }

    public boolean isPatternCustomized() {
        return prefs.getBoolean(KEY_PATTERN_CUSTOMIZED, false);
    }

    public void savePatternCalibration(float yPct, float sizePct, boolean customized) {
        prefs.edit()
                .putFloat(KEY_PATTERN_Y, yPct)
                .putFloat(KEY_PATTERN_SIZE, sizePct)
                .putBoolean(KEY_PATTERN_CUSTOMIZED, customized)
                .apply();
    }

    public void resetPatternCalibration() {
        prefs.edit()
                .putFloat(KEY_PATTERN_Y, DEFAULT_PATTERN_Y_PCT)
                .putFloat(KEY_PATTERN_SIZE, DEFAULT_PATTERN_SIZE_PCT)
                .putBoolean(KEY_PATTERN_CUSTOMIZED, false)
                .apply();
    }

    public MirrorSettings loadEffectiveSettings(String host, int port) {
        DeviceProfile matched = findProfile(loadProfiles(), host, port);
        if (matched != null && matched.customSettings != null) {
            return matched.customSettings.copy();
        }
        return loadSettings();
    }

    public boolean hasDeviceCustomSettings(String host, int port) {
        DeviceProfile matched = findProfile(loadProfiles(), host, port);
        return matched != null && matched.customSettings != null;
    }

    public void saveDeviceSettings(String host, int port, MirrorSettings custom) {
        String cleanHost = (host == null) ? "" : host.trim();
        if (cleanHost.isEmpty()) {
            return;
        }
        int cleanPort = normalizePort(port);
        List<DeviceProfile> list = loadProfiles();
        DeviceProfile matched = findProfile(list, cleanHost, cleanPort);
        if (matched == null) {
            if (custom == null) {
                return;
            }
            matched = new DeviceProfile("", "", cleanHost, cleanPort, "", System.currentTimeMillis());
            list.add(0, matched);
        }
        matched.customSettings = (custom == null) ? null : custom.copy();
        saveProfiles(list);
    }

    public float getDevicePatternYPct(String host, int port) {
        DeviceProfile matched = findProfile(loadProfiles(), host, port);
        if (matched != null && matched.patternYPct >= 0f) {
            return matched.patternYPct;
        }
        return getPatternYPct();
    }

    public float getDevicePatternSizePct(String host, int port) {
        DeviceProfile matched = findProfile(loadProfiles(), host, port);
        if (matched != null && matched.patternSizePct >= 0f) {
            return matched.patternSizePct;
        }
        return getPatternSizePct();
    }

    public void saveDevicePatternCalibration(String host, int port, float yPct, float sizePct) {
        String cleanHost = (host == null) ? "" : host.trim();
        if (cleanHost.isEmpty()) {
            return;
        }
        int cleanPort = normalizePort(port);
        List<DeviceProfile> list = loadProfiles();
        DeviceProfile matched = findProfile(list, cleanHost, cleanPort);
        if (matched != null) {
            matched.patternYPct = yPct;
            matched.patternSizePct = sizePct;
            saveProfiles(list);
        }
    }

    public synchronized String getOrCreateAgentToken() {
        String existing = prefs.getString(KEY_AGENT_TOKEN, "");
        if (existing != null && existing.length() == 24) {
            return existing;
        }
        byte[] bytes = new byte[12];
        new SecureRandom().nextBytes(bytes);
        char[] hex = new char[24];
        for (int i = 0; i < bytes.length; i++) {
            int v = bytes[i] & 0xFF;
            hex[i * 2] = HEX_CHARS[v >>> 4];
            hex[i * 2 + 1] = HEX_CHARS[v & 0x0F];
        }
        String token = new String(hex);
        prefs.edit().putString(KEY_AGENT_TOKEN, token).apply();
        return token;
    }

    public List<String> loadPinnedApps() {
        List<String> out = new ArrayList<>();
        String raw = prefs.getString(KEY_PINNED_APPS, "");
        if (raw == null || raw.isEmpty()) {
            return out;
        }
        try {
            JSONArray arr = new JSONArray(raw);
            Set<String> seen = new LinkedHashSet<>();
            for (int i = 0; i < arr.length(); i++) {
                String pkg = arr.optString(i, "").trim();
                if (!pkg.isEmpty() && seen.add(pkg)) {
                    out.add(pkg);
                }
            }
        } catch (Exception ignored) {
            // Fall back to empty list on corrupt JSON
        }
        return out;
    }

    public void savePinnedApps(List<String> packages) {
        JSONArray arr = new JSONArray();
        if (packages != null) {
            Set<String> seen = new LinkedHashSet<>();
            for (String pkg : packages) {
                if (pkg == null) continue;
                String clean = pkg.trim();
                if (!clean.isEmpty() && seen.add(clean)) {
                    arr.put(clean);
                }
            }
        }
        prefs.edit().putString(KEY_PINNED_APPS, arr.toString()).apply();
    }

    private static DeviceProfile findProfile(List<DeviceProfile> list, String host, int port) {
        if (list == null || host == null) {
            return null;
        }
        String cleanHost = host.trim();
        if (cleanHost.isEmpty()) {
            return null;
        }
        int cleanPort = normalizePort(port);
        for (DeviceProfile p : list) {
            if (p.host.equalsIgnoreCase(cleanHost) && p.port == cleanPort) {
                return p;
            }
        }
        return null;
    }

    private static int normalizePort(int port) {
        return (port >= 1 && port <= 65535) ? port : 5555;
    }
}
