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

let fetchHandler = async (url) => {
  if (url.includes('/diff')) return jsonResponse({ gitRepository: true, files: [{ path: 'src/live.ts', status: 'M', added: 2, removed: 0 }] });
  if (url.includes('/file?')) {
    return jsonResponse({ path: 'src/live.ts', content: 'export const ok = 1;\n', sha256: 'sha-live', binary: false, truncated: false, kind: 'text', mimeType: 'text/plain', size: 21 });
  }
  return jsonResponse({});
};

globalThis.localStorage = mockStorage;
globalThis.sessionStorage = mockStorage;
globalThis.fetch = async (input, init = {}) => {
  const url = typeof input === 'string' ? input : input instanceof URL ? input.toString() : input.url;
  return fetchHandler(url, init);
};
globalThis.window = {
  fetch: globalThis.fetch,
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

const React = (await import('react')).default;
const { renderToStaticMarkup } = await import('react-dom/server');

const { initialUi, useStore } = await import('../src/store.js');
const { useIdeStore } = await import('../src/lib/ide/ide-store.js');
const { navigateToDiff, setWorkbenchIdeMode } = await import('../src/lib/navigation.js');
const { buildIdeEditorKeyBindings } = await import('../src/components/ide/ide-auto-brackets.js');
const { resolveWorkbenchIdeShortcut } = await import('../src/components/shell/useWorkbenchShell.js');
const { shouldHistoryPopoverHandleEnter } = await import('../src/components/ide/IdeSessionHistoryPopover.js');
const { IdeRunBar, findFailedRunExit } = await import('../src/components/ide/IdeRunBar.js');
const { IdeBottomDock } = await import('../src/components/ide/IdeBottomDock.js');
const { DebugBreakpointsPane } = await import('../src/components/ide/IdeDebugSubViews.js');
const { IdeEditorStatusBar } = await import('../src/components/ide/IdeEditorChrome.js');
const { IdeSearchEverywhere } = await import('../src/components/ide/IdeSearchEverywhere.js');
const { matchIdeGlobalShortcut } = await import('../src/lib/ide/ide-keymap.js');
const { resolveBreakpointPopoverAnchor } = await import('../src/components/ide/codemirror-theme.js');
const { resolvePopoverSessionId } = await import('../src/components/ide/IdeRunBarPopovers.js');

function withLiveSsrStores(fn) {
  const orig = React.useSyncExternalStore;
  React.useSyncExternalStore = (subscribe, getSnapshot) => orig(subscribe, getSnapshot, getSnapshot);
  try { return fn(); }
  finally { React.useSyncExternalStore = orig; }
}

test('模块一：顶部 Debug/Attach、底栏调试按钮、底部面板调试页签常驻，.ide-dock-more 移出 .ide-dock-tabs 且 Search Everywhere 补齐 Debug 命令', () => {
  useIdeStore.getState().resetIdeState();
  useIdeStore.setState({
    runConfigs: [
      { id: 'cfg-java', name: 'PilotServer', kind: 'spring_boot', command: 'mvn spring-boot:run', debugKind: 'java_jdi' },
      { id: 'cfg-shell', name: 'BuildOnly', kind: 'shell', command: 'echo ok', debugKind: 'none' }
    ],
    selectedConfigId: 'cfg-java',
    activeDebugId: null,
    pausedLocation: null,
    breakpoints: {},
    bottomDockOpen: true,
    bottomDockTab: 'terminal',
    searchModal: 'everywhere'
  });

  withLiveSsrStores(() => {
    const runBarHtml = renderToStaticMarkup(React.createElement(IdeRunBar, {
      sessionId: 'sess-1', workspace: '/ws/pilot', leftCollapsed: false, onToggleLeft: () => {}, agentOpen: true, onToggleAgent: () => {}
    }));
    assert.match(runBarHtml, /id="ide-btn-debug"/);
    assert.match(runBarHtml, /id="ide-btn-attach"/);
    assert.match(runBarHtml, /Debug/);
    assert.match(runBarHtml, /Attach/);

    const statusHtml = renderToStaticMarkup(React.createElement(IdeEditorStatusBar, {
      sessionId: 'sess-1',
      workspace: '/ws/pilot',
      activeTab: null,
      descriptor: null,
      isTextEditor: false,
      langId: null,
      selectionChars: null,
      breakpointCount: 0,
      activeDebugId: null,
      pausedLineInTab: null,
      pausedLocation: null,
      runningCount: 0,
      dockErrorCount: 0,
      bottomDockOpen: false,
      bottomDockTab: 'terminal',
      notice: null,
      previewMetaText: '',
      topSpec: { lspStatus: [], refreshLiveDiagnostics: () => {} },
      onToggleDock: () => {},
      onOpenDock: () => {}
    }));
    assert.match(statusHtml, /id="ide-status-dock-debug"/);
    assert.match(statusHtml, /调试/);

    const dockHtml = renderToStaticMarkup(React.createElement(IdeBottomDock, {
      sessionId: 'sess-1', workspace: '/ws/pilot', height: 240, maximized: false,
      onStartResize: () => {}, onToggleMaximize: () => {}
    }));
    assert.match(dockHtml, /id="ide-dock-tab-debug"/);
    assert.match(dockHtml, /id="ide-dock-more-btn"/);
    const tabsEnd = dockHtml.indexOf('</div>', dockHtml.indexOf('class="ide-dock-tabs"'));
    const moreStart = dockHtml.indexOf('class="ide-dock-more"');
    assert.ok(tabsEnd > 0 && moreStart > tabsEnd, '.ide-dock-more 必须位于 .ide-dock-tabs 外部避免被 overflow-y: hidden 裁切');

    const seHtml = renderToStaticMarkup(React.createElement(IdeSearchEverywhere, {
      sessionId: 'sess-1', workspace: '/ws/pilot'
    }));
    assert.match(seHtml, /Debug PilotServer/);
    assert.doesNotMatch(seHtml, /Debug BuildOnly/);
    assert.match(seHtml, /打开调试面板/);
    assert.match(seHtml, /Debug 当前配置/);
  });

  useIdeStore.getState().resetIdeState();
});

test('P0-1 / P0-2 / P0-3 / P1-6 源码与样式护栏：文件树菜单不污染、底栏不顶出右侧控件、切工作区订阅 workspaceKey、IDE 全态刷新 changeReport', () => {
  const wsCss = readFileSync(resolve(ROOT, 'src/components/ide/ide-workspace.css'), 'utf8');
  assert.doesNotMatch(wsCss, /\.ide-sidebar-head-ops\s+\.pilot-btn\b/, 'P0-1: 不得用后代选择器污染 .ide-toolbar-more-menu 内的 .ide-ctx-item.pilot-btn');
  assert.match(wsCss, /\.ide-sidebar-head-ops\s*>\s*\.pilot-icon-btn,\s*\.ide-sidebar-head-ops\s*>\s*\.ide-toolbar-more\s*>\s*#ide-tree-more-btn/);

  const topSpecCss = readFileSync(resolve(ROOT, 'src/components/ide/ide-top-spec.css'), 'utf8');
  assert.match(topSpecCss, /\.ide-status-left\s*\{[^}]*flex:\s*1\s+1\s+0;/, 'P0-2: .ide-status-left 必须允许收缩省略');
  assert.match(topSpecCss, /\.ide-status-notice\s*\{[^}]*flex:\s*1\s+1\s+auto;[^}]*text-overflow:\s*ellipsis;/);
  assert.match(topSpecCss, /\.ide-status-right\s*\{[^}]*flex:\s*none;/, 'P0-2: .ide-status-right 必须固定不被长提示顶出屏幕');
  assert.match(topSpecCss, /@container ide-status \(max-width:\s*360px\)[\s\S]*\.ide-status-debug-label/, '窄屏 360px 下调试按钮收敛为紧凑图标态防腰斩');

  const bottomDockTsx = readFileSync(resolve(ROOT, 'src/components/ide/IdeBottomDock.tsx'), 'utf8');
  assert.match(bottomDockTsx, /scrollActiveChildIntoView\(el,\s*'\.ide-dock-tab\.is-active'\)/, '底部面板激活页签必须自动滚入可视区');

  const ideWs = readFileSync(resolve(ROOT, 'src/components/ide/IdeWorkspace.tsx'), 'utf8');
  assert.match(ideWs, /const workspaceKey = useIdeStore\(\(s\) => s\.workspaceKey\);/, 'P0-3: IdeWorkspace 必须订阅 workspaceKey');
  assert.match(ideWs, /ide\.workspaceKey !== expectedWsKey/, 'P0-3: restoreSavedTabs 前必须校验 workspaceKey 已对齐');
  assert.match(ideWs, /\}, \[sessionId, effectiveWorkspace, workspaceKey\]\);/, 'P0-3: restoreSavedTabs Effect 必须依赖 workspaceKey');

  const streamsTs = readFileSync(resolve(ROOT, 'src/store/streams.ts'), 'utf8');
  assert.match(streamsTs, /if\s*\(latestUi\.ideMode\s*\|\|/, 'P1-6: IDE 模式下无论停留在 files/changes 或折叠都必须刷新 loadChanges()');
});

test('P1-4 / P1-5 / P1-7：VS Code Alt+↑/↓ 交回原生移动行、Alt+Shift+N 不劫持输入焦点、JetBrains Mod+R 无编辑器时不拦截', () => {
  const noopNav = {
    onSave: () => {}, onDefinition: () => {}, onReferences: () => {},
    onToggleBp: () => {}, onOutline: () => {}, onRecent: () => {}, onGoToLine: () => {}
  };
  const vsKeys = new Set(buildIdeEditorKeyBindings('vscode', noopNav, 'MacIntel').map((b) => b.key));
  const jbKeys = new Set(buildIdeEditorKeyBindings('jetbrains', noopNav, 'MacIntel').map((b) => b.key));
  assert.equal(vsKeys.has('Alt-ArrowUp'), false, 'P1-4: VS Code 键位不得覆盖 Alt-ArrowUp');
  assert.equal(vsKeys.has('Alt-ArrowDown'), false, 'P1-4: VS Code 键位不得覆盖 Alt-ArrowDown');
  assert.equal(jbKeys.has('Alt-ArrowUp'), true, 'JetBrains 键位保留 Alt-ArrowUp 扩展选区');
  assert.equal(jbKeys.has('Alt-ArrowDown'), true, 'JetBrains 键位保留 Alt-ArrowDown 收缩选区');

  const altShiftN = { key: 'N', code: 'KeyN', altKey: true, shiftKey: true, ctrlKey: false, metaKey: false };
  assert.equal(
    resolveWorkbenchIdeShortcut(altShiftN, { ideMode: true, keymap: 'jetbrains', insideCodeEditor: true, insideTextInput: true }),
    null,
    'P1-5: 焦点在 .cm-editor 内时 Alt+Shift+N 不得劫持输入'
  );
  assert.equal(
    resolveWorkbenchIdeShortcut(altShiftN, { ideMode: false, keymap: 'jetbrains', insideCodeEditor: false, insideTextInput: true }),
    null,
    'P1-5: 焦点在 <input>/<textarea>/[contenteditable] 内时 Alt+Shift+N 不得劫持输入'
  );
  assert.equal(
    resolveWorkbenchIdeShortcut(altShiftN, { ideMode: false, keymap: 'jetbrains', insideCodeEditor: false, insideTextInput: false }),
    'new-session',
    'P1-5: 非文本输入焦点时 Alt+Shift+N 正常触发新建会话'
  );

  const modR = { key: 'r', code: 'KeyR', metaKey: true, ctrlKey: false, shiftKey: false, altKey: false };
  assert.equal(
    resolveWorkbenchIdeShortcut(modR, { ideMode: true, keymap: 'jetbrains', insideCodeEditor: false, insideIdeWorkspace: true, hasActiveTextEditor: false, platform: 'MacIntel' }),
    null,
    'P1-7: 无已挂载文本编辑器时 JetBrains Mod+R 不应变成死键'
  );
  assert.equal(
    resolveWorkbenchIdeShortcut(modR, { ideMode: true, keymap: 'jetbrains', insideCodeEditor: false, insideIdeWorkspace: true, hasActiveTextEditor: true, platform: 'MacIntel' }),
    'ide-replace-in-file',
    'P1-7: 有已挂载文本编辑器时 JetBrains Mod+R 打开文件内替换'
  );
});

test('P1-8 & P2-9：历史轮次缺失文件回退审阅面板保留 reviewRunId，工作台点击审阅改动自动选中首文件', async () => {
  storageMap.clear();
  useIdeStore.getState().resetIdeState();
  useStore.setState({
    sessionId: 'sess-hist-1',
    sessionEpoch: 1,
    workspace: '/repo/pilot',
    lastRunId: 'run-latest',
    runId: null,
    running: false,
    changeReport: { gitRepository: true, files: [{ path: 'src/live.ts', status: 'M', added: 2, removed: 0 }] },
    changesState: 'ready',
    ui: { ...initialUi(), ideMode: true, inspectorOpen: false, inspectorTab: 'changes', changeView: null, reviewRunId: null }
  });

  // 1) 历史轮次中已提交/不在当前工作树的文件：切换至审阅面板并保留 reviewRunId 与 changeView
  await navigateToDiff('src/committed-old.ts', { runId: 'run-old' });
  assert.equal(useStore.getState().ui.ideMode, false);
  assert.equal(useStore.getState().ui.inspectorOpen, true);
  assert.equal(useStore.getState().ui.inspectorTab, 'changes');
  assert.equal(useStore.getState().ui.reviewRunId, 'run-old');
  assert.equal(useStore.getState().ui.changeView, 'src/committed-old.ts');

  // 2) 仍在当前工作树修改中的历史轮次文件：留在 IDE 打开并给出提示
  setWorkbenchIdeMode(true);
  await navigateToDiff('src/live.ts', { runId: 'run-old' });
  assert.equal(useStore.getState().ui.ideMode, true);
  assert.equal(useIdeStore.getState().activeTabPath, 'src/live.ts');
  assert.equal(useIdeStore.getState().notice?.tone, 'info');

  // 3) P2-9 工作台模式无路径调用 navigateToDiff 自动回退选中首文件
  setWorkbenchIdeMode(false);
  useStore.setState((s) => ({ ui: { ...s.ui, changeView: null, reviewRunId: null, inspectorOpen: false } }));
  await navigateToDiff();
  assert.equal(useStore.getState().ui.inspectorOpen, true);
  assert.equal(useStore.getState().ui.changeView, 'src/live.ts');
});

test('P2-10：IdeSessionHistoryPopover 内部按钮放行原生 Enter，搜索输入框保留 Enter 打开高亮会话', () => {
  const inputTarget = { tagName: 'INPUT', closest: () => null };
  const buttonTarget = { tagName: 'BUTTON', closest: (sel) => (sel.includes('button') ? {} : null) };
  const menuItemChild = { tagName: 'SPAN', closest: (sel) => (sel.includes('[role="menuitem"]') ? {} : null) };
  assert.equal(shouldHistoryPopoverHandleEnter(inputTarget), true);
  assert.equal(shouldHistoryPopoverHandleEnter(buttonTarget), false);
  assert.equal(shouldHistoryPopoverHandleEnter(menuItemChild), false);
});

test('P2-11：closeOtherTabs / closeTabsToRight / closeUnmodifiedTabs 均清理已消除的 danger notice', () => {
  const makeTab = (path, overrides = {}) => ({
    path, title: path.split('/').pop(), content: 'x', savedContent: 'x', baseContent: 'x',
    sha256: 's', dirty: false, loading: false, saving: false, error: '', diffMode: 'code',
    cursorLine: 1, cursorCol: 1, revealNonce: 0, ...overrides
  });

  // 1) closeOtherTabs
  useIdeStore.getState().resetIdeState();
  useIdeStore.setState({
    tabs: [makeTab('a.ts'), makeTab('b.ts', { error: 'load failed' })],
    activeTabPath: 'a.ts',
    notice: { tone: 'danger', text: '保存失败' }
  });
  useIdeStore.getState().closeOtherTabs('a.ts');
  assert.equal(useIdeStore.getState().notice, null, 'closeOtherTabs 关闭出错标签后必须清理 danger notice');

  // 2) closeTabsToRight
  useIdeStore.getState().resetIdeState();
  useIdeStore.setState({
    tabs: [makeTab('a.ts'), makeTab('b.ts', { conflict: true })],
    activeTabPath: 'a.ts',
    notice: { tone: 'danger', text: '外部冲突' }
  });
  useIdeStore.getState().closeTabsToRight('a.ts');
  assert.equal(useIdeStore.getState().notice, null, 'closeTabsToRight 关闭冲突标签后必须清理 danger notice');

  // 3) closeUnmodifiedTabs
  useIdeStore.getState().resetIdeState();
  useIdeStore.setState({
    tabs: [makeTab('a.ts', { dirty: true }), makeTab('b.ts', { error: 'read error' })],
    activeTabPath: 'a.ts',
    notice: { tone: 'danger', text: '读取失败' }
  });
  useIdeStore.getState().closeUnmodifiedTabs();
  assert.equal(useIdeStore.getState().notice, null, 'closeUnmodifiedTabs 关闭出错未修改标签后必须清理 danger notice');
});

test('全量审计弹层防裁切护栏（Trap #1–#7）：7 处 overflow:hidden + absolute 弹层约束与滚动齐备', () => {
  const wsCss = readFileSync(resolve(ROOT, 'src/components/ide/ide-workspace.css'), 'utf8');
  const ideCss = readFileSync(resolve(ROOT, 'src/components/ide/ide.css'), 'utf8');
  const topSpecCss = readFileSync(resolve(ROOT, 'src/components/ide/ide-top-spec.css'), 'utf8');
  const dockCss = readFileSync(resolve(ROOT, 'src/components/ide/ide-dock.css'), 'utf8');
  const inlineCss = readFileSync(resolve(ROOT, 'src/components/ide/IdeInlineEditOverlay.css'), 'utf8');
  const sidebarCss = readFileSync(resolve(ROOT, 'src/components/sidebar.css'), 'utf8');

  // Trap #1: Run Bar 弹层约束在 .ide-workspace/.ide-runbar 内且带高度上限与纵向滚动
  assert.doesNotMatch(wsCss, /\.ide-config-picker\s*\{[^}]*position:\s*relative;/, 'Trap #1: .ide-config-picker 不应限制 .ide-popover 百分比宽度');
  assert.match(wsCss, /\.ide-config-menu\s*\{[^}]*max-width:\s*calc\(100%\s*-\s*16px\)[^}]*max-height:\s*calc\(100vh\s*-\s*110px\)[^}]*overflow-y:\s*auto;/);
  assert.match(wsCss, /\.ide-attach-popover\s*\{[^}]*max-width:\s*calc\(100%\s*-\s*16px\)[^}]*max-height:\s*calc\(100vh\s*-\s*110px\)[^}]*overflow-y:\s*auto;/);
  assert.match(wsCss, /\.ide-config-popover\s*\{[^}]*max-width:\s*calc\(100%\s*-\s*16px\)[^}]*max-height:\s*calc\(100vh\s*-\s*110px\)[^}]*overflow-y:\s*auto;/);

  // Trap #2: 文件树 ··· 菜单在窄左栏不左裁
  assert.match(wsCss, /\.ide-sidebar-head\s*\{[^}]*position:\s*relative;/);
  assert.match(wsCss, /\.ide-left-sidebar\s+\.ide-toolbar-more\s*\{\s*position:\s*static;\s*\}/);
  assert.match(wsCss, /\.ide-left-sidebar\s+\.ide-toolbar-more-menu\s*\{[^}]*min-width:\s*0;[^}]*width:\s*min\(184px,\s*calc\(100%\s*-\s*8px\)\);[^}]*max-width:\s*calc\(100%\s*-\s*8px\);/);

  // Trap #3: 编辑器工具栏 ··· 菜单与标签溢出菜单在矮编辑器内可滚动且不裁切
  assert.match(ideCss, /\.ide-editor-shell\s*\{[^}]*position:\s*relative;/);
  assert.match(ideCss, /\.ide-editor-region\s+\.ide-toolbar-more-menu\s*\{[^}]*max-height:\s*min\(320px,\s*calc\(100%\s*-\s*68px\)\);[^}]*overflow-y:\s*auto;/);
  assert.match(topSpecCss, /\.ide-tabbar-overflow-menu\s*\{[^}]*max-height:\s*min\(360px,\s*calc\(100%\s*-\s*44px\)\);[^}]*overflow-y:\s*auto;/);

  // Trap #4: 底部面板 + 菜单右对齐防右溢裁切
  assert.match(dockCss, /\.ide-dock-header\s*\{[^}]*container-type:\s*inline-size;/);
  assert.match(dockCss, /\.ide-dock-more-menu\s*\{[^}]*right:\s*0;[^}]*left:\s*auto;[^}]*max-width:\s*calc\(100cqw\s*-\s*16px\);/);

  // Trap #5: 行内 AI 改写浮层在矮编辑器内自动收缩 diff 区并保留底部接受/放弃按钮
  assert.match(inlineCss, /\.ide-inline-edit-overlay\s*\{[^}]*max-height:\s*calc\(100%\s*-\s*24px\);[^}]*display:\s*flex;[^}]*flex-direction:\s*column;[^}]*overflow-y:\s*auto;/);
  assert.match(inlineCss, /\.ide-ie-diff-scroll\s*\{[^}]*flex:\s*1\s+1\s+auto;[^}]*min-height:\s*0;/);

  // Trap #6a & #6b: 断点浮层 & LSP QuickFix 浮层高度上限与滚动
  assert.match(ideCss, /\.ide-bp-popover\s*\{[^}]*max-height:\s*calc\(100%\s*-\s*16px\);[^}]*overflow-y:\s*auto;/);
  assert.match(topSpecCss, /\.ide-lsp-quickfix-popover\s*\{[^}]*max-height:\s*min\(260px,\s*calc\(100%\s*-\s*24px\)\);[^}]*overflow-y:\s*auto;/);

  // Trap #7: 全局侧栏「更多」菜单在 200-223px 窄侧栏下不左裁
  assert.match(sidebarCss, /\.navigation-more-menu\s*\{[^}]*width:\s*min\(208px,\s*100%\);[^}]*max-width:\s*100%;/);
});

test('Trap #6a 断点浮层锚点钳位 + IdeAttachPopover 自动 ensureSession + SearchEverywhere 导航前后命令', async () => {
  // 1) 矮编辑器 (height <= 260) 与窄编辑器 (width <= 330) 下断点浮层锚点严格钳位
  const shortHost = { top: 100, left: 50, width: 280, height: 200 };
  const bottomClick = { bottom: 286, left: 260 };
  const clamped = resolveBreakpointPopoverAnchor(shortHost, bottomClick);
  assert.equal(clamped.top, 16, '200px 矮编辑器底部点击应钳位至 top=16，避免被 overflow:hidden 裁切');
  assert.equal(clamped.left, 16, '280px 窄编辑器右侧点击应钳位至 left=16，避免向右裁切');

  const tallHost = { top: 0, left: 0, width: 900, height: 600 };
  const normalClick = { bottom: 120, left: 40 };
  const normal = resolveBreakpointPopoverAnchor(tallHost, normalClick);
  assert.equal(normal.top, 124);
  assert.equal(normal.left, 60);

  // 2) IdeAttachPopover 空会话自动调用 ensureSession()
  const origEnsure = useStore.getState().ensureSession;
  let ensuredCount = 0;
  try {
    useStore.setState({
      sessionId: null,
      ensureSession: async () => { ensuredCount += 1; return 'sess-auto-created'; }
    });
    const resolved = await resolvePopoverSessionId(null);
    assert.equal(resolved, 'sess-auto-created');
    assert.equal(ensuredCount, 1);

    // 已有 sessionId 时不重复触发 ensureSession
    const existing = await resolvePopoverSessionId('sess-existing');
    assert.equal(existing, 'sess-existing');
    assert.equal(ensuredCount, 1);
  } finally {
    useStore.setState({ ensureSession: origEnsure });
  }

  // 3) SearchEverywhere 内置命令包含导航后退/前进
  useIdeStore.getState().resetIdeState();
  useIdeStore.setState({ searchModal: 'everywhere' });
  withLiveSsrStores(() => {
    const seHtml = renderToStaticMarkup(React.createElement(IdeSearchEverywhere, {
      sessionId: 'sess-1', workspace: '/ws/pilot'
    }));
    assert.match(seHtml, /导航后退（上一光标位置）/);
    assert.match(seHtml, /导航前进（下一光标位置）/);
    assert.match(seHtml, /切换当前行断点/);
  });
  useIdeStore.getState().resetIdeState();
});

test('断点交互重构与全量防回归：断点槽顺序/悬停预告/锚点/Diff同步/竞态防复活/快捷入口/失败早停', async () => {
  // 1) .cm-ide-bp-gutter 开启 renderEmptyElements: true 且紧贴 lineNumbers，.cm-ide-run-gutter 移到行号右侧，ide.css 具备悬停红点预告
  const themeTs = readFileSync(resolve(ROOT, 'src/components/ide/codemirror-theme.ts'), 'utf8');
  assert.match(themeTs, /class:\s*'cm-ide-bp-gutter'[\s\S]*?renderEmptyElements:\s*true/, '断点槽必须开启 renderEmptyElements: true');
  assert.match(themeTs, /lineNumbers\(\{\s*domEventHandlers:\s*createBreakpointGutterDomHandlers\(/, '行号槽必须绑定点击/右键断点处理器');
  const bpIdx = themeTs.indexOf('createBreakpointGutterExtension(options.breakpointHandlers)');
  const lnIdx = themeTs.indexOf('lineNumbers({ domEventHandlers: createBreakpointGutterDomHandlers(options.breakpointHandlers) })');
  const runIdx = themeTs.indexOf('createGutterRunExtension(options.onGutterRun)');
  assert.ok(bpIdx > 0 && lnIdx > bpIdx && runIdx > lnIdx, '.cm-ide-bp-gutter 必须紧贴 .cm-lineNumbers，.cm-ide-run-gutter 必须位于行号右侧');

  const ideCss = readFileSync(resolve(ROOT, 'src/components/ide/ide.css'), 'utf8');
  assert.match(ideCss, /\.cm-ide-bp-gutter\s*\{[^}]*width:\s*18px;/);
  assert.match(ideCss, /\.cm-ide-bp-gutter\s+\.cm-gutterElement\s*\{[^}]*cursor:\s*pointer;[^}]*position:\s*relative;/);
  assert.match(ideCss, /\.cm-ide-bp-gutter\s+\.cm-gutterElement:not\(:has\(\.ide-bp-dot\)\):hover::after\s*\{[^}]*background:\s*var\(--status-danger-ink\);[^}]*opacity:\s*0\.38;/);
  assert.match(ideCss, /\.cm-lineNumbers\s+\.cm-gutterElement:hover\s*\{[^}]*color:\s*var\(--ink-primary\);/);

  // 2) BUG-3: targetRect 高度异常（点到容器而非单行）时按 pointer.clientY 精确定位，不掉到屏幕底部
  const tallHost = { top: 100, left: 40, width: 900, height: 600 };
  const containerTarget = { top: 100, bottom: 700, left: 40, height: 600 };
  const byPointer = resolveBreakpointPopoverAnchor(tallHost, containerTarget, { clientX: 52, clientY: 180 });
  assert.equal(byPointer.top, 88, 'targetRect.height > 48 时应回退使用 clientY 相对 hostRect.top 精确定位');
  assert.equal(byPointer.left, 24);

  // 3) BUG-4: CodeMirrorEditor 同步 effect 包含 effectiveDiffBase 与 keymapScheme
  const editorTsx = readFileSync(resolve(ROOT, 'src/components/ide/CodeMirrorEditor.tsx'), 'utf8');
  assert.match(editorTsx, /setBreakpointsEffect\.of\(fileBreakpoints\)[\s\S]*?\[fileBreakpoints,[^\]]*effectiveDiffBase,\s*keymapScheme\]/);
  assert.match(editorTsx, /setGutterRunnablesEffect\.of\([\s\S]*?effectiveDiffBase,\s*keymapScheme\]/);
  assert.match(editorTsx, /setPausedLineEffect\.of\([\s\S]*?effectiveDiffBase,\s*keymapScheme\]/);
  assert.match(editorTsx, /setDiagnostics\([\s\S]*?effectiveDiffBase,\s*keymapScheme\]/);

  // 4) UX-5: DebugBreakpointsPane 包含 #ide-debug-toggle-current-bp，IdeEditorChrome 包含 #ide-menu-toggle-bp，全局快捷键在有文本标签时放行 Mod+F8 / F9
  const chromeTsx = readFileSync(resolve(ROOT, 'src/components/ide/IdeEditorChrome.tsx'), 'utf8');
  assert.match(chromeTsx, /id="ide-menu-toggle-bp"/);
  assert.equal(matchIdeGlobalShortcut({ key: 'F8', metaKey: true }, { keymap: 'jetbrains', platform: 'MacIntel', hasActiveTextTab: true }), 'toggle-breakpoint');
  assert.equal(matchIdeGlobalShortcut({ key: 'F9' }, { keymap: 'vscode', platform: 'Win32', hasActiveTextTab: true }), 'toggle-breakpoint');
  assert.equal(matchIdeGlobalShortcut({ key: 'F9' }, { keymap: 'vscode', platform: 'Win32', hasActiveTextTab: false }), null);

  withLiveSsrStores(() => {
    const emptyBpHtml = renderToStaticMarkup(React.createElement(DebugBreakpointsPane, {
      sessionId: 'sess-1', allBreakpoints: [], onJumpToFile: () => {}
    }));
    assert.match(emptyBpHtml, /id="ide-debug-toggle-current-bp"/);
    assert.match(emptyBpHtml, /点击编辑器行号或左侧断点槽即可设置\/取消断点/);
    const filledBpHtml = renderToStaticMarkup(React.createElement(DebugBreakpointsPane, {
      sessionId: 'sess-1', allBreakpoints: [{ path: 'src/App.java', line: 12, enabled: true }], onJumpToFile: () => {}
    }));
    assert.match(filledBpHtml, /id="ide-debug-toggle-current-bp"/);
  });

  // 5) BUG-6: syncActiveDebugBreakpoints 过期响应不得复活已删除断点；attachDebugSession 携带 initialBreakpoints 且未变更时跳过冗余同步
  const prevFetch = fetchHandler;
  try {
    useIdeStore.getState().resetIdeState();
    useIdeStore.setState({ activeDebugId: 'dbg-race' });
    let resolveSlowSync = null;
    let syncCallCount = 0;
    fetchHandler = async (url, init = {}) => {
      if (url.includes('/breakpoints')) {
        syncCallCount += 1;
        const parsed = JSON.parse(init.body || '{}');
        if (parsed.breakpoints?.length === 1) {
          return await new Promise((resolve) => {
            resolveSlowSync = () => resolve(jsonResponse([{ path: 'src/App.java', line: 15, verified: true }]));
          });
        }
        return jsonResponse([]);
      }
      if (url.includes('/debug/attach')) {
        return jsonResponse({ debugId: 'dbg-attached', runtime: 'java', state: 'running', port: 5005 });
      }
      return jsonResponse({});
    };

    useIdeStore.getState().toggleBreakpoint('src/App.java', 15, { sessionId: 'sess-1' });
    assert.equal(useIdeStore.getState().breakpoints['src/App.java']?.length, 1);
    // 在首次同步未返回前用户立即删除断点
    useIdeStore.getState().toggleBreakpoint('src/App.java', 15, { sessionId: 'sess-1' });
    assert.equal(useIdeStore.getState().breakpoints['src/App.java'], undefined);
    // 慢响应晚到，必须被序号守卫丢弃，不能复活已删断点
    resolveSlowSync?.();
    await new Promise((r) => setTimeout(r, 20));
    assert.equal(useIdeStore.getState().breakpoints['src/App.java'], undefined, '过期 syncBreakpoints 响应不得复活用户已删除的断点');

    // attachDebugSession 已携带 initialBreakpoints 且期间未变更，应跳过紧跟的冗余 syncActiveDebugBreakpoints
    useIdeStore.getState().toggleBreakpoint('src/App.java', 20);
    syncCallCount = 0;
    await useIdeStore.getState().attachDebugSession('sess-1', {
      kind: 'java_jdi',
      port: 5005,
      breakpoints: [{ path: 'src/App.java', line: 20, enabled: true }]
    });
    assert.equal(syncCallCount, 0, 'attachDebug 已携带 initialBreakpoints 且未变更时不应重复触发 syncActiveDebugBreakpoints');
  } finally {
    fetchHandler = prevFetch;
    useIdeStore.getState().resetIdeState();
  }

  // 6) IdeRunBar 异常退出早停检测
  assert.deepEqual(
    findFailedRunExit([{ taskId: 't-1', status: 'FAILED', exitCode: 1 }], [], 't-1', 'cfg-1'),
    { status: 'failed', exitCode: 1 }
  );
  assert.equal(findFailedRunExit([{ taskId: 't-1', status: 'EXITED', exitCode: 0 }], [], 't-1', 'cfg-1'), null);
  assert.equal(findFailedRunExit([{ taskId: 't-1', status: 'RUNNING', exitCode: null }], [], 't-1', 'cfg-1'), null);
});
