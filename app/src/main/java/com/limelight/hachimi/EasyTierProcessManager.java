package com.limelight.hachimi;

import android.content.Context;
import android.os.Build;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.google.gson.JsonPrimitive;
import com.limelight.LimeLog;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Manages the embedded EasyTier processes (`libeasytier_core.so` & `libeasytier_cli.so`)
 * in `--no-tun` mode without any VpnService dependency or Android TUN permission conflicts.
 */
public final class EasyTierProcessManager {
    private static final long CONTROL_POLL_INTERVAL_MS = 200L;
    private static final long HEARTBEAT_INTERVAL_MS = 5000L;
    private static final long CLI_QUERY_TIMEOUT_MS = 5000L;
    private static final int MAX_LOG_LINES = 40;

    private static final List<String> DEFAULT_PUBLIC_RELAYS = Arrays.asList(
            "tcp://1.117.47.174:11010",
            "tcp://1.117.221.112:11010",
            "tcp://1.13.173.155:11010"
    );

    private static final List<String> DEFAULT_DOMESTIC_STUN_SERVERS = Arrays.asList(
            "111.206.174.2:3478",
            "106.13.249.54:3478",
            "175.24.179.103:3478",
            "175.6.157.110:3478"
    );

    public static final class LocalPorts {
        public final HachimiModels.SunshinePortBlock sunshinePorts;
        public final int localControlPort;
        public final int rpcPort;

        public LocalPorts(HachimiModels.SunshinePortBlock sunshinePorts, int localControlPort, int rpcPort) {
            this.sunshinePorts = sunshinePorts;
            this.localControlPort = localControlPort;
            this.rpcPort = rpcPort;
        }
    }

    private final String binaryPath;
    private final Deque<String> recentLogs = new ArrayDeque<>(MAX_LOG_LINES);

    private Process process;
    private Thread logThread;
    private Thread heartbeatThread;
    private volatile boolean stopping;
    private volatile LocalPorts allocatedPorts;
    private volatile String currentLocalVirtualIp = "";

    public EasyTierProcessManager(Context context) {
        this.binaryPath = new File(context.getApplicationInfo().nativeLibraryDir, "libeasytier_core.so").getAbsolutePath();
    }

    public LocalPorts getAllocatedPorts() {
        return allocatedPorts;
    }

    /**
     * Zero-server room discovery mode: joins the private EasyTier room in `--no-tun` mode
     * without attaching any `--port-forward`, purely for discovering online PC peers.
     */
    public synchronized int startRoomDiscovery(
            Context context,
            String roomName,
            String roomSecret,
            String localVirtualIp,
            String hostname,
            List<String> extraBackupPeers
    ) throws IOException {
        validateRoomCredentials(roomName, roomSecret, localVirtualIp);
        List<String> validatedExtraPeers = validateExtraPeerUris(extraBackupPeers);

        stop();
        stopping = false;

        String corePath = resolveCoreBinaryPath(context);
        ensureExecutable(corePath);

        int rpcPort = findAvailableTcpPort(HachimiModels.DEFAULT_EASYTIER_RPC_PORT, -1, null);
        LocalPorts ports = new LocalPorts(null, 0, rpcPort);
        String cleanLocalIp = HachimiModels.stripCidr(localVirtualIp);

        List<String> args = buildRoomArgs(
                corePath,
                roomName.trim(),
                roomSecret.trim(),
                cleanLocalIp,
                hostname,
                rpcPort,
                DEFAULT_PUBLIC_RELAYS,
                validatedExtraPeers,
                null,
                null,
                null,
                0
        );

        LimeLog.info("Hachimi EasyTier starting room discovery (--no-tun): vip="
                + cleanLocalIp + "/16, rpcPort=" + rpcPort);

        spawnCoreProcess(args, ports, cleanLocalIp);
        return rpcPort;
    }

    /**
     * Zero-server room connect mode: joins the private EasyTier room in `--no-tun` mode
     * with full Sunshine TCP/UDP port forwarding + HostControl port forwarding to `targetVirtualIp`.
     */
    public synchronized LocalPorts startRoomConnect(
            Context context,
            String roomName,
            String roomSecret,
            String localVirtualIp,
            String targetVirtualIp,
            String hostname,
            List<String> extraBackupPeers
    ) throws IOException {
        validateRoomCredentials(roomName, roomSecret, localVirtualIp);
        String cleanTargetIp = HachimiModels.stripCidr(targetVirtualIp);
        if (cleanTargetIp.isEmpty()) {
            throw new IOException("目标主机虚拟 IP 不能为空");
        }
        List<String> validatedExtraPeers = validateExtraPeerUris(extraBackupPeers);

        stop();
        stopping = false;

        String corePath = resolveCoreBinaryPath(context);
        ensureExecutable(corePath);

        LocalPorts ports = allocateLocalPorts(HachimiModels.DEFAULT_SUNSHINE_BASE_PORT);
        HachimiModels.SunshinePortBlock remotePorts =
                new HachimiModels.SunshinePortBlock(HachimiModels.DEFAULT_SUNSHINE_BASE_PORT);
        String cleanLocalIp = HachimiModels.stripCidr(localVirtualIp);

        List<String> args = buildRoomArgs(
                corePath,
                roomName.trim(),
                roomSecret.trim(),
                cleanLocalIp,
                hostname,
                ports.rpcPort,
                DEFAULT_PUBLIC_RELAYS,
                validatedExtraPeers,
                ports,
                remotePorts,
                cleanTargetIp,
                HachimiModels.DEFAULT_HOST_CONTROL_PORT
        );

        LimeLog.info("Hachimi EasyTier starting room connect (--no-tun): vip="
                + cleanLocalIp + "/16, target=" + cleanTargetIp
                + ", localBase=" + ports.sunshinePorts.basePort
                + ", controlPort=" + ports.localControlPort
                + ", rpcPort=" + ports.rpcPort);

        spawnCoreProcess(args, ports, cleanLocalIp);
        return ports;
    }

    public synchronized LocalPorts start(
            String hostname,
            HachimiModels.EasyTierGrant grant,
            int hostControlPort
    ) throws IOException {
        return start(hostname, grant, hostControlPort, Collections.emptyList());
    }

    public synchronized LocalPorts start(
            String hostname,
            HachimiModels.EasyTierGrant grant,
            int hostControlPort,
            List<String> extraPeerUris
    ) throws IOException {
        List<String> validatedExtraPeers = validateExtraPeerUris(extraPeerUris);

        stop();
        stopping = false;

        ensureExecutable(binaryPath);
        validateGrant(grant, hostControlPort);

        LocalPorts ports = allocateLocalPorts(HachimiModels.DEFAULT_SUNSHINE_BASE_PORT);
        HachimiModels.SunshinePortBlock remotePorts =
                new HachimiModels.SunshinePortBlock(HachimiModels.DEFAULT_SUNSHINE_BASE_PORT);
        String cleanLocalIp = HachimiModels.stripCidr(grant.controllerVirtualIp);

        List<String> args = buildArgs(
                binaryPath,
                hostname,
                grant,
                ports,
                remotePorts,
                hostControlPort,
                validatedExtraPeers
        );

        LimeLog.info("Hachimi EasyTier starting in --no-tun mode: localBase="
                + ports.sunshinePorts.basePort
                + ", controlPort=" + ports.localControlPort
                + ", rpcPort=" + ports.rpcPort);

        spawnCoreProcess(args, ports, cleanLocalIp);
        return ports;
    }

    private void spawnCoreProcess(List<String> args, LocalPorts ports, String localVirtualIp) throws IOException {
        ProcessBuilder pb = new ProcessBuilder(args);
        pb.redirectErrorStream(true);
        synchronized (recentLogs) {
            recentLogs.clear();
        }
        process = pb.start();
        allocatedPorts = ports;
        currentLocalVirtualIp = localVirtualIp == null ? "" : localVirtualIp;

        final Process spawned = process;
        logThread = new Thread(() -> drainLogs(spawned), "Hachimi-EasyTierLog");
        logThread.setDaemon(true);
        logThread.start();
    }

    public void waitForRpcPort(long timeoutMs) throws IOException, InterruptedException {
        LocalPorts ports = this.allocatedPorts;
        if (ports == null || ports.rpcPort <= 0) {
            throw new IllegalStateException("EasyTier has not been started");
        }
        waitForLocalTcpPort(ports.rpcPort, timeoutMs, "RPC portal");
    }

    public void waitForControlPort(long timeoutMs) throws IOException, InterruptedException {
        LocalPorts ports = this.allocatedPorts;
        if (ports == null || ports.localControlPort <= 0) {
            throw new IllegalStateException("EasyTier control port has not been allocated");
        }
        waitForLocalTcpPort(ports.localControlPort, timeoutMs, "local control port");
    }

    private void waitForLocalTcpPort(int port, long timeoutMs, String label) throws IOException, InterruptedException {
        long deadline = System.currentTimeMillis() + timeoutMs;

        while (true) {
            Process proc = this.process;
            if (proc != null && !isProcessAlive(proc)) {
                int code = proc.exitValue();
                throw new IOException("EasyTier exited prematurely (code=" + code + "): " + getRecentLogsSummary());
            }

            try (Socket probe = new Socket()) {
                probe.connect(new InetSocketAddress("127.0.0.1", port), 500);
                return;
            } catch (IOException ignored) {
                // Keep polling until timeout
            }

            if (System.currentTimeMillis() >= deadline) {
                throw new IOException("Timed out waiting for " + label + " 127.0.0.1:"
                        + port + " (" + getRecentLogsSummary() + ")");
            }
            Thread.sleep(CONTROL_POLL_INTERVAL_MS);
        }
    }

    /**
     * Queries `nativeLibraryDir/libeasytier_cli.so -p 127.0.0.1:<rpcPort> -o json peer`,
     * filters out Local, empty ipv4, and PublicServer* entries, and returns discovered room peers.
     */
    public List<HachimiModels.RoomPeerInfo> queryRoomPeers(Context context) throws IOException {
        Process coreProc = this.process;
        LocalPorts ports = this.allocatedPorts;
        if (coreProc == null || !isProcessAlive(coreProc) || ports == null || ports.rpcPort <= 0) {
            throw new IOException("EasyTier 未在运行，无法查询房间内节点");
        }

        String cliPath = new File(context.getApplicationInfo().nativeLibraryDir, "libeasytier_cli.so")
                .getAbsolutePath();
        ensureExecutable(cliPath);

        ProcessBuilder pb = new ProcessBuilder(
                cliPath,
                "-p", "127.0.0.1:" + ports.rpcPort,
                "-o", "json",
                "peer"
        );
        pb.redirectErrorStream(false);

        final Process cliProc = pb.start();
        final AtomicBoolean timedOut = new AtomicBoolean(false);
        Thread watchdog = new Thread(() -> {
            try {
                Thread.sleep(CLI_QUERY_TIMEOUT_MS);
                if (isProcessAlive(cliProc)) {
                    timedOut.set(true);
                    destroyProcessCompat(cliProc);
                }
            } catch (InterruptedException ignored) {
            }
        }, "Hachimi-CliWatchdog");
        watchdog.setDaemon(true);
        watchdog.start();

        ByteArrayOutputStream stderrBuf = new ByteArrayOutputStream();
        Thread stderrReader = new Thread(() -> copyStreamQuietly(cliProc.getErrorStream(), stderrBuf), "Hachimi-CliStderr");
        stderrReader.setDaemon(true);
        stderrReader.start();

        ByteArrayOutputStream stdoutBuf = new ByteArrayOutputStream();
        copyStreamQuietly(cliProc.getInputStream(), stdoutBuf);

        int exitCode;
        try {
            exitCode = cliProc.waitFor();
            stderrReader.join(500L);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            destroyProcessCompat(cliProc);
            throw new IOException("查询房间节点被中断", e);
        } finally {
            watchdog.interrupt();
        }

        if (timedOut.get()) {
            throw new IOException("easytier-cli 查询超时（5s）");
        }

        String stdout = new String(stdoutBuf.toByteArray(), StandardCharsets.UTF_8).trim();
        String stderr = new String(stderrBuf.toByteArray(), StandardCharsets.UTF_8).trim();
        if (exitCode != 0) {
            String detail = !stderr.isEmpty() ? stderr : stdout;
            throw new IOException("easytier-cli 退出异常 (code=" + exitCode + "): " + detail);
        }
        if (stdout.isEmpty()) {
            return Collections.emptyList();
        }

        return parseRoomPeersJson(stdout, currentLocalVirtualIp);
    }

    static List<HachimiModels.RoomPeerInfo> parseRoomPeersJson(String json, String selfVirtualIp) throws IOException {
        JsonElement root;
        try {
            root = JsonParser.parseString(json);
        } catch (Exception e) {
            throw new IOException("解析 easytier-cli JSON 失败: " + e.getMessage(), e);
        }

        JsonArray peersArray = null;
        if (root.isJsonArray()) {
            peersArray = root.getAsJsonArray();
        } else if (root.isJsonObject()) {
            JsonObject obj = root.getAsJsonObject();
            JsonElement peersEl = obj.get("peers");
            if (peersEl != null && peersEl.isJsonArray()) {
                peersArray = peersEl.getAsJsonArray();
            }
        }
        if (peersArray == null) {
            throw new IOException("easytier-cli 返回的 JSON 结构不符合预期");
        }

        String cleanSelfIp = HachimiModels.stripCidr(selfVirtualIp);
        long nowUnix = System.currentTimeMillis() / 1000L;
        Map<String, HachimiModels.RoomPeerInfo> deduped = new LinkedHashMap<>();

        for (JsonElement item : peersArray) {
            if (!item.isJsonObject()) {
                continue;
            }
            JsonObject peer = item.getAsJsonObject();

            String cost = firstLowerString(peer, "cost", "route_cost");
            if ("local".equals(cost)) {
                continue;
            }

            String rawIp = firstString(peer, "ipv4", "ip", "cidr", "virtual_ip");
            String virtualIp = HachimiModels.stripCidr(rawIp);
            if (virtualIp.isEmpty() || "-".equals(virtualIp) || "n/a".equalsIgnoreCase(virtualIp)) {
                continue;
            }
            if (!cleanSelfIp.isEmpty() && cleanSelfIp.equals(virtualIp)) {
                continue;
            }

            String hostname = firstString(peer, "hostname", "name", "peer_name").trim();
            if (hostname.toLowerCase(Locale.ROOT).startsWith("publicserver")) {
                continue;
            }
            if (hostname.isEmpty() || "-".equals(hostname)) {
                hostname = virtualIp;
            }

            String proto = firstLowerString(peer, "tunnel_proto", "tunnel", "conn_type");
            String tunnel = classifyTunnel(cost, proto);
            Float rttMs = extractRttMs(peer);
            Float lossPct = extractLossPct(peer);

            HachimiModels.RoomPeerInfo info = new HachimiModels.RoomPeerInfo();
            info.hostname = hostname;
            info.virtualIp = virtualIp;
            info.online = true;
            info.tunnel = tunnel;
            info.rttMs = rttMs;
            info.packetLossPct = lossPct;
            info.lastSeenUnix = nowUnix;

            if (!deduped.containsKey(virtualIp)) {
                deduped.put(virtualIp, info);
            }
        }

        return new ArrayList<>(deduped.values());
    }

    private static String classifyTunnel(String cost, String proto) {
        if (cost.contains("relay")
                || "tcp".equals(proto)
                || "ws".equals(proto)
                || "wss".equals(proto)
                || proto.contains("tcp")
                || proto.contains("ws")) {
            return HachimiModels.RoomPeerInfo.TUNNEL_RELAY_TCP;
        }
        if ("p2p".equals(cost)
                || "1".equals(cost)
                || "udp".equals(proto)
                || "quic".equals(proto)
                || "wg".equals(proto)
                || proto.contains("udp")
                || proto.contains("quic")) {
            return HachimiModels.RoomPeerInfo.TUNNEL_P2P_UDP;
        }
        return HachimiModels.RoomPeerInfo.TUNNEL_CONNECTING;
    }

    private static Float extractRttMs(JsonObject peer) {
        for (String key : new String[]{"lat_ms", "latency_ms", "rtt_ms", "latency"}) {
            if (peer.has(key)) {
                Float parsed = parseFloatWithSuffix(peer.get(key), "ms");
                if (parsed != null) {
                    return parsed;
                }
            }
        }
        if (peer.has("lat_us")) {
            Float us = parseFloatWithSuffix(peer.get("lat_us"), "us");
            if (us != null) {
                return us / 1000.0f;
            }
        }
        return null;
    }

    private static Float extractLossPct(JsonObject peer) {
        for (String key : new String[]{"loss_rate", "packet_loss_pct", "loss", "packet_loss"}) {
            if (peer.has(key)) {
                Float parsed = parseFloatWithSuffix(peer.get(key), "%");
                if (parsed != null) {
                    return parsed;
                }
            }
        }
        return null;
    }

    private static Float parseFloatWithSuffix(JsonElement el, String suffix) {
        if (el == null || el.isJsonNull() || !el.isJsonPrimitive()) {
            return null;
        }
        JsonPrimitive prim = el.getAsJsonPrimitive();
        if (prim.isNumber()) {
            float v = prim.getAsFloat();
            return (!Float.isNaN(v) && !Float.isInfinite(v) && v >= 0f) ? v : null;
        }
        if (prim.isString()) {
            String trimmed = prim.getAsString().trim();
            if (trimmed.isEmpty() || "-".equals(trimmed) || "n/a".equalsIgnoreCase(trimmed)) {
                return null;
            }
            String lower = trimmed.toLowerCase(Locale.ROOT);
            if (lower.endsWith(suffix)) {
                lower = lower.substring(0, lower.length() - suffix.length()).trim();
            }
            try {
                float parsed = Float.parseFloat(lower);
                return (!Float.isNaN(parsed) && !Float.isInfinite(parsed) && parsed >= 0f) ? parsed : null;
            } catch (NumberFormatException ignored) {
                return null;
            }
        }
        return null;
    }

    private static String firstString(JsonObject obj, String... keys) {
        for (String key : keys) {
            if (!obj.has(key)) {
                continue;
            }
            JsonElement el = obj.get(key);
            if (el == null || el.isJsonNull() || !el.isJsonPrimitive()) {
                continue;
            }
            JsonPrimitive prim = el.getAsJsonPrimitive();
            if (prim.isString()) {
                String s = prim.getAsString();
                if (!s.trim().isEmpty()) {
                    return s;
                }
            } else if (prim.isNumber()) {
                return prim.getAsString();
            }
        }
        return "";
    }

    private static String firstLowerString(JsonObject obj, String... keys) {
        return firstString(obj, keys).trim().toLowerCase(Locale.ROOT);
    }

    public synchronized void startHeartbeat(final HostControlClient controlClient, final String sessionId) {
        stopHeartbeat();
        heartbeatThread = new Thread(() -> {
            while (!stopping && !Thread.currentThread().isInterrupted()) {
                try {
                    Thread.sleep(HEARTBEAT_INTERVAL_MS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    break;
                }
                if (stopping) {
                    break;
                }
                try {
                    controlClient.heartbeat(sessionId);
                } catch (IOException e) {
                    LimeLog.warning("Hachimi host control heartbeat failed: " + e.getMessage());
                }
            }
        }, "Hachimi-Heartbeat");
        heartbeatThread.setDaemon(true);
        heartbeatThread.start();
    }

    private void stopHeartbeat() {
        Thread hb = heartbeatThread;
        heartbeatThread = null;
        if (hb != null) {
            hb.interrupt();
        }
    }

    public synchronized void stop() {
        stopping = true;
        stopHeartbeat();

        Process proc = process;
        process = null;
        allocatedPorts = null;
        currentLocalVirtualIp = "";
        if (proc != null) {
            destroyProcessCompat(proc);
        }

        Thread lt = logThread;
        logThread = null;
        if (lt != null) {
            lt.interrupt();
        }
    }

    public boolean isRunning() {
        Process proc = process;
        return proc != null && isProcessAlive(proc);
    }

    private String resolveCoreBinaryPath(Context context) {
        if (context != null) {
            return new File(context.getApplicationInfo().nativeLibraryDir, "libeasytier_core.so").getAbsolutePath();
        }
        return binaryPath;
    }

    private static void ensureExecutable(String path) throws IOException {
        File binary = new File(path);
        if (!binary.exists()) {
            throw new IOException("Embedded EasyTier binary not found at: " + path);
        }
        if (!binary.canExecute()) {
            binary.setExecutable(true, true);
        }
    }

    private static void destroyProcessCompat(Process proc) {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                proc.destroyForcibly();
            } else {
                proc.destroy();
            }
        } catch (Exception ignored) {
        }
    }

    private static void copyStreamQuietly(InputStream in, ByteArrayOutputStream out) {
        byte[] buf = new byte[4096];
        try {
            int n;
            while ((n = in.read(buf)) != -1) {
                out.write(buf, 0, n);
            }
        } catch (IOException ignored) {
        }
    }

    private void drainLogs(Process proc) {
        try (BufferedReader reader = new BufferedReader(
                new InputStreamReader(proc.getInputStream(), StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                synchronized (recentLogs) {
                    if (recentLogs.size() >= MAX_LOG_LINES) {
                        recentLogs.removeFirst();
                    }
                    recentLogs.addLast(line);
                }
                LimeLog.info("[EasyTier] " + line);
            }
        } catch (IOException ignored) {
        }
    }

    private String getRecentLogsSummary() {
        synchronized (recentLogs) {
            if (recentLogs.isEmpty()) {
                return "no output";
            }
            StringBuilder sb = new StringBuilder();
            int skip = Math.max(0, recentLogs.size() - 5);
            int idx = 0;
            for (String line : recentLogs) {
                if (idx++ >= skip) {
                    if (sb.length() > 0) {
                        sb.append(" | ");
                    }
                    sb.append(line);
                }
            }
            return sb.toString();
        }
    }

    private static boolean isProcessAlive(Process proc) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            return proc.isAlive();
        }
        try {
            proc.exitValue();
            return false;
        } catch (IllegalThreadStateException e) {
            return true;
        }
    }

    private static void validateRoomCredentials(String roomName, String roomSecret, String localVirtualIp) throws IOException {
        if (isEmpty(roomName) || isEmpty(roomSecret)) {
            throw new IOException("房间名和房间密钥不能为空");
        }
        if (isEmpty(HachimiModels.stripCidr(localVirtualIp))) {
            throw new IOException("本机虚拟 IP 不能为空");
        }
    }

    private static void validateGrant(HachimiModels.EasyTierGrant grant, int hostControlPort) throws IOException {
        if (grant == null) {
            throw new IOException("EasyTierGrant must not be null");
        }
        if (isEmpty(grant.networkName) || isEmpty(grant.networkSecret)) {
            throw new IOException("Invalid EasyTierGrant: missing network credentials");
        }
        if (isEmpty(grant.controllerVirtualIp) || isEmpty(grant.hostVirtualIp)) {
            throw new IOException("Invalid EasyTierGrant: missing virtual IP");
        }
        if (hostControlPort <= 0 || hostControlPort > 65535) {
            throw new IOException("Invalid host_control_port: " + hostControlPort);
        }
        if (grant.relays == null || grant.relays.isEmpty()) {
            throw new IOException("Invalid EasyTierGrant: relays must not be empty");
        }
        for (HachimiModels.RelayPeer relay : grant.relays) {
            if (relay == null || isEmpty(relay.uri)) {
                throw new IOException("Invalid relay peer: empty URI");
            }
            String uri = relay.uri.trim();
            String lower = uri.toLowerCase(Locale.ROOT);
            if (lower.startsWith("udp://")) {
                throw new IOException("Forbidden udp:// relay URI (cloud bidirectional UDP QoS): " + uri);
            }
            int schemeLen;
            if (lower.startsWith("tcp://") || lower.startsWith("wss://")) {
                schemeLen = 6;
            } else if (lower.startsWith("ws://")) {
                schemeLen = 5;
            } else {
                throw new IOException("Unsupported relay URI '" + uri + "': only tcp://, ws://, wss:// allowed");
            }
            if (uri.length() <= schemeLen) {
                throw new IOException("Relay URI missing host address: " + uri);
            }
        }
    }

    private static List<String> validateExtraPeerUris(List<String> extraPeerUris) {
        List<String> validated = new ArrayList<>();
        if (extraPeerUris == null || extraPeerUris.isEmpty()) {
            return validated;
        }
        for (String raw : extraPeerUris) {
            if (raw == null || raw.trim().isEmpty()) {
                throw new IllegalArgumentException("备用牵线节点 URI 不能为空");
            }
            String uri = raw.trim();
            for (int i = 0; i < uri.length(); i++) {
                if (Character.isWhitespace(uri.charAt(i))) {
                    throw new IllegalArgumentException("备用牵线节点 URI 格式非法（包含空白字符）: " + uri);
                }
            }
            String lower = uri.toLowerCase(Locale.ROOT);
            if (lower.startsWith("udp://")) {
                throw new IllegalArgumentException("备用牵线节点禁止使用 udp:// 协议: " + uri);
            }
            int schemeLen;
            if (lower.startsWith("tcp://") || lower.startsWith("wss://")) {
                schemeLen = 6;
            } else if (lower.startsWith("ws://")) {
                schemeLen = 5;
            } else {
                throw new IllegalArgumentException(
                        "不支持的备用牵线节点协议 '" + uri + "'，仅允许 tcp://、ws://、wss://"
                );
            }
            String rest = uri.substring(schemeLen);
            int pathIdx = rest.indexOf('/');
            int queryIdx = rest.indexOf('?');
            int fragIdx = rest.indexOf('#');
            int endIdx = rest.length();
            if (pathIdx >= 0 && pathIdx < endIdx) {
                endIdx = pathIdx;
            }
            if (queryIdx >= 0 && queryIdx < endIdx) {
                endIdx = queryIdx;
            }
            if (fragIdx >= 0 && fragIdx < endIdx) {
                endIdx = fragIdx;
            }
            String authority = rest.substring(0, endIdx);
            if (authority.isEmpty() || authority.startsWith(":")) {
                throw new IllegalArgumentException("备用牵线节点缺少主机地址: " + uri);
            }
            validated.add(uri);
        }
        return validated;
    }

    private static List<String> buildRoomArgs(
            String binaryPath,
            String roomName,
            String roomSecret,
            String localVirtualIp,
            String hostname,
            int rpcPort,
            List<String> defaultRelays,
            List<String> validatedExtraPeers,
            LocalPorts localPorts,
            HachimiModels.SunshinePortBlock remotePorts,
            String targetVirtualIp,
            int hostControlPort
    ) {
        List<String> args = new ArrayList<>();
        args.add(binaryPath);
        args.add("--network-name");
        args.add(roomName);
        args.add("--network-secret");
        args.add(roomSecret);
        args.add("--hostname");
        args.add(isEmpty(hostname) ? "hachimi-android" : hostname.trim());
        args.add("--ipv4");
        args.add(localVirtualIp + "/16");
        args.add("--no-tun");
        args.add("--disable-upnp");
        // Mobile IPv6 direct connection enabled: deliberately omit --disable-ipv6
        args.add("--multi-thread");
        args.add("--rpc-portal");
        args.add("127.0.0.1:" + rpcPort);
        args.add("-l");
        args.add("udp://[::]:11010");
        args.add("-l");
        args.add("udp://0.0.0.0:11010");
        args.add("-l");
        args.add("tcp://0.0.0.0:11010");

        Set<String> seenRelays = new LinkedHashSet<>();
        for (String relayUri : defaultRelays) {
            String trimmed = relayUri.trim();
            if (seenRelays.add(trimmed)) {
                args.add("-p");
                args.add(trimmed);
            }
        }
        for (String extraUri : validatedExtraPeers) {
            if (seenRelays.add(extraUri)) {
                args.add("-p");
                args.add(extraUri);
            }
        }

        if (localPorts != null && remotePorts != null && !isEmpty(targetVirtualIp) && hostControlPort > 0) {
            appendPortForwards(args, localPorts, remotePorts, targetVirtualIp, hostControlPort);
        }

        args.add("--stun-servers");
        args.addAll(DEFAULT_DOMESTIC_STUN_SERVERS);

        return args;
    }

    private static List<String> buildArgs(
            String binaryPath,
            String hostname,
            HachimiModels.EasyTierGrant grant,
            LocalPorts localPorts,
            HachimiModels.SunshinePortBlock remotePorts,
            int hostControlPort,
            List<String> extraPeerUris
    ) {
        List<String> validatedExtraPeers = validateExtraPeerUris(extraPeerUris);

        List<String> args = new ArrayList<>();
        args.add(binaryPath);
        args.add("--network-name");
        args.add(grant.networkName);
        args.add("--network-secret");
        args.add(grant.networkSecret);
        args.add("--hostname");
        args.add(isEmpty(hostname) ? "hachimi-android" : hostname.trim());
        args.add("--ipv4");
        args.add(HachimiModels.stripCidr(grant.controllerVirtualIp) + "/16");
        args.add("--no-tun");
        args.add("--disable-upnp");
        // Mobile IPv6 direct connection enabled: deliberately omit --disable-ipv6
        args.add("--multi-thread");
        args.add("--rpc-portal");
        args.add("127.0.0.1:" + localPorts.rpcPort);
        args.add("-l");
        args.add("udp://[::]:11010");
        args.add("-l");
        args.add("udp://0.0.0.0:11010");
        args.add("-l");
        args.add("tcp://0.0.0.0:11010");

        Set<String> seenRelays = new LinkedHashSet<>();
        for (HachimiModels.RelayPeer relay : grant.relays) {
            String uri = relay.uri.trim();
            if (seenRelays.add(uri)) {
                args.add("-p");
                args.add(uri);
            }
        }
        for (String extraUri : validatedExtraPeers) {
            if (seenRelays.add(extraUri)) {
                args.add("-p");
                args.add(extraUri);
            }
        }

        appendPortForwards(
                args,
                localPorts,
                remotePorts,
                HachimiModels.stripCidr(grant.hostVirtualIp),
                hostControlPort
        );

        args.add("--stun-servers");
        if (grant.stunServers != null && !grant.stunServers.isEmpty()) {
            for (String stun : grant.stunServers) {
                if (!isEmpty(stun)) {
                    args.add(stun.trim());
                }
            }
        } else {
            args.addAll(DEFAULT_DOMESTIC_STUN_SERVERS);
        }

        return args;
    }

    private static void appendPortForwards(
            List<String> args,
            LocalPorts localPorts,
            HachimiModels.SunshinePortBlock remotePorts,
            String targetVirtualIp,
            int hostControlPort
    ) {
        int[] localTcp = localPorts.sunshinePorts.streamTcpPorts();
        int[] remoteTcp = remotePorts.streamTcpPorts();
        for (int i = 0; i < localTcp.length; i++) {
            args.add("--port-forward");
            args.add("tcp://127.0.0.1:" + localTcp[i] + "/" + targetVirtualIp + ":" + remoteTcp[i]);
        }

        int[] localUdp = localPorts.sunshinePorts.streamUdpPorts();
        int[] remoteUdp = remotePorts.streamUdpPorts();
        for (int i = 0; i < localUdp.length; i++) {
            args.add("--port-forward");
            args.add("udp://127.0.0.1:" + localUdp[i] + "/" + targetVirtualIp + ":" + remoteUdp[i]);
        }

        args.add("--port-forward");
        args.add("tcp://127.0.0.1:" + localPorts.localControlPort
                + "/" + targetVirtualIp + ":" + hostControlPort);
    }

    private static LocalPorts allocateLocalPorts(int preferredBase) throws IOException {
        HachimiModels.SunshinePortBlock sunshine = allocateSunshinePortBlock(preferredBase);
        int controlPort = findAvailableTcpPort(HachimiModels.DEFAULT_HOST_CONTROL_PORT, -1, sunshine);
        int rpcPort = findAvailableTcpPort(HachimiModels.DEFAULT_EASYTIER_RPC_PORT, controlPort, sunshine);
        return new LocalPorts(sunshine, controlPort, rpcPort);
    }

    private static HachimiModels.SunshinePortBlock allocateSunshinePortBlock(int preferredBase) throws IOException {
        int base = preferredBase <= 0 ? HachimiModels.DEFAULT_SUNSHINE_BASE_PORT : preferredBase;
        while (base <= 65535 - 21) {
            HachimiModels.SunshinePortBlock candidate = new HachimiModels.SunshinePortBlock(base);
            if (isSunshineBlockAvailable(candidate)) {
                return candidate;
            }
            base += 100;
        }
        throw new IOException("No available local Sunshine port block starting from " + preferredBase);
    }

    private static boolean isSunshineBlockAvailable(HachimiModels.SunshinePortBlock block) {
        if (block.basePort < 1029 || block.basePort > 65535 - 21) {
            return false;
        }
        for (int port : block.streamTcpPorts()) {
            if (!isTcpPortFree(port)) {
                return false;
            }
        }
        for (int port : block.streamUdpPorts()) {
            if (!isUdpPortFree(port)) {
                return false;
            }
        }
        return true;
    }

    private static int findAvailableTcpPort(
            int preferred,
            int excludedPort,
            HachimiModels.SunshinePortBlock block
    ) throws IOException {
        int start = Math.max(1024, preferred);
        for (int port = start; port <= 65535; port++) {
            if (port != excludedPort
                    && (block == null || !block.containsPort(port))
                    && isTcpPortFree(port)) {
                return port;
            }
        }
        throw new IOException("No available local TCP port starting from " + preferred);
    }

    private static boolean isTcpPortFree(int port) {
        try (ServerSocket ss = new ServerSocket()) {
            ss.setReuseAddress(false);
            ss.bind(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), port));
            return true;
        } catch (IOException e) {
            return false;
        }
    }

    private static boolean isUdpPortFree(int port) {
        try (DatagramSocket ds = new DatagramSocket(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), port))) {
            return true;
        } catch (IOException e) {
            return false;
        }
    }

    private static boolean isEmpty(String s) {
        return s == null || s.trim().isEmpty();
    }
}
