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
const { ideApi } = await import('../src/lib/ide/ide-api.js');
const { normalizeDiagnostic } = await import('../src/lib/ide/ide-api-normalizers.js');
const { useIdeStore } = await import('../src/lib/ide/ide-store.js');
const { cleanWsKey, writeSavedTabs } = await import('../src/lib/ide/ide-persistence.js');
const { resolveWorkbenchIdeShortcut } = await import('../src/components/shell/useWorkbenchShell.js');
const { groupMatchesByFile } = await import('../src/components/ide/IdeFindInFilesModal.js');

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

  // 切回 JetBrains 键位后：Mod+E 仍为 recent-files，而 Mod+P / Mod+Shift+O / Mod+Shift+T 全方案通用可用
  assert.equal(
    matchIdeGlobalShortcut({ key: 'e', ctrlKey: true }, { keymap: 'jetbrains', platform: 'Win32' }),
    'recent-files'
  );
  assert.equal(
    matchIdeGlobalShortcut({ key: 'e', metaKey: true }, { keymap: 'jetbrains', platform: 'MacIntel' }),
    'recent-files'
  );
  assert.equal(
    matchIdeGlobalShortcut({ key: 'p', ctrlKey: true }, { keymap: 'jetbrains', platform: 'Win32' }),
    'search-everywhere'
  );
  assert.equal(
    matchIdeGlobalShortcut({ key: 't', metaKey: true, shiftKey: true }, { keymap: 'jetbrains', platform: 'MacIntel' }),
    'reopen-closed-tab'
  );
  assert.equal(
    matchIdeGlobalShortcut({ key: '.', metaKey: true }, { keymap: 'vscode', platform: 'MacIntel' }),
    null,
    'quick-fix 应留给编辑器'
  );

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

test('切片B：Store 共享契约（脏标签关闭拦截与恢复、force 覆盖保存、多定义弹窗、外部变更与 Pilot 审阅路径）', async () => {
  resetStore();
  const seenSaveBodies = [];
  let defResponse = { locations: [{ path: 'src/ImplA.ts', line: 10, preview: 'export class ImplA' }, { path: 'src/ImplB.ts', line: 22, preview: 'export class ImplB' }] };
  fetchHandler = async (url, method, body) => {
    if (url.includes('/file/save') && method === 'POST') {
      const parsed = JSON.parse(body || '{}');
      seenSaveBodies.push(parsed);
      if (parsed.expectedHash) return jsonResponse({ message: 'conflict' }, 409);
      return jsonResponse({ path: parsed.path, size: parsed.content.length, sha256: 'hash-force-v3' });
    }
    if (url.includes('/file?')) return fileResponse('src/App.ts', 'const v = 1;', 'hash-v1');
    if (url.includes('/ide/definition')) return jsonResponse(defResponse);
    return jsonResponse({});
  };

  await state().openFile('s1', '/repo/b', 'src/App.ts');
  state().updateTabDraft('src/App.ts', 'const v = 2;');

  // 1. 脏标签未 force 关闭必须被拦截并返回 false
  assert.equal(state().closeTab('src/App.ts'), false);
  assert.equal(state().tabs.length, 1);

  // 2. 409 冲突标记 conflict & externalChanged；force 保存不传 expectedHash 并清除冲突态
  assert.equal(await state().saveActiveTab('s1', '/repo/b', 'src/App.ts'), false);
  assert.equal(state().tabs[0].conflict, true);
  assert.equal(state().tabs[0].externalChanged, true);
  assert.equal(seenSaveBodies[0].expectedHash, 'hash-v1');

  assert.equal(await state().saveActiveTab('s1', '/repo/b', 'src/App.ts', { force: true }), true);
  assert.equal(seenSaveBodies[1].expectedHash, undefined);
  assert.equal(state().tabs[0].dirty, false);
  assert.equal(state().tabs[0].conflict, false);
  assert.equal(state().tabs[0].externalChanged, false);

  // 3. markTabExternalChange / pilotReviewPaths / leftSidebarCollapsed
  state().markTabExternalChange('src/App.ts', true);
  assert.equal(state().tabs[0].externalChanged, true);
  state().markTabExternalChange('src/App.ts', false);
  assert.equal(state().tabs[0].externalChanged, false);

  state().markPilotReviewPaths(['./src\\App.ts', 'src/App.ts', 'src/Other.ts']);
  assert.deepEqual(state().pilotReviewPaths, ['src/App.ts', 'src/Other.ts']);
  state().clearPilotReviewPath('src/App.ts');
  assert.deepEqual(state().pilotReviewPaths, ['src/Other.ts']);

  state().setLeftSidebarCollapsed(true);
  assert.equal(state().leftSidebarCollapsed, true);
  state().setLeftSidebarCollapsed(false);
  assert.equal(state().leftSidebarCollapsed, false);

  // 4. 多定义（>1 处）打开 definitions 候选模态，而非静默丢弃 locations[1..N]
  const multiDefs = await state().resolveDefinition('s1', '/repo/b', { path: 'src/App.ts', line: 1, symbol: 'Impl' });
  assert.equal(multiDefs.length, 2);
  assert.equal(state().searchModal, 'definitions');
  assert.equal(state().definitionsResult?.symbol, 'Impl');
  assert.equal(state().definitionsResult?.locations.length, 2);

  // 5. 强制关闭脏标签并由 reopenLastClosedTab 恢复
  state().updateTabDraft('src/App.ts', 'const v = 3;');
  assert.equal(state().closeTab('src/App.ts', { force: true }), true);
  assert.equal(state().tabs.length, 0);
  assert.deepEqual(state().recentlyClosedTabs, ['src/App.ts']);
  await state().reopenLastClosedTab('s1', '/repo/b');
  assert.equal(state().tabs.length, 1);
  assert.equal(state().tabs[0].path, 'src/App.ts');
});

test('切片B：诊断 endLine/endColumn 解析 & definition/references 草稿 POST 与 405 回落 GET', async () => {
  const flatDiag = normalizeDiagnostic({ path: 'src\\A.ts', line: 4, column: 3, endLine: 4, endColumn: 9, severity: 'error', message: 'bad' });
  assert.equal(flatDiag?.endLine, 4);
  assert.equal(flatDiag?.endColumn, 9);

  const lspRangeDiag = normalizeDiagnostic({
    path: 'src/B.ts',
    range: { start: { line: 2, character: 4 }, end: { line: 2, character: 10 } },
    severity: 'warning',
    message: 'unused'
  });
  assert.equal(lspRangeDiag?.line, 3);
  assert.equal(lspRangeDiag?.column, 5);
  assert.equal(lspRangeDiag?.endLine, 3);
  assert.equal(lspRangeDiag?.endColumn, 11);

  const calls = [];
  fetchHandler = async (url, method, body) => {
    calls.push({ url, method, body });
    if (url.includes('/ide/definition') && method === 'POST') return jsonResponse({ message: 'Method Not Allowed' }, 405);
    if (url.includes('/ide/definition') && method === 'GET') return jsonResponse({ locations: [{ path: 'src/Target.ts', line: 7 }] });
    if (url.includes('/ide/references') && method === 'POST') {
      return jsonResponse({ symbol: 'foo', references: [{ path: 'src/Use.ts', line: 12, preview: 'foo()' }] });
    }
    return jsonResponse({});
  };

  // POST 返回 405 时自动优雅回落旧 GET
  const defs = await ideApi.definition('s1', { path: 'src/A.ts', line: 2, column: 5, symbol: 'Target', content: 'draft text' });
  assert.equal(defs[0].path, 'src/Target.ts');
  assert.equal(calls.filter((c) => c.url.includes('/ide/definition')).map((c) => c.method).join(','), 'POST,GET');

  // 新后端支持 POST 时直接携带草稿 content
  const refs = await ideApi.references('s1', { path: 'src/A.ts', line: 2, symbol: 'foo', content: 'const foo = 1;' });
  assert.equal(refs.items[0].path, 'src/Use.ts');
  const refPost = calls.find((c) => c.url.includes('/ide/references') && c.method === 'POST');
  assert.equal(JSON.parse(refPost.body).content, 'const foo = 1;');
});

test('切片B：IDE 与宿主壳层快捷键无冲突仲裁（Ctrl+` / Mod+J / Mod+B / Mod+/ / Mod+Shift+/）与分组辅助', () => {
  // Ctrl+` 在 IDE 模式切换 IDE 终端，绝不退出 IDE
  assert.equal(
    resolveWorkbenchIdeShortcut({ key: '`', code: 'Backquote', ctrlKey: true }, { ideMode: true, keymap: 'jetbrains', insideCodeEditor: true, platform: 'MacIntel' }),
    'ide-toggle-terminal'
  );
  assert.equal(
    resolveWorkbenchIdeShortcut({ key: '`', code: 'Backquote', ctrlKey: true }, { ideMode: false, keymap: 'jetbrains', insideCodeEditor: false, platform: 'Win32' }),
    'shell-toggle-terminal'
  );

  // Mod+J 在 IDE 模式切换 bottomDockOpen
  assert.equal(
    resolveWorkbenchIdeShortcut({ key: 'j', metaKey: true }, { ideMode: true, keymap: 'jetbrains', insideCodeEditor: true, platform: 'MacIntel' }),
    'ide-toggle-bottom-dock'
  );
  assert.equal(
    resolveWorkbenchIdeShortcut({ key: 'j', ctrlKey: true }, { ideMode: false, keymap: 'vscode', insideCodeEditor: false, platform: 'Linux x86_64' }),
    'shell-toggle-inspector'
  );

  // Mod+B：JetBrains 焦点在编辑器内放行跳定义；焦点在编辑器外或 VS Code 方案切换 IDE 左侧栏
  assert.equal(
    resolveWorkbenchIdeShortcut({ key: 'b', metaKey: true }, { ideMode: true, keymap: 'jetbrains', insideCodeEditor: true, platform: 'MacIntel' }),
    'pass-to-editor'
  );
  assert.equal(
    resolveWorkbenchIdeShortcut({ key: 'b', metaKey: true }, { ideMode: true, keymap: 'jetbrains', insideCodeEditor: false, platform: 'MacIntel' }),
    'ide-toggle-left-sidebar'
  );
  assert.equal(
    resolveWorkbenchIdeShortcut({ key: 'b', ctrlKey: true }, { ideMode: true, keymap: 'vscode', insideCodeEditor: true, platform: 'Win32' }),
    'ide-toggle-left-sidebar'
  );

  // Mod+/ 在编辑器内放行行注释；Mod+Shift+/ 触发快捷键速查表
  assert.equal(
    resolveWorkbenchIdeShortcut({ key: '/', code: 'Slash', metaKey: true }, { ideMode: true, keymap: 'jetbrains', insideCodeEditor: true, platform: 'MacIntel' }),
    'pass-to-editor'
  );
  assert.equal(
    resolveWorkbenchIdeShortcut({ key: '/', code: 'Slash', ctrlKey: true }, { ideMode: true, keymap: 'vscode', insideCodeEditor: false, platform: 'Win32' }),
    'shell-toggle-shortcuts'
  );
  assert.equal(
    resolveWorkbenchIdeShortcut({ key: '?', code: 'Slash', metaKey: true, shiftKey: true }, { ideMode: true, keymap: 'jetbrains', insideCodeEditor: false, platform: 'MacIntel' }),
    'shell-toggle-shortcuts'
  );

  // IME / AltGr 一律放行
  assert.equal(
    resolveWorkbenchIdeShortcut({ key: 'j', ctrlKey: true, isComposing: true }, { ideMode: true, keymap: 'vscode', insideCodeEditor: false, platform: 'Win32' }),
    null
  );
  assert.equal(
    resolveWorkbenchIdeShortcut({ key: 'b', ctrlKey: true, getModifierState: (k) => k === 'AltGraph' }, { ideMode: true, keymap: 'vscode', insideCodeEditor: false, platform: 'Win32' }),
    null
  );

  // Find in Files 按文件分组保持原始平铺索引
  const grouped = groupMatchesByFile([
    { path: 'src/a.ts', line: 1, column: 1, matchLength: 3, lineText: 'foo', beforeLines: [], afterLines: [] },
    { path: 'src/b.ts', line: 2, column: 1, matchLength: 3, lineText: 'foo', beforeLines: [], afterLines: [] },
    { path: 'src/a.ts', line: 9, column: 1, matchLength: 3, lineText: 'foo', beforeLines: [], afterLines: [] }
  ]);
  assert.equal(grouped.length, 2);
  assert.deepEqual(grouped[0].entries.map((e) => e.flatIndex), [0, 2]);
  assert.deepEqual(grouped[1].entries.map((e) => e.flatIndex), [1]);
});
