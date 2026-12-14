import { readCssBundle } from './css-test-utils.mjs';
import assert from 'node:assert/strict';
import test from 'node:test';
import React from 'react';
import { renderToStaticMarkup } from 'react-dom/server';

function ensureNodeBrowserGlobals() {
  if (typeof globalThis.window !== 'undefined') return;
  const storage = new Map();
  const mockStorage = {
    get length() { return storage.size; },
    key: (index) => [...storage.keys()][index] ?? null,
    getItem: (key) => (storage.has(key) ? storage.get(key) : null),
    setItem: (key, value) => storage.set(key, String(value)),
    removeItem: (key) => storage.delete(key),
    clear: () => storage.clear()
  };
  globalThis.localStorage = mockStorage;
  globalThis.sessionStorage = mockStorage;
  globalThis.window = {
    fetch: async () => new Response('{}', { status: 200 }),
    localStorage: mockStorage,
    sessionStorage: mockStorage,
    location: { origin: 'http://127.0.0.1:8080', pathname: '/', search: '', hash: '', href: 'http://127.0.0.1:8080/' },
    addEventListener: () => {},
    removeEventListener: () => {},
    matchMedia: () => ({ matches: false, addEventListener: () => {}, removeEventListener: () => {} })
  };
  globalThis.document ??= { title: '', hidden: false, querySelector: () => null };
  globalThis.requestAnimationFrame ??= () => 1;
  globalThis.cancelAnimationFrame ??= () => {};
}

ensureNodeBrowserGlobals();

const { toolLabel } = await import('../src/lib/tool-meta.js');
const { classifyApprovalRisk, isBatchApprovableApproval } = await import('../src/lib/attention.js');
const { QUICK_COMMANDS, resolveActiveSlashMode } = await import('../src/lib/commands.js');
const { resolveMessageSlashCommand } = await import('../src/lib/message-slash-command.js');
const { filterServerReferenceMentions } = await import('../src/lib/mention.js');
const { ApprovalDock } = await import('../src/components/composer/ApprovalDock.tsx');
const {
  ArtifactCommentsSection,
  WorkPlanApprovalBar,
  buildArtifactCommentsPrompt,
  deliverArtifactComments,
  fillArtifactCommentsToComposer,
  findPendingPlanApproval,
  formatCommentSubmitShortcut,
  locateCommentInPreview,
  parseCommentLineNumber,
  readCommentStatusOverrides,
  resolveCommentDisplayStatus,
  shouldSubmitCommentOnKeyDown,
  writeCommentStatusOverrides
} = await import('../src/components/ArtifactCommentsSection.tsx');
const { MultiFileDiffView } = await import('../src/components/inspector/changes/MultiFileDiffView.tsx');
const { UserMessage } = await import('../src/components/thread/UserMessageRow.tsx');

test('toolLabel 与 attention 正确分类 classify_request 和 request_plan_approval 并排除批量自动批准', () => {
  assert.equal(toolLabel('classify_request'), '请求分类');
  assert.equal(toolLabel('request_plan_approval'), '计划审批');

  // 即使计划摘要里提到 rm -rf / sudo / git reset --hard，也不应被误判为 Shell 高风险操作
  const risk = classifyApprovalRisk(
    'request_plan_approval',
    '移除旧目录（避免 rm -rf 误删）并补充 sudo 边界校验',
    { kind: 'implementation_plan', planMarkdown: '# Plan\n- avoid git reset --hard' }
  );
  assert.equal(risk.category, '实施计划');
  assert.equal(risk.highRisk, false);
  assert.equal(isBatchApprovableApproval('request_plan_approval', '编码前实施计划确认', {}), false);
  assert.equal(isBatchApprovableApproval('edit_file', 'src/app.ts', { path: 'src/app.ts' }), true);
});

test('ApprovalDock 渲染计划审批 Markdown 卡片与工作区钩子信任按钮，且不把计划纳入批量低风险批准', () => {
  const html = renderToStaticMarkup(React.createElement(ApprovalDock, {
    workspace: '/workspace/pilot',
    pendingApprovals: {
      call_plan_1: {
        callId: 'call_plan_1',
        agent: null,
        name: 'request_plan_approval',
        args: '权限与审批闭环实施计划',
        structuredArgs: {
          kind: 'implementation_plan',
          planMarkdown: '# 实施计划\n\n1. 修改 ApprovalDock\n2. 运行前端单测'
        }
      },
      call_hook_1: {
        callId: 'call_hook_1',
        agent: null,
        name: 'hook_command',
        args: '.pilot/hooks/pre-edit.sh',
        structuredArgs: {
          hookFingerprint: 'sha256:abc123',
          hookWorkspace: '/workspace/pilot'
        }
      }
    }
  }));
  assert.match(html, /需要你批准：计划审批/);
  assert.match(html, /实施计划/);
  assert.match(html, /approval-plan-card/);
  assert.match(html, /approval-plan-body/);
  assert.match(html, /批准并开始编码/);
  assert.match(html, /提出修订意见/);
  assert.doesNotMatch(html, /approval-diff-preview/);
  assert.doesNotMatch(html, /approval-batch-bar/, '仅有 1 项非计划低风险审批时不得出现批量批准条');
  assert.match(html, /批准并始终信任此钩子/);
});

test('findPendingPlanApproval 与 buildArtifactCommentsPrompt 正确匹配挂起计划审批并汇编评论', () => {
  const matched = findPendingPlanApproval({
    sessionId: 'ses-1',
    pendingApprovals: {
      c_plan: { callId: 'c_plan', agent: null, name: 'request_plan_approval', args: 'plan' }
    },
    globalPendingApprovals: []
  }, 'ses-1');
  assert.deepEqual(matched, { callId: 'c_plan', busy: false });

  const globalMatched = findPendingPlanApproval({
    sessionId: 'ses-other',
    pendingApprovals: {},
    globalPendingApprovals: [{
      callId: 'c_global_plan',
      sessionId: 'ses-bg',
      sessionTitle: '后台会话',
      toolName: 'request_plan_approval',
      argsSummary: 'plan',
      requestedAt: '2026-12-11T00:00:00Z'
    }]
  }, 'ses-bg');
  assert.deepEqual(globalMatched, { callId: 'c_global_plan', busy: false });

  const prompt = buildArtifactCommentsPrompt([
    { anchor: '第 2 节', quote: '使用同步调用', body: '改为异步并发并处理超时' }
  ], { title: '架构改造计划', kind: 'implementation_plan', filename: 'implementation-plan.md' });
  assert.match(prompt, /《架构改造计划》/);
  assert.match(prompt, /类型：实施计划/);
  assert.match(prompt, /【位置：第 2 节】改为异步并发并处理超时/);
  assert.match(prompt, /原文摘录：使用同步调用/);

  const html = renderToStaticMarkup(React.createElement(ArtifactCommentsSection, {
    session: 'ses-1',
    productId: 'prod-1',
    pendingQuote: '使用同步调用',
    pendingPlanCallId: 'c_plan'
  }));
  assert.match(html, /work-comment-quote-chip/);
  assert.match(html, /使用同步调用/);
  assert.match(html, /移除摘录/);
});

test('commands.ts 注册 /teamwork、/swarm、/pipeline 且 mention.ts 裸 @ 展示 @rules 与 @history', () => {
  for (const name of ['/teamwork', '/swarm', '/pipeline']) {
    const cmd = QUICK_COMMANDS.find((item) => item.name === name);
    assert.ok(cmd, `QUICK_COMMANDS 应注册 ${name}`);
    assert.equal(cmd.kind, 'mode');
    assert.equal(cmd.keepPrefix, true);
    assert.equal(cmd.prompt('验证目标'), `${name} 验证目标`);
    const active = resolveActiveSlashMode(`${name} 验证目标`);
    assert.equal(active?.command, name);
  }

  assert.deepEqual(filterServerReferenceMentions('').map((item) => item.token), ['@rules', '@history']);
  assert.deepEqual(filterServerReferenceMentions('@').map((item) => item.token), ['@rules', '@history']);
  assert.deepEqual(filterServerReferenceMentions('rule').map((item) => item.token), ['@rules']);
  assert.deepEqual(filterServerReferenceMentions('hist').map((item) => item.token), ['@history']);
});

test('MultiFileDiffView 使用 ActionButton 渲染行号并展示提升的跨文件待提交评论条', () => {
  const html = renderToStaticMarkup(React.createElement(MultiFileDiffView, {
    report: {
      diff: 'diff --git a/src/a.ts b/src/a.ts\n--- a/src/a.ts\n+++ b/src/a.ts\n@@ -1,1 +1,2 @@\n const a = 1;\n+const b = 2;\n'
    },
    files: [{ path: 'src/a.ts', status: 'M', added: 1, removed: 0 }],
    scoped: false,
    reviewedPaths: new Set(),
    comments: [{ id: 'c1', path: 'src/a.ts', line: 2, snippet: 'const b = 2;', body: '请补充类型注解' }],
    onAddComment: () => {},
    onClearComments: () => {},
    onToggleReviewed: () => {},
    onSelectSingleFile: () => {}
  }));
  assert.match(html, /multi-diff-batch-bar/);
  assert.match(html, /待提交跨文件评论：1 条/);
  assert.match(html, /multi-diff-gutter-btn/);
  assert.match(html, /pilot-btn/);
});

test('deliverArtifactComments 挂起计划审批时直连 resolveApproval，且仅在投递成功后标记 submitted', async () => {
  const sampleComments = [{ anchor: '第 1 步', quote: '旧方案', body: '改为增量索引' }];
  const meta = { title: '实施计划', kind: 'implementation_plan', filename: 'plan.md' };

  // 1. 有挂起计划审批且 resolveApproval 成功：先 resolveApproval，再 markSubmitted，不调用 submitInput
  const trace1 = [];
  const res1 = await deliverArtifactComments({
    session: 'ses-1',
    currentSessionId: 'ses-1',
    pendingPlanCallId: 'call_plan_9',
    comments: sampleComments,
    productMeta: meta,
    resolveApproval: async (callId, approved, sessionId, reason) => {
      trace1.push(['resolve', callId, approved, sessionId, reason]);
      return true;
    },
    submitInput: async () => {
      trace1.push(['submitInput']);
      return true;
    },
    markSubmitted: async () => {
      trace1.push(['markSubmitted']);
      return { count: 1 };
    }
  });
  assert.equal(res1.delivered, true);
  assert.equal(res1.viaPlanApproval, true);
  assert.equal(trace1.length, 2);
  assert.equal(trace1[0][0], 'resolve');
  assert.equal(trace1[0][1], 'call_plan_9');
  assert.equal(trace1[0][2], false);
  assert.equal(trace1[0][3], undefined);
  assert.match(trace1[0][4], /改为增量索引/);
  assert.equal(trace1[1][0], 'markSubmitted');

  // 2. 投递失败（resolveApproval 返回 false）：绝不调用 markSubmitted
  let markedOnFail = false;
  const res2 = await deliverArtifactComments({
    session: 'ses-1',
    currentSessionId: 'ses-1',
    pendingPlanCallId: 'call_plan_9',
    comments: sampleComments,
    productMeta: meta,
    resolveApproval: async () => false,
    submitInput: async () => true,
    markSubmitted: async () => { markedOnFail = true; return { count: 1 }; }
  });
  assert.equal(res2.delivered, false);
  assert.equal(markedOnFail, false);

  // 3. 无挂起计划审批且 submitInput 失败：绝不调用 markSubmitted
  let markedOnSubmitFail = false;
  const res3 = await deliverArtifactComments({
    session: 'ses-1',
    currentSessionId: 'ses-1',
    pendingPlanCallId: null,
    comments: sampleComments,
    productMeta: meta,
    resolveApproval: async () => true,
    submitInput: async () => false,
    markSubmitted: async () => { markedOnSubmitFail = true; return { count: 1 }; }
  });
  assert.equal(res3.delivered, false);
  assert.equal(res3.viaPlanApproval, false);
  assert.equal(markedOnSubmitFail, false);

  // 4. 空列表或纯空白批注拒绝投递；重开已提交批注且省略 markSubmitted 时不额外调用服务端提交接口
  const resEmpty = await deliverArtifactComments({
    session: 'ses-1',
    currentSessionId: 'ses-1',
    pendingPlanCallId: null,
    comments: [{ anchor: '', quote: '', body: '   ' }],
    productMeta: meta,
    resolveApproval: async () => true,
    submitInput: async () => true
  });
  assert.equal(resEmpty.delivered, false);
  assert.equal(resEmpty.count, 0);

  const resReopened = await deliverArtifactComments({
    session: 'ses-1',
    currentSessionId: 'ses-1',
    pendingPlanCallId: null,
    comments: sampleComments,
    productMeta: meta,
    resolveApproval: async () => false,
    submitInput: async () => true
  });
  assert.equal(resReopened.delivered, true);
  assert.equal(resReopened.count, 1);
  assert.equal(resReopened.markError, undefined);
});

test('批注行号解析、Cmd/Ctrl+Enter IME 守卫、跨平台快捷键文案与多条批注打包/填入输入框', () => {
  // 行号解析：识别显式行号，不误命中章节编号
  assert.equal(parseCommentLineNumber('第 42 行'), 42);
  assert.equal(parseCommentLineNumber('第7行'), 7);
  assert.equal(parseCommentLineNumber('行 15'), 15);
  assert.equal(parseCommentLineNumber('L18'), 18);
  assert.equal(parseCommentLineNumber('L18-L24'), 18);
  assert.equal(parseCommentLineNumber('Line: 99'), 99);
  assert.equal(parseCommentLineNumber('plan.md:12'), 12);
  assert.equal(parseCommentLineNumber('第 2 节 / 数据库设计'), null);
  assert.equal(parseCommentLineNumber('阶段 3'), null);
  assert.equal(parseCommentLineNumber('L0'), null);

  // Cmd/Ctrl+Enter 与 IME/AltGr 守卫
  assert.equal(shouldSubmitCommentOnKeyDown({ key: 'Enter', metaKey: true }), true);
  assert.equal(shouldSubmitCommentOnKeyDown({ key: 'Enter', ctrlKey: true }), true);
  assert.equal(shouldSubmitCommentOnKeyDown({ key: 'Enter' }), false);
  assert.equal(shouldSubmitCommentOnKeyDown({ key: 'Enter', metaKey: true, shiftKey: true }), false);
  assert.equal(shouldSubmitCommentOnKeyDown({ key: 'Enter', ctrlKey: true, altKey: true }), false);
  assert.equal(shouldSubmitCommentOnKeyDown({ key: 'Enter', ctrlKey: true, getModifierState: (k) => k === 'AltGraph' }), false);
  assert.equal(shouldSubmitCommentOnKeyDown({ key: 'Enter', metaKey: true, isComposing: true }), false);
  assert.equal(shouldSubmitCommentOnKeyDown({ key: 'Enter', ctrlKey: true, keyCode: 229 }), false);
  assert.equal(shouldSubmitCommentOnKeyDown({ key: 'Enter', metaKey: true }, true), false);

  assert.equal(formatCommentSubmitShortcut({ platform: 'MacIntel' }), '⌘+Enter');
  assert.equal(formatCommentSubmitShortcut({ platform: 'Win32' }), 'Ctrl+Enter');
  assert.equal(formatCommentSubmitShortcut({ platform: 'Linux x86_64' }), 'Ctrl+Enter');

  // 多条多行批注打包与填入输入框（含追加与去重）
  const multiPrompt = buildArtifactCommentsPrompt([
    { anchor: '第 1 节', quote: '旧接口  \n 同步阻塞', body: '改为异步流式\n并补充超时重试' },
    { anchor: 'L42', quote: 'return data;', body: '补充空值校验' }
  ], { title: '改造计划', kind: 'implementation_plan', filename: 'plan.md' });
  assert.match(multiPrompt, /以下 2 条评审评论/);
  assert.match(multiPrompt, /1\. 【位置：第 1 节】改为异步流式\n   并补充超时重试\n   > 原文摘录：旧接口 同步阻塞/);
  assert.match(multiPrompt, /2\. 【位置：L42】补充空值校验\n   > 原文摘录：return data;/);
  assert.equal(buildArtifactCommentsPrompt([]), '');

  let text = '';
  let focused = 0;
  const bridge = {
    getText: () => text,
    setText: (next) => { text = next; },
    appendText: (extra) => { text += extra; },
    focus: () => { focused += 1; }
  };
  const firstFill = fillArtifactCommentsToComposer({
    comments: [{ anchor: 'L42', quote: 'return data;', body: '补充空值校验' }],
    productMeta: { title: '改造计划', kind: 'implementation_plan', filename: 'plan.md' },
    composerApi: bridge
  });
  assert.equal(firstFill.filled, true);
  assert.equal(firstFill.deduplicated, false);
  assert.equal(focused, 1);
  assert.match(text, /补充空值校验/);

  const dupFill = fillArtifactCommentsToComposer({
    comments: [{ anchor: 'L42', quote: 'return data;', body: '补充空值校验' }],
    productMeta: { title: '改造计划', kind: 'implementation_plan', filename: 'plan.md' },
    composerApi: bridge
  });
  assert.equal(dupFill.filled, true);
  assert.equal(dupFill.deduplicated, true);
  assert.equal(focused, 2);
  assert.equal(text.split('补充空值校验').length - 1, 1, '重复点击填入输入框不应重复拼接同一批注块');
});

test('批注状态覆盖持久化、原文定位与 ArtifactCommentsSection / WorkPlanApprovalBar SSR 渲染无裸 button 且无术语噪音', () => {
  // 状态覆盖（含已解决与重开已提交批注）
  globalThis.localStorage.clear();
  writeCommentStatusOverrides('ses-9', 'prod-9', { c1: 'resolved', c2: 'open' });
  const loaded = readCommentStatusOverrides('ses-9', 'prod-9');
  assert.deepEqual(loaded, { c1: 'resolved', c2: 'open' });
  assert.equal(resolveCommentDisplayStatus({ id: 'c1', status: 'open' }, loaded), 'resolved');
  assert.equal(resolveCommentDisplayStatus({ id: 'c2', status: 'submitted' }, loaded), 'open');
  assert.equal(resolveCommentDisplayStatus({ id: 'c3', status: 'submitted' }, loaded), 'submitted');
  assert.equal(resolveCommentDisplayStatus({ id: 'c4', status: 'open' }, loaded), 'open');

  // 模拟 DOM 定位：摘录匹配 > 多段章节标题匹配 > pre 行号匹配
  const heading = { tagName: 'H2', textContent: '数据库设计' };
  const paragraph = { tagName: 'P', textContent: '这一段详细描述了增量同步与超时重试策略。' };
  const pre = { tagName: 'PRE', textContent: 'line1\nline2\nline3' };
  const mockContainer = {
    querySelectorAll: (selector) => (selector.includes('p,') ? [heading, paragraph, pre] : [heading]),
    querySelector: (selector) => (selector === 'pre' ? pre : null)
  };
  assert.equal(locateCommentInPreview(mockContainer, { anchor: '', quote: '增量同步与超时重试' })?.element, paragraph);
  assert.equal(locateCommentInPreview(mockContainer, { anchor: '第 2 节 / 数据库设计', quote: '' })?.element, heading);
  assert.deepEqual(
    locateCommentInPreview(mockContainer, { anchor: 'L42', quote: '' }),
    { element: pre, line: 42, matchedBy: 'line' }
  );

  // SSR 渲染带未处理/已解决批注的完整视图
  const commentsHtml = renderToStaticMarkup(React.createElement(ArtifactCommentsSection, {
    session: 'ses-ssr',
    productId: 'prod-ssr',
    pendingQuote: '同步阻塞',
    pendingAnchor: '第 2 节 / 数据库设计',
    onLocateComment: () => {},
    initialComments: [
      { id: 'c_open', anchor: 'L42', quote: 'return data;', body: '补充空值校验', status: 'open', createdAt: '2026-12-11T04:00:00Z' },
      { id: 'c_done', anchor: '数据库设计', quote: '', body: '已确认索引方案', status: 'resolved', createdAt: '2026-12-11T04:05:00Z' }
    ]
  }));
  assert.match(commentsHtml, /打包 1 条交回修订/);
  assert.match(commentsHtml, /填入输入框/);
  assert.match(commentsHtml, /定位到第 42 行/);
  assert.match(commentsHtml, /标为已解决/);
  assert.match(commentsHtml, /标为未处理/);
  assert.match(commentsHtml, /提交批注/);

  const barHtml = renderToStaticMarkup(React.createElement(WorkPlanApprovalBar, {
    session: 'ses-ssr',
    productId: 'prod-ssr',
    pendingPlanCallId: 'call_plan_1',
    pendingPlanBusy: false,
    expanded: false,
    onToggleExpand: () => {}
  }));
  assert.match(barHtml, /批准执行/);
  assert.match(barHtml, /带修改意见打回/);
  assert.match(barHtml, /展开全文/);
  assert.doesNotMatch(barHtml, /解锁代码修改工具/, '审批文案不得暴露内部工具实现术语');
});

test('ApprovalDock 与 QuestionDock CSS 严格限制宽度并允许超长命令折行，壁纸模式下置底执行计划条不铺实心黑底', async () => {
  const { readFileSync } = await import('node:fs');
  const composerCss = readCssBundle(new URL('../src/components/composer/composer.css', import.meta.url));
  const backdropCss = readFileSync(new URL('../src/components/shell/wallpaper-backdrop.css', import.meta.url), 'utf8');

  assert.match(
    composerCss,
    /\.approval-dock\s*\{[^}]*display:\s*grid;[^}]*grid-template-columns:\s*minmax\(0,\s*1fr\);/s,
    'approval-dock 必须显式指定 minmax(0, 1fr) 防止超长命令参数撑破轨道挤出批准按钮'
  );
  assert.match(
    composerCss,
    /\.question-dock\s*\{[^}]*display:\s*grid;[^}]*grid-template-columns:\s*minmax\(0,\s*1fr\);/s
  );
  assert.match(
    composerCss,
    /\.approval-card\s*\{[^}]*min-width:\s*0;[^}]*max-width:\s*100%;/s
  );
  assert.match(
    composerCss,
    /\.approval-args\s*\{[^}]*white-space:\s*pre-wrap;[^}]*overflow-wrap:\s*anywhere;/s,
    '超长命令参数框必须折行并约束宽度，确保批准/拒绝操作区永远留在容器内'
  );
  assert.match(
    backdropCss,
    /html\[data-bg-active="true"\]\[data-theme\]\s+\.conversation-thread\s+\.thread-pinned-plan\s*\{[^}]*background:\s*transparent;/s,
    '壁纸模式下底部固定执行计划外层条必须透明，只让内部 plan-card 呈现半透明磨砂'
  );
});

test('本轮产出迁移到底部上下文停靠栏与执行计划同排左右对齐，保持无嵌套边框与壁纸局部磨砂', async () => {
  const { readFileSync } = await import('node:fs');
  const appTsx = readFileSync(new URL('../src/components/App.tsx', import.meta.url), 'utf8');
  const threadTsx = readFileSync(new URL('../src/components/Thread.tsx', import.meta.url), 'utf8');
  const stripTsx = readFileSync(new URL('../src/components/TurnOutputsStrip.tsx', import.meta.url), 'utf8');
  const shellCss = readFileSync(new URL('../src/components/workbench-shell.css', import.meta.url), 'utf8');
  const planCss = readFileSync(new URL('../src/components/thread/outcome-plan.css', import.meta.url), 'utf8');
  const backdropCss = readFileSync(new URL('../src/components/shell/wallpaper-backdrop.css', import.meta.url), 'utf8');

  assert.doesNotMatch(appTsx, /<TurnOutputsStrip\b/, 'App.tsx 顶部消息流上方不再悬浮本轮产出条');
  assert.match(threadTsx, /className="thread-footer-dock"[\s\S]*<TurnOutputsStrip\b/s, 'Thread.tsx 应将 TurnOutputsStrip 放入底部 .thread-footer-dock 与执行计划同排');
  assert.doesNotMatch(stripTsx, /className="turn-outputs-title"/, '底部产出胶囊去掉冗余的“本轮产出”文字前缀');

  assert.match(
    shellCss,
    /html\[data-theme\]\s+\.turn-outputs-strip\s*\{[^}]*width:\s*fit-content;[^}]*min-height:\s*var\(--control-sm\);[^}]*border-radius:\s*var\(--radius-pill\);/s
  );
  assert.match(
    shellCss,
    /html\[data-theme\]\s+\.thread-pinned-plan\s*\+\s*\.turn-outputs-strip\s*\{[^}]*margin-inline-start:\s*auto;/s,
    '有置底执行计划时本轮产出胶囊自动右对齐'
  );
  assert.match(
    shellCss,
    /html\[data-theme\]\s+\.turn-output-pill\.pilot-btn\s*\{[^}]*border:\s*0;[^}]*background:\s*transparent;/s,
    '产出胶囊内部分段按钮应去边框避免胶囊套胶囊'
  );
  assert.match(
    planCss,
    /\.thread-footer-dock\s*\{[^}]*display:\s*flex;[^}]*padding:\s*var\(--space-1\)\s+var\(--conversation-gutter\)\s+0;/s
  );
  assert.match(
    planCss,
    /\.thread-pinned-plan\s*\{[^}]*background:\s*transparent;[^}]*border-top:\s*0;/s,
    '置底执行计划外层容器在所有主题下都不得铺整行实心底色或拉通边线'
  );
  assert.match(
    backdropCss,
    /html\[data-bg-active="true"\]\[data-theme\]\s+\.turn-outputs-strip\s*\{[^}]*color-mix\([^)]*\)[^}]*backdrop-filter:\s*blur\(12px\);/s,
    '壁纸模式下底部产出胶囊须呈现半透明毛玻璃'
  );
  assert.match(
    backdropCss,
    /html\[data-bg-active="true"\]\[data-theme\]\s+\.conversation-thread\s+\.thread-pinned-plan\s+\.plan-card\.is-complete\s*\{[^}]*background:\s*transparent;/s,
    '壁纸模式下已完成折叠计划外层保持透明'
  );
  assert.match(
    backdropCss,
    /html\[data-bg-active="true"\]\[data-theme\]\s+\.conversation-thread\s+\.thread-pinned-plan\s+\.plan-card\.is-complete\s+\.plan-head\s*\{[^}]*color-mix\([^)]*\)[^}]*backdrop-filter:\s*blur\(12px\);/s,
    '壁纸模式下已完成折叠计划仅摘要胶囊局部磨砂'
  );
});

test('用户带图消息收紧气泡宽度并以 Antigravity 风格置于气泡上方独立展示', async () => {
  const { readFileSync } = await import('node:fs');
  const threadCss = readFileSync(new URL('../src/components/thread/thread-layout.css', import.meta.url), 'utf8');
  const userRowTsx = readFileSync(new URL('../src/components/thread/UserMessageRow.tsx', import.meta.url), 'utf8');

  assert.match(
    userRowTsx,
    /className=\{`msg-user-media bubble-images[\s\S]*?<div className="bubble">/s,
    '图片媒体块须渲染在用户文字气泡上方且脱离 .bubble 容器'
  );
  assert.match(
    userRowTsx,
    /\{\(parts\.body \|\| files\.length > 0\) && \(\s*<div className="bubble">/s,
    '纯图消息（无正文且无非图附件）不渲染空文字气泡框'
  );
  assert.match(
    threadCss,
    /\.msg-user\s+\.bubble\s*\{[^}]*width:\s*fit-content;[^}]*max-width:\s*min\(85%,\s*600px\);/s,
    '用户消息气泡必须按内容紧缩（fit-content），不被未解码大图或百分比 min() 撑成整栏宽'
  );
  assert.match(
    threadCss,
    /\.msg-user\s+\.msg-user-media\.is-single\s+\.bubble-image\s*\{[^}]*max-width:\s*240px;[^}]*max-height:\s*160px;/s,
    '单图消息须按比例呈现并约束在 240x160 清晰预览卡片内'
  );
  assert.match(
    threadCss,
    /\.msg-user\s+\.msg-user-media\.is-multi\s+\.bubble-image\s*\{[^}]*width:\s*108px;[^}]*height:\s*78px;/s,
    '多图消息须收敛为 108x78 紧凑圆角网格'
  );
  assert.match(
    threadCss,
    /\.msg-user\s+\.msg-user-media\.is-multi\s+\.bubble-image\s+img\s*\{[^}]*width:\s*100%;[^}]*height:\s*100%;[^}]*object-fit:\s*cover;/s
  );
  assert.match(
    userRowTsx,
    /title=\{`\$\{name\}（点击查看大图）`\}/,
    '图片缩略图须提示悬停名称与点击放大预览'
  );
});

test('长消息展开后点别处自动收起，并在消息下方显示发送时间', async () => {
  const { readFileSync } = await import('node:fs');
  const userRowTsx = readFileSync(new URL('../src/components/thread/UserMessageRow.tsx', import.meta.url), 'utf8');
  const stylesCss = readCssBundle(new URL('../src/styles.css', import.meta.url));

  assert.match(userRowTsx, /document\.addEventListener\('pointerdown', onPointerDown\)/, '展开后监听消息外部点击');
  assert.match(userRowTsx, /articleRef\.current\?\.contains\(target\)/, '点在展开消息内部不收起');
  assert.match(userRowTsx, /<MessageTime at=\{row\.at\} \/>/, '消息底部显示发送时间');
  assert.match(stylesCss, /\.msg-time\s*\{[^}]*color:\s*var\(--ink-tertiary\)/, '发送时间用弱化小字呈现');
});

test('用户消息在气泡下方渲染出发送时间', () => {
  const at = new Date(2026, 11, 14, 8, 38).getTime();
  const html = renderToStaticMarkup(React.createElement(UserMessage, {
    row: { key: 'm1', type: 'user', sequence: 1, text: '短消息', attachments: [], imagePositions: [], start: 1, end: 1, at }
  }));
  assert.match(html, /class="msg-time tabular-nums"[^>]*>08:38<\/time>/, '时间按 24 小时制显示在消息底部');
});

test('已发送消息保留斜杠技能/指令芯片，且不误伤路径文本', () => {
  const skill = {
    name: '/release',
    kind: 'skill',
    label: '发布助手',
    hint: '按清单发布（技能）',
    aliases: [],
    skill: 'release',
    prompt: null
  };
  const modeChip = resolveMessageSlashCommand('/review 检查改动');
  assert.equal(modeChip?.kind, 'mode');
  assert.equal(modeChip?.command, '/review');
  assert.equal(modeChip?.label, '独立审查');
  assert.equal(modeChip?.rest, '检查改动');

  const skillChip = resolveMessageSlashCommand('/release 1.2.0', [...QUICK_COMMANDS, skill]);
  assert.equal(skillChip?.kind, 'skill');
  assert.equal(skillChip?.label, '发布助手');
  assert.equal(skillChip?.summary, '按清单发布');
  assert.equal(skillChip?.rest, '1.2.0');
  assert.equal(resolveMessageSlashCommand('/usr/bin run'), null, '路径不能被识别成指令');

  const at = new Date(2026, 11, 14, 8, 38).getTime();
  const modeHtml = renderToStaticMarkup(React.createElement(UserMessage, {
    row: { key: 'm2', type: 'user', sequence: 2, text: '/review 检查改动', attachments: [], imagePositions: [], start: 2, end: 2, at }
  }));
  assert.match(modeHtml, /class="msg-slash-chip is-mode"/);
  assert.match(modeHtml, /class="chip-cmd">\/review</);
  assert.match(modeHtml, /class="chip-name">独立审查</);
  assert.match(modeHtml, />检查改动</);
});
