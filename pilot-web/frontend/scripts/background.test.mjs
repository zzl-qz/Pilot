// 已遵守 Clean Code 规范版本：v1.0
import assert from 'node:assert/strict';
import test from 'node:test';
import {
  convertRgbToHsl,
  mapHueToAccent,
  pickAccentFromPixels
} from '../src/lib/background-accent.ts';
import {
  BUILT_IN_WALLPAPERS,
  DEFAULT_BACKGROUND_CONFIG,
  applyDocumentBackground,
  computeBackgroundScrimAlpha,
  isBackgroundActive,
  normalizeBackgroundConfig,
  readCachedBackground,
  resolveBackgroundImageUrl,
  resolveRecommendedAccent,
  writeCachedBackground
} from '../src/lib/background.ts';

function createMockRootElement() {
  const properties = new Map();
  const dataset = {};
  return {
    dataset,
    style: {
      setProperty: (name, value) => properties.set(name, value),
      removeProperty: (name) => properties.delete(name),
      getPropertyValue: (name) => properties.get(name) ?? ''
    }
  };
}

function createMemoryStorage() {
  const store = new Map();
  return {
    getItem: (key) => (store.has(key) ? store.get(key) : null),
    setItem: (key, value) => { store.set(key, value); }
  };
}

test('convertRgbToHsl and mapHueToAccent cover all six built-in accents', () => {
  const skyHsl = convertRgbToHsl(56, 189, 248);
  assert.equal(mapHueToAccent(skyHsl.hue), 'sky');
  assert.equal(mapHueToAccent(convertRgbToHsl(59, 91, 219).hue), 'blue');
  assert.equal(mapHueToAccent(convertRgbToHsl(139, 92, 246).hue), 'violet');
  assert.equal(mapHueToAccent(convertRgbToHsl(16, 185, 129).hue), 'green');
  assert.equal(mapHueToAccent(convertRgbToHsl(245, 158, 11).hue), 'amber');
  assert.equal(mapHueToAccent(convertRgbToHsl(244, 63, 94).hue), 'rose');
  assert.equal(mapHueToAccent(-20), 'rose');
});

test('pickAccentFromPixels prioritizes saturated midtones and falls back to sky', () => {
  const grayAndTransparent = new Uint8ClampedArray([
    120, 120, 120, 255,
    255, 0, 0, 40,
    5, 5, 5, 255,
    252, 252, 252, 255
  ]);
  assert.equal(pickAccentFromPixels(grayAndTransparent), 'sky');

  const mixedPixels = new Uint8ClampedArray([
    180, 180, 180, 255,
    180, 180, 180, 255,
    130, 80, 240, 255,
    120, 70, 235, 255
  ]);
  assert.equal(pickAccentFromPixels(mixedPixels), 'violet');
});

test('normalizeBackgroundConfig rejects invalid modes and presets', () => {
  assert.deepEqual(normalizeBackgroundConfig(null), DEFAULT_BACKGROUND_CONFIG);
  assert.deepEqual(normalizeBackgroundConfig({ mode: 'custom', hasCustomImage: false }), {
    ...DEFAULT_BACKGROUND_CONFIG,
    mode: 'none'
  });
  assert.deepEqual(normalizeBackgroundConfig({ mode: 'preset', presetId: 'unknown-id' }), {
    ...DEFAULT_BACKGROUND_CONFIG,
    mode: 'none',
    presetId: ''
  });
});

test('normalizeBackgroundConfig clamps numeric ranges and accent names', () => {
  assert.equal(DEFAULT_BACKGROUND_CONFIG.opacity, 60);
  assert.equal(DEFAULT_BACKGROUND_CONFIG.blur, 0);
  const clamped = normalizeBackgroundConfig({
    mode: 'preset',
    presetId: 'dusk-horizon',
    scope: 'workbench',
    opacity: 999,
    blur: -5,
    recommendedAccent: 'invalid'
  });
  assert.equal(clamped.mode, 'preset');
  assert.equal(clamped.presetId, 'dusk-horizon');
  assert.equal(clamped.scope, 'workbench');
  assert.equal(clamped.opacity, 100);
  assert.equal(clamped.blur, 0);
  assert.equal(clamped.recommendedAccent, '');
});

test('resolves preset and custom URLs, accents, and safe scrim alpha', () => {
  const preset = normalizeBackgroundConfig({ mode: 'preset', presetId: 'forest-canopy', opacity: 60 });
  assert.equal(isBackgroundActive(preset), true);
  assert.equal(resolveBackgroundImageUrl(preset), '/wallpapers/forest-canopy.svg');
  assert.equal(resolveRecommendedAccent(preset), 'green');
  assert.equal(computeBackgroundScrimAlpha(10), 0.9);
  assert.equal(computeBackgroundScrimAlpha(60), 0.4);
  assert.equal(computeBackgroundScrimAlpha(100), 0);

  const custom = normalizeBackgroundConfig({
    mode: 'custom',
    hasCustomImage: true,
    customImageName: 'desk.png',
    customImageVersion: 'v42',
    recommendedAccent: 'amber'
  });
  assert.equal(resolveBackgroundImageUrl(custom), '/api/settings/appearance/background?v=v42');
  assert.equal(resolveRecommendedAccent(custom), 'amber');
});

test('includes anime girl presets with webp URLs and recommended accents', () => {
  assert.equal(BUILT_IN_WALLPAPERS.length, 7);
  const sakura = normalizeBackgroundConfig({ mode: 'preset', presetId: 'sakura-breeze' });
  assert.equal(resolveBackgroundImageUrl(sakura), '/wallpapers/sakura-breeze.webp');
  assert.equal(resolveRecommendedAccent(sakura), 'rose');
  for (const id of ['starlight-veranda', 'sunny-window', 'forest-tea']) {
    assert.match(resolveBackgroundImageUrl(normalizeBackgroundConfig({ mode: 'preset', presetId: id })), /\.webp$/);
  }
});

test('reads and writes cached background safely across corrupt JSON', () => {
  const custom = normalizeBackgroundConfig({
    mode: 'custom',
    hasCustomImage: true,
    customImageName: 'desk.png',
    customImageVersion: 'v42',
    recommendedAccent: 'amber'
  });
  const storage = createMemoryStorage();
  writeCachedBackground(storage, custom);
  assert.deepEqual(readCachedBackground(storage), custom);
  storage.setItem('pilot.appearance.background', '{corrupt-json');
  assert.deepEqual(readCachedBackground(storage), DEFAULT_BACKGROUND_CONFIG);
});

test('applyDocumentBackground sets active attributes and blur/scrim variables', () => {
  const rootElement = createMockRootElement();
  const activeConfig = normalizeBackgroundConfig({
    mode: 'preset', presetId: 'aurora-mist', scope: 'workbench', opacity: 50, blur: 10
  });
  applyDocumentBackground(activeConfig, rootElement);
  assert.equal(rootElement.dataset.bgActive, 'true');
  assert.equal(rootElement.dataset.bgScope, 'workbench');
  assert.equal(rootElement.dataset.bgBlurred, 'true');
  assert.equal(rootElement.dataset.bgScrim, undefined);
  assert.equal(rootElement.style.getPropertyValue('--pilot-bg-image'), 'url("/wallpapers/aurora-mist.svg")');
  assert.equal(rootElement.style.getPropertyValue('--pilot-bg-blur'), '10px');
  assert.equal(rootElement.style.getPropertyValue('--pilot-bg-scrim-alpha'), '0.5');
});

test('applyDocumentBackground removes filter and scrim at 100% opacity and 0px blur', () => {
  const rootElement = createMockRootElement();
  applyDocumentBackground(normalizeBackgroundConfig({
    mode: 'preset', presetId: 'aurora-mist', scope: 'workbench', opacity: 100, blur: 0
  }), rootElement);
  assert.equal(rootElement.dataset.bgActive, 'true');
  assert.equal(rootElement.dataset.bgBlurred, undefined);
  assert.equal(rootElement.dataset.bgScrim, 'none');
  assert.equal(rootElement.style.getPropertyValue('--pilot-bg-blur'), '');
  assert.equal(rootElement.style.getPropertyValue('--pilot-bg-scrim-alpha'), '0');
});

test('applyDocumentBackground clears all attributes and variables on none', () => {
  const rootElement = createMockRootElement();
  applyDocumentBackground(
    normalizeBackgroundConfig({ mode: 'preset', presetId: 'aurora-mist', scope: 'thread', opacity: 100, blur: 8 }),
    rootElement
  );
  applyDocumentBackground(DEFAULT_BACKGROUND_CONFIG, rootElement);
  assert.equal(rootElement.dataset.bgActive, undefined);
  assert.equal(rootElement.dataset.bgScope, undefined);
  assert.equal(rootElement.dataset.bgBlurred, undefined);
  assert.equal(rootElement.dataset.bgScrim, undefined);
  assert.equal(rootElement.style.getPropertyValue('--pilot-bg-image'), '');
  assert.equal(rootElement.style.getPropertyValue('--pilot-bg-blur'), '');
  assert.equal(rootElement.style.getPropertyValue('--pilot-bg-scrim-alpha'), '');
});
