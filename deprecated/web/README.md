# PicoPhone Mirror — PICO Space Pro 空间手机镜像

> 在 **PICO Space Pro** 的 2D 悬浮空间窗口中，实现媲美 MacBook「iPhone 镜像」体验的 Android 手机低延迟无线投屏与操控方案。

基于原生 `scrcpy-server 5.1` + Node.js 本地服务 + 浏览器硬件加速 **WebCodecs (`H.264 / H.265` + `Opus / PCM`)** 构建，零编译、零外网依赖，直接在 PICO 浏览器中运行并支持安装为独立空间应用（PWA）。

---

## 核心特性

- **Apple 风格暗钛空间 UI**：深邃磨砂玻璃边框、自动隐藏悬浮标题栏、横竖屏切换自适应平滑动画。
- **超低延迟硬件解码**：优先使用 Qualcomm XR GPU 硬件 WebCodecs `VideoDecoder`（自动回退 MSE fMP4），支持 30/60/90/120 FPS 与 H.264/H.265。
- **息屏镜像（类 iPhone 镜像）**：镜像期间可一键关闭实体手机屏幕，省电防误触且不泄露隐私。
- **专为 VR 射线与手势优化**：
  - **VR 射线防抖动点击（Anti-Jitter）**：默认 6px 死区过滤手柄射线/手势捏合微抖，点按图标更精准。
  - **双向剪贴板同步**：手机与 PICO 剪贴板自动同步。
  - **悬浮中文输入条**：原生支持通过 PICO 输入法或蓝牙键盘输入完整中文/Emoji 并直接注入手机。
  - **拖拽传文件**：拖入任意文件直接推送到手机 `/sdcard/Download/` 并触发媒体库扫描。
- **局域网自动发现 + 30 秒无线配对**：内置纯 Node.js mDNS 扫描（无需 `adb mdns`），自动发现开启无线调试的 Android 手机。
- **内置演示体验模式**：未连接实体手机时可一键进入 60fps 交互式模拟手机体验完整空间操作。

---

## 1. 快速启动（PICO Space Pro）

项目默认目录：`/data/user/0/com.agy/files/workspace/pico-phone-mirror`

### 一键启动并在 PICO 浏览器打开

```sh
./scripts/open-browser.sh
```

想先体验演示模式：

```sh
./scripts/open-browser.sh --demo
```

### 常用运维命令

```sh
# 后台启动服务（默认监听 http://127.0.0.1:8787）
./scripts/start.sh

# 后台启动并发送一条 Android 状态栏通知
./scripts/start.sh --notify

# 前台调试模式启动（实时查看日志）
./scripts/start.sh --foreground

# 查看运行状态、健康检查摘要与已连接的 ADB 设备
./scripts/status.sh

# 停止服务
./scripts/stop.sh

# 注册 agy-daemon 后台保活守护（每 5 分钟检查并在退出后自动拉起）
./scripts/install-daemon.sh

# 移除后台保活守护
./scripts/install-daemon.sh --remove
```

> 默认地址：`http://127.0.0.1:8787`（可通过环境变量 `PORT=8788` 或 `-p 8788` 修改端口）。日志位于 `./data/server.log`，PID 位于 `./data/server.pid`。

---

## 2. 30 秒完成 Android 手机无线调试配对（Android 11+）

确保 **PICO Space Pro** 与 **Android 手机** 连接在同一 Wi-Fi 局域网下：

1. **在手机上开启开发者选项**：
   - 打开 **设置 → 关于手机**，连续点击 **版本号** 7 次，直到提示「已处于开发者模式」。
2. **开启无线调试**：
   - 进入 **设置 → 系统 / 更多设置 → 开发者选项 → 无线调试** 并打开开关。
3. **在 PICO 浏览器中配对**：
   - 打开 PicoPhone Mirror（`http://127.0.0.1:8787`），点击 **「无线调试配对向导」**。
   - 手机上点击 **「使用配对码配对设备」**，页面会显示 `IP:配对端口` 和 **6 位配对码**。
   - 如果 mDNS 自动发现了配对服务，IP 和端口会自动填充；否则手动填入 IP、配对端口和 6 位配对码，点击 **「配对并连接」**。
4. **开始镜像**：
   - 配对成功后，设备会自动出现在「已保存设备」列表，点击 **「立即镜像」** 即可。
   - *提示*：小米 / Redmi / POCO 手机请在开发者选项中额外开启 **「USB 调试（安全设置）」**，否则只能观看画面无法注入触控与按键。

---

## 3. USB-C 转无线连接（`tcpip 5555`）

如果你偏好传统 ADB 方式，或手机为 Android 10 及以下系统：

1. 使用 USB-C 数据线直接将手机连接到 PICO Space Pro，并在手机弹窗中点击 **「始终允许此计算机进行调试」**。
2. 在 PicoPhone Mirror 首页设备列表中找到已识别的 USB 设备，点击 **「切换为无线连接 (tcpip 5555)」**。
3. 或通过终端手动切换：
   ```sh
   adb tcpip 5555
   # 拔掉 USB 线后用手机局域网 IP 连接
   adb connect <手机IP>:5555
   ```
4. 拔掉数据线，此后在手机重启前均可直接通过 `<手机IP>:5555` 无线镜像。

---

## 4. 在 PICO Space Pro 中固定为独立窗口（PWA）与空间调优

1. **添加到主屏 / 作为独立应用打开**：
   - 在 PICO 浏览器打开 `http://127.0.0.1:8787`，点击浏览器菜单中的 **「安装应用」/「添加到桌面」**。
   - PicoPhone Mirror 已内置 `manifest.json`（`display: standalone`）与轻量 Service Worker，安装后会隐藏浏览器地址栏，呈现纯粹的手机悬浮框架。
2. **调整空间悬浮窗比例**：
   - 竖屏使用手机时，将 PICO 空间窗口拖拽缩放为细长竖屏比例（如 `460×900`），手机画面会自动铺满且无多余留白。
   - 玩游戏或看视频横屏时，手机旋转后界面会自动过渡为横屏画幅，可横向拉宽 PICO 窗口。
3. **推荐画质配置**：
   - 日常聊天 / 办公：`1280p 高清` · `60 FPS` · `8 Mbps` · `H.264` · 开启「镜像时关闭手机屏幕」与「VR 射线防抖动」。
   - 高刷流畅 / 视频：`1080p 均衡` · `90 FPS` · `12 Mbps` · `H.265`。

---

## 5. 快捷键与操控说明

### 射线 / 鼠标 / 触控操作

| 操作 | 效果 |
| --- | --- |
| 单击 / 手势捏合 | 点击手机屏幕（内置 VR 射线防抖动稳定器） |
| 按住拖拽 | 滑动屏幕 / 下拉通知栏 / 边缘返回手势 |
| 滚轮上下 / 左右滚动 | 平滑滚动手机页面 |
| 按住 `Ctrl` 或 `Alt` + 拖拽 | 双指捏合缩放（模拟以屏幕中心对称的第二根手指） |
| 拖拽文件到窗口内 | 上传文件至手机 `/sdcard/Download/` 并触发媒体库刷新 |

### 蓝牙键盘快捷键（镜像状态）

| 快捷键 | 功能 |
| --- | --- |
| `Esc` | 返回键（或息屏时点亮/唤醒） |
| `Ctrl + Shift + Space` | 打开 / 聚焦 **悬浮中文输入条**（输入中文 / Emoji 回车直发手机） |
| `Ctrl + C` / `Ctrl + V` / `Ctrl + A` | 复制 / 粘贴 / 全选（并支持双向剪贴板同步） |
| `Enter` / `Backspace` / `Tab` / 方向键 | 对应 Android 系统回车、退格、焦点切换与方向导航 |
| 常规字母与数字键 | 直接映射为 Android `KEYCODE_*` 注入 |

> 当打开设置面板、配对向导或中文输入条时，全局键盘拦截会自动暂停（`setKeyboardCapture(false)`），不会误触手机按键。

---

## 6. 常见问题与 VPN / 局域网排查

### 1. VPN 开启时无法扫描或连接手机
- **症状**：首页提示「检测到 VPN (`tun0`)」，mDNS 扫描不到手机，或 `adb connect` 超时。
- **解决方法**：
  1. 在 PICO 和手机的 VPN 客户端中开启 **「绕过局域网地址 / Allow LAN」**（放行 `192.168.0.0/16`、`10.0.0.0/8`、`172.16.0.0/12` 及 `224.0.0.251`）。
  2. 如果依然被接管路由，可临时关闭 VPN 后测试连接。

### 2. mDNS 扫描列表为空
- 部分企业/校园 Wi-Fi 或路由器开启了 **AP 隔离（Client Isolation）** 或禁用了 UDP 组播（`224.0.0.251:5353`）。
- **解决方法**：直接使用首页的 **「IP 直接连接」** 或 **「无线调试配对向导」** 手动输入手机的局域网 IP 和端口即可，不依赖 mDNS。

### 3. 连接失败或提示 `connection refused`
- Android 11+ 的「无线调试」在切换 Wi-Fi 或重新开关后会更换随机端口。
- 请在手机 **开发者选项 → 无线调试** 主界面查看最新的 **IP 地址和端口**（注意：**连接端口** 与 **配对端口** 不同！），更新连接端口即可。

### 4. 能看到画面但无法点击或打字
- **小米 / HyperOS / MIUI**：开发者选项中必须同时开启 **「USB 调试」** 和 **「USB 调试（安全设置）」**。
- **OPPO / 一加 / realme (ColorOS)**：开发者选项底部开启 **「禁止权限监控」**。
- **vivo / iQOO (OriginOS)**：开启 **「USB 调试」** 与 **「允许通过 USB 模拟点击」**。

### 5. 没有声音
- Android 11 及以上系统原生支持音频转发（`scrcpy 5.1` 默认 Opus 48kHz 立体声）。
- 浏览器出于安全策略需要一次点击交互才能解锁音频，请点击画面或顶部标题栏的 **静音/取消静音** 图标。
- 如果部分浏览器不支持 WebCodecs `AudioDecoder(opus)`，可在设置面板中将音频编码切换为 **「PCM (兼容性最佳)」**。

---

## 7. 技术架构与测试

### 目录结构

```text
pico-phone-mirror/
├── server/               # Node.js 后端 (HTTP + REST + WS + ADB + mDNS + scrcpy 5.1 协议)
├── web/
│   ├── index.html        # 空间 UI 入口
│   ├── manifest.json     # PWA 清单
│   ├── sw.js             # 轻量网络优先 Service Worker
│   ├── styles/           # 暗钛毛玻璃空间样式
│   └── js/
│       ├── engine/       # 媒体与输入引擎 (WebCodecs / fMP4 MSE / Audio / Input / Demo)
│       └── ui/           # 空间 UI 交互组件 (向导 / 工具栏 / 中文输入条 / 文件拖放 / 设置)
├── scripts/              # PICO Space Pro 启动、停止、状态、打开浏览器与守护脚本
├── tests/                # 自动化测试套件 (协议字节级测试 + Mock scrcpy 5.1 E2E + 前端契约测试)
└── docs/CONTRACT.md      # 共享协议与接口契约
```

### 运行自动化测试

```sh
export PATH="/data/user/0/com.agy/files/usr/bin:$PATH"
export HOME="/data/user/0/com.agy/files"
npm test
```

测试套件涵盖：
- `tests/scrcpy-protocol.test.js`：`scrcpy 5.1` 全量 ControlMessage 序列化字节级校验、DeviceMessage 分片流式解析、Video/Audio v5.1 12B Session Meta（含旋转更新）与 Media Packet 解析及 SPS/PPS 配置帧合并。
- `tests/server-e2e.test.js`：真实 HTTP/REST API、静态资源、`mode=demo` WebSocket 完整交互，以及内置 **Mock TCP `scrcpy-server 5.1`** 全链路实测（验证握手、视频/音频二进制帧、双向剪贴板及反向触控/息屏控制指令）。
- `tests/frontend-contract.test.js`：前端所有 ES 模块语法检查、相对导入路径完整性、静态资源引用校验、`manifest.json` 校验及 `PicoMirrorEngine` 导出契约检查。
