# PicoPhone Mirror Native Android App (v2.0.0) — Architecture & Contract

**Package ID:** `com.picomirror.app` (`versionCode=4`, `versionName=2.0.1`)
**Target Platform:** PICO Space Pro (Android 16 / API 36, ARM64), compatible with Android 10+ (API 29+)
**Language:** Pure Java 17 + Android Framework APIs (zero third-party dependencies — builds on-device in ~5–9s via `aapt2` + `javac` + `d8` + `zipalign` + `apksigner`, while following standard Android Studio `app/src/main/` layout).

---

## 1. Module Structure & Pure-Java Isolation

- **`com.picomirror.adb`** (pure Java 17 except `MdnsDiscovery`, `WifiDirectNetwork`, `UsbAdbTransport`):
  - `AdbTransport`: abstract bidirectional stream transport (`Closeable`) for USB-C or custom links.
  - `AdbProtocol`: 24-byte LE ADB framing (`CNXN`, `AUTH`, `OPEN`, `OKAY`, `WRTE`, `CLSE`, `A_STLS` / `STLS_VERSION = 0x01000000`).
  - `AdbKeyPair`: RSA-2048 PEM/DER persistence, 524-byte Android pubkey struct, raw PKCS#1 v1.5 CRT signing, cached pure-Java DER X.509v3 self-signed certificate (`SHA256withRSA`, `CN=PicoPhoneMirror`), and client TLS `SSLContext`.
  - `AdbSpake2`: BoringSSL-compatible SPAKE2 over Ed25519 + HKDF-SHA256 (`"adb pairing_auth aes-128-gcm key"`) + AES-128-GCM for Android 11+ wireless debugging pairing.
  - `AdbPairingClient`: pure-Java `_adb-tls-pairing._tcp` pairing client (`TLSv1.3` + `KeyingMaterialExporter` `"adb-label\0"` + SPAKE2 + encrypted 8192-byte `PeerInfo`).
  - `AdbConnection` / `AdbStream`: multiplexed TCP or `AdbTransport` ADB client with automatic `A_STLS` → `TLSv1.3` upgrade (`_adb-tls-connect._tcp`), Wi-Fi direct bypass fallback, transient EOF retry, `execShell`, and `enableTcpip(port, timeoutMs)`.
  - `AdbSyncClient`: ADB `sync:` client supporting `STAT`, `SEND`, `pushIfNeeded`, `LIST` (`RemoteFile`, skips `.`/`..`, dirs-first + `mtime` desc), and `RECV`.
  - Android-only: `MdnsDiscovery` (`NsdManager`), `WifiDirectNetwork` (VPN-bypass `SocketFactory`), `UsbAdbTransport` (Android USB Host `0xFF/0x42/0x01` bulk framing).
- **`com.picomirror.scrcpy`** (100% pure Java 17 — zero `android.*` / `org.json.*` imports):
  - `ScrcpyConfig`: immutable session config (display, virtual display `new_display`/`vd_destroy_content`, wireless camera `video_source=camera`/`camera_facing`/`camera_size`, audio source `output`/`mic`/`playback`, auto-`launchApp`).
  - `ScrcpyProtocol`: byte-exact `scrcpy 5.1` wire codecs (touch/scroll/key/text/clipboard/power/rotate/resize/start-app/scan-file, plus UHID `CREATE`/`INPUT`/`DESTROY` and camera `TORCH`/`ZOOM_IN`/`ZOOM_OUT`).
  - `DeviceStateParser`: Android 10–16 lock/bouncer/pocket/battery/pattern-bounds parser.
  - `NotificationParser`: Android 10–16 `dumpsys notification --noredact` parser + keyword-gated low-false-positive Chinese/English OTP code extractor.
  - `RemoteAppInfo`: `pm list packages -3` / `-f` parser with Chinese/global friendly app catalog and segment formatter.
  - `ScrcpyClient`: session engine supporting TCP / `AdbTransport`, video/audio/control streams, UHID/camera/app control, remote file list/pull/push, screencap PNG, UI hierarchy XML dump, notification polling, and `enableTcpip5555()`.
  - `NotificationSyncClient`: lightweight no-video TCP ADB companion poller (4s interval, `(key|text)` dedupe) emitting new notifications and OTP alerts.
  - `LocalAgentBridgeServer`: zero-dependency HTTP/1.1 + MCP JSON-RPC 2.0 server strictly bound to `127.0.0.1` with Bearer / `?token=` authentication.
- **`com.picomirror.media`**:
  - `HardwareVideoDecoder`: zero-copy `MediaCodec` (`video/avc`, `video/hevc`, `KEY_LOW_LATENCY=1`) → `Surface` with SPS/PPS caching & clean rotation reconfigure.
  - `NativeAudioPlayer`: `MediaCodec` (`audio/opus`) + RAW PCM S16LE → low-latency `AudioTrack`.
  - `StreamMp4Recorder`: zero-reencode `MediaMuxer` MP4 recorder for H.264/H.265 Annex-B video (+ best-effort Opus audio) with pre-record config caching, IDR-aligned start, and `FileDescriptor` Scoped Storage support.
- **`com.picomirror.input`**:
  - `TouchInputController`: `MotionEvent` → scrcpy touch/scroll with VR ray anti-jitter deadzone and `Ctrl/Alt` virtual pinch-zoom.
  - `AndroidKeyMapper`: hardware/Bluetooth keyboard mapping (`Ctrl+C`/`Ctrl+V`/`Esc`).
  - `UhidKeyboardBridge`: standard 63-byte USB HID Boot Keyboard descriptor (`UHID_KEYBOARD_ID=1`) sending 8-byte HID input reports over scrcpy UHID.
  - `GamepadInputController`: PICO controller / Bluetooth gamepad thumbstick scrolling (`0.24f` deadzone, 45ms throttle) and button/DPAD navigation.
- **`com.picomirror.storage`**:
  - `MirrorSettings`: global & per-device preferences (video/audio/audioSource, anti-jitter, UHID keyboard, auto-reconnect, background privacy pause, notification sync, adaptive quality hint, local AI bridge toggle & port).
  - `DeviceProfile`: saved phone endpoint, optional `customSettings` override, and per-device lock-pattern calibration (`patternYPct`, `patternSizePct`).
  - `DeviceStore`: `SharedPreferences` JSON store (`loadEffectiveSettings`, per-device overrides, `getOrCreateAgentToken()`, `loadPinnedApps()`/`savePinnedApps()`).
- **`com.picomirror.ui`**:
  - `MainActivity` & `LandscapeMirrorActivity`: multi-window (`launchMode="standard"`) PICO spatial windows (`460×880dp` portrait + `1120×680dp` `userLandscape` wide monitor) wiring USB-C, wireless pairing, crisp virtual displays (`1600x960/320` landscape & `900x1800/360` portrait), wireless camera, MP4 recording, voice input, UHID/gamepad, notification/OTP sync, auto-reconnect, privacy pause, and local AI bridge.
  - `PhoneBezelLayout`, `PatternGuideView`, `ImeBarController` (with voice mic button), `SettingsDialog` (global + per-device override), `PairingDialog`, `AppLauncherDialog`, `RemoteFileBrowserDialog`, `AgentBridgeDialog`.

---

## 2. Core Inter-Module Java Contracts

### 2.1 `com.picomirror.scrcpy.ScrcpyConfig`
Immutable config built via `ScrcpyConfig.builder(host)`:
- Core: `host`, `port` (`5555`), `maxSize` (`1280`), `maxFps` (`60`), `bitRate` (`8_000_000`), `videoCodec` (`"h264"` | `"h265"`), `audioEnabled` (`true`), `audioCodec` (`"opus"` | `"raw"`), `stayAwake` (`true`), `turnScreenOff` (`false`).
- v2.0.0 extensions:
  - `videoSource`: `"display"` (default) | `"camera"`
  - `cameraFacing`: `"back"` (default) | `"front"`
  - `cameraSize`: `""` (default) or e.g. `"1280x720"`
  - `audioSource`: `"output"` (default) | `"mic"` | `"playback"`
  - `newDisplay`: `""` (default) or e.g. `"1280x720/240"`
  - `vdDestroyContent`: `true` (default)
  - `launchApp`: `""` (default) or package name launched via `TYPE_START_APP` once `CONNECTED`

### 2.2 `com.picomirror.scrcpy.ScrcpyClient`
All `Listener` callbacks fire on background threads; UI must marshal to `Handler(Looper.getMainLooper())`.

- Lifecycle & routing: `setNetworkRoute(primary, fallback, vpnActiveHint)`, `setCustomTransport(AdbTransport)`, `start()`, `stop()`, `buildServerCommand(scid)`.
- Real-time control (thread-safe, queued):
  - `sendTouch(...)`, `sendScroll(...)`, `sendKey(...)`, `sendText(...)`, `sendClipboard(text, paste)`, `sendAction(name)`
  - `startApp(packageName)`
  - `sendUhidCreate(id, vendorId, productId, name, reportDesc)`, `sendUhidInput(id, data)`, `sendUhidDestroy(id)`
  - `setCameraTorch(on)`, `cameraZoomIn()`, `cameraZoomOut()`
  - `pushFile(in, size, remoteFileName, cb)` (uploads to `/sdcard/Download/<safeName>` + `SCAN_FILE`)
- Blocking ADB utilities (call from background threads):
  - `listInstalledApps()`, `listRemoteFiles(remoteDir)`, `pullRemoteFile(remotePath, out, cb)`
  - `pollNotifications()`, `captureScreencapPng()`, `dumpUiHierarchyXml()`, `execShellCommand(cmd, timeoutMs)`, `enableTcpip5555()`

### 2.3 `com.picomirror.scrcpy.LocalAgentBridgeServer`
Bound strictly to `127.0.0.1:<port>` (default `18765`, token from `DeviceStore.getOrCreateAgentToken()`):
- Authentication: `Authorization: Bearer <token>` or `?token=<token>` required on all endpoints except `GET /health`.
- REST endpoints:
  - `GET /health` → `{"ok":true,"connected":<bool>,"version":"2.0.0"}`
  - `GET /screen.png`, `GET /ui-tree`, `GET /notifications`
  - `POST /tap`, `POST /swipe`, `POST /text`, `POST /key`, `POST /app`
- MCP JSON-RPC 2.0 (`POST /mcp`, protocol `2024-11-05`):
  - Methods: `initialize`, `ping`, `tools/list`, `tools/call`
  - Tools: `phone_info`, `phone_screenshot`, `phone_ui_tree`, `phone_tap`, `phone_swipe`, `phone_text`, `phone_action`, `phone_start_app`, `phone_notifications`

---

## 3. Protocol Notes (`scrcpy-server 5.1` & ADB TLS)

- **Bundled server**: `app/src/main/assets/scrcpy-server.jar` (`scrcpy-server 5.1`, stored uncompressed via `aapt2 -0 .jar`).
- **Command generation (`buildServerCommand`)**:
  - Camera mode (`video_source=camera`): emits `video_source=camera camera_facing=<back|front>` + optional `camera_size=...`, and omits `stay_awake`, `turn_screen_off`, `new_display`, and `vd_destroy_content`.
  - Virtual display mode: emits `new_display=<w>x<h>/<dpi> vd_destroy_content=<true|false>`.
  - Audio source: emits `audio_source=mic` or `audio_source=playback` when enabled and non-default.
- **Video Stream v5.1**: 4B BE `codecId`, then 12B headers (`(hdr[0] & 0x80) != 0` → 12B Session Meta; else Media Packet with `CONFIG` bit 62, `KEY_FRAME` bit 61, 61-bit PTS, 4B BE payload size).
- **Audio Stream v5.1**: 4B BE `codecId` (`opus`, `raw`, `0` disabled, `1` error) + 12B packet headers.
- **ADB Wireless Debugging (Android 11+)**:
  - Pairing (`_adb-tls-pairing._tcp`): TCP → `TLSv1.3` (client X.509v3 cert) → `ExportKeyingMaterial("adb-label\0", 64B)` (API 33+ `SSLSockets.exportKeyingMaterial`) → BoringSSL-compatible SPAKE2-Ed25519 → AES-128-GCM 8192B `PeerInfo` exchange.
  - Connect (`_adb-tls-connect._tcp`): transparent `A_STLS` reply + `TLSv1.3` socket upgrade inside `AdbConnection`.
- **Unlock Bouncer (`unlock_bouncer`)**: wakes device (`KEYCODE_WAKEUP`), detects pocket mode (`ProximityFalsingCover`) and swipes right `(24%→84%, y=84%)` if active, sends `KEYCODE_MENU`, and auto-calibrates `lockPatternView` bounds (`yPct`, `sizePct`) persisted per device.
