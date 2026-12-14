/**
 * Android KeyEvent keycodes and META modifier bitmasks + DOM KeyboardEvent mapping.
 * Reference: android.view.KeyEvent
 */

export const ANDROID_KEYCODES = Object.freeze({
  KEYCODE_UNKNOWN: 0,
  KEYCODE_SOFT_LEFT: 1,
  KEYCODE_SOFT_RIGHT: 2,
  KEYCODE_HOME: 3,
  KEYCODE_BACK: 4,
  KEYCODE_CALL: 5,
  KEYCODE_ENDCALL: 6,

  // Digits 0-9
  KEYCODE_0: 7,
  KEYCODE_1: 8,
  KEYCODE_2: 9,
  KEYCODE_3: 10,
  KEYCODE_4: 11,
  KEYCODE_5: 12,
  KEYCODE_6: 13,
  KEYCODE_7: 14,
  KEYCODE_8: 15,
  KEYCODE_9: 16,
  KEYCODE_STAR: 17,
  KEYCODE_POUND: 18,

  // D-Pad / Navigation
  KEYCODE_DPAD_UP: 19,
  KEYCODE_DPAD_DOWN: 20,
  KEYCODE_DPAD_LEFT: 21,
  KEYCODE_DPAD_RIGHT: 22,
  KEYCODE_DPAD_CENTER: 23,

  // Hardware / System
  KEYCODE_VOLUME_UP: 24,
  KEYCODE_VOLUME_DOWN: 25,
  KEYCODE_POWER: 26,
  KEYCODE_CAMERA: 27,
  KEYCODE_CLEAR: 28,

  // Letters A-Z
  KEYCODE_A: 29,
  KEYCODE_B: 30,
  KEYCODE_C: 31,
  KEYCODE_D: 32,
  KEYCODE_E: 33,
  KEYCODE_F: 34,
  KEYCODE_G: 35,
  KEYCODE_H: 36,
  KEYCODE_I: 37,
  KEYCODE_J: 38,
  KEYCODE_K: 39,
  KEYCODE_L: 40,
  KEYCODE_M: 41,
  KEYCODE_N: 42,
  KEYCODE_O: 43,
  KEYCODE_P: 44,
  KEYCODE_Q: 45,
  KEYCODE_R: 46,
  KEYCODE_S: 47,
  KEYCODE_T: 48,
  KEYCODE_U: 49,
  KEYCODE_V: 50,
  KEYCODE_W: 51,
  KEYCODE_X: 52,
  KEYCODE_Y: 53,
  KEYCODE_Z: 54,

  // Punctuation & Whitespace
  KEYCODE_COMMA: 55,
  KEYCODE_PERIOD: 56,
  KEYCODE_ALT_LEFT: 57,
  KEYCODE_ALT_RIGHT: 58,
  KEYCODE_SHIFT_LEFT: 59,
  KEYCODE_SHIFT_RIGHT: 60,
  KEYCODE_TAB: 61,
  KEYCODE_SPACE: 62,
  KEYCODE_SYM: 63,
  KEYCODE_EXPLORER: 64,
  KEYCODE_ENVELOPE: 65,
  KEYCODE_ENTER: 66,
  KEYCODE_DEL: 67,
  KEYCODE_GRAVE: 68,
  KEYCODE_MINUS: 69,
  KEYCODE_EQUALS: 70,
  KEYCODE_LEFT_BRACKET: 71,
  KEYCODE_RIGHT_BRACKET: 72,
  KEYCODE_BACKSLASH: 73,
  KEYCODE_SEMICOLON: 74,
  KEYCODE_APOSTROPHE: 75,
  KEYCODE_SLASH: 76,
  KEYCODE_AT: 77,
  KEYCODE_NUM: 78,
  KEYCODE_HEADSETHOOK: 79,
  KEYCODE_FOCUS: 80,
  KEYCODE_PLUS: 81,
  KEYCODE_MENU: 82,
  KEYCODE_NOTIFICATION: 83,
  KEYCODE_SEARCH: 84,

  // Media
  KEYCODE_MEDIA_PLAY_PAUSE: 85,
  KEYCODE_MEDIA_STOP: 86,
  KEYCODE_MEDIA_NEXT: 87,
  KEYCODE_MEDIA_PREVIOUS: 88,
  KEYCODE_MEDIA_REWIND: 89,
  KEYCODE_MEDIA_FAST_FORWARD: 90,
  KEYCODE_MUTE: 91,

  // Extended navigation & modifiers
  KEYCODE_PAGE_UP: 92,
  KEYCODE_PAGE_DOWN: 93,
  KEYCODE_ESCAPE: 111,
  KEYCODE_FORWARD_DEL: 112,
  KEYCODE_CTRL_LEFT: 113,
  KEYCODE_CTRL_RIGHT: 114,
  KEYCODE_CAPS_LOCK: 115,
  KEYCODE_SCROLL_LOCK: 116,
  KEYCODE_META_LEFT: 117,
  KEYCODE_META_RIGHT: 118,
  KEYCODE_FUNCTION: 119,
  KEYCODE_SYSRQ: 120,
  KEYCODE_BREAK: 121,
  KEYCODE_MOVE_HOME: 122,
  KEYCODE_MOVE_END: 123,
  KEYCODE_INSERT: 124,
  KEYCODE_FORWARD: 125,
  KEYCODE_MEDIA_PLAY: 126,
  KEYCODE_MEDIA_PAUSE: 127,

  // Function keys F1-F12
  KEYCODE_F1: 131,
  KEYCODE_F2: 132,
  KEYCODE_F3: 133,
  KEYCODE_F4: 134,
  KEYCODE_F5: 135,
  KEYCODE_F6: 136,
  KEYCODE_F7: 137,
  KEYCODE_F8: 138,
  KEYCODE_F9: 139,
  KEYCODE_F10: 140,
  KEYCODE_F11: 141,
  KEYCODE_F12: 142,

  // Numpad
  KEYCODE_NUM_LOCK: 143,
  KEYCODE_NUMPAD_0: 144,
  KEYCODE_NUMPAD_1: 145,
  KEYCODE_NUMPAD_2: 146,
  KEYCODE_NUMPAD_3: 147,
  KEYCODE_NUMPAD_4: 148,
  KEYCODE_NUMPAD_5: 149,
  KEYCODE_NUMPAD_6: 150,
  KEYCODE_NUMPAD_7: 151,
  KEYCODE_NUMPAD_8: 152,
  KEYCODE_NUMPAD_9: 153,
  KEYCODE_NUMPAD_DIVIDE: 154,
  KEYCODE_NUMPAD_MULTIPLY: 155,
  KEYCODE_NUMPAD_SUBTRACT: 156,
  KEYCODE_NUMPAD_ADD: 157,
  KEYCODE_NUMPAD_DOT: 158,
  KEYCODE_NUMPAD_COMMA: 159,
  KEYCODE_NUMPAD_ENTER: 160,
  KEYCODE_NUMPAD_EQUALS: 161,
  KEYCODE_NUMPAD_LEFT_PAREN: 162,
  KEYCODE_NUMPAD_RIGHT_PAREN: 163,

  // System / Power / Clipboard
  KEYCODE_VOLUME_MUTE: 164,
  KEYCODE_APP_SWITCH: 187,
  KEYCODE_BRIGHTNESS_DOWN: 220,
  KEYCODE_BRIGHTNESS_UP: 221,
  KEYCODE_SLEEP: 223,
  KEYCODE_WAKEUP: 224,
  KEYCODE_SOFT_SLEEP: 276,
  KEYCODE_CUT: 277,
  KEYCODE_COPY: 278,
  KEYCODE_PASTE: 279,
});

export const ANDROID_META = Object.freeze({
  META_NONE: 0,
  META_SHIFT_ON: 0x00000001,
  META_ALT_ON: 0x00000002,
  META_SYM_ON: 0x00000004,
  META_FUNCTION_ON: 0x00000008,
  META_ALT_LEFT_ON: 0x00000010,
  META_ALT_RIGHT_ON: 0x00000020,
  META_SHIFT_LEFT_ON: 0x00000040,
  META_SHIFT_RIGHT_ON: 0x00000080,
  META_CTRL_ON: 0x00001000,
  META_CTRL_LEFT_ON: 0x00002000,
  META_CTRL_RIGHT_ON: 0x00004000,
  META_META_ON: 0x00010000,
  META_META_LEFT_ON: 0x00020000,
  META_META_RIGHT_ON: 0x00040000,
  META_CAPS_LOCK_ON: 0x00100000,
  META_NUM_LOCK_ON: 0x00200000,
  META_SCROLL_LOCK_ON: 0x00400000,
});

const K = ANDROID_KEYCODES;

/**
 * Primary mapping from DOM KeyboardEvent.code -> Android keycode.
 * Physical key codes stay consistent regardless of Shift/CapsLock/layout.
 */
export const DOM_CODE_TO_ANDROID = Object.freeze({
  // Letters
  KeyA: K.KEYCODE_A,
  KeyB: K.KEYCODE_B,
  KeyC: K.KEYCODE_C,
  KeyD: K.KEYCODE_D,
  KeyE: K.KEYCODE_E,
  KeyF: K.KEYCODE_F,
  KeyG: K.KEYCODE_G,
  KeyH: K.KEYCODE_H,
  KeyI: K.KEYCODE_I,
  KeyJ: K.KEYCODE_J,
  KeyK: K.KEYCODE_K,
  KeyL: K.KEYCODE_L,
  KeyM: K.KEYCODE_M,
  KeyN: K.KEYCODE_N,
  KeyO: K.KEYCODE_O,
  KeyP: K.KEYCODE_P,
  KeyQ: K.KEYCODE_Q,
  KeyR: K.KEYCODE_R,
  KeyS: K.KEYCODE_S,
  KeyT: K.KEYCODE_T,
  KeyU: K.KEYCODE_U,
  KeyV: K.KEYCODE_V,
  KeyW: K.KEYCODE_W,
  KeyX: K.KEYCODE_X,
  KeyY: K.KEYCODE_Y,
  KeyZ: K.KEYCODE_Z,

  // Digits
  Digit0: K.KEYCODE_0,
  Digit1: K.KEYCODE_1,
  Digit2: K.KEYCODE_2,
  Digit3: K.KEYCODE_3,
  Digit4: K.KEYCODE_4,
  Digit5: K.KEYCODE_5,
  Digit6: K.KEYCODE_6,
  Digit7: K.KEYCODE_7,
  Digit8: K.KEYCODE_8,
  Digit9: K.KEYCODE_9,

  // Punctuation & symbols
  Backquote: K.KEYCODE_GRAVE,
  Minus: K.KEYCODE_MINUS,
  Equal: K.KEYCODE_EQUALS,
  BracketLeft: K.KEYCODE_LEFT_BRACKET,
  BracketRight: K.KEYCODE_RIGHT_BRACKET,
  Backslash: K.KEYCODE_BACKSLASH,
  IntlBackslash: K.KEYCODE_BACKSLASH,
  Semicolon: K.KEYCODE_SEMICOLON,
  Quote: K.KEYCODE_APOSTROPHE,
  Comma: K.KEYCODE_COMMA,
  Period: K.KEYCODE_PERIOD,
  Slash: K.KEYCODE_SLASH,

  // Editing & whitespace
  Space: K.KEYCODE_SPACE,
  Tab: K.KEYCODE_TAB,
  Enter: K.KEYCODE_ENTER,
  Backspace: K.KEYCODE_DEL,
  Delete: K.KEYCODE_FORWARD_DEL,
  Insert: K.KEYCODE_INSERT,
  Escape: K.KEYCODE_ESCAPE,

  // Arrows & navigation
  ArrowUp: K.KEYCODE_DPAD_UP,
  ArrowDown: K.KEYCODE_DPAD_DOWN,
  ArrowLeft: K.KEYCODE_DPAD_LEFT,
  ArrowRight: K.KEYCODE_DPAD_RIGHT,
  Home: K.KEYCODE_MOVE_HOME,
  End: K.KEYCODE_MOVE_END,
  PageUp: K.KEYCODE_PAGE_UP,
  PageDown: K.KEYCODE_PAGE_DOWN,

  // Modifiers & locks
  ShiftLeft: K.KEYCODE_SHIFT_LEFT,
  ShiftRight: K.KEYCODE_SHIFT_RIGHT,
  ControlLeft: K.KEYCODE_CTRL_LEFT,
  ControlRight: K.KEYCODE_CTRL_RIGHT,
  AltLeft: K.KEYCODE_ALT_LEFT,
  AltRight: K.KEYCODE_ALT_RIGHT,
  MetaLeft: K.KEYCODE_META_LEFT,
  MetaRight: K.KEYCODE_META_RIGHT,
  CapsLock: K.KEYCODE_CAPS_LOCK,
  NumLock: K.KEYCODE_NUM_LOCK,
  ScrollLock: K.KEYCODE_SCROLL_LOCK,
  ContextMenu: K.KEYCODE_MENU,
  PrintScreen: K.KEYCODE_SYSRQ,
  Pause: K.KEYCODE_BREAK,

  // Function keys
  F1: K.KEYCODE_F1,
  F2: K.KEYCODE_F2,
  F3: K.KEYCODE_F3,
  F4: K.KEYCODE_F4,
  F5: K.KEYCODE_F5,
  F6: K.KEYCODE_F6,
  F7: K.KEYCODE_F7,
  F8: K.KEYCODE_F8,
  F9: K.KEYCODE_F9,
  F10: K.KEYCODE_F10,
  F11: K.KEYCODE_F11,
  F12: K.KEYCODE_F12,

  // Numpad
  Numpad0: K.KEYCODE_NUMPAD_0,
  Numpad1: K.KEYCODE_NUMPAD_1,
  Numpad2: K.KEYCODE_NUMPAD_2,
  Numpad3: K.KEYCODE_NUMPAD_3,
  Numpad4: K.KEYCODE_NUMPAD_4,
  Numpad5: K.KEYCODE_NUMPAD_5,
  Numpad6: K.KEYCODE_NUMPAD_6,
  Numpad7: K.KEYCODE_NUMPAD_7,
  Numpad8: K.KEYCODE_NUMPAD_8,
  Numpad9: K.KEYCODE_NUMPAD_9,
  NumpadDivide: K.KEYCODE_NUMPAD_DIVIDE,
  NumpadMultiply: K.KEYCODE_NUMPAD_MULTIPLY,
  NumpadSubtract: K.KEYCODE_NUMPAD_SUBTRACT,
  NumpadAdd: K.KEYCODE_NUMPAD_ADD,
  NumpadDecimal: K.KEYCODE_NUMPAD_DOT,
  NumpadComma: K.KEYCODE_NUMPAD_COMMA,
  NumpadEnter: K.KEYCODE_NUMPAD_ENTER,
  NumpadEqual: K.KEYCODE_NUMPAD_EQUALS,

  // Media / hardware keys
  AudioVolumeUp: K.KEYCODE_VOLUME_UP,
  AudioVolumeDown: K.KEYCODE_VOLUME_DOWN,
  AudioVolumeMute: K.KEYCODE_VOLUME_MUTE,
  MediaPlayPause: K.KEYCODE_MEDIA_PLAY_PAUSE,
  MediaStop: K.KEYCODE_MEDIA_STOP,
  MediaTrackNext: K.KEYCODE_MEDIA_NEXT,
  MediaTrackPrevious: K.KEYCODE_MEDIA_PREVIOUS,
  BrowserBack: K.KEYCODE_BACK,
  BrowserForward: K.KEYCODE_FORWARD,
  BrowserHome: K.KEYCODE_HOME,
  BrowserSearch: K.KEYCODE_SEARCH,
  Power: K.KEYCODE_POWER,
});

/**
 * Fallback mapping from DOM KeyboardEvent.key -> Android keycode
 * (useful on Android soft keyboards / VR virtual keyboards where event.code may be empty or 'Unidentified').
 */
export const DOM_KEY_TO_ANDROID = Object.freeze({
  Enter: K.KEYCODE_ENTER,
  Backspace: K.KEYCODE_DEL,
  Delete: K.KEYCODE_FORWARD_DEL,
  Tab: K.KEYCODE_TAB,
  Escape: K.KEYCODE_ESCAPE,
  ' ': K.KEYCODE_SPACE,
  ArrowUp: K.KEYCODE_DPAD_UP,
  ArrowDown: K.KEYCODE_DPAD_DOWN,
  ArrowLeft: K.KEYCODE_DPAD_LEFT,
  ArrowRight: K.KEYCODE_DPAD_RIGHT,
  Home: K.KEYCODE_MOVE_HOME,
  End: K.KEYCODE_MOVE_END,
  PageUp: K.KEYCODE_PAGE_UP,
  PageDown: K.KEYCODE_PAGE_DOWN,
  Insert: K.KEYCODE_INSERT,
  GoBack: K.KEYCODE_BACK,
  GoHome: K.KEYCODE_HOME,
  AppSwitch: K.KEYCODE_APP_SWITCH,
  Power: K.KEYCODE_POWER,
  AudioVolumeUp: K.KEYCODE_VOLUME_UP,
  AudioVolumeDown: K.KEYCODE_VOLUME_DOWN,
  AudioVolumeMute: K.KEYCODE_VOLUME_MUTE,
  MediaPlayPause: K.KEYCODE_MEDIA_PLAY_PAUSE,
  ',': K.KEYCODE_COMMA,
  '.': K.KEYCODE_PERIOD,
  '-': K.KEYCODE_MINUS,
  '=': K.KEYCODE_EQUALS,
  '[': K.KEYCODE_LEFT_BRACKET,
  ']': K.KEYCODE_RIGHT_BRACKET,
  '\\': K.KEYCODE_BACKSLASH,
  ';': K.KEYCODE_SEMICOLON,
  "'": K.KEYCODE_APOSTROPHE,
  '/': K.KEYCODE_SLASH,
  '`': K.KEYCODE_GRAVE,
  '+': K.KEYCODE_PLUS,
  '@': K.KEYCODE_AT,
  '*': K.KEYCODE_STAR,
  '#': K.KEYCODE_POUND,
});

/**
 * Navigation & system shortcut names -> Android keycodes.
 */
export const SYSTEM_ACTION_KEYCODES = Object.freeze({
  home: K.KEYCODE_HOME,
  back: K.KEYCODE_BACK,
  recents: K.KEYCODE_APP_SWITCH,
  app_switch: K.KEYCODE_APP_SWITCH,
  power: K.KEYCODE_POWER,
  wake: K.KEYCODE_WAKEUP,
  sleep: K.KEYCODE_SLEEP,
  volume_up: K.KEYCODE_VOLUME_UP,
  volume_down: K.KEYCODE_VOLUME_DOWN,
  volume_mute: K.KEYCODE_VOLUME_MUTE,
  menu: K.KEYCODE_MENU,
  enter: K.KEYCODE_ENTER,
  backspace: K.KEYCODE_DEL,
  escape: K.KEYCODE_ESCAPE,
  tab: K.KEYCODE_TAB,
  copy: K.KEYCODE_COPY,
  paste: K.KEYCODE_PASTE,
  cut: K.KEYCODE_CUT,
});

/**
 * Compute Android META_* bitmask from a DOM KeyboardEvent.
 * @param {KeyboardEvent | Object} event
 * @returns {number}
 */
export function getAndroidMetaState(event) {
  if (!event) return ANDROID_META.META_NONE;
  let meta = 0;

  if (event.shiftKey) {
    meta |= ANDROID_META.META_SHIFT_ON | ANDROID_META.META_SHIFT_LEFT_ON;
  }
  if (event.ctrlKey) {
    meta |= ANDROID_META.META_CTRL_ON | ANDROID_META.META_CTRL_LEFT_ON;
  }
  if (event.altKey) {
    meta |= ANDROID_META.META_ALT_ON | ANDROID_META.META_ALT_LEFT_ON;
  }
  if (event.metaKey) {
    meta |= ANDROID_META.META_META_ON | ANDROID_META.META_META_LEFT_ON;
  }
  if (typeof event.getModifierState === 'function') {
    if (event.getModifierState('CapsLock')) meta |= ANDROID_META.META_CAPS_LOCK_ON;
    if (event.getModifierState('NumLock')) meta |= ANDROID_META.META_NUM_LOCK_ON;
    if (event.getModifierState('ScrollLock')) meta |= ANDROID_META.META_SCROLL_LOCK_ON;
  }

  return meta;
}

/**
 * Map a single ASCII character to { keycode, shift } for soft-keyboard fallbacks.
 * @param {string} ch
 * @returns {{ keycode: number, shift: boolean } | null}
 */
function asciiCharToAndroidKey(ch) {
  if (!ch || ch.length !== 1) return null;
  const code = ch.charCodeAt(0);
  if (code >= 97 && code <= 122) {
    return { keycode: K.KEYCODE_A + (code - 97), shift: false };
  }
  if (code >= 65 && code <= 90) {
    return { keycode: K.KEYCODE_A + (code - 65), shift: true };
  }
  if (code >= 48 && code <= 57) {
    return { keycode: K.KEYCODE_0 + (code - 48), shift: false };
  }

  // Shifted US-ANSI symbols
  const shiftedMap = {
    '!': K.KEYCODE_1,
    '@': K.KEYCODE_2,
    '#': K.KEYCODE_3,
    '$': K.KEYCODE_4,
    '%': K.KEYCODE_5,
    '^': K.KEYCODE_6,
    '&': K.KEYCODE_7,
    '*': K.KEYCODE_8,
    '(': K.KEYCODE_9,
    ')': K.KEYCODE_0,
    '_': K.KEYCODE_MINUS,
    '+': K.KEYCODE_EQUALS,
    '{': K.KEYCODE_LEFT_BRACKET,
    '}': K.KEYCODE_RIGHT_BRACKET,
    '|': K.KEYCODE_BACKSLASH,
    ':': K.KEYCODE_SEMICOLON,
    '"': K.KEYCODE_APOSTROPHE,
    '<': K.KEYCODE_COMMA,
    '>': K.KEYCODE_PERIOD,
    '?': K.KEYCODE_SLASH,
    '~': K.KEYCODE_GRAVE,
  };
  if (shiftedMap[ch] !== undefined) {
    return { keycode: shiftedMap[ch], shift: true };
  }
  if (DOM_KEY_TO_ANDROID[ch] !== undefined) {
    return { keycode: DOM_KEY_TO_ANDROID[ch], shift: false };
  }
  return null;
}

/**
 * Convert a DOM KeyboardEvent to Android { keycode, metaState }.
 * Returns keycode = 0 (KEYCODE_UNKNOWN) if unmapped.
 * @param {KeyboardEvent | Object} event
 * @returns {{ keycode: number, metaState: number }}
 */
export function domEventToAndroidKey(event) {
  if (!event) return { keycode: K.KEYCODE_UNKNOWN, metaState: 0 };

  let metaState = getAndroidMetaState(event);

  if (event.code && DOM_CODE_TO_ANDROID[event.code] !== undefined) {
    return { keycode: DOM_CODE_TO_ANDROID[event.code], metaState };
  }

  if (event.key && DOM_KEY_TO_ANDROID[event.key] !== undefined) {
    return { keycode: DOM_KEY_TO_ANDROID[event.key], metaState };
  }

  if (event.key && event.key.length === 1) {
    const mapped = asciiCharToAndroidKey(event.key);
    if (mapped) {
      if (mapped.shift) {
        metaState |= ANDROID_META.META_SHIFT_ON | ANDROID_META.META_SHIFT_LEFT_ON;
      }
      return { keycode: mapped.keycode, metaState };
    }
  }

  return { keycode: K.KEYCODE_UNKNOWN, metaState };
}

/**
 * Resolve a friendly navigation/system key name to its Android keycode.
 * @param {string} name
 * @returns {number}
 */
export function getSystemKeycode(name) {
  if (!name) return K.KEYCODE_UNKNOWN;
  return SYSTEM_ACTION_KEYCODES[String(name).toLowerCase()] ?? K.KEYCODE_UNKNOWN;
}
