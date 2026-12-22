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

globalThis.localStorage = mockStorage;
globalThis.sessionStorage = mockStorage;
globalThis.fetch = async () => new Response('{}', { status: 200, headers: { 'Content-Type': 'application/json' } });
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
const {
  DRAFT_AGENT_TAB_ID,
  IDE_AGENT_TABS_STORAGE_KEY,
  MAX_AGENT_TABS_PER_WORKSPACE,
  MAX_AGENT_TAB_WORKSPACES,
  closeAgentTab,
  filterHistorySessions,
  findReusableBlankTabId,
  hasBackgroundActivity,
  isAlreadyBlankAgentSession,
  normalizeAgentWorkspaceKey,
  readAgentTabs,
  syncOpenTabsWithActive,
  writeAgentTabs
} = await import('../src/lib/ide/ide-agent-tabs.js');
const { resolveWorkbenchIdeShortcut } = await import('../src/components/shell/useWorkbenchShell.js');
const { toggleOrFocusIdeAgentPane, triggerIdeAgentNewSession } = await import('../src/components/ide/ide-agent-actions.js');
const { IdeAgentHeader } = await import('../src/components/ide/IdeAgentHeader.js');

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

test('Design system & hygiene guard across IDE Agent Header and Session Status modules', () => {
  const tsFiles = [
    'src/lib/ide/ide-agent-tabs.ts',
    'src/components/session/SessionStatusGlyph.tsx',
    'src/components/ide/ide-agent-actions.ts',
    'src/components/ide/IdeAgentHeader.tsx',
    'src/components/ide/IdeSessionHistoryPopover.tsx'
  ];
  const cssFiles = [
    'src/components/session/session-status.css',
    'src/components/ide/ide-agent-header.css',
    'src/components/ide/ide-workspace.css'
  ];

  for (const rel of [...tsFiles, ...cssFiles]) {
    const raw = readFileSync(resolve(ROOT, rel), 'utf8');
    const lines = raw.split('\n').length - 1;
    assert.ok(lines <= 600, `${rel} exceeds 600 lines (${lines})`);
    assert.equal(/!important\b/i.test(raw), false, `${rel} must not contain !important`);
    assert.equal(/from\s+['"]@astryxdesign\/core['"]/.test(raw), false, `${rel} must not import root @astryxdesign/core`);
  }

  for (const rel of tsFiles.filter((f) => f.endsWith('.tsx'))) {
    const clean = readFileSync(resolve(ROOT, rel), 'utf8')
      .replace(/\/\*[\s\S]*?\*\//g, '')
      .replace(/^\s*\/\/.*$/gm, '');
    assert.equal(/<button\b/i.test(clean), false, `${rel} must not contain bare <button>`);
    assert.equal(
      /role=['"](?:tab|option|menuitem|treeitem|radio)['"][^>]*\bactive=/.test(clean),
      false,
      `${rel} must not pair role=tab/option/menuitem with active=`
    );
  }

  for (const rel of cssFiles) {
    const clean = readFileSync(resolve(ROOT, rel), 'utf8').replace(/\/\*[\s\S]*?\*\//g, '');
    assert.equal((clean.match(/\{/g) || []).length, (clean.match(/\}/g) || []).length, `${rel} has unbalanced braces`);
    assert.equal(/#[0-9a-f]{3,8}\b/i.test(clean), false, `${rel} must not contain hardcoded hex colors`);
    assert.equal(/\b(?:rgb|rgba|hsl|hsla)\s*\(/i.test(clean), false, `${rel} must not contain rgb/hsl colors`);
    assert.equal(/backdrop-filter\s*:\s*(?!none\b)/i.test(clean), false, `${rel} must not use backdrop-filter blur`);
    assert.equal(/(?:linear|radial|conic)-gradient\s*\(/i.test(clean), false, `${rel} must not use gradients`);
    for (const m of clean.matchAll(/font-size\s*:\s*([0-9.]+)px/gi)) {
      assert.ok(Number(m[1]) >= 11, `${rel} has font-size ${m[1]}px < 11px`);
    }
    for (const m of clean.matchAll(/var\(\s*(--[a-z0-9-]+)/gi)) {
      assert.equal(LEGACY_CSS_VARS.has(m[1]), false, `${rel} must not reference legacy token ${m[1]}`);
    }
  }

  // P0 回归护栏：IDE 模式下 .app 必须使用单列 minmax(0, 1fr) + .main grid-column: 1，防止 <= 960px 主区塌陷为 0px
  const ideWsCss = readFileSync(resolve(ROOT, 'src/components/ide/ide-workspace.css'), 'utf8');
  assert.match(ideWsCss, /\.app\.ide-mode[\s\S]*?grid-template-columns:\s*minmax\(0,\s*1fr\);/);
  assert.match(ideWsCss, /\.app\.ide-mode\s*>\s*\.main\s*\{\s*grid-column:\s*1;\s*\}/);
  assert.doesNotMatch(ideWsCss, /\.app\.ide-mode[^{]*\{[^}]*grid-template-columns:\s*0\s+minmax/);

  // P2 回归护栏：内联 SessionMenu 向下右对齐展开 + 高度严格对齐 --control-xs + 标签横向溢出语义提示
  const sessionMenuSrc = readFileSync(resolve(ROOT, 'src/components/SessionMenu.tsx'), 'utf8');
  assert.match(sessionMenuSrc, /placement=\{isInline\s*\?\s*'below'\s*:\s*'end'\}/);
  assert.match(sessionMenuSrc, /alignment=\{isInline\s*\?\s*'end'\s*:\s*undefined\}/);
  const headerCss = readFileSync(resolve(ROOT, 'src/components/ide/ide-agent-header.css'), 'utf8');
  assert.match(headerCss, /\.session-menu-trigger--inline[\s\S]*?height:\s*var\(--control-xs\);/);
  assert.match(headerCss, /\.ide-agent-tabs\.is-overflow-left/);
  assert.match(headerCss, /\.ide-agent-tabs\.is-overflow-right/);
});

test('ide-agent-tabs: syncOpenTabsWithActive 草稿占位原地替换防重、失效清理与数量上限', () => {
  const valid = new Set(['s1', 's2', 's3']);

  // 未物化草稿态：追加 '__draft__'
  assert.deepEqual(
    syncOpenTabsWithActive(['s1'], null, true, valid),
    ['s1', DRAFT_AGENT_TAB_ID]
  );

  // IdeWorkspace 自动 ensureSession 物化草稿：原地替换 '__draft__'，不产生重复或闪烁
  assert.deepEqual(
    syncOpenTabsWithActive(['s1', DRAFT_AGENT_TAB_ID, 's2'], 's3', false, valid),
    ['s1', 's3', 's2']
  );

  // 切回已有标签时清掉残留 '__draft__'
  assert.deepEqual(
    syncOpenTabsWithActive(['s1', DRAFT_AGENT_TAB_ID], 's1', false, valid),
    ['s1']
  );

  // 自动清理已删除/已归档且非激活的失效 sessionId，但保留当前激活会话
  assert.deepEqual(
    syncOpenTabsWithActive(['deleted-1', 's1', 'archived-2', 'active-fresh'], 'active-fresh', false, valid),
    ['s1', 'active-fresh']
  );

  // 超过每工作区上限（12）时裁剪最旧非激活标签，始终保留 activeSessionId
  const manyValid = Array.from({ length: 16 }, (_, i) => `s${i + 1}`);
  const capped = syncOpenTabsWithActive(manyValid.slice(0, 12), 's13', false, manyValid);
  assert.equal(capped.length, MAX_AGENT_TABS_PER_WORKSPACE);
  assert.ok(capped.includes('s13'));
  assert.equal(capped.includes('s1'), false);
});

test('ide-agent-tabs: closeAgentTab 非激活移除 / 右邻回退 / 左邻回退 / 最后一个标签开新会话', () => {
  // 关闭非激活标签：激活项不变
  assert.deepEqual(closeAgentTab(['s1', 's2', 's3'], 's1', 's2'), {
    nextOpenIds: ['s2', 's3'],
    nextActiveId: 's2',
    shouldStartNew: false
  });

  // 关闭激活标签：优先切到右侧相邻标签
  assert.deepEqual(closeAgentTab(['s1', 's2', 's3'], 's2', 's2'), {
    nextOpenIds: ['s1', 's3'],
    nextActiveId: 's3',
    shouldStartNew: false
  });

  // 关闭最右侧激活标签：回退到左侧相邻标签
  assert.deepEqual(closeAgentTab(['s1', 's2', 's3'], 's3', 's3'), {
    nextOpenIds: ['s1', 's2'],
    nextActiveId: 's2',
    shouldStartNew: false
  });

  // 关闭最后一个标签：触发新空白会话，绝不删除历史会话
  assert.deepEqual(closeAgentTab(['s1'], 's1', 's1'), {
    nextOpenIds: [],
    nextActiveId: null,
    shouldStartNew: true
  });

  // 目标不在列表中：无副作用
  assert.deepEqual(closeAgentTab(['s1'], 'missing', 's1'), {
    nextOpenIds: ['s1'],
    nextActiveId: 's1',
    shouldStartNew: false
  });
});

test('ide-agent-tabs: 跨平台工作区路径标准化、隔离持久化、损坏容错与 20 工作区 LRU 上限', () => {
  storageMap.clear();
  assert.equal(normalizeAgentWorkspaceKey('C:\\Users\\Dev\\Pilot\\'), 'c:/users/dev/pilot');
  assert.equal(normalizeAgentWorkspaceKey('c:/users/dev/pilot'), 'c:/users/dev/pilot');
  assert.equal(normalizeAgentWorkspaceKey('/Users/smt/Desktop/pilot///'), '/Users/smt/Desktop/pilot');
  assert.equal(normalizeAgentWorkspaceKey('/Users/smt/Desktop/Pilot'), '/Users/smt/Desktop/Pilot');

  writeAgentTabs('C:\\Repo\\Alpha\\', ['a1', DRAFT_AGENT_TAB_ID, 'a2', 'a1'], mockStorage, 100);
  writeAgentTabs('/repo/beta/', ['b1'], mockStorage, 200);

  // 同项目 Windows 大小写与斜杠变体命中同一持久化桶，且过滤 __draft__ 与去重
  assert.deepEqual(readAgentTabs('c:/repo/alpha', mockStorage), ['a1', 'a2']);
  assert.deepEqual(readAgentTabs('/repo/beta', mockStorage), ['b1']);

  // 超过 20 个工作区时淘汰最旧工作区
  storageMap.clear();
  for (let i = 0; i < MAX_AGENT_TAB_WORKSPACES + 5; i += 1) {
    writeAgentTabs(`/ws/${i}`, [`s-${i}`], mockStorage, 1000 + i);
  }
  const raw = JSON.parse(storageMap.get(IDE_AGENT_TABS_STORAGE_KEY));
  assert.equal(Object.keys(raw.workspaces).length, MAX_AGENT_TAB_WORKSPACES);
  assert.deepEqual(readAgentTabs('/ws/0', mockStorage), []);
  assert.deepEqual(readAgentTabs(`/ws/${MAX_AGENT_TAB_WORKSPACES + 4}`, mockStorage), [`s-${MAX_AGENT_TAB_WORKSPACES + 4}`]);

  // 损坏 JSON 与只读存储异常容错
  storageMap.set(IDE_AGENT_TABS_STORAGE_KEY, '{broken');
  assert.deepEqual(readAgentTabs('/ws/1', mockStorage), []);
  const throwingStorage = {
    getItem() { throw new Error('denied'); },
    setItem() { throw new Error('quota'); },
    removeItem() {}
  };
  assert.deepEqual(readAgentTabs('/ws/1', throwingStorage), []);
  assert.deepEqual(writeAgentTabs('/ws/1', ['s1'], throwingStorage), ['s1']);
});

test('ide-agent-tabs: filterHistorySessions 与 hasBackgroundActivity（含 Windows/POSIX samePath）', () => {
  const sessions = [
    { id: 'win-old', title: '修构建脚本', workspace: 'C:\\Work\\App\\', updatedAt: '2026-05-01T10:00:00Z', status: 'completed' },
    { id: 'win-pin', title: '置顶重构', workspace: 'c:/work/app', updatedAt: '2026-04-01T10:00:00Z', pinned: true, status: 'idle' },
    { id: 'win-new', title: '新增单测', workspace: 'C:\\Work\\App', updatedAt: '2026-05-02T10:00:00Z', status: 'running' },
    { id: 'win-blank', title: '空白', workspace: 'C:\\Work\\App', updatedAt: '2026-05-03T10:00:00Z', isBlank: true },
    { id: 'win-arch', title: '已归档', workspace: 'C:\\Work\\App', updatedAt: '2026-05-03T10:00:00Z', archived: true },
    { id: 'win-side', title: '侧聊', workspace: 'C:\\Work\\App', updatedAt: '2026-05-03T10:00:00Z' },
    { id: 'other-ws', title: '其他仓库任务', workspace: '/srv/other', updatedAt: '2026-05-04T10:00:00Z', status: 'running' }
  ];

  // workspace 模式：Windows 反斜杠与大小写一致，pinned 优先 + updatedAt 倒序，排除 side/archived/非激活 isBlank
  const wsFiltered = filterHistorySessions(sessions, {
    scope: 'workspace',
    workspace: 'c:/work/app/',
    sideChatIds: ['win-side'],
    activeSessionId: 'win-old'
  });
  assert.deepEqual(wsFiltered.map((s) => s.id), ['win-pin', 'win-new', 'win-old']);

  // 当前激活的 isBlank 会话允许保留
  const withActiveBlank = filterHistorySessions(sessions, {
    scope: 'workspace',
    workspace: 'c:/work/app',
    sideChatIds: ['win-side'],
    activeSessionId: 'win-blank'
  });
  assert.ok(withActiveBlank.some((s) => s.id === 'win-blank'));

  // all 模式 + 大小写不敏感标题/路径搜索
  assert.deepEqual(
    filterHistorySessions(sessions, { scope: 'all', workspace: 'c:/work/app', query: 'OTHER', sideChatIds: ['win-side'] }).map((s) => s.id),
    ['other-ws']
  );

  // hasBackgroundActivity：仅检测当前工作区未在打开标签中的活跃/待审批/待选择会话
  assert.equal(
    hasBackgroundActivity(sessions, ['win-old'], 'win-old', 'c:/work/app', [], []),
    true,
    'win-new 正在运行且未在打开标签中，应亮起历史提示点'
  );
  assert.equal(
    hasBackgroundActivity(sessions, ['win-old', 'win-new'], 'win-old', 'c:/work/app', [], []),
    false,
    'win-new 已在打开标签中，other-ws 属于别的项目，历史提示点应熄灭'
  );
  assert.equal(
    hasBackgroundActivity(sessions, ['win-new'], 'win-new', 'c:/work/app', ['win-pin'], []),
    true,
    '同项目未打开标签存在待审批，应亮起提示点'
  );
  assert.equal(
    hasBackgroundActivity(sessions, ['win-new'], 'win-new', 'c:/work/app', [], ['win-old']),
    true,
    '同项目未打开标签存在待提问，应亮起提示点'
  );

  // isAlreadyBlankAgentSession
  assert.equal(isAlreadyBlankAgentSession({
    sessionId: null, draftSession: { workspace: '/a' }, sessions: [], threadRowsCount: 0, hasRun: false, running: false
  }), true);
  assert.equal(isAlreadyBlankAgentSession({
    sessionId: 'b1', draftSession: null, sessions: [{ id: 'b1', isBlank: true }], threadRowsCount: 0, hasRun: false, running: false
  }), true);
  assert.equal(isAlreadyBlankAgentSession({
    sessionId: 'b1', draftSession: null, sessions: [{ id: 'b1', isBlank: true }], threadRowsCount: 1, hasRun: true, running: false
  }), false);
});

test('IdeAgentHeader SSR 渲染：单标签、多标签、状态图标、动作按钮 ID 与历史浮层 data-workbench-menu-open', () => {
  storageMap.clear();
  const baseUi = initialUi();
  assert.equal(baseUi.ideAgentOpen, true);
  assert.equal(baseUi.ideAgentHistoryOpen, false);

  // 1) 单标签 + 历史浮层关闭
  useStore.setState({
    sessionId: 's1',
    sessionTitle: '修复认证令牌刷新',
    workspace: '/repo/pilot',
    currentProjectId: 'p1',
    draftSession: null,
    running: true,
    sessions: [
      { id: 's1', title: '修复认证令牌刷新', workspace: '/repo/pilot', status: 'running', updatedAt: '2026-05-05T10:00:00Z' },
      { id: 's2', title: '优化构建脚本', workspace: '/repo/pilot', status: 'running', updatedAt: '2026-05-05T09:00:00Z' }
    ],
    sideChats: { items: [], activeId: null },
    globalPendingApprovals: [],
    globalPendingQuestions: [],
    pendingApprovals: {},
    pendingQuestions: {},
    ui: { ...baseUi, ideMode: true, ideAgentOpen: true, ideAgentHistoryOpen: false }
  });

  const singleHtml = withLiveSsrStores(() => renderToStaticMarkup(React.createElement(IdeAgentHeader)));
  assert.match(singleHtml, /id="ide-agent-header"/);
  assert.match(singleHtml, /ide-agent-tabs is-single/);
  assert.match(singleHtml, /修复认证令牌刷新/);
  assert.match(singleHtml, /session-status-glyph is-running tone-info/);
  assert.match(singleHtml, /id="ide-agent-new-session"/);
  assert.match(singleHtml, /id="ide-agent-history-btn"/);
  assert.match(singleHtml, /has-activity/, '后台同项目有未打开的 running 会话，历史按钮应带 has-activity');
  assert.match(singleHtml, /id="ide-agent-session-menu"/);
  assert.match(singleHtml, /id="ide-agent-close-btn"/);
  assert.doesNotMatch(singleHtml, /id="ide-agent-history-popover"/);

  // 2) 多标签 + 历史浮层展开（含 data-workbench-menu-open="true"）
  writeAgentTabs('/repo/pilot', ['s1', 's2'], mockStorage);
  useStore.setState({
    running: false,
    globalPendingApprovals: [{ callId: 'c1', sessionId: 's2', toolName: 'run_command', sessionTitle: '优化构建脚本' }],
    ui: { ...baseUi, ideMode: true, ideAgentOpen: true, ideAgentHistoryOpen: true }
  });

  const multiHtml = withLiveSsrStores(() => renderToStaticMarkup(React.createElement(IdeAgentHeader)));
  assert.doesNotMatch(multiHtml, /ide-agent-tabs is-single/);
  assert.match(multiHtml, /data-agent-tab-id="s1"/);
  assert.match(multiHtml, /data-agent-tab-id="s2"/);
  assert.match(multiHtml, /session-status-glyph is-approval tone-danger/);
  assert.match(multiHtml, /id="ide-agent-history-popover"/);
  assert.match(multiHtml, /data-workbench-menu-open="true"/);
  assert.match(multiHtml, /id="ide-history-open-sidebar"/);
  assert.match(multiHtml, /打开完整会话列表/);

  // 3) P1-2a & P1-2b 回归：已物化的单空白会话始终显示「新会话」（不跳变为「未命名会话」），且不渲染关闭按钮
  storageMap.clear();
  useStore.setState({
    sessionId: 'blank-1',
    sessionTitle: '未命名会话',
    workspace: '/repo/pilot',
    draftSession: null,
    running: false,
    hasRun: false,
    sessions: [
      { id: 'blank-1', title: '未命名会话', workspace: '/repo/pilot', isBlank: true, status: 'idle' }
    ],
    globalPendingApprovals: [],
    globalPendingQuestions: [],
    ui: { ...baseUi, ideMode: true, ideAgentOpen: true, ideAgentHistoryOpen: false }
  });
  const singleBlankHtml = withLiveSsrStores(() => renderToStaticMarkup(React.createElement(IdeAgentHeader)));
  assert.match(singleBlankHtml, /<span class="ide-agent-tab-title">新会话<\/span>/, '物化的空白会话激活时仍应稳定显示「新会话」');
  assert.doesNotMatch(singleBlankHtml, /<span class="ide-agent-tab-title">未命名会话<\/span>/, '不得在激活态跳变成「未命名会话」');
  assert.doesNotMatch(singleBlankHtml, /ide-agent-tab-close/, '单空白标签不得显示关闭按钮防无限建空壳');
});

test('跨平台快捷键解析与冲突 / IME / AltGraph / Repeat 守卫及状态联动', () => {
  // Mod+Shift+L：仅 IDE 模式生效（macOS / Win / Linux）
  assert.equal(
    resolveWorkbenchIdeShortcut({ key: 'L', code: 'KeyL', metaKey: true, shiftKey: true }, { ideMode: true, keymap: 'jetbrains', insideCodeEditor: true, platform: 'MacIntel' }),
    'ide-toggle-agent-pane'
  );
  assert.equal(
    resolveWorkbenchIdeShortcut({ key: 'l', code: 'KeyL', ctrlKey: true, shiftKey: true }, { ideMode: true, keymap: 'vscode', insideCodeEditor: false, platform: 'Win32' }),
    'ide-toggle-agent-pane'
  );
  assert.equal(
    resolveWorkbenchIdeShortcut({ key: 'L', code: 'KeyL', ctrlKey: true, shiftKey: true }, { ideMode: false, keymap: 'vscode', insideCodeEditor: false, platform: 'Linux x86_64' }),
    null
  );

  // Mod+Alt+L：使用 event.code 匹配（兼容 macOS ⌥ 输出非 ASCII 字符 '¬'）
  assert.equal(
    resolveWorkbenchIdeShortcut({ key: '¬', code: 'KeyL', metaKey: true, altKey: true }, { ideMode: true, keymap: 'jetbrains', insideCodeEditor: true, platform: 'MacIntel' }),
    'ide-toggle-agent-history'
  );
  assert.equal(
    resolveWorkbenchIdeShortcut({ key: 'l', code: 'KeyL', ctrlKey: true, altKey: true }, { ideMode: true, keymap: 'vscode', insideCodeEditor: false, platform: 'Win32' }),
    'ide-toggle-agent-history'
  );
  assert.equal(
    resolveWorkbenchIdeShortcut({ key: 'l', code: 'KeyL', ctrlKey: true, altKey: true }, { ideMode: false, keymap: 'vscode', insideCodeEditor: false, platform: 'Win32' }),
    null
  );

  // Mod+N 与浏览器安全兜底 Alt+Shift+N（macOS ⌥⇧N 输出 '˜'，依赖 event.code === 'KeyN'）
  assert.equal(
    resolveWorkbenchIdeShortcut({ key: 'n', code: 'KeyN', metaKey: true }, { ideMode: true, keymap: 'jetbrains', insideCodeEditor: false, platform: 'MacIntel' }),
    'new-session'
  );
  assert.equal(
    resolveWorkbenchIdeShortcut({ key: '˜', code: 'KeyN', altKey: true, shiftKey: true }, { ideMode: true, keymap: 'jetbrains', insideCodeEditor: false, platform: 'MacIntel' }),
    'new-session'
  );
  assert.equal(
    resolveWorkbenchIdeShortcut({ key: 'N', code: 'KeyN', altKey: true, shiftKey: true }, { ideMode: false, keymap: 'vscode', insideCodeEditor: false, platform: 'Win32' }),
    'new-session'
  );

  // IME / repeat / AltGraph 一律拦截
  assert.equal(
    resolveWorkbenchIdeShortcut({ key: 'L', code: 'KeyL', metaKey: true, shiftKey: true, isComposing: true }, { ideMode: true, keymap: 'jetbrains', insideCodeEditor: false, platform: 'MacIntel' }),
    null
  );
  assert.equal(
    resolveWorkbenchIdeShortcut({ key: 'L', code: 'KeyL', metaKey: true, shiftKey: true, repeat: true }, { ideMode: true, keymap: 'jetbrains', insideCodeEditor: false, platform: 'MacIntel' }),
    null
  );
  assert.equal(
    resolveWorkbenchIdeShortcut({ key: 'l', code: 'KeyL', ctrlKey: true, altKey: true, getModifierState: (k) => k === 'AltGraph' }, { ideMode: true, keymap: 'vscode', insideCodeEditor: false, platform: 'Win32' }),
    null
  );

  // toggleOrFocusIdeAgentPane 三段手顺逻辑：收起->展开聚焦 / 展开未聚焦->聚焦 / 展开已聚焦->收起
  let focusCalls = 0;
  useStore.setState({
    composerApi: {
      focus: () => { focusCalls += 1; },
      setText: () => {},
      getText: () => '',
      appendText: () => {}
    },
    ui: { ...initialUi(), ideMode: true, ideAgentOpen: false, ideAgentHistoryOpen: false }
  });
  toggleOrFocusIdeAgentPane(false);
  assert.equal(useStore.getState().ui.ideAgentOpen, true);

  toggleOrFocusIdeAgentPane(false);
  assert.equal(useStore.getState().ui.ideAgentOpen, true);
  assert.equal(focusCalls, 1);

  toggleOrFocusIdeAgentPane(true);
  assert.equal(useStore.getState().ui.ideAgentOpen, false);

  // triggerIdeAgentNewSession：在已是空白草稿时不重复重建，只提示并展开面板
  useStore.setState({
    sessionId: null,
    draftSession: { projectId: 'p1', workspace: '/repo/pilot' },
    sessions: [],
    hasRun: false,
    running: false,
    ui: { ...initialUi(), ideMode: true, ideAgentOpen: false, ideAgentHistoryOpen: true, sidebarOpen: true }
  });
  triggerIdeAgentNewSession();
  const afterBlank = useStore.getState();
  assert.equal(afterBlank.ui.ideAgentOpen, true);
  assert.equal(afterBlank.ui.ideAgentHistoryOpen, false);
  assert.equal(afterBlank.ui.sidebarOpen, false);
  assert.equal(afterBlank.ui.notice?.text, '当前已是空白新会话');

  // P1-2c 回归：跨标签新建时若工作区已有打开的空白标签，直接复用激活而非再建新空白会话
  const blankSessions = [
    { id: 's-real', title: '已有任务', workspace: '/repo/pilot', isBlank: false },
    { id: 's-blank-open', title: '未命名会话', workspace: '/repo/pilot', isBlank: true }
  ];
  assert.equal(findReusableBlankTabId(['s-real', 's-blank-open'], blankSessions), 's-blank-open');
  assert.equal(findReusableBlankTabId(['s-real'], blankSessions), null);

  storageMap.clear();
  writeAgentTabs('/repo/pilot', ['s-real', 's-blank-open'], mockStorage);
  let activatedId = null;
  let startedNewCalls = 0;
  const origActivate = useStore.getState().activate;
  const origStartNew = useStore.getState().startNewSession;
  useStore.setState({
    sessionId: 's-real',
    workspace: '/repo/pilot',
    draftSession: null,
    sessions: blankSessions,
    hasRun: true,
    running: false,
    activate: async (id) => { activatedId = id; return true; },
    startNewSession: () => { startedNewCalls += 1; return null; },
    ui: { ...initialUi(), ideMode: true, ideAgentOpen: false, ideAgentHistoryOpen: true }
  });
  try {
    triggerIdeAgentNewSession();
    assert.equal(activatedId, 's-blank-open', '应直接复用已打开的空白标签');
    assert.equal(startedNewCalls, 0, '不应再创建第二个空白会话');
    assert.equal(useStore.getState().ui.ideAgentOpen, true);
    assert.equal(useStore.getState().ui.ideAgentHistoryOpen, false);
  } finally {
    useStore.setState({ activate: origActivate, startNewSession: origStartNew });
  }
});
