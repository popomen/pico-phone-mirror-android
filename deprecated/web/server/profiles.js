import crypto from 'node:crypto';
import fs from 'node:fs';
import fsp from 'node:fs/promises';
import path from 'node:path';
import { fileURLToPath } from 'node:url';

const __dirname = path.dirname(fileURLToPath(import.meta.url));
const DEFAULT_PROFILES_PATH = path.resolve(__dirname, '..', 'data', 'profiles.json');

export const DEFAULT_PREFERENCES = Object.freeze({
  maxSize: 1280,
  maxFps: 60,
  bitRate: 8000000,
  audio: true,
  audioCodec: 'opus',
  videoCodec: 'h264',
  turnScreenOff: false,
});

function sanitizePreferences(input = {}) {
  const prefs = { ...DEFAULT_PREFERENCES };
  if (input && typeof input === 'object') {
    if (Number.isFinite(Number(input.maxSize)) && Number(input.maxSize) >= 0) {
      prefs.maxSize = Math.round(Number(input.maxSize));
    }
    if (Number.isFinite(Number(input.maxFps)) && Number(input.maxFps) >= 0) {
      prefs.maxFps = Math.round(Number(input.maxFps));
    }
    if (Number.isFinite(Number(input.bitRate)) && Number(input.bitRate) > 0) {
      prefs.bitRate = Math.round(Number(input.bitRate));
    }
    if (typeof input.audio === 'boolean') {
      prefs.audio = input.audio;
    }
    if (['auto', 'opus', 'raw'].includes(input.audioCodec)) {
      prefs.audioCodec = input.audioCodec;
    }
    if (['h264', 'h265'].includes(input.videoCodec)) {
      prefs.videoCodec = input.videoCodec;
    }
    if (typeof input.turnScreenOff === 'boolean') {
      prefs.turnScreenOff = input.turnScreenOff;
    }
  }
  return prefs;
}

export class ProfileStore {
  constructor(options = {}) {
    this.filePath = options.filePath || DEFAULT_PROFILES_PATH;
    this._profiles = [];
    this._loaded = false;
    this._writeQueue = Promise.resolve();
  }

  _loadSync() {
    if (this._loaded) return;
    this._loaded = true;
    try {
      if (!fs.existsSync(this.filePath)) {
        this._profiles = [];
        return;
      }
      const raw = fs.readFileSync(this.filePath, 'utf8');
      const parsed = JSON.parse(raw);
      if (Array.isArray(parsed)) {
        this._profiles = parsed;
      } else if (parsed && Array.isArray(parsed.profiles)) {
        this._profiles = parsed.profiles;
      } else {
        this._profiles = [];
      }
    } catch {
      this._profiles = [];
    }
  }

  async _persist() {
    const payload = JSON.stringify({ version: 1, profiles: this._profiles }, null, 2);
    const dir = path.dirname(this.filePath);
    const tmpPath = `${this.filePath}.${process.pid}.${Date.now()}.tmp`;

    this._writeQueue = this._writeQueue
      .catch(() => {})
      .then(async () => {
        await fsp.mkdir(dir, { recursive: true });
        await fsp.writeFile(tmpPath, payload, 'utf8');
        await fsp.rename(tmpPath, this.filePath);
      });

    return this._writeQueue;
  }

  list() {
    this._loadSync();
    return [...this._profiles]
      .sort((a, b) => (b.lastConnectedAt || 0) - (a.lastConnectedAt || 0))
      .map((p) => ({ ...p, preferences: { ...p.preferences } }));
  }

  get(id) {
    this._loadSync();
    const found = this._profiles.find((p) => p.id === id);
    return found ? { ...found, preferences: { ...found.preferences } } : null;
  }

  findBySerial(serial) {
    this._loadSync();
    const found = this._profiles.find((p) => p.serial === serial);
    return found ? { ...found, preferences: { ...found.preferences } } : null;
  }

  findByHost(host) {
    this._loadSync();
    const found = this._profiles.find((p) => p.host && p.host === host);
    return found ? { ...found, preferences: { ...found.preferences } } : null;
  }

  async upsert(entry) {
    this._loadSync();
    const now = Date.now();
    const serial = entry.serial || (entry.host && entry.port ? `${entry.host}:${entry.port}` : '');
    const host = entry.host || (serial.includes(':') ? serial.split(':')[0] : '');
    const port = entry.port ? Number(entry.port) : (serial.includes(':') ? Number(serial.split(':')[1]) || 5555 : 0);

    let idx = -1;
    if (entry.id) {
      idx = this._profiles.findIndex((p) => p.id === entry.id);
    }
    if (idx === -1 && serial) {
      idx = this._profiles.findIndex((p) => p.serial === serial);
    }
    if (idx === -1 && host) {
      idx = this._profiles.findIndex((p) => p.host === host);
    }

    if (idx !== -1) {
      const prev = this._profiles[idx];
      const updated = {
        ...prev,
        serial: serial || prev.serial,
        host: host || prev.host,
        port: port || prev.port,
        name: entry.name ? String(entry.name).trim() : prev.name,
        model: entry.model ? String(entry.model).trim() : prev.model,
        lastConnectedAt: entry.lastConnectedAt ?? now,
        preferences: entry.preferences
          ? sanitizePreferences({ ...prev.preferences, ...entry.preferences })
          : sanitizePreferences(prev.preferences),
      };
      this._profiles[idx] = updated;
      await this._persist();
      return { ...updated, preferences: { ...updated.preferences } };
    }

    const created = {
      id: crypto.randomUUID(),
      serial,
      host,
      port,
      name: String(entry.name || entry.model || host || serial || 'Android 手机').trim(),
      model: String(entry.model || '').trim(),
      lastConnectedAt: entry.lastConnectedAt ?? now,
      preferences: sanitizePreferences(entry.preferences),
    };
    this._profiles.push(created);
    await this._persist();
    return { ...created, preferences: { ...created.preferences } };
  }

  async update(id, patch = {}) {
    this._loadSync();
    const idx = this._profiles.findIndex((p) => p.id === id);
    if (idx === -1) {
      return null;
    }

    const prev = this._profiles[idx];
    const updated = {
      ...prev,
      name: patch.name !== undefined ? String(patch.name).trim() || prev.name : prev.name,
      model: patch.model !== undefined ? String(patch.model).trim() : prev.model,
      preferences: patch.preferences !== undefined
        ? sanitizePreferences({ ...prev.preferences, ...patch.preferences })
        : sanitizePreferences(prev.preferences),
    };
    this._profiles[idx] = updated;
    await this._persist();
    return { ...updated, preferences: { ...updated.preferences } };
  }

  async remove(id) {
    this._loadSync();
    const idx = this._profiles.findIndex((p) => p.id === id);
    if (idx === -1) {
      return false;
    }
    this._profiles.splice(idx, 1);
    await this._persist();
    return true;
  }
}
