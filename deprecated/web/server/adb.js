import { execFile } from 'node:child_process';
import fs from 'node:fs';
import fsp from 'node:fs/promises';
import os from 'node:os';
import path from 'node:path';
import { fileURLToPath } from 'node:url';
import { SCRCPY_VERSION } from './scrcpy-protocol.js';

const __dirname = path.dirname(fileURLToPath(import.meta.url));
export const PROJECT_ROOT = path.resolve(__dirname, '..');

const DEFAULT_ADB_PATH = '/data/user/0/com.agy/files/usr/bin/adb';
const DEFAULT_SCRCPY_SERVER_PATH = '/data/user/0/com.agy/files/usr/share/scrcpy/scrcpy-server';
export const DEVICE_SCRCPY_SERVER_PATH = '/data/local/tmp/scrcpy-server.jar';

export function getAdbPath() {
  if (process.env.ADB_PATH) {
    return process.env.ADB_PATH;
  }
  return fs.existsSync(DEFAULT_ADB_PATH) ? DEFAULT_ADB_PATH : 'adb';
}

export function getScrcpyServerPath() {
  return process.env.SCRCPY_SERVER_PATH || DEFAULT_SCRCPY_SERVER_PATH;
}

export function getAdbEnv() {
  const usrBin = '/data/user/0/com.agy/files/usr/bin';
  const currentPath = process.env.PATH || '';
  const mergedPath = currentPath.includes(usrBin) ? currentPath : `${usrBin}:${currentPath}`;
  return {
    ...process.env,
    PATH: mergedPath,
    HOME: process.env.HOME || '/data/user/0/com.agy/files',
  };
}

/**
 * Return a guaranteed-writable temp directory (never /tmp on Android).
 */
export async function getTempDir() {
  const candidates = [
    path.join(PROJECT_ROOT, 'data', 'tmp'),
    os.tmpdir() !== '/tmp' ? os.tmpdir() : null,
    '/data/user/0/com.agy/files/usr/tmp',
  ].filter(Boolean);

  for (const dir of candidates) {
    try {
      await fsp.mkdir(dir, { recursive: true });
      await fsp.access(dir, fs.constants.W_OK);
      return dir;
    } catch {
      // Try next candidate
    }
  }
  throw new Error('No writable temporary directory available');
}

/**
 * Safe async execFile wrapper around adb (no shell invocation).
 */
export function runAdb(args, options = {}) {
  const { timeout = 15000, maxBuffer = 8 * 1024 * 1024 } = options;
  const adbBin = getAdbPath();

  return new Promise((resolve, reject) => {
    execFile(
      adbBin,
      args,
      {
        env: getAdbEnv(),
        timeout,
        maxBuffer,
        encoding: 'utf8',
      },
      (err, stdout = '', stderr = '') => {
        if (err) {
          const detail = (stderr || stdout || err.message || '').trim();
          const wrapped = new Error(formatAdbError(detail, err));
          wrapped.code = err.code || 'ADB_ERROR';
          wrapped.stdout = stdout;
          wrapped.stderr = stderr;
          reject(wrapped);
          return;
        }
        resolve({ stdout, stderr });
      }
    );
  });
}

function formatAdbError(detail, err) {
  if (err?.killed && err?.signal === 'SIGTERM') {
    return 'ADB 命令超时，请检查手机与 PICO 是否在同一局域网且无线调试已开启';
  }
  if (/device unauthorized/i.test(detail)) {
    return '设备未授权：请在手机屏幕上点击“允许 USB/无线调试”';
  }
  if (/device offline/i.test(detail)) {
    return '设备处于离线状态，请重新开启无线调试或重新连接';
  }
  if (/device .* not found/i.test(detail)) {
    return '未找到指定设备，设备可能已断开连接';
  }
  if (/Connection refused|ECONNREFUSED/i.test(detail)) {
    return `连接被拒绝：请确认手机上的 IP 和当前无线调试端口是否正确 (${detail})`;
  }
  if (/No route to host|Host is unreachable|Network is unreachable/i.test(detail)) {
    return `无法到达目标主机：请确认 PICO 与手机连接同一 Wi-Fi，且未被 VPN 拦截 (${detail})`;
  }
  return detail || 'ADB 执行失败';
}

export function validateHost(host) {
  if (typeof host !== 'string') {
    throw new Error('无效的主机地址');
  }
  const trimmed = host.trim();
  if (!trimmed || trimmed.length > 253 || trimmed.startsWith('-') || /[\s/\\;@`$|&<>'"()]/.test(trimmed)) {
    throw new Error('无效的主机地址格式');
  }
  return trimmed;
}

export function validatePort(port) {
  const num = Number(port);
  if (!Number.isInteger(num) || num < 1 || num > 65535) {
    throw new Error('无效的端口号 (需为 1-65535)');
  }
  return num;
}

export function validateSerial(serial) {
  if (typeof serial !== 'string') {
    throw new Error('无效的设备序列号');
  }
  const trimmed = serial.trim();
  if (!trimmed || trimmed.length > 256 || trimmed.startsWith('-') || /[\s`$|&;<>'"\r\n]/.test(trimmed)) {
    throw new Error('无效的设备序列号格式');
  }
  return trimmed;
}

export function sanitizeRemoteFilename(filename) {
  const raw = String(filename || 'upload.bin');
  const base = path.basename(raw.replace(/\\/g, '/'));
  const cleaned = base
    .replace(/[\x00-\x1f\x7f]/g, '')
    .replace(/[/:*?"<>|\\]/g, '_')
    .replace(/^\.+/, '')
    .trim();
  return cleaned.slice(0, 180) || 'upload.bin';
}

function shellSingleQuote(str) {
  return `'${String(str).replace(/'/g, `'\\''`)}'`;
}

export function getNetworkInfo() {
  const ifaces = os.networkInterfaces();
  const preferredIps = [];
  const otherIps = [];
  let vpnDetected = false;

  const vpnPattern = /^(tun|tap|wg|utun|ppp|vpn|tailscale|clash)/i;
  const lanPattern = /^(wlan|eth|en|wifi)/i;

  for (const [name, entries] of Object.entries(ifaces)) {
    if (!Array.isArray(entries)) continue;
    const hasNonInternal = entries.some((e) => !e.internal);
    if (hasNonInternal && vpnPattern.test(name)) {
      vpnDetected = true;
    }

    for (const entry of entries) {
      if (entry.internal || entry.family !== 'IPv4') continue;
      if (lanPattern.test(name)) {
        preferredIps.push(entry.address);
      } else if (!vpnPattern.test(name)) {
        otherIps.push(entry.address);
      }
    }
  }

  // If no non-VPN IPv4 found, still surface any non-internal IPv4 so UI isn't empty
  const localIps = [...preferredIps, ...otherIps];
  if (localIps.length === 0) {
    for (const entries of Object.values(ifaces)) {
      if (!Array.isArray(entries)) continue;
      for (const entry of entries) {
        if (!entry.internal && entry.family === 'IPv4') {
          localIps.push(entry.address);
        }
      }
    }
  }

  return {
    localIps: [...new Set(localIps)],
    vpnDetected,
  };
}

export async function checkHealth(activeSessions = 0) {
  let adbAvailable = false;
  let adbVersion = '';

  try {
    const { stdout } = await runAdb(['version'], { timeout: 5000 });
    adbAvailable = true;
    const verMatch = stdout.match(/^Version\s+([^\r\n]+)/m) || stdout.match(/version\s+([^\r\n]+)/i);
    adbVersion = verMatch ? verMatch[1].trim() : stdout.split(/\r?\n/)[0].trim();
  } catch {
    adbAvailable = false;
  }

  const scrcpyServerAvailable = fs.existsSync(getScrcpyServerPath());
  const { localIps, vpnDetected } = getNetworkInfo();

  return {
    ok: true,
    version: '1.0.0',
    adbAvailable,
    adbVersion,
    scrcpyServerAvailable,
    scrcpyVersion: SCRCPY_VERSION,
    localIps,
    vpnDetected,
    activeSessions,
  };
}

export function classifyTransport(serial) {
  if (serial.startsWith('emulator-')) {
    return 'emulator';
  }
  if (serial.includes(':') || serial.includes('_adb-tls-connect')) {
    return 'wifi';
  }
  return 'usb';
}

export function parseAdbDevicesOutput(output) {
  const devices = [];
  const lines = String(output || '').split(/\r?\n/);

  for (const rawLine of lines) {
    const line = rawLine.trim();
    if (!line || line.startsWith('List of devices') || line.startsWith('*')) {
      continue;
    }
    const tokens = line.split(/\s+/);
    if (tokens.length < 2) continue;

    const serial = tokens[0];
    const state = tokens[1];
    const props = {};
    for (let i = 2; i < tokens.length; i++) {
      const idx = tokens[i].indexOf(':');
      if (idx > 0) {
        props[tokens[i].slice(0, idx)] = tokens[i].slice(idx + 1);
      }
    }

    devices.push({
      serial,
      state,
      transport: classifyTransport(serial),
      model: props.model ? props.model.replace(/_/g, ' ') : '',
      product: props.product || '',
      device: props.device || '',
    });
  }

  return devices;
}

async function fetchQuickDeviceMeta(serial) {
  try {
    const { stdout } = await runAdb(
      [
        '-s',
        serial,
        'shell',
        'echo "VER=$(getprop ro.build.version.release)"; dumpsys battery 2>/dev/null | grep -E "level:|status:|powered:"',
      ],
      { timeout: 2500 }
    );
    const verMatch = stdout.match(/^VER=(.*)$/m);
    const levelMatch = stdout.match(/^\s*level:\s*(\d+)/m);
    return {
      androidVersion: verMatch ? verMatch[1].trim() || undefined : undefined,
      battery: levelMatch ? Number(levelMatch[1]) : undefined,
    };
  } catch {
    return {};
  }
}

export async function listDevices(options = {}) {
  const { enrich = true } = options;
  const { stdout } = await runAdb(['devices', '-l'], { timeout: 8000 });
  const devices = parseAdbDevicesOutput(stdout);

  if (enrich && devices.length > 0) {
    await Promise.allSettled(
      devices.map(async (dev) => {
        if (dev.state !== 'device') return;
        const meta = await fetchQuickDeviceMeta(dev.serial);
        if (meta.battery !== undefined) dev.battery = meta.battery;
        if (meta.androidVersion) dev.androidVersion = meta.androidVersion;
      })
    );
  }

  return devices;
}

export async function pair(host, port, code) {
  const cleanHost = validateHost(host);
  const cleanPort = validatePort(port);
  const cleanCode = String(code ?? '').trim();
  if (!cleanCode || !/^[0-9a-zA-Z]{4,16}$/.test(cleanCode)) {
    throw new Error('无效的配对码 (请检查手机上的 6 位数字配对码)');
  }

  const endpoint = `${cleanHost}:${cleanPort}`;
  const { stdout, stderr } = await runAdb(['pair', endpoint, cleanCode], { timeout: 15000 });
  const combined = `${stdout}\n${stderr}`.trim();

  if (/Successfully paired/i.test(combined)) {
    return {
      ok: true,
      message: combined,
      host: cleanHost,
    };
  }

  throw new Error(combined || `无线配对失败 (${endpoint})`);
}

export async function connect(host, port) {
  const cleanHost = validateHost(host);
  const cleanPort = validatePort(port);
  const endpoint = `${cleanHost}:${cleanPort}`;

  const { stdout, stderr } = await runAdb(['connect', endpoint], { timeout: 12000 });
  const combined = `${stdout}\n${stderr}`.trim();

  if (/failed|cannot|unable|refused|error/i.test(combined)) {
    throw new Error(formatAdbError(combined));
  }
  if (!/connected to|already connected/i.test(combined)) {
    throw new Error(combined || `无法连接到 ${endpoint}`);
  }

  return {
    serial: endpoint,
    message: combined,
  };
}

export async function disconnect(serial) {
  const cleanSerial = validateSerial(serial);
  const { stdout, stderr } = await runAdb(['disconnect', cleanSerial], { timeout: 8000 });
  return {
    ok: true,
    message: `${stdout}\n${stderr}`.trim(),
  };
}

export function parseBatteryOutput(output) {
  const text = String(output || '');
  const levelMatch = text.match(/^\s*level:\s*(\d+)/m);
  const acPowered = /^\s*AC powered:\s*true/mi.test(text);
  const usbPowered = /^\s*USB powered:\s*true/mi.test(text);
  const wirelessPowered = /^\s*Wireless powered:\s*true/mi.test(text);
  const dockPowered = /^\s*Dock powered:\s*true/mi.test(text);
  const statusMatch = text.match(/^\s*status:\s*(\d+)/m);
  const status = statusMatch ? Number(statusMatch[1]) : 0;

  return {
    level: levelMatch ? Number(levelMatch[1]) : null,
    charging: acPowered || usbPowered || wirelessPowered || dockPowered || status === 2,
  };
}

export function parseWmSizeOutput(output) {
  const text = String(output || '');
  const overrideMatch = text.match(/Override size:\s*(\d+)x(\d+)/i);
  const physicalMatch = text.match(/Physical size:\s*(\d+)x(\d+)/i);
  const match = overrideMatch || physicalMatch;
  if (!match) {
    return { width: 0, height: 0 };
  }
  return {
    width: Number(match[1]),
    height: Number(match[2]),
  };
}

export async function getDeviceInfo(serial) {
  const cleanSerial = validateSerial(serial);
  const cmd = [
    'echo "MODEL=$(getprop ro.product.model)"',
    'echo "MFR=$(getprop ro.product.manufacturer)"',
    'echo "REL=$(getprop ro.build.version.release)"',
    'echo "SDK=$(getprop ro.build.version.sdk)"',
    'echo "---BATTERY---"',
    'dumpsys battery 2>/dev/null',
    'echo "---WMSIZE---"',
    'wm size 2>/dev/null',
  ].join('; ');

  const { stdout } = await runAdb(['-s', cleanSerial, 'shell', cmd], { timeout: 8000 });

  const [propPart, restPart = ''] = stdout.split('---BATTERY---');
  const [batteryPart = '', wmPart = ''] = restPart.split('---WMSIZE---');

  const getField = (key) => {
    const m = propPart.match(new RegExp(`^${key}=(.*)$`, 'm'));
    return m ? m[1].trim() : '';
  };

  const sdkStr = getField('SDK');
  return {
    model: getField('MODEL'),
    manufacturer: getField('MFR'),
    androidVersion: getField('REL'),
    sdk: sdkStr ? Number(sdkStr) : null,
    battery: parseBatteryOutput(batteryPart),
    screenSize: parseWmSizeOutput(wmPart),
  };
}

export async function getDeviceBattery(serial) {
  const cleanSerial = validateSerial(serial);
  const { stdout } = await runAdb(['-s', cleanSerial, 'shell', 'dumpsys', 'battery'], { timeout: 4000 });
  return parseBatteryOutput(stdout);
}

/**
 * Parse combined stdout from `dumpsys trust` and `dumpsys window policy` to determine
 * whether the Android device is currently locked / showing the keyguard.
 * Returns { locked: true | false | null }.
 */
export function parseLockStateOutput(stdout) {
  const text = String(stdout || '');
  if (!text.trim()) {
    return { locked: null };
  }

  const deviceLockedMatch = text.match(/\bdeviceLocked=(1|0|true|false)\b/i);
  const showingMatches = [...text.matchAll(/\b(?:mIsShowing|showing)=(true|false)\b/gi)];
  const interactiveMatch = text.match(/\binteractiveState=(\S+)/i);
  const flMatch = text.match(/\bfl=([^\r\n]+)/i);
  const pocketMatch = text.match(/\bPOCKET_VISIBLE=(true|false)\b/i);

  const deviceLockedVal = deviceLockedMatch ? deviceLockedMatch[1].toLowerCase() : null;
  const anyShowingTrue = showingMatches.some((m) => m[1].toLowerCase() === 'true');
  const allShowingFalse =
    showingMatches.length > 0 && showingMatches.every((m) => m[1].toLowerCase() === 'false');

  let locked = null;
  if (deviceLockedVal === '1' || deviceLockedVal === 'true' || anyShowingTrue) {
    locked = true;
  } else if (deviceLockedVal === '0' || deviceLockedVal === 'false' || allShowingFalse) {
    locked = false;
  }

  const result = { locked };
  if (pocketMatch) {
    result.pocketMode = pocketMatch[1].toLowerCase() === 'true';
  }
  if (flMatch || interactiveMatch) {
    const awake = interactiveMatch ? /AWAKE/i.test(interactiveMatch[1]) : true;
    const hasSecure = flMatch ? /\bSECURE\b/.test(flMatch[1]) : false;
    result.bouncerOpen = Boolean(locked === true && awake && hasSecure && !result.pocketMode);
  }
  return result;
}

export async function getDeviceLockState(serial) {
  const cleanSerial = validateSerial(serial);
  try {
    const { stdout } = await runAdb(
      [
        '-s',
        cleanSerial,
        'shell',
        "dumpsys trust 2>/dev/null | grep -m1 deviceLocked; dumpsys window policy 2>/dev/null | grep -m3 -E 'showing=|mIsShowing=|interactiveState='; dumpsys window windows 2>/dev/null | grep -A 8 'NotificationShade' | grep -m1 'fl='; P=$(dumpsys window windows 2>/dev/null | grep -A 25 'ProximityFalsingCover' | grep -m1 'isVisible=' | grep -oE 'true|false'); [ -n \"$P\" ] && echo \"POCKET_VISIBLE=$P\" || true",
      ],
      { timeout: 2400 }
    );
    return parseLockStateOutput(stdout);
  } catch (err) {
    if (err?.stdout) {
      return parseLockStateOutput(err.stdout);
    }
    return { locked: null };
  }
}

export async function getDeviceWlanIp(serial) {
  const cleanSerial = validateSerial(serial);
  try {
    const { stdout } = await runAdb(['-s', cleanSerial, 'shell', 'ip', 'route'], { timeout: 5000 });
    for (const line of stdout.split(/\r?\n/)) {
      if (/\bdev\s+wlan\d+\b/.test(line)) {
        const m = line.match(/\bsrc\s+(\d+\.\d+\.\d+\.\d+)\b/);
        if (m) return m[1];
      }
    }
    // Fallback to any non-loopback src IP in ip route
    const anySrc = stdout.match(/\bsrc\s+(\d+\.\d+\.\d+\.\d+)\b/);
    if (anySrc && !anySrc[1].startsWith('127.')) {
      return anySrc[1];
    }
  } catch {
    // Fallback below
  }

  try {
    const { stdout } = await runAdb(
      ['-s', cleanSerial, 'shell', 'ip', '-f', 'inet', 'addr', 'show', 'wlan0'],
      { timeout: 5000 }
    );
    const m = stdout.match(/\binet\s+(\d+\.\d+\.\d+\.\d+)\//);
    if (m) return m[1];
  } catch {
    // Ignore
  }
  return null;
}

export async function enableTcpip(serial, port = 5555) {
  const cleanSerial = validateSerial(serial);
  const cleanPort = validatePort(port);

  // Detect WLAN IP before restarting adbd in tcpip mode
  const ip = await getDeviceWlanIp(cleanSerial);

  await runAdb(['-s', cleanSerial, 'tcpip', String(cleanPort)], { timeout: 10000 });

  let connected = false;
  let wirelessSerial = ip ? `${ip}:${cleanPort}` : cleanSerial;

  if (ip) {
    // Give adbd a moment to bind the TCP port, then connect automatically
    for (let attempt = 0; attempt < 3; attempt++) {
      await new Promise((r) => setTimeout(r, 800));
      try {
        await connect(ip, cleanPort);
        connected = true;
        break;
      } catch {
        // Retry
      }
    }
  }

  return {
    serial: wirelessSerial,
    ip,
    port: cleanPort,
    connected,
  };
}

export async function pushFile(serial, localPath, remoteName, options = {}) {
  const cleanSerial = validateSerial(serial);
  const safeName = sanitizeRemoteFilename(remoteName);
  const remotePath = `/sdcard/Download/${safeName}`;

  const stat = await fsp.stat(localPath);
  await runAdb(['-s', cleanSerial, 'push', localPath, remotePath], { timeout: 120000 });

  // Notify Android media library via active scrcpy session if provided
  if (typeof options.onScanFile === 'function') {
    try {
      options.onScanFile(remotePath);
    } catch {
      // Ignore
    }
  }

  // Fallback broadcast for MediaScanner (best-effort)
  try {
    const uri = `file://${remotePath}`;
    await runAdb(
      [
        '-s',
        cleanSerial,
        'shell',
        `am broadcast -a android.intent.action.MEDIA_SCANNER_SCAN_FILE -d ${shellSingleQuote(uri)}`,
      ],
      { timeout: 5000 }
    );
  } catch {
    // Best-effort only
  }

  return {
    remotePath,
    size: stat.size,
  };
}

export async function pushScrcpyServer(serial) {
  const cleanSerial = validateSerial(serial);
  const serverPath = getScrcpyServerPath();
  if (!fs.existsSync(serverPath)) {
    throw new Error(`找不到 scrcpy-server 文件: ${serverPath}`);
  }
  await runAdb(['-s', cleanSerial, 'push', serverPath, DEVICE_SCRCPY_SERVER_PATH], { timeout: 20000 });
}

export async function forwardTcpToAbstract(serial, socketName) {
  const cleanSerial = validateSerial(serial);
  const { stdout } = await runAdb(
    ['-s', cleanSerial, 'forward', 'tcp:0', `localabstract:${socketName}`],
    { timeout: 8000 }
  );
  const port = Number(stdout.trim());
  if (!Number.isInteger(port) || port <= 0 || port > 65535) {
    throw new Error(`adb forward 返回了无效端口: ${stdout.trim()}`);
  }
  return port;
}

export function removeForward(serial, localPort) {
  return (async () => {
    try {
      const cleanSerial = validateSerial(serial);
      await runAdb(['-s', cleanSerial, 'forward', '--remove', `tcp:${localPort}`], { timeout: 5000 });
    } catch {
      // Ignore cleanup errors
    }
  })();
}

export function parsePatternBoundsOutput(output) {
  const text = String(output || '');
  const sizeMatch = text.match(/Override size:\s*(\d+)x(\d+)/) || text.match(/Physical size:\s*(\d+)x(\d+)/);
  const boundsMatch = text.match(/bounds="\[(\d+),(\d+)\]\[(\d+),(\d+)\]"/);
  if (!sizeMatch || !boundsMatch) return null;

  const sw = Number(sizeMatch[1]);
  const sh = Number(sizeMatch[2]);
  const left = Number(boundsMatch[1]);
  const top = Number(boundsMatch[2]);
  const right = Number(boundsMatch[3]);
  const bottom = Number(boundsMatch[4]);
  if (sw <= 0 || sh <= 0 || right <= left || bottom <= top) return null;

  const widthPct = Number((((right - left) / sw) * 100).toFixed(1));
  const yPct = Number(((((top + bottom) / 2) / sh) * 100).toFixed(1));
  if (widthPct < 35 || widthPct > 98 || yPct < 25 || yPct > 90) return null;

  return { yPct, sizePct: widthPct };
}

export async function getPatternViewBounds(serial) {
  const cleanSerial = validateSerial(serial);
  try {
    const { stdout } = await runAdb(
      [
        '-s',
        cleanSerial,
        'shell',
        'wm size 2>/dev/null; uiautomator dump /data/local/tmp/_pico_pat.xml >/dev/null 2>&1; grep -oE \'resource-id="[^"]*lockPatternView"[^>]*bounds="\\[[0-9,]+\\]\\[[0-9,]+\\]"|bounds="\\[[0-9,]+\\]\\[[0-9,]+\\]"[^>]*resource-id="[^"]*lockPatternView"\' /data/local/tmp/_pico_pat.xml 2>/dev/null; rm -f /data/local/tmp/_pico_pat.xml; true',
      ],
      { timeout: 3500 }
    );
    return parsePatternBoundsOutput(stdout);
  } catch {
    return null;
  }
}
