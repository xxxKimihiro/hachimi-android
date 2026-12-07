package com.limelight.hachimi;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Build;

import com.google.gson.Gson;
import com.google.gson.reflect.TypeToken;

import java.lang.reflect.Type;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * Persistent configuration store for Hachimi zero-server private room,
 * recent hosts, optional signaling, and privacy curtain preferences.
 */
public final class HachimiPrefs {
    private static final String PREF_NAME = "hachimi_prefs";

    private static final String KEY_ROOM_NAME = "room_name";
    private static final String KEY_ROOM_SECRET = "room_secret";
    private static final String KEY_RECENT_HOSTS = "recent_hosts";
    private static final String KEY_SIGNALING_ENABLED = "signaling_enabled";
    private static final String KEY_SIGNALING_URL = "signaling_url";
    private static final String KEY_USER_ID = "user_id";
    private static final String KEY_USERNAME = "username";
    private static final String KEY_ACCESS_TOKEN = "access_token";
    private static final String KEY_DEVICE_ID = "device_id";
    private static final String KEY_DEVICE_NAME = "device_name";
    private static final String KEY_CURTAIN_MODE = "curtain_mode";
    private static final String KEY_WALLPAPER_PATH = "wallpaper_path";
    private static final String KEY_CUSTOM_BACKUP_PEERS = "custom_backup_peers";

    private static final int MAX_RECENT_HOSTS = 20;

    private final SharedPreferences prefs;
    private final Gson gson = new Gson();
    private final SecureRandom secureRandom = new SecureRandom();

    public HachimiPrefs(Context context) {
        this.prefs = context.getApplicationContext().getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE);
    }

    public synchronized String getRoomName() {
        ensureRoomInitialized();
        return prefs.getString(KEY_ROOM_NAME, "").trim();
    }

    public synchronized String getRoomSecret() {
        ensureRoomInitialized();
        return prefs.getString(KEY_ROOM_SECRET, "").trim();
    }

    public synchronized void setRoomCredentials(String name, String secret) {
        String cleanName = name == null ? "" : name.trim();
        String cleanSecret = secret == null ? "" : secret.trim();
        if (cleanName.isEmpty() || cleanSecret.length() < 6) {
            throw new IllegalArgumentException("房间名不能为空且密钥长度至少 6 位");
        }
        prefs.edit()
                .putString(KEY_ROOM_NAME, cleanName)
                .putString(KEY_ROOM_SECRET, cleanSecret)
                .apply();
    }

    public synchronized HachimiModels.RoomInvite regenerateRoom() {
        String newName = "hc-" + randomHex(4);
        String newSecret = randomHex(12);
        prefs.edit()
                .putString(KEY_ROOM_NAME, newName)
                .putString(KEY_ROOM_SECRET, newSecret)
                .apply();
        return new HachimiModels.RoomInvite(newName, newSecret, "");
    }

    public String getLocalRoomVirtualIp() {
        return HachimiModels.deriveRoomVirtualIp(getDeviceId());
    }

    public synchronized List<HachimiModels.CachedRoomHost> getRecentHosts() {
        String json = prefs.getString(KEY_RECENT_HOSTS, "");
        if (json == null || json.trim().isEmpty()) {
            return new ArrayList<>();
        }
        try {
            Type listType = new TypeToken<List<HachimiModels.CachedRoomHost>>() {}.getType();
            List<HachimiModels.CachedRoomHost> parsed = gson.fromJson(json, listType);
            if (parsed == null) {
                return new ArrayList<>();
            }
            List<HachimiModels.CachedRoomHost> clean = new ArrayList<>();
            for (HachimiModels.CachedRoomHost host : parsed) {
                if (host != null && host.virtualIp != null && !host.virtualIp.trim().isEmpty()) {
                    clean.add(host);
                }
            }
            return clean;
        } catch (Exception ignored) {
            return new ArrayList<>();
        }
    }

    public synchronized void saveRecentHost(String hostname, String virtualIp) {
        String cleanIp = HachimiModels.stripCidr(virtualIp);
        if (cleanIp.isEmpty()) {
            return;
        }
        String cleanName = hostname == null ? "" : hostname.trim();
        if (cleanName.isEmpty()) {
            cleanName = cleanIp;
        }

        List<HachimiModels.CachedRoomHost> current = getRecentHosts();
        List<HachimiModels.CachedRoomHost> updated = new ArrayList<>();
        updated.add(new HachimiModels.CachedRoomHost(
                cleanName,
                cleanIp,
                System.currentTimeMillis() / 1000L
        ));
        for (HachimiModels.CachedRoomHost item : current) {
            if (!cleanIp.equals(HachimiModels.stripCidr(item.virtualIp))) {
                updated.add(item);
                if (updated.size() >= MAX_RECENT_HOSTS) {
                    break;
                }
            }
        }
        prefs.edit().putString(KEY_RECENT_HOSTS, gson.toJson(updated)).apply();
    }

    public synchronized void removeRecentHost(String virtualIp) {
        String cleanIp = HachimiModels.stripCidr(virtualIp);
        if (cleanIp.isEmpty()) {
            return;
        }
        List<HachimiModels.CachedRoomHost> current = getRecentHosts();
        List<HachimiModels.CachedRoomHost> updated = new ArrayList<>();
        for (HachimiModels.CachedRoomHost item : current) {
            if (!cleanIp.equals(HachimiModels.stripCidr(item.virtualIp))) {
                updated.add(item);
            }
        }
        prefs.edit().putString(KEY_RECENT_HOSTS, gson.toJson(updated)).apply();
    }

    public boolean isSignalingEnabled() {
        return prefs.getBoolean(KEY_SIGNALING_ENABLED, false);
    }

    public void setSignalingEnabled(boolean enabled) {
        prefs.edit().putBoolean(KEY_SIGNALING_ENABLED, enabled).apply();
    }

    public String getSignalingUrl() {
        return prefs.getString(KEY_SIGNALING_URL, "").trim();
    }

    private void ensureRoomInitialized() {
        String name = prefs.getString(KEY_ROOM_NAME, "");
        String secret = prefs.getString(KEY_ROOM_SECRET, "");
        boolean needName = name == null || name.trim().isEmpty();
        boolean needSecret = secret == null || secret.trim().isEmpty();
        if (needName || needSecret) {
            SharedPreferences.Editor editor = prefs.edit();
            if (needName) {
                editor.putString(KEY_ROOM_NAME, "hc-" + randomHex(4));
            }
            if (needSecret) {
                editor.putString(KEY_ROOM_SECRET, randomHex(12));
            }
            editor.apply();
        }
    }

    private String randomHex(int byteCount) {
        byte[] bytes = new byte[byteCount];
        secureRandom.nextBytes(bytes);
        StringBuilder sb = new StringBuilder(byteCount * 2);
        for (byte b : bytes) {
            int v = b & 0xFF;
            if (v < 16) {
                sb.append('0');
            }
            sb.append(Integer.toHexString(v));
        }
        return sb.toString();
    }

    public void setSignalingUrl(String url) {
        String normalized = url == null ? "" : url.trim();
        while (normalized.endsWith("/")) {
            normalized = normalized.substring(0, normalized.length() - 1);
        }
        prefs.edit().putString(KEY_SIGNALING_URL, normalized).apply();
    }

    public String getUserId() {
        return prefs.getString(KEY_USER_ID, "");
    }

    public void setUserId(String userId) {
        prefs.edit().putString(KEY_USER_ID, userId == null ? "" : userId).apply();
    }

    public String getUsername() {
        return prefs.getString(KEY_USERNAME, "");
    }

    public void setUsername(String username) {
        prefs.edit().putString(KEY_USERNAME, username == null ? "" : username).apply();
    }

    public String getAccessToken() {
        return prefs.getString(KEY_ACCESS_TOKEN, "");
    }

    public void setAccessToken(String accessToken) {
        prefs.edit().putString(KEY_ACCESS_TOKEN, accessToken == null ? "" : accessToken).apply();
    }

    public boolean isLoggedIn() {
        return !getUserId().trim().isEmpty() && !getAccessToken().trim().isEmpty();
    }

    public void saveAuth(HachimiModels.AuthResponse auth) {
        prefs.edit()
                .putString(KEY_USER_ID, auth.userId == null ? "" : auth.userId)
                .putString(KEY_USERNAME, auth.username == null ? "" : auth.username)
                .putString(KEY_ACCESS_TOKEN, auth.accessToken == null ? "" : auth.accessToken)
                .apply();
    }

    public void clearAuth() {
        prefs.edit()
                .remove(KEY_USER_ID)
                .remove(KEY_USERNAME)
                .remove(KEY_ACCESS_TOKEN)
                .apply();
    }

    public synchronized String getDeviceId() {
        String id = prefs.getString(KEY_DEVICE_ID, "");
        if (id == null || id.trim().isEmpty()) {
            id = UUID.randomUUID().toString();
            prefs.edit().putString(KEY_DEVICE_ID, id).apply();
        }
        return id;
    }

    public String getDeviceName() {
        String saved = prefs.getString(KEY_DEVICE_NAME, "");
        if (saved != null && !saved.trim().isEmpty()) {
            return saved.trim();
        }
        String manufacturer = Build.MANUFACTURER == null ? "" : Build.MANUFACTURER.trim();
        String model = Build.MODEL == null ? "Android" : Build.MODEL.trim();
        String combined = manufacturer.isEmpty() || model.toLowerCase().startsWith(manufacturer.toLowerCase())
                ? model
                : manufacturer + " " + model;
        if (combined.length() > 40) {
            combined = combined.substring(0, 40);
        }
        return combined;
    }

    public void setDeviceName(String deviceName) {
        prefs.edit().putString(KEY_DEVICE_NAME, deviceName == null ? "" : deviceName.trim()).apply();
    }

    public String getCurtainMode() {
        String mode = prefs.getString(KEY_CURTAIN_MODE, HachimiModels.CurtainConfig.MODE_VIRTUAL_DISPLAY_BLACKOUT);
        if (HachimiModels.CurtainConfig.MODE_OFF.equals(mode)
                || HachimiModels.CurtainConfig.MODE_WALLPAPER_OVERLAY.equals(mode)
                || HachimiModels.CurtainConfig.MODE_VIRTUAL_DISPLAY_BLACKOUT.equals(mode)) {
            return mode;
        }
        return HachimiModels.CurtainConfig.MODE_VIRTUAL_DISPLAY_BLACKOUT;
    }

    public void setCurtainMode(String mode) {
        prefs.edit().putString(KEY_CURTAIN_MODE, mode).apply();
    }

    public String getWallpaperPath() {
        return prefs.getString(KEY_WALLPAPER_PATH, "").trim();
    }

    public void setWallpaperPath(String path) {
        prefs.edit().putString(KEY_WALLPAPER_PATH, path == null ? "" : path.trim()).apply();
    }

    public String getCustomBackupPeers() {
        return prefs.getString(KEY_CUSTOM_BACKUP_PEERS, "").trim();
    }

    public void setCustomBackupPeers(String raw) {
        prefs.edit().putString(KEY_CUSTOM_BACKUP_PEERS, raw == null ? "" : raw.trim()).apply();
    }

    public HachimiModels.CurtainConfig buildCurtainConfig() {
        String mode = getCurtainMode();
        if (HachimiModels.CurtainConfig.MODE_OFF.equals(mode)) {
            return HachimiModels.CurtainConfig.off();
        }
        if (HachimiModels.CurtainConfig.MODE_WALLPAPER_OVERLAY.equals(mode)) {
            return HachimiModels.CurtainConfig.wallpaperOverlay(getWallpaperPath(), true);
        }
        return HachimiModels.CurtainConfig.virtualDisplayBlackout();
    }
}
