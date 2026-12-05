package com.limelight.hachimi;

import com.google.gson.annotations.SerializedName;

import java.util.List;

/**
 * Pure Java DTOs aligned strictly with hachimi-protocol.
 * All IDs, pair_code, passcode, and PIN fields are Strings (never numeric).
 */
public final class HachimiModels {

    private HachimiModels() {
    }

    public static final int DEFAULT_HOST_CONTROL_PORT = 48100;
    public static final int DEFAULT_SUNSHINE_BASE_PORT = 47989;
    public static final int DEFAULT_EASYTIER_RPC_PORT = 15888;

    public static final class SunshinePortBlock {
        public final int basePort;

        public SunshinePortBlock(int basePort) {
            this.basePort = basePort;
        }

        public int httpsPort() {
            return basePort - 5;
        }

        public int httpPort() {
            return basePort;
        }

        public int webAdminPort() {
            return basePort + 1;
        }

        public int rtspPort() {
            return basePort + 21;
        }

        public int videoUdpPort() {
            return basePort + 9;
        }

        public int controlUdpPort() {
            return basePort + 10;
        }

        public int audioUdpPort() {
            return basePort + 11;
        }

        public int micUdpPort() {
            return basePort + 13;
        }

        public int[] streamTcpPorts() {
            return new int[]{httpsPort(), httpPort(), rtspPort()};
        }

        public int[] streamUdpPorts() {
            return new int[]{videoUdpPort(), controlUdpPort(), audioUdpPort(), micUdpPort(), rtspPort()};
        }

        public boolean containsPort(int port) {
            if (port == webAdminPort()) {
                return true;
            }
            for (int p : streamTcpPorts()) {
                if (p == port) {
                    return true;
                }
            }
            for (int p : streamUdpPorts()) {
                if (p == port) {
                    return true;
                }
            }
            return false;
        }
    }

    public static final class RelayPeer {
        @SerializedName("uri")
        public String uri;

        @SerializedName("region")
        public String region;
    }

    public static final class DeviceSummary {
        @SerializedName("device_id")
        public String deviceId;

        @SerializedName("user_id")
        public String userId;

        @SerializedName("name")
        public String name;

        @SerializedName("os")
        public String os;

        @SerializedName("role")
        public String role;

        @SerializedName("online")
        public boolean online;

        @SerializedName("last_seen_unix")
        public long lastSeenUnix;

        @SerializedName("supports_virtual_display")
        public boolean supportsVirtualDisplay;

        @SerializedName("supports_wallpaper_curtain")
        public boolean supportsWallpaperCurtain;
    }

    public static final class EasyTierGrant {
        @SerializedName("session_id")
        public String sessionId;

        @SerializedName("network_name")
        public String networkName;

        @SerializedName("network_secret")
        public String networkSecret;

        @SerializedName("controller_virtual_ip")
        public String controllerVirtualIp;

        @SerializedName("host_virtual_ip")
        public String hostVirtualIp;

        @SerializedName("relays")
        public List<RelayPeer> relays;

        @SerializedName("stun_servers")
        public List<String> stunServers;

        @SerializedName("expires_at_unix")
        public long expiresAtUnix;
    }

    public static final class CurtainConfig {
        public static final String MODE_OFF = "off";
        public static final String MODE_VIRTUAL_DISPLAY_BLACKOUT = "virtual_display_blackout";
        public static final String MODE_WALLPAPER_OVERLAY = "wallpaper_overlay";

        @SerializedName("mode")
        public String mode;

        @SerializedName("image_path")
        public String imagePath;

        @SerializedName("lock_local_input")
        public Boolean lockLocalInput;

        public static CurtainConfig off() {
            CurtainConfig cfg = new CurtainConfig();
            cfg.mode = MODE_OFF;
            return cfg;
        }

        public static CurtainConfig virtualDisplayBlackout() {
            CurtainConfig cfg = new CurtainConfig();
            cfg.mode = MODE_VIRTUAL_DISPLAY_BLACKOUT;
            return cfg;
        }

        public static CurtainConfig wallpaperOverlay(String imagePath, boolean lockLocalInput) {
            CurtainConfig cfg = new CurtainConfig();
            cfg.mode = MODE_WALLPAPER_OVERLAY;
            cfg.imagePath = imagePath == null ? "" : imagePath;
            cfg.lockLocalInput = lockLocalInput;
            return cfg;
        }
    }

    public static final class AuthCredentialsRequest {
        @SerializedName("username")
        public String username;

        @SerializedName("password")
        public String password;

        public AuthCredentialsRequest(String username, String password) {
            this.username = username;
            this.password = password;
        }
    }

    public static final class AuthResponse {
        @SerializedName("user_id")
        public String userId;

        @SerializedName("username")
        public String username;

        @SerializedName("access_token")
        public String accessToken;

        @SerializedName("expires_at_unix")
        public long expiresAtUnix;
    }

    public static final class CreateSessionRequest {
        @SerializedName("requester_device_id")
        public String requesterDeviceId;

        @SerializedName("target_device_id")
        public String targetDeviceId;

        @SerializedName("curtain")
        public CurtainConfig curtain;

        public CreateSessionRequest(String requesterDeviceId, String targetDeviceId, CurtainConfig curtain) {
            this.requesterDeviceId = requesterDeviceId;
            this.targetDeviceId = targetDeviceId;
            this.curtain = curtain;
        }
    }

    public static final class CreateSessionResponse {
        @SerializedName("grant")
        public EasyTierGrant grant;

        @SerializedName("control_token")
        public String controlToken;

        @SerializedName("host_control_port")
        public int hostControlPort;
    }

    public static final class PairCodeResponse {
        @SerializedName("pair_code")
        public String pairCode;

        @SerializedName("passcode")
        public String passcode;

        @SerializedName("expires_at_unix")
        public long expiresAtUnix;
    }

    public static final class RedeemPairCodeRequest {
        @SerializedName("requester_device_id")
        public String requesterDeviceId;

        @SerializedName("pair_code")
        public String pairCode;

        @SerializedName("passcode")
        public String passcode;

        @SerializedName("curtain")
        public CurtainConfig curtain;

        public RedeemPairCodeRequest(String requesterDeviceId, String pairCode, String passcode, CurtainConfig curtain) {
            this.requesterDeviceId = requesterDeviceId;
            this.pairCode = pairCode;
            this.passcode = passcode;
            this.curtain = curtain;
        }
    }

    public static final class HostControlCommand {
        @SerializedName("type")
        public String type;

        @SerializedName("session_id")
        public String sessionId;

        @SerializedName("pin")
        public String pin;

        @SerializedName("client_name")
        public String clientName;

        @SerializedName("config")
        public CurtainConfig config;

        public static HostControlCommand approvePairingPin(String sessionId, String pin, String clientName) {
            HostControlCommand cmd = new HostControlCommand();
            cmd.type = "approve_pairing_pin";
            cmd.sessionId = sessionId;
            cmd.pin = pin;
            cmd.clientName = clientName;
            return cmd;
        }

        public static HostControlCommand setCurtain(String sessionId, CurtainConfig config) {
            HostControlCommand cmd = new HostControlCommand();
            cmd.type = "set_curtain";
            cmd.sessionId = sessionId;
            cmd.config = config;
            return cmd;
        }

        public static HostControlCommand heartbeat(String sessionId) {
            HostControlCommand cmd = new HostControlCommand();
            cmd.type = "heartbeat";
            cmd.sessionId = sessionId;
            return cmd;
        }

        public static HostControlCommand getStatus(String sessionId) {
            HostControlCommand cmd = new HostControlCommand();
            cmd.type = "get_status";
            cmd.sessionId = sessionId;
            return cmd;
        }

        public static HostControlCommand endSession(String sessionId) {
            HostControlCommand cmd = new HostControlCommand();
            cmd.type = "end_session";
            cmd.sessionId = sessionId;
            return cmd;
        }
    }

    public static final class HostControlEnvelope {
        @SerializedName("token")
        public String token;

        @SerializedName("command")
        public HostControlCommand command;

        public HostControlEnvelope(String token, HostControlCommand command) {
            this.token = token;
            this.command = command;
        }
    }

    public static final class HostStatus {
        @SerializedName("sunshine_running")
        public boolean sunshineRunning;

        @SerializedName("curtain_active")
        public boolean curtainActive;

        @SerializedName("active_session_id")
        public String activeSessionId;
    }

    public static final class HostControlResponse {
        @SerializedName("ok")
        public boolean ok;

        @SerializedName("message")
        public String message;

        @SerializedName("status")
        public HostStatus status;
    }
}
