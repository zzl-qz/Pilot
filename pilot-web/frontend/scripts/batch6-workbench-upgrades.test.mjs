import test from 'node:test';
import assert from 'node:assert/strict';
import { readFile } from 'node:fs/promises';
import React from 'react';
import { renderToStaticMarkup } from 'react-dom/server';

const ROOT = new URL('../', import.meta.url);

function ensureBrowserEnv() {
  const storage = new Map();
  const mockStorage = {
    getItem: (k) => (storage.has(k) ? storage.get(k) : null),
    setItem: (k, v) => { storage.set(String(k), String(v)); },
    removeItem: (k) => { storage.delete(k); },
    clear: () => { storage.clear(); }
  };
  globalThis.localStorage = mockStorage;
  globalThis.sessionStorage = mockStorage;
  globalThis.window ??= {
    fetch: async () => new Response('{}', { status: 200 }),
    localStorage: mockStorage,
    sessionStorage: mockStorage,
    location: { origin: 'http://127.0.0.1:8080', pathname: '/', search: '', hash: '', href: 'http://127.0.0.1:8080/', reload: () => {} },
    addEventListener: () => {},
    removeEventListener: () => {},
    matchMedia: () => ({ matches: false, addEventListener: () => {}, removeEventListener: () => {} })
  };
  globalThis.document ??= { title: '', hidden: false, querySelector: () => null, addEventListener: () => {}, removeEventListener: () => {} };
  globalThis.requestAnimationFrame ??= () => 1;
  globalThis.cancelAnimationFrame ??= () => {};
}

test('diff-window 解析 hunk 头、支持单 hunk 折叠映射真实索引与大差异窗口化计算', async () => {
  const {
    parseHunkHeader,
    buildVisibleDiffEntries,
    computeDiffWindow,
    DIFF_WINDOW_THRESHOLD,
  } = await import('../src/components/inspector/changes/diff-window.js');

  assert.deepEqual(parseHunkHeader('@@ -12,8 +12,11 @@ function demo()'), {
    raw: '@@ -12,8 +12,11 @@ function demo()',
    rangeLabel: '@@ -12,8 +12,11 @@',
    contextLabel: 'function demo()',
  });
  assert.equal(parseHunkHeader('@@ -1,2 +1,2 @@').contextLabel, '');

  const lines = [
    { kind: 'hunk', text: '@@ -1,2 +1,2 @@ first()' },
    { kind: 'ctx', text: 'const a = 1;' },
    { kind: 'add', text: 'const b = 2;' },
    { kind: 'hunk', text: '@@ -20,2 +20,2 @@ second()' },
    { kind: 'del', text: 'const old = true;' },
  ];
  const entries = buildVisibleDiffEntries(lines, (item) => item.kind === 'hunk', { 0: true });
  assert.equal(entries.length, 3);
  assert.equal(entries[0].hiddenCount, 2);
  assert.equal(entries[1].sourceIndex, 3);
  assert.equal(entries[2].sourceIndex, 4);

  const small = computeDiffWindow({ total: DIFF_WINDOW_THRESHOLD, scrollTop: 500, viewportHeight: 400 });
  assert.equal(small.virtualized, false);
  assert.equal(small.start, 0);
  assert.equal(small.end, DIFF_WINDOW_THRESHOLD);

  const large = computeDiffWindow({ total: 1000, scrollTop: 2200, viewportHeight: 440, rowHeight: 22, overscan: 10 });
  assert.equal(large.virtualized, true);
  assert.equal(large.start, 90);
  assert.equal(large.end, 130);
  assert.equal(large.topSpacerPx, 90 * 22);
  assert.equal(large.bottomSpacerPx, (1000 - 130) * 22);
});

test('ErrorBoundary fallbackRender 使用 Astryx Button 渲染根错误恢复且无额外裸 <button>', async () => {
  ensureBrowserEnv();
  const { RootErrorFallback } = await import('../src/components/RootErrorFallback.tsx');
  const html = renderToStaticMarkup(
    React.createElement(RootErrorFallback, {
      error: new Error('模拟渲染崩溃'),
      reset: () => {},
      title: '工作台',
    }),
  );
  assert.match(html, /root-error-shell/);
  assert.match(html, /尝试恢复视图/);
  assert.match(html, /重新载入工作台/);
  assert.match(html, /astryx-button/);

  const fallbackSrc = await readFile(new URL('src/components/RootErrorFallback.tsx', ROOT), 'utf8');
  assert.doesNotMatch(fallbackSrc, /<button\b/);
  const mainSrc = await readFile(new URL('src/main.tsx', ROOT), 'utf8');
  const appSrc = await readFile(new URL('src/components/App.tsx', ROOT), 'utf8');
  assert.match(mainSrc, /<ErrorBoundary[^>]*fallbackRender=\{renderAppRootFallback\}/);
  assert.match(appSrc, /<ErrorBoundary[^>]*fallbackRender=\{renderRootFallback\}/);
  assert.match(appSrc, /<ConnectionBanner\s*\/>/);
});

test('ConnectionBanner 正确呈现 401 认证失效与断线重连提示，apiFetch 捕获 401 并保持 ApiError 语义', async () => {
  ensureBrowserEnv();
  const { resolveConnectionBannerModel, ConnectionBanner } = await import('../src/components/shell/ShellBanners.tsx');
  const { useStore } = await import('../src/store.js');

  assert.equal(
    resolveConnectionBannerModel({ unauthorized: '', connStatus: 'ok', connText: '已连接', syncError: '', reconnectAttempt: 0 }),
    null,
  );
  const authModel = resolveConnectionBannerModel({
    unauthorized: '令牌已过期',
    connStatus: 'error',
    connText: '重连中',
    syncError: '',
    reconnectAttempt: 2,
  });
  assert.equal(authModel?.kind, 'unauthorized');
  assert.equal(authModel?.badge, '401 未授权');

  const connModel = resolveConnectionBannerModel({
    unauthorized: '',
    connStatus: 'error',
    connText: '心跳超时，重连中',
    syncError: '',
    reconnectAttempt: 3,
  });
  assert.equal(connModel?.kind, 'error');
  assert.match(connModel?.detail || '', /第 3 次重连/);

  const saved = useStore.getState();
  const origSync = React.useSyncExternalStore;
  React.useSyncExternalStore = (subscribe, getSnapshot) => origSync(subscribe, getSnapshot, getSnapshot);
  try {
    useStore.setState({ ui: { ...saved.ui, unauthorized: '访问令牌缺失（HTTP 401）' } });
    const html = renderToStaticMarkup(React.createElement(ConnectionBanner));
    assert.match(html, /id="connection-banner"/);
    assert.match(html, /401 未授权/);
    assert.match(html, /重新认证并刷新/);
  } finally {
    React.useSyncExternalStore = origSync;
    useStore.setState(saved);
  }

  const streamsSrc = await readFile(new URL('src/store/streams.ts', ROOT), 'utf8');
  assert.match(streamsSrc, /SSE_HEARTBEAT_TIMEOUT_MS\s*=\s*45000/);
  assert.match(streamsSrc, /armHeartbeatWatchdog/);
  assert.match(streamsSrc, /stream\.heartbeat/);
});

test('Composer Alt+Enter 纠正、沙箱开关、上下文百分比/费用及排队原地编辑与建议快捷键正常工作', async () => {
  ensureBrowserEnv();
  const { shouldAltEnterSteer } = await import('../src/lib/composer-state.js');
  const { formatCompactSessionCost } = await import('../src/lib/request-usage.js');
  const { ComposerToolbar } = await import('../src/components/composer/ComposerToolbar.tsx');
  const { RequestList } = await import('../src/components/RequestUsage.tsx');
  const { MessageQueue } = await import('../src/components/MessageQueue.tsx');
  const { useStore } = await import('../src/store.js');

  assert.equal(shouldAltEnterSteer({
    key: 'Enter', altKey: true, shiftKey: false, metaKey: false, ctrlKey: false,
    running: true, hasRunId: true, hasText: true, attachmentCount: 0, editing: false,
  }), true);
  assert.equal(shouldAltEnterSteer({
    key: 'Enter', altKey: true, shiftKey: false, metaKey: false, ctrlKey: false, altGraph: true,
    running: true, hasRunId: true, hasText: true, attachmentCount: 0, editing: false,
  }), false);
  assert.equal(shouldAltEnterSteer({
    key: 'Enter', altKey: true, shiftKey: false, metaKey: false, ctrlKey: false,
    running: true, hasRunId: true, hasText: true, attachmentCount: 1, editing: false,
  }), false);

  assert.equal(
    formatCompactSessionCost({ details: { pricedRequests: 1, costs: { USD: 0.025 } } }, []),
    'USD 0.025',
  );
  assert.equal(
    formatCompactSessionCost(null, [{ id: 'r1', purpose: 'main', cost: { total: 0.015, currency: 'USD' } }]),
    'USD 0.015',
  );
  assert.equal(formatCompactSessionCost(null, []), null);

  const saved = useStore.getState();
  const origSync = React.useSyncExternalStore;
  React.useSyncExternalStore = (subscribe, getSnapshot) => origSync(subscribe, getSnapshot, getSnapshot);
  useStore.setState({
    sandboxEnabled: true,
    sandboxStatus: 'macOS Seatbelt 已就绪',
    contextStatus: { usedTokens: 4000, limitTokens: 10000 },
    runUsage: { details: { pricedRequests: 2, costs: { USD: 0.042 } } },
    queueEntries: [{ text: '下一条测试消息' }],
    ui: { ...saved.ui, queueCollapsed: false },
  });
  try {
    // 沙箱档位已从顶栏徽标迁到输入框左侧的三档选择器，这里校验该选择器默认落在“工作区内修改”
    const toolbarHtml = renderToStaticMarkup(React.createElement(ComposerToolbar, {
      sessionId: 's1', sessionEpoch: 1, workspace: '/tmp/ws', executionMode: 'act',
      submitting: false, pendingFiles: 0, voiceBusy: false, steerPending: false,
      hasDraftText: false, attachmentCount: 0,
      sendAction: { mode: 'send', stop: false, disabled: true, label: '发送任务', ariaLabel: '发送任务', title: '发送任务' },
      sendTitle: '发送任务', sendShortcut: 'Enter',
      voiceFeedbackRef: { current: null }, openContextRef: { current: null },
      onAddFiles: () => {}, onClearSuggestions: () => {}, onTriggerSlash: () => {},
      onSteer: async () => {}, onVoiceBusy: () => {}, onVoiceText: () => {},
    }));
    assert.match(toolbarHtml, /id="perm-chip"[^>]*aria-haspopup="menu"/);
    assert.match(toolbarHtml, /工作区内修改/);
    assert.match(toolbarHtml, /class="composer-context-pct tabular-nums">40%</);
    assert.match(toolbarHtml, /id="session-cost-indicator"[^>]*>USD 0\.042</);
    assert.match(toolbarHtml, /title="本轮估算费用（不含手动压缩）"/);
    const manualHtml = renderToStaticMarkup(React.createElement(RequestList, {
      reports: [{ id: 'm1', purpose: 'manual-compaction', cost: { total: 0.01 } }],
    }));
    assert.match(manualHtml, /手动压缩请求[^]*?≈ USD 0\.01/);

    const queueHtml = renderToStaticMarkup(React.createElement(MessageQueue));
    assert.match(queueHtml, /class="[^"]*queue-edit"/);
    assert.match(queueHtml, /class="[^"]*queue-takeback"/);
    assert.match(queueHtml, /class="[^"]*queue-delete"/);
  } finally {
    React.useSyncExternalStore = origSync;
    useStore.setState(saved);
  }
});

test('Topbar 沙箱徽标、Alt+R 审阅快捷键与 ApprovalDock memo 预览保持契约', async () => {
  ensureBrowserEnv();
  const { isAltReviewShortcut } = await import('../src/lib/interaction.js');
  const { WorkbenchTopbar } = await import('../src/components/shell/WorkbenchTopbar.js');
  const { ApprovalDiffPreview } = await import('../src/components/composer/ApprovalDock.tsx');
  const { useStore } = await import('../src/store.js');

  assert.equal(isAltReviewShortcut({ altKey: true, code: 'KeyR', key: 'r', ctrlKey: false, metaKey: false, shiftKey: false }), true);
  assert.equal(isAltReviewShortcut({ altKey: true, code: 'KeyR', key: 'r', ctrlKey: true, metaKey: false, shiftKey: false }), false);
  assert.equal(ApprovalDiffPreview.$$typeof, Symbol.for('react.memo'));

  const saved = useStore.getState();
  const origSync = React.useSyncExternalStore;
  React.useSyncExternalStore = (subscribe, getSnapshot) => origSync(subscribe, getSnapshot, getSnapshot);
  useStore.setState({ sandboxEnabled: true, sandboxStatus: '已启用隔离' });
  try {
    const html = renderToStaticMarkup(
      React.createElement(WorkbenchTopbar, {
        narrowViewport: false,
        viewportWidth: 1280,
        workspaceOpen: false,
        onOpenWorkspace: () => {},
      }),
    );
    assert.match(html, /id="topbar-sandbox-badge"/);
    assert.match(html, /沙箱隔离/);
    assert.match(html, /topbar-review-kbd/);
  } finally {
    React.useSyncExternalStore = origSync;
    useStore.setState(saved);
  }
});

test('CostBudgetSection 解析 0=不限制与正数美元金额，filterSettingsGroups 保持兼容', async () => {
  ensureBrowserEnv();
  const { parseBudgetCapInput, CostBudgetSection } = await import('../src/components/settings/CostBudgetSection.tsx');
  const { SECTION_GROUPS, filterSettingsGroups } = await import('../src/components/Settings.tsx');
  const { useStore } = await import('../src/store.js');

  assert.deepEqual(parseBudgetCapInput('0'), { ok: true, value: 0 });
  assert.deepEqual(parseBudgetCapInput('   '), { ok: true, value: 0 });
  assert.deepEqual(parseBudgetCapInput('12.34567'), { ok: true, value: 12.3457 });
  assert.equal(parseBudgetCapInput('-1').ok, false);
  assert.equal(parseBudgetCapInput('abc').ok, false);

  assert.deepEqual(
    filterSettingsGroups(SECTION_GROUPS, '记忆').flatMap((g) => g.items.map((item) => item.id)),
    ['memory'],
  );
  assert.ok(
    filterSettingsGroups(SECTION_GROUPS, '预算').flatMap((g) => g.items.map((item) => item.id)).includes('usage'),
  );

  const saved = useStore.getState();
  const origSync = React.useSyncExternalStore;
  React.useSyncExternalStore = (subscribe, getSnapshot) => origSync(subscribe, getSnapshot, getSnapshot);
  useStore.setState({
    settingsData: {
      model: 'gpt-5',
      modelEndpoint: 'https://api.example.com/v1',
      modelApiKeySet: true,
      runCostCapUsd: 2.5,
      dailyCostCapUsd: 15,
    },
  });
  try {
    const html = renderToStaticMarkup(React.createElement(CostBudgetSection));
    assert.match(html, /id="usage-budget-section"/);
    assert.match(html, /id="budget-run-cap"[^>]*value="2.5"/);
    assert.match(html, /id="budget-daily-cap"[^>]*value="15"/);
    assert.match(html, /已启用限额/);
  } finally {
    React.useSyncExternalStore = origSync;
    useStore.setState(saved);
  }

  const apiSrc = await readFile(new URL('src/api/settings.ts', ROOT), 'utf8');
  assert.match(apiSrc, /\/api\/settings\/budget/);
  assert.match(apiSrc, /jsonBody\('PUT', body\)/);
});

test('DiffView 与 MultiFileDiffView 支持 hunk  framing、单文件/全文件窗口化渲染，Thread 过程叙事保持契约', async () => {
  ensureBrowserEnv();
  const { DiffView } = await import('../src/components/inspector/changes/DiffView.tsx');
  const { MultiFileDiffView } = await import('../src/components/inspector/changes/MultiFileDiffView.tsx');
  const { buildThreadViewModel } = await import('../src/components/thread/thread-view-model.js');
  const { ThinkingBlock } = await import('../src/components/thread/ThinkingBlock.tsx');
  const { ToolGroup } = await import('../src/components/thread/ToolNarrativeGroup.tsx');

  const giantLines = Array.from({ length: 180 }, (_, idx) => `+const line_${idx + 1} = ${idx + 1};`).join('\n');
  const giantDiff = [
    'diff --git a/src/large.ts b/src/large.ts',
    '--- a/src/large.ts',
    '+++ b/src/large.ts',
    '@@ -1,0 +1,180 @@ export function demo() {',
    giantLines,
  ].join('\n');

  const diffHtml = renderToStaticMarkup(
    React.createElement(DiffView, {
      report: { diff: giantDiff, files: [] },
      scoped: true,
      path: 'src/large.ts',
      change: { path: 'src/large.ts', status: 'M', added: 180, removed: 0, diff: giantDiff },
      prevPath: null,
      nextPath: null,
      index: 1,
      total: 1,
      diffMode: 'unified',
      reviewed: false,
      onToggleReviewed: () => {},
      canUndo: false,
      busy: false,
      onUndo: () => true,
      onClose: () => {},
    }),
  );
  assert.match(diffHtml, /data-windowed="true"/);
  assert.match(diffHtml, /diff-hunk-range[^>]*>@@ -1,0 \+1,180 @@/);
  assert.match(diffHtml, /diff-hunk-context[^>]*>export function demo\(\)/);
  assert.match(diffHtml, /change-file-collapse-btn/);

  const multiHtml = renderToStaticMarkup(
    React.createElement(MultiFileDiffView, {
      report: { diff: giantDiff, files: [] },
      files: [{ path: 'src/large.ts', status: 'M', added: 180, removed: 0, diff: giantDiff }],
      scoped: true,
      canUndo: false,
      reviewedPaths: new Set(),
      comments: [],
      onAddComment: () => {},
      onClearComments: () => {},
      onToggleReviewed: () => {},
      onSelectSingleFile: () => {},
    }),
  );
  assert.match(multiHtml, /multi-diff-file-body change-diff is-windowed/);
  assert.match(multiHtml, /data-windowed="true"/);

  const vm = buildThreadViewModel([
    { type: 'user', key: 'u1', text: 'hi', sequence: 1 },
    { type: 'turn', key: 't1', start: 2, end: 3, tools: [], reply: { text: 'done', preview: '', live: false } },
    { type: 'result', key: 'r1', sequence: 4, outcome: 'COMPLETED', detail: '', continued: false },
  ]);
  assert.equal(vm.entries.length, 3);
  assert.equal(vm.entries[2].hasPrecedingReply, true);
  assert.equal(vm.entries[2].isLastResult, true);

  const thinkHtml = renderToStaticMarkup(
    React.createElement(ThinkingBlock, {
      thinking: { text: '思考内容', live: false, startedAt: 1000, finishedAt: 31000 },
    }),
  );
  assert.match(thinkHtml, /think-state-dot/);
  assert.match(thinkHtml, /已思考 30s/);

  const toolsHtml = renderToStaticMarkup(
    React.createElement(ToolGroup, {
      tools: [{ callId: 'c1', name: 'read_file', status: 'ok', args: { path: 'a.ts' } }],
    }),
  );
  assert.match(toolsHtml, /tool-group-state-dot is-done/);
});

