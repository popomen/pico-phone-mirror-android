import { WebSocket, WebSocketServer } from 'ws';
import { DemoSession } from './demo-session.js';
import { ScrcpySession } from './scrcpy-session.js';

export const WS_CHANNEL = Object.freeze({
  VIDEO_META: 0x01,
  VIDEO_PACKET: 0x02,
  AUDIO_META: 0x03,
  AUDIO_PACKET: 0x04,
  CONTROL: 0x05,
});

export function encodeJsonFrame(channel, payload) {
  const jsonBuf = Buffer.from(JSON.stringify(payload), 'utf8');
  const frame = Buffer.allocUnsafe(1 + jsonBuf.length);
  frame[0] = channel;
  jsonBuf.copy(frame, 1);
  return frame;
}

export function encodeVideoMetaFrame(meta) {
  return encodeJsonFrame(WS_CHANNEL.VIDEO_META, meta);
}

export function encodeVideoPacketFrame({ isConfig = false, isKeyFrame = false, pts = 0n, data }) {
  const payload = Buffer.isBuffer(data) ? data : Buffer.from(data);
  const frame = Buffer.allocUnsafe(10 + payload.length);
  frame[0] = WS_CHANNEL.VIDEO_PACKET;
  frame[1] = (isConfig ? 1 : 0) | (isKeyFrame ? 2 : 0);
  frame.writeBigUInt64BE(BigInt.asUintN(64, BigInt(pts ?? 0n)), 2);
  payload.copy(frame, 10);
  return frame;
}

export function encodeAudioMetaFrame(meta) {
  return encodeJsonFrame(WS_CHANNEL.AUDIO_META, meta);
}

export function encodeAudioPacketFrame({ isConfig = false, pts = 0n, data }) {
  const payload = Buffer.isBuffer(data) ? data : Buffer.from(data);
  const frame = Buffer.allocUnsafe(10 + payload.length);
  frame[0] = WS_CHANNEL.AUDIO_PACKET;
  frame[1] = isConfig ? 1 : 0;
  frame.writeBigUInt64BE(BigInt.asUintN(64, BigInt(pts ?? 0n)), 2);
  payload.copy(frame, 10);
  return frame;
}

export function encodeControlFrame(event) {
  return encodeJsonFrame(WS_CHANNEL.CONTROL, event);
}

function parseBoolParam(val, defaultValue) {
  if (val === null || val === undefined || val === '') return defaultValue;
  const s = String(val).toLowerCase();
  if (s === '1' || s === 'true' || s === 'yes') return true;
  if (s === '0' || s === 'false' || s === 'no') return false;
  return defaultValue;
}

function parseIntParam(val, defaultValue) {
  if (val === null || val === undefined || val === '') return defaultValue;
  const n = Number(val);
  return Number.isFinite(n) ? Math.round(n) : defaultValue;
}

const BACKPRESSURE_DROP_BYTES = 4 * 1024 * 1024;

export function attachWebSocketBridge(httpServer, options = {}) {
  const wss = new WebSocketServer({ noServer: true });
  const activeSessions = new Set();

  function sendBinary(ws, frame) {
    if (ws.readyState === WebSocket.OPEN) {
      ws.send(frame, { binary: true }, () => {
        // Ignore transient write errors on closing sockets
      });
    }
  }

  function getActiveSessionBySerial(serial) {
    for (const entry of activeSessions) {
      if (entry.session && entry.session.serial === serial) {
        return entry.session;
      }
    }
    return null;
  }

  httpServer.on('upgrade', (req, socket, head) => {
    let url;
    try {
      url = new URL(req.url || '/', 'http://127.0.0.1');
    } catch {
      socket.write('HTTP/1.1 400 Bad Request\r\n\r\n');
      socket.destroy();
      return;
    }

    if (url.pathname !== '/ws/session') {
      socket.write('HTTP/1.1 404 Not Found\r\n\r\n');
      socket.destroy();
      return;
    }

    wss.handleUpgrade(req, socket, head, (ws) => {
      wss.emit('connection', ws, req, url);
    });
  });

  wss.on('connection', (ws, _req, url) => {
    const params = url.searchParams;
    const mode = params.get('mode') === 'demo' ? 'demo' : 'live';
    const serial = (params.get('serial') || '').trim();
    const queryMockPort = parseIntParam(params.get('mockPort'), 0);
    const mockServerPort = queryMockPort > 0 && queryMockPort <= 65535
      ? queryMockPort
      : (options.mockServerPort || 0);

    const sessionConfig = {
      mode,
      serial,
      maxSize: parseIntParam(params.get('maxSize'), 1280),
      maxFps: parseIntParam(params.get('maxFps'), 60),
      bitRate: parseIntParam(params.get('bitRate'), 8000000),
      audio: parseBoolParam(params.get('audio'), true),
      audioCodec: params.get('audioCodec') || 'opus',
      videoCodec: params.get('videoCodec') || 'h264',
      turnScreenOff: parseBoolParam(params.get('turnScreenOff'), false),
      powerOffOnClose: parseBoolParam(params.get('powerOffOnClose'), false),
      stayAwake: parseBoolParam(params.get('stayAwake'), false),
      newDisplay: (params.get('newDisplay') || '').trim(),
      mockServerPort,
      mockServerHost: options.mockServerHost || '127.0.0.1',
    };

    if (mode === 'live' && !serial && !mockServerPort && !options.sessionFactory) {
      sendBinary(ws, encodeControlFrame({
        type: 'error',
        message: '缺少设备序列号 (serial)',
        fatal: true,
      }));
      sendBinary(ws, encodeControlFrame({
        type: 'status',
        state: 'error',
        message: '缺少设备序列号 (serial)',
      }));
      ws.close(1008, 'Missing serial');
      return;
    }

    let session;
    if (typeof options.sessionFactory === 'function') {
      session = options.sessionFactory(sessionConfig);
    } else if (mode === 'demo') {
      session = new DemoSession(sessionConfig);
    } else {
      session = new ScrcpySession(sessionConfig);
    }

    const record = { ws, session, mode };
    activeSessions.add(record);

    let awaitingKeyframeAfterDrop = false;
    let cleanedUp = false;

    const cleanup = async () => {
      if (cleanedUp) return;
      cleanedUp = true;
      activeSessions.delete(record);
      try {
        await session.close();
      } catch {
        // Ignore cleanup errors
      }
      if (ws.readyState === WebSocket.OPEN || ws.readyState === WebSocket.CONNECTING) {
        try {
          ws.close(1000);
        } catch {
          // Ignore
        }
      }
    };

    session.on('status', (ev) => {
      sendBinary(ws, encodeControlFrame({ type: 'status', ...ev }));
    });

    session.on('video_meta', (meta) => {
      awaitingKeyframeAfterDrop = false;
      sendBinary(ws, encodeVideoMetaFrame(meta));
    });

    session.on('video_packet', (pkt) => {
      if (ws.readyState !== WebSocket.OPEN) return;

      if (pkt.isConfig || pkt.isKeyFrame) {
        awaitingKeyframeAfterDrop = false;
      } else if (awaitingKeyframeAfterDrop) {
        return;
      } else if (ws.bufferedAmount > BACKPRESSURE_DROP_BYTES) {
        awaitingKeyframeAfterDrop = true;
        return;
      }

      sendBinary(ws, encodeVideoPacketFrame(pkt));
    });

    session.on('audio_meta', (meta) => {
      sendBinary(ws, encodeAudioMetaFrame(meta));
    });

    session.on('audio_packet', (pkt) => {
      if (ws.readyState !== WebSocket.OPEN) return;
      if (!pkt.isConfig && ws.bufferedAmount > BACKPRESSURE_DROP_BYTES) {
        return;
      }
      sendBinary(ws, encodeAudioPacketFrame(pkt));
    });

    session.on('clipboard', (ev) => {
      sendBinary(ws, encodeControlFrame({ type: 'clipboard', text: ev.text }));
    });

    session.on('ack_clipboard', (ev) => {
      sendBinary(ws, encodeControlFrame({ type: 'ack_clipboard', sequence: ev.sequence }));
    });

    session.on('stats', (stats) => {
      sendBinary(ws, encodeControlFrame({ type: 'stats', ...stats }));
    });

    session.on('error', (ev) => {
      const message = typeof ev === 'string' ? ev : (ev?.message || '会话错误');
      const fatal = Boolean(ev?.fatal);
      sendBinary(ws, encodeControlFrame({ type: 'error', message, fatal }));
      if (fatal) {
        sendBinary(ws, encodeControlFrame({ type: 'status', state: 'error', message }));
      }
    });

    session.on('close', () => {
      cleanup();
    });

    ws.on('message', (rawData) => {
      let msg;
      try {
        const text = typeof rawData === 'string' ? rawData : rawData.toString('utf8');
        msg = JSON.parse(text);
      } catch {
        return;
      }
      if (!msg || typeof msg !== 'object') return;

      switch (msg.type) {
        case 'ping':
          sendBinary(ws, encodeControlFrame({ type: 'pong', t: msg.t }));
          break;
        case 'touch':
          session.sendTouch(msg);
          break;
        case 'scroll':
          session.sendScroll(msg);
          break;
        case 'key':
          session.sendKey(msg);
          break;
        case 'text':
          if (typeof msg.text === 'string') {
            session.sendText(msg.text);
          }
          break;
        case 'clipboard':
          if (typeof msg.text === 'string') {
            session.sendClipboard(msg.text, Boolean(msg.paste));
          }
          break;
        case 'action':
          if (typeof msg.name === 'string') {
            session.sendAction(msg.name);
          }
          break;
        case 'start_app':
          if (typeof msg.name === 'string') {
            session.startApp(msg.name);
          }
          break;
        case 'resize_display':
          session.resizeDisplay(msg.width, msg.height);
          break;
        default:
          break;
      }
    });

    ws.on('close', () => {
      cleanup();
    });

    ws.on('error', () => {
      cleanup();
    });

    Promise.resolve()
      .then(() => session.start())
      .catch((err) => {
        const message = err?.message || '启动投屏会话失败';
        sendBinary(ws, encodeControlFrame({ type: 'error', message, fatal: true }));
        sendBinary(ws, encodeControlFrame({ type: 'status', state: 'error', message }));
        cleanup();
      });
  });

  async function closeAll() {
    const entries = [...activeSessions];
    activeSessions.clear();
    await Promise.allSettled(
      entries.map(async ({ ws, session }) => {
        try {
          await session.close();
        } catch {
          // Ignore
        }
        try {
          ws.terminate();
        } catch {
          // Ignore
        }
      })
    );
    await new Promise((resolve) => wss.close(() => resolve()));
  }

  return {
    wss,
    activeSessions,
    getActiveSessionBySerial,
    closeAll,
  };
}
