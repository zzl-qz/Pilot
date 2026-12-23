import test from 'node:test';
import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import * as nodeModule from 'node:module';
import { resolve, dirname } from 'node:path';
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
      'export async function load(url, context, nextLoad) {'
      + 'if (url.endsWith(".css")) return { format: "module", shortCircuit: true, source: "export default {};" };'
      + 'return nextLoad(url, context); }'
    )
  );
}

const ROOT = resolve(dirname(fileURLToPath(import.meta.url)), '..');

// Install mock browser globals & controllable fetch BEFORE importing src/api.ts / ide-store.ts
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
const recordedRequests = [];

async function mockFetch(input, init = {}) {
  const url = typeof input === 'string' ? input : input instanceof URL ? input.toString() : input.url;
  const method = (init.method || 'GET').toUpperCase();
  const body = typeof init.body === 'string' ? init.body : null;
  recordedRequests.push({ url, method, body });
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
  documentElement: { style: {} },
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
const { Compartment, EditorState } = await import('@codemirror/state');

const { ideApi } = await import('../src/lib/ide/ide-api.js');
const {
  IDE_KEYMAP_STORAGE_KEY,
  createDoubleShiftTracker,
  formatIdeShortcut,
  formatShortcutSpec,
  getIdeShortcutBindings,
  matchIdeShortcut,
  readIdeKeymap,
  writeIdeKeymap
} = await import('../src/lib/ide/ide-keymap.js');
const { reconstructOriginalFromPatch, useIdeStore } = await import('../src/lib/ide/ide-store.js');
const {
  breakpointsField,
  createBreakpointGutterExtension,
  createIdeEditableExtensions,
  createPausedLineExtension,
  createPilotEditorTheme,
  detectLanguageId,
  extractWordAtPosition,
  loadLanguageExtension,
  pausedLineField,
  setBreakpointsEffect,
  setPausedLineEffect,
  toCodeMirrorDiagnostics
} = await import('../src/components/ide/codemirror-theme.js');
const { CodeMirrorEditor, buildIdeSelectionPrompt } = await import('../src/components/ide/CodeMirrorEditor.js');
const {
  IdeSearchEverywhere,
  flattenOutlineSymbols,
  fuzzyMatchFilePath,
  parseQuickOpenQuery,
  parseSearchQueryTarget
} = await import('../src/components/ide/IdeSearchEverywhere.js');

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

test('Design system & quality hygiene: zero bare <button>, zero hardcoded colors, zero !important, zero blur, <= 600 lines', () => {
  const ideFiles = [
    'src/lib/ide/ide-api.ts',
    'src/lib/ide/ide-api-normalizers.ts',
    'src/lib/ide/ide-keymap.ts',
    'src/lib/ide/ide-persistence.ts',
    'src/lib/ide/ide-store.ts',
    'src/components/ide/codemirror-theme.ts',
    'src/components/ide/ide-code-folding.ts',
    'src/components/ide/ide-doc-comment-parser.ts',
    'src/components/ide/ide-doc-comment-render.ts',
    'src/components/ide/ide-doc-markers.ts',
    'src/components/ide/ide-doc-markers-cm.ts',
    'src/components/ide/ide-doc-comments.css',
    'src/components/ide/IdeMarkersTab.tsx',
    'src/components/ide/CodeMirrorEditor.tsx',
    'src/components/ide/IdeGutterRunPopover.tsx',
    'src/components/ide/IdeRunBar.tsx',
    'src/components/ide/IdeRunBarPopovers.tsx',
    'src/components/ide/IdeTabBar.tsx',
    'src/components/ide/IdeFindInFilesModal.tsx',
    'src/components/ide/IdeGoToLineModal.tsx',
    'src/components/ide/IdeSearchEverywhere.tsx',
    'src/components/ide/ide-file-types.ts',
    'src/components/ide/ide-stream-languages.ts',
    'src/components/ide/IdeBinaryAndDataViewers.tsx',
    'src/components/ide/IdeFilePreviewPane.tsx',
    'src/components/ide/IdeEditorChrome.tsx',
    'src/components/ide/IdeIcons.tsx',
    'src/components/ide/IdeLeftSidebar.tsx',
    'src/components/ide/IdeFileTree.tsx',
    'src/components/ide/ide-viewers.css',
    'src/components/ide/ide-icons.css',
    'src/components/ide/ide.css'
  ];

  for (const rel of ideFiles) {
    const raw = readFileSync(resolve(ROOT, rel), 'utf8');
    const lineCount = raw.split('\n').length - 1;
    assert.ok(lineCount <= 600, `${rel} exceeds 600 lines (${lineCount})`);
    assert.equal(/!important\b/i.test(raw), false, `${rel} must not use !important`);
    assert.equal(/from\s+['"]@astryxdesign\/core['"]/.test(raw), false, `${rel} must not import root @astryxdesign/core`);
  }

  for (const rel of [
    'src/components/ide/CodeMirrorEditor.tsx',
    'src/components/ide/IdeGutterRunPopover.tsx',
    'src/components/ide/IdeRunBar.tsx',
    'src/components/ide/IdeRunBarPopovers.tsx',
    'src/components/ide/IdeTabBar.tsx',
    'src/components/ide/IdeFindInFilesModal.tsx',
    'src/components/ide/IdeGoToLineModal.tsx',
    'src/components/ide/IdeSearchEverywhere.tsx'
  ]) {
    const clean = readFileSync(resolve(ROOT, rel), 'utf8').replace(/\/\*[\s\S]*?\*\//g, '').replace(/^\s*\/\/.*$/gm, '');
    assert.equal(/<button\b/.test(clean), false, `${rel} must not contain raw <button>`);
    assert.equal(/role=['"](?:tab|option|menuitem)['"][^>]*\bactive=/.test(clean), false, `${rel} must not pass active with role=tab/option`);
  }

  for (const rel of ['src/components/ide/ide.css', 'src/components/ide/ide-icons.css', 'src/components/ide/ide-viewers.css', 'src/components/ide/codemirror-theme.ts']) {
    const clean = readFileSync(resolve(ROOT, rel), 'utf8').replace(/\/\*[\s\S]*?\*\//g, '');
    assert.equal(/#[0-9a-f]{3,8}\b/i.test(clean), false, `${rel} must not contain hardcoded hex colors`);
    assert.equal(/\b(?:rgb|rgba|hsl|hsla)\s*\(/i.test(clean), false, `${rel} must not contain hardcoded rgb/hsl colors`);
    assert.equal(/backdrop-filter\s*:\s*(?!none\b)/i.test(clean), false, `${rel} must not use backdrop-filter blur`);
    assert.equal(/(?:linear|radial|conic)-gradient\s*\(/i.test(clean), false, `${rel} must not use decorative gradients`);
    for (const match of clean.matchAll(/font-size\s*:\s*([0-9.]+)px/gi)) {
      assert.ok(Number(match[1]) >= 11, `${rel} has font-size ${match[1]}px < 11px`);
    }
    for (const match of clean.matchAll(/var\(\s*(--[a-z0-9-]+)/gi)) {
      assert.equal(LEGACY_CSS_VARS.has(match[1]), false, `${rel} must not use legacy token ${match[1]}`);
    }
  }
});

test('ide-keymap: Double Shift tracker handles valid double-tap, timeout, repeat, Shift+A, and IME cleanly', () => {
  const tracker = createDoubleShiftTracker(380);

  // Valid double tap within 380ms
  assert.equal(tracker.onKeyDown({ key: 'Shift' }, 1000), false);
  assert.equal(tracker.onKeyUp({ key: 'Shift' }, 1060), false);
  assert.equal(tracker.onKeyDown({ key: 'Shift' }, 1180), false);
  assert.equal(tracker.onKeyUp({ key: 'Shift' }, 1240), true);

  // Outside window does not trigger
  assert.equal(tracker.onKeyDown({ key: 'Shift' }, 2000), false);
  assert.equal(tracker.onKeyUp({ key: 'Shift' }, 2050), false);
  assert.equal(tracker.onKeyDown({ key: 'Shift' }, 2500), false);
  assert.equal(tracker.onKeyUp({ key: 'Shift' }, 2540), false);

  // Typing Shift then capital Shift+A must NOT false-trigger
  tracker.reset();
  tracker.onKeyDown({ key: 'Shift' }, 3000);
  tracker.onKeyUp({ key: 'Shift' }, 3040);
  tracker.onKeyDown({ key: 'Shift' }, 3120);
  tracker.onKeyDown({ key: 'A', shiftKey: true }, 3150);
  assert.equal(tracker.onKeyUp({ key: 'Shift' }, 3200), false);

  // Long hold repeat must NOT trigger
  tracker.reset();
  tracker.onKeyDown({ key: 'Shift' }, 4000);
  tracker.onKeyUp({ key: 'Shift' }, 4040);
  tracker.onKeyDown({ key: 'Shift' }, 4120);
  tracker.onKeyDown({ key: 'Shift', repeat: true }, 4200);
  assert.equal(tracker.onKeyUp({ key: 'Shift' }, 4230), false);

  // IME composing must NOT trigger
  tracker.reset();
  tracker.onKeyDown({ key: 'Shift', isComposing: true }, 5000);
  assert.equal(tracker.onKeyUp({ key: 'Shift', isComposing: true }, 5040), false);
});

test('ide-keymap: JetBrains & VS Code shortcuts match accurately across macOS and Windows/Linux + persist to storage', () => {
  // JetBrains on macOS
  assert.equal(matchIdeShortcut({ key: 'e', metaKey: true }, 'jetbrains', 'MacIntel'), 'recent-files');
  assert.equal(matchIdeShortcut({ key: 'F12', metaKey: true }, 'jetbrains', 'MacIntel'), 'file-structure');
  assert.equal(matchIdeShortcut({ key: 'b', metaKey: true }, 'jetbrains', 'MacIntel'), 'go-to-definition');
  assert.equal(matchIdeShortcut({ key: 'F7', altKey: true }, 'jetbrains', 'MacIntel'), 'find-references');
  assert.equal(matchIdeShortcut({ key: 'F8', metaKey: true }, 'jetbrains', 'MacIntel'), 'toggle-breakpoint');
  assert.equal(matchIdeShortcut({ key: 'F9' }, 'jetbrains', 'MacIntel'), 'debug-resume');
  assert.equal(matchIdeShortcut({ key: 'F8' }, 'jetbrains', 'MacIntel'), 'debug-step-over');
  assert.equal(matchIdeShortcut({ key: 'F7' }, 'jetbrains', 'MacIntel'), 'debug-step-into');
  assert.equal(matchIdeShortcut({ key: 'F8', shiftKey: true }, 'jetbrains', 'MacIntel'), 'debug-step-out');
  assert.equal(matchIdeShortcut({ key: 'F8', altKey: true }, 'jetbrains', 'MacIntel'), 'debug-evaluate');
  assert.equal(matchIdeShortcut({ key: 'E', metaKey: true, shiftKey: true }, 'jetbrains', 'MacIntel'), 'toggle-ide-mode');

  // JetBrains on Windows/Linux (Ctrl instead of Meta)
  assert.equal(matchIdeShortcut({ key: 'e', ctrlKey: true }, 'jetbrains', 'Win32'), 'recent-files');
  assert.equal(matchIdeShortcut({ key: 'e', metaKey: true }, 'jetbrains', 'Win32'), null);
  assert.equal(matchIdeShortcut({ key: 'b', ctrlKey: true }, 'jetbrains', 'Linux x86_64'), 'go-to-definition');

  // VS Code scheme (including all 7 previously missing action branches)
  assert.equal(matchIdeShortcut({ key: 'p', ctrlKey: true }, 'vscode', 'Win32'), 'search-everywhere');
  assert.equal(matchIdeShortcut({ key: 'Tab', metaKey: true }, 'vscode', 'MacIntel'), 'recent-files');
  assert.equal(matchIdeShortcut({ key: 'o', metaKey: true, shiftKey: true }, 'vscode', 'MacIntel'), 'file-structure');
  assert.equal(matchIdeShortcut({ key: 'g', ctrlKey: true }, 'vscode', 'MacIntel'), 'goto-line');
  assert.equal(matchIdeShortcut({ key: 'g', ctrlKey: true }, 'vscode', 'Win32'), 'goto-line');
  assert.equal(matchIdeShortcut({ key: 'ArrowLeft', altKey: true }, 'vscode', 'Win32'), 'navigate-back');
  assert.equal(matchIdeShortcut({ key: 'ArrowRight', altKey: true }, 'vscode', 'MacIntel'), 'navigate-forward');
  assert.equal(matchIdeShortcut({ key: 'w', altKey: true }, 'vscode', 'Linux x86_64'), 'close-tab');
  assert.equal(matchIdeShortcut({ key: 'F10', shiftKey: true }, 'vscode', 'Win32'), 'run-current');
  assert.equal(matchIdeShortcut({ key: 'F9', shiftKey: true }, 'vscode', 'MacIntel'), 'debug-current');
  assert.equal(matchIdeShortcut({ key: 'F2', metaKey: true }, 'vscode', 'MacIntel'), 'stop-current');
  assert.equal(matchIdeShortcut({ key: 'F12' }, 'vscode', 'Win32'), 'go-to-definition');
  assert.equal(matchIdeShortcut({ key: 'F12', shiftKey: true }, 'vscode', 'Win32'), 'find-references');
  assert.equal(matchIdeShortcut({ key: 'F9' }, 'vscode', 'Win32'), 'toggle-breakpoint');
  assert.equal(matchIdeShortcut({ key: 'F5' }, 'vscode', 'Win32'), 'debug-resume');
  assert.equal(matchIdeShortcut({ key: 'F10' }, 'vscode', 'Win32'), 'debug-step-over');
  assert.equal(matchIdeShortcut({ key: 'F11' }, 'vscode', 'Win32'), 'debug-step-into');
  assert.equal(matchIdeShortcut({ key: 'F11', shiftKey: true }, 'vscode', 'Win32'), 'debug-step-out');

  // Universal shortcuts work across BOTH jetbrains & vscode on all platforms
  for (const scheme of ['jetbrains', 'vscode']) {
    assert.equal(matchIdeShortcut({ key: 'p', metaKey: true }, scheme, 'MacIntel'), 'search-everywhere');
    assert.equal(matchIdeShortcut({ key: 'p', ctrlKey: true }, scheme, 'Win32'), 'search-everywhere');
    assert.equal(matchIdeShortcut({ key: 'o', metaKey: true, shiftKey: true }, scheme, 'MacIntel'), 'file-structure');
    assert.equal(matchIdeShortcut({ key: 'o', ctrlKey: true, shiftKey: true }, scheme, 'Linux x86_64'), 'file-structure');
    assert.equal(matchIdeShortcut({ key: 't', metaKey: true, shiftKey: true }, scheme, 'MacIntel'), 'reopen-closed-tab');
    assert.equal(matchIdeShortcut({ key: 't', ctrlKey: true, shiftKey: true }, scheme, 'Win32'), 'reopen-closed-tab');
    assert.equal(matchIdeShortcut({ key: '.', metaKey: true }, scheme, 'MacIntel'), 'quick-fix');
    assert.equal(matchIdeShortcut({ key: '.', ctrlKey: true }, scheme, 'Win32'), 'quick-fix');
    assert.equal(matchIdeShortcut({ key: 'Enter', altKey: true }, scheme, 'Linux x86_64'), 'quick-fix');
  }

  // AltGr / IME ignored
  assert.equal(matchIdeShortcut({ key: 'b', ctrlKey: true, getModifierState: (k) => k === 'AltGraph' }, 'jetbrains', 'Win32'), null);
  assert.equal(matchIdeShortcut({ key: 'b', metaKey: true, keyCode: 229 }, 'jetbrains', 'MacIntel'), null);

  // JetBrains veteran shortcuts: Find in Files, Go to Line, Back/Forward, Close Tab, Run/Debug/Stop
  assert.equal(matchIdeShortcut({ key: 'F', metaKey: true, shiftKey: true }, 'jetbrains', 'MacIntel'), 'find-in-files');
  assert.equal(matchIdeShortcut({ key: 'F', ctrlKey: true, shiftKey: true }, 'jetbrains', 'Win32'), 'find-in-files');
  assert.equal(matchIdeShortcut({ key: 'l', metaKey: true }, 'jetbrains', 'MacIntel'), 'goto-line');
  assert.equal(matchIdeShortcut({ key: 'g', ctrlKey: true }, 'jetbrains', 'Win32'), 'goto-line');
  assert.equal(matchIdeShortcut({ key: '[', metaKey: true }, 'jetbrains', 'MacIntel'), 'navigate-back');
  assert.equal(matchIdeShortcut({ key: ']', metaKey: true }, 'jetbrains', 'MacIntel'), 'navigate-forward');
  assert.equal(matchIdeShortcut({ key: 'ArrowLeft', ctrlKey: true, altKey: true }, 'jetbrains', 'Win32'), 'navigate-back');
  assert.equal(matchIdeShortcut({ key: 'ArrowRight', ctrlKey: true, altKey: true }, 'jetbrains', 'Win32'), 'navigate-forward');
  assert.equal(matchIdeShortcut({ key: 'w', altKey: true }, 'jetbrains', 'MacIntel'), 'close-tab');
  assert.equal(matchIdeShortcut({ key: 'r', ctrlKey: true }, 'jetbrains', 'MacIntel'), 'run-current');
  assert.equal(matchIdeShortcut({ key: 'd', ctrlKey: true }, 'jetbrains', 'MacIntel'), 'debug-current');
  assert.equal(matchIdeShortcut({ key: 'F10', shiftKey: true }, 'jetbrains', 'Win32'), 'run-current');
  assert.equal(matchIdeShortcut({ key: 'F9', shiftKey: true }, 'jetbrains', 'Win32'), 'debug-current');
  assert.equal(matchIdeShortcut({ key: 'F2', metaKey: true }, 'jetbrains', 'MacIntel'), 'stop-current');
  assert.equal(matchIdeShortcut({ key: 'F2', ctrlKey: true }, 'jetbrains', 'Linux x86_64'), 'stop-current');

  // Human-readable labels
  assert.equal(formatShortcutSpec('Double Shift', 'MacIntel'), '⇧⇧');
  assert.equal(formatShortcutSpec('Double Shift', 'Win32'), 'Shift×2');
  assert.equal(formatIdeShortcut('find-references', 'jetbrains', 'MacIntel'), '⌥F7');
  assert.equal(formatIdeShortcut('find-references', 'jetbrains', 'Linux'), 'Alt+F7');
  assert.equal(formatIdeShortcut('goto-line', 'jetbrains', 'MacIntel'), '⌘L');
  assert.equal(formatIdeShortcut('goto-line', 'jetbrains', 'Win32'), 'Ctrl+G');
  assert.equal(formatIdeShortcut('run-current', 'jetbrains', 'MacIntel'), '⌃R');
  assert.equal(formatIdeShortcut('run-current', 'jetbrains', 'Win32'), 'Shift+F10');
  assert.equal(formatIdeShortcut('toggle-ide-mode', 'jetbrains', 'MacIntel'), '⌘⇧E');
  assert.equal(formatIdeShortcut('toggle-ide-mode', 'jetbrains', 'Win32'), 'Ctrl+Shift+E');
  assert.equal(formatIdeShortcut('reopen-closed-tab', 'jetbrains', 'MacIntel'), '⌘⇧T');
  assert.equal(formatIdeShortcut('reopen-closed-tab', 'vscode', 'Win32'), 'Ctrl+Shift+T');
  assert.equal(formatIdeShortcut('quick-fix', 'vscode', 'MacIntel'), '⌘.');
  assert.equal(formatIdeShortcut('quick-fix', 'vscode', 'Win32'), 'Ctrl+.');
  assert.equal(getIdeShortcutBindings('jetbrains', 'MacIntel').length, 23);

  // Persistence
  storageMap.clear();
  assert.equal(readIdeKeymap(mockStorage), 'jetbrains');
  writeIdeKeymap('vscode', mockStorage);
  assert.equal(storageMap.get(IDE_KEYMAP_STORAGE_KEY), 'vscode');
  assert.equal(readIdeKeymap(mockStorage), 'vscode');
});

test('ide-api: exercises all IDE intelligence, Run Config, and Debug endpoints with URL encoding and normalization', async () => {
  recordedRequests.length = 0;
  fetchHandler = async (url, method) => {
    if (url.includes('/ide/search-everywhere')) {
      return jsonResponse({ items: [{ kind: 'file', path: 'src\\App.java', name: 'App.java' }, { kind: 'method', path: 'src/App.java', name: 'main', line: 12 }] });
    }
    if (url.includes('/ide/outline')) {
      return jsonResponse({ symbols: [{ name: 'App', kind: 'class', line: 1, children: [{ name: 'run', kind: 'method', line: 8 }] }] });
    }
    if (url.includes('/ide/definition')) {
      return jsonResponse({ locations: [{ path: 'src/Service.java', line: 42, column: 5, symbol: 'Service' }] });
    }
    if (url.includes('/ide/references')) {
      return jsonResponse({ symbol: 'Service', references: [{ path: 'src/App.java', line: 15, preview: 'new Service()' }] });
    }
    if (url.includes('/ide/diagnostics')) {
      return jsonResponse({ diagnostics: [{ path: 'src/App.java', line: 9, severity: 'WARN', message: 'Unused import' }] });
    }
    if (url.includes('/ide/analyze-stacktrace')) {
      return jsonResponse({ summary: 'NPE', frames: [{ raw: 'at App.run(App.java:20)', path: 'src/App.java', line: 20, inWorkspace: true }] });
    }
    if (url.includes('/ide/run-configs') && method === 'GET') {
      return jsonResponse({ configs: [{ id: 'cfg/1', name: 'App', kind: 'java', command: 'mvn test' }], activeRuns: [] });
    }
    if (url.includes('/ide/run-configs') && method === 'POST' && url.endsWith('/run-configs')) {
      return jsonResponse({ id: 'cfg/2', name: 'New', kind: 'node', command: 'npm test' });
    }
    if (url.includes('/ide/run-configs/') && method === 'DELETE') {
      return new Response(null, { status: 204 });
    }
    if (url.includes('/start') || url.includes('/restart') || url.includes('/stop')) {
      return jsonResponse({ runId: 'r1', configId: 'cfg/1', name: 'App', mode: 'debug', status: 'running', debugId: 'dbg/1' });
    }
    if (url.includes('/debug/sessions')) {
      return jsonResponse({ sessions: [{ id: 'dbg/1', status: 'paused', pausedPath: 'src/App.java', pausedLine: 20 }] });
    }
    if (url.includes('/debug/launch') || url.includes('/debug/attach') || url.endsWith('/debug/dbg%2F1')) {
      return jsonResponse({ id: 'dbg/1', status: 'running', port: 5005 });
    }
    if (url.includes('/breakpoints')) {
      return jsonResponse({ breakpoints: [{ path: 'src/App.java', line: 20, enabled: true, verified: true }] });
    }
    if (url.includes('/frames')) {
      return jsonResponse({ frames: [{ id: 1, name: 'main', path: 'src/App.java', line: 20 }] });
    }
    if (url.includes('/variables')) {
      return jsonResponse({ variables: [{ name: 'count', value: '3', type: 'int' }] });
    }
    if (url.includes('/evaluate')) {
      return jsonResponse({ result: '42', type: 'int' });
    }
    if (url.includes('/ai-snapshot')) {
      return jsonResponse({ debugId: 'dbg/1', summary: 'Paused at L20', prompt: 'Inspect count=3' });
    }
    return jsonResponse({ id: 'dbg/1', status: 'running' });
  };

  const sid = 's/1';
  const se = await ideApi.searchEverywhere(sid, 'App', 'all', 20);
  assert.equal(se.items.length, 2);
  assert.equal(se.items[0].path, 'src/App.java');
  assert.equal(se.items[1].kind, 'symbol');

  const outline = await ideApi.outline(sid, 'src/App.java');
  assert.equal(outline[0].children?.length, 1);

  const defs = await ideApi.definition(sid, { path: 'src/App.java', line: 10, column: 4, symbol: 'Service' });
  assert.equal(defs[0].path, 'src/Service.java');

  const refs = await ideApi.references(sid, { path: 'src/App.java', line: 10, symbol: 'Service' });
  assert.equal(refs.items[0].preview, 'new Service()');

  const diags = await ideApi.diagnostics(sid, 'src/App.java');
  assert.equal(diags[0].severity, 'warning');

  const stack = await ideApi.analyzeStacktrace(sid, 'NullPointerException');
  assert.equal(stack.frames[0].line, 20);

  const cfgs = await ideApi.listRunConfigs(sid);
  assert.equal(cfgs.configs[0].id, 'cfg/1');
  await ideApi.saveRunConfig(sid, { name: 'New', kind: 'node', command: 'npm test' });
  await ideApi.startRunConfig(sid, 'cfg/1', { mode: 'debug', debugPort: 5005 });
  await ideApi.restartRunConfig(sid, 'cfg/1');
  await ideApi.stopRunConfig(sid, 'cfg/1');
  await ideApi.deleteRunConfig(sid, 'cfg/1');

  const dbgList = await ideApi.listDebugSessions(sid);
  assert.equal(dbgList[0].pausedLine, 20);
  await ideApi.launchDebug(sid, { configId: 'cfg/1' });
  await ideApi.attachDebug(sid, { port: 5005 });
  await ideApi.getDebugState(sid, 'dbg/1');
  assert.equal(ideApi.debugEventsUrl(sid, 'dbg/1'), '/api/sessions/s%2F1/ide/debug/dbg%2F1/events');
  const bps = await ideApi.syncBreakpoints(sid, 'dbg/1', 'src/App.java', [{ path: 'src/App.java', line: 20, enabled: true }]);
  assert.equal(bps[0].verified, true);
  await ideApi.debugAction(sid, 'dbg/1', 'step-over');
  const frames = await ideApi.debugFrames(sid, 'dbg/1', 1);
  assert.equal(frames[0].name, 'main');
  const vars = await ideApi.debugVariables(sid, 'dbg/1', 1, 0);
  assert.equal(vars[0].name, 'count');
  const evalRes = await ideApi.debugEvaluate(sid, 'dbg/1', 1, '21*2');
  assert.equal(evalRes.result, '42');
  const snap = await ideApi.debugAiSnapshot(sid, 'dbg/1', 1);
  assert.equal(snap.prompt, 'Inspect count=3');

  assert.ok(recordedRequests.some((r) => r.url.includes('/api/sessions/s%2F1/ide/run-configs/cfg%2F1/start')));
  assert.ok(recordedRequests.some((r) => r.url.includes('/api/sessions/s%2F1/ide/debug/dbg%2F1/step-over')));
});

test('ide-store: reconstructOriginalFromPatch, openFile, optimistic save (409 + in-flight edit), and breakpoint persistence', async () => {
  const patch = [
    'diff --git a/src/App.java b/src/App.java',
    '--- a/src/App.java',
    '+++ b/src/App.java',
    '@@ -1,3 +1,3 @@',
    ' class App {',
    '-  int x = 1;',
    '+  int x = 2;',
    ' }'
  ].join('\n');
  assert.equal(
    reconstructOriginalFromPatch('class App {\n  int x = 2;\n}', patch),
    'class App {\n  int x = 1;\n}'
  );
  // Windows CRLF preservation
  assert.equal(
    reconstructOriginalFromPatch('class App {\r\n  int x = 2;\r\n}', patch),
    'class App {\r\n  int x = 1;\r\n}'
  );
  assert.equal(reconstructOriginalFromPatch('hello', '', 'A'), '');

  storageMap.clear();
  useIdeStore.getState().resetIdeState();

  let saveCount = 0;
  fetchHandler = async (url, method) => {
    if (url.includes('/diff/file?')) {
      return jsonResponse({ path: 'src/App.java', status: 'M', added: 1, removed: 1, diff: patch, truncated: false });
    }
    if (url.includes('/file?')) {
      return jsonResponse({ path: 'src/App.java', content: 'class App {\n  int x = 2;\n}', sha256: 'hash-v1', binary: false, truncated: false });
    }
    if (url.includes('/file/save') && method === 'POST') {
      saveCount += 1;
      if (saveCount === 1) return jsonResponse({ path: 'src/App.java', size: 28, sha256: 'hash-v2' });
      return jsonResponse({ message: 'conflict' }, 409);
    }
    return jsonResponse({});
  };

  await useIdeStore.getState().openFile('s1', '/repo/demo', 'src/App.java', { line: 2 });
  let tab = useIdeStore.getState().tabs[0];
  assert.equal(tab.path, 'src/App.java');
  assert.equal(tab.baseContent, 'class App {\n  int x = 1;\n}');
  assert.equal(tab.cursorLine, 2);

  // Edit & save
  useIdeStore.getState().updateTabDraft('src/App.java', 'class App {\n  int x = 3;\n}');
  assert.equal(useIdeStore.getState().tabs[0].dirty, true);
  const ok = await useIdeStore.getState().saveActiveTab('s1', '/repo/demo');
  assert.equal(ok, true);
  tab = useIdeStore.getState().tabs[0];
  assert.equal(tab.dirty, false);
  assert.equal(tab.sha256, 'hash-v2');

  // 409 conflict surfaces clear message and preserves dirty state
  useIdeStore.getState().updateTabDraft('src/App.java', 'class App {\n  int x = 4;\n}');
  const conflictOk = await useIdeStore.getState().saveActiveTab('s1', '/repo/demo');
  assert.equal(conflictOk, false);
  assert.match(useIdeStore.getState().tabs[0].error, /外部被修改/);

  // Breakpoints toggle, conditional update & workspace persistence
  useIdeStore.getState().toggleBreakpoint('src/App.java', 2);
  useIdeStore.getState().updateBreakpoint('src/App.java', 2, { condition: 'x > 1', logMessage: 'x={x}', enabled: true });
  assert.equal(useIdeStore.getState().breakpoints['src/App.java'][0].condition, 'x > 1');
  useIdeStore.getState().setWorkspace('/repo/other');
  assert.equal(useIdeStore.getState().breakpoints['src/App.java'], undefined);
  useIdeStore.getState().setWorkspace('/repo/demo');
  assert.equal(useIdeStore.getState().breakpoints['src/App.java'][0].logMessage, 'x={x}');
});

test('codemirror-theme: EditorState extensions, breakpoint & paused decorations, diagnostics mapping, and lazy language loader', async () => {
  const docText = 'public class Demo {\n  int count = 0;\n  void run() { count++; }\n}';
  const langComp = new Compartment();
  const roComp = new Compartment();

  let state = EditorState.create({
    doc: docText,
    extensions: createIdeEditableExtensions({
      keymapScheme: 'jetbrains',
      readOnly: false,
      languageCompartment: langComp,
      readOnlyCompartment: roComp,
      breakpointHandlers: { onToggle: () => {}, onEdit: () => {} },
      navHandlers: {
        onSave: () => {}, onDefinition: () => {}, onReferences: () => {},
        onToggleBp: () => {}, onOutline: () => {}, onRecent: () => {}
      },
      extra: []
    })
  });

  // Breakpoint decorations (including out-of-range line safely ignored)
  state = state.update({
    effects: setBreakpointsEffect.of([
      { path: 'Demo.java', line: 2, enabled: true, condition: 'count == 1' },
      { path: 'Demo.java', line: 3, enabled: false },
      { path: 'Demo.java', line: 999, enabled: true }
    ])
  }).state;
  assert.equal(state.field(breakpointsField).size, 2);

  // Paused execution line highlight (and clear)
  state = state.update({ effects: setPausedLineEffect.of(3) }).state;
  assert.equal(state.field(pausedLineField).size, 1);
  state = state.update({ effects: setPausedLineEffect.of(null) }).state;
  assert.equal(state.field(pausedLineField).size, 0);

  // Diagnostics mapping
  const mapped = toCodeMirrorDiagnostics(state.doc, [
    { path: 'Demo.java', line: 2, column: 7, endColumn: 12, severity: 'error', message: 'Type mismatch', source: 'javac' },
    { path: 'Demo.java', line: 99, severity: 'warning', message: 'Clamped line' }
  ]);
  assert.equal(mapped.length, 2);
  assert.equal(state.doc.sliceString(mapped[0].from, mapped[0].to), 'count');
  assert.ok(mapped[1].from <= state.doc.length && mapped[1].to <= state.doc.length);

  // Word extraction
  const word = extractWordAtPosition(state.doc, state.doc.line(2).from + 8);
  assert.equal(word.symbol, 'count');
  assert.equal(word.line, 2);

  // Lazy language loader & caching across supported languages
  assert.equal(detectLanguageId('pom.xml'), 'xml');
  assert.equal(detectLanguageId('src/App.tsx'), 'tsx');
  assert.equal(detectLanguageId('README.unknown'), null);
  const [javaExt1, javaExt2, tsxExt, pyExt, yamlExt, unknownExt] = await Promise.all([
    loadLanguageExtension('Demo.java'),
    loadLanguageExtension('Other.java'),
    loadLanguageExtension('App.tsx'),
    loadLanguageExtension('main.py'),
    loadLanguageExtension('ci.yml'),
    loadLanguageExtension('file.unknown')
  ]);
  assert.ok(javaExt1 && javaExt1 === javaExt2);
  assert.ok(tsxExt && pyExt && yamlExt);
  assert.equal(unknownExt, null);

  // Pilot theme creates valid extension
  assert.ok(createPilotEditorTheme());
  assert.ok(createBreakpointGutterExtension());
  assert.ok(createPausedLineExtension());
});

test('CodeMirrorEditor & IdeSearchEverywhere: pure helpers and Node SSR rendering across all states/modals', () => {
  // Query parser & prompt builder
  assert.deepEqual(parseSearchQueryTarget('App.java:42'), { term: 'App.java', line: 42, column: undefined });
  assert.deepEqual(parseSearchQueryTarget('src/App.tsx:12:8'), { term: 'src/App.tsx', line: 12, column: 8 });
  assert.deepEqual(parseSearchQueryTarget('C:\\proj\\Main.java:9'), { term: 'C:\\proj\\Main.java', line: 9, column: undefined });
  assert.deepEqual(parseSearchQueryTarget('AuthService'), { term: 'AuthService' });

  const flat = flattenOutlineSymbols([
    { name: 'App', kind: 'class', line: 1, children: [{ name: 'main', kind: 'method', line: 5 }] }
  ]);
  assert.deepEqual(flat.map((x) => [x.symbol.name, x.depth]), [['App', 0], ['main', 1]]);

  const explainPrompt = buildIdeSelectionPrompt('explain', { path: 'src/App.java', start: 1, end: 3, snippet: '1 | class App {}' });
  assert.match(explainPrompt, /架构师视角/);
  const revisePrompt = buildIdeSelectionPrompt('revise', { path: 'src/App.java', start: 2, end: 2, snippet: '2 | int x = 1;', instruction: '改为 final' });
  assert.match(revisePrompt, /执行修订/);
  assert.match(revisePrompt, /改为 final/);

  // SSR rendering across empty, active tab, diff modes, diagnostics, paused state, and all 4 modals
  const originalGetInitial = useIdeStore.getInitialState;
  useIdeStore.getInitialState = useIdeStore.getState;
  try {
    useIdeStore.getState().resetIdeState();
    const emptyHtml = renderToStaticMarkup(React.createElement(CodeMirrorEditor, { sessionId: 's1', workspace: '/repo' }));
    assert.match(emptyHtml, /尚未打开代码文件/);

    useIdeStore.setState({
      tabs: [{
        path: 'src/App.java', title: 'App.java', content: 'class App {}', savedContent: 'class App {}',
        baseContent: 'class App {}', sha256: 'abc', dirty: true, loading: false, saving: false,
        error: '', diffMode: 'split', cursorLine: 5, cursorCol: 3, revealNonce: 0
      }],
      activeTabPath: 'src/App.java',
      diagnosticsByFile: { 'src/App.java': [{ path: 'src/App.java', line: 2, severity: 'error', message: 'Syntax error' }] },
      pausedLocation: { path: 'src/App.java', line: 5, frameId: 1, threadId: 1 }
    });
    const editorHtml = renderToStaticMarkup(React.createElement(CodeMirrorEditor, { sessionId: 's1', workspace: '/repo' }));
    assert.match(editorHtml, /App\.java/);
    assert.match(editorHtml, /并排 Diff/);
    assert.match(editorHtml, /1 错误/);
    assert.match(editorHtml, /已暂停于 L5/);
    assert.match(editorHtml, /role="tablist"/);

    for (const mode of ['everywhere', 'recent', 'outline', 'references', 'definitions']) {
      useIdeStore.setState({
        searchModal: mode,
        recentFiles: ['src/App.java'],
        outlineByFile: { 'src/App.java': [{ name: 'App', kind: 'class', line: 1 }] },
        referencesResult: { symbol: 'App', items: [{ path: 'src/Main.java', line: 10, preview: 'new App()' }] },
        definitionsResult: { symbol: 'App', locations: [{ path: 'src/App.java', line: 1, preview: 'class App {}' }, { path: 'src/App2.java', line: 3 }] }
      });
      const modalHtml = renderToStaticMarkup(React.createElement(IdeSearchEverywhere, { sessionId: 's1', workspace: '/repo' }));
      assert.match(modalHtml, /role="dialog"/);
      assert.match(modalHtml, /role="listbox"/);
      assert.match(modalHtml, /role="option"/);
    }
    assert.deepEqual(parseQuickOpenQuery('@render'), { prefix: 'symbol', term: 'render' });
    assert.deepEqual(parseQuickOpenQuery(':42:8'), { prefix: 'goto', term: '42:8', line: 42, column: 8 });
    assert.deepEqual(parseQuickOpenQuery('>diff'), { prefix: 'action', term: 'diff' });
    assert.ok(fuzzyMatchFilePath('app', 'src/App.tsx') > fuzzyMatchFilePath('app', 'src/other/mapping.ts'));
    assert.equal(fuzzyMatchFilePath('zzz', 'src/App.tsx'), 0);
  } finally {
    useIdeStore.getInitialState = originalGetInitial;
    useIdeStore.getState().resetIdeState();
  }
});

test('ideApi: exact Java controller wire contracts (DebugSessionDetail, StackFrameInfo, StartRunResult, BreakpointResult merge, SearchItem)', async () => {
  const sentBodies = [];
  fetchHandler = async (url, _method, body) => {
    if (body) sentBodies.push({ url, body: JSON.parse(body) });
    if (url.includes('/search-everywhere')) {
      return jsonResponse({
        query: 'RunConfig', scope: 'all', totalMatches: 2, truncated: false,
        items: [
          { type: 'symbol', name: 'RunConfiguration', kind: 'record', path: 'pilot-server/RunConfiguration.java', line: 22, column: 1, containerName: 'com.pilot.server.ide.run', score: 980 },
          { type: 'file', name: 'RunConfiguration.java', kind: 'file', path: 'pilot-server/RunConfiguration.java', line: 1, column: 1, score: 900 }
        ]
      });
    }
    if (url.includes('/run-configs/auto%3Aapp/start')) {
      return jsonResponse({
        configId: 'auto:app', mode: 'debug',
        runs: [{ configId: 'auto:app', taskId: 'task-9', mode: 'debug', debugPort: 51234, debugKind: 'java_jdi', status: 'RUNNING', startedAt: '2026-12-11T00:00:00Z' }]
      });
    }
    if (url.includes('/run-configs/auto%3Aapp/stop')) {
      return jsonResponse({
        configId: 'auto:app',
        stoppedRuns: [{ configId: 'auto:app', taskId: 'task-9', mode: 'debug', status: 'STOPPED' }]
      });
    }
    if (url.endsWith('/debug/launch') || url.endsWith('/debug/attach')) {
      return jsonResponse({
        debugId: 'dbg-real', sessionId: 's1', runtime: 'node', mode: 'launch', state: 'paused',
        label: 'demo.mjs', currentThreadId: 'main',
        currentLocation: { frameId: 'f0', name: 'compute', className: 'demo.mjs', sourcePath: 'scripts/demo.mjs', line: 14, inProject: true }
      });
    }
    if (url.endsWith('/debug/dbg-real')) {
      return jsonResponse({
        summary: {
          debugId: 'dbg-real', sessionId: 's1', runtime: 'node', mode: 'launch', state: 'paused',
          label: 'demo.mjs', currentThreadId: 'main',
          currentLocation: { frameId: 'f0', name: 'compute', sourcePath: 'scripts/demo.mjs', line: 14, inProject: true }
        },
        threads: [{ id: 'main', name: 'main', status: 'paused', suspended: true, current: true }],
        frames: [{ frameId: 'f0', name: 'compute', className: 'demo.mjs', sourcePath: 'scripts/demo.mjs', line: 14, inProject: true }],
        breakpoints: {},
        recentOutput: [{ seq: 1, timestamp: 100, stream: 'stdout', text: 'hello debug\n' }]
      });
    }
    if (url.includes('/debug/dbg-real/breakpoints')) {
      return jsonResponse([{ id: 'bp-1', path: 'scripts/demo.mjs', line: 14, verified: true, message: '' }]);
    }
    if (url.includes('/debug/dbg-real/frames')) {
      return jsonResponse([{ frameId: 'f0', name: 'compute', className: 'demo.mjs', sourcePath: 'scripts/demo.mjs', line: 14, inProject: true }]);
    }
    if (url.includes('/debug/dbg-real/ai-snapshot')) {
      return jsonResponse({
        debugId: 'dbg-real', runtime: 'node', state: 'paused', reason: 'breakpoint', threadId: 'main',
        location: { frameId: 'f0', name: 'compute', sourcePath: 'scripts/demo.mjs', line: 14, inProject: true },
        callStack: [{ frameId: 'f0', name: 'compute', sourcePath: 'scripts/demo.mjs', line: 14, inProject: true }],
        locals: [{ name: 'total', value: '42', type: 'number', variablesReference: null, expandable: false }],
        prompt: '### Debug Breakpoint Snapshot\ntotal = 42'
      });
    }
    return jsonResponse({});
  };

  const se = await ideApi.searchEverywhere('s1', 'RunConfig');
  assert.equal(se.items[0].kind, 'symbol');
  assert.equal(se.items[0].symbolKind, 'record');
  assert.equal(se.items[0].detail, 'com.pilot.server.ide.run');
  assert.equal(se.items[1].kind, 'file');

  const launched = await ideApi.launchDebug('s1', {
    kind: 'node_inspector', script: 'scripts/demo.mjs', cwd: 'sub', stopOnEntry: true,
    breakpoints: [{ path: './scripts/demo.mjs', line: 14, enabled: true, condition: 'x > 1' }]
  });
  assert.equal(launched.id, 'dbg-real');
  assert.equal(launched.status, 'paused');
  assert.equal(launched.pausedPath, 'scripts/demo.mjs');
  assert.equal(launched.pausedLine, 14);
  assert.equal(launched.pausedFrameId, 'f0');
  assert.equal(launched.threadId, 'main');
  const launchWire = sentBodies.find((s) => s.url.endsWith('/debug/launch'))?.body;
  assert.equal(launchWire.runtime, 'node');
  assert.equal(launchWire.workdir, 'sub');
  assert.equal(launchWire.initialBreakpoints['scripts/demo.mjs'][0].condition, 'x > 1');

  await ideApi.attachDebug('s1', { kind: 'java_jdi', port: 5005, breakpoints: [{ path: 'App.java', line: 9, enabled: true }] });
  const attachWire = sentBodies.find((s) => s.url.endsWith('/debug/attach'))?.body;
  assert.equal(attachWire.runtime, 'java');
  assert.equal(attachWire.initialBreakpoints['App.java'][0].line, 9);

  const detail = await ideApi.getDebugDetail('s1', 'dbg-real');
  assert.equal(detail.session.id, 'dbg-real');
  assert.equal(detail.session.pausedPath, 'scripts/demo.mjs');
  assert.equal(detail.recentOutput[0].text, 'hello debug\n');

  const mergedBps = await ideApi.syncBreakpoints('s1', 'dbg-real', 'scripts/demo.mjs', [
    { path: 'scripts/demo.mjs', line: 14, enabled: true, condition: 'x > 1', logMessage: 'hit' }
  ]);
  assert.equal(mergedBps[0].verified, true);
  assert.equal(mergedBps[0].enabled, true);
  assert.equal(mergedBps[0].condition, 'x > 1');
  assert.equal(mergedBps[0].logMessage, 'hit');

  const frames = await ideApi.debugFrames('s1', 'dbg-real', 'main');
  assert.equal(frames[0].id, 'f0');
  assert.equal(frames[0].path, 'scripts/demo.mjs');
  assert.equal(frames[0].inProject, true);

  const snap = await ideApi.debugAiSnapshot('s1', 'dbg-real', 'f0');
  assert.equal(snap.path, 'scripts/demo.mjs');
  assert.equal(snap.line, 14);
  assert.equal(snap.frames?.[0].id, 'f0');
  assert.equal(snap.variables?.[0].name, 'total');
  assert.match(snap.prompt, /total = 42/);

  // Store startRunConfig & stopRunConfig unwrap StartRunResult / StopRunResult
  useIdeStore.getState().resetIdeState();
  useIdeStore.setState({ runConfigs: [{ id: 'auto:app', name: 'DemoApp', kind: 'spring_boot', command: 'mvn spring-boot:run' }] });
  const started = await useIdeStore.getState().startRunConfig('s1', 'auto:app', { mode: 'debug' });
  assert.equal(started.taskId, 'task-9');
  assert.equal(started.debugPort, 51234);
  assert.equal(useIdeStore.getState().activeRuns.length, 1);
  await useIdeStore.getState().stopRunConfig('s1', 'auto:app');
  assert.equal(useIdeStore.getState().activeRuns.length, 0);
});

test('Pure IDEA navigation, Find in Files API, FS CRUD, Tab persistence & context operations', async () => {
  const { IdeFindInFilesModal } = await import('../src/components/ide/IdeFindInFilesModal.js');
  const { IdeGoToLineModal } = await import('../src/components/ide/IdeGoToLineModal.js');

  fetchHandler = async (url) => {
    if (url.includes('/ide/find-in-files')) {
      return jsonResponse({
        query: 'Order', totalMatches: 1, fileCount: 1, truncated: false,
        items: [{ path: 'src/Order.java', line: 12, column: 5, matchLength: 5, lineText: '    Order o = null;', beforeLines: ['  void f() {'], afterLines: ['  }'] }]
      });
    }
    if (url.includes('/ide/fs/create')) return jsonResponse({ path: 'src/NewFile.java', directory: false, action: 'created' });
    if (url.includes('/ide/fs/rename')) return jsonResponse({ path: 'src/Renamed.java', directory: false, action: 'renamed' });
    if (url.includes('/ide/fs/delete')) return jsonResponse({ path: 'src/Renamed.java', directory: false, action: 'deleted' });
    if (url.includes('/file?')) {
      const target = new URL(url, 'http://127.0.0.1').searchParams.get('path') || 'src/A.java';
      return jsonResponse({ path: target, content: `// ${target}\nline2\nline3`, sha256: `sha-${target}` });
    }
    return jsonResponse({});
  };

  const fif = await ideApi.findInFiles('s1', 'Order', { caseSensitive: true, wholeWord: true, glob: '*.java' });
  assert.equal(fif.totalMatches, 1);
  assert.equal(fif.items[0].beforeLines[0], '  void f() {');
  assert.equal((await ideApi.createPath('s1', 'src/NewFile.java', false)).action, 'created');
  assert.equal((await ideApi.renamePath('s1', 'src/NewFile.java', 'src/Renamed.java')).action, 'renamed');
  assert.equal((await ideApi.deletePath('s1', 'src/Renamed.java')).action, 'deleted');

  storageMap.clear();
  useIdeStore.getState().resetIdeState();
  await useIdeStore.getState().openFile('s1', '/repo/idea', 'src/A.java', { line: 1 });
  await useIdeStore.getState().openFile('s1', '/repo/idea', 'src/B.java', { line: 2 });
  await useIdeStore.getState().openFile('s1', '/repo/idea', 'src/C.java', { line: 3 });

  // Cursor Back / Forward history
  await useIdeStore.getState().navigateBack('s1', '/repo/idea');
  assert.equal(useIdeStore.getState().activeTabPath, 'src/B.java');
  await useIdeStore.getState().navigateForward('s1', '/repo/idea');
  assert.equal(useIdeStore.getState().activeTabPath, 'src/C.java');

  // Rename & Delete tab synchronization
  useIdeStore.getState().renameOpenTab('src/B.java', 'src/B2.java');
  assert.ok(useIdeStore.getState().tabs.some((t) => t.path === 'src/B2.java'));
  useIdeStore.getState().closeTabsToRight('src/A.java');
  assert.deepEqual(useIdeStore.getState().tabs.map((t) => t.path), ['src/A.java']);

  // Tab persistence restore across reloads
  useIdeStore.setState({ tabs: [], activeTabPath: null });
  const restored = await useIdeStore.getState().restoreSavedTabs('s1', '/repo/idea');
  assert.equal(restored, true);
  assert.deepEqual(useIdeStore.getState().tabs.map((t) => t.path), ['src/A.java']);

  // SSR render of Find in Files & Go to Line modals
  const origInit = useIdeStore.getInitialState;
  useIdeStore.getInitialState = useIdeStore.getState;
  try {
    useIdeStore.setState({ searchModal: 'find-in-files' });
    const fifHtml = renderToStaticMarkup(React.createElement(IdeFindInFilesModal, { sessionId: 's1', workspace: '/repo/idea' }));
    assert.match(fifHtml, /id="ide-find-in-files-modal"/);
    assert.match(fifHtml, /id="ide-fif-group"/);
    assert.match(fifHtml, /id="ide-fif-pin"/);
    assert.match(fifHtml, /Find in Files/);

    useIdeStore.setState({ searchModal: 'goto-line' });
    const gotoHtml = renderToStaticMarkup(React.createElement(IdeGoToLineModal));
    assert.match(gotoHtml, /id="ide-goto-line-modal"/);
    assert.match(gotoHtml, /跳转到行:列/);

    const { IdeLspQuickFixPopover } = await import('../src/components/ide/IdeLspQuickFixPopover.js');
    const qfHtml = renderToStaticMarkup(React.createElement(IdeLspQuickFixPopover, {
      payload: {
        line: 12,
        column: 4,
        anchor: { top: 20, left: 30 },
        actions: [{ title: 'Import List', kind: 'quickfix', isPreferred: true, edits: [] }]
      },
      onApply: () => {},
      onAskPilot: () => {},
      onClose: () => {}
    }));
    assert.match(qfHtml, /Import List/);
    assert.match(qfHtml, /快速修复 · L12/);
    assert.match(qfHtml, /⌘\.|Ctrl\+\./);
    assert.match(qfHtml, /role="menuitem"/);

    const { ShortcutsModal } = await import('../src/components/modals/CommonDialogs.js');
    useIdeStore.setState({ keymap: 'vscode' });
    const scVscode = renderToStaticMarkup(React.createElement(ShortcutsModal));
    assert.match(scVscode, /通用 \/ VS Code 键位/);
    assert.match(scVscode, /id="shortcuts-keymap-vscode"/);
    assert.match(scVscode, /id="shortcuts-keymap-jetbrains"/);
    useIdeStore.setState({ keymap: 'jetbrains' });
    const scIdea = renderToStaticMarkup(React.createElement(ShortcutsModal));
    assert.match(scIdea, /JetBrains 键位/);
  } finally {
    useIdeStore.getInitialState = origInit;
    useIdeStore.getState().resetIdeState();
  }
});

test('ide-code-folding: auto-folds multi-language import groups and detects IDEA gutter runnable entries', async () => {
  const { EditorState, Text } = await import('@codemirror/state');
  const { unfoldEffect } = await import('@codemirror/language');
  const {
    createIdeCodeFoldingExtension,
    findImportFoldRange,
    buildDefaultImportFoldEffect,
    isImportBlockFolded,
    detectGutterRunnables
  } = await import('../src/components/ide/ide-code-folding.js');

  // Java grouped imports with blank lines (matches user screenshot layout)
  const javaDoc = Text.of([
    'package com.rst.crm.opportunity.controller;',
    '',
    'import com.rst.crm.common.api.ApiResponse;',
    'import com.rst.crm.opportunity.service.OpportunityService;',
    'import org.springframework.web.bind.annotation.RestController;',
    '',
    'import java.util.ArrayList;',
    'import java.util.List;',
    'import java.util.Map;',
    '',
    '@RestController',
    'public class OpportunityController {}'
  ]);
  const javaRange = findImportFoldRange(javaDoc);
  assert.ok(javaRange);
  assert.equal(javaRange.firstLine, 3);
  assert.equal(javaRange.lastLine, 9);
  assert.equal(javaRange.importCount, 6);
  assert.ok(buildDefaultImportFoldEffect(javaDoc), 'should fold imports by default on file open');
  assert.equal(buildDefaultImportFoldEffect(javaDoc, 5), null, 'should not fold when reveal target is inside imports');
  assert.ok(buildDefaultImportFoldEffect(javaDoc, 12), 'should still fold when reveal target is below imports');

  // Fold state detection across fold/unfold (used to preserve per-tab fold preference when switching tabs)
  let javaState = EditorState.create({ doc: javaDoc, extensions: [createIdeCodeFoldingExtension()] });
  assert.equal(isImportBlockFolded(javaState), false, 'fresh state starts unfolded before default effect');
  const eff = buildDefaultImportFoldEffect(javaState.doc);
  assert.ok(eff);
  javaState = javaState.update({ effects: eff }).state;
  assert.equal(isImportBlockFolded(javaState), true, 'import block should report folded after default fold effect');
  javaState = javaState.update({ effects: unfoldEffect.of({ from: javaRange.from, to: javaRange.to }) }).state;
  assert.equal(isImportBlockFolded(javaState), false, 'import block should report unfolded after user expands');
  const noImportState = EditorState.create({ doc: 'public class Plain {}', extensions: [createIdeCodeFoldingExtension()] });
  assert.equal(isImportBlockFolded(noImportState), null, 'files without import block return null');

  // TypeScript multiline import + block license header
  const tsDoc = Text.of([
    '/*',
    ' * Copyright',
    ' */',
    "import { useEffect, useState } from 'react';",
    'import {',
    '  alpha,',
    '  beta',
    "} from './helpers.js';",
    'export const x = 1;'
  ]);
  const tsRange = findImportFoldRange(tsDoc);
  assert.ok(tsRange);
  assert.equal(tsRange.firstLine, 4);
  assert.equal(tsRange.lastLine, 8);
  assert.equal(tsRange.importCount, 2);

  // Single-line import should NOT fold
  assert.equal(findImportFoldRange(Text.of(["import React from 'react';", 'export const A = 1;'])), null);

  // Go grouped import (...) & Python / Rust imports
  const goRange = findImportFoldRange(Text.of(['package main', '', 'import (', '  "fmt"', '  "os"', ')', 'func main() {}']));
  assert.ok(goRange && goRange.firstLine === 3 && goRange.lastLine === 6);
  const pyRange = findImportFoldRange(Text.of(['import os', 'from pathlib import Path', '', 'if __name__ == "__main__":', '  pass']));
  assert.ok(pyRange && pyRange.firstLine === 1 && pyRange.lastLine === 2 && pyRange.importCount === 2);

  // Gutter runnable markers: Spring Boot + main + @Test + comments ignored + package.json scripts + Kotlin/Py/Go/Rust
  const bootDoc = Text.of([
    'package com.rst.crm;',
    '/* public static void main(String[] args) {} */',
    '// public static void main(String[] args) {}',
    '@SpringBootApplication',
    'public class CrmApplication {',
    '    public static void main(String[] args) {}',
    '    @Test',
    '    void verifiesLaunch() {}',
    '}'
  ]);
  const javaEntries = detectGutterRunnables('backend/src/main/java/com/rst/crm/CrmApplication.java', bootDoc);
  assert.deepEqual(
    javaEntries.map((e) => ({ line: e.line, kind: e.kind, symbol: e.symbol })),
    [
      { line: 5, kind: 'spring_boot', symbol: 'CrmApplication' },
      { line: 6, kind: 'spring_boot', symbol: 'CrmApplication' },
      { line: 8, kind: 'java_test', symbol: 'CrmApplication#verifiesLaunch' }
    ]
  );

  const pkgEntries = detectGutterRunnables('frontend/package.json', Text.of([
    '{',
    '  "scripts": {',
    '    "dev": "vite",',
    '    "prebuild": "echo skip",',
    '    "build": "vite build"',
    '  }',
    '}'
  ]));
  assert.deepEqual(pkgEntries.map((e) => e.symbol), ['dev', 'build']);
  assert.equal(detectGutterRunnables('src/Main.kt', Text.of(['fun main() { println("hi") }'])).length, 1);
  assert.equal(detectGutterRunnables('app.py', Text.of(['if __name__ == "__main__":', '  run()'])).length, 1);
  assert.equal(detectGutterRunnables('main.go', Text.of(['func main() {}'])).length, 1);
  assert.equal(detectGutterRunnables('src/main.rs', Text.of(['fn main() {}'])).length, 1);
});

test('ide-file-types: classifies raster images, SVG, Markdown, tables, notebooks, JSON, Mermaid, fonts, SQLite, archives, and binary magic/hex', async () => {
  const {
    describeIdeFile,
    detectBinaryMagic,
    formatHexDumpLines,
    parseJsonForTree,
    ensureSvgXmlns,
    extractSvgMeta
  } = await import('../src/components/ide/ide-file-types.js');

  const png = describeIdeFile('docs/images/shot.png', { kind: 'image', binary: true, mimeType: 'image/png', size: 2048 });
  assert.equal(png.category, 'image');
  assert.equal(png.defaultViewMode, 'preview');
  assert.equal(png.editable, false);
  assert.equal(png.supportsDiff, false);

  const svg = describeIdeFile('assets/logo.svg', { kind: 'text' });
  assert.equal(svg.category, 'svg');
  assert.equal(svg.defaultViewMode, 'split');
  assert.equal(svg.editable, true);
  assert.equal(svg.supportsSplit, true);
  assert.equal(svg.supportsDiff, true);

  const md = describeIdeFile('docs/guide.md', { kind: 'text' });
  assert.equal(md.category, 'markdown');
  assert.equal(md.defaultViewMode, 'split');
  assert.equal(md.hasPreview, true);

  assert.equal(describeIdeFile('data/metrics.csv', { kind: 'text' }).category, 'tabular');
  assert.equal(describeIdeFile('data/metrics.csv', { kind: 'text' }).defaultViewMode, 'preview');
  assert.equal(describeIdeFile('ml/train.ipynb', { kind: 'text' }).defaultViewMode, 'preview');
  assert.equal(describeIdeFile('tsconfig.jsonc', { kind: 'text' }).category, 'json');
  assert.equal(describeIdeFile('arch/flow.mmd', { kind: 'text' }).category, 'mermaid');
  assert.equal(describeIdeFile('arch/flow.mmd', { kind: 'text' }).defaultViewMode, 'split');
  assert.equal(describeIdeFile('web/index.html', { kind: 'text' }).category, 'html');
  assert.equal(describeIdeFile('docs/spec.pdf', { kind: 'pdf', binary: true }).category, 'pdf');
  assert.equal(describeIdeFile('media/theme.opus', { kind: 'audio', binary: true }).category, 'audio');
  assert.equal(describeIdeFile('media/clip.mkv', { kind: 'video', binary: true }).category, 'video');
  assert.equal(describeIdeFile('fonts/Inter.woff2', { kind: 'font', binary: true, mimeType: 'font/woff2' }).category, 'font');
  assert.equal(describeIdeFile('db/app.sqlite3', { kind: 'sqlite', binary: true }).category, 'sqlite');
  assert.equal(describeIdeFile('db/fake.db', { kind: 'binary', binary: true }).category, 'binary');
  assert.equal(describeIdeFile('dist/ext.vsix', { kind: 'archive', binary: true }).category, 'archive');
  assert.equal(describeIdeFile('docs/old.xls', { kind: 'xlsx', binary: true }).category, 'office');
  assert.equal(describeIdeFile('Dockerfile.prod', { kind: 'text' }).typeLabel, 'Dockerfile');
  assert.equal(describeIdeFile('huge.log', { kind: 'text', truncated: true }).editable, false);

  assert.ok(detectBinaryMagic(new Uint8Array([0x89, 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a])).format.includes('PNG'));
  assert.ok(detectBinaryMagic(new TextEncoder().encode('SQLite format 3\0')).format.includes('SQLite'));
  assert.ok(detectBinaryMagic(new TextEncoder().encode('wOF2abcd')).format.includes('WOFF2'));
  assert.ok(detectBinaryMagic(new Uint8Array([0x25, 0x50, 0x44, 0x46, 0x2d])).format.includes('PDF'));

  const hexLines = formatHexDumpLines(new TextEncoder().encode('Hello\nWorld!12345'));
  assert.equal(hexLines.length, 2);
  assert.equal(hexLines[0].offset, '00000000');
  assert.equal(hexLines[0].ascii, 'Hello.World!1234');
  assert.equal(hexLines[1].offset, '00000010');

  const jsonc = parseJsonForTree('// line comment\n{"a": 1, "b": [2,],}', 'config.jsonc');
  assert.deepEqual(jsonc, { ok: true, value: { a: 1, b: [2] } });
  const jsonl = parseJsonForTree('{"n":1}\n{"n":2}', 'events.jsonl');
  assert.deepEqual(jsonl, { ok: true, value: [{ n: 1 }, { n: 2 }] });

  const normalizedSvg = ensureSvgXmlns('<svg width="24" height="24"><circle cx="12" cy="12" r="8"/></svg>');
  assert.ok(normalizedSvg.includes('xmlns="http://www.w3.org/2000/svg"'));
  assert.deepEqual(
    extractSvgMeta('<svg viewBox="0 0 32 32" width="32" height="32"></svg>'),
    { width: '32', height: '32', viewBox: '0 0 32 32' }
  );
});

test('codemirror-theme & ide-stream-languages: detects and loads extended IDE languages', async () => {
  const { detectLanguageId, loadLanguageExtension } = await import('../src/components/ide/codemirror-theme.js');

  const expected = [
    ['scripts/build.sh', 'shell'],
    ['Dockerfile.prod', 'dockerfile'],
    ['Cargo.toml', 'toml'],
    ['.env.local', 'toml'],
    ['changes.diff', 'diff'],
    ['logs/app.log', 'log'],
    ['src/Main.kt', 'kotlin'],
    ['src/Program.cs', 'csharp'],
    ['ios/App.swift', 'swift'],
    ['lib/main.dart', 'dart'],
    ['app.rb', 'ruby'],
    ['index.php', 'php'],
    ['api/service.proto', 'protobuf'],
    ['api/schema.graphql', 'graphql'],
    ['prisma/schema.prisma', 'prisma'],
    ['infra/main.tf', 'hcl'],
    ['nvim/init.lua', 'lua'],
    ['diagrams/flow.mmd', 'mermaid']
  ];
  for (const [filePath, lang] of expected) {
    assert.equal(detectLanguageId(filePath), lang, `expected ${filePath} -> ${lang}`);
  }

  for (const samplePath of ['scripts/run.sh', 'Dockerfile.prod', 'Cargo.toml', 'src/Main.kt', 'diagrams/flow.mmd']) {
    const ext = await loadLanguageExtension(samplePath);
    assert.ok(ext, `expected extension loaded for ${samplePath}`);
  }
});

test('IdeIcons & ide-store & CodeMirrorEditor SSR: distinguishes SVG/media icons and renders non-text viewers cleanly', async () => {
  const React = await import('react');
  const { renderToStaticMarkup } = await import('react-dom/server');
  const { IdeFileIcon } = await import('../src/components/ide/IdeIcons.js');
  const { CodeMirrorEditor } = await import('../src/components/ide/CodeMirrorEditor.js');
  const { useIdeStore } = await import('../src/lib/ide/ide-store.js');
  const { describeIdeFile } = await import('../src/components/ide/ide-file-types.js');
  const { api } = await import('../src/api.js');

  const renderIcon = (name) => renderToStaticMarkup(React.createElement(IdeFileIcon, { name }));
  assert.notEqual(renderIcon('logo.svg'), renderIcon('photo.png'));
  assert.notEqual(renderIcon('song.mp3'), renderIcon('movie.mp4'));
  assert.notEqual(renderIcon('font.woff2'), renderIcon('data.sqlite'));
  assert.notEqual(renderIcon('archive.zip'), renderIcon('package-lock.json'));

  const prevApiFile = api.file;
  const prevApiDiff = api.fileDiff;
  const prevState = useIdeStore.getState();

  try {
    api.file = async (_sid, path) => {
      if (path.endsWith('.png')) {
        return { path, content: '', sha256: 's-png', kind: 'image', binary: true, mimeType: 'image/png', size: 2048 };
      }
      if (path.endsWith('.md')) {
        return { path, content: '# Pilot IDE\n\nLive preview', sha256: 's-md', kind: 'text', mimeType: 'text/markdown', size: 24 };
      }
      if (path.endsWith('.bin')) {
        return { path, content: '', sha256: 's-bin', kind: 'binary', binary: true, mimeType: 'application/octet-stream', size: 512 };
      }
      return { path, content: 'public class Demo {}', sha256: 's-java', kind: 'text', size: 20 };
    };
    api.fileDiff = async () => ({ status: 'unchanged', diff: '' });

    useIdeStore.setState({ tabs: [], activeTabPath: null });
    await useIdeStore.getState().openFile('s-test', 'default', 'docs/images/shot.png');
    const pngTab = useIdeStore.getState().tabs.find((t) => t.path === 'docs/images/shot.png');
    assert.ok(pngTab);
    assert.equal(pngTab.fileKind, 'image');
    assert.equal(pngTab.viewMode, 'preview');
    assert.equal(pngTab.readOnly, true);

    const pngHtml = renderToStaticMarkup(React.createElement(CodeMirrorEditor, { sessionId: 's-test', workspace: 'default' }));
    const pngLabel = describeIdeFile('docs/images/shot.png', { kind: 'image', binary: true, mimeType: 'image/png' }).typeLabel;
    assert.ok(pngHtml.includes(pngLabel));
    assert.ok(pngHtml.includes('upv-image'));
    assert.ok(pngHtml.includes('只读预览'));
    assert.equal(pngHtml.includes('Ln 1, Col 1'), false);
    assert.equal(pngHtml.includes('保存'), false);

    await useIdeStore.getState().openFile('s-test', 'default', 'docs/guide.md');
    const mdHtml = renderToStaticMarkup(React.createElement(CodeMirrorEditor, { sessionId: 's-test', workspace: 'default' }));
    assert.ok(mdHtml.includes('源码'));
    assert.ok(mdHtml.includes('分屏'));
    assert.ok(mdHtml.includes('预览'));
    assert.ok(mdHtml.includes('ide-md-preview'));

    useIdeStore.getState().setTabViewMode('docs/guide.md', 'preview');
    assert.equal(useIdeStore.getState().tabs.find((t) => t.path === 'docs/guide.md')?.viewMode, 'preview');

    await useIdeStore.getState().openFile('s-test', 'default', 'build/app.bin');
    const binHtml = renderToStaticMarkup(React.createElement(CodeMirrorEditor, { sessionId: 's-test', workspace: 'default' }));
    assert.ok(binHtml.includes('ide-hex') || binHtml.includes('十六进制') || binHtml.includes('二进制'));
    assert.equal(binHtml.includes('断点'), false);

    await useIdeStore.getState().openFile('s-test', 'default', 'src/Demo.java');
    const javaHtml = renderToStaticMarkup(React.createElement(CodeMirrorEditor, { sessionId: 's-test', workspace: 'default' }));
    assert.ok(javaHtml.includes('Ln 1, Col 1'));
    assert.ok(javaHtml.includes('断点'));
    assert.ok(javaHtml.includes('保存'));
  } finally {
    api.file = prevApiFile;
    api.fileDiff = prevApiDiff;
    useIdeStore.setState({
      tabs: prevState.tabs,
      activeTabPath: prevState.activeTabPath,
      recentFiles: prevState.recentFiles,
      navHistory: prevState.navHistory,
      navIndex: prevState.navIndex
    });
  }
});
