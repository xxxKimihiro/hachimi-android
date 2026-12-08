package com.limelight.hachimi;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;

import com.google.gson.Gson;
import com.limelight.LimeLog;
import com.limelight.R;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArraySet;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Foreground service keeping the --no-tun EasyTier process and HostControlClient alive
 * for both zero-server private room mode and optional signaling mode.
 */
public final class HachimiTunnelService extends Service {
    public enum State {
        IDLE,
        CONNECTING,
        CONNECTED,
        ERROR
    }

    public interface TunnelListener {
        void onTunnelStateChanged(State state, String hostName, int localBasePort, String sessionId, String errorMessage);
    }

    public interface ActionCallback {
        void onSuccess(String message);
        void onError(String errorMessage);
    }

    private static final String ACTION_CONNECT = "com.limelight.hachimi.ACTION_CONNECT";
    private static final String ACTION_CONNECT_ROOM = "com.limelight.hachimi.ACTION_CONNECT_ROOM";
    private static final String ACTION_DISCOVER = "com.limelight.hachimi.ACTION_DISCOVER";
    private static final String ACTION_STOP_DISCOVERY = "com.limelight.hachimi.ACTION_STOP_DISCOVERY";
    private static final String ACTION_DISCONNECT = "com.limelight.hachimi.ACTION_DISCONNECT";

    private static final String EXTRA_SIGNALING_URL = "signaling_url";
    private static final String EXTRA_ACCESS_TOKEN = "access_token";
    private static final String EXTRA_DEVICE_NAME = "device_name";
    private static final String EXTRA_HOST_NAME = "host_name";
    private static final String EXTRA_SESSION_JSON = "session_json";
    private static final String EXTRA_CURTAIN_JSON = "curtain_json";
    private static final String EXTRA_ROOM_NAME = "room_name";
    private static final String EXTRA_ROOM_SECRET = "room_secret";
    private static final String EXTRA_LOCAL_VIP = "local_vip";
    private static final String EXTRA_TARGET_VIP = "target_vip";

    private static final String CHANNEL_ID = "hachimi_tunnel";
    private static final int NOTIFICATION_ID = 48101;
    private static final long CONTROL_WAIT_TIMEOUT_MS = 15000L;
    private static final long HOST_CONTROL_READY_TIMEOUT_MS = 20000L;
    private static final int HOST_CONTROL_PROBE_TIMEOUT_MS = 2000;
    private static final long HOST_CONTROL_PROBE_INTERVAL_MS = 500L;
    private static final long DISCOVERY_WAIT_TIMEOUT_MS = 10000L;

    private static final CopyOnWriteArraySet<TunnelListener> listeners = new CopyOnWriteArraySet<>();
    private static final Handler mainHandler = new Handler(Looper.getMainLooper());
    private static final Object discoveryLock = new Object();

    private static volatile HachimiTunnelService activeInstance;
    private static volatile State currentState = State.IDLE;
    private static volatile String activeHostName = "";
    private static volatile int activeLocalBasePort = 0;
    private static volatile String activeSessionId = "";
    private static volatile String lastErrorMessage = "";
    private static volatile boolean discoveryStarting = false;
    private static volatile String discoveryLastError = "";

    private final Gson gson = new Gson();
    private final ExecutorService executor = Executors.newSingleThreadExecutor();

    private EasyTierProcessManager processManager;
    private HostControlClient controlClient;
    private String currentSignalingUrl = "";
    private String currentAccessToken = "";
    private String currentDeviceName = "Hachimi-Android";
    private boolean discoveryOnly = false;
    private String activeDiscoverySignature = "";
    private int connectionGeneration = 0;

    public static void addListener(TunnelListener listener) {
        if (listener != null) {
            listeners.add(listener);
        }
    }

    public static void removeListener(TunnelListener listener) {
        if (listener != null) {
            listeners.remove(listener);
        }
    }

    public static State getState() {
        return currentState;
    }

    public static String getActiveHostName() {
        return activeHostName;
    }

    public static int getActiveLocalBasePort() {
        return activeLocalBasePort;
    }

    public static String getActiveSessionId() {
        return activeSessionId;
    }

    public static String getLastErrorMessage() {
        return lastErrorMessage;
    }

    public static boolean isDiscovering() {
        HachimiTunnelService inst = activeInstance;
        return inst != null
                && inst.discoveryOnly
                && inst.processManager != null
                && inst.processManager.isRunning();
    }

    public static boolean hasActiveTunnel() {
        HachimiTunnelService inst = activeInstance;
        return inst != null
                && !inst.discoveryOnly
                && currentState == State.CONNECTED
                && inst.processManager != null
                && inst.processManager.isRunning()
                && inst.controlClient != null
                && activeLocalBasePort > 0
                && !activeSessionId.isEmpty();
    }

    /**
     * Zero-server private room discovery entry point: joins the room in `--no-tun` mode
     * without port forwarding so online peers can be queried via `queryPeers(context)`.
     */
    public static void startDiscovery(Context context) {
        if (currentState == State.CONNECTED || currentState == State.CONNECTING) {
            // Streaming tunnel is already in the room; keep it intact and query its RPC directly.
            synchronized (discoveryLock) {
                discoveryStarting = false;
                discoveryLastError = "";
                discoveryLock.notifyAll();
            }
            return;
        }

        Context appContext = context.getApplicationContext();
        HachimiPrefs prefs = new HachimiPrefs(appContext);
        String roomName = prefs.getRoomName();
        String roomSecret = prefs.getRoomSecret();
        String localVirtualIp = prefs.getLocalRoomVirtualIp();
        String deviceName = prefs.getDeviceName();

        synchronized (discoveryLock) {
            discoveryStarting = true;
            discoveryLastError = "";
        }

        Intent intent = new Intent(appContext, HachimiTunnelService.class);
        intent.setAction(ACTION_DISCOVER);
        intent.putExtra(EXTRA_ROOM_NAME, roomName);
        intent.putExtra(EXTRA_ROOM_SECRET, roomSecret);
        intent.putExtra(EXTRA_LOCAL_VIP, localVirtualIp);
        intent.putExtra(EXTRA_DEVICE_NAME, deviceName);
        startServiceCompat(appContext, intent);
    }

    public static void stopDiscovery(Context context) {
        HachimiTunnelService inst = activeInstance;
        if (inst == null || !inst.discoveryOnly || currentState != State.IDLE) {
            return;
        }
        Context appContext = context.getApplicationContext();
        Intent intent = new Intent(appContext, HachimiTunnelService.class);
        intent.setAction(ACTION_STOP_DISCOVERY);
        appContext.startService(intent);
    }

    /**
     * Queries online peers in the current EasyTier room via `libeasytier_cli.so`.
     * Must be invoked from a background thread.
     */
    public static List<HachimiModels.RoomPeerInfo> queryPeers(Context context) throws IOException {
        Context appContext = context.getApplicationContext();
        long deadline = System.currentTimeMillis() + DISCOVERY_WAIT_TIMEOUT_MS;

        synchronized (discoveryLock) {
            while (discoveryStarting) {
                long remaining = deadline - System.currentTimeMillis();
                if (remaining <= 0) {
                    throw new IOException("等待 EasyTier 房间发现节点就绪超时");
                }
                try {
                    discoveryLock.wait(Math.min(remaining, 300L));
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IOException("等待房间扫描被中断", e);
                }
            }
            if (!discoveryLastError.isEmpty()) {
                throw new IOException(discoveryLastError);
            }
        }

        HachimiTunnelService inst = activeInstance;
        if (inst == null || inst.processManager == null || !inst.processManager.isRunning()) {
            throw new IOException("EasyTier 尚未加入房间，请先点击「扫描在线电脑」");
        }
        return inst.processManager.queryRoomPeers(appContext);
    }

    /**
     * Zero-server private room connect entry point: connects directly to `targetVirtualIp`
     * inside the shared room, derives `controlToken` via `deriveRoomControlToken(roomName, roomSecret)`,
     * applies the privacy curtain, starts 5s heartbeat, and supports auto-PIN + EndSession teardown.
     */
    public static void connectRoomHost(
            Context context,
            String roomName,
            String roomSecret,
            String targetVirtualIp,
            String targetHostname,
            HachimiModels.CurtainConfig curtain
    ) {
        Context appContext = context.getApplicationContext();
        HachimiPrefs prefs = new HachimiPrefs(appContext);
        Gson gson = new Gson();

        Intent intent = new Intent(appContext, HachimiTunnelService.class);
        intent.setAction(ACTION_CONNECT_ROOM);
        intent.putExtra(EXTRA_ROOM_NAME, roomName == null ? "" : roomName.trim());
        intent.putExtra(EXTRA_ROOM_SECRET, roomSecret == null ? "" : roomSecret.trim());
        intent.putExtra(EXTRA_LOCAL_VIP, prefs.getLocalRoomVirtualIp());
        intent.putExtra(EXTRA_TARGET_VIP, HachimiModels.stripCidr(targetVirtualIp));
        intent.putExtra(EXTRA_DEVICE_NAME, prefs.getDeviceName());
        intent.putExtra(EXTRA_HOST_NAME,
                (targetHostname == null || targetHostname.trim().isEmpty())
                        ? HachimiModels.stripCidr(targetVirtualIp)
                        : targetHostname.trim());
        intent.putExtra(EXTRA_CURTAIN_JSON, gson.toJson(
                curtain != null ? curtain : HachimiModels.CurtainConfig.virtualDisplayBlackout()));
        startServiceCompat(appContext, intent);
    }

    public static void startTunnel(
            Context context,
            String signalingUrl,
            String accessToken,
            String deviceName,
            String hostName,
            HachimiModels.CreateSessionResponse sessionResponse,
            HachimiModels.CurtainConfig curtainConfig
    ) {
        Gson gson = new Gson();
        Intent intent = new Intent(context, HachimiTunnelService.class);
        intent.setAction(ACTION_CONNECT);
        intent.putExtra(EXTRA_SIGNALING_URL, signalingUrl == null ? "" : signalingUrl);
        intent.putExtra(EXTRA_ACCESS_TOKEN, accessToken == null ? "" : accessToken);
        intent.putExtra(EXTRA_DEVICE_NAME, deviceName == null ? "Hachimi-Android" : deviceName);
        intent.putExtra(EXTRA_HOST_NAME, hostName == null ? "Remote PC" : hostName);
        intent.putExtra(EXTRA_SESSION_JSON, gson.toJson(sessionResponse));
        intent.putExtra(EXTRA_CURTAIN_JSON, gson.toJson(
                curtainConfig != null ? curtainConfig : HachimiModels.CurtainConfig.virtualDisplayBlackout()));

        startServiceCompat(context, intent);
    }

    public static void disconnect(Context context) {
        if (activeInstance == null && currentState == State.IDLE) {
            return;
        }
        Context appContext = context.getApplicationContext();
        Intent intent = new Intent(appContext, HachimiTunnelService.class);
        intent.setAction(ACTION_DISCONNECT);
        startServiceCompat(appContext, intent);
    }

    private static void startServiceCompat(Context context, Intent intent) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            context.startForegroundService(intent);
        } else {
            context.startService(intent);
        }
    }

    /**
     * Asynchronously sends a 4-digit Moonlight pairing PIN over the active Hachimi control channel
     * so the remote host auto-approves pairing without walking to the PC.
     */
    public static boolean tryAutoApprovePin(final String pin) {
        if (!hasActiveTunnel() || pin == null || pin.trim().isEmpty()) {
            return false;
        }
        final HachimiTunnelService inst = activeInstance;
        if (inst == null) {
            return false;
        }
        final HostControlClient client = inst.controlClient;
        final String sessionId = activeSessionId;
        final String clientName = inst.currentDeviceName;
        if (client == null || sessionId.isEmpty()) {
            return false;
        }

        Thread t = new Thread(() -> {
            // Give Moonlight's PairingManager.pair() a moment to dispatch getservercert to Sunshine
            try {
                Thread.sleep(450L);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }

            IOException lastErr = null;
            for (int attempt = 1; attempt <= 4; attempt++) {
                if (!hasActiveTunnel()) {
                    return;
                }
                try {
                    client.approvePairingPin(sessionId, pin.trim(), clientName);
                    LimeLog.info("Hachimi auto-approved pairing PIN on attempt " + attempt);
                    return;
                } catch (IOException e) {
                    lastErr = e;
                    LimeLog.warning("Hachimi auto-approve PIN attempt " + attempt + " failed: " + e.getMessage());
                    try {
                        Thread.sleep(500L);
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        return;
                    }
                }
            }
            if (lastErr != null) {
                LimeLog.severe("Hachimi auto-approve PIN exhausted retries: " + lastErr.getMessage());
            }
        }, "Hachimi-AutoApprovePin");
        t.setDaemon(true);
        t.start();
        return true;
    }

    public static void approvePinAsync(final String pin, final String clientName, final ActionCallback callback) {
        final HachimiTunnelService inst = activeInstance;
        if (!hasActiveTunnel() || inst == null) {
            if (callback != null) {
                mainHandler.post(() -> callback.onError("当前没有活跃的 Hachimi 隧道"));
            }
            return;
        }
        final HostControlClient client = inst.controlClient;
        final String sessionId = activeSessionId;
        final String effectiveName = (clientName == null || clientName.trim().isEmpty())
                ? inst.currentDeviceName
                : clientName.trim();
        inst.executor.execute(() -> {
            try {
                HachimiModels.HostControlResponse resp = client.approvePairingPin(sessionId, pin.trim(), effectiveName);
                String msg = resp.message != null && !resp.message.isEmpty() ? resp.message : "已发送 PIN 给远端自动审批";
                if (callback != null) {
                    mainHandler.post(() -> callback.onSuccess(msg));
                }
            } catch (IOException e) {
                if (callback != null) {
                    mainHandler.post(() -> callback.onError(e.getMessage()));
                }
            }
        });
    }

    public static void setCurtainAsync(final HachimiModels.CurtainConfig config, final ActionCallback callback) {
        final HachimiTunnelService inst = activeInstance;
        if (!hasActiveTunnel() || inst == null) {
            if (callback != null) {
                mainHandler.post(() -> callback.onError("当前没有活跃的 Hachimi 隧道"));
            }
            return;
        }
        final HostControlClient client = inst.controlClient;
        final String sessionId = activeSessionId;
        inst.executor.execute(() -> {
            try {
                client.setCurtain(sessionId, config);
                if (callback != null) {
                    mainHandler.post(() -> callback.onSuccess("隐私屏模式已更新"));
                }
            } catch (IOException e) {
                if (callback != null) {
                    mainHandler.post(() -> callback.onError(e.getMessage()));
                }
            }
        });
    }

    @Override
    public void onCreate() {
        super.onCreate();
        activeInstance = this;
        processManager = new EasyTierProcessManager(this);
        ensureNotificationChannel();
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        String action = intent == null ? null : intent.getAction();
        if (ACTION_DISCONNECT.equals(action)) {
            startForegroundCompat(buildNotification("正在断开 Hachimi P2P 隧道..."));
            final int gen = ++connectionGeneration;
            executor.execute(() -> performDisconnect(gen, true));
            return START_NOT_STICKY;
        }

        if (ACTION_STOP_DISCOVERY.equals(action)) {
            final int gen = connectionGeneration;
            executor.execute(() -> performStopDiscoveryIfIdle(gen));
            return START_NOT_STICKY;
        }

        if (ACTION_DISCOVER.equals(action) && intent != null) {
            startForegroundCompat(buildNotification("正在房间内扫描在线电脑..."));
            final String roomName = intent.getStringExtra(EXTRA_ROOM_NAME);
            final String roomSecret = intent.getStringExtra(EXTRA_ROOM_SECRET);
            final String localVip = intent.getStringExtra(EXTRA_LOCAL_VIP);
            final String deviceName = intent.getStringExtra(EXTRA_DEVICE_NAME);
            final int gen = ++connectionGeneration;

            executor.execute(() -> performDiscover(gen, roomName, roomSecret, localVip, deviceName));
            return START_NOT_STICKY;
        }

        if (ACTION_CONNECT_ROOM.equals(action) && intent != null) {
            startForegroundCompat(buildNotification("正在建立 Hachimi 房间 P2P 隧道..."));
            final String roomName = intent.getStringExtra(EXTRA_ROOM_NAME);
            final String roomSecret = intent.getStringExtra(EXTRA_ROOM_SECRET);
            final String localVip = intent.getStringExtra(EXTRA_LOCAL_VIP);
            final String targetVip = intent.getStringExtra(EXTRA_TARGET_VIP);
            final String deviceName = intent.getStringExtra(EXTRA_DEVICE_NAME);
            final String hostName = intent.getStringExtra(EXTRA_HOST_NAME);
            final String curtainJson = intent.getStringExtra(EXTRA_CURTAIN_JSON);
            final int gen = ++connectionGeneration;

            executor.execute(() -> performConnectRoom(
                    gen, roomName, roomSecret, localVip, targetVip, deviceName, hostName, curtainJson
            ));
            return START_NOT_STICKY;
        }

        if (ACTION_CONNECT.equals(action) && intent != null) {
            startForegroundCompat(buildNotification("正在建立 Hachimi P2P 隧道..."));
            final String signalingUrl = intent.getStringExtra(EXTRA_SIGNALING_URL);
            final String accessToken = intent.getStringExtra(EXTRA_ACCESS_TOKEN);
            final String deviceName = intent.getStringExtra(EXTRA_DEVICE_NAME);
            final String hostName = intent.getStringExtra(EXTRA_HOST_NAME);
            final String sessionJson = intent.getStringExtra(EXTRA_SESSION_JSON);
            final String curtainJson = intent.getStringExtra(EXTRA_CURTAIN_JSON);
            final int gen = ++connectionGeneration;

            executor.execute(() -> performConnect(
                    gen, signalingUrl, accessToken, deviceName, hostName, sessionJson, curtainJson
            ));
            return START_NOT_STICKY;
        }

        return START_NOT_STICKY;
    }

    private void performDiscover(
            int gen,
            String roomName,
            String roomSecret,
            String localVip,
            String deviceName
    ) {
        try {
            if (currentState == State.CONNECTED || currentState == State.CONNECTING) {
                return;
            }
            String rawBackupPeers = new HachimiPrefs(this).getCustomBackupPeers();
            List<String> extraPeerUris = parseBackupPeerUris(rawBackupPeers);
            String sig = (roomName == null ? "" : roomName.trim())
                    + "|" + (roomSecret == null ? "" : roomSecret.trim())
                    + "|" + (localVip == null ? "" : localVip.trim())
                    + "|" + rawBackupPeers;

            if (discoveryOnly
                    && processManager != null
                    && processManager.isRunning()
                    && sig.equals(activeDiscoverySignature)) {
                return;
            }

            teardownActiveSessionOnly();

            String effectiveName = (deviceName == null || deviceName.trim().isEmpty())
                    ? "Hachimi-Android" : deviceName.trim();
            processManager.startRoomDiscovery(
                    this,
                    roomName,
                    roomSecret,
                    localVip,
                    effectiveName,
                    extraPeerUris
            );
            if (gen != connectionGeneration) {
                return;
            }
            processManager.waitForRpcPort(DISCOVERY_WAIT_TIMEOUT_MS);
            if (gen != connectionGeneration) {
                return;
            }

            discoveryOnly = true;
            activeDiscoverySignature = sig;
            updateNotification("已加入房间 " + (roomName == null ? "" : roomName.trim()) + " · 正在发现电脑");
        } catch (Exception e) {
            if (e instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
            String msg = e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName();
            LimeLog.warning("Hachimi room discovery startup failed: " + msg);
            synchronized (discoveryLock) {
                discoveryLastError = msg;
            }
            if (processManager != null) {
                processManager.stop();
            }
            discoveryOnly = false;
            activeDiscoverySignature = "";
            if (currentState == State.IDLE) {
                stopForegroundAndSelf();
            }
        } finally {
            synchronized (discoveryLock) {
                discoveryStarting = false;
                discoveryLock.notifyAll();
            }
        }
    }

    private void performStopDiscoveryIfIdle(int gen) {
        if (gen != connectionGeneration || !discoveryOnly || currentState != State.IDLE) {
            return;
        }
        teardownActiveSessionOnly();
        stopForegroundAndSelf();
    }

    private void performConnectRoom(
            int gen,
            String roomName,
            String roomSecret,
            String localVip,
            String targetVip,
            String deviceName,
            String hostName,
            String curtainJson
    ) {
        teardownActiveSessionOnly();
        clearPendingDiscoveryError();

        if (roomName == null || roomName.trim().isEmpty()
                || roomSecret == null || roomSecret.trim().isEmpty()
                || targetVip == null || targetVip.trim().isEmpty()) {
            publishError("房间口令或目标主机虚拟 IP 不能为空");
            stopForegroundAndSelf();
            return;
        }

        HachimiModels.CurtainConfig curtainConfig =
                gson.fromJson(curtainJson, HachimiModels.CurtainConfig.class);

        currentSignalingUrl = "";
        currentAccessToken = "";
        currentDeviceName = (deviceName == null || deviceName.trim().isEmpty())
                ? "Hachimi-Android" : deviceName.trim();
        discoveryOnly = false;
        activeDiscoverySignature = "";

        String cleanTargetIp = HachimiModels.stripCidr(targetVip);
        activeHostName = (hostName == null || hostName.trim().isEmpty()) ? cleanTargetIp : hostName.trim();
        activeSessionId = "room-" + UUID.randomUUID().toString();
        activeLocalBasePort = 0;
        lastErrorMessage = "";
        publishState(State.CONNECTING, activeHostName, 0, activeSessionId, "");

        try {
            String rawBackupPeers = new HachimiPrefs(this).getCustomBackupPeers();
            List<String> extraPeerUris = parseBackupPeerUris(rawBackupPeers);

            EasyTierProcessManager.LocalPorts ports = processManager.startRoomConnect(
                    this,
                    roomName.trim(),
                    roomSecret.trim(),
                    localVip,
                    cleanTargetIp,
                    currentDeviceName,
                    extraPeerUris
            );
            if (gen != connectionGeneration) {
                return;
            }

            processManager.waitForControlPort(CONTROL_WAIT_TIMEOUT_MS);
            if (gen != connectionGeneration) {
                return;
            }

            String controlToken = HachimiModels.deriveRoomControlToken(roomName, roomSecret);
            HostControlClient client = new HostControlClient(ports.localControlPort, controlToken);
            waitForHostControlReady(gen, client, activeSessionId);
            if (gen != connectionGeneration) {
                return;
            }
            applyCurtain(client, activeSessionId, curtainConfig);
            if (gen != connectionGeneration) {
                return;
            }

            controlClient = client;
            activeLocalBasePort = ports.sunshinePorts.httpPort();
            processManager.startHeartbeat(client, activeSessionId);

            updateNotification("已连接 " + activeHostName + " · 127.0.0.1:" + activeLocalBasePort);
            publishState(State.CONNECTED, activeHostName, activeLocalBasePort, activeSessionId, "");
        } catch (Exception e) {
            if (e instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
            LimeLog.severe("Hachimi room tunnel connect failed: " + e.getMessage());
            processManager.stop();
            controlClient = null;
            activeLocalBasePort = 0;
            publishError(e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName());
            stopForegroundAndSelf();
        }
    }

    private void performConnect(
            int gen,
            String signalingUrl,
            String accessToken,
            String deviceName,
            String hostName,
            String sessionJson,
            String curtainJson
    ) {
        // Tear down any existing session cleanly before starting a new one
        teardownActiveSessionOnly();
        clearPendingDiscoveryError();

        HachimiModels.CreateSessionResponse sessionResp =
                gson.fromJson(sessionJson, HachimiModels.CreateSessionResponse.class);
        HachimiModels.CurtainConfig curtainConfig =
                gson.fromJson(curtainJson, HachimiModels.CurtainConfig.class);

        if (sessionResp == null || sessionResp.grant == null) {
            publishError("无效的会话响应 (grant 为空)");
            stopForegroundAndSelf();
            return;
        }

        currentSignalingUrl = signalingUrl == null ? "" : signalingUrl;
        currentAccessToken = accessToken == null ? "" : accessToken;
        currentDeviceName = (deviceName == null || deviceName.trim().isEmpty())
                ? "Hachimi-Android" : deviceName.trim();
        discoveryOnly = false;
        activeDiscoverySignature = "";

        activeHostName = hostName == null ? "Remote PC" : hostName;
        activeSessionId = sessionResp.grant.sessionId == null ? "" : sessionResp.grant.sessionId;
        activeLocalBasePort = 0;
        lastErrorMessage = "";
        publishState(State.CONNECTING, activeHostName, 0, activeSessionId, "");

        try {
            String rawBackupPeers = new HachimiPrefs(this).getCustomBackupPeers();
            List<String> extraPeerUris = parseBackupPeerUris(rawBackupPeers);
            EasyTierProcessManager.LocalPorts ports = processManager.start(
                    currentDeviceName,
                    sessionResp.grant,
                    sessionResp.hostControlPort,
                    extraPeerUris
            );
            if (gen != connectionGeneration) {
                return;
            }

            processManager.waitForControlPort(CONTROL_WAIT_TIMEOUT_MS);
            if (gen != connectionGeneration) {
                return;
            }

            HostControlClient client = new HostControlClient(ports.localControlPort, sessionResp.controlToken);
            waitForHostControlReady(gen, client, activeSessionId);
            if (gen != connectionGeneration) {
                return;
            }
            applyCurtain(client, activeSessionId, curtainConfig);
            if (gen != connectionGeneration) {
                return;
            }

            controlClient = client;
            activeLocalBasePort = ports.sunshinePorts.httpPort();
            processManager.startHeartbeat(client, activeSessionId);

            updateNotification("已连接 " + activeHostName + " · 127.0.0.1:" + activeLocalBasePort);
            publishState(State.CONNECTED, activeHostName, activeLocalBasePort, activeSessionId, "");
        } catch (Exception e) {
            if (e instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
            LimeLog.severe("Hachimi tunnel connect failed: " + e.getMessage());
            processManager.stop();
            controlClient = null;
            bestEffortDeleteSignalingSession(currentSignalingUrl, currentAccessToken, activeSessionId);
            activeLocalBasePort = 0;
            publishError(e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName());
            stopForegroundAndSelf();
        }
    }

    private void waitForHostControlReady(
            int gen,
            HostControlClient client,
            String sessionId
    ) throws IOException, InterruptedException {
        long deadline = System.currentTimeMillis() + HOST_CONTROL_READY_TIMEOUT_MS;
        IOException lastError = null;
        while (true) {
            if (gen != connectionGeneration) {
                return;
            }
            if (!processManager.isRunning()) {
                throw new IOException("EasyTier 子进程在等待远端控制通道就绪时提前退出");
            }
            try {
                HachimiModels.HostControlResponse resp = client.getStatus(sessionId, HOST_CONTROL_PROBE_TIMEOUT_MS);
                if (resp != null && resp.ok) {
                    return;
                }
            } catch (HostControlClient.HostRejectedException e) {
                throw new IOException("远端主机拒绝连接（鉴权失败或命令被拒绝）: " + e.getMessage(), e);
            } catch (IOException e) {
                lastError = e;
            }

            if (gen != connectionGeneration) {
                return;
            }
            if (!processManager.isRunning()) {
                throw new IOException("EasyTier 子进程在等待远端控制通道就绪时提前退出");
            }

            long remaining = deadline - System.currentTimeMillis();
            if (remaining <= 0) {
                String detail = (lastError != null && lastError.getMessage() != null && !lastError.getMessage().trim().isEmpty())
                        ? "（最后错误: " + lastError.getMessage() + "）"
                        : "";
                throw new IOException("等待远端主机控制通道就绪超时（20s），请检查双方网络、房间口令或远端 Hachimi 主机端是否已启动" + detail, lastError);
            }
            Thread.sleep(Math.min(HOST_CONTROL_PROBE_INTERVAL_MS, remaining));
        }
    }

    private void applyCurtain(
            HostControlClient client,
            String sessionId,
            HachimiModels.CurtainConfig curtain
    ) throws IOException {
        HachimiModels.CurtainConfig targetCurtain = curtain != null
                ? curtain : HachimiModels.CurtainConfig.virtualDisplayBlackout();
        try {
            client.setCurtain(sessionId, targetCurtain);
        } catch (HostControlClient.HostRejectedException e) {
            throw new IOException("远端主机拒绝设置隐私屏: " + e.getMessage(), e);
        }
    }

    private void performDisconnect(int gen, boolean stopServiceAfter) {
        if (gen != connectionGeneration) {
            return;
        }
        teardownActiveSessionOnly();
        activeHostName = "";
        activeLocalBasePort = 0;
        activeSessionId = "";
        lastErrorMessage = "";
        publishState(State.IDLE, "", 0, "", "");
        if (stopServiceAfter) {
            stopForegroundAndSelf();
        }
    }

    private void teardownActiveSessionOnly() {
        HostControlClient client = controlClient;
        String sid = activeSessionId;
        String sigUrl = currentSignalingUrl;
        String token = currentAccessToken;

        controlClient = null;
        discoveryOnly = false;
        activeDiscoverySignature = "";

        if (client != null && sid != null && !sid.isEmpty()) {
            try {
                client.endSession(sid);
            } catch (IOException e) {
                LimeLog.warning("Hachimi end_session failed (ignored during teardown): " + e.getMessage());
            }
        }

        if (processManager != null) {
            processManager.stop();
        }

        bestEffortDeleteSignalingSession(sigUrl, token, sid);
    }

    private static void clearPendingDiscoveryError() {
        synchronized (discoveryLock) {
            discoveryStarting = false;
            discoveryLastError = "";
            discoveryLock.notifyAll();
        }
    }

    private static List<String> parseBackupPeerUris(String raw) {
        List<String> result = new ArrayList<>();
        if (raw == null || raw.trim().isEmpty()) {
            return result;
        }
        String[] parts = raw.split("[\\r\\n,]+");
        for (String part : parts) {
            String trimmed = part.trim();
            if (!trimmed.isEmpty()) {
                result.add(trimmed);
            }
        }
        return result;
    }

    private static void bestEffortDeleteSignalingSession(String sigUrl, String token, String sid) {
        if (sigUrl == null || sigUrl.trim().isEmpty() || sid == null || sid.trim().isEmpty()) {
            return;
        }
        try {
            new HachimiSignalingClient(sigUrl, token).deleteSession(sid);
        } catch (Exception e) {
            LimeLog.warning("Hachimi delete_session failed (ignored during teardown): " + e.getMessage());
        }
    }

    private void publishError(String message) {
        publishState(State.ERROR, activeHostName, 0, activeSessionId, message);
    }

    private static void publishState(
            State state,
            String hostName,
            int localBasePort,
            String sessionId,
            String errorMessage
    ) {
        currentState = state;
        lastErrorMessage = errorMessage == null ? "" : errorMessage;
        mainHandler.post(() -> {
            for (TunnelListener l : listeners) {
                l.onTunnelStateChanged(state, hostName, localBasePort, sessionId, lastErrorMessage);
            }
        });
    }

    private void ensureNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            NotificationChannel channel = new NotificationChannel(
                    CHANNEL_ID,
                    "Hachimi P2P 隧道",
                    NotificationManager.IMPORTANCE_LOW
            );
            channel.setDescription("保持 Hachimi --no-tun P2P 串流隧道在后台稳定运行");
            NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
            if (nm != null) {
                nm.createNotificationChannel(channel);
            }
        }
    }

    private Notification buildNotification(String detailText) {
        Intent openIntent = new Intent(this, HachimiHubActivity.class);
        openIntent.setFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        int flags = Build.VERSION.SDK_INT >= Build.VERSION_CODES.M
                ? PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE
                : PendingIntent.FLAG_UPDATE_CURRENT;
        PendingIntent pi = PendingIntent.getActivity(this, 0, openIntent, flags);

        Notification.Builder builder = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
                ? new Notification.Builder(this, CHANNEL_ID)
                : new Notification.Builder(this);
        builder.setContentTitle("Hachimi P2P 隧道运行中（无需 VPN）")
                .setContentText(detailText)
                .setSmallIcon(R.drawable.ic_hachimi_tunnel)
                .setOngoing(true)
                .setContentIntent(pi);
        return builder.build();
    }

    private void startForegroundCompat(Notification notification) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC);
        } else {
            startForeground(NOTIFICATION_ID, notification);
        }
    }

    private void updateNotification(String detailText) {
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        if (nm != null) {
            nm.notify(NOTIFICATION_ID, buildNotification(detailText));
        }
    }

    private void stopForegroundAndSelf() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            stopForeground(STOP_FOREGROUND_REMOVE);
        } else {
            stopForeground(true);
        }
        stopSelf();
    }

    @Override
    public void onDestroy() {
        super.onDestroy();
        teardownActiveSessionOnly();
        clearPendingDiscoveryError();
        executor.shutdownNow();
        if (activeInstance == this) {
            activeInstance = null;
        }
        currentState = State.IDLE;
        activeHostName = "";
        activeLocalBasePort = 0;
        activeSessionId = "";
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
