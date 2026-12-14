# PicoPhone Mirror（原生 Android APK 版）

> 专为 **PICO Space Pro（Android 16 / ARM64）** 打造的独立原生 Android 应用 (`com.picomirror.app`)：**零 Node 服务、零浏览器、零外部 `adb` 命令行**，内置纯 Java ADB TCP 协议栈 + `scrcpy-server 5.1` + 硬件零拷贝 `MediaCodec` 解码，即点即连 Android 手机。

---

## 核心优势

- **真正独立运行**：纯 Java 17 + 原生 Android Framework API，无第三方依赖、无后端进程，安装一个 APK 即可在 PICO Space Pro 2D 悬浮空间窗中随时操控手机。
- **硬件零拷贝超低延迟**：
  - 视频：`MediaCodec` (`video/avc` / `video/hevc`, `KEY_LOW_LATENCY=1`) 直接渲染至圆角 `TextureView` `Surface`。
  - 音频：`MediaCodec` (`audio/opus` 48kHz 立体声) 与 RAW PCM S16LE 直通 `AudioTrack` (`PERFORMANCE_MODE_LOW_LATENCY`)。
- **内置纯 Java ADB 协议栈**：自带 RSA-2048 密钥生成与签名认证、ADB 多路复用 TCP 通道、`sync:` 自动增量推送 `assets/scrcpy-server.jar`、以及 Android 原生 `NsdManager` 局域网 mDNS 发现。
- **专为 Android 16 / Motorola 锁屏优化**：
  - 自动轮询设备锁屏状态、锁屏手势页（`bouncerOpen`）与口袋防误触模式（`ProximityFalsingCover`）。
  - 一键 **「唤出九宫格」** 自动唤醒、自动滑出防误触遮罩并定位 `lockPatternView` 坐标，叠加半透明 **3×3 九宫格引导层**（严格透传真实触控，实时显示青色临时轨迹并在抬手瞬间清除，绝不记录密码）。
  - 默认开启 `stay_awake=true`（充电时保持不锁屏），支持镜像中一键熄屏/亮屏。
- **PICO 空间体验**：
  - 暗钛毛玻璃圆角手机边框，横竖屏自适应过渡。
  - **VR 射线防抖动稳定器**（可调死区，默认 `6dp`）、多点触控、`Ctrl/Alt + 拖拽` 虚拟双指缩放、滚轮平滑滚动。
  - 悬浮原生中文 IME 输入条、双向系统剪贴板同步、`MediaStore` 截屏保存至 `DCIM/PicoPhoneMirror/`、系统文件选择器直传 `/sdcard/Download/`。
- **设备端 4 秒极速增量编译**：无需下载 Gradle / AGP 依赖，直接在 PICO 终端用 `aapt2 + javac + d8 + zipalign + apksigner` 约 4 秒出签名包，同时保持标准 `app/src/main/` 目录结构，兼容 Android Studio。

---

## 1. 在 PICO Space Pro 上极速构建（约 4 秒）

首次构建前请先复制本地环境变量模板并设置签名口令（`.env.local` 已被 `.gitignore` 忽略，不会提交到仓库）：

```sh
cp .env.example .env.local
# 按需编辑 .env.local 中的 KEY_PASS / KEY_DNAME / PICO_LIVE_HOST
./scripts/build-apk.sh
```

脚本会自动完成：
1. `aapt2 compile` 编译 `app/src/main/res/` 资源。
2. `aapt2 link` 链接 `AndroidManifest.xml` 与未压缩的 `assets/scrcpy-server.jar`（`-0 .jar`），生成 `R.java`。
3. `javac -source 17 -target 17` 编译全部 Java 17 源码。
4. `d8 --min-api 29` 转换为 Dalvik 字节码 `classes.dex`。
5. 打包 `classes.dex` -> `zipalign -p 4` 4 字节对齐。
6. 自动生成并复用持久化签名密钥 `./keystore/picomirror.jks`（后续覆盖安装不会丢失已保存手机与 ADB RSA 密钥！）。
7. `apksigner sign` + `apksigner verify --verbose` 验签，输出到：
   - `./dist/PicoPhoneMirror.apk`
   - `/storage/emulated/0/Download/PicoPhoneMirror.apk`

常用选项：

```sh
# 清理 build/ 后全量重建
./scripts/build-apk.sh --clean

# 仅输出到 dist/，不复制到 Download 目录
./scripts/build-apk.sh --no-copy
```

---

## 2. 安装到 PICO Space Pro

```sh
./scripts/install-apk.sh
```

- 如果已开启 **Shizuku (`rish`)**：自动执行 `pm install -r /storage/emulated/0/Download/PicoPhoneMirror.apk` 静默覆盖安装（追加 `--launch` 可安装后直接启动，追加 `--build` 可一键构建并安装）。
- 如果未开启 Shizuku：打开 PICO 的 **「文件管理」→「下载 (Download)」→ 点击 `PicoPhoneMirror.apk`** 即可一键安装。

---

## 3. 首次连接 Android 手机指南

1. **确保手机已开启 TCP 无线 ADB**：
   - 方式 A（推荐，稳定固定端口）：手机 USB 连接任意电脑或 PICO 后执行一次 `adb tcpip 5555`，即可通过 `<手机IP>:5555` 无线直连（支持局域网 IP 及 Tailscale / WireGuard 虚拟局域网 IP，如 `100.x.x.x:5555`）。
   - 方式 B（Android 11+ 无线调试）：在手机 **开发者选项 → 无线调试** 中查看当前 `IP:端口`（或由首页 `NsdManager` 自动发现）。
2. **首次 RSA 授权**：
   - 打开「PicoPhone 镜像」，在首页点击已保存设备或输入 `IP:端口` 点击 **「连接」**。
   - 首次连接时应用会自动使用本机生成的 RSA-2048 密钥请求认证，手机屏幕会弹出 **「允许 USB 调试吗？」**，勾选 **「一律允许使用这台计算机进行调试」** 并点击允许即可。
   - 此后无需再弹窗，一键 **「立即镜像」** 秒连！

---

## 4. 运行自动化测试（纯 JVM 单元测试 + 真机联调）

`adb/`（除 `MdnsDiscovery.java`）与 `scrcpy/` 全部为 **100% 纯 Java 实现**（零 `android.*` 依赖），可直接用 OpenJDK 21 运行单元测试和真机集成测试：

```sh
# 运行全部纯 JVM 单元测试（AdbKeyPair RSA 结构体/签名、AdbProtocol 帧编解码、ScrcpyProtocol 5.1 全量协议、DeviceStateParser）
./scripts/run-tests.sh

# 运行纯 JVM 单元测试 + Android 真机端到端联调（读取 .env.local 中的 PICO_LIVE_HOST，无需外部 adb 二进制！）
./scripts/run-tests.sh --live

# 指定自定义真机地址与密钥目录
./scripts/run-tests.sh --live --host 192.168.1.100 --port 5555 --key-dir ~/.android
```

---

## 5. Android Studio 兼容性与长期迭代架构

项目严格遵循标准 Android 工程结构，既可在 PICO 本地 4 秒构建，也可随时导入 Android Studio（创建标准 `settings.gradle` / `app/build.gradle` 指向 `app/src/main` 即可，无需改动任何业务代码）：

```text
pico-phone-mirror-android/
├── app/src/main/
│   ├── AndroidManifest.xml
│   ├── assets/
│   │   └── scrcpy-server.jar             # 内置 scrcpy-server 5.1
│   ├── res/                              # 暗钛主题、自适应矢量图标、磨砂卡片资源、中文文案
│   └── java/com/picomirror/
│       ├── adb/                          # 纯 Java ADB TCP/RSA/Sync 协议栈 + NsdManager 发现
│       │   ├── AdbKeyPair.java
│       │   ├── AdbProtocol.java
│       │   ├── AdbStream.java
│       │   ├── AdbConnection.java
│       │   ├── AdbSyncClient.java
│       │   └── MdnsDiscovery.java
│       ├── scrcpy/                       # 纯 Java scrcpy 5.1 协议与会话控制引擎
│       │   ├── ScrcpyConfig.java
│       │   ├── ScrcpyProtocol.java
│       │   ├── DeviceStateParser.java
│       │   └── ScrcpyClient.java
│       ├── media/                        # 原生硬件视频解码与低延迟音频播放
│       │   ├── HardwareVideoDecoder.java
│       │   └── NativeAudioPlayer.java
│       ├── input/                        # 触控/VR防抖/滚轮/双指缩放与蓝牙键盘映射
│       │   ├── TouchInputController.java
│       │   └── AndroidKeyMapper.java
│       ├── storage/                      # SharedPreferences JSON 设备与设置持久化
│       │   ├── DeviceProfile.java
│       │   ├── MirrorSettings.java
│       │   └── DeviceStore.java
│       └── ui/                           # 空间悬浮窗原生 UI
│           ├── MainActivity.java
│           ├── PhoneBezelLayout.java
│           ├── PatternGuideView.java
│           ├── SettingsDialog.java
│           └── ImeBarController.java
├── scripts/
│   ├── build-apk.sh                      # 端侧 4 秒打包、对齐、签名、验签脚本
│   ├── install-apk.sh                    # Shizuku 静默安装 / 一键安装引导脚本
│   └── run-tests.sh                      # 纯 JVM 单元测试 + 真机联调测试运行脚本
├── tests/
│   ├── UnitTests.java                    # AdbKeyPair / AdbProtocol / ScrcpyProtocol / DeviceStateParser 单元测试
│   └── LiveMotorolaTest.java             # 纯 Java 连接真机拉流 (H.264 + Opus + 锁屏遥测) 端到端测试
├── docs/ARCHITECTURE.md                  # 模块接口与协议契约文档
└── dist/PicoPhoneMirror.apk              # 签名发布 APK
```

### 长期迭代建议

- **保留 `./keystore/picomirror.jks`**：只要签名密钥不变，每次迭代运行 `./scripts/build-apk.sh && ./scripts/install-apk.sh` 即可无缝覆盖更新，已配对手机列表和 ADB RSA 授权完全保留。
- **修改协议/后端逻辑时**：优先跑 `./scripts/run-tests.sh`（< 2 秒）验证字节级正确性，再用 `./scripts/run-tests.sh --live` 实测真机，最后打包 APK 安装验证 UI。
- **切忌使用 `--release` 编译**：Android 平台 API 通过 `-cp "$ANDROID_JAR"` 提供，请保持 `-source 17 -target 17` 参数。
