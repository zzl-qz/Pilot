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

let fetchCalls = [];
let fetchHandler = async (url) => {
  if (url.includes('/diff')) {
    return jsonResponse({ gitRepository: true, files: [{ path: 'src/app.ts', status: 'M', added: 3, removed: 1 }] });
  }
  if (url.includes('/file?')) {
    return jsonResponse({
      path: 'src/app.ts',
      content: 'export const x = 1;\n',
      sha256: 'sha-1',
      binary: false,
      truncated: false,
      kind: 'text',
      mimeType: 'text/plain',
      size: 20
    });
  }
  return jsonResponse({});
};

globalThis.localStorage = mockStorage;
globalThis.sessionStorage = mockStorage;
globalThis.fetch = async (input, init = {}) => {
  const url = typeof input === 'string' ? input : input instanceof URL ? input.toString() : input.url;
  fetchCalls.push({ url, method: (init.method || 'GET').toUpperCase() });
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
const {
  isInspectorTabVisible,
  isInspectorVisible,
  navigateToDiff,
  navigateToFile,
  navigateToIdeOrInspector,
  setWorkbenchIdeMode,
  toggleReviewSurface
} = await import('../src/lib/navigation.js');
const { WorkbenchTopbar } = await import('../src/components/shell/WorkbenchTopbar.js');

function withLiveSsrStores(fn) {
  const orig = React.useSyncExternalStore;
  React.useSyncExternalStore = (subscribe, getSnapshot) => orig(subscribe, getSnapshot, getSnapshot);
  try {
    return fn();
  } finally {
    React.useSyncExternalStore = orig;
  }
}

function resetStores(overrides = {}) {
  storageMap.clear();
  fetchCalls = [];
  useIdeStore.getState().resetIdeState();
  useStore.setState({
    sessionId: 'sess-nav-1',
    sessionEpoch: 1,
    sessionTitle: '重构路由与界面',
    workspace: '/repo/pilot',
    draftSession: null,
    changeReport: null,
    changesState: '',
    commandTasks: [],
    ui: {
      ...initialUi(),
      sidebarOpen: true,
      inspectorOpen: false,
      inspectorTab: 'changes',
      ideMode: false
    },
    ...overrides
  });
}

test('navigateToFile 与 openPreview：IDE 模式留在 IDE 编辑器，工作台模式打开 Inspector 预览', async () => {
  resetStores();
  setWorkbenchIdeMode(true);
  assert.equal(useStore.getState().ui.ideMode, true);
  assert.equal(useStore.getState().ui.sidebarOpen, false);

  await navigateToFile('src/app.ts', { line: 12, column: 4 });
  assert.equal(useStore.getState().ui.ideMode, true, 'IDE 模式打开文件不得退出 IDE');
  assert.equal(useStore.getState().ui.inspectorOpen, false);
  assert.equal(useIdeStore.getState().activeTabPath, 'src/app.ts');
  assert.equal(useIdeStore.getState().tabs[0]?.cursorLine, 12);
  assert.equal(useIdeStore.getState().tabs[0]?.cursorCol, 4);

  // 直接调用旧入口 openPreview 在 IDE 模式下也应走 IDE 编辑器且不踢回工作台
  await useStore.getState().openPreview('src/legacy.ts', 7);
  assert.equal(useStore.getState().ui.ideMode, true, '旧入口 openPreview 在 IDE 模式下不得踢出 IDE');
  assert.equal(useIdeStore.getState().activeTabPath, 'src/legacy.ts');
  assert.equal(useIdeStore.getState().tabs.find((t) => t.path === 'src/legacy.ts')?.cursorLine, 7);

  // 切回工作台模式后打开文件正常进入 Inspector preview
  setWorkbenchIdeMode(false);
  assert.equal(useStore.getState().ui.ideMode, false);
  assert.equal(useStore.getState().ui.sidebarOpen, true, '退出 IDE 时恢复侧栏记忆状态');

  await navigateToFile('src/app.ts', { line: 9 });
  assert.equal(useStore.getState().ui.ideMode, false);
  assert.equal(useStore.getState().ui.inspectorOpen, true);
  assert.equal(useStore.getState().ui.inspectorTab, 'preview');
  assert.equal(useStore.getState().ui.previewPath, 'src/app.ts');
  assert.equal(useStore.getState()._previewLine, 9);
});

test('navigateToDiff 与 toggleReviewSurface：IDE 模式展开左栏 changes + split 对比且不退出 IDE', async () => {
  resetStores();
  setWorkbenchIdeMode(true);
  useIdeStore.getState().setLeftSidebarCollapsed(true);
  useIdeStore.getState().setLeftSidebarTab('files');

  // 1) 无路径：展开左栏 changes 并加载变更
  await navigateToDiff();
  assert.equal(useStore.getState().ui.ideMode, true);
  assert.equal(useIdeStore.getState().leftSidebarCollapsed, false);
  assert.equal(useIdeStore.getState().leftSidebarTab, 'changes');
  assert.equal(useIdeStore.getState().activeTabPath, null);
  assert.ok(fetchCalls.some((c) => c.url.includes('/diff')), '应触发 loadChanges');

  // 2) 带路径：切 split 对比视图并留在 IDE 模式
  await navigateToDiff('src/app.ts', { runId: 'run-42' });
  assert.equal(useStore.getState().ui.ideMode, true);
  assert.equal(useIdeStore.getState().activeTabPath, 'src/app.ts');
  assert.equal(useIdeStore.getState().tabs[0]?.diffMode, 'split');

  // 3) toggleReviewSurface：已在 changes 展开时切回 files，再次触发切回 changes
  toggleReviewSurface();
  assert.equal(useStore.getState().ui.ideMode, true);
  assert.equal(useIdeStore.getState().leftSidebarTab, 'files');

  toggleReviewSurface();
  assert.equal(useStore.getState().ui.ideMode, true);
  assert.equal(useIdeStore.getState().leftSidebarCollapsed, false);
  assert.equal(useIdeStore.getState().leftSidebarTab, 'changes');

  // 4) 工作台模式下 navigateToDiff 打开 Inspector changes 并定位 runId / changeView
  setWorkbenchIdeMode(false);
  await navigateToDiff('src/app.ts', { runId: 'run-99' });
  assert.equal(useStore.getState().ui.ideMode, false);
  assert.equal(useStore.getState().ui.inspectorOpen, true);
  assert.equal(useStore.getState().ui.inspectorTab, 'changes');
  assert.equal(useStore.getState().ui.changeView, 'src/app.ts');
  assert.equal(useStore.getState().ui.reviewRunId, 'run-99');

  // 工作台模式下 toggleReviewSurface 关闭已展开的 Inspector
  toggleReviewSurface();
  assert.equal(useStore.getState().ui.inspectorOpen, false);
});

test('navigateToIdeOrInspector：IDE 内建能力留守 IDE，工作台独有面板规范切出并恢复侧栏', () => {
  resetStores();
  setWorkbenchIdeMode(true);
  useIdeStore.getState().setLeftSidebarCollapsed(true);

  navigateToIdeOrInspector('files');
  assert.equal(useStore.getState().ui.ideMode, true);
  assert.equal(useIdeStore.getState().leftSidebarCollapsed, false);
  assert.equal(useIdeStore.getState().leftSidebarTab, 'files');

  navigateToIdeOrInspector('terminal');
  assert.equal(useStore.getState().ui.ideMode, true);
  assert.equal(useIdeStore.getState().bottomDockOpen, true);
  assert.equal(useIdeStore.getState().bottomDockTab, 'terminal');

  // 无运行任务时 commands 回落到 terminal
  navigateToIdeOrInspector('commands');
  assert.equal(useStore.getState().ui.ideMode, true);
  assert.equal(useIdeStore.getState().bottomDockTab, 'terminal');

  // 有命令任务时 commands 打开 run 底栏
  useStore.setState({ commandTasks: [{ taskId: 't1', command: 'npm test', status: 'RUNNING' }] });
  navigateToIdeOrInspector('commands');
  assert.equal(useStore.getState().ui.ideMode, true);
  assert.equal(useIdeStore.getState().bottomDockOpen, true);
  assert.equal(useIdeStore.getState().bottomDockTab, 'run');

  // 工作台独有面板（browser / agents / products / chat）：通过 setWorkbenchIdeMode(false) 规范切出
  for (const panel of ['browser', 'agents', 'products', 'chat']) {
    useStore.getState().setUi({ ideMode: false, sidebarOpen: true, inspectorOpen: false });
    setWorkbenchIdeMode(true);
    assert.equal(useStore.getState().ui.sidebarOpen, false);

    navigateToIdeOrInspector(panel);
    assert.equal(useStore.getState().ui.ideMode, false, `${panel} 应规范退出 IDE 模式`);
    assert.equal(useStore.getState().ui.sidebarOpen, true, `${panel} 退出 IDE 时应恢复 sidebarOpenBeforeIde`);
    assert.equal(useStore.getState().ui.inspectorOpen, true);
    assert.equal(useStore.getState().ui.inspectorTab, panel);
  }
});

test('isInspectorVisible / isInspectorTabVisible 守卫与 WorkbenchTopbar IDE 态去重及审阅按钮状态', () => {
  assert.equal(isInspectorVisible({ inspectorOpen: true, ideMode: true }), false);
  assert.equal(isInspectorVisible({ inspectorOpen: true, ideMode: false }), true);
  assert.equal(isInspectorTabVisible({ inspectorOpen: true, ideMode: true, inspectorTab: 'browser' }, 'browser'), false);
  assert.equal(isInspectorTabVisible({ inspectorOpen: true, ideMode: false, inspectorTab: 'browser' }, 'browser'), true);

  resetStores({
    ui: {
      ...initialUi(),
      ideMode: true,
      inspectorOpen: true,
      inspectorTab: 'changes'
    }
  });
  useIdeStore.setState({ leftSidebarTab: 'files', leftSidebarCollapsed: false, activeTabPath: null });

  const noFileHtml = withLiveSsrStores(() => renderToStaticMarkup(
    React.createElement(WorkbenchTopbar, {
      narrowViewport: false,
      viewportWidth: 1440,
      workspaceOpen: false,
      onOpenWorkspace: () => {}
    })
  ));
  assert.match(noFileHtml, /id="crumb-title"/, '必须保留 #crumb-title');
  assert.doesNotMatch(noFileHtml, /重构路由与界面/, 'IDE 模式左上角不应重复渲染右侧 Agent 顶栏已有的会话标题');
  assert.match(noFileHtml, /id="toggle-activity"[^>]*aria-pressed="false"/, 'IDE 模式左栏不在 changes 时审阅按钮不应受陈旧 inspectorOpen 误点亮');

  useIdeStore.setState({ leftSidebarTab: 'changes', leftSidebarCollapsed: false, activeTabPath: 'src/lib/navigation.ts' });
  const withFileHtml = withLiveSsrStores(() => renderToStaticMarkup(
    React.createElement(WorkbenchTopbar, {
      narrowViewport: false,
      viewportWidth: 1440,
      workspaceOpen: false,
      onOpenWorkspace: () => {}
    })
  ));
  assert.match(withFileHtml, /id="crumb-title"[^>]*>navigation\.ts</, 'IDE 模式有打开文件时 #crumb-title 展示当前文件名');
  assert.match(withFileHtml, /id="toggle-activity"[^>]*aria-pressed="true"/, 'IDE 模式左栏展开 changes 时审阅按钮高亮');
});

test('样式精修与护栏回归：Agent 单标签不撑满 100%、Editor 关闭按钮 min-height 18px、390px 面板排版收紧、IDE 文件 <= 600 行', () => {
  const agentHeaderCss = readFileSync(resolve(ROOT, 'src/components/ide/ide-agent-header.css'), 'utf8');
  const ideCss = readFileSync(resolve(ROOT, 'src/components/ide/ide.css'), 'utf8');
  const topSpecCss = readFileSync(resolve(ROOT, 'src/components/ide/ide-top-spec.css'), 'utf8');
  const ideWsCss = readFileSync(resolve(ROOT, 'src/components/ide/ide-workspace.css'), 'utf8');
  const threadCss = readFileSync(resolve(ROOT, 'src/components/thread/thread-layout.css'), 'utf8');
  const outcomeCss = readFileSync(resolve(ROOT, 'src/components/thread/outcome-plan.css'), 'utf8');

  // Agent Tab 不再 100% 撑满，与右侧 24px 按钮等高，且隐藏关闭按钮零死宽
  assert.doesNotMatch(agentHeaderCss, /\.ide-agent-tabs\.is-single\s+\.ide-agent-tab\s*\{[^}]*max-width:\s*100%/);
  assert.match(agentHeaderCss, /\.ide-agent-tab\s*\{[\s\S]*?flex:\s*0 1 auto;[\s\S]*?max-width:\s*184px;[\s\S]*?height:\s*var\(--control-xs\);/);
  assert.match(agentHeaderCss, /\.ide-agent-tab-close\.pilot-icon-btn\s*\{[\s\S]*?width:\s*0;[\s\S]*?min-width:\s*0;/);

  // Editor Tab Bar 与左栏头统一 32px，关闭按钮 min-height: 18px，最大宽度 196px
  assert.match(ideCss, /\.ide-tabbar\s*\{[\s\S]*?height:\s*32px;[\s\S]*?box-sizing:\s*border-box;/);
  assert.match(ideWsCss, /\.ide-sidebar-head\s*\{[\s\S]*?height:\s*32px;[\s\S]*?min-height:\s*32px;/);
  assert.match(topSpecCss, /\.ide-tab-btn\.pilot-btn[\s\S]*?height:\s*100%;[\s\S]*?min-height:\s*0;[\s\S]*?max-width:\s*196px;/);
  assert.match(topSpecCss, /\.ide-tab-close\.pilot-icon-btn\s*\{[\s\S]*?height:\s*18px;[\s\S]*?min-height:\s*18px;[\s\S]*?opacity:\s*0;/);

  // 390px Agent 面板去除 48px 左侧留白并收紧排版
  assert.match(threadCss, /\.stage\.is-ide-mode\s*>\s*\.thread-pane\.is-ide-agent-pane\s+\.conversation-thread\s*>\s*:is\(\.thread,\s*\.thread-bottom-dock,\s*\.thread\.is-empty\)\s*\{\s*padding-inline:\s*var\(--space-3\);/);
  assert.match(threadCss, /\.stage\.is-ide-mode\s*>\s*\.thread-pane\.is-ide-agent-pane\s+\.conversation-empty\s+\.empty-title\s*\{[\s\S]*?font-size:\s*18px;/);
  assert.match(outcomeCss, /\.stage\.is-ide-mode\s*>\s*\.thread-pane\.is-ide-agent-pane\s+\.conversation-thread\s+\.turn-stats-detail\s+\.turn-stats\s*\{[\s\S]*?grid-template-columns:\s*repeat\(2,\s*minmax\(0,\s*1fr\)\);/);

  // 全部 IDE 改动文件严格 <= 600 行
  for (const rel of [
    'src/components/ide/ide-agent-header.css',
    'src/components/ide/IdeAgentHeader.tsx',
    'src/components/ide/IdeTabBar.tsx',
    'src/components/ide/ide.css',
    'src/components/ide/ide-top-spec.css',
    'src/components/ide/ide-workspace.css'
  ]) {
    const lines = readFileSync(resolve(ROOT, rel), 'utf8').split('\n').length - 1;
    assert.ok(lines <= 600, `${rel} 超出 600 行限制（当前 ${lines} 行）`);
  }
});
