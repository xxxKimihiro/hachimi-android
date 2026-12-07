package com.limelight.hachimi;

import com.google.gson.annotations.SerializedName;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.List;
import java.util.Locale;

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

    /**
     * Derive a deterministic 64-hex-char host control token from (roomName, roomSecret).
     * Byte-identical to Rust `hachimi_protocol::derive_room_control_token`:
     * SHA-256("hachimi-room-v1:" + roomName.trim() + ":" + roomSecret.trim()).
     */
    public static String deriveRoomControlToken(String roomName, String roomSecret) {
        String name = roomName == null ? "" : roomName.trim();
        String secret = roomSecret == null ? "" : roomSecret.trim();
        String input = "hachimi-room-v1:" + name + ":" + secret;
        return sha256Hex(input);
    }

    /**
     * Derive a deterministic private virtual IP in 10.144.<1..250>.<2..254> from deviceId.
     * Byte-identical to Rust `hachimi_protocol::derive_room_virtual_ip`:
     * SHA-256("hachimi-vip-v1:" + deviceId.trim()) first two unsigned bytes.
     */
    public static String deriveRoomVirtualIp(String deviceId) {
        String id = deviceId == null ? "" : deviceId.trim();
        byte[] digest = sha256Bytes("hachimi-vip-v1:" + id);
        int b0 = digest[0] & 0xFF;
        int b1 = digest[1] & 0xFF;
        int octet3 = (b0 % 250) + 1;
        int octet4 = (b1 % 253) + 2;
        return "10.144." + octet3 + "." + octet4;
    }

    /**
     * Encode a shareable room invite string: `hachimi://<room_name>:<room_secret>`.
     */
    public static String encodeRoomInvite(String roomName, String roomSecret) {
        return encodeRoomInvite(roomName, roomSecret, null);
    }

    /**
     * Encode a shareable room invite string, optionally with `#<target_virtual_ip>`.
     */
    public static String encodeRoomInvite(String roomName, String roomSecret, String targetVirtualIp) {
        String name = roomName == null ? "" : roomName.trim();
        String secret = roomSecret == null ? "" : roomSecret.trim();
        String base = "hachimi://" + name + ":" + secret;
        String target = targetVirtualIp == null ? "" : stripCidr(targetVirtualIp);
        if (!target.isEmpty()) {
            return base + "#" + target;
        }
        return base;
    }

    /**
     * Parse a shareable room invite string:
     * - `hachimi://<room_name>:<room_secret>`
     * - `hachimi://<room_name>:<room_secret>#<target_virtual_ip>`
     * - `<room_name>:<room_secret>` (with optional `#<target_virtual_ip>`)
     */
    public static RoomInvite parseRoomInvite(String raw) {
        if (raw == null || raw.trim().isEmpty()) {
            throw new IllegalArgumentException("房间口令不能为空");
        }
        String trimmed = raw.trim();
        String body = trimmed;
        if (body.toLowerCase(Locale.ROOT).startsWith("hachimi://")) {
            body = body.substring("hachimi://".length());
        }

        String targetVirtualIp = "";
        int hashIdx = body.indexOf('#');
        if (hashIdx >= 0) {
            targetVirtualIp = stripCidr(body.substring(hashIdx + 1));
            while (targetVirtualIp.endsWith("/")) {
                targetVirtualIp = targetVirtualIp.substring(0, targetVirtualIp.length() - 1).trim();
            }
            if (!targetVirtualIp.isEmpty() && !isValidIpv4(targetVirtualIp)) {
                throw new IllegalArgumentException("口令中的目标虚拟 IP 格式无效: " + targetVirtualIp);
            }
            body = body.substring(0, hashIdx);
        }

        int queryIdx = body.indexOf('?');
        if (queryIdx >= 0) {
            body = body.substring(0, queryIdx);
        }
        while (body.startsWith("/")) {
            body = body.substring(1);
        }
        while (body.endsWith("/")) {
            body = body.substring(0, body.length() - 1);
        }

        int colonIdx = body.indexOf(':');
        if (colonIdx < 0) {
            throw new IllegalArgumentException("房间口令格式无效，应为 hachimi://<房间名>:<密钥>");
        }
        String name = body.substring(0, colonIdx).trim();
        String secret = body.substring(colonIdx + 1).trim();
        if (name.isEmpty() || secret.length() < 6) {
            throw new IllegalArgumentException("房间名不能为空且密钥长度至少 6 位");
        }
        if (containsWhitespace(name) || containsWhitespace(secret)) {
            throw new IllegalArgumentException("房间名和密钥不能包含空白字符");
        }
        return new RoomInvite(name, secret, targetVirtualIp);
    }

    public static String stripCidr(String raw) {
        if (raw == null) {
            return "";
        }
        int slashIdx = raw.indexOf('/');
        String ip = slashIdx >= 0 ? raw.substring(0, slashIdx) : raw;
        return ip.trim();
    }

    private static boolean containsWhitespace(String s) {
        for (int i = 0; i < s.length(); i++) {
            if (Character.isWhitespace(s.charAt(i))) {
                return true;
            }
        }
        return false;
    }

    private static boolean isValidIpv4(String ip) {
        String[] parts = ip.split("\\.", -1);
        if (parts.length != 4) {
            return false;
        }
        for (String part : parts) {
            if (part.isEmpty() || part.length() > 3) {
                return false;
            }
            for (int i = 0; i < part.length(); i++) {
                if (!Character.isDigit(part.charAt(i))) {
                    return false;
                }
            }
            int val = Integer.parseInt(part);
            if (val < 0 || val > 255) {
                return false;
            }
        }
        return true;
    }

    private static byte[] sha256Bytes(String input) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            return md.digest(input.getBytes(StandardCharsets.UTF_8));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    private static String sha256Hex(String input) {
        byte[] digest = sha256Bytes(input);
        StringBuilder sb = new StringBuilder(digest.length * 2);
        for (byte b : digest) {
            int v = b & 0xFF;
            if (v < 16) {
                sb.append('0');
            }
            sb.append(Integer.toHexString(v));
        }
        return sb.toString();
    }

    public static final class RoomInvite {
        public final String roomName;
        public final String roomSecret;
        public final String targetVirtualIp;

        public RoomInvite(String roomName, String roomSecret, String targetVirtualIp) {
            this.roomName = roomName;
            this.roomSecret = roomSecret;
            this.targetVirtualIp = targetVirtualIp == null ? "" : targetVirtualIp;
        }

        public boolean hasTargetVirtualIp() {
            return !targetVirtualIp.isEmpty();
        }
    }

    public static final class RoomPeerInfo {
        public static final String TUNNEL_P2P_UDP = "p2p_udp";
        public static final String TUNNEL_RELAY_TCP = "relay_tcp";
        public static final String TUNNEL_CONNECTING = "connecting";

        @SerializedName("hostname")
        public String hostname;

        @SerializedName("virtual_ip")
        public String virtualIp;

        @SerializedName("online")
        public boolean online;

        @SerializedName("tunnel")
        public String tunnel;

        @SerializedName("rtt_ms")
        public Float rttMs;

        @SerializedName("packet_loss_pct")
        public Float packetLossPct;

        @SerializedName("last_seen_unix")
        public long lastSeenUnix;
    }

    public static final class CachedRoomHost {
        @SerializedName("hostname")
        public String hostname;

        @SerializedName("virtual_ip")
        public String virtualIp;

        @SerializedName("last_seen_unix")
        public long lastSeenUnix;

        public CachedRoomHost() {
        }

        public CachedRoomHost(String hostname, String virtualIp, long lastSeenUnix) {
            this.hostname = hostname;
            this.virtualIp = virtualIp;
            this.lastSeenUnix = lastSeenUnix;
        }
    }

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
