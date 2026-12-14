import test from 'node:test';
import assert from 'node:assert/strict';
import { readCssBundle } from './css-test-utils.mjs';
import { readFileSync } from 'node:fs';
import * as nodeModule from 'node:module';
import { dirname, resolve } from 'node:path';
import { fileURLToPath } from 'node:url';
import React from 'react';
import { renderToStaticMarkup } from 'react-dom/server';

if (typeof nodeModule.registerHooks === 'function') {
  nodeModule.registerHooks({
    load(url, context, nextLoad) {
      if (url.endsWith('.css')) return { format: 'module', shortCircuit: true, source: 'export default {};' };
      return nextLoad(url, context);
    }
  });
} else if (typeof nodeModule.register === 'function') {
  nodeModule.register(
    'data:text/javascript,' + encodeURIComponent(
      'export async function load(url, context, nextLoad) {'
      + 'if (url.endsWith(".css")) return { format: "module", shortCircuit: true, source: "export default {};" };'
      + 'return nextLoad(url, context);}'
    )
  );
}

let fetchInterceptor = null;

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
    fetch: async (...args) => (
      fetchInterceptor
        ? fetchInterceptor(...args)
        : (globalThis.fetch ? globalThis.fetch(...args) : Promise.reject(new Error('no fetch in unit test')))
    ),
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
  browserStatusTone,
  browserStateUpdate,
  hasLiveMirrorSession,
  shouldUseDesktopLiveMirror
} = await import('../src/lib/browser-mirror.ts');
const { AgentTargetOverlay } = await import('../src/components/inspector/browser/shared.tsx');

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
  const inspectorCss = readCssBundle(resolve(root, 'src/components/inspector/inspector.css'));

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

test('Browser API contract covers CDP discovery/launch, persistent profile, tabs, emulation, and diagnostic logs', async () => {
  const { api } = await import('../src/api.ts');
  const calls = [];
  fetchInterceptor = async (url, init = {}) => {
    calls.push({
      url: String(url),
      method: init.method || 'GET',
      body: init.body ? JSON.parse(String(init.body)) : null
    });
    return new Response(JSON.stringify({ ok: true, candidates: [], tabs: [] }), {
      status: 200,
      headers: { 'Content-Type': 'application/json' }
    });
  };
  try {
    await api.saveBrowserSettings({
      cdpEndpoint: 'http://127.0.0.1:9222',
      persistentProfile: true,
      cdpAllowHosts: 'github.com, *.example.com'
    });
    await api.discoverBrowserCdp();
    await api.launchBrowserCdp({ port: 9223 });
    await api.browserTabs('s/1');
    await api.browserTabs('s/1', 'lane-2');
    await api.browserNewTab('s/1', { url: 'http://localhost:5173', browserSessionId: 'lane-2' });
    await api.browserSwitchTab('s/1', { tabId: 'tab-2', browserSessionId: 'lane-2' });
    await api.browserCloseTab('s/1', { tabId: 'tab-2', browserSessionId: 'lane-2' });
    await api.browserEmulate('s/1', { colorScheme: 'dark', offline: true, browserSessionId: 'lane-2' });
    await api.browserLogs('s/1', {
      network: true,
      level: 'error',
      failedOnly: true,
      includeBody: true,
      filter: '/api/',
      clear: false,
      browserSessionId: 'lane-2'
    });
  } finally {
    fetchInterceptor = null;
  }

  assert.deepEqual(calls, [
    {
      url: '/api/settings/browser',
      method: 'PUT',
      body: {
        cdpEndpoint: 'http://127.0.0.1:9222',
        persistentProfile: true,
        cdpAllowHosts: 'github.com, *.example.com'
      }
    },
    { url: '/api/settings/browser/discover-cdp', method: 'POST', body: null },
    { url: '/api/settings/browser/launch-cdp', method: 'POST', body: { port: 9223 } },
    { url: '/api/sessions/s%2F1/browser/tabs', method: 'GET', body: null },
    { url: '/api/sessions/s%2F1/browser/tabs?browserSessionId=lane-2', method: 'GET', body: null },
    {
      url: '/api/sessions/s%2F1/browser/tabs/new',
      method: 'POST',
      body: { url: 'http://localhost:5173', browserSessionId: 'lane-2' }
    },
    {
      url: '/api/sessions/s%2F1/browser/tabs/switch',
      method: 'POST',
      body: { tabId: 'tab-2', browserSessionId: 'lane-2' }
    },
    {
      url: '/api/sessions/s%2F1/browser/tabs/close',
      method: 'POST',
      body: { tabId: 'tab-2', browserSessionId: 'lane-2' }
    },
    {
      url: '/api/sessions/s%2F1/browser/emulate',
      method: 'POST',
      body: { colorScheme: 'dark', offline: true, browserSessionId: 'lane-2' }
    },
    {
      url: '/api/sessions/s%2F1/browser/logs',
      method: 'POST',
      body: {
        network: true,
        level: 'error',
        failedOnly: true,
        includeBody: true,
        filter: '/api/',
        clear: false,
        browserSessionId: 'lane-2'
      }
    }
  ]);
});

test('浏览器截图显示可追溯编号，区分留证和视觉核验，不直接暴露磁盘路径', async () => {
  const { BrowserEvidenceThumbnail } = await import('../src/components/inspector/browser/BrowserEvidenceView.tsx');
  const html = renderToStaticMarkup(React.createElement(BrowserEvidenceThumbnail, {
    sessionId: 's-test',
    item: { id: 'ev_5432', title: '失败记录', action: 'inspect', screenshotPath: '/private/sensitive.jpg' },
    onAnnotate: () => {}
  }));
  assert.match(html, /截图待核验/);
  assert.match(html, /ev_5432/);
  assert.match(html, /查看 失败记录 截图并标注坐标/);
  assert.doesNotMatch(html, /视觉核验通过|sensitive\.jpg/);
});

test('BrowserTabStrip renders compact tabs, fallbacks, active highlight, close guard, and disabled state', async () => {
  const { BrowserTabStrip, formatBrowserTabLabel } = await import('../src/components/inspector/browser/shared.tsx');

  assert.equal(formatBrowserTabLabel({ title: '仪表盘', url: 'http://localhost:5173/dashboard' }), '仪表盘');
  assert.equal(formatBrowserTabLabel({ title: '', url: 'http://localhost:5173/app' }), 'localhost:5173');
  assert.equal(formatBrowserTabLabel({ title: '(无标题)', url: 'https://example.com/docs' }), 'example.com');
  assert.equal(formatBrowserTabLabel({ title: 'about:blank', url: 'about:blank' }), '新标签页');
  assert.equal(formatBrowserTabLabel({ title: '', url: '' }), '新标签页');

  const multiHtml = renderToStaticMarkup(React.createElement(BrowserTabStrip, {
    tabs: [
      { id: 'tab-1', title: '首页', url: 'http://localhost:5173/', active: true },
      { id: 'tab-2', title: '', url: 'http://localhost:3000/api', active: false }
    ],
    activeTabId: 'tab-1',
    onSelect: () => {},
    onClose: () => {},
    onNewTab: () => {},
    onRefresh: () => {}
  }));
  assert.match(multiHtml, /id="browser-tabstrip"/);
  assert.match(multiHtml, /role="tablist"/);
  assert.match(multiHtml, /aria-selected="true"/);
  assert.match(multiHtml, /首页/);
  assert.match(multiHtml, /localhost:3000/);
  assert.match(multiHtml, /aria-label="关闭 首页"/);
  assert.match(multiHtml, /id="browser-tab-new"/);
  assert.match(multiHtml, /id="browser-tab-refresh"/);

  // 单标签不渲染关闭按钮，避免误关最后一个标签
  const singleHtml = renderToStaticMarkup(React.createElement(BrowserTabStrip, {
    tabs: [{ id: 'tab-1', title: '唯一页', url: 'http://localhost:5173/', active: true }],
    activeTabId: 'tab-1',
    onSelect: () => {},
    onClose: () => {},
    onNewTab: () => {},
    onRefresh: () => {}
  }));
  assert.doesNotMatch(singleHtml, /关闭 唯一页/);

  // 空列表加载态提示
  const emptyHtml = renderToStaticMarkup(React.createElement(BrowserTabStrip, {
    tabs: [],
    loading: true,
    onSelect: () => {},
    onClose: () => {},
    onNewTab: () => {},
    onRefresh: () => {}
  }));
  assert.match(emptyHtml, /正在同步标签/);
});

test('BrowserConsoleDrawer diagnostics formatting, composer handoff, counts, and filters work end-to-end', async () => {
  const {
    BrowserConsoleDrawer,
    countDiagnosticIssuesFromText,
    formatBrowserDiagnosticsPrompt,
    hasDiagnosticsContent,
    insertBrowserDiagnosticsQuote
  } = await import('../src/components/inspector/browser/shared.tsx');
  const { useStore } = await import('../src/store.ts');

  // 1. 空态与占位文案识别
  assert.equal(hasDiagnosticsContent(''), false);
  assert.equal(hasDiagnosticsContent('没有控制台记录'), false);
  assert.equal(hasDiagnosticsContent('没有网络记录'), false);
  assert.equal(hasDiagnosticsContent('控制台没有记录。\n完整日志: /tmp/a.log'), false);
  assert.equal(hasDiagnosticsContent('没有匹配的网络请求。\n完整日志: /tmp/a.log'), false);
  assert.equal(hasDiagnosticsContent('[error] TypeError: boom'), true);

  // 2. 控制台与网络错误兜底计数
  const consoleSample = [
    '控制台记录 3 条（显示最近 3 条）。完整日志: /tmp/c.log',
    '[log] boot ok',
    '[error] Uncaught TypeError: x is undefined @ http://localhost:5173/app.js:12',
    '[pageerror] ReferenceError: y is not defined'
  ].join('\n');
  assert.equal(countDiagnosticIssuesFromText(consoleSample, false), 2);

  const networkSample = [
    '网络请求 3 条（显示最近 3 条）。完整日志: /tmp/n.log',
    'GET http://localhost:5173/api/ok → 200 11ms [fetch]',
    'POST http://localhost:5173/api/save → 500 42ms [fetch]',
    'GET http://localhost:5173/api/dead → FAILED net::ERR_CONNECTION_REFUSED [fetch]'
  ].join('\n');
  assert.equal(countDiagnosticIssuesFromText(networkSample, true), 2);

  // 3. 诊断格式化 + 插入输入框并弹出准确提示
  const prompt = formatBrowserDiagnosticsPrompt({
    networkLog: true,
    text: networkSample,
    pageUrl: 'http://localhost:5173/settings',
    failedOnly: true
  });
  assert.match(prompt, /浏览器诊断信息（失败网络请求 \(4xx\/5xx\)）/);
  assert.match(prompt, /> 页面地址：http:\/\/localhost:5173\/settings/);
  assert.match(prompt, /> POST http:\/\/localhost:5173\/api\/save → 500/);
  assert.equal(formatBrowserDiagnosticsPrompt({ networkLog: false, text: '没有控制台记录' }), '');

  const prevComposer = useStore.getState().composerApi;
  const prevNotice = useStore.getState().ui.notice;
  let appended = '';
  let focused = false;
  useStore.setState({
    composerApi: {
      appendText: (txt) => { appended += txt; },
      focus: () => { focused = true; },
      getText: () => appended,
      setText: (txt) => { appended = txt; }
    }
  });
  try {
    const ok = insertBrowserDiagnosticsQuote({
      networkLog: false,
      text: consoleSample,
      pageUrl: 'http://localhost:5173/demo',
      consoleErrorsOnly: true
    });
    assert.equal(ok, true);
    assert.equal(focused, true);
    assert.match(appended, /控制台错误日志/);
    assert.match(appended, /http:\/\/localhost:5173\/demo/);
    assert.equal(useStore.getState().ui.notice?.text, '已将浏览器诊断信息插入输入框');
  } finally {
    useStore.setState((draft) => {
      draft.composerApi = prevComposer;
      draft.ui.notice = prevNotice;
    });
  }

  // 4. SSR 渲染：空日志禁用「发给 Pilot 排查」，有日志启用并展示过滤栏与标签徽标
  const emptyDrawerHtml = renderToStaticMarkup(React.createElement(BrowserConsoleDrawer, {
    networkLog: false,
    text: '没有控制台记录',
    closeLabel: '关闭日志',
    onClose: () => {},
    onModeChange: () => {},
    onConsoleErrorsOnlyChange: () => {},
    onRefresh: () => {},
    onClear: () => {}
  }));
  const emptySendTag = emptyDrawerHtml.match(/<button\b[^>]*id="browser-console-send-pilot"[^>]*>/)?.[0] || '';
  assert.ok(emptySendTag, 'expected send-to-pilot button in empty drawer');
  assert.match(emptySendTag, /\bdisabled(?:="")?(?=[\s>])/);
  assert.match(emptyDrawerHtml, /仅错误 \(error\)/);

  const networkDrawerHtml = renderToStaticMarkup(React.createElement(BrowserConsoleDrawer, {
    networkLog: true,
    text: networkSample,
    pageUrl: 'http://localhost:5173/demo',
    failedOnly: true,
    includeBody: true,
    errorCount: 1,
    failedRequestCount: 2,
    closeLabel: '关闭日志',
    onClose: () => {},
    onModeChange: () => {},
    onFailedOnlyChange: () => {},
    onIncludeBodyChange: () => {},
    onRefresh: () => {},
    onClear: () => {}
  }));
  assert.match(networkDrawerHtml, /仅失败 \(4xx\/5xx\)/);
  assert.match(networkDrawerHtml, /含响应体/);
  const activeSendTag = networkDrawerHtml.match(/<button\b[^>]*id="browser-console-send-pilot"[^>]*>/)?.[0] || '';
  assert.ok(activeSendTag, 'expected send-to-pilot button in populated drawer');
  assert.doesNotMatch(activeSendTag, /\bdisabled(?:="")?(?=[\s>])/);
});

test('BrowserSettings helpers, SSR controls, and frontend CSS/button hygiene pass strictly', async () => {
  const {
    BrowserSettings,
    formatCdpCandidateSource,
    formatCdpLaunchFeedback,
    normalizeCdpAllowHosts
  } = await import('../src/components/settings/BrowserSettings.tsx');

  // 1. Helper 行为校验
  assert.equal(normalizeCdpAllowHosts(' github.com, *.example.com ; GITHUB.COM \n api.demo.dev '), 'github.com, *.example.com, api.demo.dev');
  assert.equal(normalizeCdpAllowHosts('   '), '');
  assert.equal(formatCdpCandidateSource('port-scan'), '端口扫描');
  assert.equal(formatCdpCandidateSource('devtools-active-port'), 'Chrome 调试档案');
  assert.equal(formatCdpCandidateSource('configured'), '已保存配置');
  assert.equal(formatCdpCandidateSource(''), '本机探测');

  const launched = formatCdpLaunchFeedback({
    ok: true,
    endpoint: 'http://127.0.0.1:9222',
    browser: 'Chrome/135',
    protocolVersion: '1.3',
    alreadyRunning: false,
    error: ''
  });
  assert.equal(launched.isError, undefined);
  assert.match(launched.text, /已启动并接入本机 Chrome/);

  const already = formatCdpLaunchFeedback({
    ok: true,
    endpoint: 'http://127.0.0.1:9222',
    browser: 'Chrome/135',
    protocolVersion: '1.3',
    alreadyRunning: true,
    error: ''
  });
  assert.match(already.text, /已在运行并接入/);

  const failed = formatCdpLaunchFeedback({
    ok: false,
    endpoint: '',
    browser: '',
    protocolVersion: '',
    alreadyRunning: false,
    error: '未找到本机 Chrome'
  });
  assert.equal(failed.isError, true);
  assert.equal(failed.text, '未找到本机 Chrome');

  // 2. BrowserSettings SSR 覆盖全部新增控件
  const settingsHtml = renderToStaticMarkup(React.createElement(BrowserSettings));
  assert.match(settingsHtml, /id="browser-persistent-profile"/);
  assert.match(settingsHtml, /持久化浏览器档案/);
  assert.match(settingsHtml, /id="browser-cdp-discover"/);
  assert.match(settingsHtml, /扫描本机端口/);
  assert.match(settingsHtml, /id="browser-cdp-launch"/);
  assert.match(settingsHtml, /一键启动本机 Chrome/);
  assert.match(settingsHtml, /id="browser-cdp-allow-hosts"/);
  assert.match(settingsHtml, /外部站点放行域名/);

  // 3. 静态工程红线：无裸 <button>、无 !important、无硬编码颜色、WebBrowserPanel 完整接入新能力
  const webSrc = readRel('src/components/inspector/browser/WebBrowserPanel.tsx');
  const sharedSrc = readRel('src/components/inspector/browser/shared.tsx');
  const settingsSrc = readRel('src/components/settings/BrowserSettings.tsx');
  const panelCss = readRel('src/components/inspector/browser/browser-panel.css');
  const settingsCss = readRel('src/components/Settings.css');

  for (const [name, src] of [['WebBrowserPanel.tsx', webSrc], ['shared.tsx', sharedSrc], ['BrowserSettings.tsx', settingsSrc]]) {
    assert.equal(/<button\b/.test(src), false, `${name} must not contain bare <button>`);
    assert.equal(/from\s+['"]@astryxdesign\/core['"]/.test(src), false, `${name} must not import root @astryxdesign/core barrel`);
  }

  for (const [name, css] of [['browser-panel.css', panelCss], ['Settings.css', settingsCss]]) {
    const clean = css.replace(/\/\*[\s\S]*?\*\//g, '');
    assert.equal(/!important/i.test(clean), false, `${name} must not contain !important`);
    assert.equal(/#[0-9a-f]{3,8}\b|rgba?\s*\(|hsla?\s*\(/i.test(clean), false, `${name} must not contain hardcoded colors`);
  }

  assert.match(webSrc, /<BrowserTabStrip\b/);
  assert.match(webSrc, /id="browser-diag-btn"/);
  assert.match(webSrc, /api\.browserEmulate\(/);
  assert.match(webSrc, /模拟暗色模式 \(Dark\)/);
  assert.match(webSrc, /模拟亮色模式 \(Light\)/);
  assert.match(webSrc, /恢复跟随系统/);
  assert.match(webSrc, /开启离线模式/);
});

test('WebBrowserPanel supports CJK IME composition, clipboard paste, last-tab clear, closed recovery, HTTPS badge, and ACTION_TEXT parity', async () => {
  const { ACTION_TEXT } = await import('../src/components/inspector/browser/shared.tsx');
  assert.equal(ACTION_TEXT.fill_form, '批量填表');
  assert.equal(ACTION_TEXT.emulate, '环境模拟');
  assert.equal(ACTION_TEXT.storage_state, '状态存档');
  assert.equal(ACTION_TEXT.mock_route, '接口模拟');

  const webSrc = readRel('src/components/inspector/browser/WebBrowserPanel.tsx');
  const desktopSrc = readRel('src/components/inspector/browser/DesktopBrowserPanel.tsx');
  const panelCss = readRel('src/components/inspector/browser/browser-panel.css');

  // IME proxy textarea + paste + composition handlers
  assert.match(webSrc, /className="mirror-ime-proxy"/);
  assert.match(webSrc, /onCompositionStart=\{handleImeCompositionStart\}/);
  assert.match(webSrc, /onCompositionEnd=\{handleImeCompositionEnd\}/);
  assert.match(webSrc, /onInput=\{handleImeInput\}/);
  assert.match(webSrc, /onPaste=\{handleImePaste\}/);
  assert.match(webSrc, /clipboardData\?\.getData\('text\/plain'\)/);

  // Closing last tab clears stale frame; closed mode clears frame, surfaces disconnect message, and refreshes status on closed->live
  assert.match(webSrc, /if \(res\.tabs\.length === 0\)/);
  assert.match(webSrc, /if \(mirror\.mode === 'closed'\)/);
  assert.match(webSrc, /prevMode === 'closed' && mirror\.mode === 'live'/);

  // Draft new-tab ensures session and focuses address bar
  assert.match(webSrc, /handleNewTab[\s\S]*ensureSession\(\)/);

  // HTTPS badge in both Web & Desktop panels + clean CSS token rules + PetCompanion avoids covering browser stage/drawer
  assert.match(webSrc, /browser-address-lock is-https/);
  assert.match(desktopSrc, /browser-address-lock is-https/);
  assert.match(panelCss, /#panel-browser \.mirror-ime-proxy\s*\{/);
  assert.match(panelCss, /#panel-browser \.browser-address-lock\.is-https\s*\{/);
  const petSrc = readRel('src/components/PetCompanion.tsx');
  assert.match(petSrc, /state\.ui\.inspectorOpen/);
  assert.match(petSrc, /if \(inspectorOpen \|\| modalOpen \|\| pet\.cramped\) return null;/);
});

test('视频走查回归：临时标题、诊断抽屉摘要、视口勾选与加载占位不出字', async () => {
  const { formatBrowserTabLabel, isProvisionalTitle, splitDiagnosticsHeader } =
    await import('../src/components/inspector/browser/shared.tsx');

  assert.equal(isProvisionalTitle('Loading https://www.iana.org/help/example-domains'), true);
  assert.equal(isProvisionalTitle('Loading data table'), false);
  assert.equal(formatBrowserTabLabel({ title: 'Loading https://iana.org/x', url: 'https://www.iana.org/x' }), 'www.iana.org');

  const split = splitDiagnosticsHeader('控制台记录 2 条（显示最近 2 条）。完整日志: /tmp/a.log\n[error] boom\n[error] bang');
  assert.equal(split.body, '[error] boom\n[error] bang');
  assert.equal(split.logPath, '/tmp/a.log');
  assert.match(split.summary, /控制台记录 2 条/);
  assert.equal(splitDiagnosticsHeader('[error] 只有正文').body, '[error] 只有正文');

  const webSrc = readRel('src/components/inspector/browser/WebBrowserPanel.tsx');
  assert.match(webSrc, /viewportPreset === 'mobile' \? '✓ 手机视口/);
  assert.match(webSrc, /stripTabs/);

  const deferred = readRel('src/components/shell/WorkbenchDeferred.tsx');
  assert.doesNotMatch(deferred, /正在打开审阅面板/);
});

test('文件预览里的 Markdown 复用会话的排版：标题间距、列表、引用与代码块', () => {
  const css = readFileSync(resolve(dirname(fileURLToPath(import.meta.url)), '../src/components/thread/markdown-prose.css'), 'utf8');
  for (const needle of ['#panel-preview .preview-markdown) .bubble-md :is(h1, h2, h3, h4, h5, h6)',
    '.bubble-md blockquote', '.bubble-md li.md-task-item', '.md-code {']) {
    assert.ok(css.includes(needle), `预览排版缺少规则：${needle}`);
  }
});

test('可恢复/已同意的操作不再重复确认：文件回退直接执行，冲突交回 AI 不再二次询问', () => {
  const wb = readRel('src/components/files/FileWorkbench.tsx');
  assert.doesNotMatch(wb, /回退文件版本？/);
  assert.match(wb, /void run\('回退'/);
  const store = readRel('src/store/checkpoints-worktree.ts');
  assert.doesNotMatch(store, /让 AI 协助解决合并冲突？/);
  assert.match(store, /消解全部冲突标记并运行相关测试验证/);
});

test('懒加载弹窗不再先弹占位再替换：空闲预载 + 占位延迟出现，避免入场动画连播两次', () => {
  const src = readRel('src/components/shell/WorkbenchDeferred.tsx');
  assert.match(src, /export function preloadWorkbenchDialogs/);
  assert.match(src, /const Modals = lazyPreloadable\(/);
  assert.match(src, /export const Inspector = lazyPreloadable\(/, '审阅面板同样不能被 Suspense 节流拖慢 300ms');
  assert.match(src, /PRELOAD_CHUNKS = \[Modals, Inspector,/);
  assert.match(src, /preloadModalContents\(\)/);
  const modals = readRel('src/components/Modals.tsx');
  for (const name of ['SettingsModal', 'CommandPaletteModal', 'ProjectEditor']) assert.match(modals, new RegExp(`const ${name} = lazyPreloadable\\(`));
  assert.match(src, /preloadWorkbenchDialogs\(\)/);
  assert.match(src, /PLACEHOLDER_DELAY_MS/);
  assert.match(src, /if \(!visible\) return null;/);
});

test('用户点击即出的懒加载入口都走可预载 lazy，不再被 Suspense 白白拖慢 300ms', () => {
  const entries = [
    ['src/components/Sidebar.tsx', ['WorkspaceTree', 'SessionActionDialog']],
    ['src/components/composer/ComposerToolbar.tsx', ['ModelPicker', 'ContextUsagePanel']],
    ['src/components/Composer.tsx', ['MessageQueue', 'ComposerTopDocks', 'AgentDock', 'ComposerChangesStrip', 'ImagePreview']]
  ];
  for (const [file, names] of entries) {
    const src = readRel(file);
    for (const name of names) assert.match(src, new RegExp(`const ${name} = lazyPreloadable\\(.*\\{ idle: true \\}\\);`), `${file} 的 ${name} 需要空闲预载`);
  }
  assert.match(readRel('src/lib/lazy-preload.ts'), /export function scheduleIdlePreload/);
});

test('回滚完成后改动卡片显示「已撤销」，不再留着可重复点击的撤销按钮', () => {
  const card = readRel('src/components/thread/OutcomeCards.tsx');
  assert.match(card, /canRollback && rolledBack && <span className="changed-undone">已撤销<\/span>/);
  assert.match(card, /canRollback && !rolledBack && \(/);
  assert.match(card, /rolledBack=\{Boolean\(rolledBackRunId && rolledBackRuns\[rolledBackRunId\]\)\}/);
  assert.match(readRel('src/components/thread/outcome-plan.css'), /\.changed-undone \{/);
});

test('桌面端浏览器在隔离外网、子代理泳道、外部 CDP 与无 CDP 会话下自动切至实时镜像，切回 desktop 后恢复原生标签', () => {
  // 默认空白状态：保留原生 Electron 标签
  assert.equal(shouldUseDesktopLiveMirror({
    mirror: { mode: 'idle', url: '', backendMode: '', agentControlled: false, activeLane: 's1' },
    sessionId: 's1',
    preference: 'auto'
  }), false);

  // 本机原生 Electron 标签受控（backendMode=desktop）：保持 60fps 原生渲染
  assert.equal(shouldUseDesktopLiveMirror({
    mirror: { mode: 'live', url: 'http://localhost:5173', backendMode: 'desktop', agentControlled: true, activeLane: 's1' },
    activeDesktopControlled: true,
    sessionId: 's1',
    preference: 'auto'
  }), false);

  // 切换到外网隔离会话（backendMode=isolated）：自动切至实时镜像画布
  assert.equal(shouldUseDesktopLiveMirror({
    mirror: { mode: 'live', url: 'https://demo.playwright.dev/todomvc/', backendMode: 'isolated', agentControlled: true, activeLane: 's1' },
    activeDesktopControlled: false,
    sessionId: 's1',
    preference: 'auto'
  }), true);

  // 子代理浏览器泳道活跃（非 desktop 模式）：自动切至实时镜像画布
  assert.equal(shouldUseDesktopLiveMirror({
    mirror: { mode: 'live', url: 'http://127.0.0.1:4173', backendMode: 'local', agentControlled: true, activeLane: 's1::browser::bagent_1' },
    sessionId: 's1',
    preference: 'auto'
  }), true);

  // 用户手动点「桌面标签」覆盖，立即尊重偏好；点「智能体画面」立即切回镜像
  assert.equal(shouldUseDesktopLiveMirror({
    mirror: { mode: 'live', url: 'https://httpbin.org/', backendMode: 'isolated', agentControlled: true, activeLane: 's1' },
    sessionId: 's1',
    preference: 'desktop'
  }), false);
  assert.equal(hasLiveMirrorSession({
    mirror: { mode: 'live', url: 'https://httpbin.org/', backendMode: 'isolated', agentControlled: true, activeLane: 's1' },
    sessionId: 's1'
  }), true);
  assert.equal(shouldUseDesktopLiveMirror({
    mirror: { mode: 'idle', url: '', backendMode: 'desktop', agentControlled: false, activeLane: 's1' },
    sessionId: 's1',
    preference: 'mirror'
  }), true);
});

test('browserStateUpdate 实时处理 tabs 与 backendMode 事件，AgentTargetOverlay 渲染矢量光标与点击波纹', () => {
  const tabsPatch = browserStateUpdate('tabs', {
    activeTabId: 'tab-2',
    backendMode: 'isolated',
    tabs: [{ id: 'tab-2', title: 'TodoMVC', url: 'https://demo.playwright.dev', active: true }]
  });
  assert.equal(tabsPatch.activeTabId, 'tab-2');
  assert.equal(tabsPatch.backendMode, 'isolated');
  assert.equal(tabsPatch.tabs?.length, 1);

  const clickHtml = renderToStaticMarkup(
    React.createElement(AgentTargetOverlay, {
      box: { x: 100, y: 200, width: 120, height: 36 },
      x: 160,
      y: 218,
      stageWidth: 1280,
      stageHeight: 800,
      actionKind: 'click',
      actionLabel: '点击：提交',
      actionTs: 123456
    })
  );
  assert.match(clickHtml, /browser-target-box/);
  assert.match(clickHtml, /browser-agent-ripple/);
  assert.match(clickHtml, /browser-agent-cursor-svg/);
  assert.match(clickHtml, /点击：提交/);

  const hoverHtml = renderToStaticMarkup(
    React.createElement(AgentTargetOverlay, {
      x: 160,
      y: 218,
      stageWidth: 1280,
      stageHeight: 800,
      actionKind: 'hover',
      actionLabel: '悬停：菜单',
      actionTs: 123457
    })
  );
  assert.doesNotMatch(hoverHtml, /browser-agent-ripple/);
  assert.match(hoverHtml, /browser-agent-cursor-svg/);
});

test('桌面端用户正在查看真实网页时，后台并行浏览器子代理不会打断当前画面，用户仍可主动切换旁观', () => {
  // 用户桌面标签正打开真实网页（activeDesktopHasPage=true），后台并行子代理启动时不得强行切走用户页面
  assert.equal(shouldUseDesktopLiveMirror({
    mirror: { mode: 'live', url: 'http://127.0.0.1:4173/register', backendMode: 'local', agentControlled: true, activeLane: 's1::browser::bagent_1' },
    activeDesktopControlled: false,
    activeDesktopHasPage: true,
    sessionId: 's1',
    preference: 'auto'
  }), false);

  // 用户主动点击顶栏「子代理 (N)」切到镜像旁观时立即展示子代理实时画面
  assert.equal(shouldUseDesktopLiveMirror({
    mirror: { mode: 'live', url: 'http://127.0.0.1:4173/register', backendMode: 'local', agentControlled: true, activeLane: 's1::browser::bagent_1' },
    activeDesktopControlled: false,
    activeDesktopHasPage: true,
    sessionId: 's1',
    preference: 'mirror'
  }), true);

  // 桌面标签为空白页（activeDesktopHasPage=false）时，自动切至实时镜像画布供旁观
  assert.equal(shouldUseDesktopLiveMirror({
    mirror: { mode: 'live', url: 'http://127.0.0.1:4173/register', backendMode: 'local', agentControlled: true, activeLane: 's1::browser::bagent_1' },
    activeDesktopControlled: false,
    activeDesktopHasPage: false,
    sessionId: 's1',
    preference: 'auto'
  }), true);

  // ApprovalDock 必须包含非白名单外网域名的三档放行按钮
  const dockSource = readRel('src/components/composer/ApprovalDock.tsx');
  assert.match(dockSource, /仅本次允许/);
  assert.match(dockSource, /本次对话允许该域名/);
  assert.match(dockSource, /始终允许/);
  assert.match(dockSource, /session_domain/);
  assert.match(dockSource, /always_domain/);
});

test('Antigravity 对齐：四象限边缘防裁切徽标、双环波纹、防重影 pageOverlay 与零重渲染视频流', () => {
  // 1. 右下角目标自动向左上方翻转徽标，避免被画布边缘裁切；点击动作触发双环波纹与按压态
  const cornerHtml = renderToStaticMarkup(
    React.createElement(AgentTargetOverlay, {
      box: { x: 1120, y: 700, width: 110, height: 36 },
      x: 1175,
      y: 718,
      stageWidth: 1280,
      stageHeight: 800,
      actionKind: 'click',
      actionLabel: '点击：提交任务',
      actionTs: 999999
    })
  );
  assert.match(cornerHtml, /browser-agent-cursor-label is-left is-top/);
  assert.match(cornerHtml, /browser-agent-ripple-inner/);
  assert.match(cornerHtml, /browser-agent-cursor is-clicking/);
  assert.match(cornerHtml, /browser-agent-cursor-halo/);

  // 2. browserStateUpdate 正确同步 pageOverlay，并在 control-stopped / closed 时清零
  const overlayOff = browserStateUpdate('control-state', {
    agentControlled: true,
    controlStatus: '点击：提交任务',
    pageOverlay: false
  });
  assert.equal(overlayOff.pageOverlay, false);
  const overlayOn = browserStateUpdate('action', {
    kind: 'click',
    x: 100,
    y: 200,
    pageOverlay: true
  });
  assert.equal(overlayOn.pageOverlay, true);
  assert.equal(browserStateUpdate('control-stopped', {}, { pageOverlay: true }).pageOverlay, false);
  assert.equal(browserStateUpdate('closed', null, { pageOverlay: true }).pageOverlay, false);

  // 3. 零重渲染视频舞台 + 悬浮避让控制胶囊 + 平滑 rAF 录像回放
  const webSrc = readRel('src/components/inspector/browser/WebBrowserPanel.tsx');
  const controlSrc = readRel('src/components/inspector/browser/AgentControlBar.tsx');
  const replaySrc = readRel('src/components/inspector/browser/RecordingReplayModal.tsx');
  assert.match(webSrc, /imgRef\.current\.src\s*=\s*nextSrc/);
  assert.doesNotMatch(webSrc, /setFrameSrc\(/);
  assert.match(webSrc, /!hasPageOverlay/);
  assert.match(webSrc, /<AgentControlBar floating avoidBottom=\{targetNearBottom\}/);
  assert.match(controlSrc, /browser-takeover-btn/);
  assert.match(replaySrc, /requestAnimationFrame\(tick\)/);
  assert.match(replaySrc, /frame\.url !== 'about:blank'/);
});
