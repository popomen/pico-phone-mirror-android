import { EventEmitter } from 'node:events';

export const SCRCPY_VERSION = '5.1';

export const CONTROL_MSG_MAX_SIZE = 1 << 18; // 256 KiB
export const INJECT_TEXT_MAX_LENGTH = 300;
export const CLIPBOARD_TEXT_MAX_LENGTH = CONTROL_MSG_MAX_SIZE - 14; // type(1) + seq(8) + paste(1) + len(4)
export const SCAN_FILE_PATH_MAX_LENGTH = 256;
export const START_APP_NAME_MAX_LENGTH = 255;

export const DEVICE_MSG_MAX_SIZE = 1 << 18; // 256 KiB
export const DEVICE_MSG_TEXT_MAX_LENGTH = DEVICE_MSG_MAX_SIZE - 5; // type(1) + len(4)

export const DEVICE_NAME_FIELD_LENGTH = 64;
export const PACKET_HEADER_SIZE = 12;
export const PACKET_MAX_SIZE = 64 * 1024 * 1024; // 64 MiB

export const PACKET_FLAG_SESSION = 1n << 63n;
export const PACKET_FLAG_CONFIG = 1n << 62n;
export const PACKET_FLAG_KEY_FRAME = 1n << 61n;
export const PACKET_PTS_MASK = PACKET_FLAG_KEY_FRAME - 1n;

export const POINTER_ID_MOUSE = BigInt.asUintN(64, -1n);
export const POINTER_ID_GENERIC_FINGER = BigInt.asUintN(64, -2n);
export const POINTER_ID_VIRTUAL_FINGER = BigInt.asUintN(64, -3n);

export const CONTROL_MSG_TYPE = Object.freeze({
  INJECT_KEYCODE: 0,
  INJECT_TEXT: 1,
  INJECT_TOUCH_EVENT: 2,
  INJECT_SCROLL_EVENT: 3,
  BACK_OR_SCREEN_ON: 4,
  EXPAND_NOTIFICATION_PANEL: 5,
  EXPAND_SETTINGS_PANEL: 6,
  COLLAPSE_PANELS: 7,
  GET_CLIPBOARD: 8,
  SET_CLIPBOARD: 9,
  SET_DISPLAY_POWER: 10,
  ROTATE_DEVICE: 11,
  UHID_CREATE: 12,
  UHID_INPUT: 13,
  UHID_DESTROY: 14,
  OPEN_HARD_KEYBOARD_SETTINGS: 15,
  START_APP: 16,
  RESET_VIDEO: 17,
  CAMERA_SET_TORCH: 18,
  CAMERA_ZOOM_IN: 19,
  CAMERA_ZOOM_OUT: 20,
  RESIZE_DISPLAY: 21,
  SCAN_FILE: 22,
});

export const DEVICE_MSG_TYPE = Object.freeze({
  CLIPBOARD: 0,
  ACK_CLIPBOARD: 1,
  UHID_OUTPUT: 2,
});

export const CODEC_ID = Object.freeze({
  DISABLED: 0,
  ERROR: 1,
  H264: 0x68323634, // "h264"
  H265: 0x68323635, // "h265"
  AV1: 0x00617631,  // "av1"
  VP8: 0x00767038,  // "vp8"
  VP9: 0x00767039,  // "vp9"
  OPUS: 0x6f707573, // "opus"
  AAC: 0x00616163,  // "aac"
  FLAC: 0x666c6163, // "flac"
  RAW: 0x00726177,  // "raw"
});

const CODEC_NAME_MAP = new Map([
  [CODEC_ID.DISABLED, 'disabled'],
  [CODEC_ID.ERROR, 'error'],
  [CODEC_ID.H264, 'h264'],
  [CODEC_ID.H265, 'h265'],
  [CODEC_ID.AV1, 'av1'],
  [CODEC_ID.VP8, 'vp8'],
  [CODEC_ID.VP9, 'vp9'],
  [CODEC_ID.OPUS, 'opus'],
  [CODEC_ID.AAC, 'aac'],
  [CODEC_ID.FLAC, 'flac'],
  [CODEC_ID.RAW, 'raw'],
]);

export const KEY_EVENT_ACTION = Object.freeze({
  DOWN: 0,
  UP: 1,
});

export const MOTION_EVENT_ACTION = Object.freeze({
  DOWN: 0,
  UP: 1,
  MOVE: 2,
  CANCEL: 3,
  OUTSIDE: 4,
  POINTER_DOWN: 5,
  POINTER_UP: 6,
  HOVER_MOVE: 7,
  SCROLL: 8,
  HOVER_ENTER: 9,
  HOVER_EXIT: 10,
  BUTTON_PRESS: 11,
  BUTTON_RELEASE: 12,
});

export const COPY_KEY = Object.freeze({
  NONE: 0,
  COPY: 1,
  CUT: 2,
});

export const ANDROID_KEYCODE = Object.freeze({
  HOME: 3,
  BACK: 4,
  VOLUME_UP: 24,
  VOLUME_DOWN: 25,
  POWER: 26,
  MENU: 82,
  APP_SWITCH: 187,
  SLEEP: 223,
  WAKEUP: 224,
});

export function codecIdToName(codecId) {
  return CODEC_NAME_MAP.get(codecId) ?? null;
}

/**
 * Truncate a UTF-8 buffer at a valid codepoint boundary so it never exceeds maxBytes.
 * Mirrors sc_str_utf8_truncation_index() in scrcpy.
 */
export function truncateUtf8Buffer(text, maxBytes) {
  const buf = Buffer.from(String(text ?? ''), 'utf8');
  if (buf.length <= maxBytes) {
    return buf;
  }
  let len = maxBytes;
  // Walk back while pointing at a UTF-8 continuation byte (10xxxxxx)
  while (len > 0 && (buf[len] & 0xc0) === 0x80) {
    len--;
  }
  return buf.subarray(0, len);
}

/**
 * Returns true when text can be injected directly via INJECT_TEXT (pure printable ASCII <= 300B).
 * Non-ASCII (Chinese/CJK/Emoji), control chars, or strings > 300B should use SET_CLIPBOARD with paste=true.
 */
export function isDirectInjectableAscii(text) {
  if (typeof text !== 'string' || text.length === 0) {
    return false;
  }
  if (Buffer.byteLength(text, 'utf8') > INJECT_TEXT_MAX_LENGTH) {
    return false;
  }
  return /^[\x20-\x7e]+$/.test(text);
}

export function floatToU16FP(value) {
  const clamped = Math.min(1, Math.max(0, Number.isFinite(value) ? value : 0));
  return Math.min(0xffff, Math.max(0, Math.round(clamped * 0xffff)));
}

export function floatToI16FP(value) {
  const clamped = Math.min(1, Math.max(-1, Number.isFinite(value) ? value : 0));
  return Math.max(-32768, Math.min(32767, Math.round(clamped * 32767)));
}

function toUint64(value, fallback = 0n) {
  if (value === undefined || value === null) {
    return BigInt.asUintN(64, fallback);
  }
  if (typeof value === 'bigint') {
    return BigInt.asUintN(64, value);
  }
  return BigInt.asUintN(64, BigInt(Math.trunc(value)));
}

function clampInt32(value) {
  const n = Math.round(Number(value) || 0);
  return Math.max(-2147483648, Math.min(2147483647, n));
}

function clampUInt16(value) {
  const n = Math.round(Number(value) || 0);
  return Math.max(0, Math.min(0xffff, n));
}

function clampUInt32(value) {
  const n = Math.trunc(Number(value) || 0);
  return n >>> 0;
}

function writePosition(buf, offset, x, y, width, height) {
  buf.writeInt32BE(clampInt32(x), offset);
  buf.writeInt32BE(clampInt32(y), offset + 4);
  buf.writeUInt16BE(clampUInt16(width), offset + 8);
  buf.writeUInt16BE(clampUInt16(height), offset + 10);
}

// ============================================================================
// ControlMessage Serializers (Client -> Phone, scrcpy v5.1)
// ============================================================================

/**
 * Type 0: INJECT_KEYCODE (14 bytes)
 * [1B 0][1B action][4B keycode][4B repeat][4B metaState]
 */
export function serializeInjectKeycode(actionOrOpts, keycode, repeat = 0, metaState = 0) {
  let action = actionOrOpts;
  if (actionOrOpts && typeof actionOrOpts === 'object') {
    ({ action, keycode, repeat = 0, metaState = 0 } = actionOrOpts);
  }
  const resolvedAction = action === 'down' ? 0 : action === 'up' ? 1 : Number(action) & 0xff;
  const buf = Buffer.allocUnsafe(14);
  buf[0] = CONTROL_MSG_TYPE.INJECT_KEYCODE;
  buf[1] = resolvedAction;
  buf.writeInt32BE(clampInt32(keycode), 2);
  buf.writeUInt32BE(clampUInt32(repeat), 6);
  buf.writeUInt32BE(clampUInt32(metaState), 10);
  return buf;
}

/**
 * Type 1: INJECT_TEXT (5 + len bytes, max 300B UTF-8)
 * [1B 1][4B len][UTF-8]
 */
export function serializeInjectText(textOrOpts) {
  const text = textOrOpts && typeof textOrOpts === 'object' ? textOrOpts.text : textOrOpts;
  const payload = truncateUtf8Buffer(text, INJECT_TEXT_MAX_LENGTH);
  const buf = Buffer.allocUnsafe(5 + payload.length);
  buf[0] = CONTROL_MSG_TYPE.INJECT_TEXT;
  buf.writeUInt32BE(payload.length, 1);
  payload.copy(buf, 5);
  return buf;
}

/**
 * Type 2: INJECT_TOUCH_EVENT (32 bytes)
 * [1B 2][1B action][8B pointerId][4B x][4B y][2B width][2B height][2B pressure_u16fp][4B actionButton][4B buttons]
 */
export function serializeInjectTouchEvent(opts) {
  const {
    action = 0,
    pointerId = POINTER_ID_GENERIC_FINGER,
    x = 0,
    y = 0,
    width = 0,
    height = 0,
    pressure,
    actionButton = 0,
    buttons = 0,
  } = opts ?? {};

  let resolvedAction;
  if (typeof action === 'string') {
    const map = {
      down: MOTION_EVENT_ACTION.DOWN,
      up: MOTION_EVENT_ACTION.UP,
      move: MOTION_EVENT_ACTION.MOVE,
      cancel: MOTION_EVENT_ACTION.CANCEL,
      pointer_down: MOTION_EVENT_ACTION.POINTER_DOWN,
      pointer_up: MOTION_EVENT_ACTION.POINTER_UP,
    };
    resolvedAction = map[action] ?? MOTION_EVENT_ACTION.MOVE;
  } else {
    resolvedAction = Number(action) & 0xff;
  }

  const defaultPressure =
    resolvedAction === MOTION_EVENT_ACTION.UP || resolvedAction === MOTION_EVENT_ACTION.CANCEL
      ? 0.0
      : 1.0;
  const resolvedPressure = pressure === undefined || pressure === null ? defaultPressure : Number(pressure);

  const buf = Buffer.allocUnsafe(32);
  buf[0] = CONTROL_MSG_TYPE.INJECT_TOUCH_EVENT;
  buf[1] = resolvedAction;
  buf.writeBigUInt64BE(toUint64(pointerId, POINTER_ID_GENERIC_FINGER), 2);
  writePosition(buf, 10, x, y, width, height);
  buf.writeUInt16BE(floatToU16FP(resolvedPressure), 22);
  buf.writeUInt32BE(clampUInt32(actionButton), 24);
  buf.writeUInt32BE(clampUInt32(buttons), 28);
  return buf;
}

/**
 * Type 3: INJECT_SCROLL_EVENT (21 bytes)
 * [1B 3][4B x][4B y][2B width][2B height][2B hScroll_i16fp][2B vScroll_i16fp][4B buttons]
 * hScroll / vScroll are in [-16, 16], normalized by / 16 and clamped to [-1, 1] -> i16fp.
 */
export function serializeInjectScrollEvent(opts) {
  const {
    x = 0,
    y = 0,
    width = 0,
    height = 0,
    hScroll = 0,
    vScroll = 0,
    buttons = 0,
  } = opts ?? {};

  const hNorm = Math.max(-1, Math.min(1, (Number(hScroll) || 0) / 16));
  const vNorm = Math.max(-1, Math.min(1, (Number(vScroll) || 0) / 16));

  const buf = Buffer.allocUnsafe(21);
  buf[0] = CONTROL_MSG_TYPE.INJECT_SCROLL_EVENT;
  writePosition(buf, 1, x, y, width, height);
  buf.writeInt16BE(floatToI16FP(hNorm), 13);
  buf.writeInt16BE(floatToI16FP(vNorm), 15);
  buf.writeUInt32BE(clampUInt32(buttons), 17);
  return buf;
}

/**
 * Type 4: BACK_OR_SCREEN_ON (2 bytes)
 * [1B 4][1B action (0=down, 1=up)]
 */
export function serializeBackOrScreenOn(actionOrOpts = KEY_EVENT_ACTION.DOWN) {
  const action =
    actionOrOpts && typeof actionOrOpts === 'object' ? actionOrOpts.action : actionOrOpts;
  const resolvedAction = action === 'down' ? 0 : action === 'up' ? 1 : Number(action) & 0xff;
  return Buffer.from([CONTROL_MSG_TYPE.BACK_OR_SCREEN_ON, resolvedAction]);
}

/** Type 5: EXPAND_NOTIFICATION_PANEL (1 byte) */
export function serializeExpandNotificationPanel() {
  return Buffer.from([CONTROL_MSG_TYPE.EXPAND_NOTIFICATION_PANEL]);
}

/** Type 6: EXPAND_SETTINGS_PANEL (1 byte) */
export function serializeExpandSettingsPanel() {
  return Buffer.from([CONTROL_MSG_TYPE.EXPAND_SETTINGS_PANEL]);
}

/** Type 7: COLLAPSE_PANELS (1 byte) */
export function serializeCollapsePanels() {
  return Buffer.from([CONTROL_MSG_TYPE.COLLAPSE_PANELS]);
}

/**
 * Type 8: GET_CLIPBOARD (2 bytes)
 * [1B 8][1B copyKey (0=none, 1=copy, 2=cut)]
 */
export function serializeGetClipboard(copyKeyOrOpts = COPY_KEY.NONE) {
  const copyKey =
    copyKeyOrOpts && typeof copyKeyOrOpts === 'object' ? copyKeyOrOpts.copyKey : copyKeyOrOpts;
  return Buffer.from([CONTROL_MSG_TYPE.GET_CLIPBOARD, Number(copyKey) & 0xff]);
}

/**
 * Type 9: SET_CLIPBOARD (14 + len bytes)
 * [1B 9][8B sequence][1B paste(0|1)][4B len][UTF-8]
 */
export function serializeSetClipboard(optsOrSeq, textArg, pasteArg = false) {
  let sequence;
  let text;
  let paste;
  if (optsOrSeq && typeof optsOrSeq === 'object') {
    ({ sequence = 0n, text = '', paste = false } = optsOrSeq);
  } else if (typeof optsOrSeq === 'string') {
    sequence = 0n;
    text = optsOrSeq;
    paste = Boolean(textArg);
  } else {
    sequence = optsOrSeq ?? 0n;
    text = textArg ?? '';
    paste = Boolean(pasteArg);
  }

  const payload = truncateUtf8Buffer(text, CLIPBOARD_TEXT_MAX_LENGTH);
  const buf = Buffer.allocUnsafe(14 + payload.length);
  buf[0] = CONTROL_MSG_TYPE.SET_CLIPBOARD;
  buf.writeBigUInt64BE(toUint64(sequence, 0n), 1);
  buf[9] = paste ? 1 : 0;
  buf.writeUInt32BE(payload.length, 10);
  payload.copy(buf, 14);
  return buf;
}

/**
 * Type 10: SET_DISPLAY_POWER (2 bytes)
 * [1B 10][1B on(0|1)]
 */
export function serializeSetDisplayPower(onOrOpts) {
  const on = onOrOpts && typeof onOrOpts === 'object' ? onOrOpts.on : onOrOpts;
  return Buffer.from([CONTROL_MSG_TYPE.SET_DISPLAY_POWER, on ? 1 : 0]);
}

/** Type 11: ROTATE_DEVICE (1 byte) */
export function serializeRotateDevice() {
  return Buffer.from([CONTROL_MSG_TYPE.ROTATE_DEVICE]);
}

/**
 * Type 16: START_APP (2 + len bytes, max 255B UTF-8)
 * [1B 16][1B len][UTF-8]
 */
export function serializeStartApp(nameOrOpts) {
  const name = nameOrOpts && typeof nameOrOpts === 'object' ? nameOrOpts.name : nameOrOpts;
  const payload = truncateUtf8Buffer(name, START_APP_NAME_MAX_LENGTH);
  const buf = Buffer.allocUnsafe(2 + payload.length);
  buf[0] = CONTROL_MSG_TYPE.START_APP;
  buf[1] = payload.length;
  payload.copy(buf, 2);
  return buf;
}

/** Type 17: RESET_VIDEO (1 byte) */
export function serializeResetVideo() {
  return Buffer.from([CONTROL_MSG_TYPE.RESET_VIDEO]);
}

/**
 * Type 21: RESIZE_DISPLAY (5 bytes)
 * [1B 21][2B width][2B height]
 */
export function serializeResizeDisplay(widthOrOpts, heightArg) {
  let width = widthOrOpts;
  let height = heightArg;
  if (widthOrOpts && typeof widthOrOpts === 'object') {
    ({ width, height } = widthOrOpts);
  }
  const buf = Buffer.allocUnsafe(5);
  buf[0] = CONTROL_MSG_TYPE.RESIZE_DISPLAY;
  buf.writeUInt16BE(clampUInt16(width), 1);
  buf.writeUInt16BE(clampUInt16(height), 3);
  return buf;
}

/**
 * Type 22: SCAN_FILE (5 + len bytes, max 256B UTF-8)
 * [1B 22][4B len][UTF-8]
 */
export function serializeScanFile(pathOrOpts) {
  const filePath = pathOrOpts && typeof pathOrOpts === 'object' ? pathOrOpts.path : pathOrOpts;
  const payload = truncateUtf8Buffer(filePath, SCAN_FILE_PATH_MAX_LENGTH);
  const buf = Buffer.allocUnsafe(5 + payload.length);
  buf[0] = CONTROL_MSG_TYPE.SCAN_FILE;
  buf.writeUInt32BE(payload.length, 1);
  payload.copy(buf, 5);
  return buf;
}

// Convenient short aliases matching the prompt & CONTRACT names
export const injectKeycode = serializeInjectKeycode;
export const injectText = serializeInjectText;
export const injectTouchEvent = serializeInjectTouchEvent;
export const injectScrollEvent = serializeInjectScrollEvent;
export const backOrScreenOn = serializeBackOrScreenOn;
export const expandNotificationPanel = serializeExpandNotificationPanel;
export const expandSettingsPanel = serializeExpandSettingsPanel;
export const collapsePanels = serializeCollapsePanels;
export const getClipboard = serializeGetClipboard;
export const setClipboard = serializeSetClipboard;
export const setDisplayPower = serializeSetDisplayPower;
export const rotateDevice = serializeRotateDevice;
export const startApp = serializeStartApp;
export const resetVideo = serializeResetVideo;
export const resizeDisplay = serializeResizeDisplay;
export const scanFile = serializeScanFile;

/**
 * Decode a 64-byte null-padded UTF-8 device name from scrcpy handshake.
 */
export function parseDeviceName(buf) {
  const slice = buf.subarray(0, DEVICE_NAME_FIELD_LENGTH);
  const nullIdx = slice.indexOf(0);
  const effective = nullIdx === -1 ? slice : slice.subarray(0, nullIdx);
  return effective.toString('utf8').trim();
}

// ============================================================================
// DeviceMessageParser (Phone -> Client over control_socket, scrcpy v5.1)
// ============================================================================

export class DeviceMessageParser extends EventEmitter {
  constructor() {
    super();
    this._buffer = Buffer.alloc(0);
  }

  reset() {
    this._buffer = Buffer.alloc(0);
  }

  /**
   * Feed an arbitrary TCP chunk; returns array of parsed messages and emits events.
   */
  push(chunk) {
    if (!chunk || chunk.length === 0) {
      return [];
    }
    const incoming = Buffer.isBuffer(chunk) ? chunk : Buffer.from(chunk);
    this._buffer = this._buffer.length === 0 ? incoming : Buffer.concat([this._buffer, incoming]);

    const messages = [];
    let offset = 0;

    while (offset < this._buffer.length) {
      const remaining = this._buffer.length - offset;
      const msgType = this._buffer[offset];

      if (msgType === DEVICE_MSG_TYPE.CLIPBOARD) {
        if (remaining < 5) {
          break;
        }
        const textLen = this._buffer.readUInt32BE(offset + 1);
        if (textLen > DEVICE_MSG_TEXT_MAX_LENGTH) {
          const err = new Error(`Invalid clipboard message length: ${textLen}`);
          this._buffer = Buffer.alloc(0);
          if (this.listenerCount('error') > 0) this.emit('error', err);
          throw err;
        }
        if (remaining < 5 + textLen) {
          break;
        }
        const text = this._buffer.toString('utf8', offset + 5, offset + 5 + textLen);
        offset += 5 + textLen;
        const msg = { type: 'clipboard', msgType, text };
        messages.push(msg);
        this.emit('clipboard', msg);
        this.emit('message', msg);
      } else if (msgType === DEVICE_MSG_TYPE.ACK_CLIPBOARD) {
        if (remaining < 9) {
          break;
        }
        const sequence = this._buffer.readBigUInt64BE(offset + 1);
        offset += 9;
        const msg = { type: 'ack_clipboard', msgType, sequence };
        messages.push(msg);
        this.emit('ack_clipboard', msg);
        this.emit('message', msg);
      } else if (msgType === DEVICE_MSG_TYPE.UHID_OUTPUT) {
        if (remaining < 5) {
          break;
        }
        const id = this._buffer.readUInt16BE(offset + 1);
        const size = this._buffer.readUInt16BE(offset + 3);
        if (remaining < 5 + size) {
          break;
        }
        const data = Buffer.from(this._buffer.subarray(offset + 5, offset + 5 + size));
        offset += 5 + size;
        const msg = { type: 'uhid_output', msgType, id, size, data };
        messages.push(msg);
        this.emit('uhid_output', msg);
        this.emit('message', msg);
      } else {
        const err = new Error(`Unknown scrcpy device message type: ${msgType}`);
        this._buffer = Buffer.alloc(0);
        if (this.listenerCount('error') > 0) this.emit('error', err);
        throw err;
      }
    }

    if (offset > 0) {
      this._buffer = offset === this._buffer.length
        ? Buffer.alloc(0)
        : Buffer.from(this._buffer.subarray(offset));
    }

    return messages;
  }
}

// ============================================================================
// VideoStreamParser (Phone -> Client over video_socket, scrcpy v5.1)
// ============================================================================

export class VideoStreamParser extends EventEmitter {
  constructor(options = {}) {
    super();
    this._prependConfigToKeyframes = options.prependConfigToKeyframes !== false;
    this._buffer = Buffer.alloc(0);
    this.codecId = null;
    this.codec = null;
    this.width = 0;
    this.height = 0;
    this.lastConfig = null;
    this._mustMergeConfig = false;
    this._ended = false;
  }

  reset() {
    this._buffer = Buffer.alloc(0);
    this.codecId = null;
    this.codec = null;
    this.width = 0;
    this.height = 0;
    this.lastConfig = null;
    this._mustMergeConfig = false;
    this._ended = false;
  }

  /**
   * Feed an arbitrary TCP chunk after the 64-byte device name.
   * Returns array of parsed events ({ type: 'codec'|'session'|'packet'|'disabled'|'error', ... }).
   */
  push(chunk) {
    if (this._ended || !chunk || chunk.length === 0) {
      return [];
    }
    const incoming = Buffer.isBuffer(chunk) ? chunk : Buffer.from(chunk);
    this._buffer = this._buffer.length === 0 ? incoming : Buffer.concat([this._buffer, incoming]);

    const events = [];
    let offset = 0;

    // Step 1: Read 4-byte BE codecId
    if (this.codecId === null) {
      if (this._buffer.length < 4) {
        return events;
      }
      const codecId = this._buffer.readUInt32BE(0);
      offset = 4;
      this.codecId = codecId;
      this.codec = codecIdToName(codecId);

      if (codecId === CODEC_ID.DISABLED) {
        this._ended = true;
        const ev = { type: 'disabled', codecId, codec: 'disabled' };
        events.push(ev);
        this.emit('disabled', ev);
        this.emit('event', ev);
        this._buffer = Buffer.alloc(0);
        return events;
      }
      if (codecId === CODEC_ID.ERROR) {
        this._ended = true;
        const ev = { type: 'error', codecId, codec: 'error', message: 'Video stream configuration error on device' };
        events.push(ev);
        if (this.listenerCount('error') > 0) this.emit('error', new Error(ev.message));
        this.emit('event', ev);
        this._buffer = Buffer.alloc(0);
        return events;
      }
      if (!this.codec) {
        this._ended = true;
        const err = new Error(`Unsupported video codec id: 0x${codecId.toString(16).padStart(8, '0')}`);
        this._buffer = Buffer.alloc(0);
        if (this.listenerCount('error') > 0) this.emit('error', err);
        throw err;
      }

      this._mustMergeConfig = codecId === CODEC_ID.H264 || codecId === CODEC_ID.H265;
      const ev = { type: 'codec', codecId, codec: this.codec };
      events.push(ev);
      this.emit('codec', ev);
      this.emit('event', ev);
    }

    // Step 2: Loop reading 12-byte headers (Session Meta OR Media Packet)
    while (this._buffer.length - offset >= PACKET_HEADER_SIZE) {
      const firstByte = this._buffer[offset];

      if ((firstByte & 0x80) !== 0) {
        // Session Meta Packet (12 bytes total, NO payload)
        const clientResized = (this._buffer[offset + 3] & 1) !== 0;
        const width = this._buffer.readUInt32BE(offset + 4);
        const height = this._buffer.readUInt32BE(offset + 8);
        offset += PACKET_HEADER_SIZE;

        this.width = width;
        this.height = height;
        this.lastConfig = null; // New encoder session will send fresh SPS/PPS

        const ev = {
          type: 'session',
          codecId: this.codecId,
          codec: this.codec,
          width,
          height,
          clientResized,
        };
        events.push(ev);
        this.emit('session', ev);
        this.emit('event', ev);
      } else {
        // Media Packet (12-byte header + size bytes)
        const ptsFlags = this._buffer.readBigUInt64BE(offset);
        const size = this._buffer.readUInt32BE(offset + 8);

        if (size === 0 || size > PACKET_MAX_SIZE) {
          const err = new Error(`Invalid video packet size: ${size}`);
          this._buffer = Buffer.alloc(0);
          if (this.listenerCount('error') > 0) this.emit('error', err);
          throw err;
        }

        if (this._buffer.length - offset < PACKET_HEADER_SIZE + size) {
          break; // Wait for full payload
        }

        const isConfig = (ptsFlags & PACKET_FLAG_CONFIG) !== 0n;
        const isKeyFrame = (ptsFlags & PACKET_FLAG_KEY_FRAME) !== 0n;
        const pts = isConfig ? 0n : (ptsFlags & PACKET_PTS_MASK);

        const rawData = Buffer.from(
          this._buffer.subarray(offset + PACKET_HEADER_SIZE, offset + PACKET_HEADER_SIZE + size)
        );
        offset += PACKET_HEADER_SIZE + size;

        let data = rawData;
        let mergedConfig = false;

        if (isConfig) {
          if (this._mustMergeConfig) {
            this.lastConfig = rawData;
          }
        } else if (this._mustMergeConfig && this._prependConfigToKeyframes && isKeyFrame && this.lastConfig) {
          data = Buffer.concat([this.lastConfig, rawData]);
          mergedConfig = true;
        }

        const ev = {
          type: 'packet',
          codec: this.codec,
          isConfig,
          isKeyFrame: isConfig ? false : isKeyFrame,
          pts,
          size: data.length,
          data,
          mergedConfig,
        };
        events.push(ev);
        this.emit('packet', ev);
        this.emit('event', ev);
      }
    }

    if (offset > 0) {
      this._buffer = offset === this._buffer.length
        ? Buffer.alloc(0)
        : Buffer.from(this._buffer.subarray(offset));
    }

    return events;
  }
}

// ============================================================================
// AudioStreamParser (Phone -> Client over audio_socket, scrcpy v5.1)
// ============================================================================

export class AudioStreamParser extends EventEmitter {
  constructor() {
    super();
    this._buffer = Buffer.alloc(0);
    this.codecId = null;
    this.codec = null;
    this.sampleRate = 48000;
    this.channels = 2;
    this._ended = false;
  }

  reset() {
    this._buffer = Buffer.alloc(0);
    this.codecId = null;
    this.codec = null;
    this._ended = false;
  }

  push(chunk) {
    if (this._ended || !chunk || chunk.length === 0) {
      return [];
    }
    const incoming = Buffer.isBuffer(chunk) ? chunk : Buffer.from(chunk);
    this._buffer = this._buffer.length === 0 ? incoming : Buffer.concat([this._buffer, incoming]);

    const events = [];
    let offset = 0;

    // Step 1: Read 4-byte BE codecId
    if (this.codecId === null) {
      if (this._buffer.length < 4) {
        return events;
      }
      const codecId = this._buffer.readUInt32BE(0);
      offset = 4;
      this.codecId = codecId;
      this.codec = codecIdToName(codecId);

      if (codecId === CODEC_ID.DISABLED) {
        this._ended = true;
        const ev = { type: 'disabled', codecId, codec: 'disabled' };
        events.push(ev);
        this.emit('disabled', ev);
        this.emit('event', ev);
        this._buffer = Buffer.alloc(0);
        return events;
      }
      if (codecId === CODEC_ID.ERROR) {
        this._ended = true;
        const ev = { type: 'error', codecId, codec: 'error', message: 'Audio stream configuration error on device' };
        events.push(ev);
        if (this.listenerCount('error') > 0) this.emit('error', new Error(ev.message));
        this.emit('event', ev);
        this._buffer = Buffer.alloc(0);
        return events;
      }
      if (!this.codec) {
        this._ended = true;
        const err = new Error(`Unsupported audio codec id: 0x${codecId.toString(16).padStart(8, '0')}`);
        this._buffer = Buffer.alloc(0);
        if (this.listenerCount('error') > 0) this.emit('error', err);
        throw err;
      }

      const ev = {
        type: 'codec',
        codecId,
        codec: this.codec,
        sampleRate: this.sampleRate,
        channels: this.channels,
      };
      events.push(ev);
      this.emit('codec', ev);
      this.emit('event', ev);
    }

    // Step 2: Loop reading 12-byte media packet headers + payloads
    while (this._buffer.length - offset >= PACKET_HEADER_SIZE) {
      const ptsFlags = this._buffer.readBigUInt64BE(offset);
      const size = this._buffer.readUInt32BE(offset + 8);

      if (size === 0 || size > PACKET_MAX_SIZE) {
        const err = new Error(`Invalid audio packet size: ${size}`);
        this._buffer = Buffer.alloc(0);
        if (this.listenerCount('error') > 0) this.emit('error', err);
        throw err;
      }

      if (this._buffer.length - offset < PACKET_HEADER_SIZE + size) {
        break;
      }

      const isConfig = (ptsFlags & PACKET_FLAG_CONFIG) !== 0n;
      const isKeyFrame = (ptsFlags & PACKET_FLAG_KEY_FRAME) !== 0n;
      const pts = isConfig ? 0n : (ptsFlags & PACKET_PTS_MASK);

      const data = Buffer.from(
        this._buffer.subarray(offset + PACKET_HEADER_SIZE, offset + PACKET_HEADER_SIZE + size)
      );
      offset += PACKET_HEADER_SIZE + size;

      const ev = {
        type: 'packet',
        codec: this.codec,
        isConfig,
        isKeyFrame: isConfig ? false : isKeyFrame,
        pts,
        size: data.length,
        data,
      };
      events.push(ev);
      this.emit('packet', ev);
      this.emit('event', ev);
    }

    if (offset > 0) {
      this._buffer = offset === this._buffer.length
        ? Buffer.alloc(0)
        : Buffer.from(this._buffer.subarray(offset));
    }

    return events;
  }
}
