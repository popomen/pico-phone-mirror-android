# PicoPhone Mirror v2.0.0（原生 Android APK 版）

> 专为 **PICO Space Pro（Android 16 / ARM64）** 打造的独立原生 Android 空间手机镜像应用 (`com.picomirror.app`)：**零 Node 服务、零浏览器、零外部 `adb` 命令行**，内置纯 Java ADB（TCP / TLSv1.3 无线配对 / USB-C 有线直连 / Sync）+ `scrcpy-server 5.1` + 硬件零拷贝 `MediaCodec` 解码，即点即连 Android 手机。

---

## v2.0.0 核心特性

- **全通道直连，免电脑零依赖**：
  - **无线配对（Android 11+）**：内置纯 Java `TLSv1.3` + BoringSSL 兼容 `SPAKE2-Ed25519` 无线调试配对（`_adb-tls-pairing._tcp`）与 `A_STLS` TLS 自动升级（`_adb-tls-connect._tcp`），支持 mDNS 自动发现与配对后一键切换固定端口 `5555`。
  - **USB-C 有线直连**：内置 Android USB Host ADB 传输（`0xFF/0x42/0x01`），插线即在首页弹出卡片，支持零延迟有线镜像与一键开启无线 `tcpip:5555`。
  - **多路复用与稳定重连**：Wi-Fi 直连绕过 VPN、断线 3 阶退避自动重连、单设备独立画质/九宫格配置覆盖、后台隐私暂停（自动息屏并暂停拉流，返回前台恢复）。
- **多窗口空间效率与全能投屏**：
  - **独立虚拟副屏（`new_display`）与手机 App 启动器**：搜索/置顶手机应用，支持「当前屏打开」或「副屏新窗」以独立空间悬浮窗运行横/竖屏虚拟桌面。
  - **无线摄像头模式**：将手机前/后置摄像头作为无线视频源投射到 PICO 空间，支持手电筒、变焦（`+`/`−`）与麦克风音频源。
  - **零重编码 MP4 录屏**：直接封装 H.264/H.265 码流（含 Opus 音轨，不支持时自动降级纯视频）写入 `Movies/PicoPhoneMirror/`，几乎零额外 CPU 负载。
  - **双向文件与相册浏览**：内置手机相册 / 截图 / 下载三标签浏览器，一键拉取图片/视频/文件到 PICO `MediaStore`，也支持从 PICO 上传文件至手机 `/sdcard/Download/` 并触发媒体扫描。
- **空间交互与锁屏优化**：
  - 硬件零拷贝 `MediaCodec` (`video/avc` / `video/hevc`, `KEY_LOW_LATENCY=1`) + 低延迟 `Opus` / `PCM` 音频（支持 `output` / `mic` / `playback` 音频源）。
  - **UHID 物理键盘直通**（标准 USB HID Boot Keyboard）、**PICO 手柄 / 蓝牙手柄摇杆滚动与按键导航**、**语音输入**（`RecognizerIntent`）、VR 射线防抖动、虚拟双指缩放、双向剪贴板同步。
  - **通知与验证码自动同步**：镜像中或首页无视频「轻监听」模式下自动解析手机通知与中英文验证码（智能过滤年份/卡号尾号/客服电话等误报），自动复制验证码并弹出提示。
  - **Android 16 锁屏与九宫格引导**：一键「唤出九宫格」自动唤醒、退出防误触遮罩、定位并按设备保存 3×3 九宫格坐标（实时青色轨迹，抬手即清，绝不记录密码）。
- **本地 AI Agent / MCP 操控桥（仅限 `127.0.0.1`）**：
  - 可选开启本地 HTTP/1.1 REST + MCP JSON-RPC 2.0 服务（默认 `http://127.0.0.1:18765`，强校验本地随机 Bearer Token），向本机 AI Agent 提供截屏、UI 树、点击、滑动、输入、启动应用与通知查询能力。

---

## 1. 在 PICO Space Pro 上极速构建（约 5–9 秒）

首次构建前请先复制本地环境变量模板并设置签名口令（`.env.local` 已被 `.gitignore` 忽略，不会提交到仓库）：

```sh
cp .env.example .env.local
# 按需编辑 .env.local 中的 KEY_PASS / KEY_DNAME / PICO_LIVE_HOST
./scripts/build-apk.sh
```

脚本自动完成 `aapt2 compile/link`（`-0 .jar` 不压缩 `assets/scrcpy-server.jar`）→ `javac -source 17 -target 17` → `d8 --min-api 29` → `zipalign -p 4` → `./keystore/picomirror.jks` 签名与 `apksigner verify`，输出到 `./dist/PicoPhoneMirror.apk` 并同步到 `/storage/emulated/0/Download/PicoPhoneMirror.apk`。

```sh
# 清理 build/ 后全量重建
./scripts/build-apk.sh --clean

# 仅输出到 dist/，不复制到 Download 目录
./scripts/build-apk.sh --no-copy
```

---

## 2. 安装到 PICO Space Pro

```sh
./scripts/install-apk.sh --launch
```

- **已开启 Shizuku (`rish`)**：经 `/data/local/tmp` 中转静默覆盖安装并自动启动（兼容 Android 16 FUSE SELinux）。
- **未开启 Shizuku**：在 PICO「文件管理 → 下载 (Download)」点击 `PicoPhoneMirror.apk` 手动安装。

---

## 3. 首次连接 Android 手机

1. **方式 A — 无线调试配对（无需电脑，Android 11+）**：
   - 在手机 **开发者选项 → 无线调试 → 使用配对码配对设备** 查看 `IP:配对端口` 和 6 位配对码。
   - 在本应用首页点击 **「无线配对」**（或直接点击局域网发现的配对条目）输入配对码完成配对，可勾选配对后自动切至固定端口 `5555`。
2. **方式 B — USB-C 有线直连**：
   - 使用 USB-C 数据线将手机直连 PICO，首页自动显示 USB 设备卡片，可直接 **「USB 零延迟镜像」** 或点击 **「一键开无线 5555」** 后拔线无线使用。
3. **方式 C — 固定 TCP 端口 (`5555`)**：
   - 输入 `<手机IP>:5555`（支持局域网 IP 及 Tailscale / WireGuard 如 `100.64.0.0/10` 网段）点击连接并在手机屏幕允许调试即可。

---

## 4. 运行自动化测试（纯 JVM 单元测试 + 真机联调）

`adb/`（除 `MdnsDiscovery.java`、`WifiDirectNetwork.java`、`UsbAdbTransport.java`）与 `scrcpy/` 全部保持 **100% 纯 Java 17 隔离**（零 `android.*` / `org.json.*` 依赖），可直接在 OpenJDK 上运行完整单元测试（含 TLSv1.3 `A_STLS`、SPAKE2-Ed25519、配对回环、Sync `LIST`/`RECV`、协议编解码、OTP 解析与 `127.0.0.1` HTTP/MCP 桥接测试）：

```sh
# 运行全部纯 JVM 单元测试（无需 Android SDK）
./scripts/run-tests.sh

# 运行纯 JVM 单元测试 + Android 真机端到端联调（从 .env.local 读取 PICO_LIVE_HOST）
./scripts/run-tests.sh --live

# 指定自定义真机地址与密钥目录
./scripts/run-tests.sh --live --host 192.168.1.100 --port 5555 --key-dir ~/.android
```

---

## 5. 目录结构（兼容 Android Studio）

```text
pico-phone-mirror-android/
├── app/src/main/
│   ├── AndroidManifest.xml               # v2.0.1 (versionCode=4), PICO spatial portrait + landscape multi-window
│   ├── assets/scrcpy-server.jar          # 内置 scrcpy-server 5.1
│   ├── res/                              # 暗钛毛玻璃主题、24dp 矢量图标、中文文案
│   └── java/com/picomirror/
│       ├── adb/                          # 纯 Java ADB TCP/TLS/SPAKE2/Pairing/Sync + mDNS/Wi-Fi/USB-C
│       │   ├── AdbTransport.java
│       │   ├── AdbKeyPair.java
│       │   ├── AdbProtocol.java
│       │   ├── AdbSpake2.java
│       │   ├── AdbPairingClient.java
│       │   ├── AdbStream.java
│       │   ├── AdbConnection.java
│       │   ├── AdbSyncClient.java
│       │   ├── MdnsDiscovery.java
│       │   ├── WifiDirectNetwork.java
│       │   └── UsbAdbTransport.java
│       ├── scrcpy/                       # 纯 Java scrcpy 5.1 引擎、通知/OTP、应用列表与本地 AI/MCP 桥
│       │   ├── ScrcpyConfig.java
│       │   ├── ScrcpyProtocol.java
│       │   ├── DeviceStateParser.java
│       │   ├── NotificationParser.java
│       │   ├── RemoteAppInfo.java
│       │   ├── ScrcpyClient.java
│       │   ├── NotificationSyncClient.java
│       │   └── LocalAgentBridgeServer.java
│       ├── media/                        # 硬件视频解码、低延迟音频与零重编码 MP4 录屏
│       │   ├── HardwareVideoDecoder.java
│       │   ├── NativeAudioPlayer.java
│       │   └── StreamMp4Recorder.java
│       ├── input/                        # 触控/防抖、按键映射、UHID 键盘与游戏手柄控制
│       │   ├── TouchInputController.java
│       │   ├── AndroidKeyMapper.java
│       │   ├── UhidKeyboardBridge.java
│       │   └── GamepadInputController.java
│       ├── storage/                      # SharedPreferences JSON 全局/单设备配置与持久化
│       │   ├── DeviceProfile.java
│       │   ├── MirrorSettings.java
│       │   └── DeviceStore.java
│       └── ui/                           # 空间悬浮窗原生 UI 与功能弹窗
│           ├── MainActivity.java
│           ├── LandscapeMirrorActivity.java
│           ├── PhoneBezelLayout.java
│           ├── PatternGuideView.java
│           ├── ImeBarController.java
│           ├── SettingsDialog.java
│           ├── PairingDialog.java
│           ├── AppLauncherDialog.java
│           ├── RemoteFileBrowserDialog.java
│           └── AgentBridgeDialog.java
├── scripts/
│   ├── build-apk.sh                      # 端侧构建、对齐、签名、验签脚本
│   ├── install-apk.sh                    # Shizuku 静默安装 / 手动安装引导脚本
│   └── run-tests.sh                      # 纯 JVM 单元测试 + 真机联调脚本
├── tests/
│   ├── UnitTests.java                    # 纯 JVM 单元测试套件（22 项核心与回环测试）
│   └── LiveMotorolaTest.java             # 真机端到端拉流集成测试
└── docs/ARCHITECTURE.md                  # 模块接口与协议契约文档
```

> **提示**：请保留本地 `./keystore/picomirror.jks`（已 gitignore），覆盖安装不会丢失已保存手机与 ADB RSA 授权；编译时保持 `-source 17 -target 17`（勿用 `--release`）。
