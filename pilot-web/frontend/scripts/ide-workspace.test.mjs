import test from 'node:test';
import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import * as nodeModule from 'node:module';
import { dirname, resolve } from 'node:path';
import { fileURLToPath } from 'node:url';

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
      'export async function load(url, context, nextLoad) { if (url.endsWith(".css")) return { format: "module", shortCircuit: true, source: "export default {};" }; return nextLoad(url, context); }'
    ),
    import.meta.url
  );
}

const ROOT = resolve(dirname(fileURLToPath(import.meta.url)), '..');

// Install mock browser globals BEFORE importing store/components
const storageMap = new Map();
const mockStorage = {
  get length() { return storageMap.size; },
  key: (i) => [...storageMap.keys()][i] ?? null,
  getItem: (k) => (storageMap.has(k) ? storageMap.get(k) : null),
  setItem: (k, v) => { storageMap.set(k, String(v)); },
  removeItem: (k) => { storageMap.delete(k); },
  clear: () => { storageMap.clear(); }
};

let fetchHandler = async () => new Response('{}', { status: 200, headers: { 'Content-Type': 'application/json' } });
async function mockFetch(input, init = {}) {
  const url = typeof input === 'string' ? input : input instanceof URL ? input.toString() : input.url;
  const method = (init.method || 'GET').toUpperCase();
  const body = typeof init.body === 'string' ? init.body : null;
  return fetchHandler(url, method, body, init);
}

globalThis.localStorage = mockStorage;
globalThis.sessionStorage = mockStorage;
globalThis.fetch = mockFetch;
globalThis.window = {
  fetch: mockFetch,
  localStorage: mockStorage,
  sessionStorage: mockStorage,
  location: { origin: 'http://127.0.0.1:8080', pathname: '/', search: '', hash: '', href: 'http://127.0.0.1:8080/' },
  addEventListener: () => {},
  removeEventListener: () => {},
  matchMedia: () => ({ matches: false, addEventListener: () => {}, removeEventListener: () => {} })
};
globalThis.document ??= {
  title: '',
  hidden: false,
  documentElement: { style: {}, dataset: {} },
  querySelector: () => null,
  querySelectorAll: () => []
};
globalThis.requestAnimationFrame ??= () => 1;
globalThis.cancelAnimationFrame ??= () => {};

function jsonResponse(data, status = 200) {
  return new Response(JSON.stringify(data), { status, headers: { 'Content-Type': 'application/json' } });
}

const React = (await import('react')).default;
const { renderToStaticMarkup } = await import('react-dom/server');

const { initialUi, useStore } = await import('../src/store.js');
const { useIdeStore } = await import('../src/lib/ide/ide-store.js');
const { setWorkbenchIdeMode } = await import('../src/components/shell/useWorkbenchShell.js');
const { WorkbenchTopbar } = await import('../src/components/shell/WorkbenchTopbar.js');
const {
  IDE_DEFAULT_LAYOUT,
  IDE_LAYOUT_STORAGE_KEY,
  analyzeStacktraceRich,
  buildDebugSnapshotFallbackPrompt,
  buildDiagnosticsAiPrompt,
  buildSaveRunConfigPayload,
  clampPaneSize,
  createEmptyRunConfigDraft,
  extractStartedRuns,
  findActiveRunForConfig,
  formatIdeModeShortcut,
  isActiveRunStatus,
  normalizeRichStacktrace,
  parseDebugSseEvent,
  readIdeLayoutPrefs,
  resolveRunDebugKind,
  runConfigKindBadge,
  writeIdeLayoutPrefs
} = await import('../src/components/ide/ide-helpers.js');
const { hasExpandableChildren } = await import('../src/components/ide/IdeDebugSubViews.js');
const { IdeRunBar } = await import('../src/components/ide/IdeRunBar.js');
const { IdeLeftSidebar } = await import('../src/components/ide/IdeLeftSidebar.js');
const { IdeDebugPanel } = await import('../src/components/ide/IdeDebugPanel.js');
const { IdeConsoleTab } = await import('../src/components/ide/IdeConsoleTab.js');
const { IdeProblemsTab } = await import('../src/components/ide/IdeProblemsTab.js');
const { IdeStackTraceTab } = await import('../src/components/ide/IdeStackTraceTab.js');
const { IdeBottomDock } = await import('../src/components/ide/IdeBottomDock.js');
const { IdeWorkspace } = await import('../src/components/ide/IdeWorkspace.js');

/** React 19 SSR uses useSyncExternalStore's 3rd arg; override in test to read live zustand snapshots. */
function withLiveSsrStores(fn) {
  const orig = React.useSyncExternalStore;
  React.useSyncExternalStore = (subscribe, getSnapshot) => orig(subscribe, getSnapshot, getSnapshot);
  try {
    return fn();
  } finally {
    React.useSyncExternalStore = orig;
  }
}

const LEGACY_CSS_VARS = new Set([
  '--sans', '--mono',
  '--bg', '--bg-soft', '--side-bg', '--toolbar-bg',
  '--panel', '--panel-2', '--panel-3', '--surface-2', '--ui-surface-2',
  '--line', '--border', '--line-2', '--line-soft', '--line-strong', '--composer-edge',
  '--ink', '--text', '--ink-2', '--muted', '--ink-soft', '--dim', '--ink-faint',
  '--accent', '--accent-soft', '--accent-line', '--on-accent',
  '--ok', '--warn', '--err', '--danger', '--violet',
  '--r-sm', '--r-md', '--r-lg', '--sheet-radius',
  '--ui-control', '--ui-row', '--ui-radius', '--ui-hover', '--ui-selected', '--ui-field'
]);

test('Design system & hygiene guard across all Wave 2 IDE workspace files (<= 600 lines, zero bare <button>, pure semantic tokens)', () => {
  const tsFiles = [
    'src/components/ide/ide-helpers.ts',
    'src/components/ide/IdeIcons.tsx',
    'src/components/ide/IdeRunBar.tsx',
    'src/components/ide/IdeRunBarPopovers.tsx',
    'src/components/ide/IdeFileTree.tsx',
    'src/components/ide/IdeLeftSidebar.tsx',
    'src/components/ide/useDebugEventStream.ts',
    'src/components/ide/IdeDebugSubViews.tsx',
    'src/components/ide/IdeDebugPanel.tsx',
    'src/components/ide/IdeConsoleTab.tsx',
    'src/components/ide/IdeProblemsTab.tsx',
    'src/components/ide/IdeStackTraceTab.tsx',
    'src/components/ide/IdeBottomDock.tsx',
    'src/components/ide/IdeWorkspace.tsx'
  ];
  const cssFiles = [
    'src/components/ide/ide-workspace.css',
    'src/components/ide/ide-dock.css'
  ];

  for (const rel of [...tsFiles, ...cssFiles]) {
    const raw = readFileSync(resolve(ROOT, rel), 'utf8');
    const lines = raw.split('\n').length - 1;
    assert.ok(lines <= 600, `${rel} exceeds 600 lines (${lines})`);
    assert.equal(/!important\b/i.test(raw), false, `${rel} must not contain !important`);
    assert.equal(/from\s+['"]@astryxdesign\/core['"]/.test(raw), false, `${rel} must not import root @astryxdesign/core`);
  }

  for (const rel of tsFiles.filter((f) => f.endsWith('.tsx'))) {
    const clean = readFileSync(resolve(ROOT, rel), 'utf8').replace(/\/\*[\s\S]*?\*\//g, '').replace(/^\s*\/\/.*$/gm, '');
    assert.equal(/<button\b/i.test(clean), false, `${rel} must not contain raw <button>`);
    assert.equal(/role=['"](?:tab|option|menuitem|treeitem|radio)['"][^>]*\bactive=/.test(clean), false, `${rel} must not pair role=tab/option/treeitem with active=`);
  }

  for (const rel of cssFiles) {
    const clean = readFileSync(resolve(ROOT, rel), 'utf8').replace(/\/\*[\s\S]*?\*\//g, '');
    assert.equal((clean.match(/\{/g) || []).length, (clean.match(/\}/g) || []).length, `${rel} has unbalanced braces`);
    assert.equal(/#[0-9a-f]{3,8}\b/i.test(clean), false, `${rel} must not contain hardcoded hex colors`);
    assert.equal(/\b(?:rgb|rgba|hsl|hsla)\s*\(/i.test(clean), false, `${rel} must not contain hardcoded rgb/hsl colors`);
    assert.equal(/backdrop-filter\s*:\s*(?!none\b)/i.test(clean), false, `${rel} must not use backdrop-filter blur`);
    assert.equal(/(?:linear|radial|conic)-gradient\s*\(/i.test(clean), false, `${rel} must not use decorative gradients`);
    for (const m of clean.matchAll(/font-size\s*:\s*([0-9.]+)px/gi)) {
      assert.ok(Number(m[1]) >= 11, `${rel} has font-size ${m[1]}px < 11px`);
    }
    for (const m of clean.matchAll(/var\(\s*(--[a-z0-9-]+)/gi)) {
      assert.equal(LEGACY_CSS_VARS.has(m[1]), false, `${rel} must not reference legacy token ${m[1]}`);
    }
  }
});

test('ide-helpers: RunConfig debug resolution, Compound active-run detection, StartRunResult parsing, and layout persistence', () => {
  const springCfg = { id: 'auto:spring', name: 'PilotServer', kind: 'spring_boot', command: 'mvn -pl pilot-server spring-boot:run', debugKind: 'java_jdi', autoDetected: true };
  const nodeCfg = { id: 'custom:node', name: 'Worker', kind: 'node', command: 'node server.js' };
  const shellCfg = { id: 'custom:lint', name: 'Lint', kind: 'shell', command: 'npm run lint' };
  const compoundCfg = { id: 'custom:full', name: 'Fullstack', kind: 'compound', command: '', compoundIds: ['auto:spring', 'custom:lint'] };
  const cyclicA = { id: 'cyc:a', name: 'A', kind: 'compound', command: '', compoundIds: ['cyc:b'] };
  const cyclicB = { id: 'cyc:b', name: 'B', kind: 'compound', command: '', compoundIds: ['cyc:a'] };
  const all = [springCfg, nodeCfg, shellCfg, compoundCfg, cyclicA, cyclicB];

  assert.equal(resolveRunDebugKind(springCfg, all), 'java_jdi');
  assert.equal(resolveRunDebugKind(nodeCfg, all), 'node_inspector');
  assert.equal(resolveRunDebugKind(shellCfg, all), 'none');
  assert.equal(resolveRunDebugKind(compoundCfg, all), 'java_jdi');
  assert.equal(resolveRunDebugKind(cyclicA, all), 'none');
  assert.equal(runConfigKindBadge('spring_boot'), 'Spring');
  assert.equal(runConfigKindBadge('compound'), 'Compound');
  assert.equal(isActiveRunStatus('RUNNING'), true);
  assert.equal(isActiveRunStatus('COMPLETED'), false);

  const runningMap = new Map([
    ['auto:spring', { runId: 't-1', configId: 'auto:spring', taskId: 't-1', name: 'PilotServer', mode: 'debug', status: 'RUNNING', debugPort: 5005 }]
  ]);
  assert.equal(findActiveRunForConfig(springCfg, runningMap, all)?.taskId, 't-1');
  assert.equal(findActiveRunForConfig(compoundCfg, runningMap, all)?.taskId, 't-1', 'Compound config detects running child');
  assert.equal(findActiveRunForConfig(shellCfg, runningMap, all), null);
  assert.equal(findActiveRunForConfig(cyclicA, runningMap, all), null, 'Cycle guard prevents infinite recursion');

  // Real backend StartRunResult shape vs flat ActiveRun shape
  const backendRes = {
    configId: 'custom:full',
    mode: 'debug',
    runs: [
      { configId: 'auto:spring', taskId: 'cmd-10', mode: 'debug', debugPort: 5005, status: 'RUNNING' },
      { configId: 'custom:lint', taskId: 'cmd-11', mode: 'run', debugPort: null, status: 'RUNNING' }
    ]
  };
  const extracted = extractStartedRuns(backendRes, 'custom:full', 'debug');
  assert.equal(extracted.length, 2);
  assert.equal(extracted[0].taskId, 'cmd-10');
  assert.equal(extracted[0].debugPort, 5005);
  assert.equal(extractStartedRuns({ runId: 'r-9', configId: 'auto:spring', mode: 'run', status: 'RUNNING' }).length, 1);

  // Form draft & save payload
  const cloned = createEmptyRunConfigDraft(springCfg);
  assert.equal(cloned.id, undefined, 'Auto-detected config clones to new custom id');
  assert.match(cloned.name, /自定义/);
  const payload = buildSaveRunConfigPayload({
    name: '  API Server  ',
    kind: 'spring_boot',
    command: 'mvn spring-boot:run',
    debugCommand: 'mvn spring-boot:run -Dport={{DEBUG_PORT}}',
    debugKind: 'java_jdi',
    workdir: 'pilot-server\\sub',
    beforeLaunchCommand: 'mvn compile',
    compoundIds: []
  });
  assert.equal(payload.name, 'API Server');
  assert.equal(payload.workdir, 'pilot-server/sub');
  assert.equal(payload.beforeLaunchCommand, 'mvn compile');

  // Layout prefs persistence & corruption fallback
  storageMap.clear();
  assert.deepEqual(readIdeLayoutPrefs(), IDE_DEFAULT_LAYOUT);
  writeIdeLayoutPrefs({ leftWidth: 310, bottomHeight: 320, agentWidth: 420, leftCollapsed: true });
  assert.deepEqual(readIdeLayoutPrefs(), { leftWidth: 310, bottomHeight: 320, agentWidth: 420, leftCollapsed: true });
  storageMap.set(IDE_LAYOUT_STORAGE_KEY, '{bad-json');
  assert.deepEqual(readIdeLayoutPrefs(), IDE_DEFAULT_LAYOUT);
  assert.equal(clampPaneSize(9999, 180, 440), 440);
  assert.equal(clampPaneSize(Number.NaN, 180, 440), 180);

  // Cross-platform mode shortcut label
  assert.equal(formatIdeModeShortcut('MacIntel'), '⌘⇧E');
  assert.equal(formatIdeModeShortcut('Win32'), 'Ctrl+Shift+E');
  assert.equal(formatIdeModeShortcut('Linux x86_64'), 'Ctrl+Shift+E');
});

test('ide-helpers: SSE parser, rich StackTrace analyzer, Diagnostics & Debug AI prompts', async () => {
  const paused = parseDebugSseEvent('paused', JSON.stringify({ path: 'src\\App.java', line: 42, frameId: 7, threadId: 'main', reason: 'breakpoint' }));
  assert.equal(paused.kind, 'paused');
  assert.equal(paused.path, 'src/App.java');
  assert.equal(paused.line, 42);
  assert.equal(paused.frameId, 7);

  const genericResumed = parseDebugSseEvent('message', JSON.stringify({ type: 'continued', threadId: 1 }));
  assert.equal(genericResumed.kind, 'resumed');

  const stderrOut = parseDebugSseEvent('output', JSON.stringify({ category: 'stderr', output: 'NullPointerException' }));
  assert.equal(stderrOut.kind, 'output');
  assert.equal(stderrOut.category, 'stderr');
  assert.equal(stderrOut.text, 'NullPointerException');

  const terminated = parseDebugSseEvent('terminated', 'VM exited');
  assert.equal(terminated.kind, 'terminated');
  assert.equal(terminated.text, 'VM exited');

  // Exact Java DebugModels.DebugEvent payloads (location.sourcePath + nested payload.text/stream + breakpoint_verified)
  const javaPaused = parseDebugSseEvent('paused', JSON.stringify({
    seq: 2, type: 'paused', timestamp: 1000, debugId: 'dbg-1', reason: 'breakpoint', threadId: 'main',
    location: { frameId: '0', name: 'App.run', className: 'com.demo.App', sourcePath: 'src/App.java', line: 27, inProject: true },
    payload: {}
  }));
  assert.equal(javaPaused.kind, 'paused');
  assert.equal(javaPaused.path, 'src/App.java');
  assert.equal(javaPaused.line, 27);
  assert.equal(javaPaused.frameId, '0');

  const javaOut = parseDebugSseEvent('output', JSON.stringify({
    seq: 3, type: 'output', timestamp: 1001, debugId: 'dbg-1', reason: 'stderr',
    payload: { seq: 1, stream: 'stderr', text: 'boom stacktrace\n' }
  }));
  assert.equal(javaOut.kind, 'output');
  assert.equal(javaOut.category, 'stderr');
  assert.equal(javaOut.text, 'boom stacktrace\n');

  const bpVerified = parseDebugSseEvent('breakpoint_verified', JSON.stringify({
    seq: 4, type: 'breakpoint_verified', reason: 'script_parsed',
    payload: { path: 'scripts/demo.mjs', line: 12, verified: true }
  }));
  assert.equal(bpVerified.kind, 'breakpoint');
  assert.equal(bpVerified.path, 'scripts/demo.mjs');
  assert.equal(bpVerified.line, 12);

  // Expandable variable check
  assert.equal(hasExpandableChildren({ name: 'list', value: 'Array(3)', variablesReference: 12 }), true);
  assert.equal(hasExpandableChildren({ name: 'obj', value: 'Map', variablesReference: 'ref-4' }), true);
  assert.equal(hasExpandableChildren({ name: 'count', value: '5', variablesReference: 0 }), false);
  assert.equal(hasExpandableChildren({ name: 'flag', value: 'true', variablesReference: '0' }), false);
  assert.equal(hasExpandableChildren({ name: 'str', value: '"ok"' }), false);

  // Diagnostics AI prompt (single + batch)
  const singlePrompt = buildDiagnosticsAiPrompt([
    { path: 'src/Main.java', line: 18, column: 9, severity: 'error', message: 'cannot find symbol', code: 'javac' }
  ]);
  assert.match(singlePrompt, /src\/Main\.java:18:9/);
  assert.match(singlePrompt, /cannot find symbol/);
  const batchPrompt = buildDiagnosticsAiPrompt([
    { path: 'a.ts', line: 1, severity: 'error', message: 'TS2322' },
    { path: 'b.ts', line: 2, severity: 'warning', message: 'unused var' }
  ], '错误项');
  assert.match(batchPrompt, /2 条诊断问题/);

  // Debug AI fallback prompt
  const dbgPrompt = buildDebugSnapshotFallbackPrompt(
    { id: 'dbg-1', name: 'Spring', kind: 'java_jdi', status: 'paused' },
    { path: 'src/OrderService.java', line: 88, frameId: 1, threadId: 'http-1' },
    [{ id: 1, name: 'OrderService.charge', path: 'src/OrderService.java', line: 88 }],
    [{ name: 'amount', value: '-10', type: 'int' }]
  );
  assert.match(dbgPrompt, /OrderService\.java:88/);
  assert.match(dbgPrompt, /amount.*-10/);

  // Rich StackTrace analysis via backend payload + store sync
  fetchHandler = async (url) => {
    if (url.endsWith('/ide/analyze-stacktrace')) {
      return jsonResponse({
        language: 'java',
        summary: 'java.lang.NullPointerException: user is null',
        causes: ['java.lang.NullPointerException: user is null'],
        inProjectCount: 1,
        frames: [
          { raw: 'at com.demo.UserService.load(UserService.java:52)', path: 'src/UserService.java', line: 52, symbol: 'UserService.load', inProject: true, rootCause: true },
          { raw: 'at org.springframework.web.DispatcherServlet.doService(DispatcherServlet.java:965)', path: '', line: 965, inProject: false, rootCause: false }
        ],
        snippets: [],
        aiPrompt: 'BACKEND_RICH_PROMPT_WITH_SNIPPETS'
      });
    }
    return jsonResponse({});
  };
  useIdeStore.getState().resetIdeState();
  const analyzed = await analyzeStacktraceRich('sess-1', 'java.lang.NullPointerException');
  assert.equal(analyzed.language, 'java');
  assert.equal(analyzed.inProjectCount, 1);
  assert.equal(analyzed.frames[0].inWorkspace, true);
  assert.equal(analyzed.frames[0].rootCause, true);
  assert.equal(analyzed.frames[1].inWorkspace, false);
  assert.equal(analyzed.aiPrompt, 'BACKEND_RICH_PROMPT_WITH_SNIPPETS');
  assert.equal(useIdeStore.getState().stacktraceAnalysis?.frames.length, 2);

  // Fallback prompt when backend omits aiPrompt
  const fallbackSt = normalizeRichStacktrace({ summary: 'TypeError: boom', frames: [{ raw: 'at src/a.ts:10', path: 'src/a.ts', line: 10, inWorkspace: true }] }, 'TypeError: boom');
  assert.match(fallbackSt.aiPrompt, /src\/a\.ts:10/);
});

test('Dual-view wiring: default ideMode=false, setWorkbenchIdeMode sidebar memory, WorkbenchTopbar SSR, and App.tsx tree stability + lazy split', () => {
  assert.equal(initialUi().ideMode, false, 'Default ui.ideMode must be false for zero regression');

  // Verify sidebar memory on enter/exit IDE mode
  useStore.getState().setUi({ ideMode: false, sidebarOpen: true });
  setWorkbenchIdeMode(true);
  assert.equal(useStore.getState().ui.ideMode, true);
  assert.equal(useStore.getState().ui.sidebarOpen, false, 'Entering IDE mode collapses legacy session sidebar');
  setWorkbenchIdeMode(false);
  assert.equal(useStore.getState().ui.ideMode, false);
  assert.equal(useStore.getState().ui.sidebarOpen, true, 'Exiting IDE mode restores desktop session sidebar');

  // WorkbenchTopbar SSR renders dual-view toggle & preserves existing controls
  const topbarHtml = withLiveSsrStores(() => renderToStaticMarkup(
    React.createElement(WorkbenchTopbar, {
      narrowViewport: false,
      viewportWidth: 1440,
      workspaceOpen: false,
      onOpenWorkspace: () => {}
    })
  ));
  assert.match(topbarHtml, /id="workbench-mode-chat"/);
  assert.match(topbarHtml, /id="workbench-mode-ide"/);
  assert.match(topbarHtml, /⌘⇧E|Ctrl\+Shift\+E/);
  assert.match(topbarHtml, /id="toggle-activity"/);
  assert.match(topbarHtml, /id="topbar-spotlight"/);

  // Structural guarantees in App.tsx, useWorkbenchShell.ts & IdeWorkspace.tsx
  const appSrc = readFileSync(resolve(ROOT, 'src/components/App.tsx'), 'utf8');
  assert.match(appSrc, /lazy\(\(\) => import\('\.\/ide\/IdeWorkspace\.js'\)/, 'App.tsx must lazy-load IdeWorkspace for code splitting');
  assert.match(appSrc, /key="thread-pane"/, 'App.tsx must keep #thread-pane keyed in the same stage slot to preserve Thread & Composer draft state');
  assert.match(appSrc, /id="ide-gutter-agent"/, 'App.tsx must expose draggable separator for right Agent pane in IDE mode');

  const shellSrc = readFileSync(resolve(ROOT, 'src/components/shell/useWorkbenchShell.ts'), 'utf8');
  assert.match(shellSrc, /KeyE/, 'useWorkbenchShell.ts must register Mod+Shift+E');
  assert.match(shellSrc, /ideDebugActive/, 'useWorkbenchShell.ts must let VS Code F5 pass through when debugging');

  const wsSrc = readFileSync(resolve(ROOT, 'src/components/ide/IdeWorkspace.tsx'), 'utf8');
  assert.match(wsSrc, /useIdeGlobalShortcuts\(\{\s*enabled:\s*true,\s*sessionId/, 'IdeWorkspace must wire useIdeGlobalShortcuts');
  assert.doesNotMatch(wsSrc, /useIdeGlobalShortcuts\(\{[^}]*onToggleIdeMode/, 'IdeWorkspace must not duplicate Mod+Shift+E handler in useIdeGlobalShortcuts');
});

test('IDE Workspace components SSR: IdeRunBar, IdeLeftSidebar, IdeDebugPanel, IdeConsoleTab, IdeProblemsTab, IdeStackTraceTab, IdeBottomDock & IdeWorkspace', () => {
  useIdeStore.getState().resetIdeState();
  useStore.setState({
    sessionId: 'sess-ide-1',
    workspace: '/workspace/pilot',
    changeReport: {
      gitRepository: true,
      files: [{ path: 'src/App.java', status: 'M', added: 14, removed: 3 }],
      diff: ''
    },
    commandTasks: [
      { taskId: 'cmd-1', command: 'mvn -pl pilot-server spring-boot:run', status: 'RUNNING', exitCode: null }
    ]
  });
  useIdeStore.setState({
    runConfigs: [
      { id: 'auto:spring', name: 'PilotServer', kind: 'spring_boot', command: 'mvn spring-boot:run', autoDetected: true }
    ],
    activeRuns: [
      { runId: 'cmd-1', configId: 'auto:spring', taskId: 'cmd-1', name: 'PilotServer', mode: 'debug', status: 'RUNNING', debugPort: 5005 }
    ],
    selectedConfigId: 'auto:spring',
    debugSessions: [
      { id: 'dbg-1', name: 'Java :5005', kind: 'java_jdi', status: 'paused', port: 5005, pausedPath: 'src/App.java', pausedLine: 42 },
      { id: 'dbg-2', name: 'Node :9229', kind: 'node_inspector', status: 'running', port: 9229 }
    ],
    activeDebugId: 'dbg-1',
    pausedLocation: { path: 'src/App.java', line: 42, frameId: 1, threadId: 'main' },
    frames: [
      { id: 1, name: 'App.handleRequest', path: 'src/App.java', line: 42, threadId: 'main' },
      { id: 2, name: 'App.main', path: 'src/App.java', line: 12, threadId: 'main' }
    ],
    variablesByRef: {
      'frame:1': [
        { name: 'request', value: 'HttpRequest@2f', type: 'HttpRequest', variablesReference: 9 },
        { name: 'retries', value: '3', type: 'int' }
      ]
    },
    breakpoints: {
      'src/App.java': [{ path: 'src/App.java', line: 42, enabled: true, condition: 'retries > 1' }]
    },
    diagnostics: [
      { path: 'src/App.java', line: 42, column: 10, severity: 'error', message: 'Null dereference', code: 'NP_NULL' },
      { path: 'src/Util.ts', line: 8, severity: 'warning', message: 'Unused import', code: 'TS6133' }
    ],
    outlineByFile: {
      'src/App.java': [{ name: 'App', kind: 'class', line: 5, children: [{ name: 'handleRequest', kind: 'method', line: 38 }] }]
    },
    tabs: [
      {
        path: 'src/App.java', title: 'App.java', content: 'class App {}', savedContent: 'class App {}',
        baseContent: 'class App {}', sha256: 'abc', dirty: false, loading: false, saving: false, error: '',
        diffMode: 'code', cursorLine: 42, cursorCol: 1, revealNonce: 0
      }
    ],
    activeTabPath: 'src/App.java',
    stacktraceAnalysis: {
      summary: 'java.lang.NullPointerException: request is null',
      frames: [
        { raw: 'at com.pilot.App.handleRequest(App.java:42)', path: 'src/App.java', line: 42, symbol: 'App.handleRequest', inWorkspace: true },
        { raw: 'at java.base/java.lang.Thread.run(Thread.java:1583)', inWorkspace: false }
      ]
    },
    bottomDockOpen: true,
    bottomDockTab: 'debug'
  });

  withLiveSsrStores(() => {
    const runBarHtml = renderToStaticMarkup(
      React.createElement(IdeRunBar, {
        sessionId: 'sess-ide-1', workspace: '/workspace/pilot', leftCollapsed: false, onToggleLeft: () => {}, agentOpen: true, onToggleAgent: () => {}
      })
    );
    assert.match(runBarHtml, /PilotServer/);
    assert.match(runBarHtml, /id="ide-btn-toggle-left"/);
    assert.match(runBarHtml, /id="ide-btn-run"/);
    assert.match(runBarHtml, /id="ide-btn-restart"/);
    assert.match(runBarHtml, /id="ide-btn-stop"/);
    assert.match(runBarHtml, /id="ide-btn-search-everywhere"/);
    assert.match(runBarHtml, /id="ide-btn-bottom-dock"/);
    assert.match(runBarHtml, /id="ide-btn-agent-pane"/);
    assert.match(runBarHtml, /id="ide-btn-debug"/, 'Debug button must be directly visible in top run bar');
    assert.match(runBarHtml, /id="ide-btn-attach"/, 'Attach button must be directly visible in top run bar');
    assert.doesNotMatch(runBarHtml, /id="ide-btn-find-in-files"/, 'Search triggers are unified into a single search bar');
    assert.doesNotMatch(runBarHtml, /id="ide-btn-nav-back"/, 'Nav back/forward buttons removed from topbar');
    assert.match(runBarHtml, /ide-run-kind-icon/);
    assert.doesNotMatch(runBarHtml, /id="ide-btn-keymap"/, 'Pure keymap switcher removed from topbar');
    assert.match(runBarHtml, /断点暂停 L42/);

    // Left sidebar across all 3 tabs
    useIdeStore.setState({ leftSidebarTab: 'changes' });
    const changesHtml = renderToStaticMarkup(React.createElement(IdeLeftSidebar, { sessionId: 'sess-ide-1', workspace: '/workspace/pilot' }));
    assert.match(changesHtml, /App\.java/);
    assert.match(changesHtml, /ide-file-icon/);
    assert.match(changesHtml, /\+14/);
    assert.match(changesHtml, /-3/);

    useIdeStore.setState({ leftSidebarTab: 'outline' });
    const outlineHtml = renderToStaticMarkup(React.createElement(IdeLeftSidebar, { sessionId: 'sess-ide-1', workspace: '/workspace/pilot' }));
    assert.match(outlineHtml, /handleRequest/);
    assert.match(outlineHtml, /ide-sym-badge/);
    assert.match(outlineHtml, /L38/);

    // Debug panel SSR
    const debugHtml = renderToStaticMarkup(React.createElement(IdeDebugPanel, { sessionId: 'sess-ide-1', workspace: '/workspace/pilot' }));
    assert.match(debugHtml, /id="ide-dbg-ai-snapshot"/);
    assert.match(debugHtml, /AI 分析当前断点现场/);
    assert.match(debugHtml, /App\.handleRequest/);
    assert.match(debugHtml, /HttpRequest@2f/);
    assert.match(debugHtml, /Java :5005/);
    assert.match(debugHtml, /Node :9229/);

    // Console, Problems, StackTrace tabs
    const consoleHtml = renderToStaticMarkup(React.createElement(IdeConsoleTab, { sessionId: 'sess-ide-1', workspace: '/workspace/pilot' }));
    assert.match(consoleHtml, /PilotServer/);
    assert.match(consoleHtml, /id="ide-console-ai-diagnose"/);

    const problemsHtml = renderToStaticMarkup(React.createElement(IdeProblemsTab, { sessionId: 'sess-ide-1', workspace: '/workspace/pilot' }));
    assert.match(problemsHtml, /Null dereference/);
    assert.match(problemsHtml, /AI 修复/);

    const stHtml = renderToStaticMarkup(React.createElement(IdeStackTraceTab, { sessionId: 'sess-ide-1', workspace: '/workspace/pilot' }));
    assert.match(stHtml, /id="ide-stacktrace-ai-fix"/);
    assert.match(stHtml, /src\/App\.java:42/);
    assert.match(stHtml, /外部框架帧 \(1\)/);

    // Full IdeBottomDock & IdeWorkspace SSR
    const dockHtml = renderToStaticMarkup(
      React.createElement(IdeBottomDock, {
        sessionId: 'sess-ide-1', workspace: '/workspace/pilot', height: 260, maximized: false,
        onStartResize: () => {}, onToggleMaximize: () => {}
      })
    );
    assert.match(dockHtml, /id="ide-dock-tab-run"/);
    assert.match(dockHtml, /id="ide-dock-tab-debug"/);
    assert.match(dockHtml, /id="ide-dock-tab-problems"/);
    assert.match(dockHtml, /id="ide-dock-tab-stacktrace"/);

    const wsHtml = renderToStaticMarkup(
      React.createElement(IdeWorkspace, {
        agentOpen: true, onToggleAgent: () => {}, onOpenAgent: () => {}, onExitIdeMode: () => {}
      })
    );
    assert.match(wsHtml, /id="ide-workspace"/);
    assert.match(wsHtml, /id="ide-gutter-left"/);
    assert.match(wsHtml, /id="ide-bottom-dock"/);
    assert.doesNotMatch(wsHtml, /ide-dock-strip/, 'Folded second bottom strip must be removed (S1)');

    // Idle bottom dock keeps Debug tab always visible and places + launcher outside .ide-dock-tabs
    useIdeStore.setState({
      activeDebugId: null,
      pausedLocation: null,
      breakpoints: {},
      stacktraceAnalysis: null,
      bottomDockOpen: true,
      bottomDockTab: 'terminal'
    });
    const idleDockHtml = renderToStaticMarkup(
      React.createElement(IdeBottomDock, {
        sessionId: 'sess-ide-1', workspace: '/workspace/pilot', height: 240, maximized: false,
        onStartResize: () => {}, onToggleMaximize: () => {}
      })
    );
    assert.match(idleDockHtml, /id="ide-dock-tab-terminal"/);
    assert.match(idleDockHtml, /id="ide-dock-tab-problems"/);
    assert.match(idleDockHtml, /id="ide-dock-tab-run"/);
    assert.match(idleDockHtml, /id="ide-dock-tab-debug"/);
    assert.doesNotMatch(idleDockHtml, /id="ide-dock-tab-stacktrace"/);
    assert.match(idleDockHtml, /id="ide-dock-more-btn"/);
    const tabsCloseIdx = idleDockHtml.indexOf('</div>', idleDockHtml.indexOf('class="ide-dock-tabs"'));
    const moreIdx = idleDockHtml.indexOf('class="ide-dock-more"');
    assert.ok(tabsCloseIdx > 0 && moreIdx > tabsCloseIdx, '.ide-dock-more must sit outside .ide-dock-tabs so menu is never clipped');

    // Collapsed dock keeps status bar dock quick toggles (including Debug) without ide-dock-strip
    useIdeStore.setState({ bottomDockOpen: false });
    const collapsedWsHtml = renderToStaticMarkup(
      React.createElement(IdeWorkspace, {
        agentOpen: true, onToggleAgent: () => {}, onOpenAgent: () => {}, onExitIdeMode: () => {}
      })
    );
    assert.doesNotMatch(collapsedWsHtml, /ide-dock-strip/);
    assert.match(collapsedWsHtml, /id="ide-status-dock-terminal"/);
    assert.match(collapsedWsHtml, /id="ide-status-dock-problems"/);
    assert.match(collapsedWsHtml, /id="ide-status-dock-run"/);
    assert.match(collapsedWsHtml, /id="ide-status-dock-debug"/);
  });

  // Reset store cleanly
  useIdeStore.getState().resetIdeState();
});
