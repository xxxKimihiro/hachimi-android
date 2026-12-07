package com.limelight.hachimi;

import android.Manifest;
import android.app.Activity;
import android.app.Service;
import android.content.ComponentName;
import android.content.Intent;
import android.content.ServiceConnection;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.os.Bundle;
import android.os.IBinder;
import android.text.InputType;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.RadioButton;
import android.widget.RadioGroup;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import com.limelight.computers.ComputerManagerService;
import com.limelight.nvstream.http.ComputerDetails;
import com.limelight.utils.UiHelper;

import java.io.IOException;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Self-contained Hachimi control hub inside Moonlight:
 * - Signaling server configuration & account login/register
 * - Cloud PC device list + one-tap --no-tun EasyTier connection
 * - 9-digit pair code + 6-digit passcode quick connect
 * - Privacy curtain mode selection & live switching
 * - Manual 4-digit PIN auto-approval & disconnect controls
 */
public final class HachimiHubActivity extends Activity implements HachimiTunnelService.TunnelListener {

    public static final String RESULT_HOST_PORT = "hachimi_host_port";
    public static final String RESULT_HOST_UUID = "hachimi_host_uuid";

    private static final int REQ_POST_NOTIFICATIONS = 48102;

    private static final int COLOR_BG = Color.parseColor("#050711");
    private static final int COLOR_CARD = Color.parseColor("#141329");
    private static final int COLOR_INPUT_BG = Color.parseColor("#090B1A");
    private static final int COLOR_BORDER = Color.parseColor("#24FFFFFF");
    private static final int COLOR_TEXT_PRIMARY = Color.parseColor("#F7F5FF");
    private static final int COLOR_TEXT_SECONDARY = Color.parseColor("#A5A0B8");
    private static final int COLOR_ACCENT = Color.parseColor("#7C3AED");
    private static final int COLOR_ACCENT_SOFT = Color.parseColor("#2A7C3AED");
    private static final int COLOR_CONNECTED = Color.parseColor("#42D69B");
    private static final int COLOR_WARNING = Color.parseColor("#FFB454");
    private static final int COLOR_DESTRUCTIVE = Color.parseColor("#FF6B7A");

    private HachimiPrefs prefs;
    private final ExecutorService ioExecutor = Executors.newCachedThreadPool();

    private ComputerManagerService.ComputerManagerBinder managerBinder;
    private final ServiceConnection cmsConnection = new ServiceConnection() {
        @Override
        public void onServiceConnected(ComponentName name, IBinder service) {
            final ComputerManagerService.ComputerManagerBinder localBinder =
                    (ComputerManagerService.ComputerManagerBinder) service;
            ioExecutor.execute(() -> {
                localBinder.waitForReady();
                managerBinder = localBinder;
            });
        }

        @Override
        public void onServiceDisconnected(ComponentName name) {
            managerBinder = null;
        }
    };

    // Status Views
    private TextView statusTitleView;
    private TextView statusDetailView;
    private LinearLayout activeControlsBox;
    private EditText manualPinInput;
    private Button enterMoonlightButton;
    private Button sendPinButton;
    private Button disconnectButton;

    // Signaling & Auth Views
    private EditText signalingUrlInput;
    private EditText backupPeersInput;
    private LinearLayout authFormBox;
    private LinearLayout authLoggedInBox;
    private EditText usernameInput;
    private EditText passwordInput;
    private TextView loggedInSummaryView;

    // Device List Views
    private LinearLayout devicesContainer;
    private TextView devicesEmptyView;
    private Button refreshDevicesButton;

    // Pair Code Views
    private EditText pairCodeInput;
    private EditText passcodeInput;

    // Curtain Views
    private RadioGroup curtainGroup;
    private RadioButton radioBlackout;
    private RadioButton radioWallpaper;
    private RadioButton radioOff;
    private EditText wallpaperPathInput;
    private Button applyCurtainButton;

    private volatile boolean pendingAutoLaunchToMoonlight = false;
    private volatile boolean addingHostToMoonlight = false;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        prefs = new HachimiPrefs(this);

        configureSystemBars();
        buildUi();

        bindService(new Intent(this, ComputerManagerService.class), cmsConnection, Service.BIND_AUTO_CREATE);
        requestNotificationPermissionIfNeeded();
    }

    @Override
    protected void onStart() {
        super.onStart();
        HachimiTunnelService.addListener(this);
        syncTunnelStatusUi(
                HachimiTunnelService.getState(),
                HachimiTunnelService.getActiveHostName(),
                HachimiTunnelService.getActiveLocalBasePort(),
                HachimiTunnelService.getActiveSessionId(),
                HachimiTunnelService.getLastErrorMessage()
        );
        if (prefs.isLoggedIn() && !prefs.getSignalingUrl().isEmpty()) {
            refreshDevicesQuietly();
        }
    }

    @Override
    protected void onStop() {
        super.onStop();
        HachimiTunnelService.removeListener(this);
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        if (managerBinder != null) {
            unbindService(cmsConnection);
            managerBinder = null;
        }
        ioExecutor.shutdownNow();
    }

    private void configureSystemBars() {
        Window window = getWindow();
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
            window.addFlags(WindowManager.LayoutParams.FLAG_DRAWS_SYSTEM_BAR_BACKGROUNDS);
            window.setStatusBarColor(COLOR_BG);
            window.setNavigationBarColor(COLOR_BG);
        }
    }

    private void requestNotificationPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT >= 33) {
            if (checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, REQ_POST_NOTIFICATIONS);
            }
        }
    }

    private void buildUi() {
        ScrollView scroll = new ScrollView(this);
        scroll.setBackgroundColor(COLOR_BG);
        scroll.setFillViewport(true);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        int padH = dp(18);
        int padV = dp(16);
        root.setPadding(padH, padV, padH, dp(28));
        scroll.addView(root, new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        // Top Bar
        LinearLayout topBar = new LinearLayout(this);
        topBar.setOrientation(LinearLayout.HORIZONTAL);
        topBar.setGravity(Gravity.CENTER_VERTICAL);
        root.addView(topBar, marginBottom(dp(14)));

        Button backBtn = createButton("返回", COLOR_CARD, COLOR_TEXT_PRIMARY);
        backBtn.setOnClickListener(v -> finish());
        LinearLayout.LayoutParams backLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, dp(40));
        backLp.rightMargin = dp(12);
        topBar.addView(backBtn, backLp);

        LinearLayout titleCol = new LinearLayout(this);
        titleCol.setOrientation(LinearLayout.VERTICAL);
        TextView title = new TextView(this);
        title.setText("Hachimi 远控中心");
        title.setTextColor(COLOR_TEXT_PRIMARY);
        title.setTextSize(20f);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        titleCol.addView(title);

        TextView subtitle = new TextView(this);
        subtitle.setText("自包含 --no-tun P2P 隧道 · 零 VPN 冲突");
        subtitle.setTextColor(COLOR_TEXT_SECONDARY);
        subtitle.setTextSize(12f);
        titleCol.addView(subtitle);
        topBar.addView(titleCol, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        // 1. Tunnel Status Card
        LinearLayout statusCard = createCard();
        root.addView(statusCard, marginBottom(dp(12)));

        statusTitleView = createSectionTitle("隧道状态：未连接");
        statusCard.addView(statusTitleView);

        statusDetailView = createHintText("选择云端电脑或输入 9 位协助码即可建立加密直连。");
        statusCard.addView(statusDetailView, marginTop(dp(4)));

        activeControlsBox = new LinearLayout(this);
        activeControlsBox.setOrientation(LinearLayout.VERTICAL);
        activeControlsBox.setVisibility(View.GONE);
        statusCard.addView(activeControlsBox, marginTop(dp(12)));

        enterMoonlightButton = createButton("添加 127.0.0.1 并进入 Moonlight 秒连", COLOR_ACCENT, COLOR_TEXT_PRIMARY);
        enterMoonlightButton.setOnClickListener(v -> addLocalHostAndReturnToMoonlight());
        activeControlsBox.addView(enterMoonlightButton, fullWidthLp(dp(44)));

        LinearLayout pinRow = new LinearLayout(this);
        pinRow.setOrientation(LinearLayout.HORIZONTAL);
        pinRow.setGravity(Gravity.CENTER_VERTICAL);
        activeControlsBox.addView(pinRow, marginTop(dp(10)));

        manualPinInput = createInput("输入 4 位配对 PIN（通常自动审批）",
                InputType.TYPE_CLASS_NUMBER);
        LinearLayout.LayoutParams pinInputLp = new LinearLayout.LayoutParams(
                0, dp(42), 1f);
        pinInputLp.rightMargin = dp(8);
        pinRow.addView(manualPinInput, pinInputLp);

        sendPinButton = createButton("发送 PIN 审批", COLOR_ACCENT_SOFT, COLOR_TEXT_PRIMARY);
        sendPinButton.setOnClickListener(v -> onManualApprovePin());
        pinRow.addView(sendPinButton, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, dp(42)));

        disconnectButton = createButton("断开隧道并关闭远端隐私屏", COLOR_DESTRUCTIVE, COLOR_BG);
        disconnectButton.setOnClickListener(v -> {
            pendingAutoLaunchToMoonlight = false;
            HachimiTunnelService.disconnect(this);
        });
        LinearLayout.LayoutParams discLp = fullWidthLp(dp(42));
        discLp.topMargin = dp(10);
        activeControlsBox.addView(disconnectButton, discLp);

        // 2. Signaling & Auth Card
        LinearLayout authCard = createCard();
        root.addView(authCard, marginBottom(dp(12)));
        authCard.addView(createSectionTitle("信令服务器与账号"));

        signalingUrlInput = createInput("信令服务器地址（例如 http://1.2.3.4:8080）",
                InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        signalingUrlInput.setText(prefs.getSignalingUrl());
        authCard.addView(signalingUrlInput, marginTop(dp(8)));

        authCard.addView(createHintText("备用牵线地址（选填，不填则仅用公共节点）"), marginTop(dp(10)));

        LinearLayout backupPeersRow = new LinearLayout(this);
        backupPeersRow.setOrientation(LinearLayout.HORIZONTAL);
        backupPeersRow.setGravity(Gravity.CENTER_VERTICAL);
        authCard.addView(backupPeersRow, marginTop(dp(6)));

        backupPeersInput = createInput("wss://your-domain/hachimi-et",
                InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI | InputType.TYPE_TEXT_FLAG_MULTI_LINE);
        backupPeersInput.setSingleLine(false);
        backupPeersInput.setMinLines(1);
        backupPeersInput.setMaxLines(3);
        backupPeersInput.setText(prefs.getCustomBackupPeers());
        LinearLayout.LayoutParams backupInputLp = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        backupInputLp.rightMargin = dp(8);
        backupPeersRow.addView(backupPeersInput, backupInputLp);

        Button saveBackupPeersBtn = createButton("保存", COLOR_ACCENT_SOFT, COLOR_TEXT_PRIMARY);
        saveBackupPeersBtn.setOnClickListener(v -> {
            String saved = saveBackupPeersFromUi();
            toast(saved.isEmpty() ? "已清空备用牵线地址（仅使用公共节点）" : "已保存备用牵线地址");
        });
        backupPeersRow.addView(saveBackupPeersBtn, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, dp(40)));

        authFormBox = new LinearLayout(this);
        authFormBox.setOrientation(LinearLayout.VERTICAL);
        authCard.addView(authFormBox, marginTop(dp(8)));

        usernameInput = createInput("用户名（3-32 位非空白字符）",
                InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD);
        authFormBox.addView(usernameInput);

        passwordInput = createInput("密码（至少 8 位）",
                InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        authFormBox.addView(passwordInput, marginTop(dp(8)));

        LinearLayout authBtnRow = new LinearLayout(this);
        authBtnRow.setOrientation(LinearLayout.HORIZONTAL);
        authFormBox.addView(authBtnRow, marginTop(dp(10)));

        Button loginBtn = createButton("登录", COLOR_ACCENT, COLOR_TEXT_PRIMARY);
        loginBtn.setOnClickListener(v -> onAuthSubmit(false));
        LinearLayout.LayoutParams halfBtn = new LinearLayout.LayoutParams(0, dp(42), 1f);
        halfBtn.rightMargin = dp(8);
        authBtnRow.addView(loginBtn, halfBtn);

        Button registerBtn = createButton("注册并登录", COLOR_ACCENT_SOFT, COLOR_TEXT_PRIMARY);
        registerBtn.setOnClickListener(v -> onAuthSubmit(true));
        authBtnRow.addView(registerBtn, new LinearLayout.LayoutParams(0, dp(42), 1f));

        authLoggedInBox = new LinearLayout(this);
        authLoggedInBox.setOrientation(LinearLayout.HORIZONTAL);
        authLoggedInBox.setGravity(Gravity.CENTER_VERTICAL);
        authCard.addView(authLoggedInBox, marginTop(dp(8)));

        loggedInSummaryView = createHintText("");
        loggedInSummaryView.setTextColor(COLOR_CONNECTED);
        authLoggedInBox.addView(loggedInSummaryView, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        Button logoutBtn = createButton("退出登录", COLOR_INPUT_BG, COLOR_DESTRUCTIVE);
        logoutBtn.setOnClickListener(v -> {
            prefs.clearAuth();
            syncAuthUi();
            renderDevices(null);
        });
        authLoggedInBox.addView(logoutBtn, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, dp(38)));

        // 3. My Cloud PCs Card
        LinearLayout devicesCard = createCard();
        root.addView(devicesCard, marginBottom(dp(12)));

        LinearLayout devicesHeader = new LinearLayout(this);
        devicesHeader.setOrientation(LinearLayout.HORIZONTAL);
        devicesHeader.setGravity(Gravity.CENTER_VERTICAL);
        devicesCard.addView(devicesHeader);

        TextView devicesTitle = createSectionTitle("我的云端电脑");
        devicesHeader.addView(devicesTitle, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        refreshDevicesButton = createButton("刷新列表", COLOR_ACCENT_SOFT, COLOR_TEXT_PRIMARY);
        refreshDevicesButton.setOnClickListener(v -> onRefreshDevices());
        devicesHeader.addView(refreshDevicesButton, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, dp(36)));

        devicesEmptyView = createHintText("登录后点击「刷新列表」查看同账号在线主机。");
        devicesCard.addView(devicesEmptyView, marginTop(dp(8)));

        devicesContainer = new LinearLayout(this);
        devicesContainer.setOrientation(LinearLayout.VERTICAL);
        devicesCard.addView(devicesContainer, marginTop(dp(8)));

        // 4. 9-Digit Temporary Pair Code Card
        LinearLayout pairCard = createCard();
        root.addView(pairCard, marginBottom(dp(12)));
        pairCard.addView(createSectionTitle("9 位临时协助码直连"));
        pairCard.addView(createHintText("无需同账号，输入主机生成的 9 位协助码与 6 位密码即可直连。"), marginTop(dp(2)));

        LinearLayout codeRow = new LinearLayout(this);
        codeRow.setOrientation(LinearLayout.HORIZONTAL);
        pairCard.addView(codeRow, marginTop(dp(8)));

        pairCodeInput = createInput("9 位协助码", InputType.TYPE_CLASS_NUMBER);
        LinearLayout.LayoutParams codeLp = new LinearLayout.LayoutParams(0, dp(42), 1.3f);
        codeLp.rightMargin = dp(8);
        codeRow.addView(pairCodeInput, codeLp);

        passcodeInput = createInput("6 位密码", InputType.TYPE_CLASS_NUMBER);
        codeRow.addView(passcodeInput, new LinearLayout.LayoutParams(0, dp(42), 1f));

        Button redeemBtn = createButton("协助码直连", COLOR_ACCENT, COLOR_TEXT_PRIMARY);
        redeemBtn.setOnClickListener(v -> onRedeemPairCode());
        LinearLayout.LayoutParams redeemLp = fullWidthLp(dp(42));
        redeemLp.topMargin = dp(10);
        pairCard.addView(redeemBtn, redeemLp);

        // 5. Privacy Curtain Card
        LinearLayout curtainCard = createCard();
        root.addView(curtainCard);
        curtainCard.addView(createSectionTitle("远端隐私屏模式"));

        curtainGroup = new RadioGroup(this);
        curtainGroup.setOrientation(RadioGroup.VERTICAL);
        curtainCard.addView(curtainGroup, marginTop(dp(6)));

        radioBlackout = createRadio("熄屏防偷窥（虚拟屏黑屏）");
        radioWallpaper = createRadio("自定义壁纸遮罩（锁定本地键鼠）");
        radioOff = createRadio("关闭隐私屏");
        curtainGroup.addView(radioBlackout);
        curtainGroup.addView(radioWallpaper);
        curtainGroup.addView(radioOff);

        wallpaperPathInput = createInput("远端主机壁纸图片路径（可选，例如 C:\\wall.jpg）",
                InputType.TYPE_CLASS_TEXT);
        wallpaperPathInput.setText(prefs.getWallpaperPath());
        curtainCard.addView(wallpaperPathInput, marginTop(dp(8)));

        String savedMode = prefs.getCurtainMode();
        if (HachimiModels.CurtainConfig.MODE_OFF.equals(savedMode)) {
            radioOff.setChecked(true);
        } else if (HachimiModels.CurtainConfig.MODE_WALLPAPER_OVERLAY.equals(savedMode)) {
            radioWallpaper.setChecked(true);
        } else {
            radioBlackout.setChecked(true);
        }
        updateWallpaperInputVisibility();

        curtainGroup.setOnCheckedChangeListener((group, checkedId) -> {
            saveCurtainPrefsFromUi();
            updateWallpaperInputVisibility();
        });

        applyCurtainButton = createButton("立即切换当前隧道隐私屏", COLOR_ACCENT_SOFT, COLOR_TEXT_PRIMARY);
        applyCurtainButton.setOnClickListener(v -> {
            saveCurtainPrefsFromUi();
            HachimiTunnelService.setCurtainAsync(prefs.buildCurtainConfig(), new HachimiTunnelService.ActionCallback() {
                @Override
                public void onSuccess(String message) {
                    toast(message);
                }

                @Override
                public void onError(String errorMessage) {
                    toast("切换隐私屏失败: " + errorMessage);
                }
            });
        });
        LinearLayout.LayoutParams applyLp = fullWidthLp(dp(40));
        applyLp.topMargin = dp(8);
        curtainCard.addView(applyCurtainButton, applyLp);

        setContentView(scroll);
        syncAuthUi();
    }

    private void syncAuthUi() {
        if (prefs.isLoggedIn()) {
            authFormBox.setVisibility(View.GONE);
            authLoggedInBox.setVisibility(View.VISIBLE);
            String name = prefs.getUsername().isEmpty() ? prefs.getUserId() : prefs.getUsername();
            loggedInSummaryView.setText("已登录: " + name + " · 本机: " + prefs.getDeviceName());
        } else {
            authFormBox.setVisibility(View.VISIBLE);
            authLoggedInBox.setVisibility(View.GONE);
        }
    }

    private void updateWallpaperInputVisibility() {
        wallpaperPathInput.setVisibility(radioWallpaper.isChecked() ? View.VISIBLE : View.GONE);
    }

    private void saveCurtainPrefsFromUi() {
        String mode = HachimiModels.CurtainConfig.MODE_VIRTUAL_DISPLAY_BLACKOUT;
        if (radioOff.isChecked()) {
            mode = HachimiModels.CurtainConfig.MODE_OFF;
        } else if (radioWallpaper.isChecked()) {
            mode = HachimiModels.CurtainConfig.MODE_WALLPAPER_OVERLAY;
        }
        prefs.setCurtainMode(mode);
        prefs.setWallpaperPath(wallpaperPathInput.getText().toString().trim());
    }

    private String saveBackupPeersFromUi() {
        String raw = backupPeersInput.getText().toString().trim();
        prefs.setCustomBackupPeers(raw);
        return prefs.getCustomBackupPeers();
    }

    private String readAndSaveSignalingUrl() {
        String url = signalingUrlInput.getText().toString().trim();
        if (url.isEmpty()) {
            toast("请先填写信令服务器地址");
            return null;
        }
        prefs.setSignalingUrl(url);
        return prefs.getSignalingUrl();
    }

    private void onAuthSubmit(boolean isRegister) {
        final String url = readAndSaveSignalingUrl();
        if (url == null) {
            return;
        }
        final String username = usernameInput.getText().toString().trim();
        final String password = passwordInput.getText().toString();
        if (username.isEmpty() || password.isEmpty()) {
            toast("请输入用户名和密码");
            return;
        }

        ioExecutor.execute(() -> {
            try {
                HachimiSignalingClient client = new HachimiSignalingClient(url, "");
                HachimiModels.AuthResponse auth = isRegister
                        ? client.register(username, password)
                        : client.login(username, password);
                prefs.saveAuth(auth);

                HachimiSignalingClient authedClient = new HachimiSignalingClient(url, auth.accessToken);
                authedClient.registerDevice(buildSelfDeviceSummary(auth.userId));
                List<HachimiModels.DeviceSummary> devices = authedClient.listDevices(auth.userId);

                runOnUiThread(() -> {
                    syncAuthUi();
                    renderDevices(devices);
                    toast((isRegister ? "注册" : "登录") + "成功");
                });
            } catch (Exception e) {
                runOnUiThread(() -> toast((isRegister ? "注册" : "登录") + "失败: " + e.getMessage()));
            }
        });
    }

    private void onRefreshDevices() {
        final String url = readAndSaveSignalingUrl();
        if (url == null) {
            return;
        }
        if (!prefs.isLoggedIn()) {
            toast("请先登录账号");
            return;
        }
        refreshDevicesButton.setEnabled(false);
        ioExecutor.execute(() -> {
            try {
                HachimiSignalingClient client = new HachimiSignalingClient(url, prefs.getAccessToken());
                List<HachimiModels.DeviceSummary> devices = client.listDevices(prefs.getUserId());
                runOnUiThread(() -> {
                    refreshDevicesButton.setEnabled(true);
                    renderDevices(devices);
                });
            } catch (Exception e) {
                runOnUiThread(() -> {
                    refreshDevicesButton.setEnabled(true);
                    toast("获取设备列表失败: " + e.getMessage());
                });
            }
        });
    }

    private void refreshDevicesQuietly() {
        final String url = prefs.getSignalingUrl();
        if (url.isEmpty() || !prefs.isLoggedIn()) {
            return;
        }
        ioExecutor.execute(() -> {
            try {
                HachimiSignalingClient client = new HachimiSignalingClient(url, prefs.getAccessToken());
                List<HachimiModels.DeviceSummary> devices = client.listDevices(prefs.getUserId());
                runOnUiThread(() -> renderDevices(devices));
            } catch (Exception ignored) {
            }
        });
    }

    private void renderDevices(List<HachimiModels.DeviceSummary> devices) {
        devicesContainer.removeAllViews();
        if (devices == null || devices.isEmpty()) {
            devicesEmptyView.setVisibility(View.VISIBLE);
            return;
        }

        String myDeviceId = prefs.getDeviceId();
        int count = 0;
        for (final HachimiModels.DeviceSummary d : devices) {
            if (d == null || myDeviceId.equals(d.deviceId)) {
                continue;
            }
            if ("controller".equalsIgnoreCase(d.role)) {
                continue;
            }
            count++;

            LinearLayout row = new LinearLayout(this);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(Gravity.CENTER_VERTICAL);
            GradientDrawable bg = new GradientDrawable();
            bg.setColor(COLOR_INPUT_BG);
            bg.setCornerRadius(dp(10));
            bg.setStroke(dp(1), COLOR_BORDER);
            row.setBackground(bg);
            row.setPadding(dp(12), dp(10), dp(12), dp(10));

            LinearLayout infoCol = new LinearLayout(this);
            infoCol.setOrientation(LinearLayout.VERTICAL);
            TextView nameTv = new TextView(this);
            nameTv.setText(d.name == null || d.name.isEmpty() ? d.deviceId : d.name);
            nameTv.setTextColor(COLOR_TEXT_PRIMARY);
            nameTv.setTextSize(14f);
            nameTv.setTypeface(Typeface.DEFAULT_BOLD);
            infoCol.addView(nameTv);

            TextView metaTv = new TextView(this);
            String statusLabel = d.online ? "在线" : "离线";
            metaTv.setText(statusLabel + " · " + (d.os == null ? "unknown" : d.os));
            metaTv.setTextColor(d.online ? COLOR_CONNECTED : COLOR_TEXT_SECONDARY);
            metaTv.setTextSize(11f);
            infoCol.addView(metaTv);

            row.addView(infoCol, new LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

            Button connectBtn = createButton(
                    d.online ? "一键连接" : "离线",
                    d.online ? COLOR_ACCENT : COLOR_CARD,
                    d.online ? COLOR_TEXT_PRIMARY : COLOR_TEXT_SECONDARY
            );
            connectBtn.setEnabled(d.online);
            connectBtn.setOnClickListener(v -> connectToCloudDevice(d));
            row.addView(connectBtn, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, dp(38)));

            LinearLayout.LayoutParams rowLp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            rowLp.bottomMargin = dp(8);
            devicesContainer.addView(row, rowLp);
        }

        devicesEmptyView.setVisibility(count == 0 ? View.VISIBLE : View.GONE);
        if (count == 0) {
            devicesEmptyView.setText("暂无可连接的云端主机，请确认电脑端 hachimi-hostd 已在线。");
        }
    }

    private void connectToCloudDevice(final HachimiModels.DeviceSummary target) {
        final String url = readAndSaveSignalingUrl();
        if (url == null) {
            return;
        }
        if (!prefs.isLoggedIn()) {
            toast("请先登录账号");
            return;
        }
        saveBackupPeersFromUi();
        saveCurtainPrefsFromUi();
        final HachimiModels.CurtainConfig curtain = prefs.buildCurtainConfig();

        pendingAutoLaunchToMoonlight = true;
        syncTunnelStatusUi(HachimiTunnelService.State.CONNECTING, target.name, 0, "", "");

        ioExecutor.execute(() -> {
            try {
                HachimiSignalingClient client = new HachimiSignalingClient(url, prefs.getAccessToken());
                // Ensure controller device record exists on signaling server before creating session
                client.registerDevice(buildSelfDeviceSummary(prefs.getUserId()));
                HachimiModels.CreateSessionResponse resp = client.createSession(
                        prefs.getDeviceId(),
                        target.deviceId,
                        curtain
                );
                HachimiTunnelService.startTunnel(
                        this,
                        url,
                        prefs.getAccessToken(),
                        prefs.getDeviceName(),
                        target.name,
                        resp,
                        curtain
                );
            } catch (Exception e) {
                pendingAutoLaunchToMoonlight = false;
                runOnUiThread(() -> {
                    syncTunnelStatusUi(HachimiTunnelService.State.ERROR, target.name, 0, "", e.getMessage());
                    toast("创建会话失败: " + e.getMessage());
                });
            }
        });
    }

    private void onRedeemPairCode() {
        final String url = readAndSaveSignalingUrl();
        if (url == null) {
            return;
        }
        final String pairCode = pairCodeInput.getText().toString().trim();
        final String passcode = passcodeInput.getText().toString().trim();
        if (pairCode.isEmpty() || passcode.isEmpty()) {
            toast("请输入 9 位协助码和 6 位访问密码");
            return;
        }
        saveBackupPeersFromUi();
        saveCurtainPrefsFromUi();
        final HachimiModels.CurtainConfig curtain = prefs.buildCurtainConfig();

        pendingAutoLaunchToMoonlight = true;
        final String hostLabel = "协助码 " + pairCode;
        syncTunnelStatusUi(HachimiTunnelService.State.CONNECTING, hostLabel, 0, "", "");

        ioExecutor.execute(() -> {
            try {
                HachimiSignalingClient client = new HachimiSignalingClient(url, prefs.getAccessToken());
                if (prefs.isLoggedIn()) {
                    try {
                        client.registerDevice(buildSelfDeviceSummary(prefs.getUserId()));
                    } catch (IOException ignored) {
                    }
                }
                HachimiModels.CreateSessionResponse resp = client.redeemPairCode(
                        prefs.getDeviceId(),
                        pairCode,
                        passcode,
                        curtain
                );
                HachimiTunnelService.startTunnel(
                        this,
                        url,
                        prefs.getAccessToken(),
                        prefs.getDeviceName(),
                        hostLabel,
                        resp,
                        curtain
                );
            } catch (Exception e) {
                pendingAutoLaunchToMoonlight = false;
                runOnUiThread(() -> {
                    syncTunnelStatusUi(HachimiTunnelService.State.ERROR, hostLabel, 0, "", e.getMessage());
                    toast("协助码连接失败: " + e.getMessage());
                });
            }
        });
    }

    private void onManualApprovePin() {
        String pin = manualPinInput.getText().toString().trim();
        if (pin.length() != 4) {
            toast("请输入 4 位数字 PIN");
            return;
        }
        sendPinButton.setEnabled(false);
        HachimiTunnelService.approvePinAsync(pin, prefs.getDeviceName(), new HachimiTunnelService.ActionCallback() {
            @Override
            public void onSuccess(String message) {
                sendPinButton.setEnabled(true);
                toast(message);
            }

            @Override
            public void onError(String errorMessage) {
                sendPinButton.setEnabled(true);
                toast("发送 PIN 失败: " + errorMessage);
            }
        });
    }

    private void addLocalHostAndReturnToMoonlight() {
        final int port = HachimiTunnelService.getActiveLocalBasePort();
        if (!HachimiTunnelService.hasActiveTunnel() || port <= 0) {
            toast("当前没有活跃的 Hachimi 隧道");
            return;
        }
        if (managerBinder == null) {
            toast("Moonlight 主机管理服务尚未就绪，请稍候再试");
            return;
        }
        if (addingHostToMoonlight) {
            return;
        }
        addingHostToMoonlight = true;
        enterMoonlightButton.setEnabled(false);
        statusDetailView.setText("隧道已就绪 (127.0.0.1:" + port + ")，正在探测远端 Sunshine 并写入 Moonlight...");

        ioExecutor.execute(() -> {
            ComputerDetails details = new ComputerDetails();
            details.manualAddress = new ComputerDetails.AddressTuple("127.0.0.1", port);
            boolean ok = false;
            String errMsg = null;
            try {
                ok = managerBinder.addComputerBlocking(details);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                errMsg = "探测被中断";
            } catch (Exception e) {
                errMsg = e.getMessage();
            }
            final boolean added = ok;
            final String finalErr = errMsg;
            runOnUiThread(() -> {
                addingHostToMoonlight = false;
                enterMoonlightButton.setEnabled(true);
                if (added) {
                    Intent result = new Intent();
                    result.putExtra(RESULT_HOST_PORT, port);
                    if (details.uuid != null) {
                        result.putExtra(RESULT_HOST_UUID, details.uuid);
                    }
                    setResult(RESULT_OK, result);
                    toast("已连接 127.0.0.1:" + port);
                    finish();
                } else {
                    String reason = TextUtils.isEmpty(finalErr)
                            ? "远端 Sunshine (127.0.0.1:" + port + ") 暂未响应，请确认远端 Sunshine 已启动"
                            : finalErr;
                    statusDetailView.setTextColor(COLOR_WARNING);
                    statusDetailView.setText("隧道已通，但添加主机失败：" + reason);
                    toast(reason);
                }
            });
        });
    }

    @Override
    public void onTunnelStateChanged(
            HachimiTunnelService.State state,
            String hostName,
            int localBasePort,
            String sessionId,
            String errorMessage
    ) {
        syncTunnelStatusUi(state, hostName, localBasePort, sessionId, errorMessage);
        if (state == HachimiTunnelService.State.CONNECTED && pendingAutoLaunchToMoonlight) {
            pendingAutoLaunchToMoonlight = false;
            addLocalHostAndReturnToMoonlight();
        } else if (state == HachimiTunnelService.State.ERROR) {
            pendingAutoLaunchToMoonlight = false;
        }
    }

    private void syncTunnelStatusUi(
            HachimiTunnelService.State state,
            String hostName,
            int localBasePort,
            String sessionId,
            String errorMessage
    ) {
        switch (state) {
            case CONNECTING:
                statusTitleView.setText("隧道状态：正在打洞连接...");
                statusTitleView.setTextColor(COLOR_WARNING);
                statusDetailView.setTextColor(COLOR_TEXT_SECONDARY);
                statusDetailView.setText("目标: " + hostName + " · 正在启动 --no-tun P2P 引擎并应用隐私屏");
                activeControlsBox.setVisibility(View.GONE);
                applyCurtainButton.setEnabled(false);
                break;
            case CONNECTED:
                statusTitleView.setText("隧道状态：已连接（无需 VPN）");
                statusTitleView.setTextColor(COLOR_CONNECTED);
                statusDetailView.setTextColor(COLOR_TEXT_PRIMARY);
                statusDetailView.setText("远端主机: " + hostName
                        + "\n本地映射: 127.0.0.1:" + localBasePort
                        + "\n会话 ID: " + sessionId);
                activeControlsBox.setVisibility(View.VISIBLE);
                applyCurtainButton.setEnabled(true);
                break;
            case ERROR:
                statusTitleView.setText("隧道状态：连接失败");
                statusTitleView.setTextColor(COLOR_DESTRUCTIVE);
                statusDetailView.setTextColor(COLOR_DESTRUCTIVE);
                statusDetailView.setText(TextUtils.isEmpty(errorMessage) ? "未知错误" : errorMessage);
                activeControlsBox.setVisibility(View.GONE);
                applyCurtainButton.setEnabled(false);
                break;
            case IDLE:
            default:
                statusTitleView.setText("隧道状态：未连接");
                statusTitleView.setTextColor(COLOR_TEXT_PRIMARY);
                statusDetailView.setTextColor(COLOR_TEXT_SECONDARY);
                statusDetailView.setText("选择云端电脑或输入 9 位协助码即可建立加密直连。");
                activeControlsBox.setVisibility(View.GONE);
                applyCurtainButton.setEnabled(false);
                break;
        }
    }

    private HachimiModels.DeviceSummary buildSelfDeviceSummary(String userId) {
        HachimiModels.DeviceSummary d = new HachimiModels.DeviceSummary();
        d.deviceId = prefs.getDeviceId();
        d.userId = userId;
        d.name = prefs.getDeviceName();
        d.os = "android";
        d.role = "controller";
        d.online = true;
        d.lastSeenUnix = System.currentTimeMillis() / 1000L;
        d.supportsVirtualDisplay = false;
        d.supportsWallpaperCurtain = false;
        return d;
    }

    private LinearLayout createCard() {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(COLOR_CARD);
        bg.setCornerRadius(dp(16));
        bg.setStroke(dp(1), COLOR_BORDER);
        card.setBackground(bg);
        int p = dp(14);
        card.setPadding(p, p, p, p);
        return card;
    }

    private TextView createSectionTitle(String text) {
        TextView tv = new TextView(this);
        tv.setText(text);
        tv.setTextColor(COLOR_TEXT_PRIMARY);
        tv.setTextSize(15f);
        tv.setTypeface(Typeface.DEFAULT_BOLD);
        return tv;
    }

    private TextView createHintText(String text) {
        TextView tv = new TextView(this);
        tv.setText(text);
        tv.setTextColor(COLOR_TEXT_SECONDARY);
        tv.setTextSize(12f);
        return tv;
    }

    private EditText createInput(String hint, int inputType) {
        EditText et = new EditText(this);
        et.setHint(hint);
        et.setHintTextColor(COLOR_TEXT_SECONDARY);
        et.setTextColor(COLOR_TEXT_PRIMARY);
        et.setTextSize(13f);
        et.setInputType(inputType);
        et.setSingleLine(true);
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(COLOR_INPUT_BG);
        bg.setCornerRadius(dp(10));
        bg.setStroke(dp(1), COLOR_BORDER);
        et.setBackground(bg);
        et.setPadding(dp(12), dp(8), dp(12), dp(8));
        return et;
    }

    private Button createButton(String text, int bgColor, int textColor) {
        Button btn = new Button(this);
        btn.setText(text);
        btn.setAllCaps(false);
        btn.setTextColor(textColor);
        btn.setTextSize(13f);
        btn.setTypeface(Typeface.DEFAULT_BOLD);
        btn.setFocusable(true);
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(bgColor);
        bg.setCornerRadius(dp(10));
        bg.setStroke(dp(1), COLOR_BORDER);
        btn.setBackground(bg);
        btn.setPadding(dp(12), 0, dp(12), 0);
        return btn;
    }

    private RadioButton createRadio(String label) {
        RadioButton rb = new RadioButton(this);
        rb.setText(label);
        rb.setTextColor(COLOR_TEXT_PRIMARY);
        rb.setTextSize(13f);
        return rb;
    }

    private LinearLayout.LayoutParams fullWidthLp(int heightPx) {
        return new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, heightPx);
    }

    private LinearLayout.LayoutParams marginTop(int topPx) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = topPx;
        return lp;
    }

    private LinearLayout.LayoutParams marginBottom(int bottomPx) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.bottomMargin = bottomPx;
        return lp;
    }

    private int dp(int value) {
        return UiHelper.dpToPx(this, value);
    }

    private void toast(String msg) {
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show();
    }
}
