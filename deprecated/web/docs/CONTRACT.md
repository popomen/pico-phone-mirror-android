# PicoPhone Mirror — Shared Architecture & Interface Contract

This document is the single source of truth for all swarm workers building **PicoPhone Mirror** on PICO Space Pro (`B3110`, Android 16, Node 24, `adb 37.0.1`, `scrcpy-server 5.1`).

---

## 1. Directory Ownership (Strict — Do Not Edit Other Workers' Files)

- **`backend-core`**: `server/**`
  - `server/index.js` — HTTP static server + REST API + WebSocket upgrade server (binds `127.0.0.1`, default port `8787`, configurable via `PORT` env var)
  - `server/adb.js` — ADB command runner (`devices`, `pair`, `connect`, `disconnect`, `tcpip`, `push`, `shell`, battery/model/screen query, clean error messages)
  - `server/mdns.js` — Pure Node.js UDP multicast mDNS browser (`224.0.0.251:5353`) discovering `_adb-tls-connect._tcp.local` and `_adb-tls-pairing._tcp.local` (because Termux `adb` lacks built-in `adb mdns`)
  - `server/scrcpy-protocol.js` — Byte-exact `scrcpy 5.1` binary serializer (ControlMessage) & deserializer (DeviceMessage + Video/Audio headers/sessions/packets)
  - `server/scrcpy-session.js` — Full `scrcpy-server 5.1` lifecycle (push jar, `adb forward`, `app_process`, 1-byte dummy handshake, 64B device name, video/audio/control sockets, session/config packet handling, clean teardown)
  - `server/demo-session.js` — Simulated device session for "演示体验模式" (emits metadata, telemetry stats, clipboard echo, action feedback, ping/pong without needing a physical phone)
  - `server/profiles.js` — Persistent JSON storage (`~/.config/pico-phone-mirror/profiles.json` or `./data/profiles.json`) for saved paired devices & user preferences
  - `server/ws-bridge.js` — WebSocket session router bridging browser clients <-> `scrcpy-session` or `demo-session`
- **`media-input`**: `web/js/engine/**`
  - `web/js/engine/index.js` — Exports `PicoMirrorEngine` class (EventTarget + clean methods)
  - `web/js/engine/video-decoder.js` — Hardware WebCodecs `VideoDecoder` (H.264/H.265 Annex-B, SPS/PPS prepending on keyframes, dynamic reconfigure on rotation/session change, zero-leak `frame.close()`) + automatic MSE fMP4 fallback
  - `web/js/engine/fmp4-muxer.js` — Lightweight H.264 Annex-B -> fragmented MP4 (`ftyp`/`moov`/`moof`/`mdat`) muxer for MSE fallback when WebCodecs is unavailable
  - `web/js/engine/audio-player.js` — Low-latency WebCodecs `AudioDecoder` (Opus 48kHz stereo) + Web Audio API PCM (`raw` S16LE) ring-buffer playback with mute/unmute and jitter-controlled scheduling
  - `web/js/engine/input-controller.js` — Maps Canvas Pointer/Mouse/Touch/Wheel/Keyboard/IME events to Android coordinates with **VR Ray-Pointer Anti-Jitter Tap Stabilizer** (configurable deadzone, default 6px), multi-touch pinch-to-zoom (`Ctrl`/`Alt` + drag), and smooth wheel scrolling
  - `web/js/engine/android-keycodes.js` — Complete DOM `KeyboardEvent.code` -> Android `KEYCODE_*` & `META_*` mapping table
  - `web/js/engine/demo-renderer.js` — Rich interactive 60fps simulated Android phone OS renderer (lock/home screen, live clock, clickable interactive apps: Notes, Music, Weather, Gallery, Settings, notification shade, smooth swipe/scroll, keyboard/Chinese text typing in Notes, rotation) when `mode === 'demo'`
- **`spatial-ui`**: `web/index.html`, `web/manifest.json`, `web/sw.js`, `web/icons/**`, `web/styles/**`, `web/js/ui/**`
  - Apple iPhone-Mirroring-inspired dark titanium / frosted-glass spatial UI tailored for PICO Space Pro's 2D floating window, VR ray-pointer, hand tracking, and Bluetooth keyboard
  - All user-visible copy in crisp, natural Simplified Chinese (简体中文)
- **`verifier-ops`**: `tests/**`, `scripts/**`, `README.md`
  - Unit & integration test suite (`node --test tests/*.test.js`), including a mock TCP `scrcpy-server 5.1` to verify the full binary pipeline end-to-end
  - PICO operational scripts (`scripts/start.sh`, `scripts/stop.sh`, `scripts/status.sh`, `scripts/install-daemon.sh`, `scripts/open-browser.sh`)
  - End-to-end live server smoke test & visual/DOM verification

---

## 2. Exact `scrcpy-server 5.1` Wire Protocol Reference

- **Server JAR path on PICO:** `$PREFIX/share/scrcpy/scrcpy-server`
- **Target path on phone:** `/data/local/tmp/scrcpy-server.jar`
- **Version string:** `5.1` (MUST be exact!)
- **Server launch args:**
  `CLASSPATH=/data/local/tmp/scrcpy-server.jar app_process / com.genymobile.scrcpy.Server 5.1 scid=<8-hex> log_level=info tunnel_forward=true ...`
  Optional params:
  - `video_codec=h264` (default omitted) or `h265`
  - `video_bit_rate=<bps>` (e.g. `8000000`)
  - `max_size=<px>` (e.g. `1280` or `1920`)
  - `max_fps=<fps>` (e.g. `60`)
  - `audio=false` (if audio disabled; default enabled)
  - `audio_codec=opus` (default omitted) or `raw`
  - `power_off_on_close=true` (optional)
  - `stay_awake=true` (optional)
  - `clipboard_autosync=true` (default true)
  - `new_display=<WxH/dpi>` (optional independent virtual display mode)
- **Tunnel Forward Socket Order (`tunnel_forward=true`):**
  1. Connect socket #1 (`video_socket`) with retry until 1 dummy byte (`0x00`) is read.
  2. Connect socket #2 (`audio_socket`, only if `audio=true`) — no dummy byte.
  3. Connect socket #3 (`control_socket`, `TCP_NODELAY`) — no dummy byte.
  4. Remove `adb forward`.
  5. Read 64 bytes UTF-8 null-padded `deviceName` from `video_socket`.
- **Video Socket Stream (v5.1 — CHANGED from v2/v3!):**
  1. Read 4B BE `codecId`: `0x68323634` (`h264`), `0x68323635` (`h265`), `0x00617631` (`av1`). (`0` = disabled, `1` = error).
  2. Repeatedly read **12-byte header**:
     - If `(header[0] & 0x80) !== 0`: **Session Meta Packet** (NO payload!):
       - `clientResized = (header[3] & 1) !== 0`
       - `width = header.readUInt32BE(4)`
       - `height = header.readUInt32BE(8)`
     - Else: **Media Packet**:
       - `ptsFlags = header.readBigUInt64BE(0)`
       - `isConfig = (ptsFlags & (1n << 62n)) !== 0n`
       - `isKeyFrame = (ptsFlags & (1n << 61n)) !== 0n`
       - `pts = ptsFlags & ((1n << 61n) - 1n)`
       - `size = header.readUInt32BE(8)`
       - Followed by `size` payload bytes.
- **Audio Socket Stream (v5.1):**
  1. Read 4B BE `codecId`: `0x6f707573` (`opus`), `0x00726177` (`raw`). (`0` = audio disabled by phone, continue video-only!; `1` = error).
  2. Repeatedly read 12-byte media packet header (`isConfig = bit 62`, `isKeyFrame = bit 61`, `pts`, `size`) + `size` payload bytes. (Audio is always 48000 Hz stereo.)
- **Control Messages (`control_socket`, Client -> Phone):**
  - `0` `INJECT_KEYCODE`: `[1B 0][1B action(0=down,1=up)][4B keycode][4B repeat][4B metaState]` (14B)
  - `1` `INJECT_TEXT`: `[1B 1][4B len][UTF-8]` (max 300B)
  - `2` `INJECT_TOUCH_EVENT`: `[1B 2][1B action(0=down,1=up,2=move)][8B pointerId][4B x][4B y][2B width][2B height][2B pressure_u16fp][4B actionButton][4B buttons]` (32B)
    - `u16fp`: `Math.min(0xffff, Math.max(0, Math.round(pressure * 0xffff)))` (1.0 -> `0xffff`, 0.0 -> `0x0000`)
    - Use `pointerId = BigInt.asUintN(64, -2n)` (`0xfffffffffffffffe`) for generic finger, or `-3n` (`0xfffffffffffffffd`) for virtual 2nd finger (pinch-to-zoom)
  - `3` `INJECT_SCROLL_EVENT`: `[1B 3][4B x][4B y][2B width][2B height][2B hScroll_i16fp][2B vScroll_i16fp][4B buttons]` (21B)
    - `hScroll`, `vScroll` in `[-16, 16]` -> normalized `v / 16` clamped `[-1, 1]` -> `i16fp`: `Math.max(-32768, Math.min(32767, Math.round(norm * 32767)))`
  - `4` `BACK_OR_SCREEN_ON`: `[1B 4][1B action(0=down,1=up)]` (2B)
  - `5` `EXPAND_NOTIFICATION_PANEL` (1B), `6` `EXPAND_SETTINGS_PANEL` (1B), `7` `COLLAPSE_PANELS` (1B)
  - `8` `GET_CLIPBOARD`: `[1B 8][1B copyKey(0=none,1=copy,2=cut)]` (2B)
  - `9` `SET_CLIPBOARD`: `[1B 9][8B sequence][1B paste(0|1)][4B len][UTF-8]`
  - `10` `SET_DISPLAY_POWER`: `[1B 10][1B on(0|1)]` (2B)
  - `11` `ROTATE_DEVICE` (1B)
  - `16` `START_APP`: `[1B 16][1B len][UTF-8]`
  - `17` `RESET_VIDEO` (1B)
  - `21` `RESIZE_DISPLAY`: `[1B 21][2B width][2B height]` (5B)
  - `22` `SCAN_FILE`: `[1B 22][4B len][UTF-8]`
- **Device Messages (`control_socket`, Phone -> Client):**
  - `0` `CLIPBOARD`: `[1B 0][4B len][UTF-8]`
  - `1` `ACK_CLIPBOARD`: `[1B 1][8B sequence]`
  - `2` `UHID_OUTPUT`: `[1B 2][2B id][2B size][bytes]`

---

## 3. HTTP REST API Contract (`http://127.0.0.1:8787`)

All JSON responses return `{ ok: true, ... }` or `{ ok: false, error: string, code?: string }`.

- `GET /api/health`
  -> `{ ok: true, version: "1.0.0", adbAvailable: boolean, adbVersion: string, scrcpyServerAvailable: boolean, scrcpyVersion: "5.1", localIps: string[], vpnDetected: boolean, activeSessions: number }`
- `GET /api/devices`
  -> `{ ok: true, devices: [{ serial, state, transport: "wifi"|"usb"|"emulator", model, product, device, battery?: number, androidVersion?: string, savedProfileId?: string }] }`
- `GET /api/mdns`
  -> `{ ok: true, services: [{ name, type: "connect"|"pairing", host, port, addresses: string[], lastSeen: number }] }`
- `POST /api/mdns/refresh`
  -> triggers immediate mDNS query burst, returns `{ ok: true, services: [...] }`
- `POST /api/pair`
  Body: `{ host: string, port: number, code: string }`
  -> runs `adb pair <host>:<port> <code>`, returns `{ ok: true, message: string, host }` or `{ ok: false, error }`
- `POST /api/connect`
  Body: `{ host: string, port: number, alias?: string }`
  -> runs `adb connect <host>:<port>`, saves/updates profile on success, returns `{ ok: true, serial, device }`
- `POST /api/disconnect`
  Body: `{ serial: string }`
  -> runs `adb disconnect <serial>`, returns `{ ok: true }`
- `GET /api/profiles`
  -> `{ ok: true, profiles: [{ id, serial, host, port, name, model, lastConnectedAt, preferences }] }`
- `PUT /api/profiles/:id`
  Body: `{ name?, preferences? }` -> updates saved device alias/preferences
- `DELETE /api/profiles/:id`
  -> removes saved device profile
- `POST /api/devices/:serial/tcpip`
  Body: `{ port?: number }` (default `5555`) -> switches USB device to wireless ADB and returns detected phone WLAN IP + serial
- `POST /api/devices/:serial/push`
  Raw binary body (`application/octet-stream`) with headers `X-File-Name: <url-encoded filename>` (or JSON `{ filename, base64 }`)
  -> writes temp file, runs `adb -s <serial> push <tmp> /sdcard/Download/<safeName>`, triggers media scan, returns `{ ok: true, remotePath, size }`
- `GET /api/devices/:serial/info`
  -> `{ ok: true, model, manufacturer, androidVersion, sdk, battery: { level, charging }, screenSize: { width, height } }`

---

## 4. WebSocket Binary & Control Protocol (`/ws/session`)

Connect URL:
`ws://127.0.0.1:8787/ws/session?mode=live&serial=<serial>&maxSize=1280&maxFps=60&bitRate=8000000&audio=1&audioCodec=opus&turnScreenOff=1&videoCodec=h264&newDisplay=`
(Or `mode=demo` for built-in interactive simulator mode!)

### Server -> Client Binary Frames
Every binary WS message starts with a **1-byte channel tag**:
- `0x01` (**Video Meta JSON**, UTF-8 JSON bytes after tag):
  `{ deviceName: string, codec: "h264"|"h265"|"demo", width: number, height: number, clientResized?: boolean }`
  *(Sent on session start AND on every phone orientation/resolution change!)*
- `0x02` (**Video Packet**):
  `[1B 0x02][1B flags (bit0=config, bit1=keyframe)][8B ptsUs BE][payload...]`
  *(For H.264/H.265, backend prepends cached SPS/PPS config NALUs to every keyframe packet OR emits config packets with bit0=1 so both WebCodecs and fMP4 MSE work seamlessly!)*
- `0x03` (**Audio Meta JSON**, UTF-8 JSON bytes after tag):
  `{ codec: "opus"|"raw"|"disabled", sampleRate: 48000, channels: 2 }`
- `0x04` (**Audio Packet**):
  `[1B 0x04][1B flags (bit0=config)][8B ptsUs BE][payload...]`
- `0x05` (**Control/Event JSON**, UTF-8 JSON bytes after tag):
  - `{ type: "status", state: "connecting"|"connected"|"reconnecting"|"disconnected"|"error", message?: string }`
  - `{ type: "clipboard", text: string }`
  - `{ type: "ack_clipboard", sequence: number }`
  - `{ type: "stats", fps: number, bitrateKbps: number, battery?: number, charging?: boolean, screenPower?: boolean, mode: "live"|"demo" }`
  - `{ type: "pong", t: number }`
  - `{ type: "error", message: string, fatal?: boolean }`

### Client -> Server Text (JSON) Messages
- `{ type: "touch", action: "down"|"move"|"up"|"cancel", pointerId: number, x: number, y: number, width: number, height: number, pressure?: number }`
- `{ type: "scroll", x: number, y: number, width: number, height: number, hScroll: number, vScroll: number }`
- `{ type: "key", action: "down"|"up", keycode: number, repeat?: number, metaState?: number }`
- `{ type: "text", text: string }`
  *(Backend automatically uses `INJECT_TEXT` for pure ASCII <= 300B, and `SET_CLIPBOARD` with `paste=true` for Unicode/CJK/Chinese/Emoji!!)*
- `{ type: "clipboard", text: string, paste?: boolean }`
- `{ type: "action", name: "home"|"back"|"recents"|"power"|"wake"|"sleep"|"volume_up"|"volume_down"|"rotate"|"expand_notifications"|"expand_settings"|"collapse_panels"|"screen_off"|"screen_on"|"reset_video" }`
- `{ type: "start_app", name: string }`
- `{ type: "resize_display", width: number, height: number }`
- `{ type: "ping", t: number }`

---

## 5. Frontend Engine API (`web/js/engine/index.js`)

`spatial-ui` imports `{ PicoMirrorEngine }` from `/js/engine/index.js`.

```js
export class PicoMirrorEngine extends EventTarget {
  constructor(canvasElement, options = {})
  // options: { antiJitter: true, tapDeadzonePx: 6, pinchModifier: 'Control', audioMuted: false }

  connect(sessionConfig)
  // sessionConfig: {
  //   mode: 'live' | 'demo',
  //   serial?: string,
  //   maxSize?: number,      // 720 | 1080 | 1280 | 1600 | 1920
  //   maxFps?: number,       // 30 | 60 | 90 | 120
  //   bitRate?: number,      // bps e.g. 8000000
  //   audio?: boolean,
  //   audioCodec?: 'auto' | 'opus' | 'raw',
  //   videoCodec?: 'h264' | 'h265',
  //   turnScreenOff?: boolean,
  //   newDisplay?: string,
  // }

  disconnect()
  sendAction(name)                    // 'home'|'back'|'recents'|'power'|'wake'|'sleep'|'volume_up'|'volume_down'|'rotate'|'expand_notifications'|'collapse_panels'|'screen_off'|'screen_on'|'reset_video'
  sendText(text)                      // Supports Chinese/CJK/Emoji + ASCII
  syncClipboard(text, paste = false)  // Send clipboard to phone
  sendKey(action, keycode, metaState = 0)
  setAudioMuted(muted)                // boolean
  resumeAudio()                       // call inside user gesture to unlock AudioContext
  setAntiJitter(enabled, deadzonePx = 6)
  setKeyboardCapture(enabled)         // toggle global keyboard forwarding when modals open
  captureScreenshot()                 // returns Promise<Blob> (PNG from canvas)
  getState()                          // { state, mode, deviceName, width, height, fps, latencyMs, bitrateKbps, decoderMode, audioMuted, screenPower, battery }
}
```

### Events dispatched on `PicoMirrorEngine` (`CustomEvent` with `event.detail`):
- `statechange`: `{ state: 'idle'|'connecting'|'connected'|'reconnecting'|'disconnected'|'error', message?, mode? }`
- `resolution`: `{ width, height, orientation: 'portrait'|'landscape', deviceName }`
- `stats`: `{ fps, renderFps, latencyMs, bitrateKbps, decoderMode: 'webcodecs'|'mse'|'demo', audioState: 'active'|'muted'|'disabled', battery?, charging?, screenPower? }`
- `clipboard`: `{ text }` *(received from phone!)*
- `touchripple`: `{ clientX, clientY, x, y, type: 'tap'|'drag'|'pinch' }` *(for subtle spatial visual feedback!)*
- `error`: `{ message, fatal }`
