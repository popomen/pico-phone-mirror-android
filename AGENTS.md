# AGENTS.md — PicoPhone Mirror (Native Android)

本文件为在本仓库协作的 AI Agent 与开发者提供统一的工程上下文、构建测试规范与 Git 自动提交流程。

---

## 1. 项目概览

- **包名**：`com.picomirror.app`
- **定位**：专为 **PICO Space Pro（Android 16 / API 36 / ARM64）** 打造的独立原生 Android 手机镜像应用（兼容 Android 10+ / API 29+）。
- **技术栈**：纯 Java 17 + 原生 Android Framework API，内置纯 Java ADB TCP/RSA/Sync 协议栈 + `scrcpy-server 5.1` + 硬件零拷贝 `MediaCodec` 解码，零第三方依赖、零外部 `adb` 二进制。
- **关键目录**：
  - `app/src/main/java/com/picomirror/adb/`：纯 Java ADB 协议栈（`AdbKeyPair`、`AdbProtocol`、`AdbStream`、`AdbConnection`、`AdbSyncClient`）及 Android 网络组件（`MdnsDiscovery`、`WifiDirectNetwork`）。
  - `app/src/main/java/com/picomirror/scrcpy/`：纯 Java `scrcpy-server 5.1` 会话引擎与设备状态解析（`ScrcpyConfig`、`ScrcpyProtocol`、`DeviceStateParser`、`ScrcpyClient`）。
  - `app/src/main/java/com/picomirror/media/`：原生视频硬解与低延迟音频播放（`HardwareVideoDecoder`、`NativeAudioPlayer`）。
  - `app/src/main/java/com/picomirror/input/`：触控/VR 防抖/滚轮/缩放与键盘映射（`TouchInputController`、`AndroidKeyMapper`）。
  - `app/src/main/java/com/picomirror/storage/`：`SharedPreferences` JSON 设备与偏好持久化（`DeviceProfile`、`MirrorSettings`、`DeviceStore`）。
  - `app/src/main/java/com/picomirror/ui/`：空间悬浮窗原生 UI（`MainActivity`、`PhoneBezelLayout`、`PatternGuideView`、`SettingsDialog`、`ImeBarController`）。
  - `app/src/main/assets/scrcpy-server.jar`：内置 `scrcpy-server 5.1`。
  - `scripts/`：端侧构建、安装与测试脚本（`build-apk.sh`、`install-apk.sh`、`run-tests.sh`）。
  - `tests/`：纯 JVM 单元测试（`UnitTests.java`）与真机端到端集成测试（`LiveMotorolaTest.java`）。
  - `docs/ARCHITECTURE.md`：模块接口与 `scrcpy 5.1` 协议契约文档。
  - `deprecated/`：早期 Node.js + WebCodecs 原型归档，**仅作历史参考，不参与当前构建与功能迭代**。

---

## 2. 环境、构建、测试与安装

在 Android / AGY 终端环境中执行命令前，确保环境变量就绪：

```sh
export PATH="/data/user/0/com.agy/files/usr/bin:$PATH"
export HOME="/data/user/0/com.agy/files"
export GIT_CONFIG_NOSYSTEM=1
```

### 常用命令

```sh
# 1. 运行纯 JVM 单元测试（修改 adb/ 或 scrcpy/ 后必跑，无需 Android SDK）
./scripts/run-tests.sh

# 2. 运行纯 JVM 单元测试 + 真机联调（从本地 .env.local 读取 PICO_LIVE_HOST）
./scripts/run-tests.sh --live

# 3. 端侧极速构建、对齐、签名、验签 APK（约 4 秒，输出到 dist/PicoPhoneMirror.apk）
./scripts/build-apk.sh

# 4. 清理后全量重建
./scripts/build-apk.sh --clean

# 5. 通过 Shizuku (rish) 静默安装并启动（脚本已自动经 /data/local/tmp 中转以兼容 Android 16 FUSE SELinux）
./scripts/install-apk.sh --launch
```

### 开发约束

- **编译参数**：`javac` 必须保持 `-source 17 -target 17`（不要使用 `--release`，因为 Android Framework API 由 `-cp "$ANDROID_JAR"` 提供）。
- **纯 Java 隔离**：`adb/`（除 `MdnsDiscovery.java`、`WifiDirectNetwork.java`、`UsbAdbTransport.java`）与 `scrcpy/` 禁止引入 `android.*` 依赖，以保证 `./scripts/run-tests.sh` 可在纯 OpenJDK 下运行。
- **Shizuku (`rish`) 非交互调用**：在脚本或非交互终端调用 `rish -c "..."` 时务必附带 `</dev/null`，否则 `ShizukuShellLoader` 会阻塞等待标准输入关闭直到超时。
- **线程安全**：`ScrcpyClient.Listener` 所有回调均在后台线程触发，UI 更新必须切回主线程（`Handler(Looper.getMainLooper())`）。
- **版本更新**：对外功能更新或重要修复按需同步更新 `app/src/main/AndroidManifest.xml` 中的 `android:versionCode` 和 `android:versionName`。
- **签名一致**：本地保留 `./keystore/picomirror.jks`（已 gitignore），覆盖安装不丢失已配对设备与 ADB RSA 授权；绝不将其提交到 Git。

---

## 3. 强制 Git 自动提交流程（Bug 修复 & 功能开发）

> **核心规则**：每次完成 **Bug 修复（`fix`）** 或 **新功能开发（`feat`）** 并通过相应验证后，Agent **必须自动完成脱敏检查、提交（`git commit`）并推送到 `origin/main`（`git push origin main`）**，无需等待用户再次提醒。

### 3.1 验证前置条件

在提交前，根据改动范围执行最小必要验证：
- 修改 `adb/`、`scrcpy/` 或 `tests/`：必须运行 `./scripts/run-tests.sh` 并全部通过。
- 修改 `app/src/main/` 下任意 Java/资源/Manifest 或 `scripts/build-apk.sh`：必须运行 `./scripts/build-apk.sh` 确认编译、DEX、签名与验签无错误（若本地无 `.env.local` 的 `KEY_PASS`，先告知用户或仅验证可运行项）。
- 仅修改文档/配置：核对内容准确性与 `.gitignore` 生效情况即可。

### 3.2 个人信息与敏感信息剔除（红线）

**严禁将任何个人信息或敏感信息写入 Git 跟踪文件、代码注释、测试夹具、文档或 Commit Message 中**，包括但不限于：

1. **网络与设备隐私**：
   - 真实局域网 / 校园网 / 公司内网 / Tailscale / 公网 IP 与端口（示例与测试统一使用占位地址，如 `192.168.1.100`、`127.0.0.1` 或网段掩码 `100.64.0.0/10`）。
   - 真实设备序列号、自定义个人设备昵称、Wi-Fi SSID/BSSID、MAC 地址。
2. **凭据与密钥**：
   - 签名口令（`KEY_PASS`）、密码、API Key、OAuth/GitHub Token（`ghp_*`、`github_pat_*` 等）、Cookie。
   - 签名证书与私钥文件（`keystore/*`、`*.jks`、`*.keystore`、`*.p12`、`*.pfx`、`*.pem`、`*.key`、`adbkey`、`adbkey.pub`）。
3. **个人身份与本机私密信息**：
   - 真实姓名、手机号、私人邮箱、个人账号/密码、本机私有路径外的个人备注信息。

#### 本地留存方式（通过 `.gitignore` 隔离）

需要本地长期留存但**不能进入 Git 历史**的个人配置、真机地址、签名密钥或私人备忘，统一保存在已忽略的本地文件中：

- `.env.local`（本地签名口令 `KEY_PASS`、真机联调 `PICO_LIVE_HOST` 等；仓库只提交脱敏模板 `.env.example`）
- `keystore/picomirror.jks`（本地持久化 APK 签名密钥）
- `local.properties`、`AGENTS.local.md`、`*.local`、`*.local.*`、`secrets/`（个人本地覆盖配置或备忘）

> 若需要新增其他含个人信息/敏感信息的本地文件，**必须先将其路径或匹配模式加入 `.gitignore`**，再通过 `git status` 确认其不会被跟踪。

### 3.3 提交前自检与自动推送步骤

每次自动提交与推送必须严格按以下步骤执行：

1. **检查工作区与忽略状态**：
   ```sh
   export GIT_CONFIG_NOSYSTEM=1
   git status
   ```
   - 优先按文件精确 `git add <files...>`，避免盲目 `git add -A` 误将临时文件、构建产物（`build/`、`dist/`、`*.apk`）或敏感文件加入暂存区。
2. **全量审查暂存 diff 并扫描敏感词**：
   ```sh
   git diff --cached
   ```
   - 人工核对全部新增/修改行，确认无硬编码私密 IP、密钥、口令、Token、个人设备信息或隐私数据。
   - 若发现残留敏感信息，立即抽离到 `.env.local` / 环境变量 / `.gitignore` 本地文件中，替换代码或文档中的占位示例后重新暂存。
3. **规范化提交（Conventional Commits）**：
   - 格式：`<type>(<scope>): <简明描述>`
   - 常用 type：`feat`、`fix`、`refactor`、`perf`、`test`、`docs`、`chore`
   - 常用 scope：`adb`、`scrcpy`、`media`、`input`、`ui`、`storage`、`scripts`、`tests`、`docs`
   - Commit Message 同样禁止包含个人 IP、真实序列号、口令等敏感信息。
4. **同步并推送到 `origin/main`**：
   ```sh
   git push origin main
   ```
   - 严禁对 `origin/main` 执行 `git push --force`。
   - 若远端有新提交导致 fast-forward 失败，先执行 `git pull --rebase origin main`，解决冲突并重跑测试后再推送。
   - 若因网络异常或鉴权失败无法推送，保留干净的本地提交并在回复中明确告知用户失败原因与待推送的 commit hash。
