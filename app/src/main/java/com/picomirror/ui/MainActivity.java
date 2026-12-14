package com.picomirror.ui;

import android.app.Activity;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.database.Cursor;
import android.graphics.Bitmap;
import android.graphics.SurfaceTexture;
import android.net.Uri;
import android.os.Bundle;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.provider.MediaStore;
import android.provider.OpenableColumns;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.Surface;
import android.view.TextureView;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageButton;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import com.picomirror.adb.MdnsDiscovery;
import com.picomirror.adb.WifiDirectNetwork;
import com.picomirror.app.R;
import com.picomirror.input.AndroidKeyMapper;
import com.picomirror.input.TouchInputController;
import com.picomirror.media.HardwareVideoDecoder;
import com.picomirror.media.NativeAudioPlayer;
import com.picomirror.scrcpy.ScrcpyClient;
import com.picomirror.scrcpy.ScrcpyConfig;
import com.picomirror.storage.DeviceProfile;
import com.picomirror.storage.DeviceStore;
import com.picomirror.storage.MirrorSettings;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.InputStream;
import java.io.OutputStream;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Main native Android spatial Activity for PicoPhone Mirror on PICO Space Pro.
 *
 * Dual-view architecture:
 * 1. Hub View: Obsidian frosted cards for Saved Phones, LAN MdnsDiscovery, Quick IP:Port, Settings.
 * 2. Active Mirror View: Dark Titanium PhoneBezelLayout + zero-copy MediaCodec TextureView,
 *    auto-hide hover/tap floating top bar, native 3x3 PatternGuideView, collapsible right action rail,
 *    floating Chinese IME bar, bidirectional ClipboardManager sync, MediaStore screenshot export,
 *    and ACTION_OPEN_DOCUMENT file transfer to /sdcard/Download.
 */
public final class MainActivity extends Activity implements TextureView.SurfaceTextureListener {
    private static final int REQ_PICK_FILE = 4101;
    private static final long TOP_BAR_AUTOHIDE_MS = 2800L;

    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final ExecutorService ioExecutor = Executors.newSingleThreadExecutor();

    private DeviceStore store;
    private MirrorSettings settings;
    private MdnsDiscovery mdnsDiscovery;
    private ClipboardManager clipboardManager;

    // Active streaming components
    private ScrcpyClient scrcpyClient;
    private HardwareVideoDecoder videoDecoder;
    private NativeAudioPlayer audioPlayer;
    private TouchInputController touchController;
    private Surface activeSurface;
    private byte[] cachedServerJar;

    // Session state
    private volatile int activeSessionId = 0;
    private boolean inMirrorView = false;
    private String activeHost = "";
    private int activePort = 5555;
    private String activeAlias = "";
    private String activeDeviceName = "Android 手机";
    private ScrcpyClient.State connectionState = ScrcpyClient.State.IDLE;
    private boolean screenOffActive = false;
    private boolean deviceLocked = false;
    private final AtomicInteger renderedFramesInSec = new AtomicInteger(0);
    private int measuredRenderFps = 0;
    private String lastPhoneClipboard = "";
    private final List<MdnsDiscovery.DiscoveredDevice> discoveredDevices = new ArrayList<>();

    // Root views
    private float density;
    private FrameLayout rootLayout;
    private ScrollView hubView;
    private LinearLayout mirrorView;

    // Hub dynamic views
    private TextView vpnHintBanner;
    private LinearLayout savedListContainer;
    private LinearLayout lanListContainer;
    private TextView savedCountBadge;
    private EditText quickEndpointInput;
    private EditText quickAliasInput;

    // Mirror stage views
    private PhoneBezelLayout phoneBezel;
    private PatternGuideView patternGuideView;
    private ImeBarController imeBarController;
    private LinearLayout topBar;
    private View topStatusDot;
    private TextView topDeviceNameText;
    private TextView topTelemetryText;
    private ImageButton topScreenOffBtn;
    private ImageButton topMuteBtn;
    private TextView screenOffPill;
    private LinearLayout lockStatusPill;
    private LinearLayout statusOverlay;
    private ProgressBar statusProgress;
    private TextView statusTitleText;
    private TextView statusDetailText;
    private TextView statusReconnectBtn;

    // Right action rail views
    private ScrollView railItemsScroll;
    private boolean railCollapsed = false;
    private ImageButton railScreenBtn;
    private ImageButton railPatternBtn;
    private ImageButton railImeBtn;

    private final Runnable hideTopBarRunnable = () -> {
        if (inMirrorView && connectionState == ScrcpyClient.State.CONNECTED && topBar != null) {
            topBar.animate().cancel();
            topBar.animate().alpha(0f).translationY(-dp(14)).setDuration(220)
                    .withEndAction(() -> {
                        if (topBar.getAlpha() < 0.05f) {
                            topBar.setVisibility(View.INVISIBLE);
                        }
                    }).start();
        }
    };

    private final Runnable fpsTicker = new Runnable() {
        @Override
        public void run() {
            measuredRenderFps = renderedFramesInSec.getAndSet(0);
            if (inMirrorView) {
                mainHandler.postDelayed(this, 1000L);
            }
        }
    };

    private final ClipboardManager.OnPrimaryClipChangedListener localClipListener = () -> {
        if (!inMirrorView || scrcpyClient == null || connectionState != ScrcpyClient.State.CONNECTED) {
            return;
        }
        String text = readLocalClipboard();
        if (text != null && !text.isEmpty() && !text.equals(lastPhoneClipboard)) {
            lastPhoneClipboard = text;
            scrcpyClient.sendClipboard(text, false);
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);

        this.density = getResources().getDisplayMetrics().density;
        this.store = new DeviceStore(this);
        this.settings = store.loadSettings();
        this.clipboardManager = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);

        buildRootUi();
        setContentView(rootLayout);

        // Initialize TouchInputController with spatial ripple feedback
        TextureView tv = phoneBezel.getTextureView();
        tv.setSurfaceTextureListener(this);
        this.touchController = new TouchInputController(
                tv,
                (viewX, viewY, devX, devY, type) ->
                        phoneBezel.showTouchRipple(viewX, viewY, "drag".equals(type))
        );
        applyTouchSettings();

        // Bind touch, hover, and scroll listeners on TextureView
        tv.setOnTouchListener((v, event) -> {
            // 1. Passive visual trace for 3x3 Pattern Guide (never intercepts)
            patternGuideView.onPassiveTouchEvent(event);

            // 2. Top-edge tap reveals hidden titlebar gracefully; regular tap schedules auto-hide
            if (event.getActionMasked() == MotionEvent.ACTION_DOWN) {
                if (topBar.getVisibility() != View.VISIBLE && event.getY() <= dp(24)) {
                    revealTopBar(false);
                } else {
                    scheduleTopBarAutoHide();
                }
            }

            // 3. Forward actual touch to ScrcpyClient
            return touchController.onTouchEvent(event);
        });

        tv.setOnGenericMotionListener((v, event) -> touchController.onGenericMotionEvent(event));

        tv.setOnHoverListener((v, event) -> {
            int act = event.getActionMasked();
            if ((act == MotionEvent.ACTION_HOVER_MOVE || act == MotionEvent.ACTION_HOVER_ENTER)
                    && event.getY() <= dp(34)) {
                revealTopBar(false);
            }
            return false;
        });

        // Initialize LAN mDNS Discovery
        this.mdnsDiscovery = new MdnsDiscovery(this, devices -> mainHandler.post(() -> {
            discoveredDevices.clear();
            if (devices != null) discoveredDevices.addAll(devices);
            renderLanDevices();
        }));

        if (clipboardManager != null) {
            try {
                clipboardManager.addPrimaryClipChangedListener(localClipListener);
            } catch (Throwable ignored) {
            }
        }

        renderSavedProfiles();
        renderLanDevices();
        showHubView();
    }

    @Override
    protected void onStart() {
        super.onStart();
        if (!inMirrorView) {
            if (vpnHintBanner != null) {
                vpnHintBanner.setVisibility(WifiDirectNetwork.isVpnActive(this) ? View.VISIBLE : View.GONE);
            }
            if (mdnsDiscovery != null) {
                mdnsDiscovery.start();
            }
        }
    }

    @Override
    protected void onStop() {
        super.onStop();
        if (mdnsDiscovery != null) {
            mdnsDiscovery.stop();
        }
        if (isFinishing()) {
            stopMirrorSession(false);
        }
    }

    @Override
    protected void onDestroy() {
        mainHandler.removeCallbacksAndMessages(null);
        if (clipboardManager != null) {
            try {
                clipboardManager.removePrimaryClipChangedListener(localClipListener);
            } catch (Throwable ignored) {
            }
        }
        if (mdnsDiscovery != null) {
            mdnsDiscovery.stop();
        }
        stopMirrorSession(false);
        if (activeSurface != null) {
            try {
                activeSurface.release();
            } catch (Throwable ignored) {
            }
            activeSurface = null;
        }
        ioExecutor.shutdownNow();
        super.onDestroy();
    }

    @Override
    public boolean dispatchKeyEvent(KeyEvent event) {
        if (inMirrorView && scrcpyClient != null && !imeBarController.isVisible()) {
            if (AndroidKeyMapper.handleKeyEvent(event, scrcpyClient, this)) {
                return true;
            }
        }
        return super.dispatchKeyEvent(event);
    }

    @Override
    @SuppressWarnings("deprecation")
    public void onBackPressed() {
        if (inMirrorView) {
            if (imeBarController.isVisible()) {
                imeBarController.hide();
                return;
            }
            if (scrcpyClient != null && connectionState == ScrcpyClient.State.CONNECTED) {
                scrcpyClient.sendAction("back");
                return;
            }
            stopMirrorSession(true);
            return;
        }
        super.onBackPressed();
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == REQ_PICK_FILE && resultCode == RESULT_OK && data != null && data.getData() != null) {
            handlePickedFileUri(data.getData());
        }
    }

    /* ---------------------------------------------------------------------- */
    /*  TextureView.SurfaceTextureListener                                    */
    /* ---------------------------------------------------------------------- */

    @Override
    public void onSurfaceTextureAvailable(SurfaceTexture surfaceTexture, int width, int height) {
        if (activeSurface != null) {
            try {
                activeSurface.release();
            } catch (Throwable ignored) {
            }
        }
        activeSurface = new Surface(surfaceTexture);
        if (videoDecoder != null) {
            videoDecoder.setSurface(activeSurface);
        }
    }

    @Override
    public void onSurfaceTextureSizeChanged(SurfaceTexture surfaceTexture, int width, int height) {
        // Aspect ratio is already kept exact by PhoneBezelLayout
    }

    @Override
    public boolean onSurfaceTextureDestroyed(SurfaceTexture surfaceTexture) {
        if (videoDecoder != null) {
            videoDecoder.setSurface(null);
        }
        if (activeSurface != null) {
            try {
                activeSurface.release();
            } catch (Throwable ignored) {
            }
            activeSurface = null;
        }
        return true;
    }

    @Override
    public void onSurfaceTextureUpdated(SurfaceTexture surfaceTexture) {
        // Rendered directly by MediaCodec Surface
    }

    /* ---------------------------------------------------------------------- */
    /*  Root UI Construction                                                  */
    /* ---------------------------------------------------------------------- */

    private void buildRootUi() {
        rootLayout = new FrameLayout(this);
        rootLayout.setBackgroundResource(R.drawable.bg_spatial_backdrop);

        hubView = buildHubView();
        mirrorView = buildMirrorView();

        rootLayout.addView(hubView, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        rootLayout.addView(mirrorView, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
    }

    private ScrollView buildHubView() {
        ScrollView scroll = new ScrollView(this);
        scroll.setFillViewport(true);

        LinearLayout outer = new LinearLayout(this);
        outer.setOrientation(LinearLayout.VERTICAL);
        outer.setGravity(Gravity.CENTER_HORIZONTAL);
        int padH = dp(18);
        int padV = dp(20);
        outer.setPadding(padH, padV, padH, dp(28));

        LinearLayout container = new LinearLayout(this);
        container.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams contLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        outer.addView(container, contLp);

        // Brand Header
        LinearLayout header = new LinearLayout(this);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);
        header.setPadding(dp(2), dp(2), dp(2), dp(14));

        ImageView logo = new ImageView(this);
        logo.setImageResource(R.mipmap.ic_launcher);
        LinearLayout.LayoutParams logoLp = new LinearLayout.LayoutParams(dp(44), dp(44));
        logoLp.rightMargin = dp(12);
        header.addView(logo, logoLp);

        LinearLayout titleCol = new LinearLayout(this);
        titleCol.setOrientation(LinearLayout.VERTICAL);
        TextView appTitle = new TextView(this);
        appTitle.setText(R.string.app_name);
        appTitle.setTextSize(TypedValue.COMPLEX_UNIT_SP, 19f);
        appTitle.setTextColor(0xFFF6F9FF);
        appTitle.setPaintFlags(appTitle.getPaintFlags() | android.graphics.Paint.FAKE_BOLD_TEXT_FLAG);
        TextView appSub = new TextView(this);
        appSub.setText(R.string.app_subtitle);
        appSub.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f);
        appSub.setTextColor(0xFF9EB0CC);
        titleCol.addView(appTitle);
        titleCol.addView(appSub);
        header.addView(titleCol, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        ImageButton settingsBtn = makeIconButton(R.drawable.ic_settings, "画质与操控设置", v -> openSettingsDialog());
        settingsBtn.setBackgroundResource(R.drawable.bg_btn_secondary);
        header.addView(settingsBtn, new LinearLayout.LayoutParams(dp(42), dp(42)));
        container.addView(header);

        // Dynamic VPN notice banner (shown only when TUN/VPN is active)
        vpnHintBanner = new TextView(this);
        vpnHintBanner.setText("检测到本机已开启 VPN：连接局域网手机时将自动尝试 Wi-Fi 直连；若仍受阻，请在 VPN 中将「PicoPhone 镜像」加入分流白名单");
        vpnHintBanner.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f);
        vpnHintBanner.setTextColor(0xFFFDE68A);
        vpnHintBanner.setLineSpacing(dp(2), 1f);
        vpnHintBanner.setBackgroundResource(R.drawable.bg_device_row);
        vpnHintBanner.setPadding(dp(12), dp(9), dp(12), dp(9));
        vpnHintBanner.setVisibility(View.GONE);
        LinearLayout.LayoutParams vpnLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        vpnLp.bottomMargin = dp(12);
        container.addView(vpnHintBanner, vpnLp);

        // Card 1: Saved Phones
        LinearLayout savedCard = makeGlassCard();
        LinearLayout savedHeader = new LinearLayout(this);
        savedHeader.setOrientation(LinearLayout.HORIZONTAL);
        savedHeader.setGravity(Gravity.CENTER_VERTICAL);
        TextView savedTitle = makeCardTitle("已保存设备");
        savedHeader.addView(savedTitle, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        savedCountBadge = new TextView(this);
        savedCountBadge.setText("0 台");
        savedCountBadge.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f);
        savedCountBadge.setTextColor(0xFFA0B0CC);
        savedHeader.addView(savedCountBadge);
        savedCard.addView(savedHeader);

        savedListContainer = new LinearLayout(this);
        savedListContainer.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams listLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        listLp.topMargin = dp(10);
        savedCard.addView(savedListContainer, listLp);
        container.addView(savedCard, cardMarginParams());

        // Card 2: Quick IP:Port Connect
        LinearLayout quickCard = makeGlassCard();
        quickCard.addView(makeCardTitle("快速无线连接"));

        TextView quickTip = new TextView(this);
        quickTip.setText("输入手机无线调试或 Tailscale/局域网 IP:端口，直连无需电脑");
        quickTip.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f);
        quickTip.setTextColor(0xFF93A3BE);
        LinearLayout.LayoutParams tipLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        tipLp.topMargin = dp(4);
        tipLp.bottomMargin = dp(10);
        quickCard.addView(quickTip, tipLp);

        quickEndpointInput = makeStyledInput(getString(R.string.hub_endpoint_hint));
        quickEndpointInput.setText(store.getLastEndpoint());
        quickCard.addView(quickEndpointInput, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        LinearLayout aliasRow = new LinearLayout(this);
        aliasRow.setOrientation(LinearLayout.HORIZONTAL);
        aliasRow.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams aliasRowLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        aliasRowLp.topMargin = dp(8);

        quickAliasInput = makeStyledInput(getString(R.string.hub_alias_hint));
        LinearLayout.LayoutParams aliasInLp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        aliasInLp.rightMargin = dp(8);
        aliasRow.addView(quickAliasInput, aliasInLp);

        TextView connectBtn = makePillButton(getString(R.string.hub_connect_now), true, v -> onQuickConnectClicked());
        aliasRow.addView(connectBtn, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        quickCard.addView(aliasRow, aliasRowLp);
        container.addView(quickCard, cardMarginParams());

        // Card 3: LAN MdnsDiscovery
        LinearLayout lanCard = makeGlassCard();
        LinearLayout lanHeader = new LinearLayout(this);
        lanHeader.setOrientation(LinearLayout.HORIZONTAL);
        lanHeader.setGravity(Gravity.CENTER_VERTICAL);
        lanHeader.addView(makeCardTitle("局域网自动发现"),
                new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        TextView refreshBtn = makePillButton(getString(R.string.hub_refresh), false, v -> {
            if (mdnsDiscovery != null) mdnsDiscovery.refresh();
            showToast("正在重新扫描局域网无线调试设备…");
        });
        lanHeader.addView(refreshBtn);
        lanCard.addView(lanHeader);

        lanListContainer = new LinearLayout(this);
        lanListContainer.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams lanListLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lanListLp.topMargin = dp(10);
        lanCard.addView(lanListContainer, lanListLp);
        container.addView(lanCard, cardMarginParams());

        scroll.addView(outer, new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        return scroll;
    }

    private LinearLayout buildMirrorView() {
        LinearLayout view = new LinearLayout(this);
        view.setOrientation(LinearLayout.VERTICAL);
        view.setGravity(Gravity.CENTER_HORIZONTAL);
        view.setPadding(dp(8), dp(8), dp(8), dp(8));
        view.setVisibility(View.GONE);

        // Center row: [Phone Bezel + Bottom Gesture Pill] | [Right Collapsible Action Rail]
        LinearLayout centerRow = new LinearLayout(this);
        centerRow.setOrientation(LinearLayout.HORIZONTAL);
        centerRow.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams centerRowLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f);
        view.addView(centerRow, centerRowLp);

        // Left/center phone column
        LinearLayout phoneColumn = new LinearLayout(this);
        phoneColumn.setOrientation(LinearLayout.VERTICAL);
        phoneColumn.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams phoneColLp = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.MATCH_PARENT, 1f);
        centerRow.addView(phoneColumn, phoneColLp);

        // Phone Bezel
        phoneBezel = new PhoneBezelLayout(this);
        LinearLayout.LayoutParams bezelLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, 0, 1f);
        bezelLp.gravity = Gravity.CENTER;
        phoneColumn.addView(phoneBezel, bezelLp);

        // Mount overlays INSIDE the clipped rounded OLED screen container
        FrameLayout screen = phoneBezel.getScreenContainer();

        // 1. Pattern Guide Overlay (pass-through 3x3 canvas + compact calibration bar)
        patternGuideView = new PatternGuideView(this, store, new PatternGuideView.Listener() {
            @Override
            public void onUnlockBouncer() {
                if (scrcpyClient != null) {
                    scrcpyClient.sendAction("unlock_bouncer");
                }
            }

            @Override
            public void onUnlocked() {
                deviceLocked = false;
                syncLockUi();
                showToast("手机已解锁");
            }

            @Override
            public void onVisibilityChanged(boolean visible) {
                if (railPatternBtn != null) {
                    railPatternBtn.setBackgroundResource(visible ? R.drawable.bg_icon_btn_active : R.drawable.bg_icon_btn);
                }
                applyTouchSettings(); // Bypass VR deadzone while drawing unlock pattern!
                syncLockUi();
            }
        });
        screen.addView(patternGuideView, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        // 2. macOS iPhone-Mirroring Auto-Hide Floating Top Bar
        topBar = buildFloatingTopBar();
        FrameLayout.LayoutParams topBarLp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        topBarLp.leftMargin = dp(8);
        topBarLp.rightMargin = dp(8);
        topBarLp.topMargin = dp(8);
        topBarLp.gravity = Gravity.TOP;
        screen.addView(topBar, topBarLp);

        // 3. Clickable Screen-Off Pill
        screenOffPill = new TextView(this);
        screenOffPill.setText("手机已息屏 · 点此亮屏");
        screenOffPill.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f);
        screenOffPill.setTextColor(0xFFE0F2FE);
        screenOffPill.setBackgroundResource(R.drawable.bg_floating_bar);
        screenOffPill.setPadding(dp(12), dp(6), dp(12), dp(6));
        screenOffPill.setVisibility(View.GONE);
        screenOffPill.setOnClickListener(v -> toggleScreenPower(false));
        FrameLayout.LayoutParams offPillLp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        offPillLp.topMargin = dp(62);
        offPillLp.gravity = Gravity.TOP | Gravity.CENTER_HORIZONTAL;
        screen.addView(screenOffPill, offPillLp);

        // 4. Clickable Lock-Screen Pill
        lockStatusPill = new LinearLayout(this);
        lockStatusPill.setOrientation(LinearLayout.HORIZONTAL);
        lockStatusPill.setGravity(Gravity.CENTER_VERTICAL);
        lockStatusPill.setBackgroundResource(R.drawable.bg_pill_cyan);
        lockStatusPill.setPadding(dp(12), dp(7), dp(14), dp(7));
        lockStatusPill.setVisibility(View.GONE);
        ImageView lockIcon = new ImageView(this);
        lockIcon.setImageResource(R.drawable.ic_lock);
        LinearLayout.LayoutParams liLp = new LinearLayout.LayoutParams(dp(15), dp(15));
        liLp.rightMargin = dp(6);
        lockStatusPill.addView(lockIcon, liLp);
        TextView lockTxt = new TextView(this);
        lockTxt.setText("手机已锁屏 · 点此展开九宫格解锁");
        lockTxt.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f);
        lockTxt.setTextColor(0xFFE0F2FE);
        lockStatusPill.addView(lockTxt);
        lockStatusPill.setOnClickListener(v -> patternGuideView.show());
        FrameLayout.LayoutParams lockPillLp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lockPillLp.topMargin = dp(62);
        lockPillLp.gravity = Gravity.TOP | Gravity.CENTER_HORIZONTAL;
        screen.addView(lockStatusPill, lockPillLp);

        // 5. Connecting / Authorizing / Error Frosted Overlay
        statusOverlay = buildStatusOverlay();
        screen.addView(statusOverlay, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        // Unobstructed Bottom Gesture Pill BELOW the Titanium Bezel
        LinearLayout bottomGestureBar = buildBottomGestureBar();
        LinearLayout.LayoutParams gestLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        gestLp.topMargin = dp(6);
        phoneColumn.addView(bottomGestureBar, gestLp);

        // Collapsible Right Floating Action Rail
        LinearLayout rail = buildRightActionRail();
        LinearLayout.LayoutParams railLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        railLp.leftMargin = dp(8);
        railLp.gravity = Gravity.CENTER_VERTICAL;
        centerRow.addView(rail, railLp);

        // Floating Native Chinese IME Input Bar at bottom
        imeBarController = new ImeBarController(this, new ImeBarController.Listener() {
            @Override
            public void onSendText(String text, boolean sendEnterAfter) {
                if (scrcpyClient == null) return;
                if (text != null && !text.isEmpty()) {
                    scrcpyClient.sendText(text);
                }
                if (sendEnterAfter) {
                    mainHandler.postDelayed(() -> {
                        if (scrcpyClient != null) {
                            scrcpyClient.sendKey(0, KeyEvent.KEYCODE_ENTER, 0, 0);
                            scrcpyClient.sendKey(1, KeyEvent.KEYCODE_ENTER, 0, 0);
                        }
                    }, 60L);
                }
            }

            @Override
            public void onVisibilityChanged(boolean visible) {
                if (railImeBtn != null) {
                    railImeBtn.setBackgroundResource(visible ? R.drawable.bg_icon_btn_active : R.drawable.bg_icon_btn);
                }
            }
        });
        LinearLayout.LayoutParams imeLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        imeLp.topMargin = dp(6);
        view.addView(imeBarController.getView(), imeLp);

        return view;
    }

    private LinearLayout buildFloatingTopBar() {
        LinearLayout bar = new LinearLayout(this);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.setBackgroundResource(R.drawable.bg_floating_bar);
        bar.setPadding(dp(10), dp(4), dp(6), dp(4));
        bar.setClickable(true); // Keep touches on titlebar from leaking to TextureView
        bar.setOnHoverListener((v, event) -> {
            if (event.getActionMasked() == MotionEvent.ACTION_HOVER_ENTER) {
                revealTopBar(true);
            } else if (event.getActionMasked() == MotionEvent.ACTION_HOVER_EXIT) {
                scheduleTopBarAutoHide();
            }
            return false;
        });

        topStatusDot = new View(this);
        topStatusDot.setBackgroundResource(R.drawable.bg_dot_connecting);
        LinearLayout.LayoutParams dotLp = new LinearLayout.LayoutParams(dp(8), dp(8));
        dotLp.rightMargin = dp(8);
        bar.addView(topStatusDot, dotLp);

        LinearLayout idCol = new LinearLayout(this);
        idCol.setOrientation(LinearLayout.VERTICAL);
        topDeviceNameText = new TextView(this);
        topDeviceNameText.setText(activeDeviceName);
        topDeviceNameText.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f);
        topDeviceNameText.setTextColor(0xFFF6F9FF);
        topDeviceNameText.setSingleLine(true);
        topDeviceNameText.setEllipsize(TextUtils.TruncateAt.END);
        topDeviceNameText.setPaintFlags(topDeviceNameText.getPaintFlags() | android.graphics.Paint.FAKE_BOLD_TEXT_FLAG);

        topTelemetryText = new TextView(this);
        topTelemetryText.setText("连接中…");
        topTelemetryText.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f);
        topTelemetryText.setTextColor(0xFFA8B8D4);
        topTelemetryText.setSingleLine(true);
        topTelemetryText.setEllipsize(TextUtils.TruncateAt.END);

        idCol.addView(topDeviceNameText);
        idCol.addView(topTelemetryText);
        bar.addView(idCol, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        topScreenOffBtn = makeTopBarIcon(R.drawable.ic_screen_on, "息屏开关", v -> toggleScreenPower(!screenOffActive));
        topMuteBtn = makeTopBarIcon(R.drawable.ic_volume_on, "音频静音", v -> toggleAudioMute());
        ImageButton clipBtn = makeTopBarIcon(R.drawable.ic_clipboard, "发送剪贴板", v -> sendLocalClipboardToPhone());
        ImageButton rotBtn = makeTopBarIcon(R.drawable.ic_rotate, "旋转屏幕", v -> sendAction("rotate"));
        ImageButton shotBtn = makeTopBarIcon(R.drawable.ic_camera, "截屏保存", v -> captureAndSaveScreenshot());
        ImageButton setBtn = makeTopBarIcon(R.drawable.ic_settings, "设置", v -> openSettingsDialog());
        ImageButton discBtn = makeTopBarIcon(R.drawable.ic_power, "断开连接", v -> stopMirrorSession(true));
        discBtn.setColorFilter(0xFFFCA5A5);

        bar.addView(topScreenOffBtn);
        bar.addView(topMuteBtn);
        bar.addView(clipBtn);
        bar.addView(rotBtn);
        bar.addView(shotBtn);
        bar.addView(setBtn);
        bar.addView(discBtn);

        return bar;
    }

    private LinearLayout buildStatusOverlay() {
        LinearLayout overlay = new LinearLayout(this);
        overlay.setOrientation(LinearLayout.VERTICAL);
        overlay.setGravity(Gravity.CENTER);
        overlay.setBackgroundColor(0xD4080B12);
        overlay.setPadding(dp(24), dp(24), dp(24), dp(24));
        overlay.setClickable(true);
        overlay.setVisibility(View.GONE);

        statusProgress = new ProgressBar(this);
        LinearLayout.LayoutParams progLp = new LinearLayout.LayoutParams(dp(42), dp(42));
        progLp.bottomMargin = dp(14);
        overlay.addView(statusProgress, progLp);

        statusTitleText = new TextView(this);
        statusTitleText.setText(R.string.state_connecting);
        statusTitleText.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f);
        statusTitleText.setTextColor(0xFFF5F8FF);
        statusTitleText.setGravity(Gravity.CENTER);
        statusTitleText.setPaintFlags(statusTitleText.getPaintFlags() | android.graphics.Paint.FAKE_BOLD_TEXT_FLAG);
        overlay.addView(statusTitleText);

        statusDetailText = new TextView(this);
        statusDetailText.setText("");
        statusDetailText.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f);
        statusDetailText.setTextColor(0xFFB4C3DE);
        statusDetailText.setGravity(Gravity.CENTER);
        statusDetailText.setLineSpacing(dp(3), 1f);
        LinearLayout.LayoutParams detLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        detLp.topMargin = dp(8);
        detLp.bottomMargin = dp(18);
        overlay.addView(statusDetailText, detLp);

        LinearLayout btnRow = new LinearLayout(this);
        btnRow.setOrientation(LinearLayout.HORIZONTAL);
        btnRow.setGravity(Gravity.CENTER);

        statusReconnectBtn = makePillButton("重新连接", true, v -> {
            if (!activeHost.isEmpty()) {
                startMirrorSession(activeHost, activePort, activeAlias);
            }
        });
        statusReconnectBtn.setVisibility(View.GONE);
        LinearLayout.LayoutParams reconnLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        reconnLp.rightMargin = dp(10);
        btnRow.addView(statusReconnectBtn, reconnLp);

        TextView cancelBtn = makePillButton("返回连接中心", false, v -> stopMirrorSession(true));
        btnRow.addView(cancelBtn);
        overlay.addView(btnRow);

        return overlay;
    }

    private LinearLayout buildBottomGestureBar() {
        LinearLayout bar = new LinearLayout(this);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.setBackgroundResource(R.drawable.bg_rail_capsule);
        bar.setPadding(dp(8), dp(2), dp(8), dp(2));

        bar.addView(makeGestureBtn(R.drawable.ic_back, "返回", v -> sendAction("back")));
        bar.addView(makeGestureBtn(R.drawable.ic_bell, "通知栏", v -> sendAction("expand_notifications")));

        // Center sleek Home indicator pill
        FrameLayout homeHit = new FrameLayout(this);
        homeHit.setBackgroundResource(R.drawable.bg_icon_btn);
        homeHit.setContentDescription("回到主页");
        homeHit.setOnClickListener(v -> sendAction("home"));
        View pill = new View(this);
        pill.setBackgroundResource(R.drawable.bg_home_pill);
        FrameLayout.LayoutParams pillLp = new FrameLayout.LayoutParams(dp(84), dp(5));
        pillLp.gravity = Gravity.CENTER;
        homeHit.addView(pill, pillLp);
        bar.addView(homeHit, new LinearLayout.LayoutParams(dp(106), dp(36)));

        bar.addView(makeGestureBtn(R.drawable.ic_recents, "最近任务", v -> sendAction("recents")));
        return bar;
    }

    private LinearLayout buildRightActionRail() {
        LinearLayout rail = new LinearLayout(this);
        rail.setOrientation(LinearLayout.VERTICAL);
        rail.setGravity(Gravity.CENTER_HORIZONTAL);
        rail.setBackgroundResource(R.drawable.bg_rail_capsule);
        rail.setPadding(dp(5), dp(6), dp(5), dp(6));

        ImageButton collapseBtn = makeRailBtn(R.drawable.ic_menu_dots, "折叠/展开工具栏", v -> {
            railCollapsed = !railCollapsed;
            railItemsScroll.setVisibility(railCollapsed ? View.GONE : View.VISIBLE);
        });
        rail.addView(collapseBtn);

        railItemsScroll = new ScrollView(this);
        railItemsScroll.setVerticalScrollBarEnabled(false);

        LinearLayout items = new LinearLayout(this);
        items.setOrientation(LinearLayout.VERTICAL);
        items.setGravity(Gravity.CENTER_HORIZONTAL);

        items.addView(makeRailDivider());
        items.addView(makeRailBtn(R.drawable.ic_back, "返回", v -> sendAction("back")));
        items.addView(makeRailBtn(R.drawable.ic_home, "主页", v -> sendAction("home")));
        items.addView(makeRailBtn(R.drawable.ic_recents, "最近任务", v -> sendAction("recents")));

        items.addView(makeRailDivider());
        items.addView(makeRailBtn(R.drawable.ic_volume_up, "音量 +", v -> sendAction("volume_up")));
        items.addView(makeRailBtn(R.drawable.ic_volume_down, "音量 -", v -> sendAction("volume_down")));
        railScreenBtn = makeRailBtn(R.drawable.ic_screen_on, "息屏运行", v -> toggleScreenPower(!screenOffActive));
        items.addView(railScreenBtn);

        items.addView(makeRailDivider());
        railPatternBtn = makeRailBtn(R.drawable.ic_pattern_grid, "九宫格解锁辅助", v -> patternGuideView.toggle());
        items.addView(railPatternBtn);
        railImeBtn = makeRailBtn(R.drawable.ic_keyboard, "中文输入栏", v -> imeBarController.toggle());
        items.addView(railImeBtn);
        items.addView(makeRailBtn(R.drawable.ic_upload, "传文件到手机", v -> openFilePicker()));
        items.addView(makeRailBtn(R.drawable.ic_clipboard, "发送剪贴板", v -> sendLocalClipboardToPhone()));
        items.addView(makeRailBtn(R.drawable.ic_settings, "设置", v -> openSettingsDialog()));

        railItemsScroll.addView(items);
        rail.addView(railItemsScroll, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        return rail;
    }

    /* ---------------------------------------------------------------------- */
    /*  Hub Rendering & Actions                                               */
    /* ---------------------------------------------------------------------- */

    private void showHubView() {
        inMirrorView = false;
        mainHandler.removeCallbacks(hideTopBarRunnable);
        mainHandler.removeCallbacks(fpsTicker);
        imeBarController.hide();
        hubView.setVisibility(View.VISIBLE);
        mirrorView.setVisibility(View.GONE);
        if (vpnHintBanner != null) {
            vpnHintBanner.setVisibility(WifiDirectNetwork.isVpnActive(this) ? View.VISIBLE : View.GONE);
        }
        renderSavedProfiles();
        if (mdnsDiscovery != null) {
            mdnsDiscovery.start();
        }
    }

    private void showMirrorView() {
        inMirrorView = true;
        hubView.setVisibility(View.GONE);
        mirrorView.setVisibility(View.VISIBLE);
        if (mdnsDiscovery != null) {
            mdnsDiscovery.stop();
        }
        mainHandler.removeCallbacks(fpsTicker);
        mainHandler.postDelayed(fpsTicker, 1000L);
    }

    private void renderSavedProfiles() {
        List<DeviceProfile> profiles = store.loadProfiles();
        savedCountBadge.setText(profiles.size() + " 台");
        savedListContainer.removeAllViews();

        if (profiles.isEmpty()) {
            savedListContainer.addView(makeEmptyState("暂无已保存手机\n通过下方「快速无线连接」连上一次后将自动保存"));
            return;
        }

        for (DeviceProfile profile : profiles) {
            LinearLayout row = new LinearLayout(this);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.setBackgroundResource(R.drawable.bg_device_row);
            row.setPadding(dp(12), dp(10), dp(10), dp(10));

            ImageView icon = new ImageView(this);
            icon.setImageResource(R.drawable.ic_phone);
            icon.setColorFilter(0xFF93C5FD);
            LinearLayout.LayoutParams icLp = new LinearLayout.LayoutParams(dp(26), dp(26));
            icLp.rightMargin = dp(10);
            row.addView(icon, icLp);

            LinearLayout info = new LinearLayout(this);
            info.setOrientation(LinearLayout.VERTICAL);
            TextView nameTv = new TextView(this);
            nameTv.setText(profile.getDisplayName());
            nameTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f);
            nameTv.setTextColor(0xFFF6F9FF);
            nameTv.setSingleLine(true);
            nameTv.setEllipsize(TextUtils.TruncateAt.END);
            nameTv.setPaintFlags(nameTv.getPaintFlags() | android.graphics.Paint.FAKE_BOLD_TEXT_FLAG);

            TextView epTv = new TextView(this);
            epTv.setText(profile.getEndpoint());
            epTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f);
            epTv.setTextColor(0xFF8FA0BD);
            epTv.setSingleLine(true);

            info.addView(nameTv);
            info.addView(epTv);
            row.addView(info, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

            TextView mirrorBtn = makePillButton(getString(R.string.hub_connect_now), true,
                    v -> startMirrorSession(profile.host, profile.port, profile.getDisplayName()));
            LinearLayout.LayoutParams mbLp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            mbLp.rightMargin = dp(4);
            row.addView(mirrorBtn, mbLp);

            ImageButton delBtn = makeIconButton(R.drawable.ic_trash, "删除设备", v -> {
                store.deleteProfile(profile.id);
                renderSavedProfiles();
                showToast("已移除「" + profile.getDisplayName() + "」");
            });
            delBtn.setColorFilter(0xFFFCA5A5);
            row.addView(delBtn, new LinearLayout.LayoutParams(dp(40), dp(40)));

            LinearLayout.LayoutParams rowLp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            rowLp.bottomMargin = dp(8);
            savedListContainer.addView(row, rowLp);
        }
    }

    private void renderLanDevices() {
        lanListContainer.removeAllViews();
        if (discoveredDevices.isEmpty()) {
            lanListContainer.addView(makeEmptyState("正在局域网扫描开启无线调试的 Android 手机…\n也可直接在上方输入手机 IP:端口 连接"));
            return;
        }

        for (MdnsDiscovery.DiscoveredDevice dev : discoveredDevices) {
            boolean isPairing = "pairing".equals(dev.type);
            LinearLayout row = new LinearLayout(this);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.setBackgroundResource(R.drawable.bg_device_row);
            row.setPadding(dp(12), dp(10), dp(10), dp(10));

            ImageView icon = new ImageView(this);
            icon.setImageResource(R.drawable.ic_wifi);
            icon.setColorFilter(isPairing ? 0xFFFCD34D : 0xFF38BDF8);
            LinearLayout.LayoutParams icLp = new LinearLayout.LayoutParams(dp(24), dp(24));
            icLp.rightMargin = dp(10);
            row.addView(icon, icLp);

            LinearLayout info = new LinearLayout(this);
            info.setOrientation(LinearLayout.VERTICAL);
            TextView nameTv = new TextView(this);
            nameTv.setText(dev.name != null && !dev.name.isEmpty() ? dev.name : dev.host);
            nameTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f);
            nameTv.setTextColor(0xFFF6F9FF);
            nameTv.setSingleLine(true);

            TextView epTv = new TextView(this);
            epTv.setText(dev.host + ":" + dev.port + (isPairing ? " · 配对端口" : " · 无线调试"));
            epTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f);
            epTv.setTextColor(0xFF93A3BE);
            epTv.setSingleLine(true);

            info.addView(nameTv);
            info.addView(epTv);
            row.addView(info, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

            TextView btn = makePillButton(isPairing ? "填入地址" : "连接镜像", !isPairing, v -> {
                if (isPairing) {
                    quickEndpointInput.setText(dev.host + ":" + dev.port);
                    showToast("已填入 " + dev.host + ":" + dev.port);
                } else {
                    startMirrorSession(dev.host, dev.port, dev.name);
                }
            });
            row.addView(btn);

            LinearLayout.LayoutParams rowLp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            rowLp.bottomMargin = dp(8);
            lanListContainer.addView(row, rowLp);
        }
    }

    private void onQuickConnectClicked() {
        String raw = quickEndpointInput.getText() == null ? "" : quickEndpointInput.getText().toString().trim();
        String alias = quickAliasInput.getText() == null ? "" : quickAliasInput.getText().toString().trim();
        if (raw.isEmpty()) {
            showToast("请输入手机 IP:端口，例如 192.168.1.100:5555");
            return;
        }

        String host = raw;
        int port = 5555;
        int colon = raw.lastIndexOf(':');
        if (colon > 0 && colon < raw.length() - 1) {
            host = raw.substring(0, colon).trim();
            try {
                port = Integer.parseInt(raw.substring(colon + 1).trim());
            } catch (NumberFormatException e) {
                showToast("端口号格式不正确");
                return;
            }
        }
        if (host.isEmpty() || port < 1 || port > 65535) {
            showToast("请输入有效的 IP 地址和端口 (1-65535)");
            return;
        }

        store.setLastEndpoint(host + ":" + port);
        startMirrorSession(host, port, alias);
    }

    /* ---------------------------------------------------------------------- */
    /*  Mirroring Session Lifecycle                                           */
    /* ---------------------------------------------------------------------- */

    private void startMirrorSession(String host, int port, String alias) {
        stopMirrorSession(false);

        final int sid = ++activeSessionId;
        this.activeHost = host;
        this.activePort = port;
        this.activeAlias = alias == null ? "" : alias.trim();
        this.activeDeviceName = !this.activeAlias.isEmpty() ? this.activeAlias : (host + ":" + port);
        this.screenOffActive = settings.turnScreenOff;
        this.deviceLocked = false;
        this.renderedFramesInSec.set(0);
        this.measuredRenderFps = 0;

        topDeviceNameText.setText(activeDeviceName);
        topTelemetryText.setText("正在建立连接…");
        updateScreenOffUi();
        patternGuideView.resetSessionState();
        syncLockUi();
        showMirrorView();
        updateConnectionOverlay(ScrcpyClient.State.CONNECTING, "正在连接 " + host + ":" + port + "…");

        // Fresh native HardwareVideoDecoder & NativeAudioPlayer
        videoDecoder = new HardwareVideoDecoder(new HardwareVideoDecoder.Listener() {
            @Override
            public void onFrameRendered() {
                if (sid == activeSessionId) {
                    renderedFramesInSec.incrementAndGet();
                }
            }

            @Override
            public void onError(String msg) {
                mainHandler.post(() -> {
                    if (sid == activeSessionId && inMirrorView) {
                        showToast("视频解码异常：" + msg);
                    }
                });
            }
        });
        if (activeSurface != null && activeSurface.isValid()) {
            videoDecoder.setSurface(activeSurface);
        }

        audioPlayer = new NativeAudioPlayer();
        updateMuteUi();

        final MirrorSettings snap = settings.copy();
        final ScrcpyClient.Listener sessionListener = createScrcpyListener(sid);
        ioExecutor.execute(() -> {
            try {
                byte[] jarBytes = loadServerJarBytes();
                if (sid != activeSessionId) return;
                File keyDir = new File(getFilesDir(), "adbkeys");
                if (!keyDir.exists()) {
                    //noinspection ResultOfMethodCallIgnored
                    keyDir.mkdirs();
                }

                ScrcpyConfig config = ScrcpyConfig.builder(host)
                        .port(port)
                        .maxSize(snap.maxSize)
                        .maxFps(snap.maxFps)
                        .bitRate(snap.bitRateMbps * 1_000_000)
                        .videoCodec(snap.videoCodec)
                        .audioEnabled(snap.audio)
                        .audioCodec(snap.audioCodec)
                        .stayAwake(snap.stayAwake)
                        .turnScreenOff(snap.turnScreenOff)
                        .build();

                ScrcpyClient client = new ScrcpyClient(
                        keyDir,
                        new ByteArrayInputStream(jarBytes),
                        jarBytes.length,
                        config,
                        sessionListener
                );
                WifiDirectNetwork.RoutePlan routePlan = WifiDirectNetwork.resolveRoutePlan(MainActivity.this, host);
                client.setNetworkRoute(
                        routePlan.primarySocketFactory,
                        routePlan.fallbackSocketFactory,
                        routePlan.vpnActive
                );

                mainHandler.post(() -> {
                    if (sid != activeSessionId || !inMirrorView) {
                        client.stop();
                        return;
                    }
                    scrcpyClient = client;
                    touchController.setClient(client);
                    client.start();
                });
            } catch (Throwable t) {
                mainHandler.post(() -> {
                    if (sid != activeSessionId || !inMirrorView) return;
                    updateConnectionOverlay(
                            ScrcpyClient.State.ERROR,
                            "初始化 scrcpy 组件失败：" + (t.getMessage() != null ? t.getMessage() : t.getClass().getSimpleName())
                    );
                });
            }
        });
    }

    private void stopMirrorSession(boolean returnToHub) {
        activeSessionId++;
        mainHandler.removeCallbacks(hideTopBarRunnable);
        mainHandler.removeCallbacks(fpsTicker);

        if (touchController != null) {
            touchController.setClient(null);
        }
        ScrcpyClient oldClient = scrcpyClient;
        scrcpyClient = null;
        if (oldClient != null) {
            try {
                oldClient.stop();
            } catch (Throwable ignored) {
            }
        }
        HardwareVideoDecoder oldDecoder = videoDecoder;
        videoDecoder = null;
        if (oldDecoder != null) {
            try {
                oldDecoder.release();
            } catch (Throwable ignored) {
            }
        }
        NativeAudioPlayer oldAudio = audioPlayer;
        audioPlayer = null;
        if (oldAudio != null) {
            try {
                oldAudio.release();
            } catch (Throwable ignored) {
            }
        }

        connectionState = ScrcpyClient.State.IDLE;
        deviceLocked = false;
        if (patternGuideView != null) {
            patternGuideView.resetSessionState();
        }
        if (returnToHub) {
            showHubView();
        }
    }

    private byte[] loadServerJarBytes() throws Exception {
        if (cachedServerJar != null) {
            return cachedServerJar;
        }
        try (InputStream in = getAssets().open("scrcpy-server.jar");
             ByteArrayOutputStream out = new ByteArrayOutputStream(768 * 1024)) {
            byte[] buf = new byte[16384];
            int n;
            while ((n = in.read(buf)) != -1) {
                out.write(buf, 0, n);
            }
            cachedServerJar = out.toByteArray();
            return cachedServerJar;
        }
    }

    /* ---------------------------------------------------------------------- */
    /*  ScrcpyClient.Listener (Per-session ID guards against reconnect races) */
    /* ---------------------------------------------------------------------- */

    private ScrcpyClient.Listener createScrcpyListener(final int sid) {
        return new ScrcpyClient.Listener() {
            @Override
            public void onStateChanged(ScrcpyClient.State state, String message) {
                if (sid != activeSessionId) return;
                mainHandler.post(() -> {
                    if (sid != activeSessionId || !inMirrorView) return;
                    updateConnectionOverlay(state, message);
                    if (state == ScrcpyClient.State.CONNECTED) {
                        store.upsertProfile(activeHost, activePort, activeAlias, activeDeviceName);
                    }
                });
            }

            @Override
            public void onVideoMeta(String deviceName, String codec, int width, int height) {
                if (sid != activeSessionId) return;
                HardwareVideoDecoder dec = videoDecoder;
                if (dec != null) {
                    dec.configure(codec, width, height);
                }
                mainHandler.post(() -> {
                    if (sid != activeSessionId || !inMirrorView) return;
                    if (deviceName != null && !deviceName.trim().isEmpty()) {
                        activeDeviceName = deviceName.trim();
                        topDeviceNameText.setText(activeAlias.isEmpty() ? activeDeviceName : activeAlias);
                        store.upsertProfile(activeHost, activePort, activeAlias, activeDeviceName);
                    }
                    phoneBezel.setVideoSize(width, height);
                    touchController.setVideoSize(width, height);
                });
            }

            @Override
            public void onVideoPacket(byte[] data, long ptsUs, boolean isConfig, boolean isKeyFrame) {
                if (sid != activeSessionId) return;
                HardwareVideoDecoder dec = videoDecoder;
                if (dec != null) {
                    dec.queuePacket(data, ptsUs, isConfig, isKeyFrame);
                }
            }

            @Override
            public void onAudioMeta(String codec, int sampleRate, int channels) {
                if (sid != activeSessionId) return;
                NativeAudioPlayer ap = audioPlayer;
                if (ap != null) {
                    ap.configure(codec, sampleRate, channels);
                }
                mainHandler.post(() -> {
                    if (sid != activeSessionId || !inMirrorView) return;
                    updateMuteUi();
                });
            }

            @Override
            public void onAudioPacket(byte[] data, long ptsUs, boolean isConfig) {
                if (sid != activeSessionId) return;
                NativeAudioPlayer ap = audioPlayer;
                if (ap != null) {
                    ap.queuePacket(data, ptsUs, isConfig);
                }
            }

            @Override
            public void onClipboard(String text) {
                if (sid != activeSessionId || text == null || text.isEmpty()) return;
                mainHandler.post(() -> {
                    if (sid != activeSessionId || !inMirrorView) return;
                    lastPhoneClipboard = text;
                    if (clipboardManager != null) {
                        try {
                            clipboardManager.setPrimaryClip(ClipData.newPlainText("PicoPhone", text));
                        } catch (Throwable ignored) {
                        }
                    }
                    String preview = text.length() > 26 ? text.substring(0, 26) + "…" : text;
                    showToast("已同步手机剪贴板：" + preview);
                });
            }

            @Override
            public void onTelemetry(ScrcpyClient.Telemetry t) {
                if (sid != activeSessionId || t == null) return;
                mainHandler.post(() -> {
                    if (sid != activeSessionId || !inMirrorView) return;
                    int fps = measuredRenderFps > 0 ? measuredRenderFps : t.fps;
                    StringBuilder sb = new StringBuilder();
                    sb.append(fps).append(" FPS");
                    if (t.bitrateKbps > 0) {
                        sb.append(" · ").append(String.format(Locale.US, "%.1fM", t.bitrateKbps / 1000f));
                    }
                    if (t.batteryLevel >= 0) {
                        sb.append(" · ").append(t.batteryLevel).append("%电量");
                        if (t.charging) sb.append("⚡");
                    }
                    topTelemetryText.setText(sb.toString());

                    screenOffActive = !t.screenPower;
                    updateScreenOffUi();

                    if (t.locked != null) {
                        deviceLocked = t.locked;
                    }
                    patternGuideView.updateTelemetry(
                            t.locked,
                            t.bouncerOpen,
                            t.pocketMode,
                            t.patternYPct,
                            t.patternSizePct,
                            settings.autoShowPatternGuide
                    );
                    syncLockUi();
                });
            }

            @Override
            public void onError(String message, boolean fatal) {
                if (sid != activeSessionId) return;
                mainHandler.post(() -> {
                    if (sid != activeSessionId || !inMirrorView) return;
                    showToast(message != null ? message : "镜像连接异常");
                    if (fatal) {
                        updateConnectionOverlay(ScrcpyClient.State.ERROR, message);
                    }
                });
            }
        };
    }

    /* ---------------------------------------------------------------------- */
    /*  Mirror Controls, Screenshot, Clipboard & File Transfer                */
    /* ---------------------------------------------------------------------- */

    private void updateConnectionOverlay(ScrcpyClient.State state, String message) {
        this.connectionState = state;
        if (state == ScrcpyClient.State.CONNECTED) {
            topStatusDot.setBackgroundResource(R.drawable.bg_dot_connected);
            statusOverlay.setVisibility(View.GONE);
            updateScreenOffUi();
            syncLockUi();
            scheduleTopBarAutoHide();
            return;
        }

        revealTopBar(true);
        screenOffPill.setVisibility(View.GONE);
        lockStatusPill.setVisibility(View.GONE);

        if (state == ScrcpyClient.State.CONNECTING || state == ScrcpyClient.State.AUTHORIZING) {
            topStatusDot.setBackgroundResource(R.drawable.bg_dot_connecting);
            statusOverlay.setVisibility(View.VISIBLE);
            statusProgress.setVisibility(View.VISIBLE);
            if (statusReconnectBtn != null) statusReconnectBtn.setVisibility(View.GONE);
            statusTitleText.setText(state == ScrcpyClient.State.AUTHORIZING
                    ? getString(R.string.state_authorizing)
                    : getString(R.string.state_connecting));
            statusDetailText.setText(message != null && !message.isEmpty()
                    ? message
                    : (state == ScrcpyClient.State.AUTHORIZING
                    ? "请勾选「一律允许使用这台计算机进行调试」并点击允许"
                    : "正在建立零拷贝硬件解码通道…"));
        } else if (state == ScrcpyClient.State.ERROR || state == ScrcpyClient.State.DISCONNECTED) {
            topStatusDot.setBackgroundResource(R.drawable.bg_dot_error);
            statusOverlay.setVisibility(View.VISIBLE);
            statusProgress.setVisibility(View.GONE);
            if (statusReconnectBtn != null) {
                statusReconnectBtn.setVisibility(activeHost.isEmpty() ? View.GONE : View.VISIBLE);
            }
            statusTitleText.setText(state == ScrcpyClient.State.ERROR ? "镜像连接中断" : "连接已断开");
            statusDetailText.setText(message != null ? message : "请确认手机无线调试处于开启状态");
        } else {
            statusOverlay.setVisibility(View.GONE);
        }
    }

    private void revealTopBar(boolean sticky) {
        mainHandler.removeCallbacks(hideTopBarRunnable);
        if (topBar == null) return;
        topBar.animate().cancel();
        topBar.setVisibility(View.VISIBLE);
        topBar.animate().alpha(1f).translationY(0f).setDuration(180).start();
        if (!sticky) {
            scheduleTopBarAutoHide();
        }
    }

    private void scheduleTopBarAutoHide() {
        mainHandler.removeCallbacks(hideTopBarRunnable);
        if (inMirrorView && connectionState == ScrcpyClient.State.CONNECTED) {
            mainHandler.postDelayed(hideTopBarRunnable, TOP_BAR_AUTOHIDE_MS);
        }
    }

    private void sendAction(String action) {
        if (scrcpyClient != null) {
            scrcpyClient.sendAction(action);
        }
    }

    private void toggleScreenPower(boolean turnOff) {
        screenOffActive = turnOff;
        updateScreenOffUi();
        sendAction(turnOff ? "screen_off" : "screen_on");
    }

    private void updateScreenOffUi() {
        if (topScreenOffBtn != null) {
            topScreenOffBtn.setImageResource(screenOffActive ? R.drawable.ic_screen_off : R.drawable.ic_screen_on);
            topScreenOffBtn.setBackgroundResource(screenOffActive ? R.drawable.bg_icon_btn_active : R.drawable.bg_icon_btn);
        }
        if (railScreenBtn != null) {
            railScreenBtn.setImageResource(screenOffActive ? R.drawable.ic_screen_off : R.drawable.ic_screen_on);
            railScreenBtn.setBackgroundResource(screenOffActive ? R.drawable.bg_icon_btn_active : R.drawable.bg_icon_btn);
        }
        if (screenOffPill != null) {
            boolean show = screenOffActive && connectionState == ScrcpyClient.State.CONNECTED;
            screenOffPill.setVisibility(show ? View.VISIBLE : View.GONE);
        }
        syncLockUi();
    }

    private void syncLockUi() {
        if (lockStatusPill == null) return;
        boolean showLockPill = deviceLocked
                && connectionState == ScrcpyClient.State.CONNECTED
                && !patternGuideView.isGuideVisible();
        lockStatusPill.setVisibility(showLockPill ? View.VISIBLE : View.GONE);
        if (showLockPill) {
            FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) lockStatusPill.getLayoutParams();
            int top = (screenOffPill != null && screenOffPill.getVisibility() == View.VISIBLE) ? dp(104) : dp(62);
            if (lp.topMargin != top) {
                lp.topMargin = top;
                lockStatusPill.setLayoutParams(lp);
            }
        }
    }

    private void toggleAudioMute() {
        if (audioPlayer == null) return;
        boolean nextMuted = !audioPlayer.isMuted();
        audioPlayer.setMuted(nextMuted);
        updateMuteUi();
        showToast(nextMuted ? "已静音手机音频" : "已恢复手机音频");
    }

    private void updateMuteUi() {
        if (topMuteBtn == null) return;
        boolean muted = audioPlayer == null || audioPlayer.isMuted() || !settings.audio;
        topMuteBtn.setImageResource(muted ? R.drawable.ic_volume_mute : R.drawable.ic_volume_on);
        topMuteBtn.setBackgroundResource(!muted ? R.drawable.bg_icon_btn_active : R.drawable.bg_icon_btn);
    }

    private void applyTouchSettings() {
        if (touchController == null) return;
        boolean patternVisible = patternGuideView != null && patternGuideView.isGuideVisible();
        boolean enableAntiJitter = settings.antiJitter && !patternVisible;
        touchController.setAntiJitter(enableAntiJitter, settings.tapDeadzoneDp * density);
    }

    private void openSettingsDialog() {
        SettingsDialog.show(this, settings, inMirrorView, (newSettings, reconnectRequested) -> {
            boolean screenOffChanged = newSettings.turnScreenOff != settings.turnScreenOff;
            settings = newSettings;
            store.saveSettings(settings);
            applyTouchSettings();

            if (inMirrorView && scrcpyClient != null) {
                if (reconnectRequested && !activeHost.isEmpty()) {
                    showToast("正在应用新画质参数并重连…");
                    startMirrorSession(activeHost, activePort, activeAlias);
                } else if (screenOffChanged) {
                    toggleScreenPower(settings.turnScreenOff);
                } else {
                    showToast("设置已生效");
                }
            } else {
                showToast("设置已保存");
            }
        });
    }

    private String readLocalClipboard() {
        if (clipboardManager == null || !clipboardManager.hasPrimaryClip()) return null;
        try {
            ClipData clip = clipboardManager.getPrimaryClip();
            if (clip == null || clip.getItemCount() == 0) return null;
            CharSequence cs = clip.getItemAt(0).coerceToText(this);
            return cs == null ? null : cs.toString();
        } catch (Throwable ignored) {
            return null;
        }
    }

    private void sendLocalClipboardToPhone() {
        if (scrcpyClient == null) return;
        String text = readLocalClipboard();
        if (text == null || text.isEmpty()) {
            showToast("本机剪贴板为空");
            return;
        }
        scrcpyClient.sendClipboard(text, false);
        showToast("已发送本机剪贴板到手机");
    }

    private void captureAndSaveScreenshot() {
        Bitmap bmp = phoneBezel.getTextureView().getBitmap();
        if (bmp == null) {
            showToast("当前画面尚未就绪，暂无法截屏");
            return;
        }
        ioExecutor.execute(() -> {
            String ts = new SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(new Date());
            String fileName = "PicoPhone-" + ts + ".png";
            try {
                ContentValues values = new ContentValues();
                values.put(MediaStore.Images.Media.DISPLAY_NAME, fileName);
                values.put(MediaStore.Images.Media.MIME_TYPE, "image/png");
                values.put(MediaStore.Images.Media.RELATIVE_PATH,
                        Environment.DIRECTORY_DCIM + "/PicoPhoneMirror");
                values.put(MediaStore.Images.Media.IS_PENDING, 1);

                ContentResolver resolver = getContentResolver();
                Uri uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values);
                if (uri == null) {
                    throw new IllegalStateException("无法创建相册图片条目");
                }
                try (OutputStream out = resolver.openOutputStream(uri)) {
                    if (out == null) throw new IllegalStateException("无法打开输出流");
                    bmp.compress(Bitmap.CompressFormat.PNG, 100, out);
                }
                values.clear();
                values.put(MediaStore.Images.Media.IS_PENDING, 0);
                resolver.update(uri, values, null, null);
                mainHandler.post(() -> showToast("截屏已保存至 DCIM/PicoPhoneMirror/" + fileName));
            } catch (Throwable t) {
                mainHandler.post(() -> showToast("截屏保存失败：" + t.getMessage()));
            } finally {
                bmp.recycle();
            }
        });
    }

    private void openFilePicker() {
        if (scrcpyClient == null || connectionState != ScrcpyClient.State.CONNECTED) {
            showToast("请先连接手机后再传输文件");
            return;
        }
        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        intent.setType("*/*");
        try {
            //noinspection deprecation
            startActivityForResult(intent, REQ_PICK_FILE);
        } catch (Throwable t) {
            showToast("无法打开文件选择器");
        }
    }

    private void handlePickedFileUri(Uri uri) {
        ScrcpyClient client = scrcpyClient;
        if (client == null) return;

        String name = "file.bin";
        long size = -1L;
        try (Cursor c = getContentResolver().query(uri, null, null, null, null)) {
            if (c != null && c.moveToFirst()) {
                int nameIdx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME);
                int sizeIdx = c.getColumnIndex(OpenableColumns.SIZE);
                if (nameIdx >= 0 && !c.isNull(nameIdx)) name = c.getString(nameIdx);
                if (sizeIdx >= 0 && !c.isNull(sizeIdx)) size = c.getLong(sizeIdx);
            }
        } catch (Throwable ignored) {
        }

        final String fileName = name;
        final long fileSize = size;
        showToast("正在发送 " + fileName + " 到手机下载目录…");

        ioExecutor.execute(() -> {
            InputStream in = null;
            boolean handedToClient = false;
            try {
                in = getContentResolver().openInputStream(uri);
                if (in == null) throw new IllegalStateException("无法读取所选文件");
                // ScrcpyClient.pushFile executes asynchronously and owns closing `in`
                client.pushFile(in, fileSize, fileName, new ScrcpyClient.FilePushCallback() {
                    @Override
                    public void onProgress(long bytesSent, long totalBytes) {
                        // Progress tracked smoothly
                    }

                    @Override
                    public void onComplete(String remotePath, long size) {
                        mainHandler.post(() -> showToast("文件已发送至手机：" + remotePath));
                    }

                    @Override
                    public void onError(String message) {
                        mainHandler.post(() -> showToast("文件发送失败：" + message));
                    }
                });
                handedToClient = true;
            } catch (Throwable t) {
                if (in != null && !handedToClient) {
                    try {
                        in.close();
                    } catch (Throwable ignored) {
                    }
                }
                mainHandler.post(() -> showToast("文件传输失败：" + t.getMessage()));
            }
        });
    }

    /* ---------------------------------------------------------------------- */
    /*  UI Helper Builders                                                    */
    /* ---------------------------------------------------------------------- */

    private LinearLayout makeGlassCard() {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackgroundResource(R.drawable.bg_glass_card);
        card.setPadding(dp(16), dp(14), dp(16), dp(14));
        return card;
    }

    private LinearLayout.LayoutParams cardMarginParams() {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.bottomMargin = dp(14);
        return lp;
    }

    private TextView makeCardTitle(String title) {
        TextView tv = new TextView(this);
        tv.setText(title);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f);
        tv.setTextColor(0xFFF6F9FF);
        tv.setPaintFlags(tv.getPaintFlags() | android.graphics.Paint.FAKE_BOLD_TEXT_FLAG);
        return tv;
    }

    private EditText makeStyledInput(String hint) {
        EditText et = new EditText(this);
        et.setHint(hint);
        et.setHintTextColor(0x8894A3BC);
        et.setTextColor(0xFFF5F8FF);
        et.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f);
        et.setSingleLine(true);
        et.setBackgroundResource(R.drawable.bg_input_field);
        et.setPadding(dp(14), dp(10), dp(14), dp(10));
        et.setMinHeight(dp(44));
        return et;
    }

    private TextView makePillButton(String label, boolean primary, View.OnClickListener clickListener) {
        TextView btn = new TextView(this);
        btn.setText(label);
        btn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f);
        btn.setTextColor(0xFFFFFFFF);
        btn.setGravity(Gravity.CENTER);
        btn.setBackgroundResource(primary ? R.drawable.bg_btn_primary : R.drawable.bg_btn_secondary);
        btn.setPadding(dp(14), dp(9), dp(14), dp(9));
        btn.setMinHeight(dp(40));
        btn.setOnClickListener(clickListener);
        return btn;
    }

    private TextView makeEmptyState(String msg) {
        TextView tv = new TextView(this);
        tv.setText(msg);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f);
        tv.setTextColor(0xFF8B9AB6);
        tv.setGravity(Gravity.CENTER);
        tv.setPadding(dp(12), dp(16), dp(12), dp(16));
        tv.setLineSpacing(dp(3), 1f);
        return tv;
    }

    private ImageButton makeIconButton(int drawableRes, String desc, View.OnClickListener clickListener) {
        ImageButton btn = new ImageButton(this);
        btn.setImageResource(drawableRes);
        btn.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
        btn.setBackgroundResource(R.drawable.bg_icon_btn);
        btn.setContentDescription(desc);
        btn.setPadding(dp(8), dp(8), dp(8), dp(8));
        btn.setOnClickListener(clickListener);
        return btn;
    }

    private ImageButton makeTopBarIcon(int drawableRes, String desc, View.OnClickListener clickListener) {
        ImageButton btn = makeIconButton(drawableRes, desc, clickListener);
        btn.setLayoutParams(new LinearLayout.LayoutParams(dp(36), dp(36)));
        return btn;
    }

    private ImageButton makeGestureBtn(int drawableRes, String desc, View.OnClickListener clickListener) {
        ImageButton btn = makeIconButton(drawableRes, desc, clickListener);
        btn.setLayoutParams(new LinearLayout.LayoutParams(dp(40), dp(36)));
        return btn;
    }

    private ImageButton makeRailBtn(int drawableRes, String desc, View.OnClickListener clickListener) {
        ImageButton btn = makeIconButton(drawableRes, desc, clickListener);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(dp(42), dp(42));
        lp.topMargin = dp(2);
        lp.bottomMargin = dp(2);
        btn.setLayoutParams(lp);
        return btn;
    }

    private View makeRailDivider() {
        View div = new View(this);
        div.setBackgroundColor(0x22FFFFFF);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(dp(22), dp(1));
        lp.topMargin = dp(4);
        lp.bottomMargin = dp(4);
        div.setLayoutParams(lp);
        return div;
    }

    private void showToast(String message) {
        if (message == null || message.isEmpty()) return;
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show();
    }

    private int dp(float v) {
        return Math.round(v * density);
    }
}
