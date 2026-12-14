import crypto from 'node:crypto';
import fs from 'node:fs';
import fsp from 'node:fs/promises';
import http from 'node:http';
import path from 'node:path';
import { fileURLToPath, pathToFileURL } from 'node:url';
import * as adb from './adb.js';
import { MdnsBrowser } from './mdns.js';
import { ProfileStore } from './profiles.js';
import { attachWebSocketBridge } from './ws-bridge.js';

const __dirname = path.dirname(fileURLToPath(import.meta.url));
const DEFAULT_WEB_DIR = path.resolve(__dirname, '..', 'web');

const MAX_JSON_BODY_BYTES = 16 * 1024 * 1024; // 16 MiB (allows base64 file uploads)
const MAX_UPLOAD_BODY_BYTES = 200 * 1024 * 1024; // 200 MiB raw binary upload

const MIME_TYPES = Object.freeze({
  '.html': 'text/html; charset=utf-8',
  '.htm': 'text/html; charset=utf-8',
  '.js': 'application/javascript; charset=utf-8',
  '.mjs': 'application/javascript; charset=utf-8',
  '.css': 'text/css; charset=utf-8',
  '.json': 'application/json; charset=utf-8',
  '.webmanifest': 'application/manifest+json; charset=utf-8',
  '.svg': 'image/svg+xml',
  '.png': 'image/png',
  '.jpg': 'image/jpeg',
  '.jpeg': 'image/jpeg',
  '.webp': 'image/webp',
  '.ico': 'image/x-icon',
  '.woff2': 'font/woff2',
  '.wasm': 'application/wasm',
  '.txt': 'text/plain; charset=utf-8',
});

const NO_CACHE_EXTS = new Set(['.html', '.htm', '.js', '.mjs', '.css', '.json', '.webmanifest']);

function sendJson(res, statusCode, payload) {
  const body = JSON.stringify(payload);
  res.writeHead(statusCode, {
    'Content-Type': 'application/json; charset=utf-8',
    'Cache-Control': 'no-store',
    'Content-Length': Buffer.byteLength(body),
  });
  res.end(body);
}

function readRawBody(req, maxBytes) {
  return new Promise((resolve, reject) => {
    const chunks = [];
    let total = 0;
    let settled = false;

    req.on('data', (chunk) => {
      if (settled) return;
      total += chunk.length;
      if (total > maxBytes) {
        settled = true;
        const err = new Error(`请求体超过最大限制 (${Math.round(maxBytes / (1024 * 1024))} MB)`);
        err.statusCode = 413;
        reject(err);
        req.resume();
        return;
      }
      chunks.push(chunk);
    });

    req.on('end', () => {
      if (settled) return;
      settled = true;
      resolve(chunks.length === 1 ? chunks[0] : Buffer.concat(chunks));
    });

    req.on('error', (err) => {
      if (settled) return;
      settled = true;
      reject(err);
    });
  });
}

async function readJsonBody(req, maxBytes = MAX_JSON_BODY_BYTES) {
  const raw = await readRawBody(req, maxBytes);
  if (!raw || raw.length === 0) {
    return {};
  }
  try {
    return JSON.parse(raw.toString('utf8'));
  } catch {
    const err = new Error('无效的 JSON 请求体');
    err.statusCode = 400;
    throw err;
  }
}

function safeDecodeURIComponent(str) {
  try {
    return decodeURIComponent(str);
  } catch {
    const err = new Error('无效的 URL 编码参数');
    err.statusCode = 400;
    throw err;
  }
}

async function serveStatic(req, res, webDir, pathname) {
  let decodedPath;
  try {
    decodedPath = decodeURIComponent(pathname);
  } catch {
    res.writeHead(400, { 'Content-Type': 'text/plain; charset=utf-8' });
    res.end('Bad Request');
    return;
  }

  if (decodedPath.includes('\0')) {
    res.writeHead(400, { 'Content-Type': 'text/plain; charset=utf-8' });
    res.end('Bad Request');
    return;
  }

  let relPath = decodedPath === '/' ? 'index.html' : decodedPath.replace(/^\/+/, '');
  const resolvedRoot = path.resolve(webDir);
  let targetPath = path.resolve(resolvedRoot, relPath);

  // Prevent directory traversal outside webDir
  if (targetPath !== resolvedRoot && !targetPath.startsWith(resolvedRoot + path.sep)) {
    res.writeHead(403, { 'Content-Type': 'text/plain; charset=utf-8' });
    res.end('Forbidden');
    return;
  }

  try {
    let stat = await fsp.stat(targetPath);
    if (stat.isDirectory()) {
      targetPath = path.join(targetPath, 'index.html');
      stat = await fsp.stat(targetPath);
    }

    const ext = path.extname(targetPath).toLowerCase();
    const contentType = MIME_TYPES[ext] || 'application/octet-stream';
    const headers = {
      'Content-Type': contentType,
      'Content-Length': stat.size,
      'Cache-Control': NO_CACHE_EXTS.has(ext) ? 'no-store, no-cache, must-revalidate' : 'public, max-age=3600',
    };

    if (req.method === 'HEAD') {
      res.writeHead(200, headers);
      res.end();
      return;
    }

    res.writeHead(200, headers);
    const stream = fs.createReadStream(targetPath);
    stream.on('error', () => {
      if (!res.headersSent) {
        res.writeHead(500, { 'Content-Type': 'text/plain; charset=utf-8' });
      }
      res.end();
    });
    stream.pipe(res);
  } catch (err) {
    if (err?.code === 'ENOENT' || err?.code === 'ENOTDIR') {
      res.writeHead(404, { 'Content-Type': 'text/plain; charset=utf-8' });
      res.end('Not Found');
      return;
    }
    res.writeHead(500, { 'Content-Type': 'text/plain; charset=utf-8' });
    res.end('Internal Server Error');
  }
}

export function createServer(options = {}) {
  const host = options.host || process.env.HOST || '127.0.0.1';
  const port = options.port !== undefined ? Number(options.port) : (Number(process.env.PORT) || 8787);
  const webDir = options.webDir || DEFAULT_WEB_DIR;
  const profiles = options.profiles || new ProfileStore({ filePath: options.profilesPath });
  const enableMdns = options.enableMdns !== false;
  const mdns = options.mdns || new MdnsBrowser();

  let bridge;

  async function handleApi(req, res, url) {
    const method = req.method || 'GET';
    const pathname = url.pathname;

    // GET /api/health
    if (method === 'GET' && pathname === '/api/health') {
      const health = await adb.checkHealth(bridge.activeSessions.size);
      sendJson(res, 200, health);
      return;
    }

    // GET /api/devices
    if (method === 'GET' && pathname === '/api/devices') {
      const devices = await adb.listDevices({ enrich: true });
      const enriched = devices.map((dev) => {
        const hostPart = dev.serial.includes(':') ? dev.serial.split(':')[0] : '';
        const saved =
          profiles.findBySerial(dev.serial) || (hostPart ? profiles.findByHost(hostPart) : null);
        return saved ? { ...dev, savedProfileId: saved.id } : dev;
      });
      sendJson(res, 200, { ok: true, devices: enriched });
      return;
    }

    // GET /api/mdns
    if (method === 'GET' && pathname === '/api/mdns') {
      sendJson(res, 200, { ok: true, services: mdns.getServices() });
      return;
    }

    // POST /api/mdns/refresh
    if (method === 'POST' && pathname === '/api/mdns/refresh') {
      const services = await mdns.refresh(400);
      sendJson(res, 200, { ok: true, services });
      return;
    }

    // POST /api/pair
    if (method === 'POST' && pathname === '/api/pair') {
      const body = await readJsonBody(req);
      const result = await adb.pair(body.host, body.port, body.code);
      sendJson(res, 200, result);
      return;
    }

    // POST /api/connect
    if (method === 'POST' && pathname === '/api/connect') {
      const body = await readJsonBody(req);
      const { serial, message } = await adb.connect(body.host, body.port);

      let device = {
        serial,
        state: 'device',
        transport: 'wifi',
        model: '',
        product: '',
        device: '',
      };
      try {
        const list = await adb.listDevices({ enrich: false });
        const matched = list.find((d) => d.serial === serial);
        if (matched) {
          device = matched;
        }
      } catch {
        // Best effort
      }

      const cleanHost = adb.validateHost(body.host);
      const cleanPort = adb.validatePort(body.port);
      const profile = await profiles.upsert({
        serial,
        host: cleanHost,
        port: cleanPort,
        name: body.alias || device.model || cleanHost,
        model: device.model || '',
        lastConnectedAt: Date.now(),
      });
      device.savedProfileId = profile.id;

      sendJson(res, 200, { ok: true, serial, message, device, profile });
      return;
    }

    // POST /api/disconnect
    if (method === 'POST' && pathname === '/api/disconnect') {
      const body = await readJsonBody(req);
      await adb.disconnect(body.serial);
      sendJson(res, 200, { ok: true });
      return;
    }

    // GET /api/profiles
    if (method === 'GET' && pathname === '/api/profiles') {
      sendJson(res, 200, { ok: true, profiles: profiles.list() });
      return;
    }

    // PUT / DELETE /api/profiles/:id
    const profileMatch = pathname.match(/^\/api\/profiles\/([^/]+)$/);
    if (profileMatch) {
      const id = safeDecodeURIComponent(profileMatch[1]);
      if (method === 'PUT') {
        const body = await readJsonBody(req);
        const updated = await profiles.update(id, {
          name: body.name,
          model: body.model,
          preferences: body.preferences,
        });
        if (!updated) {
          sendJson(res, 404, { ok: false, error: '未找到对应的设备配置', code: 'NOT_FOUND' });
          return;
        }
        sendJson(res, 200, { ok: true, profile: updated });
        return;
      }
      if (method === 'DELETE') {
        const removed = await profiles.remove(id);
        if (!removed) {
          sendJson(res, 404, { ok: false, error: '未找到对应的设备配置', code: 'NOT_FOUND' });
          return;
        }
        sendJson(res, 200, { ok: true });
        return;
      }
    }

    // /api/devices/:serial/(tcpip|push|info)
    const deviceActionMatch = pathname.match(/^\/api\/devices\/([^/]+)\/(tcpip|push|info)$/);
    if (deviceActionMatch) {
      const serial = safeDecodeURIComponent(deviceActionMatch[1]);
      const action = deviceActionMatch[2];

      if (action === 'info' && method === 'GET') {
        const info = await adb.getDeviceInfo(serial);
        sendJson(res, 200, { ok: true, ...info });
        return;
      }

      if (action === 'tcpip' && method === 'POST') {
        const body = await readJsonBody(req);
        const tcpPort = body.port !== undefined ? body.port : 5555;
        const result = await adb.enableTcpip(serial, tcpPort);
        if (result.ip) {
          await profiles.upsert({
            serial: result.serial,
            host: result.ip,
            port: result.port,
            lastConnectedAt: Date.now(),
          });
        }
        sendJson(res, 200, { ok: true, ...result });
        return;
      }

      if (action === 'push' && method === 'POST') {
        const contentType = String(req.headers['content-type'] || '').toLowerCase();
        let filename = 'upload.bin';
        let fileBuffer;

        if (contentType.includes('application/json')) {
          const body = await readJsonBody(req, MAX_JSON_BODY_BYTES);
          filename = body.filename || 'upload.bin';
          if (typeof body.base64 !== 'string') {
            sendJson(res, 400, { ok: false, error: '缺少 base64 文件内容', code: 'BAD_REQUEST' });
            return;
          }
          fileBuffer = Buffer.from(body.base64, 'base64');
        } else {
          const rawHeaderName = req.headers['x-file-name'];
          if (rawHeaderName) {
            filename = safeDecodeURIComponent(String(rawHeaderName));
          }
          fileBuffer = await readRawBody(req, MAX_UPLOAD_BODY_BYTES);
        }

        const safeName = adb.sanitizeRemoteFilename(filename);
        const tmpDir = await adb.getTempDir();
        const tmpFile = path.join(tmpDir, `upload-${Date.now()}-${crypto.randomBytes(4).toString('hex')}-${safeName}`);

        try {
          await fsp.writeFile(tmpFile, fileBuffer);
          const activeSession = bridge.getActiveSessionBySerial(serial);
          const result = await adb.pushFile(serial, tmpFile, safeName, {
            onScanFile: activeSession ? (remotePath) => activeSession.scanFile(remotePath) : undefined,
          });
          sendJson(res, 200, { ok: true, ...result });
        } finally {
          await fsp.unlink(tmpFile).catch(() => {});
        }
        return;
      }
    }

    sendJson(res, 404, { ok: false, error: `未知的 API 路径: ${method} ${pathname}`, code: 'NOT_FOUND' });
  }

  const server = http.createServer(async (req, res) => {
    let url;
    try {
      url = new URL(req.url || '/', `http://${req.headers.host || '127.0.0.1'}`);
    } catch {
      sendJson(res, 400, { ok: false, error: '无效的请求 URL' });
      return;
    }

    if (req.method === 'OPTIONS') {
      res.writeHead(204);
      res.end();
      return;
    }

    if (url.pathname.startsWith('/api/')) {
      try {
        await handleApi(req, res, url);
      } catch (err) {
        const statusCode = err?.statusCode || 400;
        if (!res.headersSent) {
          sendJson(res, statusCode, {
            ok: false,
            error: err?.message || '服务器内部错误',
            code: err?.code || 'API_ERROR',
          });
        }
      }
      return;
    }

    if (req.method !== 'GET' && req.method !== 'HEAD') {
      res.writeHead(405, { 'Content-Type': 'text/plain; charset=utf-8' });
      res.end('Method Not Allowed');
      return;
    }

    await serveStatic(req, res, webDir, url.pathname);
  });

  bridge = attachWebSocketBridge(server, {
    mockServerPort: options.mockServerPort,
    mockServerHost: options.mockServerHost,
    sessionFactory: options.sessionFactory,
  });

  async function start() {
    if (enableMdns) {
      await mdns.start().catch(() => {});
    }
    await new Promise((resolve, reject) => {
      const onError = (err) => {
        server.off('listening', onListening);
        reject(err);
      };
      const onListening = () => {
        server.off('error', onError);
        resolve();
      };
      server.once('error', onError);
      server.once('listening', onListening);
      server.listen(port, host);
    });
    const addr = server.address();
    return {
      host: typeof addr === 'object' && addr ? addr.address : host,
      port: typeof addr === 'object' && addr ? addr.port : port,
      address: addr,
    };
  }

  async function close() {
    await bridge.closeAll();
    await mdns.stop().catch(() => {});
    await new Promise((resolve) => {
      if (!server.listening) {
        resolve();
        return;
      }
      server.close(() => resolve());
    });
  }

  return {
    server,
    wss: bridge.wss,
    mdns,
    profiles,
    activeSessions: bridge.activeSessions,
    start,
    close,
  };
}

// Direct CLI entrypoint
const isMain = process.argv[1] && import.meta.url === pathToFileURL(path.resolve(process.argv[1])).href;
if (isMain) {
  const app = createServer();
  let shuttingDown = false;

  const shutdown = async (signal) => {
    if (shuttingDown) return;
    shuttingDown = true;
    console.log(`[PicoPhone Mirror] 收到 ${signal}，正在关闭服务...`);
    try {
      await app.close();
    } finally {
      process.exit(0);
    }
  };

  process.on('SIGINT', () => shutdown('SIGINT'));
  process.on('SIGTERM', () => shutdown('SIGTERM'));

  app.start()
    .then(({ host, port }) => {
      console.log(`[PicoPhone Mirror] 服务已启动: http://${host}:${port}`);
    })
    .catch((err) => {
      console.error('[PicoPhone Mirror] 启动失败:', err);
      process.exit(1);
    });
}
