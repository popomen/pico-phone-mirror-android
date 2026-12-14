import test from 'node:test';
import assert from 'node:assert/strict';
import fs from 'node:fs';
import path from 'node:path';
import { execFileSync } from 'node:child_process';
import { fileURLToPath, pathToFileURL } from 'node:url';

const __dirname = path.dirname(fileURLToPath(import.meta.url));
const PROJECT_ROOT = path.resolve(__dirname, '..');
const WEB_DIR = path.join(PROJECT_ROOT, 'web');

function walkFiles(dir, predicate = () => true) {
  const results = [];
  if (!fs.existsSync(dir)) return results;
  for (const entry of fs.readdirSync(dir, { withFileTypes: true })) {
    const full = path.join(dir, entry.name);
    if (entry.isDirectory()) {
      results.push(...walkFiles(full, predicate));
    } else if (predicate(full)) {
      results.push(full);
    }
  }
  return results.sort();
}

function extractModuleSpecifiers(source) {
  const specifiers = [];
  // Strip single-line and multi-line comments so commented imports aren't flagged
  const cleaned = source
    .replace(/\/\*[\s\S]*?\*\//g, '')
    .replace(/(^|[^:\\])\/\/.*$/gm, '$1');

  const staticRe = /\b(?:import|export)\s+(?:[^'"]*?\s+from\s+)?['"]([^'"]+)['"]/g;
  let m;
  while ((m = staticRe.exec(cleaned)) !== null) {
    specifiers.push(m[1]);
  }
  const dynamicRe = /\bimport\s*\(\s*['"]([^'"]+)['"]\s*\)/g;
  while ((m = dynamicRe.exec(cleaned)) !== null) {
    specifiers.push(m[1]);
  }
  return specifiers;
}

test('required frontend engine and UI files exist', () => {
  const requiredFiles = [
    'web/index.html',
    'web/manifest.json',
    'web/sw.js',
    'web/js/engine/index.js',
    'web/js/engine/video-decoder.js',
    'web/js/engine/fmp4-muxer.js',
    'web/js/engine/audio-player.js',
    'web/js/engine/input-controller.js',
    'web/js/engine/android-keycodes.js',
    'web/js/engine/demo-renderer.js',
    'web/js/ui/app.js',
    'web/js/ui/pattern-guide.js',
  ];

  for (const rel of requiredFiles) {
    const full = path.join(PROJECT_ROOT, rel);
    assert.ok(fs.existsSync(full), `Missing required frontend file: ${rel}`);
    assert.ok(fs.statSync(full).size > 0, `Frontend file is empty: ${rel}`);
  }
});

test('all JS files under web/ parse cleanly with node --check', () => {
  const jsFiles = walkFiles(WEB_DIR, (f) => f.endsWith('.js'));
  assert.ok(jsFiles.length >= 8, `Expected at least 8 JS files under web/, found ${jsFiles.length}`);

  for (const file of jsFiles) {
    const rel = path.relative(PROJECT_ROOT, file);
    assert.doesNotThrow(
      () => {
        execFileSync(process.execPath, ['--check', file], {
          stdio: ['ignore', 'pipe', 'pipe'],
        });
      },
      `Syntax error in ${rel}`,
    );
  }
});

test('every relative and root-relative ES module import in web/js/ resolves to an existing file', () => {
  const jsFiles = walkFiles(path.join(WEB_DIR, 'js'), (f) => f.endsWith('.js'));
  assert.ok(jsFiles.length > 0, 'No JS files found under web/js/');

  for (const file of jsFiles) {
    const source = fs.readFileSync(file, 'utf8');
    const relFile = path.relative(PROJECT_ROOT, file);
    const specifiers = extractModuleSpecifiers(source);

    for (const spec of specifiers) {
      if (spec.startsWith('http://') || spec.startsWith('https://')) continue;

      let target;
      if (spec.startsWith('/')) {
        target = path.join(WEB_DIR, spec.slice(1));
      } else if (spec.startsWith('./') || spec.startsWith('../')) {
        target = path.resolve(path.dirname(file), spec);
      } else {
        assert.fail(`Bare module specifier "${spec}" in ${relFile} is not valid in zero-build browser ESM`);
      }

      // Strip query string / hash if any
      target = target.split('?')[0].split('#')[0];
      assert.ok(
        fs.existsSync(target) && fs.statSync(target).isFile(),
        `Broken import "${spec}" in ${relFile} -> resolved to missing file ${path.relative(PROJECT_ROOT, target)}`,
      );
    }
  }
});

test('web/index.html references valid local assets and mounts canvas + app module', () => {
  const htmlPath = path.join(WEB_DIR, 'index.html');
  const html = fs.readFileSync(htmlPath, 'utf8');
  const uiJsCombined = walkFiles(path.join(WEB_DIR, 'js/ui'), (f) => f.endsWith('.js'))
    .map((f) => fs.readFileSync(f, 'utf8'))
    .join('\n');

  assert.ok(
    /<canvas\b/i.test(html) || /<canvas\b/i.test(uiJsCombined),
    'index.html or UI stage component must mount a <canvas> element for mirrored video',
  );
  assert.match(html, /type=["']module["']/i, 'index.html must load JS using type="module"');
  assert.match(html, /manifest\.json/i, 'index.html must link manifest.json for PWA support');

  const assetRe = /\b(?:src|href)=["']([^"']+)["']/gi;
  let m;
  let checkedCount = 0;
  while ((m = assetRe.exec(html)) !== null) {
    const raw = m[1].trim();
    if (
      !raw ||
      raw.startsWith('#') ||
      raw.startsWith('http://') ||
      raw.startsWith('https://') ||
      raw.startsWith('data:') ||
      raw.startsWith('mailto:') ||
      raw.startsWith('javascript:')
    ) {
      continue;
    }

    const clean = raw.split('?')[0].split('#')[0];
    const resolved = clean.startsWith('/')
      ? path.join(WEB_DIR, clean.slice(1))
      : path.resolve(WEB_DIR, clean);

    assert.ok(
      fs.existsSync(resolved) && fs.statSync(resolved).isFile(),
      `index.html references missing asset "${raw}" -> ${path.relative(PROJECT_ROOT, resolved)}`,
    );
    checkedCount++;
  }

  assert.ok(checkedCount >= 3, `Expected index.html to reference at least 3 local assets, checked ${checkedCount}`);
});

test('web/manifest.json is valid PWA manifest with existing icon files', () => {
  const manifestPath = path.join(WEB_DIR, 'manifest.json');
  const raw = fs.readFileSync(manifestPath, 'utf8');
  const manifest = JSON.parse(raw);

  assert.equal(typeof manifest.name, 'string');
  assert.ok(manifest.name.length > 0, 'manifest.name must be non-empty');
  assert.equal(typeof manifest.short_name, 'string');
  assert.equal(manifest.display, 'standalone', 'manifest.display should be "standalone" for PICO spatial window');
  assert.ok(Array.isArray(manifest.icons) && manifest.icons.length > 0, 'manifest.icons must be non-empty');

  for (const icon of manifest.icons) {
    assert.equal(typeof icon.src, 'string');
    const clean = icon.src.split('?')[0];
    const iconFile = clean.startsWith('/')
      ? path.join(WEB_DIR, clean.slice(1))
      : path.resolve(WEB_DIR, clean);
    assert.ok(
      fs.existsSync(iconFile) && fs.statSync(iconFile).size > 0,
      `manifest.json icon missing or empty: ${icon.src}`,
    );
  }
});

test('web/sw.js bypasses API and WebSocket requests', () => {
  const swSource = fs.readFileSync(path.join(WEB_DIR, 'sw.js'), 'utf8');
  assert.match(swSource, /\/api\//, 'sw.js should explicitly bypass /api/ routes');
});

test('PicoMirrorEngine exports match docs/CONTRACT.md Section 5', async () => {
  const engineUrl = pathToFileURL(path.join(WEB_DIR, 'js/engine/index.js')).href;
  const mod = await import(engineUrl);

  assert.equal(typeof mod.PicoMirrorEngine, 'function', 'web/js/engine/index.js must export class PicoMirrorEngine');
  assert.ok(
    mod.PicoMirrorEngine.prototype instanceof EventTarget,
    'PicoMirrorEngine must extend EventTarget',
  );

  const requiredMethods = [
    'connect',
    'disconnect',
    'sendAction',
    'sendText',
    'syncClipboard',
    'sendKey',
    'setAudioMuted',
    'resumeAudio',
    'setAntiJitter',
    'setKeyboardCapture',
    'captureScreenshot',
    'getState',
  ];

  for (const method of requiredMethods) {
    assert.equal(
      typeof mod.PicoMirrorEngine.prototype[method],
      'function',
      `PicoMirrorEngine.prototype.${method} must be a function per docs/CONTRACT.md`,
    );
  }

  // Instantiate with a minimal mock canvas and verify getState() shape
  const mockCtx = {
    clearRect() {},
    fillRect() {},
    drawImage() {},
    save() {},
    restore() {},
    beginPath() {},
    fill() {},
    stroke() {},
    fillText() {},
    measureText() { return { width: 0 }; },
    createLinearGradient() { return { addColorStop() {} }; },
    createRadialGradient() { return { addColorStop() {} }; },
    roundRect() {},
  };
  const mockCanvas = {
    width: 1080,
    height: 2400,
    style: {},
    getContext() { return mockCtx; },
    getBoundingClientRect() { return { left: 0, top: 0, width: 360, height: 800 }; },
    addEventListener() {},
    removeEventListener() {},
    setPointerCapture() {},
    releasePointerCapture() {},
    toBlob(cb) { cb(new Blob([], { type: 'image/png' })); },
  };

  const engine = new mod.PicoMirrorEngine(mockCanvas, { antiJitter: true, tapDeadzonePx: 6 });
  const state = engine.getState();
  assert.equal(typeof state, 'object');
  for (const key of [
    'state',
    'mode',
    'deviceName',
    'width',
    'height',
    'fps',
    'latencyMs',
    'bitrateKbps',
    'decoderMode',
    'audioMuted',
    'screenPower',
    'battery',
    'locked',
  ]) {
    assert.ok(key in state, `engine.getState() missing expected field "${key}"`);
  }

  // Verify stayAwake=1 WS URL forwarding & locked telemetry propagation
  engine._sessionConfig = {
    mode: 'live',
    serial: '192.168.1.5:5555',
    maxSize: 1280,
    maxFps: 60,
    bitRate: 8000000,
    audio: true,
    audioCodec: 'opus',
    videoCodec: 'h264',
    turnScreenOff: false,
    stayAwake: true,
  };
  assert.match(engine._buildWsUrl(), /[?&]stayAwake=1(?:&|$)/, 'WS URL must append stayAwake=1 when stayAwake=true');

  engine._sessionConfig.stayAwake = false;
  assert.doesNotMatch(engine._buildWsUrl(), /[?&]stayAwake=1(?:&|$)/, 'WS URL should omit stayAwake=1 when stayAwake=false');

  let receivedStats = null;
  engine.addEventListener('stats', (ev) => { receivedStats = ev.detail; });
  engine._handleControlEvent({ type: 'stats', fps: 60, bitrateKbps: 4000, locked: true });
  assert.equal(engine.getState().locked, true, 'engine.getState().locked should track server stats.locked');
  assert.equal(receivedStats?.locked, true, 'stats CustomEvent should expose locked boolean');

  // Verify swipe_up action forwards to WebSocket
  const sentPayloads = [];
  engine._ws = { readyState: 1, send(s) { sentPayloads.push(JSON.parse(s)); }, close() {} };
  engine.sendAction('swipe_up');
  assert.ok(
    sentPayloads.some((p) => p.type === 'action' && p.name === 'swipe_up'),
    'engine.sendAction("swipe_up") must send { type: "action", name: "swipe_up" }',
  );

  engine.disconnect();
});

test('UI modules reference valid REST API endpoints and DOM IDs', () => {
  const html = fs.readFileSync(path.join(WEB_DIR, 'index.html'), 'utf8');
  const uiFiles = walkFiles(path.join(WEB_DIR, 'js/ui'), (f) => f.endsWith('.js'));
  assert.ok(uiFiles.length > 0, 'No UI JS files found under web/js/ui/');

  const uiSources = uiFiles.map((f) => ({
    rel: path.relative(PROJECT_ROOT, f),
    src: fs.readFileSync(f, 'utf8'),
  }));
  const combinedHtmlAndJs = html + '\n' + uiSources.map((x) => x.src).join('\n');

  // Verify every document.getElementById('xyz') in UI JS has id="xyz" in HTML or dynamically created in JS
  for (const { rel, src } of uiSources) {
    const idRe = /document\.getElementById\(\s*['"]([A-Za-z0-9_-]+)['"]\s*\)/g;
    let m;
    while ((m = idRe.exec(src)) !== null) {
      const id = m[1];
      const htmlIdPresent = new RegExp(`id\\s*=\\s*["']${id}["']`).test(combinedHtmlAndJs);
      const jsIdAssign = new RegExp(`\\.id\\s*=\\s*["']${id}["']`).test(combinedHtmlAndJs);
      assert.ok(
        htmlIdPresent || jsIdAssign,
        `DOM ID "${id}" queried via getElementById() in ${rel} was not found in index.html or JS templates`,
      );
    }
  }

  // Verify every /api/... path referenced in UI JS matches docs/CONTRACT.md Section 3
  const allowedApiPatterns = [
    /^\/api\/health$/,
    /^\/api\/devices$/,
    /^\/api\/devices\/[^/]+\/(?:tcpip|push|info)$/,
    /^\/api\/mdns$/,
    /^\/api\/mdns\/refresh$/,
    /^\/api\/pair$/,
    /^\/api\/connect$/,
    /^\/api\/disconnect$/,
    /^\/api\/profiles$/,
    /^\/api\/profiles\/[^/]+$/,
  ];

  for (const { rel, src } of uiSources) {
    // Match string literals and template literals beginning with /api/
    const apiRe = /['"`](\/api\/[a-zA-Z0-9_${}.\-/:?=&]+)['"`]/g;
    let m;
    while ((m = apiRe.exec(src)) !== null) {
      const normalized = m[1]
        .split('?')[0]
        .replace(/\$\{[^}]+\}/g, 'PARAM');
      const ok = allowedApiPatterns.some((re) => re.test(normalized));
      assert.ok(ok, `Unexpected API path "${m[1]}" (normalized: "${normalized}") in ${rel}`);
    }
  }
});

test('settings-panel buildSessionConfig disables turnScreenOff/stayAwake in demo mode and forwards stayAwake in live mode', async () => {
  const spUrl = pathToFileURL(path.join(WEB_DIR, 'js/ui/settings-panel.js')).href;
  const { DEFAULT_SETTINGS, buildSessionConfig } = await import(spUrl);

  assert.equal(DEFAULT_SETTINGS.stayAwake, true, 'DEFAULT_SETTINGS.stayAwake must default to true');
  assert.equal(
    DEFAULT_SETTINGS.autoShowPatternGuide,
    true,
    'DEFAULT_SETTINGS.autoShowPatternGuide must default to true',
  );

  const demoCfg = buildSessionConfig(
    { ...DEFAULT_SETTINGS, turnScreenOff: true, stayAwake: true },
    { mode: 'demo' },
  );
  assert.equal(demoCfg.mode, 'demo');
  assert.equal(demoCfg.turnScreenOff, false, 'Demo mode must not start with screen powered off');
  assert.equal(demoCfg.stayAwake, false, 'Demo mode should disable stayAwake');

  const liveCfg = buildSessionConfig(
    { ...DEFAULT_SETTINGS, turnScreenOff: true, stayAwake: true },
    { mode: 'live', serial: '192.168.1.5:5555' },
  );
  assert.equal(liveCfg.mode, 'live');
  assert.equal(liveCfg.turnScreenOff, true);
  assert.equal(liveCfg.stayAwake, true);
});

test('PatternGuideOverlay contract: exports, lock transitions, calibration defaults, and CSS pointer-events pass-through', async () => {
  const pgUrl = pathToFileURL(path.join(WEB_DIR, 'js/ui/pattern-guide.js')).href;
  const mod = await import(pgUrl);

  assert.equal(typeof mod.PatternGuideOverlay, 'function', 'pattern-guide.js must export PatternGuideOverlay');
  assert.equal(mod.PATTERN_GUIDE_STORAGE_KEY, 'picophone_pattern_guide_v2');
  assert.deepEqual(mod.DEFAULT_PATTERN_GUIDE_CALIBRATION, { yPct: 55.6, sizePct: 80 });

  for (const method of ['show', 'hide', 'toggle', 'isVisible', 'setLockedState', 'resetLockState', 'destroy']) {
    assert.equal(
      typeof mod.PatternGuideOverlay.prototype[method],
      'function',
      `PatternGuideOverlay.prototype.${method} must be a function`,
    );
  }

  // Test lock-state transition logic without DOM
  let unlockCalls = 0;
  const visibilityEvents = [];
  const overlay = new mod.PatternGuideOverlay({
    onUnlocked() { unlockCalls += 1; },
    onVisibilityChange(v) { visibilityEvents.push(v); },
  });

  assert.equal(overlay.isVisible(), false);
  // autoShow = false should not open on locked = true
  overlay.setLockedState(true, false);
  assert.equal(overlay.isVisible(), false);
  // Transition true -> false fires onUnlocked()
  overlay.setLockedState(false, true);
  assert.equal(unlockCalls, 1);
  // Transition false -> true with autoShow = true opens overlay
  overlay.setLockedState(true, true);
  assert.equal(overlay.isVisible(), true);
  // Transition true -> false auto-hides and fires onUnlocked()
  overlay.setLockedState(false, true);
  assert.equal(overlay.isVisible(), false);
  assert.equal(unlockCalls, 2);

  // Manual toggle works anytime (e.g. Demo Mode)
  overlay.toggle();
  assert.equal(overlay.isVisible(), true);
  overlay.toggle();
  assert.equal(overlay.isVisible(), false);
  assert.deepEqual(visibilityEvents, [true, false, true, false]);

  // Verify CSS enforces pointer-events: none on overlay/grid/svg and pointer-events: auto on calibration bar
  const css = fs.readFileSync(path.join(WEB_DIR, 'styles/main.css'), 'utf8');
  assert.match(css, /\.pattern-guide-layer\s*\{[^}]*pointer-events:\s*none/s);
  assert.match(css, /\.pattern-grid-stage\s*\{[^}]*pointer-events:\s*none/s);
  assert.match(css, /\.pattern-trace-svg\s*\{[^}]*pointer-events:\s*none/s);
  assert.match(css, /\.pattern-guide-bar\s*\{[^}]*pointer-events:\s*auto/s);

  // Verify MirrorStage wires #rail-pattern-btn, #lock-status-pill, and #pattern-guide-layer
  const stageSrc = fs.readFileSync(path.join(WEB_DIR, 'js/ui/mirror-stage.js'), 'utf8');
  assert.match(stageSrc, /id="rail-pattern-btn"/);
  assert.match(stageSrc, /id="lock-status-pill"/);
  assert.match(stageSrc, /id="pattern-guide-layer"/);
});

test('android-keycodes.js maps standard DOM keys & modifiers to Android KEYCODE/META values', async () => {
  const keycodesUrl = pathToFileURL(path.join(WEB_DIR, 'js/engine/android-keycodes.js')).href;
  const mod = await import(keycodesUrl);
  assert.equal(mod.ANDROID_KEYCODES.KEYCODE_HOME, 3);
  assert.equal(mod.ANDROID_KEYCODES.KEYCODE_BACK, 4);
  assert.equal(mod.ANDROID_KEYCODES.KEYCODE_ENTER, 66);
  assert.equal(mod.ANDROID_KEYCODES.KEYCODE_DEL, 67);
  assert.equal(mod.ANDROID_KEYCODES.KEYCODE_APP_SWITCH, 187);

  if (typeof mod.domEventToAndroidKey === 'function') {
    const enter = mod.domEventToAndroidKey({ code: 'Enter', key: 'Enter', shiftKey: false, ctrlKey: false, altKey: false, metaKey: false });
    assert.equal(enter.keycode, 66);
    const ctrlC = mod.domEventToAndroidKey({ code: 'KeyC', key: 'c', shiftKey: false, ctrlKey: true, altKey: false, metaKey: false });
    assert.equal(ctrlC.keycode, mod.ANDROID_KEYCODES.KEYCODE_C);
    assert.ok((ctrlC.metaState & mod.ANDROID_META.META_CTRL_ON) !== 0);
  }
});
