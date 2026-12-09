import test from 'node:test';
import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import { dirname, resolve } from 'node:path';
import { fileURLToPath } from 'node:url';

if (typeof globalThis.requestAnimationFrame === 'undefined') {
  globalThis.requestAnimationFrame = () => 0;
  globalThis.cancelAnimationFrame = () => {};
}
if (typeof globalThis.window === 'undefined') {
  const storage = new Map();
  const mockStorage = {
    getItem: (k) => (storage.has(k) ? storage.get(k) : null),
    setItem: (k, v) => { storage.set(k, String(v)); },
    removeItem: (k) => { storage.delete(k); }
  };
  globalThis.localStorage = mockStorage;
  globalThis.sessionStorage = mockStorage;
  globalThis.window = {
    fetch: globalThis.fetch?.bind(globalThis) || (() => Promise.reject(new Error('no fetch in unit test'))),
    localStorage: mockStorage,
    sessionStorage: mockStorage,
    addEventListener() {},
    removeEventListener() {},
    requestAnimationFrame: globalThis.requestAnimationFrame,
    cancelAnimationFrame: globalThis.cancelAnimationFrame,
    location: { origin: 'http://127.0.0.1:8080', pathname: '/', search: '', hash: '' }
  };
}

const {
  isInternalMarkerUrl,
  isSelfOrInternalBrowserUrl,
  filterDisplayRecents,
  hasActiveBrowserOverlay,
  formatBrowserStatusLabel,
  browserStatusTone
} = await import('../src/lib/browser-mirror.ts');

const { hasActiveBrowserOverlay: desktopHasOverlay } = await import(
  '../src/components/inspector/browser/DesktopBrowserPanel.tsx'
);

const root = resolve(dirname(fileURLToPath(import.meta.url)), '..');
const readRel = (rel) => readFileSync(resolve(root, rel), 'utf8');

test('isInternalMarkerUrl matches only loopback HTTP /marker/<id> and never matches external /marker/ websites', () => {
  // Valid loopback HTTP marker URLs
  assert.equal(isInternalMarkerUrl('http://127.0.0.1:41234/marker/tab-1'), true);
  assert.equal(isInternalMarkerUrl('http://localhost/marker/one'), true);
  assert.equal(isInternalMarkerUrl('http://localhost:5173/marker/Tab_01-abc'), true);
  assert.equal(isInternalMarkerUrl('http://[::1]:54321/marker/abc_123'), true);

  // External websites containing /marker/ must NEVER match
  assert.equal(isInternalMarkerUrl('https://docs.mapbox.com/mapbox-gl-js/example/marker/custom'), false);
  assert.equal(isInternalMarkerUrl('https://example.com/marker/view'), false);
  assert.equal(isInternalMarkerUrl('http://example.com/marker/tab-1'), false);
  assert.equal(isInternalMarkerUrl('http://localhost.evil.com/marker/tab-1'), false);

  // Non-HTTP, HTTPS loopback, extra segments, encoded slashes, empty/invalid inputs must NEVER match
  assert.equal(isInternalMarkerUrl('https://127.0.0.1:41234/marker/tab-1'), false);
  assert.equal(isInternalMarkerUrl('http://localhost:3000/api/marker/123'), false);
  assert.equal(isInternalMarkerUrl('http://localhost:3000/marker/a/b'), false);
  assert.equal(isInternalMarkerUrl('http://localhost:3000/marker/'), false);
  assert.equal(isInternalMarkerUrl('http://127.0.0.1:3000/marker/a%2Fb'), false);
  assert.equal(isInternalMarkerUrl('about:blank'), false);
  assert.equal(isInternalMarkerUrl(''), false);
  assert.equal(isInternalMarkerUrl(null), false);
  assert.equal(isInternalMarkerUrl(undefined), false);

  // isSelfOrInternalBrowserUrl & filterDisplayRecents preserve external /marker/ sites while filtering loopback markers
  assert.equal(isSelfOrInternalBrowserUrl('https://docs.mapbox.com/api/marker/pin', 'Mapbox Marker'), false);
  assert.equal(isSelfOrInternalBrowserUrl('http://127.0.0.1:43210/marker/tab-1', '新标签'), true);

  const filtered = filterDisplayRecents([
    { url: 'http://127.0.0.1:43210/marker/tab-1', title: '内部占位' },
    { url: 'http://localhost:9999/', title: '自环端口' },
    { url: 'https://docs.mapbox.com/mapbox-gl-js/api/marker/custom', title: 'Mapbox Marker' },
    { url: 'http://localhost:5173/demo', title: 'Demo' }
  ], 'http://127.0.0.1:8080');
  assert.deepEqual(
    filtered.map((item) => item.url),
    [
      'https://docs.mapbox.com/mapbox-gl-js/api/marker/custom',
      'http://localhost:5173/demo'
    ]
  );
});

test('hasActiveBrowserOverlay covers all modal and overlay flags in UiState and is re-exported by DesktopBrowserPanel', () => {
  assert.equal(desktopHasOverlay, hasActiveBrowserOverlay);

  assert.equal(hasActiveBrowserOverlay(null), false);
  assert.equal(hasActiveBrowserOverlay(undefined), false);
  assert.equal(hasActiveBrowserOverlay({}), false);

  const idleUi = {
    inspectorOpen: true,
    inspectorTab: 'browser',
    sidebarOpen: true,
    settingsOpen: false,
    paletteOpen: false,
    picker: null,
    projectEditor: null,
    skillsInstall: null,
    checkpointDialog: null,
    confirm: null,
    workspaceConflict: null,
    sandboxModal: null,
    exportCopy: null,
    shortcutsOpen: false,
    mobileConnectionOpen: false,
    notificationsOpen: false,
    schedulesOpen: false,
    recurringOpen: false,
    ideasOpen: false,
    resultsOpen: false,
    searchOpen: false,
    reviewExpanded: false,
    workspaceDialogOpen: false
  };
  assert.equal(hasActiveBrowserOverlay(idleUi), false);

  const activeCases = [
    ['settingsOpen', { settingsOpen: true }],
    ['paletteOpen', { paletteOpen: true }],
    ['picker', { picker: { title: '选择工作区' } }],
    ['projectEditor', { projectEditor: { id: 'p1', name: 'Demo' } }],
    ['skillsInstall', { skillsInstall: { id: 's1' } }],
    ['checkpointDialog', { checkpointDialog: { sequence: 3 } }],
    ['confirm', { confirm: { title: '确认', message: '继续？' } }],
    ['workspaceConflict', { workspaceConflict: { conflict: {}, text: 'hi' } }],
    ['sandboxModal', { sandboxModal: { source: '<svg/>', title: 'Preview' } }],
    ['exportCopy (non-empty)', { exportCopy: '# Export' }],
    ['exportCopy (empty string)', { exportCopy: '' }],
    ['shortcutsOpen', { shortcutsOpen: true }],
    ['mobileConnectionOpen', { mobileConnectionOpen: true }],
    ['notificationsOpen', { notificationsOpen: true }],
    ['schedulesOpen', { schedulesOpen: true }],
    ['recurringOpen', { recurringOpen: true }],
    ['ideasOpen', { ideasOpen: true }],
    ['resultsOpen', { resultsOpen: true }],
    ['searchOpen', { searchOpen: true }],
    ['reviewExpanded', { reviewExpanded: true }],
    ['workspaceDialogOpen', { workspaceDialogOpen: true }]
  ];

  for (const [label, patch] of activeCases) {
    assert.equal(
      hasActiveBrowserOverlay({ ...idleUi, ...patch }),
      true,
      `hasActiveBrowserOverlay should return true when ${label} is active`
    );
  }
});

test('formatBrowserStatusLabel and browserStatusTone localize raw English statuses cleanly', () => {
  assert.equal(formatBrowserStatusLabel('ok'), '成功');
  assert.equal(formatBrowserStatusLabel('OK'), '成功');
  assert.equal(formatBrowserStatusLabel('passed'), '已通过');
  assert.equal(formatBrowserStatusLabel('failed'), '失败');
  assert.equal(formatBrowserStatusLabel('blocked'), '已拦截');
  assert.equal(formatBrowserStatusLabel('running'), '执行中');
  assert.equal(formatBrowserStatusLabel('in-progress'), '执行中');
  assert.equal(formatBrowserStatusLabel('pending'), '等待中');
  assert.equal(formatBrowserStatusLabel('error'), '异常');
  assert.equal(formatBrowserStatusLabel('timeout'), '已超时');
  assert.equal(formatBrowserStatusLabel('canceled'), '已取消');
  assert.equal(formatBrowserStatusLabel('handoff'), '待人工接管');
  assert.equal(formatBrowserStatusLabel('已完成'), '已完成');
  assert.equal(formatBrowserStatusLabel(''), '');
  assert.equal(formatBrowserStatusLabel(null), '');

  assert.equal(browserStatusTone('ok'), 'ok');
  assert.equal(browserStatusTone('passed'), 'ok');
  assert.equal(browserStatusTone('failed'), 'danger');
  assert.equal(browserStatusTone('error'), 'danger');
  assert.equal(browserStatusTone('blocked'), 'danger');
  assert.equal(browserStatusTone('pending'), 'warn');
  assert.equal(browserStatusTone('handoff'), 'warn');
  assert.equal(browserStatusTone('running'), 'info');
  assert.equal(browserStatusTone('unknown'), 'neutral');
});

test('Browser panel fixes preserve scrims, SSE recovery, pointer capture, forms, Escape, and jargon-free copy', () => {
  const desktopSrc = readRel('src/components/inspector/browser/DesktopBrowserPanel.tsx');
  const webSrc = readRel('src/components/inspector/browser/WebBrowserPanel.tsx');
  const evidenceSrc = readRel('src/components/inspector/browser/BrowserEvidenceView.tsx');
  const replaySrc = readRel('src/components/inspector/browser/RecordingReplayModal.tsx');
  const controlSrc = readRel('src/components/inspector/browser/AgentControlBar.tsx');
  const dockSrc = readRel('src/components/composer/BrowserHandoffDock.tsx');
  const sharedSrc = readRel('src/components/inspector/browser/shared.tsx');
  const inspectorCss = readRel('src/components/inspector/inspector.css');

  // 1. DesktopBrowserPanel uses strict isInternalMarkerUrl & hasActiveBrowserOverlay
  assert.equal(desktopSrc.includes(".includes('/marker/')"), false, 'DesktopBrowserPanel must not use raw .includes("/marker/")');
  assert.match(desktopSrc, /isInternalMarkerUrl\(/);
  assert.match(desktopSrc, /hasActiveBrowserOverlay\(useStore\.getState\(\)\.ui\)/);
  assert.match(desktopSrc, /hasActiveBrowserOverlay\(state\.ui\)/);

  // 2. WebBrowserPanel wires SSE onerror/onopen + reconnect + pointer capture
  assert.match(webSrc, /source\.onerror\s*=\s*onError/);
  assert.match(webSrc, /source\.onopen\s*=\s*onOpen/);
  assert.match(webSrc, /实时画面连接中断/);
  assert.match(webSrc, />[\s\n]*重连[\s\n]*</);
  assert.match(webSrc, /setPointerCapture\?\.\(event\.pointerId\)/);
  assert.match(webSrc, /releasePointerCapture\?\.\(event\.pointerId\)/);
  assert.match(webSrc, /onPointerCancel=\{handleStagePointerCancel\}/);

  // 3. Evidence & Replay modals: clean user copy, error banner + retry, dimmed scrims, form submit
  assert.equal(evidenceSrc.includes('宿主机'), false, 'BrowserEvidenceView must not contain internal jargon "宿主机"');
  assert.equal(replaySrc.includes('宿主机'), false, 'RecordingReplayModal must not contain internal jargon "宿主机"');
  assert.match(evidenceSrc, /正在加载操作留证/);
  assert.match(evidenceSrc, /暂无操作记录/);
  assert.match(evidenceSrc, /browser-evidence-error/);
  assert.match(evidenceSrc, />[\s\n]*重试[\s\n]*</);
  assert.match(evidenceSrc, /className="browser-evidence-scrim"/);
  assert.match(replaySrc, /className="browser-evidence-scrim"/);
  assert.match(evidenceSrc, /<form[\s\S]*className="browser-evidence-modal-foot"/);
  assert.match(replaySrc, /<form[\s\S]*className="browser-evidence-modal-foot"/);
  assert.match(controlSrc, /<form[\s\S]*className="browser-handoff-banner-controls"/);
  assert.match(dockSrc, /<form[\s\S]*className="browser-handoff-actions"/);

  // 4. Shared URL bar supports Escape-to-restore-and-blur; CSS uses semantic scrim and container query
  assert.match(sharedSrc, /event\.key !== 'Escape'/);
  assert.match(sharedSrc, /onCancel\?\.\(\)/);
  assert.match(sharedSrc, /event\.currentTarget\.blur\(\)/);
  assert.match(inspectorCss, /\.browser-evidence-scrim\s*\{[^}]*position:\s*fixed;[^}]*inset:\s*0;[^}]*background:\s*var\(--surface-scrim\);/s);
  assert.match(inspectorCss, /@container\s+browser-address\s*\(max-width:/);
});
