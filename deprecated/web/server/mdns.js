import dgram from 'node:dgram';
import { EventEmitter } from 'node:events';
import os from 'node:os';

export const MDNS_MULTICAST_ADDR = '224.0.0.251';
export const MDNS_PORT = 5353;

export const ADB_CONNECT_SERVICE = '_adb-tls-connect._tcp.local';
export const ADB_PAIRING_SERVICE = '_adb-tls-pairing._tcp.local';

const DNS_TYPE_A = 1;
const DNS_TYPE_PTR = 12;
const DNS_TYPE_TXT = 16;
const DNS_TYPE_AAAA = 28;
const DNS_TYPE_SRV = 33;
const DNS_CLASS_IN = 1;
const DNS_CLASS_QU = 0x8001;

/**
 * Encode a DNS domain name into length-prefixed labels terminated by 0x00.
 */
export function encodeDnsName(name) {
  const clean = String(name || '').replace(/\.+$/, '');
  if (!clean) {
    return Buffer.from([0]);
  }
  const labels = clean.split('.');
  const parts = [];
  for (const label of labels) {
    const buf = Buffer.from(label, 'utf8');
    if (buf.length === 0 || buf.length > 63) {
      throw new Error(`Invalid DNS label length: ${label}`);
    }
    parts.push(Buffer.from([buf.length]), buf);
  }
  parts.push(Buffer.from([0]));
  return Buffer.concat(parts);
}

/**
 * Decode a DNS name at offset, safely handling RFC 1035 compression pointers (0xC0).
 * Returns { name, nextOffset }.
 */
export function decodeDnsName(buf, startOffset) {
  const labels = [];
  let offset = startOffset;
  let nextOffset = startOffset;
  let jumped = false;
  let jumps = 0;
  const maxJumps = 32;

  while (offset < buf.length) {
    const len = buf[offset];
    if (len === 0) {
      if (!jumped) {
        nextOffset = offset + 1;
      }
      break;
    }

    if ((len & 0xc0) === 0xc0) {
      if (offset + 1 >= buf.length) {
        throw new Error('Truncated DNS compression pointer');
      }
      const ptr = ((len & 0x3f) << 8) | buf[offset + 1];
      if (!jumped) {
        nextOffset = offset + 2;
        jumped = true;
      }
      if (ptr >= buf.length) {
        throw new Error(`DNS compression pointer out of bounds: ${ptr}`);
      }
      jumps++;
      if (jumps > maxJumps) {
        throw new Error('DNS compression pointer loop detected');
      }
      offset = ptr;
      continue;
    }

    if ((len & 0xc0) !== 0) {
      throw new Error(`Invalid DNS label flag bits: 0x${len.toString(16)}`);
    }

    offset += 1;
    if (offset + len > buf.length) {
      throw new Error('Truncated DNS label');
    }
    labels.push(buf.toString('utf8', offset, offset + len));
    offset += len;
    if (!jumped) {
      nextOffset = offset;
    }
  }

  return {
    name: labels.join('.'),
    nextOffset,
  };
}

/**
 * Build an mDNS PTR query packet for one or more service names.
 */
export function buildPtrQuery(serviceNames, { unicastResponse = false } = {}) {
  const names = Array.isArray(serviceNames) ? serviceNames : [serviceNames];
  const header = Buffer.alloc(12);
  header.writeUInt16BE(0, 0); // Transaction ID = 0 for mDNS
  header.writeUInt16BE(0, 2); // Standard query flags
  header.writeUInt16BE(names.length, 4); // QDCOUNT
  header.writeUInt16BE(0, 6);
  header.writeUInt16BE(0, 8);
  header.writeUInt16BE(0, 10);

  const questions = [header];
  const qclass = unicastResponse ? DNS_CLASS_QU : DNS_CLASS_IN;

  for (const name of names) {
    const encoded = encodeDnsName(name);
    const meta = Buffer.alloc(4);
    meta.writeUInt16BE(DNS_TYPE_PTR, 0);
    meta.writeUInt16BE(qclass, 2);
    questions.push(encoded, meta);
  }

  return Buffer.concat(questions);
}

function formatIpv6(buf, offset) {
  const groups = [];
  for (let i = 0; i < 16; i += 2) {
    groups.push(buf.readUInt16BE(offset + i).toString(16));
  }
  return groups.join(':');
}

function parseTxtRdata(buf, offset, rdlength) {
  const entries = [];
  let pos = offset;
  const end = offset + rdlength;
  while (pos < end) {
    const strLen = buf[pos];
    pos += 1;
    if (pos + strLen > end) break;
    if (strLen > 0) {
      entries.push(buf.toString('utf8', pos, pos + strLen));
    }
    pos += strLen;
  }
  return entries;
}

/**
 * Parse an mDNS / DNS packet into header, questions, and records (answers + authorities + additionals).
 */
export function parseDnsPacket(buf) {
  if (!Buffer.isBuffer(buf) || buf.length < 12) {
    return null;
  }

  const id = buf.readUInt16BE(0);
  const flags = buf.readUInt16BE(2);
  const qdcount = buf.readUInt16BE(4);
  const ancount = buf.readUInt16BE(6);
  const nscount = buf.readUInt16BE(8);
  const arcount = buf.readUInt16BE(10);
  const isResponse = (flags & 0x8000) !== 0;

  let offset = 12;
  const questions = [];
  for (let i = 0; i < qdcount; i++) {
    const { name, nextOffset } = decodeDnsName(buf, offset);
    offset = nextOffset;
    if (offset + 4 > buf.length) break;
    const type = buf.readUInt16BE(offset);
    const rrClass = buf.readUInt16BE(offset + 2) & 0x7fff;
    offset += 4;
    questions.push({ name, type, class: rrClass });
  }

  const totalRecords = ancount + nscount + arcount;
  const records = [];

  for (let i = 0; i < totalRecords; i++) {
    if (offset >= buf.length) break;
    const { name, nextOffset } = decodeDnsName(buf, offset);
    offset = nextOffset;
    if (offset + 10 > buf.length) break;

    const type = buf.readUInt16BE(offset);
    const rrClass = buf.readUInt16BE(offset + 2) & 0x7fff;
    const ttl = buf.readUInt32BE(offset + 4);
    const rdlength = buf.readUInt16BE(offset + 8);
    offset += 10;

    if (offset + rdlength > buf.length) break;

    const record = { name, type, class: rrClass, ttl };

    if (type === DNS_TYPE_PTR) {
      record.data = decodeDnsName(buf, offset).name;
    } else if (type === DNS_TYPE_SRV && rdlength >= 6) {
      const priority = buf.readUInt16BE(offset);
      const weight = buf.readUInt16BE(offset + 2);
      const port = buf.readUInt16BE(offset + 4);
      const target = decodeDnsName(buf, offset + 6).name;
      record.data = { priority, weight, port, target };
    } else if (type === DNS_TYPE_TXT) {
      record.data = parseTxtRdata(buf, offset, rdlength);
    } else if (type === DNS_TYPE_A && rdlength === 4) {
      record.data = `${buf[offset]}.${buf[offset + 1]}.${buf[offset + 2]}.${buf[offset + 3]}`;
    } else if (type === DNS_TYPE_AAAA && rdlength === 16) {
      record.data = formatIpv6(buf, offset);
    } else {
      record.data = Buffer.from(buf.subarray(offset, offset + rdlength));
    }

    records.push(record);
    offset += rdlength;
  }

  return {
    id,
    flags,
    isResponse,
    questions,
    records,
  };
}

function classifyServiceName(serviceName) {
  const lower = String(serviceName || '').toLowerCase();
  if (lower === ADB_CONNECT_SERVICE || lower.endsWith(`.${ADB_CONNECT_SERVICE}`)) {
    return 'connect';
  }
  if (lower === ADB_PAIRING_SERVICE || lower.endsWith(`.${ADB_PAIRING_SERVICE}`)) {
    return 'pairing';
  }
  return null;
}

function extractFriendlyInstanceName(fullName) {
  const suffixes = [`.${ADB_CONNECT_SERVICE}`, `.${ADB_PAIRING_SERVICE}`];
  const lower = fullName.toLowerCase();
  for (const suffix of suffixes) {
    if (lower.endsWith(suffix)) {
      return fullName.slice(0, fullName.length - suffix.length);
    }
  }
  return fullName;
}

function getLanIpv4Addresses() {
  const ips = [];
  const ifaces = os.networkInterfaces();
  for (const [name, entries] of Object.entries(ifaces)) {
    if (!Array.isArray(entries)) continue;
    if (/^(tun|tap|wg|utun|ppp|vpn)/i.test(name)) continue;
    for (const entry of entries) {
      if (!entry.internal && entry.family === 'IPv4') {
        ips.push(entry.address);
      }
    }
  }
  return ips;
}

/**
 * Pure Node.js UDP multicast mDNS browser for Android Wireless Debugging services.
 */
export class MdnsBrowser extends EventEmitter {
  constructor(options = {}) {
    super();
    this._refreshIntervalMs = options.refreshIntervalMs ?? 15000;
    this._minTtlMs = options.minTtlMs ?? 60000;
    this._socket = null;
    this._timer = null;
    this._started = false;
    this._available = false;
    this._boundPort = 0;
    this._error = null;

    // Caches indexed by lowercase DNS name
    this._instances = new Map(); // instanceLower -> { fullName, name, type, host, port, txt, fallbackIp, expiresAt, lastSeen }
    this._hostIps = new Map(); // hostLower -> Map<ip, expiresAt>
  }

  get available() {
    return this._available;
  }

  get lastError() {
    return this._error;
  }

  async start() {
    if (this._started) return;
    this._started = true;

    const bound = await this._tryBind(MDNS_PORT) || await this._tryBind(0);
    if (!bound) {
      this._available = false;
      return;
    }

    this._available = true;
    this._sendQueryBurst();

    if (this._refreshIntervalMs > 0) {
      this._timer = setInterval(() => {
        this.query();
        this._pruneExpired();
      }, this._refreshIntervalMs);
      if (typeof this._timer.unref === 'function') {
        this._timer.unref();
      }
    }
  }

  _tryBind(port) {
    return new Promise((resolve) => {
      const sock = dgram.createSocket({ type: 'udp4', reuseAddr: true });
      let settled = false;

      const finish = (ok, err = null) => {
        if (settled) return;
        settled = true;
        if (!ok) {
          this._error = err?.message || 'mDNS socket bind failed';
          try {
            sock.close();
          } catch {
            // Ignore
          }
          resolve(false);
          return;
        }
        this._socket = sock;
        this._error = null;
        resolve(true);
      };

      sock.on('error', (err) => {
        if (!settled) {
          finish(false, err);
        } else {
          this._error = err.message;
        }
      });

      sock.on('message', (msg, rinfo) => {
        this.ingestPacket(msg, rinfo?.address);
      });

      sock.bind(port, () => {
        try {
          this._boundPort = sock.address().port;
          sock.setMulticastTTL(255);
          sock.setMulticastLoopback(true);
        } catch {
          // Non-fatal on restricted sockets
        }

        // Join multicast group on LAN interfaces (best-effort; Android Wi-Fi may restrict multicast)
        if (port === MDNS_PORT) {
          const lanIps = getLanIpv4Addresses();
          let joinedAny = false;
          for (const ip of lanIps) {
            try {
              sock.addMembership(MDNS_MULTICAST_ADDR, ip);
              joinedAny = true;
            } catch {
              // Ignore per-interface error
            }
          }
          if (!joinedAny) {
            try {
              sock.addMembership(MDNS_MULTICAST_ADDR);
            } catch {
              // Unicast replies can still work
            }
          }
        }

        finish(true);
      });
    });
  }

  /**
   * Process a raw DNS packet buffer (exported for unit tests and internal UDP socket handler).
   */
  ingestPacket(buf, senderIp = null, now = Date.now()) {
    let parsed;
    try {
      parsed = parseDnsPacket(buf);
    } catch {
      return;
    }
    if (!parsed || !parsed.records || parsed.records.length === 0) {
      return;
    }

    let updated = false;

    // Pass 1: Collect A records into host IP map
    for (const rr of parsed.records) {
      if (rr.type === DNS_TYPE_A && typeof rr.data === 'string') {
        const hostKey = rr.name.toLowerCase();
        if (rr.ttl === 0) {
          const ipMap = this._hostIps.get(hostKey);
          if (ipMap) ipMap.delete(rr.data);
          continue;
        }
        let ipMap = this._hostIps.get(hostKey);
        if (!ipMap) {
          ipMap = new Map();
          this._hostIps.set(hostKey, ipMap);
        }
        const ttlMs = Math.max(rr.ttl * 1000, this._minTtlMs);
        ipMap.set(rr.data, now + ttlMs);
        updated = true;
      }
    }

    // Pass 2: Process PTR, SRV, TXT for ADB Wireless Debugging services
    for (const rr of parsed.records) {
      if (rr.type === DNS_TYPE_PTR && typeof rr.data === 'string') {
        const serviceType = classifyServiceName(rr.name);
        if (!serviceType) continue;

        const instanceKey = rr.data.toLowerCase();
        if (rr.ttl === 0) {
          this._instances.delete(instanceKey);
          updated = true;
          continue;
        }

        const ttlMs = Math.max(rr.ttl * 1000, this._minTtlMs);
        const existing = this._instances.get(instanceKey) || {
          fullName: rr.data,
          name: extractFriendlyInstanceName(rr.data),
          type: serviceType,
          host: '',
          port: 0,
          txt: [],
          fallbackIp: null,
          expiresAt: 0,
          lastSeen: now,
        };
        existing.type = serviceType;
        existing.expiresAt = Math.max(existing.expiresAt, now + ttlMs);
        existing.lastSeen = now;
        if (senderIp && !existing.fallbackIp) {
          existing.fallbackIp = senderIp;
        }
        this._instances.set(instanceKey, existing);
        updated = true;
      } else if (rr.type === DNS_TYPE_SRV && rr.data) {
        const serviceType = classifyServiceName(rr.name);
        if (!serviceType) continue;

        const instanceKey = rr.name.toLowerCase();
        if (rr.ttl === 0) {
          this._instances.delete(instanceKey);
          updated = true;
          continue;
        }

        const ttlMs = Math.max(rr.ttl * 1000, this._minTtlMs);
        const existing = this._instances.get(instanceKey) || {
          fullName: rr.name,
          name: extractFriendlyInstanceName(rr.name),
          type: serviceType,
          host: '',
          port: 0,
          txt: [],
          fallbackIp: null,
          expiresAt: 0,
          lastSeen: now,
        };
        existing.host = rr.data.target;
        existing.port = rr.data.port;
        existing.expiresAt = Math.max(existing.expiresAt, now + ttlMs);
        existing.lastSeen = now;
        if (senderIp) {
          existing.fallbackIp = senderIp;
        }
        this._instances.set(instanceKey, existing);
        updated = true;
      } else if (rr.type === DNS_TYPE_TXT && Array.isArray(rr.data)) {
        const serviceType = classifyServiceName(rr.name);
        if (!serviceType) continue;

        const instanceKey = rr.name.toLowerCase();
        const existing = this._instances.get(instanceKey);
        if (existing) {
          existing.txt = rr.data;
          existing.lastSeen = now;
          updated = true;
        }
      }
    }

    if (updated) {
      this.emit('update', this.getServices(now));
    }
  }

  query() {
    if (!this._socket) return false;
    const services = [ADB_CONNECT_SERVICE, ADB_PAIRING_SERVICE];
    const preferUnicast = this._boundPort !== MDNS_PORT;
    const packet = buildPtrQuery(services, { unicastResponse: preferUnicast });

    try {
      this._socket.send(packet, MDNS_PORT, MDNS_MULTICAST_ADDR, () => {
        // Ignore transient send errors (e.g. Wi-Fi offline)
      });
      return true;
    } catch {
      return false;
    }
  }

  _sendQueryBurst() {
    this.query();
    const t = setTimeout(() => {
      if (this._started && this._socket) {
        this.query();
      }
    }, 250);
    if (typeof t.unref === 'function') {
      t.unref();
    }
  }

  async refresh(waitMs = 450) {
    if (!this._started) {
      await this.start();
    }
    if (this._socket) {
      this._sendQueryBurst();
      await new Promise((r) => setTimeout(r, waitMs));
    }
    return this.getServices();
  }

  _pruneExpired(now = Date.now()) {
    for (const [key, entry] of this._instances.entries()) {
      if (entry.expiresAt <= now) {
        this._instances.delete(key);
      }
    }
    for (const [hostKey, ipMap] of this._hostIps.entries()) {
      for (const [ip, exp] of ipMap.entries()) {
        if (exp <= now) ipMap.delete(ip);
      }
      if (ipMap.size === 0) {
        this._hostIps.delete(hostKey);
      }
    }
  }

  getServices(now = Date.now()) {
    this._pruneExpired(now);
    const list = [];

    for (const entry of this._instances.values()) {
      const addresses = [];
      if (entry.host) {
        const ipMap = this._hostIps.get(entry.host.toLowerCase());
        if (ipMap) {
          for (const [ip, exp] of ipMap.entries()) {
            if (exp > now) addresses.push(ip);
          }
        }
      }
      if (addresses.length === 0 && entry.fallbackIp) {
        addresses.push(entry.fallbackIp);
      }

      if (!entry.port && addresses.length === 0) {
        continue;
      }

      list.push({
        name: entry.name,
        type: entry.type,
        host: entry.host || addresses[0] || '',
        port: entry.port,
        addresses,
        lastSeen: entry.lastSeen,
      });
    }

    list.sort((a, b) => b.lastSeen - a.lastSeen);
    return list;
  }

  async stop() {
    this._started = false;
    this._available = false;
    if (this._timer) {
      clearInterval(this._timer);
      this._timer = null;
    }
    if (this._socket) {
      const sock = this._socket;
      this._socket = null;
      await new Promise((resolve) => {
        try {
          sock.close(() => resolve());
        } catch {
          resolve();
        }
      });
    }
  }
}
