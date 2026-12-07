package com.limelight.hachimi;

import android.content.Context;
import android.os.Build;

import com.limelight.LimeLog;

import java.io.BufferedReader;
import java.io.File;
import java.io.IOException;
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
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Manages the embedded EasyTier process (`libeasytier_core.so`) in `--no-tun` mode
 * without any VpnService dependency or Android TUN permission conflicts.
 */
public final class EasyTierProcessManager {
    private static final long CONTROL_POLL_INTERVAL_MS = 200L;
    private static final long HEARTBEAT_INTERVAL_MS = 5000L;
    private static final int MAX_LOG_LINES = 40;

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
    private LocalPorts allocatedPorts;

    public EasyTierProcessManager(Context context) {
        this.binaryPath = new File(context.getApplicationInfo().nativeLibraryDir, "libeasytier_core.so").getAbsolutePath();
    }

    public LocalPorts getAllocatedPorts() {
        return allocatedPorts;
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

        File binary = new File(binaryPath);
        if (!binary.exists()) {
            throw new IOException("Embedded EasyTier binary not found at: " + binaryPath);
        }
        if (!binary.canExecute()) {
            // Usually nativeLibraryDir binaries are already executable when extractNativeLibs=true
            binary.setExecutable(true, true);
        }

        validateGrant(grant, hostControlPort);

        LocalPorts ports = allocateLocalPorts(HachimiModels.DEFAULT_SUNSHINE_BASE_PORT);
        HachimiModels.SunshinePortBlock remotePorts =
                new HachimiModels.SunshinePortBlock(HachimiModels.DEFAULT_SUNSHINE_BASE_PORT);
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

        ProcessBuilder pb = new ProcessBuilder(args);
        pb.redirectErrorStream(true);
        synchronized (recentLogs) {
            recentLogs.clear();
        }
        process = pb.start();
        allocatedPorts = ports;

        final Process spawned = process;
        logThread = new Thread(() -> drainLogs(spawned), "Hachimi-EasyTierLog");
        logThread.setDaemon(true);
        logThread.start();

        return ports;
    }

    public void waitForControlPort(long timeoutMs) throws IOException, InterruptedException {
        LocalPorts ports = this.allocatedPorts;
        if (ports == null) {
            throw new IllegalStateException("EasyTier has not been started");
        }
        long deadline = System.currentTimeMillis() + timeoutMs;
        int controlPort = ports.localControlPort;

        while (true) {
            Process proc = this.process;
            if (proc != null && !isProcessAlive(proc)) {
                int code = proc.exitValue();
                throw new IOException("EasyTier exited prematurely (code=" + code + "): " + getRecentLogsSummary());
            }

            try (Socket probe = new Socket()) {
                probe.connect(new InetSocketAddress("127.0.0.1", controlPort), 500);
                return;
            } catch (IOException ignored) {
                // Keep polling until timeout
            }

            if (System.currentTimeMillis() >= deadline) {
                throw new IOException("Timed out waiting for local control port 127.0.0.1:"
                        + controlPort + " (" + getRecentLogsSummary() + ")");
            }
            Thread.sleep(CONTROL_POLL_INTERVAL_MS);
        }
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
        if (proc != null) {
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    proc.destroyForcibly();
                } else {
                    proc.destroy();
                }
            } catch (Exception ignored) {
            }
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
        args.add(grant.controllerVirtualIp.trim() + "/24");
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

        int[] localTcp = localPorts.sunshinePorts.streamTcpPorts();
        int[] remoteTcp = remotePorts.streamTcpPorts();
        for (int i = 0; i < localTcp.length; i++) {
            args.add("--port-forward");
            args.add("tcp://127.0.0.1:" + localTcp[i] + "/" + grant.hostVirtualIp.trim() + ":" + remoteTcp[i]);
        }

        int[] localUdp = localPorts.sunshinePorts.streamUdpPorts();
        int[] remoteUdp = remotePorts.streamUdpPorts();
        for (int i = 0; i < localUdp.length; i++) {
            args.add("--port-forward");
            args.add("udp://127.0.0.1:" + localUdp[i] + "/" + grant.hostVirtualIp.trim() + ":" + remoteUdp[i]);
        }

        args.add("--port-forward");
        args.add("tcp://127.0.0.1:" + localPorts.localControlPort
                + "/" + grant.hostVirtualIp.trim() + ":" + hostControlPort);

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
            if (port != excludedPort && !block.containsPort(port) && isTcpPortFree(port)) {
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
