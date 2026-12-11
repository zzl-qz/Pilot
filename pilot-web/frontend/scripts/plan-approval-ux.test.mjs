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
const { filterServerReferenceMentions } = await import('../src/lib/mention.js');
const { ApprovalDock } = await import('../src/components/composer/ApprovalDock.tsx');
const {
  ArtifactCommentsSection,
  buildArtifactCommentsPrompt,
  deliverArtifactComments,
  findPendingPlanApproval
} = await import('../src/components/ArtifactCommentsSection.tsx');
const { MultiFileDiffView } = await import('../src/components/inspector/changes/MultiFileDiffView.tsx');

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
});
