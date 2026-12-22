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
}

const ROOT = resolve(dirname(fileURLToPath(import.meta.url)), '..');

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
  return fetchHandler(url, (init.method || 'GET').toUpperCase(), typeof init.body === 'string' ? init.body : null);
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
globalThis.requestAnimationFrame = (cb) => { cb(0); return 1; };
globalThis.cancelAnimationFrame ??= () => {};

function jsonResponse(data, status = 200) {
  return new Response(JSON.stringify(data), { status, headers: { 'Content-Type': 'application/json' } });
}

function deferred() {
  let resolveFn;
  const promise = new Promise((res) => { resolveFn = res; });
  return { promise, resolve: resolveFn };
}

const React = (await import('react')).default;
const { renderToStaticMarkup } = await import('react-dom/server');
const { EditorSelection, EditorState } = await import('@codemirror/state');

const {
  IDE_AUTO_LOCATE_STORAGE_KEY,
  IDE_AUTO_SAVE_STORAGE_KEY,
  IDE_WORD_WRAP_STORAGE_KEY,
  cleanWsKey,
  isRecentlySelfSaved,
  readIdeAutoLocate,
  readIdeAutoSave,
  readIdeWordWrap,
  readSavedTabs,
  writeIdeAutoLocate,
  writeIdeAutoSave,
  writeIdeWordWrap,
  writeSavedTabs
} = await import('../src/lib/ide/ide-persistence.js');
const { useIdeStore } = await import('../src/lib/ide/ide-store.js');
const { computeScrollOffsetToReveal, scrollActiveChildIntoView } = await import('../src/components/ide/ide-scroll-strip.js');
const {
  buildIdeEditorKeyBindings,
  deleteEmptyBracketPair,
  expandSelection,
  handleAutoBracketInput,
  ideaDuplicateSelectionOrLine,
  shouldAutoClosePair,
  shrinkSelection
} = await import('../src/components/ide/ide-auto-brackets.js');
const {
  buildDirectoryGlob,
  computeRenameSelectionRange,
  extractSingleLineSelection,
  resolveParentDir
} = await import('../src/components/ide/ide-tree-helpers.js');
const { resolveWorkbenchIdeShortcut } = await import('../src/components/shell/useWorkbenchShell.js');
const { CodeMirrorEditor } = await import('../src/components/ide/CodeMirrorEditor.js');
const { IdeLeftSidebar } = await import('../src/components/ide/IdeLeftSidebar.js');

function createFakeView(doc, selection) {
  let state = EditorState.create({ doc, selection });
  return {
    get state() { return state; },
    dispatch(trSpec) {
      state = state.update(trSpec).state;
    }
  };
}

function withLiveSsrStores(fn) {
  const orig = React.useSyncExternalStore;
  React.useSyncExternalStore = (subscribe, getSnapshot) => orig(subscribe, getSnapshot, getSnapshot);
  try { return fn(); } finally { React.useSyncExternalStore = orig; }
}

test('autoSave / autoLocate / wordWrap 持久化读写与默认值', () => {
  storageMap.clear();
  assert.equal(readIdeAutoSave(mockStorage), true, 'autoSave 默认开启');
  writeIdeAutoSave(false, mockStorage);
  assert.equal(storageMap.get(IDE_AUTO_SAVE_STORAGE_KEY), 'false');
  assert.equal(readIdeAutoSave(mockStorage), false);
  storageMap.set(IDE_AUTO_SAVE_STORAGE_KEY, 'unexpected');
  assert.equal(readIdeAutoSave(mockStorage), true, '仅显式 false 关闭');

  assert.equal(readIdeAutoLocate(mockStorage), false);
  writeIdeAutoLocate(true, mockStorage);
  assert.equal(storageMap.get(IDE_AUTO_LOCATE_STORAGE_KEY), 'true');
  assert.equal(readIdeAutoLocate(mockStorage), true);

  assert.equal(readIdeWordWrap(mockStorage), false);
  writeIdeWordWrap(true, mockStorage);
  assert.equal(storageMap.get(IDE_WORD_WRAP_STORAGE_KEY), 'true');
  assert.equal(readIdeWordWrap(mockStorage), true);
});

test('saveActiveTab 短路、静默保存、并发保存合并、saveAllDirtyTabs 与 recentlySelfSaved 抑制', async () => {
  storageMap.clear();
  useIdeStore.getState().resetIdeState();

  const savePayloads = [];
  let firstGate = null;
  fetchHandler = async (url, method, body) => {
    if (url.includes('/file?') && method === 'GET') {
      const p = new URL(url, 'http://127.0.0.1').searchParams.get('path') || 'src/A.java';
      return jsonResponse({ path: p, content: `init:${p}`, sha256: `sha-${p}-0`, kind: 'text' });
    }
    if (url.includes('/file/save') && method === 'POST') {
      const parsed = JSON.parse(body || '{}');
      savePayloads.push(parsed);
      if (savePayloads.length === 1 && firstGate) await firstGate.promise;
      return jsonResponse({ path: parsed.path, size: parsed.content.length, sha256: `sha-${savePayloads.length}` });
    }
    return jsonResponse({});
  };

  const ide = () => useIdeStore.getState();
  await ide().openFile('s1', '/repo/auto', 'src/A.java');
  await ide().openFile('s1', '/repo/auto', 'src/B.java');
  await ide().openFile('s1', '/repo/auto', 'src/RO.bin');
  useIdeStore.setState((prev) => ({
    tabs: prev.tabs.map((t) => (t.path === 'src/RO.bin' ? { ...t, readOnly: true, dirty: true } : t))
  }));

  // 1. 干净标签直接短路，不发 /file/save
  assert.equal(await ide().saveActiveTab('s1', '/repo/auto', 'src/A.java'), true);
  assert.equal(savePayloads.length, 0);

  // 2. 并发保存合并：首次保存在途期间继续编辑并触发二次保存，完成后自动续存最新内容
  firstGate = deferred();
  ide().updateTabDraft('src/A.java', 'v1');
  const p1 = ide().saveActiveTab('s1', '/repo/auto', 'src/A.java', { silent: true });
  assert.equal(ide().tabs.find((t) => t.path === 'src/A.java')?.saving, true);

  ide().updateTabDraft('src/A.java', 'v2-latest');
  const p2 = ide().saveActiveTab('s1', '/repo/auto', 'src/A.java', { silent: true });
  firstGate.resolve();
  assert.deepEqual(await Promise.all([p1, p2]), [true, true]);

  assert.equal(savePayloads.length, 2, '应合并为首次保存 + 1 次 follow-up 续存');
  assert.equal(savePayloads[0].content, 'v1');
  assert.equal(savePayloads[1].content, 'v2-latest');
  assert.equal(ide().tabs.find((t) => t.path === 'src/A.java')?.dirty, false);
  assert.equal(ide().notice, null, 'silent 模式不弹 toast 刷屏');
  assert.equal(ide().saveRevision, 2);
  assert.equal(isRecentlySelfSaved(ide().recentlySelfSaved, 'src/A.java', Date.now()), true);
  assert.equal(isRecentlySelfSaved(ide().recentlySelfSaved, 'src/A.java', Date.now() + 6000), false);

  // 3. saveAllDirtyTabs 仅保存非只读非冲突脏标签
  ide().updateTabDraft('src/A.java', 'v3-conflict');
  useIdeStore.setState((prev) => ({
    tabs: prev.tabs.map((t) => (t.path === 'src/A.java' ? { ...t, conflict: true } : t))
  }));
  ide().updateTabDraft('src/B.java', 'b-edited');
  const beforeCount = savePayloads.length;
  assert.equal(await ide().saveAllDirtyTabs('s1', '/repo/auto', { silent: true }), true);
  assert.equal(savePayloads.length, beforeCount + 1, '应跳过只读与冲突标签，仅落盘 B.java');
  assert.equal(savePayloads.at(-1).path, 'src/B.java');
  assert.equal(savePayloads.at(-1).content, 'b-edited');

  // 4. switchWorkspace 切换前自动刷盘脏标签
  ide().updateTabDraft('src/B.java', 'b-before-switch');
  await ide().switchWorkspace('/repo/next', { sessionId: 's1', workspace: '/repo/auto' });
  assert.equal(savePayloads.at(-1).content, 'b-before-switch');
  assert.equal(ide().workspaceKey, cleanWsKey('/repo/next'));
  assert.deepEqual(ide().tabs, []);
});

test('writeSavedTabs 超过 16 个标签时保留激活标签，scrollActiveChildIntoView 精确计算滚动偏移', () => {
  storageMap.clear();
  const wsKey = cleanWsKey('/repo/tabs');
  const many = Array.from({ length: 20 }, (_, i) => `src/File${i + 1}.java`);

  // 激活标签在末尾（第 20 个）
  writeSavedTabs(wsKey, many, 'src/File20.java');
  const tailSaved = readSavedTabs(wsKey);
  assert.equal(tailSaved.paths.length, 16);
  assert.equal(tailSaved.active, 'src/File20.java');
  assert.ok(tailSaved.paths.includes('src/File20.java'));

  // 激活标签在最前（第 1 个）
  writeSavedTabs(wsKey, many, 'src/File1.java');
  const headSaved = readSavedTabs(wsKey);
  assert.equal(headSaved.paths.length, 16);
  assert.equal(headSaved.active, 'src/File1.java');
  assert.ok(headSaved.paths.includes('src/File1.java'));

  // 横向滚动偏移计算
  assert.equal(computeScrollOffsetToReveal(0, 400, 100, 120), null, '已在可视区内不滚动');
  assert.equal(computeScrollOffsetToReveal(0, 400, 520, 140, 12), 272, '右侧被裁切时精确滚入');
  assert.equal(computeScrollOffsetToReveal(300, 400, 180, 100, 12), 168, '左侧被裁切时精确滚入');
  assert.equal(computeScrollOffsetToReveal(0, 100, 200, 260, 12), 200, '宽于容器时左对齐');

  // scrollActiveChildIntoView 直接更新 container.scrollLeft
  const fakeActive = { offsetLeft: 640, offsetWidth: 160 };
  const fakeContainer = {
    scrollLeft: 0,
    clientWidth: 400,
    scrollWidth: 1000,
    querySelector: (sel) => (sel === '.ide-tab-item.is-active' ? fakeActive : null)
  };
  scrollActiveChildIntoView(fakeContainer, '.ide-tab-item.is-active');
  assert.equal(fakeContainer.scrollLeft, 412);
});

test('IDEA 高频编辑器键位（JetBrains vs VS Code × macOS/Win）+ Mod+R 替换仲裁 + 选区扩缩', () => {
  const noopNav = {
    onSave: () => {}, onDefinition: () => {}, onReferences: () => {},
    onToggleBp: () => {}, onOutline: () => {}, onRecent: () => {}, onGoToLine: () => {}
  };

  const jbMac = buildIdeEditorKeyBindings('jetbrains', noopNav, 'MacIntel');
  const jbWin = buildIdeEditorKeyBindings('jetbrains', noopNav, 'Win32');
  const vsWin = buildIdeEditorKeyBindings('vscode', noopNav, 'Win32');

  const keysOf = (list) => new Set(list.map((b) => b.key));
  assert.ok(keysOf(jbMac).has('Mod-Backspace') && !keysOf(jbMac).has('Ctrl-y'));
  assert.ok(keysOf(jbMac).has('Ctrl-g') && keysOf(jbMac).has('Mod-l') && keysOf(jbMac).has('Mod-r'));
  assert.ok(keysOf(jbWin).has('Ctrl-y') && !keysOf(jbWin).has('Mod-Backspace'), 'Win/Linux JetBrains 用 Ctrl+Y 删行，不破坏 Ctrl+Backspace 删词');
  assert.ok(keysOf(jbWin).has('Alt-j') && keysOf(jbWin).has('Mod-g') && keysOf(jbWin).has('Mod-r'));
  assert.ok(keysOf(vsWin).has('Mod-Shift-k') && !keysOf(vsWin).has('Ctrl-y'), 'VS Code 用 Mod+Shift+K 删行，保留 Ctrl+Y 重做');
  assert.ok(keysOf(vsWin).has('Ctrl-g') && !keysOf(vsWin).has('Mod-r'));

  // JetBrains Mod+D：有选区就地复制选区文本；无选区复制整行
  const selView = createFakeView('hello world', EditorSelection.range(0, 5));
  assert.equal(ideaDuplicateSelectionOrLine(selView), true);
  assert.equal(selView.state.doc.toString(), 'hellohello world');
  assert.deepEqual([selView.state.selection.main.from, selView.state.selection.main.to], [5, 10]);

  const lineView = createFakeView('line1\nline2', EditorSelection.cursor(2));
  assert.equal(ideaDuplicateSelectionOrLine(lineView), true);
  assert.equal(lineView.state.doc.toString(), 'line1\nline1\nline2');

  // 扩展与收缩选区（词 -> 行 -> 全文 -> 逐级收缩）
  const expView = createFakeView('const alpha = 1;\nconst beta = 2;', EditorSelection.cursor(8));
  assert.equal(expandSelection(expView), true);
  assert.equal(expView.state.sliceDoc(expView.state.selection.main.from, expView.state.selection.main.to), 'alpha');
  assert.equal(expandSelection(expView), true);
  assert.equal(expView.state.sliceDoc(expView.state.selection.main.from, expView.state.selection.main.to), 'const alpha = 1;');
  assert.equal(shrinkSelection(expView), true);
  assert.equal(expView.state.sliceDoc(expView.state.selection.main.from, expView.state.selection.main.to), 'alpha');
  assert.equal(shrinkSelection(expView), true);
  assert.equal(expView.state.selection.main.empty, true);

  // Mod+R 在 IDE JetBrains 模式下触发文件内替换而非刷新页面
  assert.equal(
    resolveWorkbenchIdeShortcut({ key: 'r', code: 'KeyR', metaKey: true }, { ideMode: true, keymap: 'jetbrains', insideCodeEditor: true, insideIdeWorkspace: true, platform: 'MacIntel' }),
    'pass-to-editor'
  );
  assert.equal(
    resolveWorkbenchIdeShortcut({ key: 'r', code: 'KeyR', ctrlKey: true }, { ideMode: true, keymap: 'jetbrains', insideCodeEditor: false, insideIdeWorkspace: true, platform: 'Win32' }),
    'ide-replace-in-file'
  );
  assert.equal(
    resolveWorkbenchIdeShortcut({ key: 'r', code: 'KeyR', metaKey: true }, { ideMode: false, keymap: 'jetbrains', insideCodeEditor: false, insideIdeWorkspace: false, platform: 'MacIntel' }),
    null
  );
});

test('自动闭合括号与引号：配对插入、选区包裹、越过闭合符、空配对 Backspace 成对删除', () => {
  assert.equal(shouldAutoClosePair('(', '', ' '), true);
  assert.equal(shouldAutoClosePair('(', '', 'a'), false);
  assert.equal(shouldAutoClosePair("'", 'n', 't'), false, "don't 不误补引号");
  assert.equal(shouldAutoClosePair('"', '', ')'), true);

  // 1. 配对插入
  const v1 = createFakeView('fn', EditorSelection.cursor(2));
  assert.equal(handleAutoBracketInput(v1, 2, 2, '('), true);
  assert.equal(v1.state.doc.toString(), 'fn()');
  assert.equal(v1.state.selection.main.head, 3);

  // 2. 越过闭合符
  assert.equal(handleAutoBracketInput(v1, 3, 3, ')'), true);
  assert.equal(v1.state.doc.toString(), 'fn()');
  assert.equal(v1.state.selection.main.head, 4);

  // 3. 选区包裹
  const v2 = createFakeView('hello', EditorSelection.range(0, 5));
  assert.equal(handleAutoBracketInput(v2, 0, 5, '"'), true);
  assert.equal(v2.state.doc.toString(), '"hello"');
  assert.deepEqual([v2.state.selection.main.from, v2.state.selection.main.to], [1, 6]);

  // 4. 空配对 Backspace 成对删除
  const v3 = createFakeView('{}', EditorSelection.cursor(1));
  assert.equal(deleteEmptyBracketPair(v3), true);
  assert.equal(v3.state.doc.toString(), '');
  assert.equal(v3.state.selection.main.head, 0);
});

test('文件树工具函数、关闭未修改标签、定位自动展开左栏、双击最大化与无标签常驻状态栏', () => {
  // 重命名仅选文件名主干
  assert.deepEqual(computeRenameSelectionRange('src/main/ContextCompactor.java', false), { start: 9, end: 25 });
  assert.deepEqual(computeRenameSelectionRange('.gitignore', false), { start: 0, end: 10 });
  assert.deepEqual(computeRenameSelectionRange('src/Makefile', false), { start: 4, end: 12 });
  assert.deepEqual(computeRenameSelectionRange('src/v1.0', true), { start: 4, end: 8 });

  // 同级新建父目录 & 目录 glob & 单行选区提取
  assert.equal(resolveParentDir('src/a/App.java', false), 'src/a');
  assert.equal(resolveParentDir('README.md', false), '');
  assert.equal(resolveParentDir('src/a', true), 'src/a');
  assert.equal(buildDirectoryGlob('src/main/java'), 'src/main/java/**');
  assert.equal(extractSingleLineSelection('  ContextCompactor  '), 'ContextCompactor');
  assert.equal(extractSingleLineSelection('line1\nline2'), null);

  // requestLocateInTree 自动展开折叠左栏；clearTreeLocateRequest 清除消费态；closeUnmodifiedTabs 保留脏标签；toggleEditorMaximized 折叠并还原
  useIdeStore.getState().resetIdeState();
  useIdeStore.setState({
    leftSidebarCollapsed: true,
    bottomDockOpen: true,
    tabs: [
      { path: 'a.java', title: 'a.java', content: 'a', savedContent: 'a', baseContent: 'a', sha256: '1', dirty: false, loading: false, saving: false, error: '', diffMode: 'code', cursorLine: 1, cursorCol: 1, revealNonce: 0 },
      { path: 'b.java', title: 'b.java', content: 'b*', savedContent: 'b', baseContent: 'b', sha256: '2', dirty: true, loading: false, saving: false, error: '', diffMode: 'code', cursorLine: 1, cursorCol: 1, revealNonce: 0 }
    ],
    activeTabPath: 'a.java'
  });

  useIdeStore.getState().requestLocateInTree();
  assert.equal(useIdeStore.getState().leftSidebarCollapsed, false, '定位当前文件自动展开被折叠的左栏');
  assert.equal(useIdeStore.getState().treeLocateRequest?.path, 'a.java');
  useIdeStore.getState().clearTreeLocateRequest();
  assert.equal(useIdeStore.getState().treeLocateRequest, null);

  useIdeStore.getState().toggleEditorMaximized();
  assert.equal(useIdeStore.getState().leftSidebarCollapsed, true);
  assert.equal(useIdeStore.getState().bottomDockOpen, false);
  useIdeStore.getState().toggleEditorMaximized();
  assert.equal(useIdeStore.getState().leftSidebarCollapsed, false);
  assert.equal(useIdeStore.getState().bottomDockOpen, true);

  useIdeStore.getState().closeUnmodifiedTabs();
  assert.deepEqual(useIdeStore.getState().tabs.map((t) => t.path), ['b.java']);
  assert.equal(useIdeStore.getState().activeTabPath, 'b.java');

  // 无打开标签时仍保留底部状态栏（终端/问题/运行/自动保存/快捷键），左侧栏含十字准星定位按钮
  withLiveSsrStores(() => {
    useIdeStore.getState().resetIdeState();
    const emptyEditorHtml = renderToStaticMarkup(React.createElement(CodeMirrorEditor, { sessionId: 's1', workspace: '/repo' }));
    assert.match(emptyEditorHtml, /尚未打开代码文件/);
    assert.match(emptyEditorHtml, /id="ide-status-dock-terminal"/);
    assert.match(emptyEditorHtml, /id="ide-status-dock-problems"/);
    assert.match(emptyEditorHtml, /id="ide-status-dock-run"/);
    assert.match(emptyEditorHtml, /id="ide-status-autosave"/);
    assert.match(emptyEditorHtml, /id="ide-status-shortcuts"/);

    const sidebarHtml = renderToStaticMarkup(React.createElement(IdeLeftSidebar, { sessionId: 's1', workspace: '/repo' }));
    assert.match(sidebarHtml, /id="ide-tree-locate-file"/);
  });

  // 源码级护栏：全局 Mod+S、发消息前自动落盘、saveRevision 取代字符串嗅探、文件树右键防冒泡
  const seSrc = readFileSync(resolve(ROOT, 'src/components/ide/IdeSearchEverywhere.tsx'), 'utf8');
  assert.match(seSrc, /event\.code === 'KeyS'/);
  const inputSrc = readFileSync(resolve(ROOT, 'src/store/input.ts'), 'utf8');
  assert.match(inputSrc, /saveAllDirtyTabs/);
  const wsSrc = readFileSync(resolve(ROOT, 'src/components/ide/IdeWorkspace.tsx'), 'utf8');
  assert.match(wsSrc, /saveRevision/);
  assert.match(wsSrc, /isRecentlySelfSaved/);
  assert.doesNotMatch(wsSrc, /startsWith\('已保存 '\)/);

  // 嵌套文件/目录右键菜单必须绑在 treeitem 行且调用 stopPropagation，防止冒泡覆盖成父目录导致误删
  const treeSrc = readFileSync(resolve(ROOT, 'src/components/ide/IdeFileTree.tsx'), 'utf8');
  assert.match(treeSrc, /event\.stopPropagation\(\)/);
  assert.doesNotMatch(treeSrc, /className="ide-tree-node"[^>]*onContextMenu/);
  assert.match(treeSrc, /role="treeitem"[\s\S]*?onContextMenu=\{handleContextMenu\}/);

  // 壁纸空态选择器同步覆盖 .ide-editor-empty-stage
  const wpCss = readFileSync(resolve(ROOT, 'src/components/shell/wallpaper-backdrop.css'), 'utf8');
  assert.match(wpCss, /\.ide-editor-shell:has\(> \.ide-editor-empty-stage\)/);
});

test('409 冲突解决后（重新加载 / 忽略 / 关闭冲突标签 / 静默保存）自动清除滞留的 danger notice', async () => {
  storageMap.clear();
  useIdeStore.getState().resetIdeState();
  let shouldConflict = true;
  fetchHandler = async (url, method) => {
    if (url.includes('/file?') && method === 'GET') {
      return jsonResponse({ path: 'src/C.java', content: 'v-disk', sha256: 'sha-disk', kind: 'text' });
    }
    if (url.includes('/file/save') && method === 'POST') {
      if (shouldConflict) return jsonResponse({ message: 'conflict' }, 409);
      return jsonResponse({ path: 'src/C.java', size: 5, sha256: 'sha-ok' });
    }
    return jsonResponse({});
  };

  const ide = () => useIdeStore.getState();
  await ide().openFile('s1', '/repo/conflict', 'src/C.java');

  // 1. 409 后 reload 清除 danger notice
  ide().updateTabDraft('src/C.java', 'local-1');
  assert.equal(await ide().saveActiveTab('s1', '/repo/conflict', 'src/C.java'), false);
  assert.equal(ide().notice?.tone, 'danger');
  await ide().openFile('s1', '/repo/conflict', 'src/C.java', { reload: true });
  assert.equal(ide().notice, null, '重新加载解决 409 后应清除 danger notice');

  // 2. 409 后点「忽略」(markTabExternalChange false) 清除 danger notice
  ide().updateTabDraft('src/C.java', 'local-2');
  assert.equal(await ide().saveActiveTab('s1', '/repo/conflict', 'src/C.java'), false);
  assert.equal(ide().notice?.tone, 'danger');
  ide().markTabExternalChange('src/C.java', false);
  assert.equal(ide().notice, null, '忽略外部冲突后应清除 danger notice');

  // 3. 409 后强制关闭冲突标签清除 danger notice
  ide().updateTabDraft('src/C.java', 'local-3');
  assert.equal(await ide().saveActiveTab('s1', '/repo/conflict', 'src/C.java'), false);
  assert.equal(ide().notice?.tone, 'danger');
  assert.equal(ide().closeTab('src/C.java', { force: true }), true);
  assert.equal(ide().notice, null, '关闭最后一个冲突标签后应清除 danger notice');

  // 4. 409 后静默强制保存成功清除 danger notice
  await ide().openFile('s1', '/repo/conflict', 'src/C.java');
  ide().updateTabDraft('src/C.java', 'local-4');
  assert.equal(await ide().saveActiveTab('s1', '/repo/conflict', 'src/C.java'), false);
  assert.equal(ide().notice?.tone, 'danger');
  shouldConflict = false;
  assert.equal(await ide().saveActiveTab('s1', '/repo/conflict', 'src/C.java', { force: true, silent: true }), true);
  assert.equal(ide().notice, null, '静默覆盖保存成功后应清除 danger notice');
});
