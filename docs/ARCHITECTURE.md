# PicoPhone Mirror Native Android App — Architecture & Contract

**Package ID:** `com.picomirror.app`
**Target Platform:** PICO Space Pro (Android 16 / API 36, ARM64), compatible with Android 10+ (API 29+)
**Language:** Pure Java 17 + Android Framework APIs (zero third-party Gradle bloat — builds on-device in ~5 seconds via `aapt2` + `javac` + `d8` + `apksigner`, AND follows standard Android `app/src/main/` structure for Android Studio).

---

## 1. Strict Worker Ownership

- **`backend-core`**:
  - `app/src/main/java/com/picomirror/adb/**` (`AdbKeyPair.java`, `AdbProtocol.java`, `AdbStream.java`, `AdbConnection.java`, `AdbSyncClient.java`, `MdnsDiscovery.java`)
  - `app/src/main/java/com/picomirror/scrcpy/**` (`ScrcpyProtocol.java`, `ScrcpyConfig.java`, `ScrcpyClient.java`, `DeviceStateParser.java`)
- **`media-input`**:
  - `app/src/main/java/com/picomirror/media/**` (`HardwareVideoDecoder.java`, `NativeAudioPlayer.java`)
  - `app/src/main/java/com/picomirror/input/**` (`TouchInputController.java`, `AndroidKeyMapper.java`)
- **`spatial-ui`**:
  - `app/src/main/AndroidManifest.xml`
  - `app/src/main/res/**` (drawables, adaptive icons, colors, styles, strings, layouts)
  - `app/src/main/java/com/picomirror/storage/**` (`DeviceStore.java`, `DeviceProfile.java`, `MirrorSettings.java`)
  - `app/src/main/java/com/picomirror/ui/**` (`MainActivity.java`, `PhoneBezelLayout.java`, `PatternGuideView.java`, `SettingsDialog.java`, `ImeBarController.java`)
- **`verifier-ops`**:
  - `scripts/build-apk.sh`, `scripts/install-apk.sh`
  - `tests/**` (pure JVM unit tests + live Motorola ADB/scrcpy integration harness)
  - `README.md`

---

## 2. Core Inter-Module Java Contracts

### 2.1 `com.picomirror.scrcpy.ScrcpyConfig`
Immutable config passed to `ScrcpyClient`:
- `String host`
- `int port` (default `5555`)
- `int maxSize` (`720 | 1080 | 1280 | 1600`, default `1280`)
- `int maxFps` (`30 | 60 | 90 | 120`, default `60`)
- `int bitRate` (bps, default `8_000_000`)
- `String videoCodec` (`"h264"` | `"h265"`, default `"h264"`)
- `boolean audioEnabled` (default `true`)
- `String audioCodec` (`"opus"` | `"raw"`, default `"opus"`)
- `boolean stayAwake` (default `true`)
- `boolean turnScreenOff` (default `false`)

### 2.2 `com.picomirror.scrcpy.ScrcpyClient`
Lifecycle & callbacks (all callbacks invoked on background threads — UI must marshal to `Handler(Looper.getMainLooper())`):

```java
public interface Listener {
    void onStateChanged(State state, String message); // CONNECTING, AUTHORIZING, CONNECTED, DISCONNECTED, ERROR
    void onVideoMeta(String deviceName, String codec, int width, int height);
    void onVideoPacket(byte[] data, long ptsUs, boolean isConfig, boolean isKeyFrame);
    void onAudioMeta(String codec, int sampleRate, int channels);
    void onAudioPacket(byte[] data, long ptsUs, boolean isConfig);
    void onClipboard(String text);
    void onTelemetry(Telemetry telemetry);
    void onError(String message, boolean fatal);
}

public enum State { IDLE, CONNECTING, AUTHORIZING, CONNECTED, DISCONNECTED, ERROR }

public static final class Telemetry {
    public final int fps;
    public final int bitrateKbps;
    public final int batteryLevel;      // -1 if unknown
    public final boolean charging;
    public final boolean screenPower;
    public final Boolean locked;        // null if unknown
    public final boolean bouncerOpen;
    public final boolean pocketMode;
    public final float patternYPct;     // -1f if unknown, else e.g. 55.6f
    public final float patternSizePct;  // -1f if unknown, else e.g. 80.0f
}
```

Public methods on `ScrcpyClient`:
- `ScrcpyClient(File keyDir, InputStream serverJarStream, int serverJarSize, ScrcpyConfig config, Listener listener)`
- `void start()` (starts background threads; pushes `scrcpy-server.jar` if missing/size mismatch; runs `scrcpy-server 5.1`)
- `void stop()` (idempotent, clean shutdown of streams & TCP socket)
- `void sendTouch(int action, long pointerId, int x, int y, int width, int height, float pressure, int actionButton, int buttons)`
- `void sendScroll(int x, int y, int width, int height, float hScroll, float vScroll, int buttons)`
- `void sendKey(int action, int keycode, int repeat, int metaState)`
- `void sendText(String text)` (pure ASCII <=300B -> `INJECT_TEXT`, Unicode/Chinese/Emoji -> `SET_CLIPBOARD(paste=true)`)
- `void sendClipboard(String text, boolean paste)`
- `void sendAction(String name)` (`"home"`, `"back"`, `"recents"`, `"power"`, `"wake"`, `"sleep"`, `"volume_up"`, `"volume_down"`, `"rotate"`, `"expand_notifications"`, `"collapse_panels"`, `"screen_off"`, `"screen_on"`, `"reset_video"`, `"unlock_bouncer"`)
- `void pushFile(InputStream in, long size, String remoteFileName, FilePushCallback cb)` (pushes to `/sdcard/Download/<safeName>` + sends `SCAN_FILE`!)
- `int getVideoWidth()`, `int getVideoHeight()`, `String getDeviceName()`

### 2.3 `com.picomirror.media.HardwareVideoDecoder`
Zero-copy `MediaCodec` -> `Surface`:
- `HardwareVideoDecoder(Listener listener)` where `Listener { void onFrameRendered(); void onError(String msg); }`
- `void setSurface(Surface surface)` (safe to call before or after `configure`)
- `void configure(String codec, int width, int height)` (`"h264"` -> `video/avc`, `"h265"` -> `video/hevc`; uses `KEY_LOW_LATENCY=1` on API 30+, caches SPS/PPS, reconfigures cleanly on rotation!)
- `void queuePacket(byte[] data, long ptsUs, boolean isConfig, boolean isKeyFrame)`
- `void release()`

### 2.4 `com.picomirror.media.NativeAudioPlayer`
Zero-latency `MediaCodec` (`audio/opus`) + RAW PCM S16LE -> `AudioTrack`:
- `NativeAudioPlayer()`
- `void configure(String codec, int sampleRate, int channels)` (`"opus"` | `"raw"` | `"disabled"`)
- `void queuePacket(byte[] data, long ptsUs, boolean isConfig)`
- `void setMuted(boolean muted)`
- `boolean isMuted()`
- `void release()`

### 2.5 `com.picomirror.input.TouchInputController`
Maps Android `MotionEvent` on `TextureView` to `ScrcpyClient`:
- `TouchInputController(View targetView, ScrcpyClient.InputSink sink, RippleListener rippleListener)`
  (or accepts `ScrcpyClient` directly via `setClient(ScrcpyClient)`)
- `void setVideoSize(int width, int height)`
- `void setAntiJitter(boolean enabled, float deadzonePx)`
- `boolean onTouchEvent(MotionEvent event)`
- `boolean onGenericMotionEvent(MotionEvent event)` (handles mouse wheel `ACTION_SCROLL`!)

### 2.6 `com.picomirror.input.AndroidKeyMapper`
- `static boolean handleKeyEvent(KeyEvent event, ScrcpyClient client)` (maps hardware/Bluetooth keyboard events & `Ctrl+V`/`Ctrl+C`/`Esc` to `ScrcpyClient`)

### 2.7 `com.picomirror.adb.MdnsDiscovery`
- `MdnsDiscovery(Context context, Listener listener)`
- `interface Listener { void onServicesUpdated(List<DiscoveredDevice> devices); }`
- `static final class DiscoveredDevice { public final String name, host, type; public final int port; }`
- `void start()`, `void stop()`, `void refresh()`

---

## 3. Exact `scrcpy-server 5.1` Protocol Notes (Verified on Android 16)

- Server JAR bundled at `app/src/main/assets/scrcpy-server.jar` (copied from `$PREFIX/share/scrcpy/scrcpy-server`, version `5.1`).
- Launch via ADB `shell:`:
  `CLASSPATH=/data/local/tmp/scrcpy-server.jar app_process / com.genymobile.scrcpy.Server 5.1 scid=<8-hex> log_level=info tunnel_forward=true ...`
- Open streams via ADB `localabstract:scrcpy_<8-hex>` (retry opening video stream until 1 dummy byte `0x00` is read, then open audio stream if enabled, then open control stream; read 64B UTF-8 null-padded `deviceName` on video stream!).
- **Video Stream v5.1**: 4B BE `codecId`, then 12B headers:
  - `(hdr[0] & 0x80) != 0`: Session Meta (NO payload) -> `width = BE32(4..7)`, `height = BE32(8..11)`
  - Else: Media Packet -> `bit62 = CONFIG`, `bit61 = KEY_FRAME`, `pts = bits 0..60`, `size = BE32(8..11)` + `size` bytes payload.
- **Audio Stream v5.1**: 4B BE `codecId` (`0x6f707573` opus, `0x00726177` raw, `0` disabled, `1` error), then 12B headers + `size` bytes payload.
- **Unlock Bouncer (`unlock_bouncer`)**:
  - Send `KEYCODE_WAKEUP (224)`, wait `550ms`, poll `locked`/`bouncerOpen`/`pocketMode`.
  - If `pocketMode == true` (`ProximityFalsingCover` visible), inject smooth right-swipe `(24%->84%, y=84%)` over `380ms` to exit Motorola Pocket Mode, wait `500ms`, send `KEYCODE_MENU (82)`.
  - Otherwise send `KEYCODE_MENU (82)`, verify `bouncerOpen`, retry once if still not open, and auto-detect `lockPatternView` bounds (`[108,888][972,1752]` -> `yPct=55.6, sizePct=80.0`).
