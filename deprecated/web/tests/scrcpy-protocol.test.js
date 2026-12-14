import test from 'node:test';
import assert from 'node:assert/strict';

import {
  CONTROL_MSG_TYPE,
  DEVICE_MSG_TYPE,
  CODEC_ID,
  POINTER_ID_GENERIC_FINGER,
  POINTER_ID_VIRTUAL_FINGER,
  PACKET_FLAG_CONFIG,
  PACKET_FLAG_KEY_FRAME,
  injectKeycode,
  injectText,
  injectTouchEvent,
  injectScrollEvent,
  backOrScreenOn,
  expandNotificationPanel,
  expandSettingsPanel,
  collapsePanels,
  getClipboard,
  setClipboard,
  setDisplayPower,
  rotateDevice,
  startApp,
  resetVideo,
  resizeDisplay,
  scanFile,
  isDirectInjectableAscii,
  parseDeviceName,
  DeviceMessageParser,
  VideoStreamParser,
  AudioStreamParser,
} from '../server/scrcpy-protocol.js';

// Helper: feed a Buffer in small arbitrary chunks to test streaming reassembly
function feedInChunks(parser, fullBuffer, chunkSizes) {
  const all = [];
  let offset = 0;
  let i = 0;
  while (offset < fullBuffer.length) {
    const size = chunkSizes[i % chunkSizes.length];
    const slice = fullBuffer.subarray(offset, Math.min(fullBuffer.length, offset + size));
    all.push(...parser.push(slice));
    offset += slice.length;
    i++;
  }
  return all;
}

// Helper: build scrcpy 5.1 12B Session Meta header (MSB bit 63 = 1, bit 32 = clientResized)
function buildSessionMetaHeader(width, height, clientResized = false) {
  const buf = Buffer.alloc(12);
  buf[0] = 0x80;
  buf[3] = clientResized ? 1 : 0;
  buf.writeUInt32BE(width, 4);
  buf.writeUInt32BE(height, 8);
  return buf;
}

// Helper: build scrcpy 5.1 12B Media Packet header + payload
function buildMediaPacket({ pts = 0n, config = false, keyFrame = false, payload }) {
  const header = Buffer.alloc(12);
  let ptsFlags = 0n;
  if (config) {
    ptsFlags = PACKET_FLAG_CONFIG;
  } else {
    ptsFlags = BigInt(pts);
    if (keyFrame) {
      ptsFlags |= PACKET_FLAG_KEY_FRAME;
    }
  }
  header.writeBigUInt64BE(ptsFlags, 0);
  header.writeUInt32BE(payload.length, 8);
  return Buffer.concat([header, payload]);
}

// ============================================================================
// 1. ControlMessage Serializers (scrcpy 5.1 byte-for-byte verification)
// ============================================================================

test('ControlMessage: INJECT_KEYCODE (type 0, 14B)', () => {
  const buf = injectKeycode({ action: 'down', keycode: 66, repeat: 2, metaState: 0x00001001 });
  assert.equal(buf.length, 14);
  assert.equal(buf[0], CONTROL_MSG_TYPE.INJECT_KEYCODE); // 0
  assert.equal(buf[1], 0); // ACTION_DOWN
  assert.equal(buf.readInt32BE(2), 66); // KEYCODE_ENTER
  assert.equal(buf.readUInt32BE(6), 2); // repeat
  assert.equal(buf.readUInt32BE(10), 0x00001001); // metaState

  const bufUp = injectKeycode(1, 4, 0, 0);
  assert.deepEqual(
    bufUp,
    Buffer.from([0x00, 0x01, 0x00, 0x00, 0x00, 0x04, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00]),
  );
});

test('ControlMessage: INJECT_TEXT (type 1, 4B len + UTF-8, 300B UTF-8 safe truncation)', () => {
  const buf = injectText('Hello PICO!');
  assert.equal(buf[0], 1);
  assert.equal(buf.readUInt32BE(1), 11);
  assert.equal(buf.subarray(5).toString('utf8'), 'Hello PICO!');
  assert.equal(buf.length, 16);

  // 101 3-byte Chinese chars = 303 bytes -> truncated safely to 300 bytes (100 complete chars)
  const longCjk = '中'.repeat(101);
  const trunc = injectText(longCjk);
  assert.equal(trunc[0], 1);
  assert.equal(trunc.readUInt32BE(1), 300);
  assert.equal(trunc.subarray(5).toString('utf8'), '中'.repeat(100));

  // Boundary where 3-byte char starts at byte 299 -> truncated to 299 bytes (no invalid UTF-8 tail)
  const boundary = 'a'.repeat(299) + '中';
  const truncBoundary = injectText(boundary);
  assert.equal(truncBoundary.readUInt32BE(1), 299);
  assert.equal(truncBoundary.subarray(5).toString('utf8'), 'a'.repeat(299));

  // ASCII vs Unicode check
  assert.equal(isDirectInjectableAscii('Hello 123!'), true);
  assert.equal(isDirectInjectableAscii('你好'), false);
  assert.equal(isDirectInjectableAscii('Hello 🚀'), false);
  assert.equal(isDirectInjectableAscii('a'.repeat(301)), false);
});

test('ControlMessage: INJECT_TOUCH_EVENT (type 2, 32B, u16fp pressure, generic & virtual finger)', () => {
  const down = injectTouchEvent({
    action: 'down',
    pointerId: POINTER_ID_GENERIC_FINGER, // -2n -> 0xfffffffffffffffe
    x: 540,
    y: 1200,
    width: 1080,
    height: 2400,
    pressure: 1.0,
    actionButton: 0,
    buttons: 0,
  });

  assert.equal(down.length, 32);
  assert.equal(down[0], 2);
  assert.equal(down[1], 0); // ACTION_DOWN
  assert.equal(down.readBigUInt64BE(2), 0xfffffffffffffffen);
  assert.equal(down.readInt32BE(10), 540);
  assert.equal(down.readInt32BE(14), 1200);
  assert.equal(down.readUInt16BE(18), 1080);
  assert.equal(down.readUInt16BE(20), 2400);
  assert.equal(down.readUInt16BE(22), 0xffff); // pressure 1.0
  assert.equal(down.readUInt32BE(24), 0);
  assert.equal(down.readUInt32BE(28), 0);

  // Virtual 2nd finger for pinch-to-zoom with ACTION_UP (pressure defaults to 0.0)
  const up = injectTouchEvent({
    action: 'up',
    pointerId: POINTER_ID_VIRTUAL_FINGER, // -3n -> 0xfffffffffffffffd
    x: 200,
    y: 400,
    width: 1080,
    height: 2400,
  });
  assert.equal(up.length, 32);
  assert.equal(up[1], 1); // ACTION_UP
  assert.equal(up.readBigUInt64BE(2), 0xfffffffffffffffdn);
  assert.equal(up.readUInt16BE(22), 0x0000); // pressure 0.0

  // Negative pointerId as JS number (-2) also converts to 0xfffffffffffffffe
  const negNum = injectTouchEvent({
    action: 'move',
    pointerId: -2,
    x: 10,
    y: 20,
    width: 1080,
    height: 2400,
    pressure: 0.5,
  });
  assert.equal(negNum[1], 2); // ACTION_MOVE
  assert.equal(negNum.readBigUInt64BE(2), 0xfffffffffffffffen);
  assert.equal(negNum.readUInt16BE(22), Math.round(0.5 * 0xffff));
});

test('ControlMessage: INJECT_SCROLL_EVENT (type 3, 21B, [-16, 16] i16fp scaling)', () => {
  const buf = injectScrollEvent({
    x: 540,
    y: 1200,
    width: 1080,
    height: 2400,
    hScroll: 16,
    vScroll: -16,
    buttons: 0,
  });

  assert.equal(buf.length, 21);
  assert.equal(buf[0], 3);
  assert.equal(buf.readInt32BE(1), 540);
  assert.equal(buf.readInt32BE(5), 1200);
  assert.equal(buf.readUInt16BE(9), 1080);
  assert.equal(buf.readUInt16BE(11), 2400);
  assert.equal(buf.readInt16BE(13), 32767); // +16 / 16 = +1.0 -> 32767
  assert.ok(buf.readInt16BE(15) <= -32767 && buf.readInt16BE(15) >= -32768); // -16 / 16 = -1.0
  assert.equal(buf.readUInt32BE(17), 0);

  // Mid-range & out-of-range clamping
  const mid = injectScrollEvent({
    x: 100,
    y: 200,
    width: 1080,
    height: 2400,
    hScroll: -8, // -0.5 -> -16384 or -16383
    vScroll: 99, // clamped to +16 -> +32767
  });
  assert.ok(Math.abs(mid.readInt16BE(13) - -16384) <= 1);
  assert.equal(mid.readInt16BE(15), 32767);
});

test('ControlMessage: BACK_OR_SCREEN_ON, panels, GET_CLIPBOARD, SET_DISPLAY_POWER, ROTATE, START_APP, RESET_VIDEO, RESIZE_DISPLAY, SCAN_FILE', () => {
  assert.deepEqual(backOrScreenOn('down'), Buffer.from([4, 0]));
  assert.deepEqual(backOrScreenOn('up'), Buffer.from([4, 1]));

  assert.deepEqual(expandNotificationPanel(), Buffer.from([5]));
  assert.deepEqual(expandSettingsPanel(), Buffer.from([6]));
  assert.deepEqual(collapsePanels(), Buffer.from([7]));

  assert.deepEqual(getClipboard(0), Buffer.from([8, 0]));
  assert.deepEqual(getClipboard(1), Buffer.from([8, 1]));
  assert.deepEqual(getClipboard(2), Buffer.from([8, 2]));

  assert.deepEqual(setDisplayPower(false), Buffer.from([10, 0]));
  assert.deepEqual(setDisplayPower(true), Buffer.from([10, 1]));

  assert.deepEqual(rotateDevice(), Buffer.from([11]));

  // START_APP (type 16): [1B 16][1B len][UTF-8] — 1-byte length prefix!
  const appBuf = startApp('com.tencent.mm');
  assert.equal(appBuf[0], 16);
  assert.equal(appBuf[1], 14);
  assert.equal(appBuf.subarray(2).toString('utf8'), 'com.tencent.mm');
  assert.equal(appBuf.length, 16);

  assert.deepEqual(resetVideo(), Buffer.from([17]));

  // RESIZE_DISPLAY (type 21): [1B 21][2B width][2B height]
  const resizeBuf = resizeDisplay(1440, 2560);
  assert.equal(resizeBuf.length, 5);
  assert.equal(resizeBuf[0], 21);
  assert.equal(resizeBuf.readUInt16BE(1), 1440);
  assert.equal(resizeBuf.readUInt16BE(3), 2560);

  // SCAN_FILE (type 22): [1B 22][4B len][UTF-8]
  const scanPath = '/sdcard/Download/测试图片.png';
  const scanBytes = Buffer.from(scanPath, 'utf8');
  const scanBuf = scanFile(scanPath);
  assert.equal(scanBuf[0], 22);
  assert.equal(scanBuf.readUInt32BE(1), scanBytes.length);
  assert.equal(scanBuf.subarray(5).toString('utf8'), scanPath);
  assert.equal(scanBuf.length, 5 + scanBytes.length);
});

test('ControlMessage: SET_CLIPBOARD (type 9) with UTF-8 Chinese + Emoji and paste flag', () => {
  const text = '你好 PICO Space Pro 🚀 空间镜像';
  const utf8Bytes = Buffer.from(text, 'utf8');
  const seq = 0x0102030405060708n;

  const buf = setClipboard({ sequence: seq, text, paste: true });
  assert.equal(buf[0], 9);
  assert.equal(buf.readBigUInt64BE(1), seq);
  assert.equal(buf[9], 1); // paste = true
  assert.equal(buf.readUInt32BE(10), utf8Bytes.length);
  assert.equal(buf.subarray(14).toString('utf8'), text);
  assert.equal(buf.length, 14 + utf8Bytes.length);

  // paste = false
  const noPaste = setClipboard({ sequence: 42n, text: 'plain', paste: false });
  assert.equal(noPaste[9], 0);
  assert.equal(noPaste.readBigUInt64BE(1), 42n);
  assert.equal(noPaste.readUInt32BE(10), 5);
  assert.equal(noPaste.subarray(14).toString('utf8'), 'plain');
});

test('parseDeviceName decodes 64-byte null-padded UTF-8 device name', () => {
  const field = Buffer.alloc(64, 0);
  Buffer.from('Pixel 9 Pro 手机', 'utf8').copy(field, 0);
  assert.equal(parseDeviceName(field), 'Pixel 9 Pro 手机');
});

// ============================================================================
// 2. DeviceMessageParser (Phone -> Client streaming TCP reassembly)
// ============================================================================

test('DeviceMessageParser handles fragmented TCP chunks for CLIPBOARD, ACK_CLIPBOARD, and UHID_OUTPUT', () => {
  const text1 = '来自手机的中文剪贴板 ✨';
  const text1Bytes = Buffer.from(text1, 'utf8');
  const msg1 = Buffer.alloc(5 + text1Bytes.length);
  msg1[0] = DEVICE_MSG_TYPE.CLIPBOARD;
  msg1.writeUInt32BE(text1Bytes.length, 1);
  text1Bytes.copy(msg1, 5);

  const msg2 = Buffer.alloc(9);
  msg2[0] = DEVICE_MSG_TYPE.ACK_CLIPBOARD;
  msg2.writeBigUInt64BE(0x1122334455667788n, 1);

  const uhidData = Buffer.from([0xde, 0xad, 0xbe, 0xef]);
  const msg3 = Buffer.alloc(5 + uhidData.length);
  msg3[0] = DEVICE_MSG_TYPE.UHID_OUTPUT;
  msg3.writeUInt16BE(7, 1);
  msg3.writeUInt16BE(uhidData.length, 3);
  uhidData.copy(msg3, 5);

  // Empty clipboard message
  const msg4 = Buffer.from([DEVICE_MSG_TYPE.CLIPBOARD, 0, 0, 0, 0]);

  const combined = Buffer.concat([msg1, msg2, msg3, msg4]);

  // Feed 1 byte at a time!
  const parser = new DeviceMessageParser();
  const emitted = [];
  parser.on('message', (m) => emitted.push(m));

  const returned = feedInChunks(parser, combined, [1]);
  assert.equal(returned.length, 4);
  assert.equal(emitted.length, 4);

  assert.equal(returned[0].type, 'clipboard');
  assert.equal(returned[0].text, text1);

  assert.equal(returned[1].type, 'ack_clipboard');
  assert.equal(returned[1].sequence, 0x1122334455667788n);

  assert.equal(returned[2].type, 'uhid_output');
  assert.equal(returned[2].id, 7);
  assert.equal(returned[2].size, 4);
  assert.deepEqual(returned[2].data, uhidData);

  assert.equal(returned[3].type, 'clipboard');
  assert.equal(returned[3].text, '');
});

test('DeviceMessageParser throws on unknown message type', () => {
  const parser = new DeviceMessageParser();
  assert.throws(() => parser.push(Buffer.from([0x7f, 0x00, 0x00])), /Unknown scrcpy device message type/);
});

// ============================================================================
// 3. VideoStreamParser (scrcpy 5.1: 4B codecId, 12B Session Meta, 12B Media Packets)
// ============================================================================

test('VideoStreamParser parses H.264 codecId, Session Meta, config prepending, delta frames, and rotation updates across fragmented chunks', () => {
  const codecBuf = Buffer.alloc(4);
  codecBuf.writeUInt32BE(CODEC_ID.H264, 0);

  const session1 = buildSessionMetaHeader(1080, 2400, false);

  // Annex-B SPS + PPS config packet
  const spsPps = Buffer.from([
    0x00, 0x00, 0x00, 0x01, 0x67, 0x64, 0x00, 0x2a, 0xac,
    0x00, 0x00, 0x00, 0x01, 0x68, 0xee, 0x3c, 0x80,
  ]);
  const configPkt = buildMediaPacket({ config: true, payload: spsPps });

  // Keyframe (IDR) packet
  const idrPayload = Buffer.from([0x00, 0x00, 0x00, 0x01, 0x65, 0x88, 0x84, 0x21]);
  const keyPkt = buildMediaPacket({ pts: 16666n, keyFrame: true, payload: idrPayload });

  // Delta frame
  const pPayload = Buffer.from([0x00, 0x00, 0x00, 0x01, 0x41, 0x9a, 0x01, 0x02]);
  const deltaPkt = buildMediaPacket({ pts: 33333n, keyFrame: false, payload: pPayload });

  // Mid-stream orientation/resize Session Meta update (landscape 2400x1080, clientResized=true)
  const session2 = buildSessionMetaHeader(2400, 1080, true);
  const spsPps2 = Buffer.from([0x00, 0x00, 0x00, 0x01, 0x67, 0x64, 0x00, 0x33]);
  const configPkt2 = buildMediaPacket({ config: true, payload: spsPps2 });
  const keyPkt2 = buildMediaPacket({ pts: 50000n, keyFrame: true, payload: idrPayload });

  const wire = Buffer.concat([codecBuf, session1, configPkt, keyPkt, deltaPkt, session2, configPkt2, keyPkt2]);

  const parser = new VideoStreamParser();
  const events = feedInChunks(parser, wire, [2, 3, 1, 7, 5]);

  assert.equal(events.length, 8);

  // 0: codec
  assert.equal(events[0].type, 'codec');
  assert.equal(events[0].codecId, CODEC_ID.H264);
  assert.equal(events[0].codec, 'h264');

  // 1: initial session meta
  assert.equal(events[1].type, 'session');
  assert.equal(events[1].width, 1080);
  assert.equal(events[1].height, 2400);
  assert.equal(events[1].clientResized, false);

  // 2: config packet
  assert.equal(events[2].type, 'packet');
  assert.equal(events[2].isConfig, true);
  assert.equal(events[2].isKeyFrame, false);
  assert.equal(events[2].pts, 0n);
  assert.deepEqual(events[2].data, spsPps);

  // 3: keyframe with cached SPS/PPS prepended!
  assert.equal(events[3].type, 'packet');
  assert.equal(events[3].isConfig, false);
  assert.equal(events[3].isKeyFrame, true);
  assert.equal(events[3].pts, 16666n);
  assert.equal(events[3].mergedConfig, true);
  assert.deepEqual(events[3].data, Buffer.concat([spsPps, idrPayload]));

  // 4: delta frame (NO config prepended)
  assert.equal(events[4].type, 'packet');
  assert.equal(events[4].isConfig, false);
  assert.equal(events[4].isKeyFrame, false);
  assert.equal(events[4].pts, 33333n);
  assert.equal(events[4].mergedConfig, false);
  assert.deepEqual(events[4].data, pPayload);

  // 5: rotated session meta
  assert.equal(events[5].type, 'session');
  assert.equal(events[5].width, 2400);
  assert.equal(events[5].height, 1080);
  assert.equal(events[5].clientResized, true);

  // 6 & 7: new session config + keyframe merged with NEW config (not old)
  assert.equal(events[6].type, 'packet');
  assert.equal(events[6].isConfig, true);
  assert.equal(events[7].type, 'packet');
  assert.equal(events[7].isKeyFrame, true);
  assert.equal(events[7].pts, 50000n);
  assert.deepEqual(events[7].data, Buffer.concat([spsPps2, idrPayload]));
});

test('VideoStreamParser handles disabled (0) and error (1) codec IDs cleanly', () => {
  const pDisabled = new VideoStreamParser();
  const evDisabled = pDisabled.push(Buffer.from([0, 0, 0, 0]));
  assert.equal(evDisabled.length, 1);
  assert.equal(evDisabled[0].type, 'disabled');

  const pError = new VideoStreamParser();
  const evError = pError.push(Buffer.from([0, 0, 0, 1]));
  assert.equal(evError.length, 1);
  assert.equal(evError[0].type, 'error');
});

// ============================================================================
// 4. AudioStreamParser (scrcpy 5.1: 4B codecId + 12B Media Packets)
// ============================================================================

test('AudioStreamParser parses Opus config + media packets and handles disabled audio gracefully', () => {
  const codecBuf = Buffer.alloc(4);
  codecBuf.writeUInt32BE(CODEC_ID.OPUS, 0);

  const opusHead = Buffer.from('OpusHead\x01\x02\x38\x01\x80\xbb\x00\x00\x00\x00\x00', 'binary');
  const configPkt = buildMediaPacket({ config: true, payload: opusHead });
  const audioFrame = Buffer.from([0xfc, 0xff, 0xfe, 0x01, 0x02, 0x03]);
  const mediaPkt = buildMediaPacket({ pts: 20000n, keyFrame: false, payload: audioFrame });

  const parser = new AudioStreamParser();
  const events = feedInChunks(parser, Buffer.concat([codecBuf, configPkt, mediaPkt]), [1, 4, 2]);

  assert.equal(events.length, 3);
  assert.equal(events[0].type, 'codec');
  assert.equal(events[0].codec, 'opus');
  assert.equal(events[0].sampleRate, 48000);
  assert.equal(events[0].channels, 2);

  assert.equal(events[1].type, 'packet');
  assert.equal(events[1].isConfig, true);
  assert.deepEqual(events[1].data, opusHead);

  assert.equal(events[2].type, 'packet');
  assert.equal(events[2].isConfig, false);
  assert.equal(events[2].pts, 20000n);
  assert.deepEqual(events[2].data, audioFrame);

  // Audio disabled by phone (codecId = 0) -> emits 'disabled', does not throw
  const pDisabled = new AudioStreamParser();
  const dis = pDisabled.push(Buffer.from([0, 0, 0, 0]));
  assert.equal(dis.length, 1);
  assert.equal(dis[0].type, 'disabled');

  // Audio error (codecId = 1)
  const pErr = new AudioStreamParser();
  const errEv = pErr.push(Buffer.from([0, 0, 0, 1]));
  assert.equal(errEv.length, 1);
  assert.equal(errEv[0].type, 'error');

  // RAW PCM S16LE (codecId = 0x00726177)
  const pRaw = new AudioStreamParser();
  const rawCodec = Buffer.alloc(4);
  rawCodec.writeUInt32BE(CODEC_ID.RAW, 0);
  const pcmPayload = Buffer.alloc(16, 0x11);
  const rawPkt = buildMediaPacket({ pts: 10000n, payload: pcmPayload });
  const rawEvents = feedInChunks(pRaw, Buffer.concat([rawCodec, rawPkt]), [3, 5]);
  assert.equal(rawEvents.length, 2);
  assert.equal(rawEvents[0].codec, 'raw');
  assert.deepEqual(rawEvents[1].data, pcmPayload);
});

test('VideoStreamParser supports H.265 config prepending and AV1 without config prepending', () => {
  // H.265 should merge config into keyframes
  const h265Codec = Buffer.alloc(4);
  h265Codec.writeUInt32BE(CODEC_ID.H265, 0);
  const sess = buildSessionMetaHeader(1280, 720, false);
  const vpsSpsPps = Buffer.from([0, 0, 0, 1, 0x40, 0x01, 0, 0, 0, 1, 0x42, 0x01]);
  const idr = Buffer.from([0, 0, 0, 1, 0x26, 0x01, 0xaf]);
  const p265 = new VideoStreamParser();
  const ev265 = p265.push(Buffer.concat([
    h265Codec,
    sess,
    buildMediaPacket({ config: true, payload: vpsSpsPps }),
    buildMediaPacket({ pts: 1000n, keyFrame: true, payload: idr }),
  ]));
  assert.equal(ev265[0].codec, 'h265');
  assert.equal(ev265[3].mergedConfig, true);
  assert.deepEqual(ev265[3].data, Buffer.concat([vpsSpsPps, idr]));

  // AV1 does NOT prepend config
  const av1Codec = Buffer.alloc(4);
  av1Codec.writeUInt32BE(CODEC_ID.AV1, 0);
  const av1Cfg = Buffer.from([0x0a, 0x0b]);
  const av1Key = Buffer.from([0x12, 0x34, 0x56]);
  const pAv1 = new VideoStreamParser();
  const evAv1 = pAv1.push(Buffer.concat([
    av1Codec,
    sess,
    buildMediaPacket({ config: true, payload: av1Cfg }),
    buildMediaPacket({ pts: 2000n, keyFrame: true, payload: av1Key }),
  ]));
  assert.equal(evAv1[0].codec, 'av1');
  assert.equal(evAv1[3].mergedConfig, false);
  assert.deepEqual(evAv1[3].data, av1Key);
});
