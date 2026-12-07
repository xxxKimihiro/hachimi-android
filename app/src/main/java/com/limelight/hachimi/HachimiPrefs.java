package com.limelight.hachimi;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Build;

import java.util.UUID;

/**
 * Persistent configuration store for Hachimi signaling and privacy curtain preferences.
 */
public final class HachimiPrefs {
    private static final String PREF_NAME = "hachimi_prefs";

    private static final String KEY_SIGNALING_URL = "signaling_url";
    private static final String KEY_USER_ID = "user_id";
    private static final String KEY_USERNAME = "username";
    private static final String KEY_ACCESS_TOKEN = "access_token";
    private static final String KEY_DEVICE_ID = "device_id";
    private static final String KEY_DEVICE_NAME = "device_name";
    private static final String KEY_CURTAIN_MODE = "curtain_mode";
    private static final String KEY_WALLPAPER_PATH = "wallpaper_path";
    private static final String KEY_CUSTOM_BACKUP_PEERS = "custom_backup_peers";

    private final SharedPreferences prefs;

    public HachimiPrefs(Context context) {
        this.prefs = context.getApplicationContext().getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE);
    }

    public String getSignalingUrl() {
        return prefs.getString(KEY_SIGNALING_URL, "").trim();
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
