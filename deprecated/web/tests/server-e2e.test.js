import test from 'node:test';
import assert from 'node:assert/strict';
import net from 'node:net';
import fs from 'node:fs';
import path from 'node:path';
import { fileURLToPath } from 'node:url';
import WebSocket from 'ws';

import {
  CODEC_ID,
  CONTROL_MSG_TYPE,
  DEVICE_MSG_TYPE,
  PACKET_FLAG_CONFIG,
  PACKET_FLAG_KEY_FRAME,
  POINTER_ID_GENERIC_FINGER,
} from '../server/scrcpy-protocol.js';
import {
  ADB_CONNECT_SERVICE,
  ADB_PAIRING_SERVICE,
  encodeDnsName,
  MdnsBrowser,
} from '../server/mdns.js';
import { parseLockStateOutput } from '../server/adb.js';
import { ScrcpySession } from '../server/scrcpy-session.js';

const __dirname = path.dirname(fileURLToPath(import.meta.url));
const PROJECT_ROOT = path.resolve(__dirname, '..');

// Helper: parse a binary WS frame per docs/CONTRACT.md Section 4
function parseWsFrame(data) {
  const buf = Buffer.isBuffer(data) ? data : Buffer.from(data);
  const tag = buf[0];
  if (tag === 0x01 || tag === 0x03 || tag === 0x05) {
    return {
      tag,
      json: JSON.parse(buf.subarray(1).toString('utf8')),
    };
  }
  if (tag === 0x02 || tag === 0x04) {
    const flags = buf[1];
    const ptsUs = buf.readBigUInt64BE(2);
    const payload = Buffer.from(buf.subarray(10));
    return {
      tag,
      flags,
      isConfig: (flags & 0x01) !== 0,
      isKeyFrame: (flags & 0x02) !== 0,
      ptsUs,
      payload,
    };
  }
  return { tag, raw: buf };
}

// Helper: collect WebSocket binary frames with an async predicate waiter
function createWsRecorder(ws) {
  const frames = [];
  const waiters = [];

  ws.on('message', (data, isBinary) => {
    const parsed = isBinary ? parseWsFrame(data) : { text: data.toString('utf8') };
    frames.push(parsed);
    for (let i = waiters.length - 1; i >= 0; i--) {
      if (waiters[i].pred(parsed)) {
        const w = waiters.splice(i, 1)[0];
        clearTimeout(w.timer);
        w.resolve(parsed);
      }
    }
  });

  function waitFor(pred, label = 'frame', timeoutMs = 4000) {
    const existing = frames.find(pred);
    if (existing) return Promise.resolve(existing);
    return new Promise((resolve, reject) => {
      const timer = setTimeout(() => {
        const idx = waiters.findIndex((w) => w.timer === timer);
        if (idx !== -1) waiters.splice(idx, 1);
        reject(new Error(`Timed out waiting for ${label}. Received ${frames.length} frames: ${JSON.stringify(frames.slice(-5).map((f) => ({ tag: f.tag, json: f.json, flags: f.flags })))}`));
      }, timeoutMs);
      waiters.push({ pred, resolve, timer });
    });
  }

  return { frames, waitFor };
}

function buildSessionMeta(width, height, clientResized = false) {
  const b = Buffer.alloc(12);
  b[0] = 0x80;
  b[3] = clientResized ? 1 : 0;
  b.writeUInt32BE(width, 4);
  b.writeUInt32BE(height, 8);
  return b;
}

function buildMediaPkt({ pts = 0n, config = false, keyFrame = false, payload }) {
  const h = Buffer.alloc(12);
  const ptsFlags = config
    ? PACKET_FLAG_CONFIG
    : BigInt(pts) | (keyFrame ? PACKET_FLAG_KEY_FRAME : 0n);
  h.writeBigUInt64BE(ptsFlags, 0);
  h.writeUInt32BE(payload.length, 8);
  return Buffer.concat([h, payload]);
}

/**
 * Parses incoming binary scrcpy 5.1 ControlMessages on our mock phone control socket.
 */
function createControlMessageCollector() {
  let buf = Buffer.alloc(0);
  const messages = [];
  const waiters = [];

  function notify(msg) {
    messages.push(msg);
    for (let i = waiters.length - 1; i >= 0; i--) {
      if (waiters[i].pred(msg)) {
        const w = waiters.splice(i, 1)[0];
        clearTimeout(w.timer);
        w.resolve(msg);
      }
    }
  }

  function push(chunk) {
    buf = Buffer.concat([buf, chunk]);
    let offset = 0;

    while (offset < buf.length) {
      const rem = buf.length - offset;
      const type = buf[offset];

      if (type === CONTROL_MSG_TYPE.INJECT_KEYCODE) {
        if (rem < 14) break;
        notify({
          type,
          action: buf[offset + 1],
          keycode: buf.readInt32BE(offset + 2),
          repeat: buf.readUInt32BE(offset + 6),
          metaState: buf.readUInt32BE(offset + 10),
        });
        offset += 14;
      } else if (type === CONTROL_MSG_TYPE.INJECT_TEXT) {
        if (rem < 5) break;
        const len = buf.readUInt32BE(offset + 1);
        if (rem < 5 + len) break;
        notify({
          type,
          text: buf.toString('utf8', offset + 5, offset + 5 + len),
        });
        offset += 5 + len;
      } else if (type === CONTROL_MSG_TYPE.INJECT_TOUCH_EVENT) {
        if (rem < 32) break;
        notify({
          type,
          action: buf[offset + 1],
          pointerId: buf.readBigUInt64BE(offset + 2),
          x: buf.readInt32BE(offset + 10),
          y: buf.readInt32BE(offset + 14),
          width: buf.readUInt16BE(offset + 18),
          height: buf.readUInt16BE(offset + 20),
          pressure: buf.readUInt16BE(offset + 22),
          actionButton: buf.readUInt32BE(offset + 24),
          buttons: buf.readUInt32BE(offset + 28),
        });
        offset += 32;
      } else if (type === CONTROL_MSG_TYPE.INJECT_SCROLL_EVENT) {
        if (rem < 21) break;
        notify({
          type,
          x: buf.readInt32BE(offset + 1),
          y: buf.readInt32BE(offset + 5),
          width: buf.readUInt16BE(offset + 9),
          height: buf.readUInt16BE(offset + 11),
          hScroll: buf.readInt16BE(offset + 13),
          vScroll: buf.readInt16BE(offset + 15),
          buttons: buf.readUInt32BE(offset + 17),
        });
        offset += 21;
      } else if (type === CONTROL_MSG_TYPE.BACK_OR_SCREEN_ON || type === CONTROL_MSG_TYPE.GET_CLIPBOARD) {
        if (rem < 2) break;
        notify({ type, value: buf[offset + 1] });
        offset += 2;
      } else if (type === CONTROL_MSG_TYPE.SET_DISPLAY_POWER) {
        if (rem < 2) break;
        notify({ type, on: buf[offset + 1] === 1 });
        offset += 2;
      } else if (type === CONTROL_MSG_TYPE.SET_CLIPBOARD) {
        if (rem < 14) break;
        const seq = buf.readBigUInt64BE(offset + 1);
        const paste = buf[offset + 9] === 1;
        const len = buf.readUInt32BE(offset + 10);
        if (rem < 14 + len) break;
        notify({
          type,
          sequence: seq,
          paste,
          text: buf.toString('utf8', offset + 14, offset + 14 + len),
        });
        offset += 14 + len;
      } else if (
        type === CONTROL_MSG_TYPE.EXPAND_NOTIFICATION_PANEL ||
        type === CONTROL_MSG_TYPE.EXPAND_SETTINGS_PANEL ||
        type === CONTROL_MSG_TYPE.COLLAPSE_PANELS ||
        type === CONTROL_MSG_TYPE.ROTATE_DEVICE ||
        type === CONTROL_MSG_TYPE.RESET_VIDEO
      ) {
        notify({ type });
        offset += 1;
      } else if (type === CONTROL_MSG_TYPE.START_APP) {
        if (rem < 2) break;
        const len = buf[offset + 1];
        if (rem < 2 + len) break;
        notify({ type, name: buf.toString('utf8', offset + 2, offset + 2 + len) });
        offset += 2 + len;
      } else if (type === CONTROL_MSG_TYPE.RESIZE_DISPLAY) {
        if (rem < 5) break;
        notify({
          type,
          width: buf.readUInt16BE(offset + 1),
          height: buf.readUInt16BE(offset + 3),
        });
        offset += 5;
      } else if (type === CONTROL_MSG_TYPE.SCAN_FILE) {
        if (rem < 5) break;
        const len = buf.readUInt32BE(offset + 1);
        if (rem < 5 + len) break;
        notify({ type, path: buf.toString('utf8', offset + 5, offset + 5 + len) });
        offset += 5 + len;
      } else {
        throw new Error(`Unexpected control message type on mock server: ${type}`);
      }
    }

    if (offset > 0) {
      buf = offset === buf.length ? Buffer.alloc(0) : Buffer.from(buf.subarray(offset));
    }
  }

  function waitFor(pred, label = 'control msg', timeoutMs = 4000) {
    const existing = messages.find(pred);
    if (existing) return Promise.resolve(existing);
    return new Promise((resolve, reject) => {
      const timer = setTimeout(() => {
        const idx = waiters.findIndex((w) => w.timer === timer);
        if (idx !== -1) waiters.splice(idx, 1);
        reject(new Error(`Timed out waiting for ${label}. Got: ${JSON.stringify(messages, (_, v) => typeof v === 'bigint' ? v.toString() : v)}`));
      }, timeoutMs);
      waiters.push({ pred, resolve, timer });
    });
  }

  return { messages, push, waitFor };
}

/**
 * Mock TCP scrcpy-server 5.1 implementing tunnel_forward=true socket sequence:
 *   1. video socket: 1B dummy (0x00) + 64B deviceName + 4B codecId + 12B Session Meta + media packets
 *   2. audio socket: 4B codecId (opus) + config + media packet
 *   3. control socket: emits DEVICE_MSG_TYPE_CLIPBOARD + parses client ControlMessages
 */
async function startMockScrcpyServer() {
  const controlCollector = createControlMessageCollector();
  const sockets = [];

  const spsPps = Buffer.from([
    0x00, 0x00, 0x00, 0x01, 0x67, 0x64, 0x00, 0x2a, 0xac, 0xd9,
    0x00, 0x00, 0x00, 0x01, 0x68, 0xee, 0x3c, 0x80,
  ]);
  const idrFrame = Buffer.from([0x00, 0x00, 0x00, 0x01, 0x65, 0x88, 0x84, 0x21, 0xa0]);
  const deltaFrame = Buffer.from([0x00, 0x00, 0x00, 0x01, 0x41, 0x9a, 0x11, 0x22]);
  const opusHead = Buffer.from('OpusHead\x01\x02\x38\x01\x80\xbb\x00\x00\x00\x00\x00', 'binary');
  const opusFrame = Buffer.from([0xfc, 0xff, 0xfe, 0xaa, 0xbb, 0xcc]);
  const mockClipboardText = '来自 Mock 手机的剪贴板 📱';

  let connIndex = 0;
  let videoSocket = null;
  let audioSocket = null;
  let controlSocket = null;

  const server = net.createServer((socket) => {
    sockets.push(socket);
    const idx = connIndex++;

    if (idx === 0) {
      // Video socket: 1B dummy byte immediately, then 64B device name + stream once all sockets connect
      videoSocket = socket;
      socket.write(Buffer.from([0x00]));
    } else if (idx === 1) {
      // Audio socket (no dummy byte)
      audioSocket = socket;
    } else if (idx === 2) {
      // Control socket (no dummy byte)
      controlSocket = socket;
      controlSocket.on('data', (chunk) => controlCollector.push(chunk));

      // Handshake complete: start emitting video, audio, and a device clipboard message
      const deviceNameBuf = Buffer.alloc(64, 0);
      Buffer.from('MockPhone 16 Pro', 'utf8').copy(deviceNameBuf, 0);

      const h264Codec = Buffer.alloc(4);
      h264Codec.writeUInt32BE(CODEC_ID.H264, 0);

      const videoInit = Buffer.concat([
        deviceNameBuf,
        h264Codec,
        buildSessionMeta(1080, 2400, false),
        buildMediaPkt({ config: true, payload: spsPps }),
        buildMediaPkt({ pts: 33333n, keyFrame: true, payload: idrFrame }),
        buildMediaPkt({ pts: 50000n, keyFrame: false, payload: deltaFrame }),
      ]);
      videoSocket.write(videoInit);

      const opusCodec = Buffer.alloc(4);
      opusCodec.writeUInt32BE(CODEC_ID.OPUS, 0);
      const audioInit = Buffer.concat([
        opusCodec,
        buildMediaPkt({ config: true, payload: opusHead }),
        buildMediaPkt({ pts: 20000n, payload: opusFrame }),
      ]);
      audioSocket.write(audioInit);

      // Send DEVICE_MSG_TYPE_CLIPBOARD from mock phone -> client
      const clipBytes = Buffer.from(mockClipboardText, 'utf8');
      const clipMsg = Buffer.alloc(5 + clipBytes.length);
      clipMsg[0] = DEVICE_MSG_TYPE.CLIPBOARD;
      clipMsg.writeUInt32BE(clipBytes.length, 1);
      clipBytes.copy(clipMsg, 5);
      controlSocket.write(clipMsg);
    }
  });

  await new Promise((resolve) => server.listen(0, '127.0.0.1', resolve));
  const { port } = server.address();

  return {
    port,
    spsPps,
    idrFrame,
    deltaFrame,
    opusHead,
    opusFrame,
    mockClipboardText,
    controlCollector,
    sendRotation(width, height) {
      if (videoSocket && !videoSocket.destroyed) {
        videoSocket.write(buildSessionMeta(width, height, true));
      }
    },
    async close() {
      for (const s of sockets) {
        try { s.destroy(); } catch {}
      }
      await new Promise((resolve) => server.close(resolve));
    },
  };
}

test('parseLockStateOutput parses dumpsys trust & window policy outputs accurately', () => {
  assert.deepEqual(parseLockStateOutput('  deviceLocked=1\n'), { locked: true });
  assert.deepEqual(parseLockStateOutput('  deviceLocked=0\n'), { locked: false });
  assert.deepEqual(parseLockStateOutput('  showing=true\n  mIsShowing=false\n'), { locked: true });
  assert.deepEqual(parseLockStateOutput('  mIsShowing=true\n'), { locked: true });
  assert.deepEqual(parseLockStateOutput('  showing=false\n  mIsShowing=false\n'), { locked: false });
  assert.deepEqual(parseLockStateOutput('  deviceLocked=0\n  showing=true\n'), { locked: true });
  assert.deepEqual(parseLockStateOutput('  deviceLocked=1\n  showing=false\n  mIsShowing=false\n'), { locked: true });
  assert.deepEqual(parseLockStateOutput(''), { locked: null });
  assert.deepEqual(parseLockStateOutput('unrelated dumpsys line\n'), { locked: null });
});

test('ScrcpySession _buildServerArgs forwards stay_awake=true only when stayAwake is enabled', () => {
  const withAwake = new ScrcpySession({ serial: 'MOCK123', stayAwake: true });
  const argsOn = withAwake._buildServerArgs('01234567');
  assert.ok(argsOn.includes('stay_awake=true'), 'Expected stay_awake=true in scrcpy-server args');

  const withoutAwake = new ScrcpySession({ serial: 'MOCK123', stayAwake: false });
  const argsOff = withoutAwake._buildServerArgs('01234567');
  assert.ok(!argsOff.includes('stay_awake=true'), 'Did not expect stay_awake=true when stayAwake=false');
});

test('MdnsBrowser parses compressed DNS PTR/SRV/A records for ADB Wireless Debugging', () => {
  // Build a synthetic mDNS response with RFC 1035 compression pointers (0xC0)
  // Header: 12 bytes, QR=1 (0x8400), ANCOUNT=3 (PTR + SRV + A)
  const header = Buffer.alloc(12);
  header.writeUInt16BE(0x8400, 2);
  header.writeUInt16BE(3, 6);

  // Record 1 (offset 12): PTR _adb-tls-connect._tcp.local -> adb-pixel9._adb-tls-connect._tcp.local (compressed!)
  const svcName = encodeDnsName(ADB_CONNECT_SERVICE); // at offset 12
  const ptrMeta = Buffer.alloc(10);
  ptrMeta.writeUInt16BE(12, 0); // TYPE PTR
  ptrMeta.writeUInt16BE(1, 2);  // CLASS IN
  ptrMeta.writeUInt32BE(120, 4); // TTL
  const instLabel = Buffer.from('adb-pixel9', 'utf8');
  // rdata = [len][adb-pixel9][0xC0, 0x0C] (pointer to offset 12)
  const ptrRdata = Buffer.concat([Buffer.from([instLabel.length]), instLabel, Buffer.from([0xc0, 0x0c])]);
  ptrMeta.writeUInt16BE(ptrRdata.length, 8);
  const rec1 = Buffer.concat([svcName, ptrMeta, ptrRdata]);
  const instOffset = 12 + svcName.length + 10; // where adb-pixel9... starts!

  // Record 2: SRV [ptr to instOffset] -> target pixel9.local port 39481
  const srvName = Buffer.from([0xc0, instOffset]);
  const targetName = encodeDnsName('pixel9.local');
  const srvRdata = Buffer.concat([Buffer.from([0, 0, 0, 0, (39481 >> 8) & 0xff, 39481 & 0xff]), targetName]);
  const srvMeta = Buffer.alloc(10);
  srvMeta.writeUInt16BE(33, 0); // TYPE SRV
  srvMeta.writeUInt16BE(1, 2);
  srvMeta.writeUInt32BE(120, 4);
  srvMeta.writeUInt16BE(srvRdata.length, 8);
  const rec2 = Buffer.concat([srvName, srvMeta, srvRdata]);
  const targetOffset = 12 + rec1.length + srvName.length + 10 + 6;

  // Record 3: A [ptr to targetOffset] -> 192.168.1.42
  const aName = Buffer.from([0xc0, targetOffset]);
  const aMeta = Buffer.alloc(10);
  aMeta.writeUInt16BE(1, 0); // TYPE A
  aMeta.writeUInt16BE(1, 2);
  aMeta.writeUInt32BE(120, 4);
  aMeta.writeUInt16BE(4, 8);
  const aRdata = Buffer.from([192, 168, 1, 42]);
  const rec3 = Buffer.concat([aName, aMeta, aRdata]);

  const packet = Buffer.concat([header, rec1, rec2, rec3]);
  const browser = new MdnsBrowser();
  browser.ingestPacket(packet, '192.168.1.42', 10000);

  const services = browser.getServices(10000);
  assert.equal(services.length, 1);
  assert.equal(services[0].type, 'connect');
  assert.equal(services[0].name, 'adb-pixel9');
  assert.equal(services[0].host, 'pixel9.local');
  assert.equal(services[0].port, 39481);
  assert.deepEqual(services[0].addresses, ['192.168.1.42']);

  // Also test pairing service discovery without A record (falls back to senderIp)
  const pairHeader = Buffer.alloc(12);
  pairHeader.writeUInt16BE(0x8400, 2);
  pairHeader.writeUInt16BE(1, 6);
  const pairSrvName = encodeDnsName(`studio-pair.${ADB_PAIRING_SERVICE}`);
  const pairTarget = encodeDnsName('phone.local');
  const pairRdata = Buffer.concat([Buffer.from([0, 0, 0, 0, (41234 >> 8) & 0xff, 41234 & 0xff]), pairTarget]);
  const pairMeta = Buffer.alloc(10);
  pairMeta.writeUInt16BE(33, 0);
  pairMeta.writeUInt16BE(1, 2);
  pairMeta.writeUInt32BE(120, 4);
  pairMeta.writeUInt16BE(pairRdata.length, 8);
  browser.ingestPacket(Buffer.concat([pairHeader, pairSrvName, pairMeta, pairRdata]), '192.168.1.88', 11000);

  const services2 = browser.getServices(11000);
  const pairing = services2.find((s) => s.type === 'pairing');
  assert.ok(pairing, 'Expected pairing service to be discovered');
  assert.equal(pairing.port, 41234);
  assert.deepEqual(pairing.addresses, ['192.168.1.88']);
});

test('HTTP REST API, static assets, WebSocket demo mode, and Mock TCP scrcpy-server 5.1 E2E', async (t) => {
  const { createServer } = await import('../server/index.js');

  const tmpDataDir = path.join(PROJECT_ROOT, 'data', 'tmp', `test-e2e-${process.pid}-${Date.now()}`);
  fs.mkdirSync(tmpDataDir, { recursive: true });

  const srv = createServer({
    host: '127.0.0.1',
    port: 0,
    profilesPath: path.join(tmpDataDir, 'profiles.json'),
    enableMdns: false,
  });

  // Support both { listen() } and raw http.Server / { server, start, close }
  let port;
  if (typeof srv.start === 'function') {
    const info = await srv.start(0, '127.0.0.1');
    port = info?.port ?? srv.server?.address()?.port ?? srv.port;
  } else if (typeof srv.listen === 'function') {
    await new Promise((resolve) => srv.listen(0, '127.0.0.1', resolve));
    port = srv.address().port;
  } else if (srv.server && typeof srv.server.listen === 'function') {
    await new Promise((resolve) => srv.server.listen(0, '127.0.0.1', resolve));
    port = srv.server.address().port;
  } else {
    assert.fail('createServer() did not return a startable server instance');
  }

  const baseUrl = `http://127.0.0.1:${port}`;
  const wsBaseUrl = `ws://127.0.0.1:${port}`;

  t.after(async () => {
    if (typeof srv.close === 'function') {
      await srv.close();
    } else if (typeof srv.stop === 'function') {
      await srv.stop();
    } else if (srv.server && typeof srv.server.close === 'function') {
      await new Promise((resolve) => srv.server.close(resolve));
    }
    fs.rmSync(tmpDataDir, { recursive: true, force: true });
  });

  // 1. REST API endpoints
  await t.test('GET /api/health, /api/devices, /api/mdns, /api/profiles', async () => {
    const healthRes = await fetch(`${baseUrl}/api/health`);
    assert.equal(healthRes.status, 200);
    const health = await healthRes.json();
    assert.equal(health.ok, true);
    assert.equal(typeof health.version, 'string');
    assert.equal(typeof health.adbAvailable, 'boolean');
    assert.equal(typeof health.adbVersion, 'string');
    assert.equal(typeof health.scrcpyServerAvailable, 'boolean');
    assert.equal(health.scrcpyVersion, '5.1');
    assert.ok(Array.isArray(health.localIps));
    assert.equal(typeof health.vpnDetected, 'boolean');
    assert.equal(typeof health.activeSessions, 'number');

    const devRes = await fetch(`${baseUrl}/api/devices`);
    assert.equal(devRes.status, 200);
    const devs = await devRes.json();
    assert.equal(devs.ok, true);
    assert.ok(Array.isArray(devs.devices));

    const mdnsRes = await fetch(`${baseUrl}/api/mdns`);
    assert.equal(mdnsRes.status, 200);
    const mdns = await mdnsRes.json();
    assert.equal(mdns.ok, true);
    assert.ok(Array.isArray(mdns.services));

    const profRes = await fetch(`${baseUrl}/api/profiles`);
    assert.equal(profRes.status, 200);
    const profs = await profRes.json();
    assert.equal(profs.ok, true);
    assert.ok(Array.isArray(profs.profiles));

    // Profile CRUD via REST API (PUT + DELETE + 404)
    const created = await srv.profiles.upsert({
      serial: '192.168.1.99:5555',
      host: '192.168.1.99',
      port: 5555,
      name: '测试手机',
      model: 'Pixel 9',
    });
    const putRes = await fetch(`${baseUrl}/api/profiles/${encodeURIComponent(created.id)}`, {
      method: 'PUT',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ name: '我的主力机', preferences: { maxFps: 90, turnScreenOff: true } }),
    });
    assert.equal(putRes.status, 200);
    const putJson = await putRes.json();
    assert.equal(putJson.ok, true);
    assert.equal(putJson.profile.name, '我的主力机');
    assert.equal(putJson.profile.preferences.maxFps, 90);
    assert.equal(putJson.profile.preferences.turnScreenOff, true);

    const delRes = await fetch(`${baseUrl}/api/profiles/${encodeURIComponent(created.id)}`, {
      method: 'DELETE',
    });
    assert.equal(delRes.status, 200);
    const delJson = await delRes.json();
    assert.equal(delJson.ok, true);

    const delAgain = await fetch(`${baseUrl}/api/profiles/${encodeURIComponent(created.id)}`, {
      method: 'DELETE',
    });
    assert.equal(delAgain.status, 404);
  });

  // 2. Static file serving
  await t.test('static serving for /, /manifest.json, /js/engine/index.js, /js/ui/app.js', async () => {
    const checks = [
      { url: '/', ct: /text\/html/ },
      { url: '/manifest.json', ct: /application\/(?:manifest\+)?json/ },
      { url: '/js/engine/index.js', ct: /javascript/ },
      { url: '/js/ui/app.js', ct: /javascript/ },
    ];
    for (const c of checks) {
      const res = await fetch(`${baseUrl}${c.url}`);
      assert.equal(res.status, 200, `Expected 200 for ${c.url}`);
      const contentType = res.headers.get('content-type') || '';
      assert.match(contentType, c.ct, `Unexpected Content-Type "${contentType}" for ${c.url}`);
      const body = await res.text();
      assert.ok(body.length > 0, `Empty body for ${c.url}`);
    }
  });

  // 3. WebSocket mode=demo end-to-end
  await t.test('WebSocket mode=demo streams meta/stats, handles ping, rotate, and clipboard echo', async () => {
    // Pass turnScreenOff=1 to verify DemoSession still opens with screen ON (turnScreenOff is physical-only)
    const ws = new WebSocket(`${wsBaseUrl}/ws/session?mode=demo&turnScreenOff=1`);
    const rec = createWsRecorder(ws);

    await new Promise((resolve, reject) => {
      ws.once('open', resolve);
      ws.once('error', reject);
    });

    const videoMeta = await rec.waitFor((f) => f.tag === 0x01, 'initial 0x01 Video Meta');
    assert.equal(videoMeta.json.codec, 'demo');
    assert.ok(videoMeta.json.width > 0 && videoMeta.json.height > 0);
    const origW = videoMeta.json.width;
    const origH = videoMeta.json.height;

    const audioMeta = await rec.waitFor((f) => f.tag === 0x03, '0x03 Audio Meta');
    assert.equal(audioMeta.json.sampleRate, 48000);
    assert.equal(audioMeta.json.channels, 2);

    const stats = await rec.waitFor((f) => f.tag === 0x05 && f.json?.type === 'stats', '0x05 stats');
    assert.equal(stats.json.mode, 'demo');
    assert.equal(stats.json.screenPower, true, 'Demo mode must start with screenPower=true even if turnScreenOff=1');
    assert.equal(stats.json.locked, false, 'Demo mode stats should include locked: false');
    assert.ok(stats.json.fps > 0, 'Demo mode initial stats should report fps > 0');

    // swipe_up action in demo mode succeeds cleanly
    ws.send(JSON.stringify({ type: 'action', name: 'swipe_up' }));

    // Ping -> Pong
    const pingTs = Date.now();
    ws.send(JSON.stringify({ type: 'ping', t: pingTs }));
    const pong = await rec.waitFor((f) => f.tag === 0x05 && f.json?.type === 'pong', '0x05 pong');
    assert.equal(pong.json.t, pingTs);

    // Rotate -> updated 0x01 Video Meta with swapped dimensions
    ws.send(JSON.stringify({ type: 'action', name: 'rotate' }));
    const rotatedMeta = await rec.waitFor(
      (f) => f.tag === 0x01 && f.json.width === origH && f.json.height === origW,
      'rotated 0x01 Video Meta',
    );
    assert.equal(rotatedMeta.json.width, origH);
    assert.equal(rotatedMeta.json.height, origW);

    // Clipboard -> echo
    const sampleClip = 'PICO 演示模式剪贴板测试 🎉';
    ws.send(JSON.stringify({ type: 'clipboard', text: sampleClip }));
    const clipEcho = await rec.waitFor(
      (f) => f.tag === 0x05 && f.json?.type === 'clipboard' && f.json?.text === sampleClip,
      '0x05 clipboard echo',
    );
    assert.equal(clipEcho.json.text, sampleClip);

    ws.close();
    await new Promise((resolve) => ws.once('close', resolve));
  });

  // 4. Full Live WebSocket Binary Pipeline against Mock TCP scrcpy-server 5.1!
  await t.test('WebSocket live pipeline against Mock TCP scrcpy-server 5.1', async () => {
    const mock = await startMockScrcpyServer();
    try {
      const wsUrl = `${wsBaseUrl}/ws/session?mode=live&serial=mock-pixel&mockPort=${mock.port}&audio=1&audioCodec=opus&videoCodec=h264&turnScreenOff=0&stayAwake=1`;
      const ws = new WebSocket(wsUrl);
      const rec = createWsRecorder(ws);

      await new Promise((resolve, reject) => {
        ws.once('open', resolve);
        ws.once('error', reject);
      });

      // Verify stayAwake=1 query param forwarded to ScrcpySession
      const activeEntry = [...srv.activeSessions].find((s) => s.session?.serial === 'mock-pixel');
      assert.ok(activeEntry, 'Expected active live session in srv.activeSessions');
      assert.equal(activeEntry.session.options.stayAwake, true, 'stayAwake=1 must forward to ScrcpySession');

      // Verify 0x01 Video Meta
      const vMeta = await rec.waitFor((f) => f.tag === 0x01, 'live 0x01 Video Meta');
      assert.equal(vMeta.json.deviceName, 'MockPhone 16 Pro');
      assert.equal(vMeta.json.codec, 'h264');
      assert.equal(vMeta.json.width, 1080);
      assert.equal(vMeta.json.height, 2400);

      // Verify 0x02 Video Keyframe (with SPS/PPS prepended!) and Delta Frame
      const keyFrame = await rec.waitFor((f) => f.tag === 0x02 && f.isKeyFrame, 'live 0x02 keyframe');
      assert.equal(keyFrame.ptsUs, 33333n);
      assert.deepEqual(keyFrame.payload, Buffer.concat([mock.spsPps, mock.idrFrame]));

      const deltaFrame = await rec.waitFor(
        (f) => f.tag === 0x02 && !f.isConfig && !f.isKeyFrame,
        'live 0x02 delta frame',
      );
      assert.equal(deltaFrame.ptsUs, 50000n);
      assert.deepEqual(deltaFrame.payload, mock.deltaFrame);

      // Verify 0x03 Audio Meta & 0x04 Audio Packet
      const aMeta = await rec.waitFor((f) => f.tag === 0x03, 'live 0x03 Audio Meta');
      assert.equal(aMeta.json.codec, 'opus');
      assert.equal(aMeta.json.sampleRate, 48000);
      assert.equal(aMeta.json.channels, 2);

      const aPkt = await rec.waitFor((f) => f.tag === 0x04 && !f.isConfig, 'live 0x04 audio packet');
      assert.equal(aPkt.ptsUs, 20000n);
      assert.deepEqual(aPkt.payload, mock.opusFrame);

      // Verify 0x05 Device Clipboard received from mock phone
      const devClip = await rec.waitFor(
        (f) => f.tag === 0x05 && f.json?.type === 'clipboard',
        'live 0x05 device clipboard',
      );
      assert.equal(devClip.json.text, mock.mockClipboardText);

      // Verify mid-stream rotation Session Meta propagates to WS client
      mock.sendRotation(2400, 1080);
      const rotMeta = await rec.waitFor(
        (f) => f.tag === 0x01 && f.json.width === 2400 && f.json.height === 1080,
        'live rotated 0x01 Video Meta',
      );
      assert.equal(rotMeta.json.clientResized, true);

      // Verify Client -> Server -> Mock Control Socket binary protocol:
      // a) INJECT_TOUCH_EVENT
      ws.send(JSON.stringify({
        type: 'touch',
        action: 'down',
        pointerId: -2,
        x: 540,
        y: 1200,
        width: 1080,
        height: 2400,
        pressure: 1,
      }));
      const touchMsg = await mock.controlCollector.waitFor(
        (m) => m.type === CONTROL_MSG_TYPE.INJECT_TOUCH_EVENT,
        'INJECT_TOUCH_EVENT',
      );
      assert.equal(touchMsg.action, 0);
      assert.equal(touchMsg.pointerId, POINTER_ID_GENERIC_FINGER);
      assert.equal(touchMsg.x, 540);
      assert.equal(touchMsg.y, 1200);
      assert.equal(touchMsg.width, 1080);
      assert.equal(touchMsg.height, 2400);
      assert.equal(touchMsg.pressure, 0xffff);

      // b) SET_CLIPBOARD
      ws.send(JSON.stringify({
        type: 'clipboard',
        text: '同步到手机端 ✨',
        paste: true,
      }));
      const clipSent = await mock.controlCollector.waitFor(
        (m) => m.type === CONTROL_MSG_TYPE.SET_CLIPBOARD && m.text === '同步到手机端 ✨',
        'SET_CLIPBOARD',
      );
      assert.equal(clipSent.paste, true);

      // c) Unicode text -> automatically uses SET_CLIPBOARD with paste=true!
      ws.send(JSON.stringify({ type: 'text', text: '中文输入测试' }));
      const cjkText = await mock.controlCollector.waitFor(
        (m) => m.type === CONTROL_MSG_TYPE.SET_CLIPBOARD && m.text === '中文输入测试',
        'SET_CLIPBOARD for Chinese text',
      );
      assert.equal(cjkText.paste, true);

      // d) Pure ASCII text -> uses INJECT_TEXT
      ws.send(JSON.stringify({ type: 'text', text: 'HelloVR' }));
      const asciiText = await mock.controlCollector.waitFor(
        (m) => m.type === CONTROL_MSG_TYPE.INJECT_TEXT && m.text === 'HelloVR',
        'INJECT_TEXT for ASCII text',
      );
      assert.equal(asciiText.text, 'HelloVR');

      // e) SET_DISPLAY_POWER (screen_off & screen_on)
      ws.send(JSON.stringify({ type: 'action', name: 'screen_off' }));
      const powerOff = await mock.controlCollector.waitFor(
        (m) => m.type === CONTROL_MSG_TYPE.SET_DISPLAY_POWER && m.on === false,
        'SET_DISPLAY_POWER(false)',
      );
      assert.equal(powerOff.on, false);

      ws.send(JSON.stringify({ type: 'action', name: 'screen_on' }));
      const powerOn = await mock.controlCollector.waitFor(
        (m) => m.type === CONTROL_MSG_TYPE.SET_DISPLAY_POWER && m.on === true,
        'SET_DISPLAY_POWER(true)',
      );
      assert.equal(powerOn.on, true);

      // f) swipe_up -> smooth 10-packet INJECT_TOUCH_EVENT sequence (down -> 8 interpolated moves -> up)
      // Current dimensions after mid-stream rotation above are 2400x1080
      const swipeStartIndex = mock.controlCollector.messages.length;
      ws.send(JSON.stringify({ type: 'action', name: 'swipe_up' }));
      await mock.controlCollector.waitFor(
        () => mock.controlCollector.messages.slice(swipeStartIndex).filter((m) => m.type === CONTROL_MSG_TYPE.INJECT_TOUCH_EVENT).length >= 10,
        'swipe_up 10-packet touch sequence',
      );
      const swipeTouches = mock.controlCollector.messages
        .slice(swipeStartIndex)
        .filter((m) => m.type === CONTROL_MSG_TYPE.INJECT_TOUCH_EVENT);
      assert.equal(swipeTouches.length, 10, 'swipe_up must emit down + 8 moves + up (10 touch events)');
      const expectedW = 2400;
      const expectedH = 1080;
      const expectedX = Math.round(expectedW * 0.5);
      const expectedStartY = Math.round(expectedH * 0.86);
      const expectedEndY = Math.round(expectedH * 0.28);

      // First packet: ACTION_DOWN at (50% w, 86% h)
      assert.equal(swipeTouches[0].action, 0);
      assert.equal(swipeTouches[0].pointerId, POINTER_ID_GENERIC_FINGER);
      assert.equal(swipeTouches[0].x, expectedX);
      assert.equal(swipeTouches[0].y, expectedStartY);
      assert.equal(swipeTouches[0].pressure, 0xffff);

      // Middle 8 packets: ACTION_MOVE monotonically decreasing Y
      for (let i = 1; i <= 8; i++) {
        assert.equal(swipeTouches[i].action, 2, `swipe_up step ${i} must be ACTION_MOVE`);
        assert.equal(swipeTouches[i].pointerId, POINTER_ID_GENERIC_FINGER);
        assert.equal(swipeTouches[i].x, expectedX);
        assert.ok(swipeTouches[i].y < swipeTouches[i - 1].y, `swipe_up step ${i} Y should move upward`);
        assert.equal(swipeTouches[i].pressure, 0xffff);
      }

      // Final packet: ACTION_UP at (50% w, 28% h) with pressure 0
      assert.equal(swipeTouches[9].action, 1);
      assert.equal(swipeTouches[9].pointerId, POINTER_ID_GENERIC_FINGER);
      assert.equal(swipeTouches[9].x, expectedX);
      assert.equal(swipeTouches[9].y, expectedEndY);
      assert.equal(swipeTouches[9].pressure, 0x0000);

      ws.close();
      await new Promise((resolve) => ws.once('close', resolve));
    } finally {
      await mock.close();
    }
  });
});
