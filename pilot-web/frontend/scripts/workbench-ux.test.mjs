import assert from 'node:assert/strict';
import test from 'node:test';
import { applyEvent, initialThread } from '../src/thread-reducer.js';
import { resolveRunOutcome } from '../src/lib/events.js';
import { runPhase, runTone } from '../src/lib/interaction.js';
import { stripView } from '../src/lib/verification/strip.js';
import { formatRetryReason, humanizeError } from '../src/lib/errors.js';
import { classifyModelError, isLocalEndpoint, isModelConfigured } from '../src/lib/model-settings.js';
import { buildPaletteEntries } from '../src/lib/commands.js';
import { applyBlockEvent, applyBlockPreview, groupBlocksForDisplay, isRedundantFailureFallback, syncDerivedTurnFields } from '../src/lib/assistant-blocks.js';
import { buildThreadDisplay } from '../src/lib/thread-display.js';
import { tokenizeCodeLine } from '../src/lib/code-highlight.js';

function createDraft() {
  return {
    thread: initialThread(),
    ui: { attentionKind: 'idle', notice: null, browserDot: false },
    running: true,
    cancelling: false,
    runStartedAt: 1000,
    runId: 'run_1',
    lastRunId: null,
    turnRuns: ['run_1'],
    runUsage: null,
    requestReports: [],
    latestContextReport: null,
    liveOutputTokens: 0,
    modelRetryUntil: 0,
    modelRetry: null,
    lastOutcome: '',
    queueHeld: false,
    pendingInputs: [],
    queue: [],
    pendingApprovals: {},
    pendingQuestions: {},
    agents: {},
    task: null,
    planItems: [],
    contextStatus: null,
    streamCard: null,
    timeline: [],
    runChangesFetch: null
  };
}

test('P0-1: run.ended(COMPLETED) 不再误报 warn，且 run.ended(FAILED/NEED_INPUT/PARTIAL) 语义准确', () => {
  const completedDraft = createDraft();
  applyEvent(completedDraft, {
    type: 'run.ended',
    sequence: 10,
    runId: 'run_1',
    payload: {
      outcome: 'COMPLETED',
      code: '',
      summary: '全部完成',
      changedFiles: ['src/app.ts'],
      checks: ['npm test -> exit 0'],
      planDone: 2,
      planTotal: 2,
      openSteps: [],
      blockedSteps: [],
      nextActions: [],
      resumable: true
    }
  }, { live: true });
  const completedRow = completedDraft.thread.rows.at(-1);
  assert.equal(completedRow?.type, 'result');
  assert.equal(completedRow.tone, 'text');
  assert.equal(completedRow.title, '执行结束');
  assert.equal(completedRow.resumable, false);
  assert.equal(completedDraft.lastOutcome, 'completed');
  assert.equal(completedDraft.ui.attentionKind, 'done');
  assert.deepEqual(completedRow.checks, ['npm test -> exit 0']);
  assert.equal(completedRow.planDone, 2);
  assert.equal(completedRow.planTotal, 2);

  const failedDraft = createDraft();
  applyEvent(failedDraft, {
    type: 'run.ended',
    sequence: 11,
    runId: 'run_1',
    payload: {
      outcome: 'FAILED',
      code: 'MODEL_ERROR',
      summary: 'HTTP 401 unauthorized',
      changedFiles: [],
      checks: [],
      planDone: 0,
      planTotal: 0,
      openSteps: [],
      blockedSteps: [],
      nextActions: [],
      resumable: false
    }
  }, { live: true });
  const failedRow = failedDraft.thread.rows.at(-1);
  assert.equal(failedRow?.type, 'result');
  assert.equal(failedRow.tone, 'error');
  assert.equal(failedRow.resumable, false);
  assert.equal(failedRow.errorCode, 'MODEL_ERROR');

  const needInputDraft = createDraft();
  applyEvent(needInputDraft, {
    type: 'run.ended',
    sequence: 12,
    runId: 'run_1',
    payload: {
      outcome: 'NEED_INPUT',
      code: 'NEED_INPUT',
      summary: '请确认目标环境',
      changedFiles: [],
      checks: [],
      planDone: 1,
      planTotal: 3,
      openSteps: ['配置生产地址'],
      blockedSteps: ['缺少环境变量'],
      nextActions: [],
      resumable: true
    }
  }, { live: true });
  const needInputRow = needInputDraft.thread.rows.at(-1);
  assert.equal(needInputRow?.type, 'result');
  assert.equal(needInputRow.resumable, false, 'NEED_INPUT 统一不直接续跑，引导先补充信息');
  assert.deepEqual(needInputRow.blockedSteps, ['缺少环境变量']);
  assert.deepEqual(needInputRow.openSteps, ['配置生产地址']);
});

test('P0-1: run.cancelled 写入 lastOutcome 且与顶栏 runPhase/runTone 口径一致；VERIFICATION_FAILED 不标红', () => {
  const cancelDraft = createDraft();
  applyEvent(cancelDraft, {
    type: 'run.cancelled',
    sequence: 20,
    runId: 'run_1',
    payload: { reason: '用户手动停止' }
  }, { live: true });
  assert.equal(cancelDraft.lastOutcome, 'CANCELLED');
  const cancelPhase = runPhase({ running: false, lastOutcome: cancelDraft.lastOutcome, thread: cancelDraft.thread });
  assert.equal(cancelPhase, '已取消');
  assert.equal(runTone(cancelPhase), 'paused');

  const verifyFailDraft = createDraft();
  applyEvent(verifyFailDraft, {
    type: 'run.failed',
    sequence: 21,
    runId: 'run_1',
    payload: { code: 'VERIFICATION_FAILED', message: '单测未通过', retryable: true }
  }, { live: true });
  const verifyRow = verifyFailDraft.thread.rows.at(-1);
  assert.equal(verifyRow?.type, 'result');
  assert.equal(verifyRow.tone, 'warn');
  assert.equal(verifyRow.resumable, true);
  assert.equal(verifyRow.title, '本轮结束 · 验证未通过');
  const verifyPhase = runPhase({ running: false, lastOutcome: verifyFailDraft.lastOutcome, thread: verifyFailDraft.thread });
  assert.equal(verifyPhase, '验证未通过');
  assert.equal(runTone(verifyPhase), 'attention', '可续跑的验证未通过不得被顶栏染成红色 error');
  assert.equal(resolveRunOutcome('VERIFICATION_FAILED', 'run.ended').category, 'partial');

  // 后端新增未知非失败结束码：reducer、结果卡与顶栏保持同一口径，绝不漂移标红
  const unknownEnded = createDraft();
  applyEvent(unknownEnded, {
    type: 'run.ended',
    sequence: 22,
    runId: 'run_1',
    payload: { outcome: 'FUTURE_PAUSED_CODE', code: '', summary: '等待恢复', changedFiles: [], checks: [], planDone: 0, planTotal: 0, openSteps: [], blockedSteps: [], nextActions: [], resumable: true }
  }, { live: true });
  const unknownPhase = runPhase({ running: false, lastOutcome: unknownEnded.lastOutcome, thread: unknownEnded.thread });
  assert.equal(unknownPhase, '可继续');
  assert.equal(runTone(unknownPhase), 'attention');
});

test('P0-1: stripView 对纯问答 no_changes 隐藏不骚扰，但保留 no_evidence/stale_candidate/failed', () => {
  const hidden = stripView({ report: { current: false, code: 'no_changes', reason: '' } }, true, false);
  assert.equal(hidden.visible, false);

  const noEvidence = stripView({ report: { current: false, code: 'no_evidence', reason: '' } }, true, false);
  assert.equal(noEvidence.visible, true);
  assert.equal(noEvidence.label, '未验证');

  const stale = stripView({ report: { current: false, code: 'stale_candidate', reason: '' } }, true, false);
  assert.equal(stale.visible, true);
  assert.equal(stale.tone, 'stale');
});

test('P0-2: humanizeError 收拢英文/网络/HTTP/上下文错误，并 100% 透传清晰中文业务错误', () => {
  assert.equal(humanizeError(new Error('保存失败，保留输入')).message, '保存失败，保留输入');
  assert.equal(humanizeError(new Error('模拟连接断开')).message, '模拟连接断开');

  const offline = humanizeError(new TypeError('Failed to fetch'));
  assert.match(offline.message, /无法连接到 Pilot 服务/);
  assert.equal(offline.action, 'reconnect');
  assert.equal(offline.detail, 'Failed to fetch');

  const safariOffline = humanizeError(new TypeError('Load failed'));
  assert.match(safariOffline.message, /无法连接到 Pilot 服务/);

  const auth = humanizeError({ message: 'HTTP 401 Unauthorized', status: 401 }, { context: 'model' });
  assert.match(auth.message, /API Key/);
  assert.equal(auth.action, 'model-settings');

  const rateLimit = humanizeError({ message: 'HTTP 429 Too Many Requests', status: 429 }, { context: 'model' });
  assert.match(rateLimit.message, /限流/);
  assert.equal(rateLimit.action, 'retry');

  const ctx = humanizeError(new Error('maximum context length exceeded'), { context: 'model' });
  assert.match(ctx.message, /上下文/);
  assert.equal(ctx.action, 'compact');

  const badGateway = humanizeError({ message: 'HTTP 502', status: 502 });
  assert.match(badGateway.message, /服务端暂时不可用/);
  assert.equal(badGateway.action, 'retry');

  const rawJs = humanizeError(new TypeError("Cannot read properties of undefined (reading 'foo')"));
  assert.doesNotMatch(rawJs.message, /Cannot read properties/);
  assert.match(rawJs.detail || '', /Cannot read properties/);

  const netModel = humanizeError(new Error('流式模型请求失败（10 ms）：connection reset'), {
    context: 'model',
    code: 'MODEL_NETWORK'
  });
  assert.match(netModel.message, /模型连接暂时中断/);
  assert.match(netModel.message, /进度已保存/);
  assert.equal(netModel.action, 'retry');
  assert.match(netModel.detail || '', /connection reset/);

  assert.equal(classifyModelError('ECONNREFUSED 127.0.0.1:11434').kind, 'network');
  assert.equal(classifyModelError('HTTP 503 Service Unavailable').kind, 'server');
  assert.equal(classifyModelError('context_length_exceeded').kind, 'context');
});

test('P0-2: isLocalEndpoint 与 isModelConfigured 正确放行本机及局域网免密模型并拦截缺密钥云端模型', () => {
  assert.equal(isLocalEndpoint('http://127.0.0.1:11434/v1'), true);
  assert.equal(isLocalEndpoint('http://localhost:1234/v1'), true);
  assert.equal(isLocalEndpoint('http://192.168.1.50:11434/v1'), true);
  assert.equal(isLocalEndpoint('http://10.0.0.8:8000/v1'), true);
  assert.equal(isLocalEndpoint('http://172.16.0.2:11434/v1'), true);
  assert.equal(isLocalEndpoint('http://host.docker.internal:11434/v1'), true);
  assert.equal(isLocalEndpoint('http://gpu-box.local:11434/v1'), true);
  assert.equal(isLocalEndpoint('https://api.openai.com/v1'), false);

  assert.equal(isModelConfigured({ model: 'qwen2.5-coder:14b', modelEndpoint: 'http://127.0.0.1:11434/v1', modelApiKeySet: false }), true);
  assert.equal(isModelConfigured({ model: 'qwen2.5-coder:14b', modelEndpoint: 'http://192.168.1.50:11434/v1', modelApiKeySet: false }), true);
  assert.equal(isModelConfigured({ model: 'gpt-4o', modelEndpoint: 'https://api.openai.com/v1', modelApiKeySet: false }), false);
  assert.equal(isModelConfigured({ model: 'gpt-4o', modelEndpoint: 'https://api.openai.com/v1', modelApiKeySet: true }), true);
  assert.equal(isModelConfigured({ model: '', modelEndpoint: 'http://127.0.0.1:11434/v1', modelApiKeySet: true }), false);
});

test('P0-2: buildPaletteEntries 分桶限流不被大量会话挤掉命令，且支持 Plan/Act、权限、检查器与会话检索', () => {
  const manySessions = Array.from({ length: 30 }, (_, index) => ({
    id: `s-${index}`,
    title: `会话任务 ${index}`,
    workspace: `/work/project-${index % 3}`,
    status: index === 0 ? 'RUNNING' : 'IDLE',
    isBlank: index === 1,
    archived: index === 2
  }));
  const sideChatIds = new Set(['s-3']);
  const baseSnapshot = {
    sessions: manySessions,
    sideChatIds,
    currentSessionId: 's-0',
    executionMode: 'act',
    permissionMode: 'AUTO_EDIT',
    inspectorOpen: false,
    inspectorTab: 'changes'
  };

  const emptyQuery = buildPaletteEntries('', baseSnapshot);
  const groups = new Set(emptyQuery.map(item => item.group));
  assert.ok(groups.has('快捷操作'));
  assert.ok(groups.has('审阅面板'));
  assert.ok(groups.has('切换会话'));
  assert.ok(groups.has('更多命令'));
  const legacyInspectorHits = buildPaletteEntries('检查器', baseSnapshot);
  assert.ok(legacyInspectorHits.some(item => item.action.kind === 'inspector-tab'), '搜索旧词「检查器」仍能命中审阅面板条目');
  const sessionEntries = emptyQuery.filter(item => item.group === '切换会话');
  assert.equal(sessionEntries.length, 6, '空查询最多显示 6 条最近会话，绝不挤掉命令');
  assert.ok(!sessionEntries.some(item => item.id === 'session:s-1'), '排除空白会话');
  assert.ok(!sessionEntries.some(item => item.id === 'session:s-2'), '空查询排除归档会话');
  assert.ok(!sessionEntries.some(item => item.id === 'session:s-3'), '排除侧边对话');

  const planHits = buildPaletteEntries('plan', baseSnapshot);
  assert.ok(planHits.some(item => item.action.kind === 'execution-mode' && item.action.mode === 'plan'));

  const permHits = buildPaletteEntries('权限', baseSnapshot);
  assert.equal(permHits.filter(item => item.action.kind === 'permission-mode').length, 4);

  const browserHits = buildPaletteEntries('浏览器', baseSnapshot);
  assert.ok(browserHits.some(item => item.action.kind === 'inspector-tab' && item.action.tab === 'browser'));

  const archivedHits = buildPaletteEntries('会话任务 2', baseSnapshot);
  assert.ok(archivedHits.some(item => item.id === 'session:s-2' && item.badge === '已归档'));
});

test('P0-3: reasoning 增量同步与全量同步一致，历史合并轮次与未变工具引用保持稳定', () => {
  const turn = {
    key: 'turn:1',
    type: 'turn',
    start: 1,
    end: 1,
    runIds: ['r1'],
    tools: [{ callId: 'c1', name: 'read_file', args: 'a.ts', status: 'ok', meta: '10ms', body: 'ok', agentId: null }],
    toolIndex: {},
    thinking: null,
    commentaries: [],
    reply: { text: '', preview: '', live: false },
    blocks: [
      { blockId: 'b-tool', kind: 'tool', settled: true, revision: 1, toolCall: { callId: 'c1', name: 'read_file', args: 'a.ts', status: 'ok', meta: '10ms', body: 'ok' } }
    ],
    stats: null,
    agents: {}
  };
  turn.toolIndex.c1 = turn.tools[0];

  applyBlockPreview(turn, { blockId: 'b-r1', kind: 'reasoning', delta: '第一步分析', revision: 1 }, { timestamp: 100 });
  applyBlockPreview(turn, { blockId: 'b-r1', kind: 'reasoning', delta: '，接着定位热点', revision: 2 }, { timestamp: 120 });
  const incrementalThinking = { ...turn.thinking };
  syncDerivedTurnFields(turn, 120);
  assert.equal(incrementalThinking.text, turn.thinking?.text);
  assert.equal(incrementalThinking.live, true);

  // 未变化工具直接复用原对象引用，避免击穿 ToolGroup React.memo
  const seg1 = groupBlocksForDisplay(turn.blocks, turn);
  const seg2 = groupBlocksForDisplay(turn.blocks, turn);
  assert.equal(seg1[0].kind, 'tools');
  assert.equal(seg1[0].tools[0], turn.tools[0]);
  assert.equal(seg2[0].tools[0], turn.tools[0]);

  // 边界回归：空未定稿块、非前缀重写与乱序 ordinal 必须与全量 syncDerivedTurnFields 100% 一致
  const edgeTurn = {
    key: 'turn:edge', type: 'turn', start: 1, end: 1, runIds: ['r1'],
    tools: [], toolIndex: {}, thinking: null, commentaries: [],
    reply: { text: '', preview: '', live: false }, blocks: [], stats: null, agents: {}
  };
  applyBlockPreview(edgeTurn, { blockId: 'b-empty-r', ordinal: 0, kind: 'reasoning', delta: '', revision: 1 }, { timestamp: 100 });
  const afterEmptyReasoning = structuredClone({ thinking: edgeTurn.thinking, reply: edgeTurn.reply });
  syncDerivedTurnFields(edgeTurn, 100);
  assert.deepEqual(afterEmptyReasoning, { thinking: edgeTurn.thinking, reply: edgeTurn.reply }, '空未定稿 reasoning 不得伪造 live=true');

  applyBlockPreview(edgeTurn, { blockId: 'b-txt', ordinal: 2, kind: 'text', phase: 'final', delta: '原始前缀内容', revision: 1 }, { timestamp: 110 });
  applyBlockEvent(edgeTurn, { blockId: 'b-txt', ordinal: 2, kind: 'text', phase: 'final', text: '替换为更短文本', settled: false, revision: 2 }, { timestamp: 115 });
  const afterRewrite = structuredClone({ reply: edgeTurn.reply });
  syncDerivedTurnFields(edgeTurn, 115);
  assert.deepEqual(afterRewrite, { reply: edgeTurn.reply }, '非前缀重写 text 必须回退全量同步不破坏 preview');

  applyBlockEvent(edgeTurn, { blockId: 'b-early', ordinal: 1, kind: 'text', phase: 'commentary', text: '更早序号的说明', settled: true, revision: 1 }, { timestamp: 120 });
  const afterOutOfOrder = structuredClone({ commentaries: edgeTurn.commentaries, reply: edgeTurn.reply });
  syncDerivedTurnFields(edgeTurn, 120);
  assert.deepEqual(afterOutOfOrder, { commentaries: edgeTurn.commentaries, reply: edgeTurn.reply }, '乱序 ordinal 到达后保持升序不变量');

  // 连续历史无回复 turn 合并在 Immer 递归冻结态下不抛错且保持引用稳定
  const deepFreeze = (obj) => {
    if (!obj || typeof obj !== 'object') return obj;
    Object.freeze(obj);
    for (const value of Object.values(obj)) deepFreeze(value);
    return obj;
  };
  const t1 = deepFreeze({
    key: 't1', type: 'turn', start: 1, end: 2, runIds: ['r1'], tools: [], toolIndex: {},
    thinking: { text: '先查日志', live: false, action: '' }, reply: { text: '', preview: '', live: false },
    blocks: [{ blockId: 'b1', kind: 'reasoning', text: '先查日志', settled: true, revision: 1 }],
    stats: null, agents: {}
  });
  const t2 = deepFreeze({
    key: 't2', type: 'turn', start: 3, end: 4, runIds: ['r1'], tools: [], toolIndex: {}, thinking: null,
    reply: { text: '完成', preview: '', live: false },
    blocks: [{ blockId: 'b2', kind: 'text', text: '完成', settled: true, revision: 1 }],
    stats: null, agents: {}
  });
  const t3 = deepFreeze({
    key: 't3', type: 'turn', start: 5, end: 6, runIds: ['r2'], tools: [], toolIndex: {}, thinking: null,
    reply: { text: '流式A', preview: '', live: true },
    blocks: [{ blockId: 'b3', kind: 'text', text: '流式A', settled: false, revision: 1 }],
    stats: null, agents: {}
  });
  const t3Next = deepFreeze({
    ...t3,
    reply: { text: '流式AB', preview: '', live: true },
    blocks: [{ blockId: 'b3', kind: 'text', text: '流式AB', settled: false, revision: 2 }]
  });
  const d1 = buildThreadDisplay([t1, t2, t3]);
  const d2 = buildThreadDisplay([t1, t2, t3Next]);
  assert.equal(d1.rows.length, 2);
  assert.equal(d1.rows[0], d2.rows[0], '末尾流式更新不得重建已合并的历史回合对象');

  // sticky regex 词法高亮保持完整拼接一致且识别关键字/函数/数字/CSS hex
  const tsLine = 'const total = compute(42, "ok"); // note';
  const tsTokens = tokenizeCodeLine(tsLine, 'ts');
  assert.equal(tsTokens.map(t => t.text).join(''), tsLine);
  assert.equal(tsTokens.find(t => t.text === 'const')?.kind, 'kw');
  assert.equal(tsTokens.find(t => t.text === 'compute')?.kind, 'fn');
  assert.equal(tsTokens.find(t => t.text === '42')?.kind, 'num');

  const cssLine = '  color: #3ecf8e; @media (max-width: 640px)';
  const cssTokens = tokenizeCodeLine(cssLine, 'css');
  assert.equal(cssTokens.map(t => t.text).join(''), cssLine);
  assert.equal(cssTokens.find(t => t.text === 'color')?.kind, 'attr');
  assert.equal(cssTokens.find(t => t.text === '#3ecf8e')?.kind, 'num');
  assert.equal(cssTokens.find(t => t.text === '@media')?.kind, 'kw');
});

test('Wave 2: run.retrying 写入完整重试进度并在首块流式输出或结束时清除', () => {
  const s = createDraft();
  applyEvent(s, { sequence: 1, type: 'run.started', runId: 'r-retry', timestamp: '2026-12-10T05:00:00Z', payload: { input: '测试重试' } }, { live: true });
  applyEvent(s, {
    sequence: 2,
    type: 'run.retrying',
    runId: 'r-retry',
    timestamp: '2026-12-10T05:00:01Z',
    payload: { attempt: 2, maxAttempts: 5, delayMs: 4000, reason: 'HTTP 429 rate_limit_exceeded' }
  }, { live: true });
  assert.equal(s.modelRetry?.attempt, 2);
  assert.equal(s.modelRetry?.maxAttempts, 5);
  assert.equal(s.modelRetry?.reason, 'HTTP 429 rate_limit_exceeded');
  assert.ok(s.modelRetry?.until > 0);

  applyEvent(s, {
    sequence: 3,
    type: 'assistant.block.preview',
    runId: 'r-retry',
    previewId: 'p1',
    previewOffset: 1,
    payload: { blockId: 'r-retry:1:0', ordinal: 0, kind: 'text', revision: 1, delta: '恢复输出' }
  }, { live: true });
  assert.equal(s.modelRetry, null, '首字恢复输出后应立即清除重试等待状态');
  assert.equal(s.modelRetryUntil, 0);

  // 再次重试后若直接 run.failed，也应清除 modelRetry
  applyEvent(s, {
    sequence: 4,
    type: 'run.retrying',
    runId: 'r-retry',
    timestamp: '2026-12-10T05:00:05Z',
    payload: { attempt: 3, maxAttempts: 5, delayMs: 5000, reason: 'HTTP 429' }
  }, { live: true });
  assert.equal(s.modelRetry?.attempt, 3);
  applyEvent(s, {
    sequence: 5,
    type: 'run.failed',
    runId: 'r-retry',
    timestamp: '2026-12-10T05:00:10Z',
    payload: { error: 'HTTP 429' }
  }, { live: true });
  assert.equal(s.modelRetry, null, '运行失败结算后应清除重试等待状态');
  assert.equal(s.modelRetryUntil, 0);

  assert.equal(
    formatRetryReason('模型接口返回 HTTP 429：{"error":{"message":"Rate limit exceeded","type":"rate_limit_error"}}'),
    '模型接口返回 HTTP 429：Rate limit exceeded',
    '429 重试副文应自动提取 JSON 错误信息而非原样贴出 JSON'
  );
  assert.equal(
    isRedundantFailureFallback('本轮未能完整结束（MODEL_ERROR）：模型调用失败'),
    true,
    '应识别 AgentLoop 失败兜底正文以便去重'
  );
  assert.equal(isRedundantFailureFallback('正常模型回答内容'), false);
});
