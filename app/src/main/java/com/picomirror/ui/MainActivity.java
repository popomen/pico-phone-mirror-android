package com.picomirror.ui;

import android.Manifest;
import android.app.Activity;
import android.app.Dialog;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.content.ActivityNotFoundException;
import android.content.BroadcastReceiver;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.graphics.Bitmap;
import android.graphics.SurfaceTexture;
import android.hardware.usb.UsbDevice;
import android.hardware.usb.UsbManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.os.ParcelFileDescriptor;
import android.provider.MediaStore;
import android.provider.OpenableColumns;
import android.speech.RecognizerIntent;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.Surface;
import android.view.TextureView;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowManager;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageButton;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.PopupMenu;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import com.picomirror.adb.AdbConnection;
import com.picomirror.adb.AdbKeyPair;
import com.picomirror.adb.MdnsDiscovery;
import com.picomirror.adb.UsbAdbTransport;
import com.picomirror.adb.WifiDirectNetwork;
import com.picomirror.app.R;
import com.picomirror.input.AndroidKeyMapper;
import com.picomirror.input.GamepadInputController;
import com.picomirror.input.TouchInputController;
import com.picomirror.input.UhidKeyboardBridge;
import com.picomirror.media.HardwareVideoDecoder;
import com.picomirror.media.NativeAudioPlayer;
import com.picomirror.media.StreamMp4Recorder;
import com.picomirror.scrcpy.LocalAgentBridgeServer;
import com.picomirror.scrcpy.NotificationParser;
import com.picomirror.scrcpy.NotificationSyncClient;
import com.picomirror.scrcpy.RemoteAppInfo;
import com.picomirror.scrcpy.ScrcpyClient;
import com.picomirror.scrcpy.ScrcpyConfig;
import com.picomirror.storage.DeviceProfile;
import com.picomirror.storage.DeviceStore;
import com.picomirror.storage.MirrorSettings;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Main native Android spatial Activity for PicoPhone Mirror v2.0 on PICO Space Pro.
 *
 * Supports multi-window virtual displays, wireless pairing, USB-C zero-latency mirror & tcpip:5555,
 * wireless camera mode, zero-reencode MP4 recording, voice input, UHID keyboard & gamepad input,
 * bidirectional file/album transfer, notification/OTP sync, auto-reconnect, privacy pause,
 * and localhost AI Agent / MCP bridge.
 */
public class MainActivity extends Activity implements TextureView.SurfaceTextureListener {
    public static final String EXTRA_HOST = "host";
    public static final String EXTRA_PORT = "port";
    public static final String EXTRA_ALIAS = "alias";
    public static final String EXTRA_NEW_DISPLAY = "newDisplay";
    public static final String EXTRA_LAUNCH_APP = "launchApp";
    public static final String EXTRA_VIDEO_SOURCE = "videoSource";
    public static final String EXTRA_CAMERA_FACING = "cameraFacing";

    private static final String ACTION_USB_PERMISSION = "com.picomirror.app.USB_PERMISSION";
    private static final String NOTIF_CHANNEL_ID = "pico_phone_notifs";

    private static final int REQ_PICK_FILE = 4101;
    private static final int REQ_VOICE_INPUT = 4102;
    private static final int REQ_POST_NOTIFICATIONS = 4103;

    private static final int USB_ACTION_NONE = 0;
    private static final int USB_ACTION_MIRROR = 1;
    private static final int USB_ACTION_TCPIP = 2;

    private static final long TOP_BAR_AUTOHIDE_MS = 2800L;
    private static final long NOTIF_POLL_INTERVAL_MS = 5000L;
    private static final long[] RECONNECT_BACKOFF_MS = { 1500L, 3000L, 6000L };

    private static final Pattern IPV4_INET_PATTERN = Pattern.compile("\\binet\\s+(\\d+\\.\\d+\\.\\d+\\.\\d+)/");
    private static final Pattern IPV4_SRC_PATTERN = Pattern.compile("\\bsrc\\s+(\\d+\\.\\d+\\.\\d+\\.\\d+)\\b");

    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final ExecutorService ioExecutor = Executors.newFixedThreadPool(4, r -> {
        Thread t = new Thread(r, "pico-io");
        t.setDaemon(true);
        return t;
    });

    private DeviceStore store;
    private MirrorSettings settings;          // Global settings
    private MirrorSettings activeSettings;    // Effective settings for active session
    private MdnsDiscovery mdnsDiscovery;
    private ClipboardManager clipboardManager;
    private NotificationManager notificationManager;

    // Active streaming components
    private ScrcpyClient scrcpyClient;
    private HardwareVideoDecoder videoDecoder;
    private NativeAudioPlayer audioPlayer;
    private StreamMp4Recorder mp4Recorder;
    private TouchInputController touchController;
    private UhidKeyboardBridge uhidKeyboard;
    private GamepadInputController gamepadController;
    private Surface activeSurface;
    private byte[] cachedServerJar;

    // Companion / Agent services
    private NotificationSyncClient notificationSyncClient;
    private String notifSyncLabel = "";
    private LocalAgentBridgeServer agentBridgeServer;
    private boolean isSecondaryWindow = false;

    // Active recording state
    private Uri activeRecordingUri;
    private ParcelFileDescriptor activeRecordingPfd;
    private String activeRecordingName = "";

    // Session state
    private volatile int activeSessionId = 0;
    private boolean inMirrorView = false;
    private boolean isUsbSession = false;
    private String activeHost = "";
    private int activePort = 5555;
    private String activeAlias = "";
    private String activeDeviceName = "Android 手机";
    private String activeNewDisplay = "";
    private String activeLaunchApp = "";
    private String activeVideoSource = "display";
    private String activeCameraFacing = "back";
    private boolean cameraTorchOn = false;
    private volatile int activeVideoWidth = 1080;
    private volatile int activeVideoHeight = 2400;

    private ScrcpyClient.State connectionState = ScrcpyClient.State.IDLE;
    private boolean screenOffActive = false;
    private boolean deviceLocked = false;
    private boolean userInitiatedDisconnect = false;
    private boolean privacyPaused = false;
    private boolean launchingExternalActivity = false;
    private int reconnectAttempt = 0;
    private int lowFpsStreak = 0;
    private boolean lagHintDismissedForSession = false;

    private final AtomicInteger renderedFramesInSec = new AtomicInteger(0);
    private int measuredRenderFps = 0;
    private String lastPhoneClipboard = "";
    private String lastOtpCode = "";
    private final List<MdnsDiscovery.DiscoveredDevice> discoveredDevices = new ArrayList<>();
    private final List<NotificationParser.PhoneNotification> recentNotifications =
            Collections.synchronizedList(new ArrayList<>());
    private final Set<String> seenNotifFingerprints = Collections.synchronizedSet(new LinkedHashSet<>());
    private boolean notifBaselineSeeded = false;
    private final AtomicBoolean notifPollInFlight = new AtomicBoolean(false);
    private final AtomicInteger nextNotifId = new AtomicInteger(2000);

    // Pending USB permission flow
    private int pendingUsbAction = USB_ACTION_NONE;
    private String pendingUsbLabel = "";
    private UsbDevice pendingUsbDevice = null;

    // Root views
    private float density;
    private FrameLayout rootLayout;
    private ScrollView hubView;
    private LinearLayout mirrorView;

    // Hub dynamic views
    private ImageButton hubAgentBtn;
    private TextView vpnHintBanner;
    private LinearLayout notifSyncBanner;
    private TextView notifSyncText;
    private LinearLayout usbCard;
    private LinearLayout usbListContainer;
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
    private TextView recordingPill;
    private ImageButton topRecordBtn;
    private ImageButton topCameraSwitchBtn;
    private ImageButton topScreenOffBtn;
    private ImageButton topMuteBtn;
    private TextView screenOffPill;
    private LinearLayout lockStatusPill;
    private TextView otpBannerPill;
    private TextView lagHintPill;
    private LinearLayout cameraControlsRow;
    private ImageButton camTorchBtn;
    private LinearLayout bottomGestureBar;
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

    private final Runnable hideOtpBannerRunnable = () -> {
        if (otpBannerPill != null) {
            otpBannerPill.setVisibility(View.GONE);
            layoutFloatingPills();
        }
    };

    private final Runnable fpsTicker = new Runnable() {
        @Override
        public void run() {
            measuredRenderFps = renderedFramesInSec.getAndSet(0);
            updateRecordingTimerUi();
            if (inMirrorView) {
                mainHandler.postDelayed(this, 1000L);
            }
        }
    };

    private final Runnable mirrorNotifPoller = new Runnable() {
        @Override
        public void run() {
            if (!inMirrorView || connectionState != ScrcpyClient.State.CONNECTED) {
                return;
            }
            if (activeSettings != null && activeSettings.notificationSync) {
                pollMirrorNotificationsOnce();
            }
            mainHandler.postDelayed(this, NOTIF_POLL_INTERVAL_MS);
        }
    };

    private final Runnable pendingReconnectRunnable = () -> {
        if (!inMirrorView || isUsbSession || activeHost.isEmpty() || userInitiatedDisconnect) {
            return;
        }
        startMirrorSession(
                activeHost,
                activePort,
                activeAlias,
                activeNewDisplay,
                activeLaunchApp,
                activeVideoSource,
                activeCameraFacing,
                true
        );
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

    private final BroadcastReceiver usbReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            if (intent == null || intent.getAction() == null) return;
            String action = intent.getAction();
            if (UsbManager.ACTION_USB_DEVICE_ATTACHED.equals(action)
                    || UsbManager.ACTION_USB_DEVICE_DETACHED.equals(action)) {
                renderUsbDevices();
            } else if (ACTION_USB_PERMISSION.equals(action)) {
                boolean granted = intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false);
                UsbDevice dev = extractUsbDevice(intent);
                if (dev == null) dev = pendingUsbDevice;
                int pendingAct = pendingUsbAction;
                String pendingLbl = pendingUsbLabel;
                pendingUsbAction = USB_ACTION_NONE;
                pendingUsbDevice = null;
                pendingUsbLabel = "";
                renderUsbDevices();

                if (!granted || dev == null) {
                    showToast("未授予 USB 设备访问权限");
                    return;
                }
                if (pendingAct == USB_ACTION_MIRROR) {
                    startUsbMirrorSession(dev, pendingLbl);
                } else if (pendingAct == USB_ACTION_TCPIP) {
                    enableWireless5555OverUsb(dev, pendingLbl);
                }
            }
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);

        this.density = getResources().getDisplayMetrics().density;
        this.store = new DeviceStore(this);
        this.settings = store.loadSettings();
        this.activeSettings = settings.copy();
        this.clipboardManager = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
        this.notificationManager = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
        createNotificationChannel();

        buildRootUi();
        setContentView(rootLayout);

        TextureView tv = phoneBezel.getTextureView();
        tv.setSurfaceTextureListener(this);
        this.touchController = new TouchInputController(
                tv,
                (viewX, viewY, devX, devY, type) ->
                        phoneBezel.showTouchRipple(viewX, viewY, "drag".equals(type))
        );
        this.uhidKeyboard = new UhidKeyboardBridge(null);
        this.gamepadController = new GamepadInputController(null);
        applyTouchSettings();

        tv.setOnTouchListener((v, event) -> {
            patternGuideView.onPassiveTouchEvent(event);
            if (event.getActionMasked() == MotionEvent.ACTION_DOWN) {
                if (topBar.getVisibility() != View.VISIBLE && event.getY() <= dp(24)) {
                    revealTopBar(false);
                } else {
                    scheduleTopBarAutoHide();
                }
            }
            if ("camera".equals(activeVideoSource)) {
                return true;
            }
            return touchController.onTouchEvent(event);
        });

        tv.setOnGenericMotionListener((v, event) -> {
            if (gamepadController != null && gamepadController.onGenericMotionEvent(event)) {
                return true;
            }
            return touchController.onGenericMotionEvent(event);
        });

        tv.setOnHoverListener((v, event) -> {
            int act = event.getActionMasked();
            if ((act == MotionEvent.ACTION_HOVER_MOVE || act == MotionEvent.ACTION_HOVER_ENTER)
                    && event.getY() <= dp(34)) {
                revealTopBar(false);
            }
            return false;
        });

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

        registerUsbReceiver();

        renderUsbDevices();
        renderSavedProfiles();
        renderLanDevices();
        updateNotifSyncBanner();

        // Handle direct multi-window launch intent if provided
        if (!maybeLaunchFromIntent(getIntent())) {
            showHubView();
            if (settings.agentBridgeEnabled) {
                syncAgentBridgeState(true, false);
            }
        }
    }

    @Override
    protected void onStart() {
        super.onStart();
        launchingExternalActivity = false;

        if (privacyPaused && inMirrorView && !activeHost.isEmpty() && !isUsbSession) {
            privacyPaused = false;
            showToast("隐私模式：已自动恢复镜像连接");
            startMirrorSession(
                    activeHost,
                    activePort,
                    activeAlias,
                    activeNewDisplay,
                    activeLaunchApp,
                    activeVideoSource,
                    activeCameraFacing,
                    false
            );
            return;
        }

        if (!inMirrorView) {
            if (vpnHintBanner != null) {
                vpnHintBanner.setVisibility(WifiDirectNetwork.isVpnActive(this) ? View.VISIBLE : View.GONE);
            }
            renderUsbDevices();
            renderSavedProfiles();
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
            stopNotificationSyncClient();
            return;
        }
        if (inMirrorView
                && !isUsbSession
                && !launchingExternalActivity
                && activeSettings != null
                && activeSettings.privacyPauseOnBackground
                && !activeHost.isEmpty()) {
            ScrcpyClient clientToDelayClose = null;
            if (scrcpyClient != null && !"camera".equals(activeVideoSource)) {
                scrcpyClient.sendAction("screen_off");
                clientToDelayClose = scrcpyClient;
                scrcpyClient = null;
            }
            privacyPaused = true;
            userInitiatedDisconnect = true;
            stopMirrorSession(false);
            if (clientToDelayClose != null) {
                final ScrcpyClient delayed = clientToDelayClose;
                ioExecutor.execute(() -> {
                    try {
                        Thread.sleep(150L);
                    } catch (InterruptedException ignored) {
                        Thread.currentThread().interrupt();
                    }
                    try {
                        delayed.stop();
                    } catch (Throwable ignored) {
                    }
                });
            }
            updateConnectionOverlay(ScrcpyClient.State.DISCONNECTED, "隐私模式已暂停流，返回界面自动恢复");
        }
    }

    @Override
    protected void onDestroy() {
        mainHandler.removeCallbacksAndMessages(null);
        unregisterUsbReceiver();
        if (clipboardManager != null) {
            try {
                clipboardManager.removePrimaryClipChangedListener(localClipListener);
            } catch (Throwable ignored) {
            }
        }
        if (mdnsDiscovery != null) {
            mdnsDiscovery.stop();
        }
        stopNotificationSyncClient();
        stopAgentBridgeServer();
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
    public boolean dispatchGenericMotionEvent(MotionEvent event) {
        if (inMirrorView && scrcpyClient != null && !"camera".equals(activeVideoSource)) {
            if (gamepadController != null && gamepadController.onGenericMotionEvent(event)) {
                return true;
            }
        }
        return super.dispatchGenericMotionEvent(event);
    }

    @Override
    public boolean dispatchKeyEvent(KeyEvent event) {
        if (inMirrorView && scrcpyClient != null && !imeBarController.isVisible() && !"camera".equals(activeVideoSource)) {
            if (gamepadController != null && gamepadController.onKeyEvent(event)) {
                return true;
            }
            if (activeSettings != null && activeSettings.uhidKeyboard && uhidKeyboard != null && uhidKeyboard.isAttached()) {
                if (uhidKeyboard.handleKeyEvent(event)) {
                    return true;
                }
            }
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
            if (scrcpyClient != null && connectionState == ScrcpyClient.State.CONNECTED && !"camera".equals(activeVideoSource)) {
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
        launchingExternalActivity = false;
        if (requestCode == REQ_PICK_FILE && resultCode == RESULT_OK && data != null && data.getData() != null) {
            handlePickedFileUri(data.getData());
        } else if (requestCode == REQ_VOICE_INPUT && resultCode == RESULT_OK && data != null) {
            ArrayList<String> results = data.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS);
            if (results != null && !results.isEmpty()) {
                String spoken = results.get(0);
                if (spoken != null && !spoken.trim().isEmpty()) {
                    String clean = spoken.trim();
                    if (scrcpyClient != null && connectionState == ScrcpyClient.State.CONNECTED) {
                        scrcpyClient.sendText(clean);
                        showToast("已语音输入：" + clean);
                    } else if (imeBarController != null) {
                        imeBarController.setDraftText(clean);
                    }
                }
            }
        }
    }

    /* ---------------------------------------------------------------------- */
    /*  Multi-Window Launch Support                                           */
    /* ---------------------------------------------------------------------- */

    private boolean maybeLaunchFromIntent(Intent intent) {
        if (intent == null) return false;
        String host = intent.getStringExtra(EXTRA_HOST);
        if (host == null || host.trim().isEmpty()) return false;

        isSecondaryWindow = true;
        int port = intent.getIntExtra(EXTRA_PORT, 5555);
        String alias = intent.getStringExtra(EXTRA_ALIAS);
        String newDisplay = intent.getStringExtra(EXTRA_NEW_DISPLAY);
        String launchApp = intent.getStringExtra(EXTRA_LAUNCH_APP);
        String videoSource = intent.getStringExtra(EXTRA_VIDEO_SOURCE);
        String cameraFacing = intent.getStringExtra(EXTRA_CAMERA_FACING);

        startMirrorSession(
                host.trim(),
                port,
                alias == null ? "" : alias.trim(),
                newDisplay == null ? "" : newDisplay.trim(),
                launchApp == null ? "" : launchApp.trim(),
                videoSource == null || videoSource.isEmpty() ? "display" : videoSource.trim(),
                cameraFacing == null || cameraFacing.isEmpty() ? "back" : cameraFacing.trim(),
                false
        );
        return true;
    }

    private static int[] parseVirtualDisplaySize(String newDisplay) {
        if (newDisplay == null || newDisplay.trim().isEmpty()) return null;
        String spec = newDisplay.trim();
        int slash = spec.indexOf('/');
        if (slash > 0) {
            spec = spec.substring(0, slash);
        }
        int xIdx = spec.indexOf('x');
        if (xIdx <= 0 || xIdx >= spec.length() - 1) return null;
        try {
            int w = Integer.parseInt(spec.substring(0, xIdx).trim());
            int h = Integer.parseInt(spec.substring(xIdx + 1).trim());
            if (w > 0 && h > 0) {
                return new int[] { w, h };
            }
        } catch (NumberFormatException ignored) {
        }
        return null;
    }

    private static boolean isLandscapeWindowSpec(String newDisplay, String videoSource) {
        if ("camera".equalsIgnoreCase(videoSource)) {
            return true;
        }
        int[] wh = parseVirtualDisplaySize(newDisplay);
        return wh != null && wh[0] > wh[1];
    }

    private void openNewSpatialWindow(
            String host,
            int port,
            String alias,
            String newDisplay,
            String launchApp,
            String videoSource,
            String cameraFacing
    ) {
        if (host == null || host.trim().isEmpty()) {
            showToast("仅无线已连接设备支持打开独立空间副屏窗口");
            return;
        }
        Class<?> targetActivity = isLandscapeWindowSpec(newDisplay, videoSource)
                ? LandscapeMirrorActivity.class
                : MainActivity.class;
        Intent intent = new Intent(this, targetActivity);
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_DOCUMENT | Intent.FLAG_ACTIVITY_MULTIPLE_TASK);
        intent.putExtra(EXTRA_HOST, host.trim());
        intent.putExtra(EXTRA_PORT, port);
        if (alias != null && !alias.isEmpty()) intent.putExtra(EXTRA_ALIAS, alias);
        if (newDisplay != null && !newDisplay.isEmpty()) intent.putExtra(EXTRA_NEW_DISPLAY, newDisplay);
        if (launchApp != null && !launchApp.isEmpty()) intent.putExtra(EXTRA_LAUNCH_APP, launchApp);
        if (videoSource != null && !videoSource.isEmpty()) intent.putExtra(EXTRA_VIDEO_SOURCE, videoSource);
        if (cameraFacing != null && !cameraFacing.isEmpty()) intent.putExtra(EXTRA_CAMERA_FACING, cameraFacing);
        try {
            startActivity(intent);
        } catch (Throwable t) {
            showToast("无法打开新空间窗口：" + t.getMessage());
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
        outer.addView(container, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        // Brand Header with compact [无线配对] [AI 桥] [设置] actions
        LinearLayout header = new LinearLayout(this);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);
        header.setPadding(dp(2), dp(2), dp(2), dp(14));

        ImageView logo = new ImageView(this);
        logo.setImageResource(R.mipmap.ic_launcher_round);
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

        ImageButton pairBtn = makeIconButton(R.drawable.ic_pair, getString(R.string.hub_pair),
                v -> openPairingDialog(findFirstDiscoveredPairingEndpoint()));
        pairBtn.setBackgroundResource(R.drawable.bg_btn_secondary);
        LinearLayout.LayoutParams hBtnLp = new LinearLayout.LayoutParams(dp(40), dp(40));
        hBtnLp.rightMargin = dp(6);
        header.addView(pairBtn, hBtnLp);

        hubAgentBtn = makeIconButton(R.drawable.ic_bot, getString(R.string.hub_agent_bridge),
                v -> openAgentBridgeDialog());
        hubAgentBtn.setBackgroundResource(R.drawable.bg_btn_secondary);
        header.addView(hubAgentBtn, hBtnLp);

        ImageButton settingsBtn = makeIconButton(R.drawable.ic_settings, getString(R.string.hub_settings),
                v -> openSettingsDialog(null, 0, null));
        settingsBtn.setBackgroundResource(R.drawable.bg_btn_secondary);
        header.addView(settingsBtn, new LinearLayout.LayoutParams(dp(40), dp(40)));
        container.addView(header);

        // Dynamic VPN notice banner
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

        // Active Hub Notification-Only Light Listener Bar
        notifSyncBanner = new LinearLayout(this);
        notifSyncBanner.setOrientation(LinearLayout.HORIZONTAL);
        notifSyncBanner.setGravity(Gravity.CENTER_VERTICAL);
        notifSyncBanner.setBackgroundResource(R.drawable.bg_pill_emerald);
        notifSyncBanner.setPadding(dp(14), dp(9), dp(10), dp(9));
        notifSyncBanner.setVisibility(View.GONE);

        notifSyncText = new TextView(this);
        notifSyncText.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f);
        notifSyncText.setTextColor(0xFFD1FAE5);
        notifSyncText.setSingleLine(true);
        notifSyncText.setEllipsize(TextUtils.TruncateAt.END);
        notifSyncBanner.addView(notifSyncText, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        TextView stopSyncBtn = makePillButton("断开", false, v -> {
            stopNotificationSyncClient();
            showToast("已停止轻监听");
        });
        stopSyncBtn.setPadding(dp(12), dp(5), dp(12), dp(5));
        stopSyncBtn.setMinHeight(dp(32));
        notifSyncBanner.addView(stopSyncBtn);
        LinearLayout.LayoutParams nsLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        nsLp.bottomMargin = dp(12);
        container.addView(notifSyncBanner, nsLp);

        // Dynamic USB-C Direct Connect Card (shown ONLY when an Android phone is plugged in via USB-C)
        usbCard = makeGlassCard();
        usbCard.setVisibility(View.GONE);
        LinearLayout usbHeader = new LinearLayout(this);
        usbHeader.setOrientation(LinearLayout.HORIZONTAL);
        usbHeader.setGravity(Gravity.CENTER_VERTICAL);
        usbHeader.addView(makeCardTitle(getString(R.string.hub_usb_title)),
                new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        TextView usbBadge = new TextView(this);
        usbBadge.setText("零延迟有线");
        usbBadge.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f);
        usbBadge.setTextColor(0xFF6EE7B7);
        usbHeader.addView(usbBadge);
        usbCard.addView(usbHeader);

        usbListContainer = new LinearLayout(this);
        usbListContainer.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams ulLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        ulLp.topMargin = dp(10);
        usbCard.addView(usbListContainer, ulLp);
        container.addView(usbCard, cardMarginParams());

        // Card 1: Saved Phones
        LinearLayout savedCard = makeGlassCard();
        LinearLayout savedHeader = new LinearLayout(this);
        savedHeader.setOrientation(LinearLayout.HORIZONTAL);
        savedHeader.setGravity(Gravity.CENTER_VERTICAL);
        savedHeader.addView(makeCardTitle(getString(R.string.hub_saved_title)),
                new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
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
        quickCard.addView(makeCardTitle(getString(R.string.hub_quick_title)));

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

        TextView connectBtn = makePillButton("立即镜像", true, v -> onQuickConnectClicked());
        aliasRow.addView(connectBtn, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        quickCard.addView(aliasRow, aliasRowLp);
        container.addView(quickCard, cardMarginParams());

        // Card 3: LAN MdnsDiscovery
        LinearLayout lanCard = makeGlassCard();
        LinearLayout lanHeader = new LinearLayout(this);
        lanHeader.setOrientation(LinearLayout.HORIZONTAL);
        lanHeader.setGravity(Gravity.CENTER_VERTICAL);
        lanHeader.addView(makeCardTitle(getString(R.string.hub_lan_title)),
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
        view.addView(centerRow, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        // Left/center phone column
        LinearLayout phoneColumn = new LinearLayout(this);
        phoneColumn.setOrientation(LinearLayout.VERTICAL);
        phoneColumn.setGravity(Gravity.CENTER);
        centerRow.addView(phoneColumn, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.MATCH_PARENT, 1f));

        // Phone Bezel
        phoneBezel = new PhoneBezelLayout(this);
        LinearLayout.LayoutParams bezelLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, 0, 1f);
        bezelLp.gravity = Gravity.CENTER;
        phoneColumn.addView(phoneBezel, bezelLp);

        FrameLayout screen = phoneBezel.getScreenContainer();

        // 1. Pattern Guide Overlay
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
                layoutFloatingPills();
                showToast("手机已解锁");
            }

            @Override
            public void onVisibilityChanged(boolean visible) {
                if (railPatternBtn != null) {
                    railPatternBtn.setBackgroundResource(visible ? R.drawable.bg_icon_btn_active : R.drawable.bg_icon_btn);
                }
                applyTouchSettings();
                layoutFloatingPills();
            }
        });
        screen.addView(patternGuideView, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        // 2. Auto-Hide Floating Top Bar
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

        // 5. Clickable OTP Auto-Copied Banner Pill
        otpBannerPill = new TextView(this);
        otpBannerPill.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f);
        otpBannerPill.setTextColor(0xFFD1FAE5);
        otpBannerPill.setBackgroundResource(R.drawable.bg_pill_emerald);
        otpBannerPill.setPadding(dp(13), dp(7), dp(13), dp(7));
        otpBannerPill.setVisibility(View.GONE);
        otpBannerPill.setOnClickListener(v -> {
            if (!lastOtpCode.isEmpty() && scrcpyClient != null && connectionState == ScrcpyClient.State.CONNECTED) {
                scrcpyClient.sendText(lastOtpCode);
                showToast("已将验证码 " + lastOtpCode + " 输入到手机");
            }
            otpBannerPill.setVisibility(View.GONE);
            layoutFloatingPills();
        });
        FrameLayout.LayoutParams otpLp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        otpLp.topMargin = dp(62);
        otpLp.gravity = Gravity.TOP | Gravity.CENTER_HORIZONTAL;
        screen.addView(otpBannerPill, otpLp);

        // 6. Subtle Adaptive Quality Lag Hint Pill
        lagHintPill = new TextView(this);
        lagHintPill.setText("帧率偏低 · 点此一键降低码率提升流畅度");
        lagHintPill.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f);
        lagHintPill.setTextColor(0xFFFDE68A);
        lagHintPill.setBackgroundResource(R.drawable.bg_floating_bar);
        lagHintPill.setPadding(dp(12), dp(6), dp(12), dp(6));
        lagHintPill.setVisibility(View.GONE);
        lagHintPill.setOnClickListener(v -> applyLagRecoveryOptimization());
        FrameLayout.LayoutParams lagLp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lagLp.topMargin = dp(62);
        lagLp.gravity = Gravity.TOP | Gravity.CENTER_HORIZONTAL;
        screen.addView(lagHintPill, lagLp);

        // 7. Compact Camera Mode Control Pill (Torch / Zoom - / Zoom + / Flip)
        cameraControlsRow = buildCameraControlsPill();
        FrameLayout.LayoutParams camLp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        camLp.bottomMargin = dp(14);
        camLp.gravity = Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL;
        screen.addView(cameraControlsRow, camLp);

        // 8. Connecting / Authorizing / Error Frosted Overlay
        statusOverlay = buildStatusOverlay();
        screen.addView(statusOverlay, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        // Bottom Gesture Bar below Bezel
        bottomGestureBar = buildBottomGestureBar();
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

        // Floating Native Chinese + Voice IME Input Bar at bottom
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
            public void onVoiceInputRequested() {
                startVoiceRecognition();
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
        bar.setClickable(true);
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

        // Active red recording pill
        recordingPill = new TextView(this);
        recordingPill.setText("● 00:00");
        recordingPill.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f);
        recordingPill.setTextColor(0xFFFECACA);
        recordingPill.setBackgroundResource(R.drawable.bg_pill_red);
        recordingPill.setPadding(dp(8), dp(4), dp(8), dp(4));
        recordingPill.setVisibility(View.GONE);
        recordingPill.setOnClickListener(v -> toggleRecording());
        LinearLayout.LayoutParams recPillLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        recPillLp.rightMargin = dp(4);
        bar.addView(recordingPill, recPillLp);

        topRecordBtn = makeTopBarIcon(R.drawable.ic_record, "录屏", v -> toggleRecording());
        topCameraSwitchBtn = makeTopBarIcon(R.drawable.ic_videocam, "切换无线摄像头模式", v -> toggleCameraMirrorMode());
        topScreenOffBtn = makeTopBarIcon(R.drawable.ic_screen_on, "息屏开关", v -> toggleScreenPower(!screenOffActive));
        topMuteBtn = makeTopBarIcon(R.drawable.ic_volume_on, "音频静音", v -> toggleAudioMute());
        ImageButton shotBtn = makeTopBarIcon(R.drawable.ic_camera, "截屏保存", v -> captureAndSaveScreenshot());
        ImageButton setBtn = makeTopBarIcon(R.drawable.ic_settings, "设置",
                v -> openSettingsDialog(isUsbSession ? null : activeHost, activePort,
                        isUsbSession ? null : activeDeviceName));
        ImageButton discBtn = makeTopBarIcon(R.drawable.ic_power, "断开连接", v -> {
            userInitiatedDisconnect = true;
            stopMirrorSession(true);
        });
        discBtn.setColorFilter(0xFFFCA5A5);

        bar.addView(topRecordBtn);
        bar.addView(topCameraSwitchBtn);
        bar.addView(topScreenOffBtn);
        bar.addView(topMuteBtn);
        bar.addView(shotBtn);
        bar.addView(setBtn);
        bar.addView(discBtn);

        return bar;
    }

    private LinearLayout buildCameraControlsPill() {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setBackgroundResource(R.drawable.bg_floating_bar);
        row.setPadding(dp(8), dp(5), dp(8), dp(5));
        row.setClickable(true);
        row.setVisibility(View.GONE);

        camTorchBtn = makeIconButton(R.drawable.ic_torch, "手电筒", v -> {
            if (scrcpyClient == null) return;
            cameraTorchOn = !cameraTorchOn;
            scrcpyClient.setCameraTorch(cameraTorchOn);
            camTorchBtn.setBackgroundResource(cameraTorchOn ? R.drawable.bg_icon_btn_active : R.drawable.bg_icon_btn);
            camTorchBtn.setColorFilter(cameraTorchOn ? 0xFFFDE047 : 0xFFFFFFFF);
        });
        LinearLayout.LayoutParams tLp = new LinearLayout.LayoutParams(dp(36), dp(36));
        tLp.rightMargin = dp(4);
        row.addView(camTorchBtn, tLp);

        TextView zoomOut = makePillButton("−", false, v -> {
            if (scrcpyClient != null) scrcpyClient.cameraZoomOut();
        });
        zoomOut.setPadding(dp(12), dp(5), dp(12), dp(5));
        zoomOut.setMinHeight(dp(34));
        LinearLayout.LayoutParams zLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        zLp.rightMargin = dp(4);
        row.addView(zoomOut, zLp);

        TextView zoomIn = makePillButton("+", false, v -> {
            if (scrcpyClient != null) scrcpyClient.cameraZoomIn();
        });
        zoomIn.setPadding(dp(12), dp(5), dp(12), dp(5));
        zoomIn.setMinHeight(dp(34));
        row.addView(zoomIn, zLp);

        TextView flipBtn = makePillButton("切换镜头", false, v -> {
            if (isUsbSession || activeHost.isEmpty()) return;
            String nextFacing = "front".equals(activeCameraFacing) ? "back" : "front";
            startMirrorSession(activeHost, activePort, activeAlias, "", "", "camera", nextFacing, false);
        });
        flipBtn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f);
        flipBtn.setPadding(dp(11), dp(5), dp(11), dp(5));
        flipBtn.setMinHeight(dp(34));
        row.addView(flipBtn);

        return row;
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
            if (!activeHost.isEmpty() && !isUsbSession) {
                reconnectAttempt = 0;
                startMirrorSession(activeHost, activePort, activeAlias, activeNewDisplay,
                        activeLaunchApp, activeVideoSource, activeCameraFacing, false);
            }
        });
        statusReconnectBtn.setVisibility(View.GONE);
        LinearLayout.LayoutParams reconnLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        reconnLp.rightMargin = dp(10);
        btnRow.addView(statusReconnectBtn, reconnLp);

        TextView cancelBtn = makePillButton("返回连接中心", false, v -> {
            userInitiatedDisconnect = true;
            stopMirrorSession(true);
        });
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
        railImeBtn = makeRailBtn(R.drawable.ic_keyboard, "中文与语音输入栏", v -> imeBarController.toggle());
        items.addView(railImeBtn);
        items.addView(makeRailBtn(R.drawable.ic_apps, "手机应用启动器", v -> openAppLauncherDialog()));
        items.addView(makeRailBtn(R.drawable.ic_folder, "手机文件与相册", v -> openRemoteFileBrowserDialog()));
        items.addView(makeRailBtn(R.drawable.ic_window, "副屏新窗", v -> {
            if (isUsbSession || activeHost.isEmpty()) {
                showToast("无线连接模式下支持新开独立空间副屏窗口");
                return;
            }
            PopupMenu vdMenu = new PopupMenu(this, v);
            vdMenu.getMenu().add(0, 1, 0, "横屏大副屏 (1600×960 宽屏)");
            vdMenu.getMenu().add(0, 2, 1, "竖屏副屏 (900×1800 手机)");
            vdMenu.getMenu().add(0, 3, 2, "选择手机应用打开副屏…");
            vdMenu.setOnMenuItemClickListener(item -> {
                switch (item.getItemId()) {
                    case 1:
                        openNewSpatialWindow(activeHost, activePort, activeDeviceName + " · 横屏副屏",
                                AppLauncherDialog.LANDSCAPE_SPEC, "", "display", "");
                        return true;
                    case 2:
                        openNewSpatialWindow(activeHost, activePort, activeDeviceName + " · 竖屏副屏",
                                AppLauncherDialog.PORTRAIT_SPEC, "", "display", "");
                        return true;
                    case 3:
                        openAppLauncherDialog();
                        return true;
                    default:
                        return false;
                }
            });
            vdMenu.show();
        }));
        items.addView(makeRailBtn(R.drawable.ic_bot, "本地 AI 操控桥", v -> openAgentBridgeDialog()));
        items.addView(makeRailBtn(R.drawable.ic_clipboard, "发送剪贴板", v -> sendLocalClipboardToPhone()));
        items.addView(makeRailBtn(R.drawable.ic_settings, "设置",
                v -> openSettingsDialog(isUsbSession ? null : activeHost, activePort,
                        isUsbSession ? null : activeDeviceName)));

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
        mainHandler.removeCallbacks(mirrorNotifPoller);
        mainHandler.removeCallbacks(pendingReconnectRunnable);
        imeBarController.hide();
        hubView.setVisibility(View.VISIBLE);
        mirrorView.setVisibility(View.GONE);
        if (vpnHintBanner != null) {
            vpnHintBanner.setVisibility(WifiDirectNetwork.isVpnActive(this) ? View.VISIBLE : View.GONE);
        }
        renderUsbDevices();
        renderSavedProfiles();
        updateNotifSyncBanner();
        updateAgentBridgeButtonUi();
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

    private void renderUsbDevices() {
        if (usbCard == null || usbListContainer == null) return;
        List<UsbAdbTransport.UsbAdbDevice> usbDevices;
        try {
            usbDevices = UsbAdbTransport.findDevices(this);
        } catch (Throwable ignored) {
            usbDevices = Collections.emptyList();
        }
        usbListContainer.removeAllViews();
        if (usbDevices == null || usbDevices.isEmpty()) {
            usbCard.setVisibility(View.GONE);
            return;
        }
        usbCard.setVisibility(View.VISIBLE);

        for (UsbAdbTransport.UsbAdbDevice usbDev : usbDevices) {
            LinearLayout row = new LinearLayout(this);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.setBackgroundResource(R.drawable.bg_device_row);
            row.setPadding(dp(12), dp(10), dp(10), dp(10));

            ImageView icon = new ImageView(this);
            icon.setImageResource(R.drawable.ic_usb);
            icon.setColorFilter(0xFF34D399);
            LinearLayout.LayoutParams icLp = new LinearLayout.LayoutParams(dp(24), dp(24));
            icLp.rightMargin = dp(10);
            row.addView(icon, icLp);

            LinearLayout info = new LinearLayout(this);
            info.setOrientation(LinearLayout.VERTICAL);
            TextView nameTv = new TextView(this);
            String label = (usbDev.label != null && !usbDev.label.isEmpty()) ? usbDev.label : "USB Android 手机";
            nameTv.setText(label);
            nameTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f);
            nameTv.setTextColor(0xFFF6F9FF);
            nameTv.setSingleLine(true);
            nameTv.setEllipsize(TextUtils.TruncateAt.END);
            nameTv.setPaintFlags(nameTv.getPaintFlags() | android.graphics.Paint.FAKE_BOLD_TEXT_FLAG);

            TextView subTv = new TextView(this);
            subTv.setText(usbDev.hasPermission ? "USB 已就绪 · 零延迟直连" : "点击授权 USB 访问");
            subTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f);
            subTv.setTextColor(0xFF93A3BE);
            info.addView(nameTv);
            info.addView(subTv);
            row.addView(info, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

            TextView usbMirrorBtn = makePillButton("USB 镜像", true, v -> {
                if (!usbDev.hasPermission) {
                    pendingUsbAction = USB_ACTION_MIRROR;
                    pendingUsbDevice = usbDev.device;
                    pendingUsbLabel = label;
                    UsbAdbTransport.requestPermission(this, usbDev.device, ACTION_USB_PERMISSION);
                } else {
                    startUsbMirrorSession(usbDev.device, label);
                }
            });
            usbMirrorBtn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f);
            usbMirrorBtn.setPadding(dp(11), dp(7), dp(11), dp(7));
            usbMirrorBtn.setMinHeight(dp(36));
            LinearLayout.LayoutParams b1Lp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            b1Lp.rightMargin = dp(6);
            row.addView(usbMirrorBtn, b1Lp);

            TextView tcpipBtn = makePillButton("开无线 5555", false, v -> {
                if (!usbDev.hasPermission) {
                    pendingUsbAction = USB_ACTION_TCPIP;
                    pendingUsbDevice = usbDev.device;
                    pendingUsbLabel = label;
                    UsbAdbTransport.requestPermission(this, usbDev.device, ACTION_USB_PERMISSION);
                } else {
                    enableWireless5555OverUsb(usbDev.device, label);
                }
            });
            tcpipBtn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f);
            tcpipBtn.setPadding(dp(10), dp(7), dp(10), dp(7));
            tcpipBtn.setMinHeight(dp(36));
            row.addView(tcpipBtn);

            LinearLayout.LayoutParams rowLp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            rowLp.bottomMargin = dp(8);
            usbListContainer.addView(row, rowLp);
        }
    }

    private void renderSavedProfiles() {
        List<DeviceProfile> profiles = store.loadProfiles();
        savedCountBadge.setText(profiles.size() + " 台");
        savedListContainer.removeAllViews();

        if (profiles.isEmpty()) {
            savedListContainer.addView(makeEmptyState("暂无已保存手机\n通过「无线配对」、USB-C 或下方「快速无线连接」连上后将自动保存"));
            return;
        }

        for (DeviceProfile profile : profiles) {
            LinearLayout row = new LinearLayout(this);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.setBackgroundResource(R.drawable.bg_device_row);
            row.setPadding(dp(12), dp(10), dp(8), dp(10));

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
            boolean hasCustom = profile.customSettings != null;
            epTv.setText(profile.getEndpoint() + (hasCustom ? " · 专属画质" : ""));
            epTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f);
            epTv.setTextColor(hasCustom ? 0xFF93C5FD : 0xFF8FA0BD);
            epTv.setSingleLine(true);

            info.addView(nameTv);
            info.addView(epTv);
            row.addView(info, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

            TextView mirrorBtn = makePillButton(getString(R.string.hub_connect_now), true,
                    v -> startMirrorSession(profile.host, profile.port, profile.getDisplayName(),
                            "", "", "display", "back", false));
            LinearLayout.LayoutParams mbLp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            mbLp.rightMargin = dp(4);
            row.addView(mirrorBtn, mbLp);

            ImageButton moreBtn = makeIconButton(R.drawable.ic_menu_dots, "更多操作",
                    v -> showProfileOverflowMenu(v, profile));
            row.addView(moreBtn, new LinearLayout.LayoutParams(dp(40), dp(40)));

            LinearLayout.LayoutParams rowLp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            rowLp.bottomMargin = dp(8);
            savedListContainer.addView(row, rowLp);
        }
    }

    private void showProfileOverflowMenu(View anchor, DeviceProfile profile) {
        PopupMenu menu = new PopupMenu(this, anchor);
        menu.getMenu().add(0, 1, 0, "独立画质配置");
        menu.getMenu().add(0, 2, 1, "横屏大副屏 (1600×960)");
        menu.getMenu().add(0, 7, 2, "竖屏副屏 (900×1800)");
        menu.getMenu().add(0, 3, 3, "无线摄像头 (宽屏窗)");
        menu.getMenu().add(0, 4, 4, "轻监听通知与验证码");
        menu.getMenu().add(0, 5, 5, "重命名");
        menu.getMenu().add(0, 6, 6, "删除设备");
        menu.setOnMenuItemClickListener(item -> {
            switch (item.getItemId()) {
                case 1:
                    openSettingsDialog(profile.host, profile.port, profile.getDisplayName());
                    return true;
                case 2:
                    openNewSpatialWindow(profile.host, profile.port, profile.getDisplayName() + " · 横屏副屏",
                            AppLauncherDialog.LANDSCAPE_SPEC, "", "display", "");
                    return true;
                case 7:
                    openNewSpatialWindow(profile.host, profile.port, profile.getDisplayName() + " · 竖屏副屏",
                            AppLauncherDialog.PORTRAIT_SPEC, "", "display", "");
                    return true;
                case 3:
                    openNewSpatialWindow(profile.host, profile.port, profile.getDisplayName() + " · 摄像头",
                            "", "", "camera", "back");
                    return true;
                case 4:
                    startNotificationSyncClient(profile.host, profile.port, profile.getDisplayName());
                    return true;
                case 5:
                    showRenameProfileDialog(profile);
                    return true;
                case 6:
                    store.deleteProfile(profile.id);
                    renderSavedProfiles();
                    showToast("已移除「" + profile.getDisplayName() + "」");
                    return true;
                default:
                    return false;
            }
        });
        menu.show();
    }

    private void showRenameProfileDialog(DeviceProfile profile) {
        Dialog dialog = new Dialog(this, R.style.Theme_PicoMirror_Dialog);
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);

        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackgroundResource(R.drawable.bg_glass_card);
        card.setPadding(dp(18), dp(16), dp(18), dp(16));

        TextView title = new TextView(this);
        title.setText("重命名设备");
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f);
        title.setTextColor(0xFFF5F8FF);
        title.setPaintFlags(title.getPaintFlags() | android.graphics.Paint.FAKE_BOLD_TEXT_FLAG);
        card.addView(title);

        EditText input = makeStyledInput("输入新的设备备注名");
        input.setText(profile.name);
        input.setSelection(profile.name.length());
        LinearLayout.LayoutParams inLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        inLp.topMargin = dp(12);
        card.addView(input, inLp);

        LinearLayout footer = new LinearLayout(this);
        footer.setOrientation(LinearLayout.HORIZONTAL);
        footer.setGravity(Gravity.END);
        LinearLayout.LayoutParams fLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        fLp.topMargin = dp(14);

        TextView cancel = makePillButton("取消", false, v -> dialog.dismiss());
        LinearLayout.LayoutParams cLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        cLp.rightMargin = dp(8);
        footer.addView(cancel, cLp);

        TextView save = makePillButton("保存", true, v -> {
            String next = input.getText() == null ? "" : input.getText().toString().trim();
            store.renameProfile(profile.id, next);
            renderSavedProfiles();
            dialog.dismiss();
            showToast("设备名称已更新");
        });
        footer.addView(save);
        card.addView(footer, fLp);

        dialog.setContentView(card);
        Window win = dialog.getWindow();
        if (win != null) {
            int maxW = Math.min(dp(380), Math.round(getResources().getDisplayMetrics().widthPixels * 0.90f));
            win.setLayout(maxW, ViewGroup.LayoutParams.WRAP_CONTENT);
        }
        dialog.show();
    }

    private void renderLanDevices() {
        lanListContainer.removeAllViews();
        if (discoveredDevices.isEmpty()) {
            lanListContainer.addView(makeEmptyState("正在局域网扫描开启无线调试的 Android 手机…\n也可点击右上角「配对」按钮输入 6 位配对码直连"));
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
            icon.setImageResource(isPairing ? R.drawable.ic_pair : R.drawable.ic_wifi);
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
            epTv.setText(dev.host + ":" + dev.port + (isPairing ? " · 配对码端口" : " · 无线调试"));
            epTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f);
            epTv.setTextColor(0xFF93A3BE);
            epTv.setSingleLine(true);

            info.addView(nameTv);
            info.addView(epTv);
            row.addView(info, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

            TextView btn = makePillButton(isPairing ? "无线配对" : "连接", !isPairing, v -> {
                if (isPairing) {
                    openPairingDialog(dev.host + ":" + dev.port);
                } else {
                    startMirrorSession(dev.host, dev.port, dev.name, "", "", "display", "back", false);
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
        startMirrorSession(host, port, alias, "", "", "display", "back", false);
    }

    private String findFirstDiscoveredPairingEndpoint() {
        for (MdnsDiscovery.DiscoveredDevice d : discoveredDevices) {
            if ("pairing".equals(d.type)) {
                return d.host + ":" + d.port;
            }
        }
        return "";
    }

    private int findDiscoveredConnectPort(String host) {
        if (host == null || host.isEmpty()) return -1;
        for (MdnsDiscovery.DiscoveredDevice d : discoveredDevices) {
            if (!"pairing".equals(d.type) && host.equalsIgnoreCase(d.host)) {
                return d.port;
            }
        }
        return -1;
    }

    private void openPairingDialog(String initialEndpoint) {
        String host = "";
        if (initialEndpoint != null && initialEndpoint.contains(":")) {
            host = initialEndpoint.substring(0, initialEndpoint.lastIndexOf(':')).trim();
        }
        int knownConnectPort = findDiscoveredConnectPort(host);
        File keyDir = getAdbKeyDir();
        PairingDialog.show(this, initialEndpoint, knownConnectPort, keyDir, ioExecutor,
                (pairedHost, connectPort, peerName, switchedTo5555) -> {
                    int targetPort = connectPort > 0 ? connectPort : findDiscoveredConnectPort(pairedHost);
                    if (targetPort > 0) {
                        store.upsertProfile(pairedHost, targetPort, "", peerName);
                        quickEndpointInput.setText(pairedHost + ":" + targetPort);
                        renderSavedProfiles();
                        showToast(switchedTo5555
                                ? "配对成功并已开启固定端口 5555，正在连接…"
                                : "无线配对成功，正在自动连接手机…");
                        startMirrorSession(pairedHost, targetPort, "", "", "", "display", "back", false);
                    } else {
                        quickEndpointInput.setText(pairedHost + ":");
                        if (mdnsDiscovery != null) mdnsDiscovery.refresh();
                        showToast("无线配对成功！请点击下方发现的无线调试端口或输入连接端口");
                    }
                });
    }

    /* ---------------------------------------------------------------------- */
    /*  USB-C Direct Mirror & Enable Wireless 5555                            */
    /* ---------------------------------------------------------------------- */

    private void startUsbMirrorSession(UsbDevice usbDevice, String label) {
        stopNotificationSyncClient();
        stopMirrorSession(false);

        final int sid = ++activeSessionId;
        this.isUsbSession = true;
        this.userInitiatedDisconnect = false;
        this.privacyPaused = false;
        this.reconnectAttempt = 0;
        this.activeHost = "usb";
        this.activePort = 5555;
        this.activeAlias = label == null ? "" : label.trim();
        this.activeDeviceName = !activeAlias.isEmpty() ? activeAlias : "USB 手机";
        this.activeNewDisplay = "";
        this.activeLaunchApp = "";
        this.activeVideoSource = "display";
        this.activeCameraFacing = "back";
        this.cameraTorchOn = false;
        this.activeSettings = settings.copy();
        this.screenOffActive = activeSettings.turnScreenOff;

        prepareMirrorUiForSession("正在通过 USB-C 建立零延迟镜像…");

        final MirrorSettings snap = activeSettings.copy();
        final ScrcpyClient.Listener sessionListener = createScrcpyListener(sid);
        ioExecutor.execute(() -> {
            UsbAdbTransport transport = null;
            try {
                transport = UsbAdbTransport.open(MainActivity.this, usbDevice);
                byte[] jarBytes = loadServerJarBytes();
                if (sid != activeSessionId) {
                    transport.close();
                    return;
                }
                ScrcpyConfig config = buildScrcpyConfig("usb", 5555, snap, "", "", "display", "back");
                ScrcpyClient client = new ScrcpyClient(
                        getAdbKeyDir(),
                        new ByteArrayInputStream(jarBytes),
                        jarBytes.length,
                        config,
                        sessionListener
                );
                client.setCustomTransport(transport);
                final UsbAdbTransport finalTransport = transport;
                mainHandler.post(() -> {
                    if (sid != activeSessionId || !inMirrorView) {
                        client.stop();
                        try {
                            finalTransport.close();
                        } catch (Throwable ignored) {
                        }
                        return;
                    }
                    bindActiveClient(client);
                    client.start();
                });
            } catch (Throwable t) {
                if (transport != null) {
                    try {
                        transport.close();
                    } catch (Throwable ignored) {
                    }
                }
                mainHandler.post(() -> {
                    if (sid != activeSessionId || !inMirrorView) return;
                    updateConnectionOverlay(
                            ScrcpyClient.State.ERROR,
                            "USB-C 连接失败：" + (t.getMessage() != null ? t.getMessage() : t.getClass().getSimpleName())
                    );
                });
            }
        });
    }

    private void enableWireless5555OverUsb(UsbDevice usbDevice, String label) {
        showToast("正在通过 USB-C 为手机开启无线调试端口 5555…");
        ioExecutor.execute(() -> {
            UsbAdbTransport transport = null;
            AdbConnection conn = null;
            try {
                transport = UsbAdbTransport.open(MainActivity.this, usbDevice);
                AdbKeyPair keyPair = AdbKeyPair.loadOrCreate(getAdbKeyDir());
                conn = new AdbConnection(transport, keyPair, () ->
                        mainHandler.post(() -> showToast("请在手机上点击「允许 USB 调试」")));
                conn.connect(10_000, 30_000);

                String detectedIp = "";
                try {
                    String ipOut = conn.execShell("ip -4 addr show wlan0 2>/dev/null; ip route 2>/dev/null", 3000);
                    detectedIp = extractLanIpv4(ipOut);
                } catch (Throwable ignored) {
                }

                conn.enableTcpip(5555, 5000);
                final String finalIp = detectedIp;
                mainHandler.post(() -> {
                    if (!finalIp.isEmpty()) {
                        store.upsertProfile(finalIp, 5555, label, label);
                        quickEndpointInput.setText(finalIp + ":5555");
                        renderSavedProfiles();
                        showToast("已开启无线 5555（" + finalIp + ":5555），拔掉数据线即可直连！");
                    } else {
                        showToast("已开启无线 5555！拔掉数据线后在上方输入手机 IP:5555 即可连接");
                    }
                });
            } catch (Throwable t) {
                mainHandler.post(() -> showToast("开启无线 5555 失败："
                        + (t.getMessage() != null ? t.getMessage() : t.getClass().getSimpleName())));
            } finally {
                if (conn != null) {
                    try {
                        conn.close();
                    } catch (Throwable ignored) {
                    }
                }
                if (transport != null) {
                    try {
                        transport.close();
                    } catch (Throwable ignored) {
                    }
                }
            }
        });
    }

    private static String extractLanIpv4(String raw) {
        if (raw == null || raw.isEmpty()) return "";
        Matcher m1 = IPV4_INET_PATTERN.matcher(raw);
        while (m1.find()) {
            String ip = m1.group(1);
            if (ip != null && !ip.startsWith("127.")) return ip;
        }
        Matcher m2 = IPV4_SRC_PATTERN.matcher(raw);
        while (m2.find()) {
            String ip = m2.group(1);
            if (ip != null && !ip.startsWith("127.")) return ip;
        }
        return "";
    }

    /* ---------------------------------------------------------------------- */
    /*  Mirroring / Virtual Display / Wireless Camera Lifecycle               */
    /* ---------------------------------------------------------------------- */

    private void startMirrorSession(
            String host,
            int port,
            String alias,
            String newDisplay,
            String launchApp,
            String videoSource,
            String cameraFacing,
            boolean isAutoReconnect
    ) {
        stopNotificationSyncClient();
        stopMirrorSession(false);

        final int sid = ++activeSessionId;
        this.isUsbSession = false;
        this.userInitiatedDisconnect = false;
        this.privacyPaused = false;
        if (!isAutoReconnect) {
            this.reconnectAttempt = 0;
        }
        this.activeHost = host;
        this.activePort = port;
        this.activeAlias = alias == null ? "" : alias.trim();
        this.activeNewDisplay = newDisplay == null ? "" : newDisplay.trim();
        this.activeLaunchApp = launchApp == null ? "" : launchApp.trim();
        this.activeVideoSource = "camera".equalsIgnoreCase(videoSource) ? "camera" : "display";
        this.activeCameraFacing = "front".equalsIgnoreCase(cameraFacing) ? "front" : "back";
        this.cameraTorchOn = false;
        this.activeSettings = store.loadEffectiveSettings(host, port);

        String baseName = !this.activeAlias.isEmpty() ? this.activeAlias : (host + ":" + port);
        this.activeDeviceName = baseName;
        this.screenOffActive = !"camera".equals(activeVideoSource) && activeSettings.turnScreenOff;

        String statusMsg = "camera".equals(activeVideoSource)
                ? "正在启动手机无线摄像头 (" + ("front".equals(activeCameraFacing) ? "前置" : "后置") + ")…"
                : (!activeNewDisplay.isEmpty()
                ? "正在创建独立虚拟副屏 (" + activeNewDisplay + ")…"
                : "正在连接 " + host + ":" + port + "…");

        prepareMirrorUiForSession(statusMsg);
        patternGuideView.setActiveDevice(host, port);

        final MirrorSettings snap = activeSettings.copy();
        final ScrcpyClient.Listener sessionListener = createScrcpyListener(sid);
        ioExecutor.execute(() -> {
            try {
                byte[] jarBytes = loadServerJarBytes();
                if (sid != activeSessionId) return;

                ScrcpyConfig config = buildScrcpyConfig(
                        host, port, snap, activeNewDisplay, activeLaunchApp, activeVideoSource, activeCameraFacing);

                ScrcpyClient client = new ScrcpyClient(
                        getAdbKeyDir(),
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
                    bindActiveClient(client);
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

    private ScrcpyConfig buildScrcpyConfig(
            String host,
            int port,
            MirrorSettings snap,
            String newDisplay,
            String launchApp,
            String videoSource,
            String cameraFacing
    ) {
        ScrcpyConfig.Builder b = ScrcpyConfig.builder(host)
                .port(port)
                .maxSize(snap.maxSize)
                .maxFps(snap.maxFps)
                .bitRate(snap.bitRateMbps * 1_000_000)
                .videoCodec(snap.videoCodec)
                .audioEnabled(snap.audio)
                .audioCodec(snap.audioCodec)
                .audioSource(snap.audioSource)
                .stayAwake(snap.stayAwake)
                .turnScreenOff(snap.turnScreenOff)
                .videoSource(videoSource)
                .cameraFacing(cameraFacing);

        if ("camera".equals(videoSource)) {
            b.cameraSize("1280x720");
        } else {
            if (newDisplay != null && !newDisplay.isEmpty()) {
                b.newDisplay(newDisplay).vdDestroyContent(true);
            }
            if (launchApp != null && !launchApp.isEmpty()) {
                b.launchApp(launchApp);
            }
        }
        return b.build();
    }

    private void prepareMirrorUiForSession(String connectingMessage) {
        this.deviceLocked = false;
        this.lowFpsStreak = 0;
        this.lagHintDismissedForSession = false;
        this.notifBaselineSeeded = false;
        this.seenNotifFingerprints.clear();
        this.renderedFramesInSec.set(0);
        this.measuredRenderFps = 0;

        boolean isCamera = "camera".equals(activeVideoSource);
        if (isCamera) {
            phoneBezel.setVideoSize(1280, 720);
        } else {
            int[] vdWh = parseVirtualDisplaySize(activeNewDisplay);
            if (vdWh != null) {
                phoneBezel.setVideoSize(vdWh[0], vdWh[1]);
            }
        }
        String headerName = activeDeviceName;
        if (isCamera) {
            headerName = activeDeviceName + " · 无线摄像头";
        } else if (!activeNewDisplay.isEmpty() && !activeDeviceName.contains("副屏")) {
            headerName = activeDeviceName + " · 副屏";
        }
        topDeviceNameText.setText(headerName);
        topTelemetryText.setText("正在建立连接…");

        topScreenOffBtn.setVisibility(isCamera ? View.GONE : View.VISIBLE);
        topCameraSwitchBtn.setVisibility(isUsbSession ? View.GONE : View.VISIBLE);
        topCameraSwitchBtn.setBackgroundResource(isCamera ? R.drawable.bg_icon_btn_active : R.drawable.bg_icon_btn);
        cameraControlsRow.setVisibility(isCamera ? View.VISIBLE : View.GONE);
        if (camTorchBtn != null) {
            camTorchBtn.setBackgroundResource(R.drawable.bg_icon_btn);
            camTorchBtn.setColorFilter(0xFFFFFFFF);
        }
        bottomGestureBar.setVisibility(isCamera ? View.GONE : View.VISIBLE);
        lagHintPill.setVisibility(View.GONE);
        otpBannerPill.setVisibility(View.GONE);

        updateScreenOffUi();
        patternGuideView.resetSessionState();
        layoutFloatingPills();
        showMirrorView();
        updateConnectionOverlay(ScrcpyClient.State.CONNECTING, connectingMessage);

        final int sid = activeSessionId;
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
        mp4Recorder = new StreamMp4Recorder(new StreamMp4Recorder.Listener() {
            @Override
            public void onRecordingStarted() {
                mainHandler.post(() -> {
                    updateRecordingUi(true);
                    showToast("开始零转码录屏 (MP4)");
                });
            }

            @Override
            public void onRecordingStopped(String displayName, long durationMs, long bytesWritten) {
                mainHandler.post(() -> finalizeRecordingMediaStore(displayName, durationMs, bytesWritten, null));
            }

            @Override
            public void onRecordingError(String message) {
                mainHandler.post(() -> finalizeRecordingMediaStore(activeRecordingName, 0L, 0L, message));
            }
        });
        updateRecordingUi(false);
        updateMuteUi();
        applyTouchSettings();
    }

    private void bindActiveClient(ScrcpyClient client) {
        scrcpyClient = client;
        touchController.setClient(client);
        gamepadController.setClient(client);
        uhidKeyboard.setClient(client);
    }

    private void stopMirrorSession(boolean returnToHub) {
        activeSessionId++;
        mainHandler.removeCallbacks(hideTopBarRunnable);
        mainHandler.removeCallbacks(fpsTicker);
        mainHandler.removeCallbacks(mirrorNotifPoller);
        mainHandler.removeCallbacks(pendingReconnectRunnable);

        stopRecordingIfActive();

        if (uhidKeyboard != null) {
            uhidKeyboard.detach();
            uhidKeyboard.setClient(null);
        }
        if (gamepadController != null) {
            gamepadController.setClient(null);
        }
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
        mp4Recorder = null;

        connectionState = ScrcpyClient.State.IDLE;
        deviceLocked = false;
        if (patternGuideView != null) {
            patternGuideView.resetSessionState();
        }
        if (returnToHub) {
            if (isSecondaryWindow) {
                finish();
            } else {
                showHubView();
            }
        }
    }

    private File getAdbKeyDir() {
        File keyDir = new File(getFilesDir(), "adbkeys");
        if (!keyDir.exists()) {
            //noinspection ResultOfMethodCallIgnored
            keyDir.mkdirs();
        }
        return keyDir;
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
    /*  ScrcpyClient.Listener                                                 */
    /* ---------------------------------------------------------------------- */

    private ScrcpyClient.Listener createScrcpyListener(final int sid) {
        return new ScrcpyClient.Listener() {
            @Override
            public void onStateChanged(ScrcpyClient.State state, String message) {
                if (sid != activeSessionId) return;
                mainHandler.post(() -> {
                    if (sid != activeSessionId || !inMirrorView) return;
                    if (state == ScrcpyClient.State.CONNECTED) {
                        reconnectAttempt = 0;
                        updateConnectionOverlay(state, message);
                        if (!isUsbSession && !activeHost.isEmpty()) {
                            store.upsertProfile(activeHost, activePort, activeAlias, activeDeviceName);
                        }
                        if (activeSettings != null && activeSettings.uhidKeyboard && !"camera".equals(activeVideoSource)) {
                            uhidKeyboard.attach();
                        }
                        mainHandler.removeCallbacks(mirrorNotifPoller);
                        if (activeSettings != null && activeSettings.notificationSync) {
                            mainHandler.postDelayed(mirrorNotifPoller, 2000L);
                        }
                        return;
                    }

                    if ((state == ScrcpyClient.State.ERROR || state == ScrcpyClient.State.DISCONNECTED)
                            && shouldAutoReconnect(message)) {
                        scheduleAutoReconnect(message);
                        return;
                    }
                    updateConnectionOverlay(state, message);
                });
            }

            @Override
            public void onVideoMeta(String deviceName, String codec, int width, int height) {
                if (sid != activeSessionId) return;
                activeVideoWidth = width;
                activeVideoHeight = height;

                HardwareVideoDecoder dec = videoDecoder;
                if (dec != null) {
                    dec.configure(codec, width, height);
                }
                StreamMp4Recorder rec = mp4Recorder;
                if (rec != null) {
                    rec.configureVideo(codec, width, height);
                }

                mainHandler.post(() -> {
                    if (sid != activeSessionId || !inMirrorView) return;
                    if (deviceName != null && !deviceName.trim().isEmpty()) {
                        activeDeviceName = deviceName.trim();
                        String title = activeAlias.isEmpty() ? activeDeviceName : activeAlias;
                        if ("camera".equals(activeVideoSource)) {
                            title += " · 无线摄像头";
                        } else if (!activeNewDisplay.isEmpty() && !title.contains("副屏")) {
                            title += " · 副屏";
                        }
                        topDeviceNameText.setText(title);
                        if (!isUsbSession && !activeHost.isEmpty()) {
                            store.upsertProfile(activeHost, activePort, activeAlias, activeDeviceName);
                        }
                    }
                    phoneBezel.setVideoSize(width, height);
                    touchController.setVideoSize(width, height);
                    gamepadController.setVideoSize(width, height);
                });
            }

            @Override
            public void onVideoPacket(byte[] data, long ptsUs, boolean isConfig, boolean isKeyFrame) {
                if (sid != activeSessionId) return;
                HardwareVideoDecoder dec = videoDecoder;
                if (dec != null) {
                    dec.queuePacket(data, ptsUs, isConfig, isKeyFrame);
                }
                StreamMp4Recorder rec = mp4Recorder;
                if (rec != null) {
                    rec.onVideoPacket(data, ptsUs, isConfig, isKeyFrame);
                }
            }

            @Override
            public void onAudioMeta(String codec, int sampleRate, int channels) {
                if (sid != activeSessionId) return;
                NativeAudioPlayer ap = audioPlayer;
                if (ap != null) {
                    ap.configure(codec, sampleRate, channels);
                }
                StreamMp4Recorder rec = mp4Recorder;
                if (rec != null) {
                    rec.configureAudio(codec, sampleRate, channels);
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
                StreamMp4Recorder rec = mp4Recorder;
                if (rec != null) {
                    rec.onAudioPacket(data, ptsUs, isConfig);
                }
            }

            @Override
            public void onClipboard(String text) {
                if (sid != activeSessionId || text == null || text.isEmpty()) return;
                mainHandler.post(() -> {
                    if (sid != activeSessionId || !inMirrorView) return;
                    lastPhoneClipboard = text;
                    copyToLocalClipboard("PicoPhone", text);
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

                    evaluateAdaptiveLagHint(fps, t.bitrateKbps);

                    if (!"camera".equals(activeVideoSource)) {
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
                                activeSettings != null && activeSettings.autoShowPatternGuide
                        );
                        layoutFloatingPills();
                    }
                });
            }

            @Override
            public void onError(String message, boolean fatal) {
                if (sid != activeSessionId) return;
                mainHandler.post(() -> {
                    if (sid != activeSessionId || !inMirrorView) return;
                    if (fatal && shouldAutoReconnect(message)) {
                        scheduleAutoReconnect(message);
                        return;
                    }
                    showToast(message != null ? message : "镜像连接异常");
                    if (fatal) {
                        updateConnectionOverlay(ScrcpyClient.State.ERROR, message);
                    }
                });
            }
        };
    }

    private boolean shouldAutoReconnect(String reason) {
        if (userInitiatedDisconnect || privacyPaused || isUsbSession || activeHost.isEmpty()) {
            return false;
        }
        if (activeSettings == null || !activeSettings.autoReconnect) {
            return false;
        }
        if (reconnectAttempt >= RECONNECT_BACKOFF_MS.length) {
            return false;
        }
        if (reason != null) {
            String lower = reason.toLowerCase(Locale.ROOT);
            if (lower.contains("拒绝") || lower.contains("授权") || lower.contains("auth") || lower.contains("denied")) {
                return false;
            }
        }
        return true;
    }

    private void scheduleAutoReconnect(String reason) {
        long delayMs = RECONNECT_BACKOFF_MS[reconnectAttempt];
        reconnectAttempt++;
        updateConnectionOverlay(
                ScrcpyClient.State.CONNECTING,
                "连接中断，正在自动重连（第 " + reconnectAttempt + "/" + RECONNECT_BACKOFF_MS.length + " 次）…"
                        + (reason != null && !reason.isEmpty() ? "\n" + reason : "")
        );
        mainHandler.removeCallbacks(pendingReconnectRunnable);
        mainHandler.postDelayed(pendingReconnectRunnable, delayMs);
    }

    private void evaluateAdaptiveLagHint(int fps, int bitrateKbps) {
        if (activeSettings == null || !activeSettings.adaptiveQualityHint
                || lagHintDismissedForSession
                || connectionState != ScrcpyClient.State.CONNECTED) {
            return;
        }
        int target = Math.max(30, activeSettings.maxFps);
        // Only count as lag when stream is actively pushing frames (bitrate > 350 kbps) yet FPS stays low
        if (bitrateKbps > 350 && fps > 0 && fps < Math.max(14, Math.round(target * 0.45f))) {
            lowFpsStreak++;
            if (lowFpsStreak >= 3 && (activeSettings.bitRateMbps > 4 || activeSettings.maxSize > 1080)) {
                if (lagHintPill.getVisibility() != View.VISIBLE) {
                    lagHintPill.setVisibility(View.VISIBLE);
                    layoutFloatingPills();
                }
            }
        } else {
            lowFpsStreak = 0;
        }
    }

    private void applyLagRecoveryOptimization() {
        lagHintDismissedForSession = true;
        lagHintPill.setVisibility(View.GONE);
        layoutFloatingPills();
        if (activeSettings == null) return;

        MirrorSettings next = activeSettings.copy();
        next.bitRateMbps = Math.max(4, Math.round(next.bitRateMbps * 0.65f));
        if (next.maxSize > 1080) next.maxSize = 1080;
        activeSettings = next;
        if (!isUsbSession && !activeHost.isEmpty()) {
            if (store.hasDeviceCustomSettings(activeHost, activePort)) {
                store.saveDeviceSettings(activeHost, activePort, next);
            } else {
                settings = next;
                store.saveSettings(next);
            }
            showToast("已优化为 " + next.maxSize + "p / " + next.bitRateMbps + " Mbps，正在重连…");
            startMirrorSession(activeHost, activePort, activeAlias, activeNewDisplay,
                    activeLaunchApp, activeVideoSource, activeCameraFacing, false);
        }
    }

    /* ---------------------------------------------------------------------- */
    /*  Zero-Reencode MP4 Recording                                           */
    /* ---------------------------------------------------------------------- */

    private void toggleRecording() {
        if (mp4Recorder == null || connectionState != ScrcpyClient.State.CONNECTED) {
            showToast("请等待连接画面就绪后再开始录屏");
            return;
        }
        if (mp4Recorder.isRecording()) {
            stopRecordingIfActive();
            return;
        }
        try {
            String ts = new SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(new Date());
            String fileName = "PicoPhone-" + ts + ".mp4";
            ContentValues values = new ContentValues();
            values.put(MediaStore.Video.Media.DISPLAY_NAME, fileName);
            values.put(MediaStore.Video.Media.MIME_TYPE, "video/mp4");
            values.put(MediaStore.Video.Media.RELATIVE_PATH, Environment.DIRECTORY_MOVIES + "/PicoPhoneMirror");
            values.put(MediaStore.Video.Media.IS_PENDING, 1);

            ContentResolver resolver = getContentResolver();
            Uri uri = resolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values);
            if (uri == null) {
                throw new IOException("无法创建相册视频条目");
            }
            ParcelFileDescriptor pfd = resolver.openFileDescriptor(uri, "rw");
            if (pfd == null) {
                resolver.delete(uri, null, null);
                throw new IOException("无法打开视频文件描述符");
            }
            activeRecordingUri = uri;
            activeRecordingPfd = pfd;
            activeRecordingName = fileName;

            if (!mp4Recorder.start(pfd.getFileDescriptor(), fileName)) {
                closeRecordingFdAndCleanup(true);
                showToast("录屏未能启动，请重试");
            }
        } catch (Throwable t) {
            closeRecordingFdAndCleanup(true);
            showToast("启动录屏失败：" + t.getMessage());
        }
    }

    private void stopRecordingIfActive() {
        StreamMp4Recorder rec = mp4Recorder;
        if (rec != null && rec.isRecording()) {
            rec.stop();
        } else {
            closeRecordingFdAndCleanup(false);
        }
    }

    private void finalizeRecordingMediaStore(String displayName, long durationMs, long bytesWritten, String errorMsg) {
        updateRecordingUi(false);
        boolean discard = errorMsg != null || bytesWritten <= 0L;
        closeRecordingFdAndCleanup(discard);
        if (errorMsg != null) {
            showToast(errorMsg);
        } else if (bytesWritten > 0L) {
            showToast("录屏已保存至 Movies/PicoPhoneMirror/" + displayName
                    + " (" + formatElapsed(durationMs) + ")");
        } else {
            showToast("录屏时间过短，未写入有效视频帧");
        }
    }

    private void closeRecordingFdAndCleanup(boolean deleteEntry) {
        ParcelFileDescriptor pfd = activeRecordingPfd;
        activeRecordingPfd = null;
        if (pfd != null) {
            try {
                pfd.close();
            } catch (Throwable ignored) {
            }
        }
        Uri uri = activeRecordingUri;
        activeRecordingUri = null;
        activeRecordingName = "";
        if (uri != null) {
            try {
                if (deleteEntry) {
                    getContentResolver().delete(uri, null, null);
                } else {
                    ContentValues done = new ContentValues();
                    done.put(MediaStore.Video.Media.IS_PENDING, 0);
                    getContentResolver().update(uri, done, null, null);
                }
            } catch (Throwable ignored) {
            }
        }
    }

    private void updateRecordingUi(boolean recording) {
        if (topRecordBtn != null) {
            topRecordBtn.setImageResource(recording ? R.drawable.ic_stop : R.drawable.ic_record);
            topRecordBtn.setBackgroundResource(recording ? R.drawable.bg_icon_btn_active : R.drawable.bg_icon_btn);
        }
        if (recordingPill != null) {
            recordingPill.setVisibility(recording ? View.VISIBLE : View.GONE);
            if (recording) {
                recordingPill.setText("● 00:00");
            }
        }
    }

    private void updateRecordingTimerUi() {
        if (mp4Recorder != null && mp4Recorder.isRecording() && recordingPill != null) {
            recordingPill.setVisibility(View.VISIBLE);
            recordingPill.setText("● " + formatElapsed(mp4Recorder.getElapsedMs()));
        }
    }

    private static String formatElapsed(long ms) {
        long sec = Math.max(0L, ms / 1000L);
        return String.format(Locale.US, "%02d:%02d", sec / 60L, sec % 60L);
    }

    /* ---------------------------------------------------------------------- */
    /*  Notification & OTP Sync (Mirror Poll + Hub Light Companion)           */
    /* ---------------------------------------------------------------------- */

    private void startNotificationSyncClient(String host, int port, String label) {
        stopNotificationSyncClient();
        requestPostNotificationsOnceIfNeeded();

        this.notifSyncLabel = (label != null && !label.isEmpty()) ? label : (host + ":" + port);
        NotificationSyncClient client = new NotificationSyncClient(
                getAdbKeyDir(),
                host,
                port,
                new NotificationSyncClient.Listener() {
                    @Override
                    public void onConnected(String deviceName) {
                        mainHandler.post(() -> {
                            if (deviceName != null && !deviceName.isEmpty()) {
                                notifSyncLabel = deviceName;
                            }
                            updateNotifSyncBanner();
                            showToast("已开启轻监听：" + notifSyncLabel);
                        });
                    }

                    @Override
                    public void onNotifications(List<NotificationParser.PhoneNotification> newItems) {
                        if (newItems == null || newItems.isEmpty()) return;
                        mainHandler.post(() -> handleIncomingNotifications(newItems, true));
                    }

                    @Override
                    public void onOtpDetected(NotificationParser.PhoneNotification notif) {
                        if (notif == null || notif.otpCode == null || notif.otpCode.isEmpty()) return;
                        mainHandler.post(() -> handleDetectedOtp(notif));
                    }

                    @Override
                    public void onDisconnected(String reason) {
                        mainHandler.post(() -> {
                            if (notificationSyncClient != null && !notificationSyncClient.isRunning()) {
                                notificationSyncClient = null;
                                updateNotifSyncBanner();
                            }
                        });
                    }
                }
        );
        WifiDirectNetwork.RoutePlan routePlan = WifiDirectNetwork.resolveRoutePlan(this, host);
        client.setNetworkRoute(routePlan.primarySocketFactory, routePlan.fallbackSocketFactory, routePlan.vpnActive);
        this.notificationSyncClient = client;
        updateNotifSyncBanner();
        client.start();
    }

    private void stopNotificationSyncClient() {
        NotificationSyncClient old = notificationSyncClient;
        notificationSyncClient = null;
        if (old != null) {
            try {
                old.stop();
            } catch (Throwable ignored) {
            }
        }
        updateNotifSyncBanner();
    }

    private void updateNotifSyncBanner() {
        if (notifSyncBanner == null || notifSyncText == null) return;
        boolean running = notificationSyncClient != null && notificationSyncClient.isRunning();
        notifSyncBanner.setVisibility(running ? View.VISIBLE : View.GONE);
        if (running) {
            notifSyncText.setText("轻监听中：" + notifSyncLabel + " · 自动同步通知与验证码");
        }
    }

    private void pollMirrorNotificationsOnce() {
        ScrcpyClient client = scrcpyClient;
        if (client == null || !notifPollInFlight.compareAndSet(false, true)) return;
        ioExecutor.execute(() -> {
            try {
                List<NotificationParser.PhoneNotification> list = client.pollNotifications();
                if (list == null) return;

                synchronized (recentNotifications) {
                    recentNotifications.clear();
                    int limit = Math.min(30, list.size());
                    for (int i = 0; i < limit; i++) {
                        recentNotifications.add(list.get(i));
                    }
                }

                List<NotificationParser.PhoneNotification> newItems = new ArrayList<>();
                for (NotificationParser.PhoneNotification n : list) {
                    String fp = n.key + "|" + n.title + "|" + n.text;
                    if (seenNotifFingerprints.add(fp) && notifBaselineSeeded) {
                        newItems.add(n);
                    }
                }
                notifBaselineSeeded = true;

                if (!newItems.isEmpty()) {
                    mainHandler.post(() -> handleIncomingNotifications(newItems, false));
                }
            } catch (Throwable ignored) {
            } finally {
                notifPollInFlight.set(false);
            }
        });
    }

    private void handleIncomingNotifications(
            List<NotificationParser.PhoneNotification> newItems,
            boolean postAllToSystemShade
    ) {
        synchronized (recentNotifications) {
            for (NotificationParser.PhoneNotification n : newItems) {
                recentNotifications.add(0, n);
            }
            while (recentNotifications.size() > 30) {
                recentNotifications.remove(recentNotifications.size() - 1);
            }
        }
        for (NotificationParser.PhoneNotification n : newItems) {
            if (n.otpCode != null && !n.otpCode.isEmpty()) {
                handleDetectedOtp(n);
            } else if (postAllToSystemShade) {
                String title = n.title.isEmpty() ? notifSyncLabel : n.title;
                postSystemNotification(title, n.text);
            }
        }
    }

    private void handleDetectedOtp(NotificationParser.PhoneNotification notif) {
        String code = notif.otpCode;
        if (code == null || code.isEmpty()) return;
        lastOtpCode = code;
        lastPhoneClipboard = code;
        copyToLocalClipboard("Phone OTP", code);

        showToast("已自动复制验证码：" + code);
        postSystemNotification("已自动复制验证码：" + code,
                (!notif.title.isEmpty() ? notif.title + "：" : "") + notif.text);

        if (inMirrorView && otpBannerPill != null) {
            otpBannerPill.setText("已自动复制验证码：" + code + " · 点此直接填入");
            otpBannerPill.setVisibility(View.VISIBLE);
            layoutFloatingPills();
            mainHandler.removeCallbacks(hideOtpBannerRunnable);
            mainHandler.postDelayed(hideOtpBannerRunnable, 12_000L);
        }
    }

    private void createNotificationChannel() {
        if (notificationManager == null) return;
        NotificationChannel ch = new NotificationChannel(
                NOTIF_CHANNEL_ID,
                getString(R.string.notif_channel_phone_name),
                NotificationManager.IMPORTANCE_DEFAULT
        );
        ch.setDescription(getString(R.string.notif_channel_phone_desc));
        notificationManager.createNotificationChannel(ch);
    }

    private void requestPostNotificationsOnceIfNeeded() {
        if (Build.VERSION.SDK_INT >= 33
                && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            try {
                requestPermissions(new String[]{ Manifest.permission.POST_NOTIFICATIONS }, REQ_POST_NOTIFICATIONS);
            } catch (Throwable ignored) {
            }
        }
    }

    private void postSystemNotification(String title, String body) {
        if (notificationManager == null) return;
        if (Build.VERSION.SDK_INT >= 33
                && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            return;
        }
        try {
            Notification notif = new Notification.Builder(this, NOTIF_CHANNEL_ID)
                    .setSmallIcon(R.drawable.ic_bell)
                    .setContentTitle(title == null ? "手机通知" : title)
                    .setContentText(body == null ? "" : body)
                    .setAutoCancel(true)
                    .build();
            notificationManager.notify(nextNotifId.incrementAndGet(), notif);
        } catch (Throwable ignored) {
        }
    }

    /* ---------------------------------------------------------------------- */
    /*  Local AI Agent / MCP Bridge Server (127.0.0.1)                        */
    /* ---------------------------------------------------------------------- */

    private void openAgentBridgeDialog() {
        boolean running = agentBridgeServer != null && agentBridgeServer.isRunning();
        String token = store.getOrCreateAgentToken();
        AgentBridgeDialog.show(
                this,
                settings.agentBridgeEnabled,
                running,
                settings.agentBridgePort,
                token,
                enabled -> {
                    settings.agentBridgeEnabled = enabled;
                    store.saveSettings(settings);
                    if (activeSettings != null) {
                        activeSettings.agentBridgeEnabled = enabled;
                    }
                    return syncAgentBridgeState(enabled, true);
                }
        );
    }

    private boolean syncAgentBridgeState(boolean enable, boolean showFeedback) {
        if (!enable) {
            stopAgentBridgeServer();
            updateAgentBridgeButtonUi();
            if (showFeedback) showToast("本地 AI 操控桥已关闭");
            return false;
        }
        if (agentBridgeServer != null && agentBridgeServer.isRunning()) {
            updateAgentBridgeButtonUi();
            return true;
        }
        try {
            String token = store.getOrCreateAgentToken();
            LocalAgentBridgeServer server = new LocalAgentBridgeServer(
                    settings.agentBridgePort,
                    token,
                    createAgentBridgeDelegate()
            );
            server.start();
            agentBridgeServer = server;
            updateAgentBridgeButtonUi();
            if (showFeedback) {
                showToast("本地 AI 操控桥已启动：127.0.0.1:" + server.getPort());
            }
            return true;
        } catch (Throwable t) {
            updateAgentBridgeButtonUi();
            if (showFeedback) {
                showToast("启动本地 AI 操控桥失败：" + t.getMessage());
            }
            return false;
        }
    }

    private void stopAgentBridgeServer() {
        LocalAgentBridgeServer old = agentBridgeServer;
        agentBridgeServer = null;
        if (old != null) {
            try {
                old.stop();
            } catch (Throwable ignored) {
            }
        }
    }

    private void updateAgentBridgeButtonUi() {
        if (hubAgentBtn == null) return;
        boolean running = agentBridgeServer != null && agentBridgeServer.isRunning();
        hubAgentBtn.setBackgroundResource(running ? R.drawable.bg_icon_btn_active : R.drawable.bg_btn_secondary);
        hubAgentBtn.setColorFilter(running ? 0xFF6EE7B7 : 0xFFFFFFFF);
    }

    private LocalAgentBridgeServer.Delegate createAgentBridgeDelegate() {
        return new LocalAgentBridgeServer.Delegate() {
            @Override
            public boolean isConnected() {
                return inMirrorView && scrcpyClient != null && connectionState == ScrcpyClient.State.CONNECTED;
            }

            @Override
            public String getDeviceName() {
                return activeDeviceName;
            }

            @Override
            public int getVideoWidth() {
                return activeVideoWidth;
            }

            @Override
            public int getVideoHeight() {
                return activeVideoHeight;
            }

            @Override
            public byte[] capturePng() throws IOException {
                ScrcpyClient c = scrcpyClient;
                if (c != null) {
                    try {
                        byte[] raw = c.captureScreencapPng();
                        if (raw != null && raw.length > 8) {
                            return raw;
                        }
                    } catch (Throwable ignored) {
                    }
                }
                // Fallback to TextureView bitmap on main thread
                final byte[][] resultHolder = new byte[1][];
                CountDownLatch latch = new CountDownLatch(1);
                mainHandler.post(() -> {
                    try {
                        Bitmap bmp = phoneBezel != null ? phoneBezel.getTextureView().getBitmap() : null;
                        if (bmp != null) {
                            ByteArrayOutputStream baos = new ByteArrayOutputStream();
                            bmp.compress(Bitmap.CompressFormat.PNG, 100, baos);
                            bmp.recycle();
                            resultHolder[0] = baos.toByteArray();
                        }
                    } finally {
                        latch.countDown();
                    }
                });
                try {
                    latch.await(2, TimeUnit.SECONDS);
                } catch (InterruptedException ignored) {
                    Thread.currentThread().interrupt();
                }
                if (resultHolder[0] == null || resultHolder[0].length == 0) {
                    throw new IOException("当前无可用画面");
                }
                return resultHolder[0];
            }

            @Override
            public String dumpUiXml() throws IOException {
                ScrcpyClient c = scrcpyClient;
                if (c == null) throw new IOException("手机未连接");
                return c.dumpUiHierarchyXml();
            }

            @Override
            public void tap(int x, int y) {
                ScrcpyClient c = scrcpyClient;
                if (c == null) return;
                int w = activeVideoWidth;
                int h = activeVideoHeight;
                c.sendTouch(MotionEvent.ACTION_DOWN, 100L, x, y, w, h, 1.0f, 0, 0);
                try {
                    Thread.sleep(45L);
                } catch (InterruptedException ignored) {
                    Thread.currentThread().interrupt();
                }
                c.sendTouch(MotionEvent.ACTION_UP, 100L, x, y, w, h, 0.0f, 0, 0);
            }

            @Override
            public void swipe(int x1, int y1, int x2, int y2, int durationMs) {
                ScrcpyClient c = scrcpyClient;
                if (c == null) return;
                int w = activeVideoWidth;
                int h = activeVideoHeight;
                int clampedDur = Math.max(60, Math.min(3000, durationMs));
                int steps = Math.max(4, Math.min(24, clampedDur / 25));
                long stepDelay = clampedDur / steps;

                c.sendTouch(MotionEvent.ACTION_DOWN, 101L, x1, y1, w, h, 1.0f, 0, 0);
                for (int i = 1; i <= steps; i++) {
                    try {
                        Thread.sleep(stepDelay);
                    } catch (InterruptedException ignored) {
                        Thread.currentThread().interrupt();
                        break;
                    }
                    int cx = x1 + ((x2 - x1) * i) / steps;
                    int cy = y1 + ((y2 - y1) * i) / steps;
                    c.sendTouch(MotionEvent.ACTION_MOVE, 101L, cx, cy, w, h, 1.0f, 0, 0);
                }
                c.sendTouch(MotionEvent.ACTION_UP, 101L, x2, y2, w, h, 0.0f, 0, 0);
            }

            @Override
            public void sendText(String text) {
                ScrcpyClient c = scrcpyClient;
                if (c != null && text != null) c.sendText(text);
            }

            @Override
            public void sendAction(String action) {
                ScrcpyClient c = scrcpyClient;
                if (c != null && action != null) c.sendAction(action);
            }

            @Override
            public void sendKey(int keycode) {
                ScrcpyClient c = scrcpyClient;
                if (c == null) return;
                c.sendKey(0, keycode, 0, 0);
                c.sendKey(1, keycode, 0, 0);
            }

            @Override
            public void startApp(String pkg) {
                ScrcpyClient c = scrcpyClient;
                if (c != null && pkg != null) c.startApp(pkg);
            }

            @Override
            public List<NotificationParser.PhoneNotification> getRecentNotifications() {
                synchronized (recentNotifications) {
                    return new ArrayList<>(recentNotifications);
                }
            }
        };
    }

    /* ---------------------------------------------------------------------- */
    /*  Modals: App Launcher, Remote File Browser, Voice Input, Settings      */
    /* ---------------------------------------------------------------------- */

    private void openAppLauncherDialog() {
        if (scrcpyClient == null || connectionState != ScrcpyClient.State.CONNECTED) {
            showToast("请先连接手机后再打开应用启动器");
            return;
        }
        AppLauncherDialog.show(this, scrcpyClient, store, ioExecutor, new AppLauncherDialog.Listener() {
            @Override
            public void onLaunchInCurrentScreen(RemoteAppInfo app) {
                if (scrcpyClient != null) {
                    scrcpyClient.startApp(app.packageName);
                    showToast("正在打开 " + app.label);
                }
            }

            @Override
            public void onLaunchInVirtualDisplay(RemoteAppInfo app, String newDisplaySpec) {
                if (isUsbSession || activeHost.isEmpty()) {
                    showToast("无线连接模式下支持为应用新开独立副屏窗口");
                    return;
                }
                openNewSpatialWindow(activeHost, activePort, app.label + " · 副屏",
                        newDisplaySpec, app.packageName, "display", "");
            }

            @Override
            public void onOpenBlankVirtualDisplay(String newDisplaySpec, String label) {
                if (isUsbSession || activeHost.isEmpty()) {
                    showToast("无线连接模式下支持新开虚拟副屏窗口");
                    return;
                }
                openNewSpatialWindow(activeHost, activePort, activeDeviceName + " · " + label,
                        newDisplaySpec, "", "display", "");
            }
        });
    }

    private void openRemoteFileBrowserDialog() {
        if (scrcpyClient == null || connectionState != ScrcpyClient.State.CONNECTED) {
            showToast("请先连接手机后再浏览文件与相册");
            return;
        }
        RemoteFileBrowserDialog.show(this, scrcpyClient, ioExecutor, this::openFilePicker);
    }

    private void startVoiceRecognition() {
        Intent intent = new Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH);
        intent.putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM);
        intent.putExtra(RecognizerIntent.EXTRA_LANGUAGE, Locale.getDefault());
        intent.putExtra(RecognizerIntent.EXTRA_PROMPT, "请说出要输入到手机的内容");
        launchingExternalActivity = true;
        try {
            //noinspection deprecation
            startActivityForResult(intent, REQ_VOICE_INPUT);
        } catch (ActivityNotFoundException e) {
            launchingExternalActivity = false;
            showToast("当前头显未安装系统语音输入服务，请使用键盘输入");
        } catch (Throwable t) {
            launchingExternalActivity = false;
            showToast("无法启动语音输入：" + t.getMessage());
        }
    }

    private void toggleCameraMirrorMode() {
        if (isUsbSession || activeHost.isEmpty()) {
            showToast("仅无线连接支持一键切换无线摄像头模式");
            return;
        }
        String nextSource = "camera".equals(activeVideoSource) ? "display" : "camera";
        startMirrorSession(activeHost, activePort, activeAlias, "", "", nextSource, activeCameraFacing, false);
    }

    private void openSettingsDialog(String targetHost, int targetPort, String deviceLabel) {
        boolean hasDevice = targetHost != null && !targetHost.isEmpty();
        boolean isForCurrentSession = inMirrorView && hasDevice && targetHost.equals(activeHost) && targetPort == activePort;
        boolean hasOverride = hasDevice && store.hasDeviceCustomSettings(targetHost, targetPort);
        MirrorSettings initial = hasDevice
                ? store.loadEffectiveSettings(targetHost, targetPort)
                : settings;

        SettingsDialog.show(
                this,
                initial,
                isForCurrentSession || (inMirrorView && !hasDevice),
                deviceLabel,
                hasOverride,
                this::openAgentBridgeDialog,
                (newSettings, reconnectRequested, savePerDevice, clearPerDevice) -> {
                    if (clearPerDevice && hasDevice) {
                        store.saveDeviceSettings(targetHost, targetPort, null);
                        renderSavedProfiles();
                        if (isForCurrentSession) {
                            activeSettings = settings.copy();
                            applyTouchSettings();
                            if (!isUsbSession) {
                                showToast("已恢复跟随全局配置，正在重连…");
                                startMirrorSession(activeHost, activePort, activeAlias, activeNewDisplay,
                                        activeLaunchApp, activeVideoSource, activeCameraFacing, false);
                            }
                        } else {
                            showToast("已恢复跟随全局设置");
                        }
                        return;
                    }

                    if (newSettings == null) return;
                    MirrorSettings previousEffective = isForCurrentSession ? activeSettings : settings;
                    boolean screenOffChanged = previousEffective != null && newSettings.turnScreenOff != previousEffective.turnScreenOff;
                    boolean uhidChanged = previousEffective != null && newSettings.uhidKeyboard != previousEffective.uhidKeyboard;

                    if (savePerDevice && hasDevice) {
                        store.saveDeviceSettings(targetHost, targetPort, newSettings);
                        if (isForCurrentSession) {
                            activeSettings = newSettings.copy();
                        }
                        // Agent bridge is global
                        if (newSettings.agentBridgeEnabled != settings.agentBridgeEnabled) {
                            settings.agentBridgeEnabled = newSettings.agentBridgeEnabled;
                            store.saveSettings(settings);
                            syncAgentBridgeState(settings.agentBridgeEnabled, false);
                        }
                        renderSavedProfiles();
                    } else {
                        boolean bridgeChanged = newSettings.agentBridgeEnabled != settings.agentBridgeEnabled;
                        settings = newSettings.copy();
                        store.saveSettings(settings);
                        if (bridgeChanged) {
                            syncAgentBridgeState(settings.agentBridgeEnabled, false);
                        }
                        if (inMirrorView && (!hasDevice || !store.hasDeviceCustomSettings(activeHost, activePort))) {
                            activeSettings = settings.copy();
                        }
                    }

                    applyTouchSettings();

                    if (inMirrorView && scrcpyClient != null && (isForCurrentSession || !hasDevice)) {
                        if (uhidChanged && !"camera".equals(activeVideoSource)) {
                            if (activeSettings.uhidKeyboard) {
                                uhidKeyboard.attach();
                            } else {
                                uhidKeyboard.detach();
                            }
                        }
                        if (reconnectRequested && !activeHost.isEmpty() && !isUsbSession) {
                            showToast("正在应用新画质参数并重连…");
                            startMirrorSession(activeHost, activePort, activeAlias, activeNewDisplay,
                                    activeLaunchApp, activeVideoSource, activeCameraFacing, false);
                        } else if (screenOffChanged && !"camera".equals(activeVideoSource)) {
                            toggleScreenPower(activeSettings.turnScreenOff);
                        } else {
                            showToast("设置已生效");
                        }
                    } else {
                        showToast(savePerDevice ? "已保存该手机专属画质配置" : "全局设置已保存");
                    }
                }
        );
    }

    /* ---------------------------------------------------------------------- */
    /*  Mirror Controls, Overlay Layout, Screenshot, Clipboard & File Push    */
    /* ---------------------------------------------------------------------- */

    private void updateConnectionOverlay(ScrcpyClient.State state, String message) {
        this.connectionState = state;
        if (state == ScrcpyClient.State.CONNECTED) {
            topStatusDot.setBackgroundResource(R.drawable.bg_dot_connected);
            statusOverlay.setVisibility(View.GONE);
            updateScreenOffUi();
            layoutFloatingPills();
            scheduleTopBarAutoHide();
            return;
        }

        revealTopBar(true);
        screenOffPill.setVisibility(View.GONE);
        lockStatusPill.setVisibility(View.GONE);
        lagHintPill.setVisibility(View.GONE);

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
                statusReconnectBtn.setVisibility((activeHost.isEmpty() || isUsbSession) ? View.GONE : View.VISIBLE);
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
        if ("camera".equals(activeVideoSource)) return;
        screenOffActive = turnOff;
        updateScreenOffUi();
        sendAction(turnOff ? "screen_off" : "screen_on");
    }

    private void updateScreenOffUi() {
        boolean isCamera = "camera".equals(activeVideoSource);
        if (topScreenOffBtn != null) {
            topScreenOffBtn.setImageResource(screenOffActive ? R.drawable.ic_screen_off : R.drawable.ic_screen_on);
            topScreenOffBtn.setBackgroundResource(screenOffActive ? R.drawable.bg_icon_btn_active : R.drawable.bg_icon_btn);
        }
        if (railScreenBtn != null) {
            railScreenBtn.setImageResource(screenOffActive ? R.drawable.ic_screen_off : R.drawable.ic_screen_on);
            railScreenBtn.setBackgroundResource(screenOffActive ? R.drawable.bg_icon_btn_active : R.drawable.bg_icon_btn);
        }
        if (screenOffPill != null) {
            boolean show = !isCamera && screenOffActive && connectionState == ScrcpyClient.State.CONNECTED;
            screenOffPill.setVisibility(show ? View.VISIBLE : View.GONE);
        }
        layoutFloatingPills();
    }

    private void layoutFloatingPills() {
        int nextTop = dp(62);
        if (screenOffPill != null && screenOffPill.getVisibility() == View.VISIBLE) {
            setTopMargin(screenOffPill, nextTop);
            nextTop += dp(38);
        }
        if (lockStatusPill != null) {
            boolean showLock = !"camera".equals(activeVideoSource)
                    && deviceLocked
                    && connectionState == ScrcpyClient.State.CONNECTED
                    && !patternGuideView.isGuideVisible();
            lockStatusPill.setVisibility(showLock ? View.VISIBLE : View.GONE);
            if (showLock) {
                setTopMargin(lockStatusPill, nextTop);
                nextTop += dp(40);
            }
        }
        if (otpBannerPill != null && otpBannerPill.getVisibility() == View.VISIBLE) {
            setTopMargin(otpBannerPill, nextTop);
            nextTop += dp(40);
        }
        if (lagHintPill != null && lagHintPill.getVisibility() == View.VISIBLE) {
            setTopMargin(lagHintPill, nextTop);
        }
    }

    private static void setTopMargin(View v, int topPx) {
        FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) v.getLayoutParams();
        if (lp != null && lp.topMargin != topPx) {
            lp.topMargin = topPx;
            v.setLayoutParams(lp);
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
        boolean audioEnabled = activeSettings != null ? activeSettings.audio : settings.audio;
        boolean muted = audioPlayer == null || audioPlayer.isMuted() || !audioEnabled;
        topMuteBtn.setImageResource(muted ? R.drawable.ic_volume_mute : R.drawable.ic_volume_on);
        topMuteBtn.setBackgroundResource(!muted ? R.drawable.bg_icon_btn_active : R.drawable.bg_icon_btn);
    }

    private void applyTouchSettings() {
        if (touchController == null) return;
        MirrorSettings s = activeSettings != null ? activeSettings : settings;
        boolean patternVisible = patternGuideView != null && patternGuideView.isGuideVisible();
        boolean enableAntiJitter = s.antiJitter && !patternVisible;
        touchController.setAntiJitter(enableAntiJitter, s.tapDeadzoneDp * density);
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

    private void copyToLocalClipboard(String label, String text) {
        if (clipboardManager == null || text == null) return;
        try {
            clipboardManager.setPrimaryClip(ClipData.newPlainText(label, text));
        } catch (Throwable ignored) {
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
        launchingExternalActivity = true;
        try {
            //noinspection deprecation
            startActivityForResult(intent, REQ_PICK_FILE);
        } catch (Throwable t) {
            launchingExternalActivity = false;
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
                client.pushFile(in, fileSize, fileName, new ScrcpyClient.FilePushCallback() {
                    @Override
                    public void onProgress(long bytesSent, long totalBytes) {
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

    private void registerUsbReceiver() {
        IntentFilter filter = new IntentFilter();
        filter.addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED);
        filter.addAction(UsbManager.ACTION_USB_DEVICE_DETACHED);
        filter.addAction(ACTION_USB_PERMISSION);
        try {
            if (Build.VERSION.SDK_INT >= 33) {
                registerReceiver(usbReceiver, filter, Context.RECEIVER_EXPORTED);
            } else {
                registerReceiver(usbReceiver, filter);
            }
        } catch (Throwable ignored) {
        }
    }

    private void unregisterUsbReceiver() {
        try {
            unregisterReceiver(usbReceiver);
        } catch (Throwable ignored) {
        }
    }

    @SuppressWarnings("deprecation")
    private static UsbDevice extractUsbDevice(Intent intent) {
        if (Build.VERSION.SDK_INT >= 33) {
            return intent.getParcelableExtra(UsbManager.EXTRA_DEVICE, UsbDevice.class);
        }
        return intent.getParcelableExtra(UsbManager.EXTRA_DEVICE);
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
        btn.setLayoutParams(new LinearLayout.LayoutParams(dp(34), dp(34)));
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
