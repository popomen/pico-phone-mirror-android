/**
 * Lightweight self-contained H.264 Annex-B -> fragmented MP4 (fMP4) muxer
 * and MediaSource Extensions (MSE) fallback renderer.
 *
 * Also exports Annex-B NAL unit parsing and SPS codec-string extraction utilities
 * shared with video-decoder.js.
 */

const TIMESCALE = 90000;

/**
 * Split an H.264/H.265 Annex-B byte stream into raw NAL units (start codes stripped).
 * Supports both 4-byte (00 00 00 01) and 3-byte (00 00 01) start codes.
 * @param {Uint8Array} data
 * @returns {Uint8Array[]}
 */
export function splitAnnexBNalus(data) {
  if (!data || data.byteLength < 4) return [];
  const len = data.byteLength;
  const nalus = [];
  let i = 0;

  const findStartCode = (offset) => {
    for (let pos = offset; pos <= len - 3; pos++) {
      if (data[pos] === 0 && data[pos + 1] === 0) {
        if (data[pos + 2] === 1) {
          return { pos, size: 3 };
        }
        if (pos <= len - 4 && data[pos + 2] === 0 && data[pos + 3] === 1) {
          return { pos, size: 4 };
        }
      }
    }
    return null;
  };

  let current = findStartCode(0);
  if (!current) {
    // Already a bare NAL unit without start code
    return [data];
  }

  while (current) {
    const start = current.pos + current.size;
    const next = findStartCode(start);
    let end = next ? next.pos : len;

    // Trim trailing zero padding bytes before next start code
    while (end > start && data[end - 1] === 0 && next) {
      end--;
    }

    if (end > start) {
      nalus.push(data.subarray(start, end));
    }
    current = next;
    i = end;
    if (i >= len) break;
  }

  return nalus;
}

/**
 * Remove RBSP emulation prevention bytes (0x00 0x00 0x03 -> 0x00 0x00).
 * @param {Uint8Array} nalu
 * @returns {Uint8Array}
 */
export function stripEmulationPrevention(nalu) {
  const out = new Uint8Array(nalu.byteLength);
  let outLen = 0;
  let zeros = 0;
  for (let i = 0; i < nalu.byteLength; i++) {
    const b = nalu[i];
    if (zeros === 2 && b === 3) {
      zeros = 0;
      continue;
    }
    out[outLen++] = b;
    zeros = b === 0 ? zeros + 1 : 0;
  }
  return out.subarray(0, outLen);
}

/**
 * Extract WebCodecs / MSE H.264 codec string ("avc1.PPCCLL") from an SPS NAL unit.
 * @param {Uint8Array} spsNalu - Raw SPS NAL unit starting with NAL header byte (0x67 / type 7)
 * @returns {string}
 */
export function parseH264CodecFromSps(spsNalu) {
  if (!spsNalu || spsNalu.byteLength < 4) {
    return 'avc1.64002a';
  }
  const hex = (n) => n.toString(16).padStart(2, '0');
  const profileIdc = spsNalu[1];
  const profileCompat = spsNalu[2];
  const levelIdc = spsNalu[3];
  return `avc1.${hex(profileIdc)}${hex(profileCompat)}${hex(levelIdc)}`;
}

/**
 * Minimal Exp-Golomb bit reader for extracting H.264 SPS dimensions if needed.
 */
class BitReader {
  constructor(bytes) {
    this.bytes = bytes;
    this.bitOffset = 0;
  }

  readBits(n) {
    let val = 0;
    for (let i = 0; i < n; i++) {
      const byteIndex = this.bitOffset >> 3;
      if (byteIndex >= this.bytes.byteLength) return val;
      const bitIndex = 7 - (this.bitOffset & 7);
      val = (val << 1) | ((this.bytes[byteIndex] >> bitIndex) & 1);
      this.bitOffset++;
    }
    return val;
  }

  readUE() {
    let leadingZeros = 0;
    while (this.bitOffset < this.bytes.byteLength * 8 && this.readBits(1) === 0) {
      leadingZeros++;
      if (leadingZeros > 31) return 0;
    }
    if (leadingZeros === 0) return 0;
    return ((1 << leadingZeros) - 1) + this.readBits(leadingZeros);
  }

  readSE() {
    const ue = this.readUE();
    return ue & 1 ? (ue + 1) >> 1 : -(ue >> 1);
  }
}

/**
 * Parse video width/height from an H.264 SPS NAL unit (best-effort fallback).
 * @param {Uint8Array} spsNalu
 * @returns {{ width: number, height: number } | null}
 */
export function parseH264SpsDimensions(spsNalu) {
  if (!spsNalu || spsNalu.byteLength < 5) return null;
  try {
    const rbsp = stripEmulationPrevention(spsNalu.subarray(1));
    const br = new BitReader(rbsp);
    const profileIdc = br.readBits(8);
    br.readBits(8); // constraint flags + reserved
    br.readBits(8); // level_idc
    br.readUE(); // seq_parameter_set_id

    const highProfiles = new Set([100, 110, 122, 244, 44, 83, 86, 118, 128, 138, 139, 134, 135]);
    let chromaFormatIdc = 1;
    if (highProfiles.has(profileIdc)) {
      chromaFormatIdc = br.readUE();
      if (chromaFormatIdc === 3) br.readBits(1); // separate_colour_plane_flag
      br.readUE(); // bit_depth_luma_minus8
      br.readUE(); // bit_depth_chroma_minus8
      br.readBits(1); // qpprime_y_zero_transform_bypass_flag
      const scalingPresent = br.readBits(1);
      if (scalingPresent) {
        const count = chromaFormatIdc !== 3 ? 8 : 12;
        for (let i = 0; i < count; i++) {
          if (br.readBits(1)) {
            const size = i < 6 ? 16 : 64;
            let lastScale = 8;
            let nextScale = 8;
            for (let j = 0; j < size; j++) {
              if (nextScale !== 0) {
                nextScale = (lastScale + br.readSE() + 256) % 256;
              }
              lastScale = nextScale === 0 ? lastScale : nextScale;
            }
          }
        }
      }
    }

    br.readUE(); // log2_max_frame_num_minus4
    const picOrderCntType = br.readUE();
    if (picOrderCntType === 0) {
      br.readUE();
    } else if (picOrderCntType === 1) {
      br.readBits(1);
      br.readSE();
      br.readSE();
      const numRefFrames = br.readUE();
      for (let i = 0; i < numRefFrames; i++) br.readSE();
    }
    br.readUE(); // max_num_ref_frames
    br.readBits(1); // gaps_in_frame_num_value_allowed_flag

    const picWidthInMbsMinus1 = br.readUE();
    const picHeightInMapUnitsMinus1 = br.readUE();
    const frameMbsOnlyFlag = br.readBits(1);
    if (!frameMbsOnlyFlag) br.readBits(1);
    br.readBits(1); // direct_8x8_inference_flag

    let cropLeft = 0;
    let cropRight = 0;
    let cropTop = 0;
    let cropBottom = 0;
    if (br.readBits(1)) {
      cropLeft = br.readUE();
      cropRight = br.readUE();
      cropTop = br.readUE();
      cropBottom = br.readUE();
    }

    const subWidthC = chromaFormatIdc === 1 || chromaFormatIdc === 2 ? 2 : 1;
    const subHeightC = chromaFormatIdc === 1 ? 2 : 1;
    const cropUnitX = chromaFormatIdc === 0 ? 1 : subWidthC;
    const cropUnitY = (chromaFormatIdc === 0 ? 1 : subHeightC) * (2 - frameMbsOnlyFlag);

    const width = (picWidthInMbsMinus1 + 1) * 16 - (cropLeft + cropRight) * cropUnitX;
    const height = (2 - frameMbsOnlyFlag) * (picHeightInMapUnitsMinus1 + 1) * 16 - (cropTop + cropBottom) * cropUnitY;
    if (width > 0 && height > 0 && width <= 8192 && height <= 8192) {
      return { width, height };
    }
  } catch {
    // Ignore malformed SPS
  }
  return null;
}

/**
 * Extract WebCodecs H.265/HEVC codec string from an HEVC SPS NAL unit.
 * Falls back safely to 'hvc1.1.6.L120.90' if SPS cannot be parsed.
 * @param {Uint8Array} spsNalu - Raw HEVC SPS NAL unit (type 33)
 * @returns {string}
 */
export function parseH265CodecFromSps(spsNalu) {
  if (!spsNalu || spsNalu.byteLength < 15) {
    return 'hvc1.1.6.L120.90';
  }
  try {
    // HEVC NAL header is 2 bytes
    const rbsp = stripEmulationPrevention(spsNalu.subarray(2));
    if (rbsp.byteLength < 13) return 'hvc1.1.6.L120.90';

    // byte 0: sps_video_parameter_set_id(4), sps_max_sub_layers_minus1(3), sps_temporal_id_nesting_flag(1)
    // byte 1: general_profile_space(2), general_tier_flag(1), general_profile_idc(5)
    const b1 = rbsp[1];
    const profileSpace = (b1 >> 6) & 0x03;
    const tierFlag = (b1 >> 5) & 0x01;
    const profileIdc = b1 & 0x1f;

    // bytes 2..5: general_profile_compatibility_flags (32 bits, reversed bit order in RFC 6381)
    const compatRaw =
      ((rbsp[2] << 24) | (rbsp[3] << 16) | (rbsp[4] << 8) | rbsp[5]) >>> 0;
    let compatRev = 0;
    for (let i = 0; i < 32; i++) {
      if ((compatRaw >>> i) & 1) {
        compatRev |= (1 << (31 - i));
      }
    }
    const compatHex = (compatRev >>> 0).toString(16).toUpperCase();

    // bytes 6..11: 6 constraint indicator bytes
    // byte 12: general_level_idc
    const levelIdc = rbsp[12];
    const spaceStr = ['', 'A', 'B', 'C'][profileSpace] || '';
    const tierChar = tierFlag ? 'H' : 'L';

    let lastNonZero = 5;
    while (lastNonZero > 0 && rbsp[6 + lastNonZero] === 0) {
      lastNonZero--;
    }
    const constraints = [];
    for (let i = 0; i <= lastNonZero; i++) {
      constraints.push(rbsp[6 + i].toString(16).toUpperCase());
    }

    return `hev1.${spaceStr}${profileIdc}.${compatHex}.${tierChar}${levelIdc}.${constraints.join('.')}`;
  } catch {
    return 'hvc1.1.6.L120.90';
  }
}

/* -------------------------------------------------------------------------- */
/*  ISO BMFF (fMP4) Box Builders                                              */
/* -------------------------------------------------------------------------- */

function concatBytes(...arrays) {
  let total = 0;
  for (const arr of arrays) {
    if (arr) total += arr.byteLength;
  }
  const out = new Uint8Array(total);
  let offset = 0;
  for (const arr of arrays) {
    if (!arr) continue;
    out.set(arr, offset);
    offset += arr.byteLength;
  }
  return out;
}

function asciiBytes(str) {
  const out = new Uint8Array(str.length);
  for (let i = 0; i < str.length; i++) {
    out[i] = str.charCodeAt(i) & 0xff;
  }
  return out;
}

function makeBox(type, ...payloads) {
  let size = 8;
  for (const p of payloads) {
    if (p) size += p.byteLength;
  }
  const box = new Uint8Array(size);
  const dv = new DataView(box.buffer);
  dv.setUint32(0, size, false);
  box[4] = type.charCodeAt(0);
  box[5] = type.charCodeAt(1);
  box[6] = type.charCodeAt(2);
  box[7] = type.charCodeAt(3);
  let offset = 8;
  for (const p of payloads) {
    if (!p) continue;
    box.set(p, offset);
    offset += p.byteLength;
  }
  return box;
}

function makeFullBox(type, version, flags, ...payloads) {
  const header = new Uint8Array(4);
  header[0] = version & 0xff;
  header[1] = (flags >> 16) & 0xff;
  header[2] = (flags >> 8) & 0xff;
  header[3] = flags & 0xff;
  return makeBox(type, header, ...payloads);
}

const UNITY_MATRIX = new Uint8Array([
  0x00, 0x01, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00,
  0x00, 0x00, 0x00, 0x00, 0x00, 0x01, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00,
  0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x40, 0x00, 0x00, 0x00,
]);

/**
 * Self-contained H.264 Annex-B -> fragmented MP4 muxer.
 */
export class Fmp4Muxer {
  constructor() {
    this._sps = null;
    this._pps = null;
    this._width = 1080;
    this._height = 2400;
    this._codec = 'avc1.64002a';
    this._sequenceNumber = 1;
    this._decodeTime = 0;
    this._lastPtsUs = null;
    this._defaultDuration = Math.round(TIMESCALE / 60); // 1500 ticks @ 90kHz (60fps)
  }

  get codec() {
    return this._codec;
  }

  get mimeType() {
    return `video/mp4; codecs="${this._codec}"`;
  }

  get hasConfig() {
    return Boolean(this._sps && this._pps);
  }

  reset() {
    this._sps = null;
    this._pps = null;
    this._sequenceNumber = 1;
    this._decodeTime = 0;
    this._lastPtsUs = null;
  }

  setDimensions(width, height) {
    if (width > 0 && height > 0) {
      this._width = width;
      this._height = height;
    }
  }

  /**
   * Update SPS/PPS from Annex-B NALUs. Returns true if SPS/PPS changed and a new init segment is needed.
   * @param {Uint8Array[]} nalus
   * @returns {boolean}
   */
  extractConfig(nalus) {
    let changed = false;
    for (const nalu of nalus) {
      if (!nalu || nalu.byteLength === 0) continue;
      const type = nalu[0] & 0x1f;
      if (type === 7) {
        if (!this._bytesEqual(this._sps, nalu)) {
          this._sps = new Uint8Array(nalu);
          this._codec = parseH264CodecFromSps(this._sps);
          const dims = parseH264SpsDimensions(this._sps);
          if (dims) {
            this._width = dims.width;
            this._height = dims.height;
          }
          changed = true;
        }
      } else if (type === 8) {
        if (!this._bytesEqual(this._pps, nalu)) {
          this._pps = new Uint8Array(nalu);
          changed = true;
        }
      }
    }
    return changed;
  }

  _bytesEqual(a, b) {
    if (!a || !b || a.byteLength !== b.byteLength) return false;
    for (let i = 0; i < a.byteLength; i++) {
      if (a[i] !== b[i]) return false;
    }
    return true;
  }

  /**
   * Build fMP4 initialization segment (`ftyp` + `moov`).
   * @returns {Uint8Array | null}
   */
  buildInitSegment() {
    if (!this._sps || !this._pps) return null;

    const ftyp = makeBox(
      'ftyp',
      asciiBytes('isom'),
      new Uint8Array([0x00, 0x00, 0x02, 0x00]),
      asciiBytes('isom'),
      asciiBytes('iso2'),
      asciiBytes('avc1'),
      asciiBytes('mp41'),
      asciiBytes('iso5'),
      asciiBytes('iso6')
    );

    const mvhdBody = new Uint8Array(96);
    const mvhdDv = new DataView(mvhdBody.buffer);
    mvhdDv.setUint32(8, TIMESCALE, false); // timescale
    mvhdDv.setUint32(12, 0, false); // duration
    mvhdDv.setUint32(16, 0x00010000, false); // rate 1.0
    mvhdDv.setUint16(20, 0x0100, false); // volume 1.0
    mvhdBody.set(UNITY_MATRIX, 32);
    mvhdDv.setUint32(92, 2, false); // next_track_ID
    const mvhd = makeFullBox('mvhd', 0, 0, mvhdBody);

    const tkhdBody = new Uint8Array(80);
    const tkhdDv = new DataView(tkhdBody.buffer);
    tkhdDv.setUint32(8, 1, false); // track_ID
    tkhdDv.setUint32(16, 0, false); // duration
    tkhdBody.set(UNITY_MATRIX, 36);
    tkhdDv.setUint32(72, (this._width << 16) >>> 0, false);
    tkhdDv.setUint32(76, (this._height << 16) >>> 0, false);
    const tkhd = makeFullBox('tkhd', 0, 0x000003, tkhdBody);

    const mdhdBody = new Uint8Array(20);
    const mdhdDv = new DataView(mdhdBody.buffer);
    mdhdDv.setUint32(8, TIMESCALE, false); // timescale
    mdhdDv.setUint32(12, 0, false); // duration
    mdhdDv.setUint16(16, 0x55c4, false); // language 'und'
    const mdhd = makeFullBox('mdhd', 0, 0, mdhdBody);

    const hdlrBody = concatBytes(
      new Uint8Array(4), // pre_defined
      asciiBytes('vide'),
      new Uint8Array(12), // reserved
      asciiBytes('VideoHandler\0')
    );
    const hdlr = makeFullBox('hdlr', 0, 0, hdlrBody);

    const vmhd = makeFullBox('vmhd', 0, 1, new Uint8Array(8));
    const urlBox = makeFullBox('url ', 0, 1);
    const dref = makeFullBox('dref', 0, 0, new Uint8Array([0, 0, 0, 1]), urlBox);
    const dinf = makeBox('dinf', dref);

    // avcC (ISO/IEC 14496-15)
    const spsLen = this._sps.byteLength;
    const ppsLen = this._pps.byteLength;
    const avcCBody = new Uint8Array(11 + spsLen + ppsLen);
    avcCBody[0] = 1; // configurationVersion
    avcCBody[1] = this._sps[1] || 0x64; // AVCProfileIndication
    avcCBody[2] = this._sps[2] || 0x00; // profile_compatibility
    avcCBody[3] = this._sps[3] || 0x2a; // AVCLevelIndication
    avcCBody[4] = 0xff; // 6 bits reserved (111111) + lengthSizeMinusOne (3 -> 4 bytes)
    avcCBody[5] = 0xe1; // 3 bits reserved (111) + numOfSequenceParameterSets (1)
    avcCBody[6] = (spsLen >> 8) & 0xff;
    avcCBody[7] = spsLen & 0xff;
    avcCBody.set(this._sps, 8);
    const ppsOffset = 8 + spsLen;
    avcCBody[ppsOffset] = 1; // numOfPictureParameterSets
    avcCBody[ppsOffset + 1] = (ppsLen >> 8) & 0xff;
    avcCBody[ppsOffset + 2] = ppsLen & 0xff;
    avcCBody.set(this._pps, ppsOffset + 3);
    const avcC = makeBox('avcC', avcCBody);

    const avc1Header = new Uint8Array(78);
    const avc1Dv = new DataView(avc1Header.buffer);
    avc1Dv.setUint16(6, 1, false); // data_reference_index
    avc1Dv.setUint16(24, this._width, false);
    avc1Dv.setUint16(26, this._height, false);
    avc1Dv.setUint32(28, 0x00480000, false); // horizresolution 72 dpi
    avc1Dv.setUint32(32, 0x00480000, false); // vertresolution 72 dpi
    avc1Dv.setUint16(40, 1, false); // frame_count
    avc1Dv.setUint16(74, 0x0018, false); // depth
    avc1Dv.setInt16(76, -1, false); // pre_defined
    const avc1 = makeBox('avc1', avc1Header, avcC);

    const stsd = makeFullBox('stsd', 0, 0, new Uint8Array([0, 0, 0, 1]), avc1);
    const stts = makeFullBox('stts', 0, 0, new Uint8Array(4));
    const stsc = makeFullBox('stsc', 0, 0, new Uint8Array(4));
    const stsz = makeFullBox('stsz', 0, 0, new Uint8Array(8));
    const stco = makeFullBox('stco', 0, 0, new Uint8Array(4));
    const stbl = makeBox('stbl', stsd, stts, stsc, stsz, stco);

    const minf = makeBox('minf', vmhd, dinf, stbl);
    const mdia = makeBox('mdia', mdhd, hdlr, minf);
    const trak = makeBox('trak', tkhd, mdia);

    const trexBody = new Uint8Array(20);
    const trexDv = new DataView(trexBody.buffer);
    trexDv.setUint32(0, 1, false); // track_ID
    trexDv.setUint32(4, 1, false); // default_sample_description_index
    trexDv.setUint32(8, this._defaultDuration, false); // default_sample_duration
    trexDv.setUint32(12, 0, false); // default_sample_size
    trexDv.setUint32(16, 0x01010000, false); // default_sample_flags (non-sync)
    const trex = makeFullBox('trex', 0, 0, trexBody);
    const mvex = makeBox('mvex', trex);

    const moov = makeBox('moov', mvhd, trak, mvex);
    return concatBytes(ftyp, moov);
  }

  /**
   * Build an fMP4 media segment (`moof` + `mdat`) for a single H.264 access unit.
   * @param {Uint8Array[]} nalus - NAL units for this frame
   * @param {boolean} isKeyFrame
   * @param {number | bigint} ptsUs
   * @returns {Uint8Array | null}
   */
  buildMediaSegment(nalus, isKeyFrame, ptsUs) {
    // Filter to slice/SEI NALUs (exclude SPS/PPS/AUD since config is in avcC)
    const sampleNalus = [];
    let hasVcl = false;
    let detectedIdr = false;

    for (const nalu of nalus) {
      if (!nalu || nalu.byteLength === 0) continue;
      const type = nalu[0] & 0x1f;
      if (type === 7 || type === 8 || type === 9) continue;
      if (type === 5) {
        hasVcl = true;
        detectedIdr = true;
      } else if (type >= 1 && type <= 4) {
        hasVcl = true;
      }
      sampleNalus.push(nalu);
    }

    if (!hasVcl || sampleNalus.length === 0) return null;

    // Pack NALUs into length-prefixed AVCC buffer
    let payloadSize = 0;
    for (const nalu of sampleNalus) {
      payloadSize += 4 + nalu.byteLength;
    }
    const avccPayload = new Uint8Array(payloadSize);
    const avccDv = new DataView(avccPayload.buffer);
    let offset = 0;
    for (const nalu of sampleNalus) {
      avccDv.setUint32(offset, nalu.byteLength, false);
      offset += 4;
      avccPayload.set(nalu, offset);
      offset += nalu.byteLength;
    }

    // Calculate frame duration in 90kHz ticks
    let duration = this._defaultDuration;
    const ptsNum = typeof ptsUs === 'bigint' ? Number(ptsUs) : Number(ptsUs || 0);
    if (this._lastPtsUs !== null && ptsNum > this._lastPtsUs) {
      const deltaUs = ptsNum - this._lastPtsUs;
      if (deltaUs > 1000 && deltaUs < 500000) {
        duration = Math.max(300, Math.round((deltaUs * TIMESCALE) / 1000000));
      }
    }
    if (ptsNum > 0) {
      this._lastPtsUs = ptsNum;
    }

    const seqNum = this._sequenceNumber++;
    const mfhdBody = new Uint8Array(4);
    new DataView(mfhdBody.buffer).setUint32(0, seqNum, false);
    const mfhd = makeFullBox('mfhd', 0, 0, mfhdBody);

    // tfhd: flags = 0x020000 (default-base-is-moof)
    const tfhdBody = new Uint8Array(4);
    new DataView(tfhdBody.buffer).setUint32(0, 1, false);
    const tfhd = makeFullBox('tfhd', 0, 0x020000, tfhdBody);

    // tfdt version 1 (64-bit baseMediaDecodeTime)
    const tfdtBody = new Uint8Array(8);
    const tfdtDv = new DataView(tfdtBody.buffer);
    const hi = Math.floor(this._decodeTime / 0x100000000);
    const lo = this._decodeTime >>> 0;
    tfdtDv.setUint32(0, hi, false);
    tfdtDv.setUint32(4, lo, false);
    const tfdt = makeFullBox('tfdt', 1, 0, tfdtBody);

    // trun: flags = 0x000701 (data-offset + sample-duration + sample-size + sample-flags)
    const key = isKeyFrame || detectedIdr;
    const sampleFlags = key ? 0x02000000 : 0x01010000;
    const trunBody = new Uint8Array(20);
    const trunDv = new DataView(trunBody.buffer);
    trunDv.setUint32(0, 1, false); // sample_count
    trunDv.setInt32(4, 0, false); // data_offset (patched below)
    trunDv.setUint32(8, duration, false);
    trunDv.setUint32(12, avccPayload.byteLength, false);
    trunDv.setUint32(16, sampleFlags, false);
    const trun = makeFullBox('trun', 0, 0x000701, trunBody);

    const traf = makeBox('traf', tfhd, tfdt, trun);
    const moof = makeBox('moof', mfhd, traf);

    // Patch trun data_offset = moof.byteLength + 8 (mdat header size)
    // Offset of data_offset inside moof: moof(8) + mfhd(16) + traf(8) + tfhd(16) + tfdt(20) + trunHeader(12) + sampleCount(4)
    const dataOffsetPos = 8 + mfhd.byteLength + 8 + tfhd.byteLength + tfdt.byteLength + 12 + 4;
    new DataView(moof.buffer).setInt32(dataOffsetPos, moof.byteLength + 8, false);

    const mdat = makeBox('mdat', avccPayload);
    this._decodeTime += duration;

    return concatBytes(moof, mdat);
  }
}

/**
 * MSE fallback video renderer: feeds fMP4 segments into a hidden <video> element
 * and paints decoded frames onto the target <canvas> via requestAnimationFrame.
 */
export class MseVideoFallback {
  /**
   * @param {HTMLCanvasElement} canvas
   * @param {{ onFrame?: () => void, onError?: (err: Error) => void }} [callbacks]
   */
  constructor(canvas, callbacks = {}) {
    this._canvas = canvas;
    this._ctx = canvas ? canvas.getContext('2d', { alpha: false, desynchronized: true }) : null;
    this._onFrame = callbacks.onFrame || null;
    this._onError = callbacks.onError || null;

    this._muxer = new Fmp4Muxer();
    this._video = null;
    this._mediaSource = null;
    this._objectUrl = null;
    this._sourceBuffer = null;
    this._queue = [];
    this._waitingForKeyframe = true;
    this._needsInitSegment = true;
    this._rafId = 0;
    this._lastVideoTime = -1;
    this._destroyed = false;
    this._trimCounter = 0;
    this._width = 1080;
    this._height = 2400;
  }

  static isSupported(codec = 'avc1.64002a') {
    return (
      typeof MediaSource !== 'undefined' &&
      typeof MediaSource.isTypeSupported === 'function' &&
      MediaSource.isTypeSupported(`video/mp4; codecs="${codec}"`)
    );
  }

  configureMeta({ width, height }) {
    if (width > 0 && height > 0) {
      const changed = width !== this._width || height !== this._height;
      this._width = width;
      this._height = height;
      this._muxer.setDimensions(width, height);
      if (this._canvas) {
        this._canvas.width = width;
        this._canvas.height = height;
      }
      if (changed && this._mediaSource) {
        this._resetPipeline();
      }
    }
  }

  /**
   * Feed an Annex-B H.264 packet into the MSE fallback pipeline.
   * @param {{ isConfig: boolean, isKeyFrame: boolean, ptsUs: number | bigint, data: Uint8Array }} packet
   */
  feedPacket(packet) {
    if (this._destroyed || !packet || !packet.data || packet.data.byteLength === 0) return;

    const nalus = splitAnnexBNalus(packet.data);
    if (nalus.length === 0) return;

    const configChanged = this._muxer.extractConfig(nalus);
    if (configChanged && this._muxer.hasConfig) {
      if (this._mediaSource) {
        this._resetPipeline();
      }
      this._needsInitSegment = true;
      this._waitingForKeyframe = true;
    }

    if (!this._muxer.hasConfig) return;

    if (!this._mediaSource) {
      this._initMediaSource();
    }

    if (this._needsInitSegment) {
      const initSeg = this._muxer.buildInitSegment();
      if (initSeg) {
        this._enqueue(initSeg, true);
        this._needsInitSegment = false;
      }
    }

    if (packet.isConfig) {
      // Check if config packet ALSO includes an IDR slice; if not, stop here.
      const hasSlice = nalus.some((n) => {
        const t = n[0] & 0x1f;
        return t >= 1 && t <= 5;
      });
      if (!hasSlice) return;
    }

    const isIdr = packet.isKeyFrame || nalus.some((n) => (n[0] & 0x1f) === 5);
    if (this._waitingForKeyframe) {
      if (!isIdr) return;
      this._waitingForKeyframe = false;
    }

    const mediaSeg = this._muxer.buildMediaSegment(nalus, isIdr, packet.ptsUs);
    if (!mediaSeg) return;

    // Prevent unbounded latency backlog in MSE queue
    if (this._queue.length > 6) {
      if (isIdr) {
        // Keep only init segments + this fresh keyframe
        this._queue = this._queue.filter((item) => item.isInit);
      } else {
        // Wait for next keyframe to resync cleanly
        this._waitingForKeyframe = true;
        return;
      }
    }

    this._enqueue(mediaSeg, false);
  }

  _initMediaSource() {
    if (typeof document === 'undefined' || typeof MediaSource === 'undefined') {
      this._reportError(new Error('MSE fallback unavailable in this environment'));
      return;
    }

    this._cleanupMediaElements();

    const video = document.createElement('video');
    video.muted = true;
    video.autoplay = true;
    video.playsInline = true;
    video.style.position = 'fixed';
    video.style.left = '-9999px';
    video.style.width = '1px';
    video.style.height = '1px';
    video.style.opacity = '0';
    video.style.pointerEvents = 'none';

    const ms = new MediaSource();
    this._video = video;
    this._mediaSource = ms;
    this._objectUrl = URL.createObjectURL(ms);
    video.src = this._objectUrl;

    ms.addEventListener('sourceopen', () => {
      if (this._destroyed || this._mediaSource !== ms) return;
      try {
        const mime = this._muxer.mimeType;
        if (!MediaSource.isTypeSupported(mime)) {
          throw new Error(`Unsupported MSE MIME type: ${mime}`);
        }
        const sb = ms.addSourceBuffer(mime);
        sb.mode = 'segments';
        sb.addEventListener('updateend', () => this._flushQueue());
        sb.addEventListener('error', () => {
          this._waitingForKeyframe = true;
        });
        this._sourceBuffer = sb;
        this._flushQueue();
        video.play().catch(() => {});
      } catch (err) {
        this._reportError(err instanceof Error ? err : new Error(String(err)));
      }
    });

    this._startRenderLoop();
  }

  _enqueue(segment, isInit) {
    this._queue.push({ segment, isInit });
    this._flushQueue();
  }

  _flushQueue() {
    if (this._destroyed || !this._sourceBuffer || this._sourceBuffer.updating) return;
    if (!this._mediaSource || this._mediaSource.readyState !== 'open') return;

    // Periodically trim old buffered history so SourceBuffer never overflows
    this._trimCounter++;
    if (this._trimCounter >= 45 && this._video && this._sourceBuffer.buffered.length > 0) {
      this._trimCounter = 0;
      const start = this._sourceBuffer.buffered.start(0);
      const safeEnd = this._video.currentTime - 2.0;
      if (safeEnd > start + 0.5) {
        try {
          this._sourceBuffer.remove(start, safeEnd);
          return;
        } catch {
          // Ignore range trim error
        }
      }
    }

    if (this._queue.length === 0) return;
    const next = this._queue.shift();
    try {
      this._sourceBuffer.appendBuffer(next.segment);
    } catch (err) {
      if (err && err.name === 'QuotaExceededError') {
        this._queue.unshift(next);
        if (this._sourceBuffer.buffered.length > 0 && this._video) {
          try {
            const start = this._sourceBuffer.buffered.start(0);
            const end = Math.max(start + 0.1, this._video.currentTime - 0.5);
            this._sourceBuffer.remove(start, end);
            return;
          } catch {
            // Fall through to reset
          }
        }
      }
      this._waitingForKeyframe = true;
    }
  }

  _startRenderLoop() {
    if (this._rafId || typeof requestAnimationFrame !== 'function') return;

    const tick = () => {
      if (this._destroyed) return;
      this._rafId = requestAnimationFrame(tick);

      const video = this._video;
      if (!video || video.readyState < 2 || !this._ctx || !this._canvas) return;

      // Chase live edge to minimize MSE latency
      if (video.buffered && video.buffered.length > 0) {
        const liveEnd = video.buffered.end(video.buffered.length - 1);
        const lag = liveEnd - video.currentTime;
        if (lag > 0.25) {
          video.currentTime = Math.max(0, liveEnd - 0.03);
        }
        if (video.paused) {
          video.play().catch(() => {});
        }
      }

      if (video.currentTime !== this._lastVideoTime) {
        this._lastVideoTime = video.currentTime;
        if (video.videoWidth > 0 && video.videoHeight > 0) {
          if (this._canvas.width !== video.videoWidth || this._canvas.height !== video.videoHeight) {
            this._canvas.width = video.videoWidth;
            this._canvas.height = video.videoHeight;
          }
        }
        this._ctx.drawImage(video, 0, 0, this._canvas.width, this._canvas.height);
        if (this._onFrame) this._onFrame();
      }
    };

    this._rafId = requestAnimationFrame(tick);
  }

  _resetPipeline() {
    this._queue = [];
    this._needsInitSegment = true;
    this._waitingForKeyframe = true;
    this._lastVideoTime = -1;
    this._cleanupMediaElements();
  }

  _cleanupMediaElements() {
    if (this._sourceBuffer && this._mediaSource && this._mediaSource.readyState === 'open') {
      try {
        this._mediaSource.removeSourceBuffer(this._sourceBuffer);
      } catch {
        // Ignore cleanup errors
      }
    }
    this._sourceBuffer = null;
    this._mediaSource = null;

    if (this._video) {
      try {
        this._video.pause();
        this._video.removeAttribute('src');
        this._video.load();
      } catch {
        // Ignore
      }
      this._video = null;
    }

    if (this._objectUrl) {
      try {
        URL.revokeObjectURL(this._objectUrl);
      } catch {
        // Ignore
      }
      this._objectUrl = null;
    }
  }

  _reportError(err) {
    if (this._onError) this._onError(err);
  }

  reset() {
    this._muxer.reset();
    this._resetPipeline();
  }

  close() {
    this._destroyed = true;
    if (this._rafId && typeof cancelAnimationFrame === 'function') {
      cancelAnimationFrame(this._rafId);
      this._rafId = 0;
    }
    this._queue = [];
    this._cleanupMediaElements();
  }
}
