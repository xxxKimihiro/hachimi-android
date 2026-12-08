package com.limelight.hachimi;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.app.Service;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.content.pm.PackageManager;
import android.content.res.ColorStateList;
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
import android.widget.CheckBox;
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
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Self-contained Hachimi control hub inside Moonlight:
 * - Zero-server private room discovery & one-tap --no-tun EasyTier connection (default)
 * - Shareable room invite copy/import (supports optional `#<target_virtual_ip>` one-tap assist)
 * - Privacy curtain mode selection & live switching + optional backup relay URI
 * - Manual 4-digit PIN auto-approval & disconnect controls
 * - Optional self-hosted signaling server collapsed in the bottom advanced section
 */
public final class HachimiHubActivity extends Activity implements HachimiTunnelService.TunnelListener {

    public static final String RESULT_HOST_PORT = "hachimi_host_port";
    public static final String RESULT_HOST_UUID = "hachimi_host_uuid";

    private static final int REQ_POST_NOTIFICATIONS = 48102;

    private static final int COLOR_BG = 0xFFFAF6F0;
    private static final int COLOR_CARD = 0xFFFFFFFF;
    private static final int COLOR_INPUT_BG = 0xFFFBF8F3;
    private static final int COLOR_BORDER = 0xFFEAE0D2;
    private static final int COLOR_TEXT_PRIMARY = 0xFF2B2118;
    private static final int COLOR_TEXT_SECONDARY = 0xFF6E5E4F;
    private static final int COLOR_ACCENT = 0xFFD97706;
    private static final int COLOR_ACCENT_SOFT = 0xFFF3ECE1;
    private static final int COLOR_ON_ACCENT = 0xFFFFFFFF;
    private static final int COLOR_CONNECTED = 0xFF15803D;
    private static final int COLOR_WARNING = 0xFFB45309;
    private static final int COLOR_DESTRUCTIVE = 0xFFDC2626;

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

    // Private Room Views
    private TextView roomSummaryView;
    private TextView roomLocalVipView;

    // Room Peers & Recent Hosts Views
    private Button scanPeersButton;
    private TextView roomHostsHintView;
    private LinearLayout roomHostsContainer;
    private List<HachimiModels.RoomPeerInfo> latestLivePeers = Collections.emptyList();

    // Curtain & Backup Peers Views
    private RadioGroup curtainGroup;
    private RadioButton radioBlackout;
    private RadioButton radioWallpaper;
    private RadioButton radioOff;
    private EditText wallpaperPathInput;
    private Button applyCurtainButton;
    private EditText backupPeersInput;

    // Advanced Optional Signaling Views (Collapsed by default)
    private TextView advancedToggleTitle;
    private LinearLayout advancedBody;
    private CheckBox signalingEnabledCheckbox;
    private EditText signalingUrlInput;
    private LinearLayout authFormBox;
    private LinearLayout authLoggedInBox;
    private EditText usernameInput;
    private EditText passwordInput;
    private TextView loggedInSummaryView;
    private LinearLayout devicesContainer;
    private TextView devicesEmptyView;
    private Button refreshDevicesButton;
    private EditText pairCodeInput;
    private EditText passcodeInput;

    private boolean advancedExpanded = false;
    private volatile boolean pendingAutoLaunchToMoonlight = false;
    private volatile boolean addingHostToMoonlight = false;
    private volatile boolean scanningPeers = false;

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
        syncRoomUi();
        renderRoomHosts();
        syncTunnelStatusUi(
                HachimiTunnelService.getState(),
                HachimiTunnelService.getActiveHostName(),
                HachimiTunnelService.getActiveLocalBasePort(),
                HachimiTunnelService.getActiveSessionId(),
                HachimiTunnelService.getLastErrorMessage()
        );
        if (prefs.isSignalingEnabled() && prefs.isLoggedIn() && !prefs.getSignalingUrl().isEmpty()) {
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
        if (isFinishing() && HachimiTunnelService.getState() == HachimiTunnelService.State.IDLE) {
            HachimiTunnelService.stopDiscovery(this);
        }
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
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            View decor = window.getDecorView();
            int flags = decor.getSystemUiVisibility() | View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                flags |= View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR;
            }
            decor.setSystemUiVisibility(flags);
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
        subtitle.setText("零服务器私人房间 · --no-tun P2P 隧道");
        subtitle.setTextColor(COLOR_TEXT_SECONDARY);
        subtitle.setTextSize(12f);
        titleCol.addView(subtitle);
        topBar.addView(titleCol, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        // 1. My Private Room Card (Top primary card)
        LinearLayout roomCard = createCard();
        root.addView(roomCard, marginBottom(dp(12)));

        LinearLayout roomHeader = new LinearLayout(this);
        roomHeader.setOrientation(LinearLayout.HORIZONTAL);
        roomHeader.setGravity(Gravity.CENTER_VERTICAL);
        roomCard.addView(roomHeader);

        TextView roomTitle = createSectionTitle("我的私人房间");
        roomHeader.addView(roomTitle, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        Button resetRoomBtn = createButton("重置房间", COLOR_INPUT_BG, COLOR_TEXT_SECONDARY);
        resetRoomBtn.setOnClickListener(v -> onConfirmRegenerateRoom());
        roomHeader.addView(resetRoomBtn, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, dp(34)));

        roomSummaryView = new TextView(this);
        roomSummaryView.setTextColor(COLOR_TEXT_PRIMARY);
        roomSummaryView.setTextSize(14f);
        roomSummaryView.setTypeface(Typeface.DEFAULT_BOLD);
        roomCard.addView(roomSummaryView, marginTop(dp(8)));

        roomLocalVipView = createHintText("");
        roomCard.addView(roomLocalVipView, marginTop(dp(3)));

        LinearLayout roomBtnRow = new LinearLayout(this);
        roomBtnRow.setOrientation(LinearLayout.HORIZONTAL);
        roomCard.addView(roomBtnRow, marginTop(dp(10)));

        Button copyInviteBtn = createButton("复制房间口令", COLOR_ACCENT_SOFT, COLOR_TEXT_PRIMARY);
        copyInviteBtn.setOnClickListener(v -> onCopyRoomInvite());
        LinearLayout.LayoutParams halfRoomBtn = new LinearLayout.LayoutParams(0, dp(42), 1f);
        halfRoomBtn.rightMargin = dp(8);
        roomBtnRow.addView(copyInviteBtn, halfRoomBtn);

        Button importInviteBtn = createButton("导入房间口令", COLOR_ACCENT, COLOR_ON_ACCENT);
        importInviteBtn.setOnClickListener(v -> showImportInviteDialog());
        roomBtnRow.addView(importInviteBtn, new LinearLayout.LayoutParams(0, dp(42), 1f));

        // 2. Tunnel Status Card
        LinearLayout statusCard = createCard();
        root.addView(statusCard, marginBottom(dp(12)));

        statusTitleView = createSectionTitle("隧道状态：未连接");
        statusCard.addView(statusTitleView);

        statusDetailView = createHintText("点击下方「扫描在线电脑」或导入桌面端协助口令即可建立加密直连。");
        statusCard.addView(statusDetailView, marginTop(dp(4)));

        activeControlsBox = new LinearLayout(this);
        activeControlsBox.setOrientation(LinearLayout.VERTICAL);
        activeControlsBox.setVisibility(View.GONE);
        statusCard.addView(activeControlsBox, marginTop(dp(12)));

        enterMoonlightButton = createButton("添加 127.0.0.1 并进入 Moonlight 秒连", COLOR_ACCENT, COLOR_ON_ACCENT);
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

        disconnectButton = createButton("断开隧道并关闭远端隐私屏", COLOR_DESTRUCTIVE, COLOR_ON_ACCENT);
        disconnectButton.setOnClickListener(v -> {
            pendingAutoLaunchToMoonlight = false;
            HachimiTunnelService.disconnect(this);
        });
        LinearLayout.LayoutParams discLp = fullWidthLp(dp(42));
        discLp.topMargin = dp(10);
        activeControlsBox.addView(disconnectButton, discLp);

        // 3. Room PCs & Recent Hosts Card
        LinearLayout hostsCard = createCard();
        root.addView(hostsCard, marginBottom(dp(12)));

        LinearLayout hostsHeader = new LinearLayout(this);
        hostsHeader.setOrientation(LinearLayout.HORIZONTAL);
        hostsHeader.setGravity(Gravity.CENTER_VERTICAL);
        hostsCard.addView(hostsHeader);

        TextView hostsTitle = createSectionTitle("房间内电脑 & 历史主机");
        hostsHeader.addView(hostsTitle, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        scanPeersButton = createButton("扫描在线电脑", COLOR_ACCENT, COLOR_ON_ACCENT);
        scanPeersButton.setOnClickListener(v -> onScanRoomPeers());
        hostsHeader.addView(scanPeersButton, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, dp(38)));

        roomHostsHintView = createHintText("点击「扫描在线电脑」加入房间发现 PC，或直接点击历史主机秒连。");
        hostsCard.addView(roomHostsHintView, marginTop(dp(8)));

        roomHostsContainer = new LinearLayout(this);
        roomHostsContainer.setOrientation(LinearLayout.VERTICAL);
        hostsCard.addView(roomHostsContainer, marginTop(dp(8)));

        // 4. Privacy Curtain & Backup Relays Card
        LinearLayout curtainCard = createCard();
        root.addView(curtainCard, marginBottom(dp(12)));
        curtainCard.addView(createSectionTitle("隐私屏模式与备用节点"));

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

        curtainCard.addView(
                createHintText("备用牵线地址（选填，默认留空，如 wss://your-domain/hachimi-et）"),
                marginTop(dp(12))
        );

        LinearLayout backupPeersRow = new LinearLayout(this);
        backupPeersRow.setOrientation(LinearLayout.HORIZONTAL);
        backupPeersRow.setGravity(Gravity.CENTER_VERTICAL);
        curtainCard.addView(backupPeersRow, marginTop(dp(6)));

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

        // 5. Bottom Collapsible Advanced Card: Self-hosted Signaling (Disabled by default)
        LinearLayout advancedCard = createCard();
        root.addView(advancedCard);

        LinearLayout advancedHeader = new LinearLayout(this);
        advancedHeader.setOrientation(LinearLayout.HORIZONTAL);
        advancedHeader.setGravity(Gravity.CENTER_VERTICAL);
        advancedHeader.setPadding(0, dp(2), 0, dp(2));
        advancedHeader.setOnClickListener(v -> toggleAdvancedSection());
        advancedCard.addView(advancedHeader);

        advancedToggleTitle = createSectionTitle("");
        advancedHeader.addView(advancedToggleTitle, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        advancedBody = new LinearLayout(this);
        advancedBody.setOrientation(LinearLayout.VERTICAL);
        advancedBody.setVisibility(View.GONE);
        advancedCard.addView(advancedBody, marginTop(dp(10)));

        signalingEnabledCheckbox = new CheckBox(this);
        signalingEnabledCheckbox.setText("启用自建信令服（兼容旧版账号 / 9 位协助码）");
        signalingEnabledCheckbox.setTextColor(COLOR_TEXT_PRIMARY);
        signalingEnabledCheckbox.setTextSize(13f);
        applyControlTint(signalingEnabledCheckbox);
        signalingEnabledCheckbox.setChecked(prefs.isSignalingEnabled());
        signalingEnabledCheckbox.setOnCheckedChangeListener((buttonView, isChecked) -> {
            prefs.setSignalingEnabled(isChecked);
            syncAdvancedHeaderText();
        });
        advancedBody.addView(signalingEnabledCheckbox);

        signalingUrlInput = createInput("自建信令服地址（例如 https://your-signaling-server）",
                InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        signalingUrlInput.setText(prefs.getSignalingUrl());
        advancedBody.addView(signalingUrlInput, marginTop(dp(8)));

        authFormBox = new LinearLayout(this);
        authFormBox.setOrientation(LinearLayout.VERTICAL);
        advancedBody.addView(authFormBox, marginTop(dp(8)));

        usernameInput = createInput("用户名（3-32 位非空白字符）",
                InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD);
        authFormBox.addView(usernameInput);

        passwordInput = createInput("密码（至少 8 位）",
                InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        authFormBox.addView(passwordInput, marginTop(dp(8)));

        LinearLayout authBtnRow = new LinearLayout(this);
        authBtnRow.setOrientation(LinearLayout.HORIZONTAL);
        authFormBox.addView(authBtnRow, marginTop(dp(10)));

        Button loginBtn = createButton("登录", COLOR_ACCENT, COLOR_ON_ACCENT);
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
        advancedBody.addView(authLoggedInBox, marginTop(dp(8)));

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

        LinearLayout devicesHeader = new LinearLayout(this);
        devicesHeader.setOrientation(LinearLayout.HORIZONTAL);
        devicesHeader.setGravity(Gravity.CENTER_VERTICAL);
        advancedBody.addView(devicesHeader, marginTop(dp(12)));

        TextView devicesTitle = createSectionTitle("信令服云端电脑");
        devicesHeader.addView(devicesTitle, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        refreshDevicesButton = createButton("刷新列表", COLOR_ACCENT_SOFT, COLOR_TEXT_PRIMARY);
        refreshDevicesButton.setOnClickListener(v -> onRefreshDevices());
        devicesHeader.addView(refreshDevicesButton, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, dp(36)));

        devicesEmptyView = createHintText("启用并登录自建信令服后可在此查看云端主机。");
        advancedBody.addView(devicesEmptyView, marginTop(dp(6)));

        devicesContainer = new LinearLayout(this);
        devicesContainer.setOrientation(LinearLayout.VERTICAL);
        advancedBody.addView(devicesContainer, marginTop(dp(6)));

        advancedBody.addView(createSectionTitle("9 位临时协助码直连"), marginTop(dp(12)));
        LinearLayout codeRow = new LinearLayout(this);
        codeRow.setOrientation(LinearLayout.HORIZONTAL);
        advancedBody.addView(codeRow, marginTop(dp(8)));

        pairCodeInput = createInput("9 位协助码", InputType.TYPE_CLASS_NUMBER);
        LinearLayout.LayoutParams codeLp = new LinearLayout.LayoutParams(0, dp(42), 1.3f);
        codeLp.rightMargin = dp(8);
        codeRow.addView(pairCodeInput, codeLp);

        passcodeInput = createInput("6 位密码", InputType.TYPE_CLASS_NUMBER);
        codeRow.addView(passcodeInput, new LinearLayout.LayoutParams(0, dp(42), 1f));

        Button redeemBtn = createButton("协助码直连", COLOR_ACCENT, COLOR_ON_ACCENT);
        redeemBtn.setOnClickListener(v -> onRedeemPairCode());
        LinearLayout.LayoutParams redeemLp = fullWidthLp(dp(42));
        redeemLp.topMargin = dp(10);
        advancedBody.addView(redeemBtn, redeemLp);

        setContentView(scroll);
        syncRoomUi();
        syncAdvancedHeaderText();
        syncAuthUi();
    }

    private void syncRoomUi() {
        String roomName = prefs.getRoomName();
        String localVip = prefs.getLocalRoomVirtualIp();
        roomSummaryView.setText("房间名: " + roomName);
        roomLocalVipView.setText("本机虚拟 IP: " + localVip + "/16 · 设备名: " + prefs.getDeviceName());
    }

    private void syncAdvancedHeaderText() {
        String stateText = prefs.isSignalingEnabled() ? "已启用" : "默认关闭";
        String arrow = advancedExpanded ? "▴" : "▾";
        advancedToggleTitle.setText("高级：自建信令服（" + stateText + "） " + arrow);
    }

    private void toggleAdvancedSection() {
        advancedExpanded = !advancedExpanded;
        advancedBody.setVisibility(advancedExpanded ? View.VISIBLE : View.GONE);
        syncAdvancedHeaderText();
    }

    private void onCopyRoomInvite() {
        String invite = HachimiModels.encodeRoomInvite(prefs.getRoomName(), prefs.getRoomSecret());
        ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
        if (cm != null) {
            cm.setPrimaryClip(ClipData.newPlainText("Hachimi Room Invite", invite));
            toast("已复制房间口令：" + prefs.getRoomName());
        } else {
            toast("系统剪贴板不可用");
        }
    }

    private void onConfirmRegenerateRoom() {
        new AlertDialog.Builder(this)
                .setTitle("重置私人房间？")
                .setMessage("重置后会生成全新的房间名与密钥，原电脑需要重新导入新口令才能互通。")
                .setPositiveButton("确定重置", (dialog, which) -> {
                    prefs.regenerateRoom();
                    latestLivePeers = Collections.emptyList();
                    syncRoomUi();
                    renderRoomHosts();
                    if (HachimiTunnelService.getState() == HachimiTunnelService.State.IDLE) {
                        HachimiTunnelService.stopDiscovery(this);
                    }
                    toast("已生成新私人房间：" + prefs.getRoomName());
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private void showImportInviteDialog() {
        EditText input = new EditText(this);
        input.setHint("hachimi://<房间名>:<密钥> 或带 #10.144.x.y");
        input.setSingleLine(false);
        input.setMinLines(2);
        input.setMaxLines(4);

        String clipboardText = readClipboardText();
        if (!clipboardText.isEmpty()
                && clipboardText.toLowerCase(Locale.ROOT).contains("hachimi://")) {
            input.setText(clipboardText.trim());
            input.setSelection(input.getText().length());
        }

        LinearLayout wrapper = new LinearLayout(this);
        wrapper.setOrientation(LinearLayout.VERTICAL);
        int pad = dp(18);
        wrapper.setPadding(pad, dp(8), pad, 0);
        wrapper.addView(input, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        new AlertDialog.Builder(this)
                .setTitle("导入房间口令")
                .setMessage("粘贴电脑端复制的房间口令（支持带 #10.144.x.y 的一键协助口令）：")
                .setView(wrapper)
                .setPositiveButton("确定导入", (dialog, which) -> handleImportedInvite(input.getText().toString()))
                .setNegativeButton("取消", null)
                .show();
    }

    private void handleImportedInvite(String raw) {
        final HachimiModels.RoomInvite invite;
        try {
            invite = HachimiModels.parseRoomInvite(raw);
        } catch (IllegalArgumentException e) {
            toast(e.getMessage());
            return;
        }

        prefs.setRoomCredentials(invite.roomName, invite.roomSecret);
        latestLivePeers = Collections.emptyList();
        syncRoomUi();

        if (invite.hasTargetVirtualIp()) {
            final String targetIp = invite.targetVirtualIp;
            final String hostLabel = "协助主机 (" + targetIp + ")";
            prefs.saveRecentHost(hostLabel, targetIp);
            renderRoomHosts();

            new AlertDialog.Builder(this)
                    .setTitle("检测到一键协助口令")
                    .setMessage("已切换到房间：" + invite.roomName
                            + "\n目标主机虚拟 IP：" + targetIp
                            + "\n\n是否立即建立 P2P 隧道并接入 Moonlight？")
                    .setPositiveButton("立即一键连接", (dialog, which) ->
                            connectToRoomHost(targetIp, hostLabel))
                    .setNegativeButton("稍后连接", (dialog, which) ->
                            toast("已保存房间与目标主机，可在下方一键连接"))
                    .show();
        } else {
            renderRoomHosts();
            toast("已导入房间：" + invite.roomName + "，正在扫描在线电脑...");
            onScanRoomPeers();
        }
    }

    private String readClipboardText() {
        try {
            ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
            if (cm == null || !cm.hasPrimaryClip()) {
                return "";
            }
            ClipData clip = cm.getPrimaryClip();
            if (clip == null || clip.getItemCount() == 0) {
                return "";
            }
            CharSequence seq = clip.getItemAt(0).coerceToText(this);
            return seq == null ? "" : seq.toString().trim();
        } catch (Exception ignored) {
            return "";
        }
    }

    private void onScanRoomPeers() {
        if (scanningPeers) {
            return;
        }
        try {
            saveBackupPeersFromUi();
        } catch (IllegalArgumentException e) {
            toast(e.getMessage());
            return;
        }
        saveCurtainPrefsFromUi();

        scanningPeers = true;
        scanPeersButton.setEnabled(false);
        scanPeersButton.setText("扫描中...");
        roomHostsHintView.setTextColor(COLOR_WARNING);
        roomHostsHintView.setText("正在加入房间并等待公共牵线节点同步在线电脑...");

        HachimiTunnelService.startDiscovery(this);

        ioExecutor.execute(() -> {
            List<HachimiModels.RoomPeerInfo> found = Collections.emptyList();
            Exception lastError = null;
            for (int attempt = 1; attempt <= 3; attempt++) {
                try {
                    found = HachimiTunnelService.queryPeers(this);
                    lastError = null;
                    if (!found.isEmpty()) {
                        break;
                    }
                    if (attempt < 3) {
                        Thread.sleep(1500L);
                    }
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    break;
                } catch (Exception e) {
                    lastError = e;
                    break;
                }
            }

            if (lastError == null && !found.isEmpty()) {
                for (HachimiModels.RoomPeerInfo peer : found) {
                    prefs.saveRecentHost(peer.hostname, peer.virtualIp);
                }
            }

            final List<HachimiModels.RoomPeerInfo> finalPeers = found;
            final Exception finalError = lastError;
            runOnUiThread(() -> {
                if (isFinishing() || isDestroyed()) {
                    return;
                }
                scanningPeers = false;
                scanPeersButton.setEnabled(true);
                scanPeersButton.setText("扫描在线电脑");

                if (finalError != null) {
                    roomHostsHintView.setTextColor(COLOR_DESTRUCTIVE);
                    roomHostsHintView.setText("扫描失败：" + finalError.getMessage());
                    toast("扫描失败: " + finalError.getMessage());
                    renderRoomHosts();
                    return;
                }

                latestLivePeers = finalPeers;
                renderRoomHosts();
                if (finalPeers.isEmpty()) {
                    roomHostsHintView.setTextColor(COLOR_TEXT_SECONDARY);
                    roomHostsHintView.setText("暂未发现同房间在线电脑，请确认电脑端已导入相同房间口令并开启托管。");
                } else {
                    roomHostsHintView.setTextColor(COLOR_CONNECTED);
                    roomHostsHintView.setText("发现 " + finalPeers.size() + " 台在线电脑，点击任意主机即可秒连！");
                }
            });
        });
    }

    private void renderRoomHosts() {
        roomHostsContainer.removeAllViews();

        Set<String> onlineIps = new LinkedHashSet<>();
        int count = 0;

        if (latestLivePeers != null) {
            for (HachimiModels.RoomPeerInfo peer : latestLivePeers) {
                if (peer == null || TextUtils.isEmpty(peer.virtualIp)) {
                    continue;
                }
                String vip = HachimiModels.stripCidr(peer.virtualIp);
                onlineIps.add(vip);
                count++;
                int metaColor = (HachimiModels.RoomPeerInfo.TUNNEL_RELAY_TCP.equals(peer.tunnel)
                        || HachimiModels.RoomPeerInfo.TUNNEL_CONNECTING.equals(peer.tunnel))
                        ? COLOR_WARNING
                        : COLOR_CONNECTED;
                addRoomHostRow(
                        TextUtils.isEmpty(peer.hostname) ? vip : peer.hostname,
                        vip,
                        true,
                        formatPeerMeta(peer, vip),
                        metaColor
                );
            }
        }

        List<HachimiModels.CachedRoomHost> recents = prefs.getRecentHosts();
        for (HachimiModels.CachedRoomHost cached : recents) {
            if (cached == null || TextUtils.isEmpty(cached.virtualIp)) {
                continue;
            }
            String vip = HachimiModels.stripCidr(cached.virtualIp);
            if (onlineIps.contains(vip)) {
                continue;
            }
            count++;
            String displayName = TextUtils.isEmpty(cached.hostname) ? vip : cached.hostname;
            addRoomHostRow(
                    displayName,
                    vip,
                    false,
                    "历史主机 · " + vip + " · 点击直接重连",
                    COLOR_TEXT_SECONDARY
            );
        }

        if (count == 0) {
            roomHostsHintView.setVisibility(View.VISIBLE);
        } else if (!scanningPeers && latestLivePeers.isEmpty()) {
            roomHostsHintView.setTextColor(COLOR_TEXT_SECONDARY);
            roomHostsHintView.setText("可直接点击历史主机秒连，或点击「扫描在线电脑」查看实时延迟。");
        }
    }

    private void addRoomHostRow(
            final String hostname,
            final String virtualIp,
            final boolean isOnline,
            final String metaText,
            final int metaColor
    ) {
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
        nameTv.setText(hostname);
        nameTv.setTextColor(COLOR_TEXT_PRIMARY);
        nameTv.setTextSize(14f);
        nameTv.setTypeface(Typeface.DEFAULT_BOLD);
        infoCol.addView(nameTv);

        TextView metaTv = new TextView(this);
        metaTv.setText(metaText);
        metaTv.setTextColor(metaColor);
        metaTv.setTextSize(11f);
        infoCol.addView(metaTv);

        row.addView(infoCol, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        if (!isOnline) {
            Button removeBtn = createButton("删除", COLOR_CARD, COLOR_TEXT_SECONDARY);
            removeBtn.setOnClickListener(v -> {
                prefs.removeRecentHost(virtualIp);
                renderRoomHosts();
            });
            LinearLayout.LayoutParams rmLp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, dp(36));
            rmLp.rightMargin = dp(6);
            row.addView(removeBtn, rmLp);
        }

        Button connectBtn = createButton(
                "一键连接",
                isOnline ? COLOR_ACCENT : COLOR_ACCENT_SOFT,
                isOnline ? COLOR_ON_ACCENT : COLOR_TEXT_PRIMARY
        );
        connectBtn.setOnClickListener(v -> connectToRoomHost(virtualIp, hostname));
        row.addView(connectBtn, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, dp(38)));

        LinearLayout.LayoutParams rowLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        rowLp.bottomMargin = dp(8);
        roomHostsContainer.addView(row, rowLp);
    }

    private static String formatPeerMeta(HachimiModels.RoomPeerInfo peer, String vip) {
        String tunnelLabel;
        if (HachimiModels.RoomPeerInfo.TUNNEL_P2P_UDP.equals(peer.tunnel)) {
            tunnelLabel = "P2P 直连";
        } else if (HachimiModels.RoomPeerInfo.TUNNEL_RELAY_TCP.equals(peer.tunnel)) {
            tunnelLabel = "TCP 中继";
        } else {
            tunnelLabel = "打洞连接中";
        }

        StringBuilder sb = new StringBuilder("在线 · ").append(tunnelLabel);
        if (peer.rttMs != null) {
            if (peer.rttMs < 10f) {
                sb.append(String.format(Locale.ROOT, " · %.1f ms", peer.rttMs));
            } else {
                sb.append(String.format(Locale.ROOT, " · %.0f ms", peer.rttMs));
            }
        }
        sb.append(" · ").append(vip);
        return sb.toString();
    }

    private void connectToRoomHost(final String targetVirtualIp, final String targetHostname) {
        try {
            saveBackupPeersFromUi();
        } catch (IllegalArgumentException e) {
            toast(e.getMessage());
            return;
        }
        saveCurtainPrefsFromUi();

        final String cleanIp = HachimiModels.stripCidr(targetVirtualIp);
        if (cleanIp.isEmpty()) {
            toast("目标主机虚拟 IP 不能为空");
            return;
        }
        final String hostLabel = TextUtils.isEmpty(targetHostname) ? cleanIp : targetHostname.trim();
        final HachimiModels.CurtainConfig curtain = prefs.buildCurtainConfig();

        prefs.saveRecentHost(hostLabel, cleanIp);
        renderRoomHosts();

        pendingAutoLaunchToMoonlight = true;
        syncTunnelStatusUi(HachimiTunnelService.State.CONNECTING, hostLabel, 0, "", "");

        HachimiTunnelService.connectRoomHost(
                this,
                prefs.getRoomName(),
                prefs.getRoomSecret(),
                cleanIp,
                hostLabel,
                curtain
        );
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
        if (!prefs.isSignalingEnabled()) {
            prefs.setSignalingEnabled(true);
            signalingEnabledCheckbox.setChecked(true);
            syncAdvancedHeaderText();
        }
        String url = signalingUrlInput.getText().toString().trim();
        if (url.isEmpty()) {
            toast("请先填写自建信令服务器地址");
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
                    d.online ? COLOR_ON_ACCENT : COLOR_TEXT_SECONDARY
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
                statusDetailView.setText("点击下方「扫描在线电脑」或导入桌面端协助口令即可建立加密直连。");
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
        int strokeColor = (bgColor == COLOR_ACCENT || bgColor == COLOR_DESTRUCTIVE) ? bgColor : COLOR_BORDER;
        bg.setStroke(dp(1), strokeColor);
        btn.setBackground(bg);
        btn.setPadding(dp(12), 0, dp(12), 0);
        return btn;
    }

    private RadioButton createRadio(String label) {
        RadioButton rb = new RadioButton(this);
        rb.setText(label);
        rb.setTextColor(COLOR_TEXT_PRIMARY);
        rb.setTextSize(13f);
        applyControlTint(rb);
        return rb;
    }

    private void applyControlTint(android.widget.CompoundButton button) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
            int[][] states = new int[][]{
                    new int[]{android.R.attr.state_checked},
                    new int[]{}
            };
            int[] colors = new int[]{
                    COLOR_ACCENT,
                    COLOR_TEXT_SECONDARY
            };
            button.setButtonTintList(new ColorStateList(states, colors));
        }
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
