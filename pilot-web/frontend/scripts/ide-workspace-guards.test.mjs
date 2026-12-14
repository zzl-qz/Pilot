import test from 'node:test';
import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import { dirname, resolve } from 'node:path';
import { fileURLToPath } from 'node:url';

const ROOT = resolve(dirname(fileURLToPath(import.meta.url)), '..');

// 先装浏览器全局与可控 fetch，再导入 api / ide-store
const storageMap = new Map();
const mockStorage = {
  get length() { return storageMap.size; },
  key: (i) => [...storageMap.keys()][i] ?? null,
  getItem: (k) => (storageMap.has(k) ? storageMap.get(k) : null),
  setItem: (k, v) => { storageMap.set(k, String(v)); },
  removeItem: (k) => { storageMap.delete(k); },
  clear: () => { storageMap.clear(); }
};

function jsonResponse(data, status = 200) {
  return new Response(JSON.stringify(data), { status, headers: { 'Content-Type': 'application/json' } });
}

let fetchHandler = async () => jsonResponse({});
async function mockFetch(input, init = {}) {
  const url = typeof input === 'string' ? input : input instanceof URL ? input.toString() : input.url;
  return fetchHandler(url, (init.method || 'GET').toUpperCase(), init.body);
}

function deferred() {
  let resolveFn;
  const promise = new Promise((res) => { resolveFn = res; });
  return { promise, resolve: resolveFn };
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

const { claimIdeRevealMarker } = await import('../src/components/ide/codemirror-theme.js');
const { matchIdeGlobalShortcut } = await import('../src/lib/ide/ide-keymap.js');
const { useIdeStore } = await import('../src/lib/ide/ide-store.js');
const { cleanWsKey, writeSavedTabs } = await import('../src/lib/ide/ide-persistence.js');

const state = () => useIdeStore.getState();

function resetStore() {
  storageMap.clear();
  useIdeStore.getState().resetIdeState();
}

function fileResponse(path, content, sha256 = 'hash-v1') {
  return jsonResponse({ path, content, sha256, binary: false, truncated: false });
}

test('缺陷1：跳转 nonce 只消费一次，光标/输入不会再触发强制居中', () => {
  assert.equal(claimIdeRevealMarker(null, '', 3), null, '空 path 不消费');
  assert.equal(claimIdeRevealMarker(null, 'src/App.tsx', 0), null, 'nonce=0 表示没有跳转请求');
  assert.equal(claimIdeRevealMarker(null, 'src/App.tsx', Number.NaN), null);

  const first = claimIdeRevealMarker(null, 'src/App.tsx', 3);
  assert.deepEqual(first, { path: 'src/App.tsx', nonce: 3 });

  // 用户打字 / 移动光标 / 拖拽选区只改 cursorLine，nonce 不变 → 不再重复定位
  assert.equal(claimIdeRevealMarker(first, 'src/App.tsx', 3), null);
  assert.equal(claimIdeRevealMarker(first, 'src/App.tsx', 3), null);

  // 新的搜索/诊断跳转会递增 nonce，必须再次消费
  assert.deepEqual(claimIdeRevealMarker(first, 'src/App.tsx', 4), { path: 'src/App.tsx', nonce: 4 });
  // 切到另一个 tab 的首次定位同样生效
  assert.deepEqual(claimIdeRevealMarker(first, 'src/Other.tsx', 3), { path: 'src/Other.tsx', nonce: 3 });
});

test('缺陷1：reveal 副作用不再依赖 cursorLine / cursorCol', () => {
  const source = readFileSync(resolve(ROOT, 'src/components/ide/CodeMirrorEditor.tsx'), 'utf8');
  assert.match(source, /claimIdeRevealMarker\(consumedRevealRef\.current/);
  assert.match(
    source,
    /\[activeTab\?\.path, activeTab\?\.revealNonce, activeTab\?\.loading, shouldMountCodeMirror\]/,
    'reveal effect 依赖必须是 path/nonce/loading/挂载态'
  );
  const revealEffect = source.slice(source.indexOf('claimIdeRevealMarker(consumedRevealRef.current'));
  assert.doesNotMatch(
    revealEffect.slice(0, revealEffect.indexOf('}, [') + 60),
    /activeTab\?\.cursor(Line|Col)/,
    'reveal effect 不能因光标移动重复触发'
  );
});

test('缺陷3：全局 IDE 快捷键跟随 ide.keymap（JetBrains / VS Code × macOS / Windows / Linux）', () => {
  // VS Code 键位（此前被硬编码成 jetbrains 而失效）
  assert.equal(
    matchIdeGlobalShortcut({ key: 'p', ctrlKey: true }, { keymap: 'vscode', platform: 'Win32' }),
    'search-everywhere'
  );
  assert.equal(
    matchIdeGlobalShortcut({ key: 'p', ctrlKey: true }, { keymap: 'vscode', platform: 'Linux x86_64' }),
    'search-everywhere'
  );
  assert.equal(
    matchIdeGlobalShortcut({ key: 'f', ctrlKey: true, shiftKey: true }, { keymap: 'vscode', platform: 'Win32' }),
    'find-in-files'
  );
  assert.equal(
    matchIdeGlobalShortcut({ key: 'F5' }, { keymap: 'vscode', platform: 'Win32', activeDebugId: 'dbg/1' }),
    'debug-resume'
  );
  assert.equal(
    matchIdeGlobalShortcut({ key: 'F5' }, { keymap: 'vscode', platform: 'MacIntel', activeDebugId: 'dbg/1' }),
    'debug-resume'
  );
  // 没有活跃调试会话时调试动作不生效
  assert.equal(matchIdeGlobalShortcut({ key: 'F5' }, { keymap: 'vscode', platform: 'Win32' }), null);

  // 切回 JetBrains 键位后同一按键映射不同
  assert.equal(
    matchIdeGlobalShortcut({ key: 'e', ctrlKey: true }, { keymap: 'jetbrains', platform: 'Win32' }),
    'recent-files'
  );
  assert.equal(
    matchIdeGlobalShortcut({ key: 'e', metaKey: true }, { keymap: 'jetbrains', platform: 'MacIntel' }),
    'recent-files'
  );
  assert.equal(matchIdeGlobalShortcut({ key: 'p', ctrlKey: true }, { keymap: 'jetbrains', platform: 'Win32' }), null);

  // 只在编辑器焦点内成立的动作与弹窗态一律跳过全局处理
  assert.equal(
    matchIdeGlobalShortcut({ key: 'F12' }, { keymap: 'vscode', platform: 'Win32' }),
    null,
    'go-to-definition 应留给编辑器'
  );
  assert.equal(
    matchIdeGlobalShortcut({ key: 'F9' }, { keymap: 'vscode', platform: 'Win32' }),
    null,
    'toggle-breakpoint 应留给编辑器'
  );
  assert.equal(
    matchIdeGlobalShortcut({ key: 'e', metaKey: true }, { keymap: 'jetbrains', platform: 'MacIntel', searchModal: 'everywhere' }),
    null
  );
  assert.equal(
    matchIdeGlobalShortcut({ key: 'e', metaKey: true }, { keymap: 'jetbrains', platform: 'MacIntel', modalBlocking: true }),
    null
  );
});

test('缺陷2：切换工作区清空旧仓库标签/诊断/引用，且不覆盖各工作区持久化标签', async () => {
  resetStore();
  fetchHandler = async (url) => (url.includes('/file?') ? fileResponse('src/App.tsx', 'const a = 1;') : jsonResponse({}));

  await state().openFile('s1', '/repo/a', 'src/App.tsx', { line: 5 });
  assert.equal(state().tabs.length, 1);
  assert.equal(state().tabs[0].path, 'src/App.tsx');
  const persisted = new Map(storageMap);

  useIdeStore.setState({
    diagnostics: [{ path: 'src/App.tsx', line: 1, severity: 'error', message: 'boom' }],
    diagnosticsByFile: { 'src/App.tsx': [{ path: 'src/App.tsx', line: 1, severity: 'error', message: 'boom' }] },
    diagnosticsLoading: true,
    outlineByFile: { 'src/App.tsx': [] },
    referencesResult: { symbol: 'a', references: [] },
    searchModal: 'everywhere'
  });

  state().setWorkspace('/repo/b');
  const next = state();
  assert.deepEqual(next.tabs, [], '旧工作区标签必须清空，避免 Cmd+S 串写');
  assert.equal(next.activeTabPath, null);
  assert.deepEqual(next.diagnostics, []);
  assert.deepEqual(next.diagnosticsByFile, {});
  assert.equal(next.diagnosticsLoading, false);
  assert.equal(next.diagnosticsError, '');
  assert.deepEqual(next.outlineByFile, {});
  assert.equal(next.referencesResult, null);
  assert.equal(next.searchModal, null);

  // 旧工作区的持久化标签不被空列表覆盖，切回时仍可恢复
  for (const [key, value] of persisted) {
    assert.equal(storageMap.get(key), value, `持久化键 ${key} 不应被切换工作区覆盖`);
  }
});

test('缺陷2：切工作区后旧工作区在途 openFile 回包不会写进新工作区', async () => {
  resetStore();
  const gate = deferred();
  fetchHandler = async (url) => (url.includes('/file?') ? gate.promise : jsonResponse({}));

  const pending = state().openFile('s1', '/repo/a', 'src/App.tsx');
  state().setWorkspace('/repo/b');
  gate.resolve(fileResponse('src/App.tsx', 'const a = 1;'));
  await pending;

  assert.deepEqual(state().tabs, [], '旧请求回包不能落到新工作区的标签列表');
  assert.equal(state().activeTabPath, null);
});

test('缺陷2：saveActiveTab 拒绝跨工作区写入并丢弃切换后回包', async () => {
  resetStore();
  let saveCalls = 0;
  fetchHandler = async (url) => {
    if (url.includes('/file/save')) {
      saveCalls += 1;
      return jsonResponse({ path: 'README.md', size: 5, sha256: 'hash-v2' });
    }
    if (url.includes('/file?')) return fileResponse('README.md', 'hello');
    return jsonResponse({});
  };

  await state().openFile('s1', '/repo/a', 'README.md');
  state().updateTabDraft('README.md', 'hello local edit');

  // 调用方仍持旧仓库参数：必须拒绝，不能把旧内容写进新仓库同名路径
  assert.equal(await state().saveActiveTab('s1', '/repo/b'), false);
  assert.equal(saveCalls, 0, '跨工作区保存不得发出写盘请求');

  state().setWorkspace('/repo/b');
  assert.equal(await state().saveActiveTab('s1', '/repo/a'), false);
  assert.equal(saveCalls, 0);
});

test('缺陷2：保存在途时切换工作区，回包不修改新工作区状态', async () => {
  resetStore();
  const gate = deferred();
  fetchHandler = async (url) => {
    if (url.includes('/file/save')) return gate.promise;
    if (url.includes('/file?')) return fileResponse('README.md', 'hello');
    return jsonResponse({});
  };

  await state().openFile('s1', '/repo/a', 'README.md');
  state().updateTabDraft('README.md', 'hello local edit');
  const pending = state().saveActiveTab('s1', '/repo/a');
  state().setWorkspace('/repo/b');
  gate.resolve(jsonResponse({ path: 'README.md', size: 5, sha256: 'hash-v2' }));

  assert.equal(await pending, false, '切换工作区后旧保存回包不得生效');
  assert.deepEqual(state().tabs, []);
});

test('缺陷2：恢复标签途中切换工作区会中止，不会把 IDE 拽回旧仓库', async () => {
  resetStore();
  writeSavedTabs(cleanWsKey('/repo/a'), ['src/one.ts', 'src/two.ts'], 'src/one.ts');
  const gate = deferred();
  let fileCalls = 0;
  fetchHandler = async (url) => {
    if (url.includes('/file?')) {
      fileCalls += 1;
      return fileCalls === 1 ? gate.promise : fileResponse('src/two.ts', 'second');
    }
    return jsonResponse({});
  };

  state().setWorkspace('/repo/a');
  const pending = state().restoreSavedTabs('s1', '/repo/a');
  // 首个恢复请求在途时用户切到另一个仓库
  state().setWorkspace('/repo/b');
  gate.resolve(fileResponse('src/one.ts', 'first'));

  assert.equal(await pending, false, '切工作区后恢复流程必须中止');
  assert.equal(fileCalls, 1, '不得继续用旧工作区恢复后续标签');
  assert.equal(state().workspaceKey, cleanWsKey('/repo/b'));
  assert.deepEqual(state().tabs, []);
});

test('缺陷3：退出 IDE 时把主进程调试态归零，避免 F5 永久失效', () => {
  const source = readFileSync(resolve(ROOT, 'src/components/ide/IdeWorkspace.tsx'), 'utf8');
  assert.match(
    source,
    /return \(\) => \{[\s\S]{0,240}setIdeDebugActive\?\.\(false\)/,
    'IdeWorkspace 卸载清理必须上报 false'
  );
});
