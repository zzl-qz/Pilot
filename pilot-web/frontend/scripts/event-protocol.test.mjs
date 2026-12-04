import test from 'node:test';
import assert from 'node:assert/strict';
import { produce } from 'immer';
import { EVENT_TYPES } from '../src/event-types.js';
import { initialThread, applyEvent } from '../src/thread-reducer.js';

const start = ['run.started', { input: '任务' }];
const agent = ['subagent.started', { agentId: 'a', task: '子任务', name: '检查' }];
const approval = ['approval.required', { callId: 'c', name: 'write_file', argsSummary: '文件' }];
const tool = ['tool.started', { callId: 'c', name: 'read_file', summary: '文件' }];
const arbitration = ['arbitration.required', { arbitrationId: 'arb', kind: 'conflict', taskId: 't', options: ['保留'], report: '冲突报告' }];
const turn = state => state.thread.rows.findLast(row => row.type === 'turn');
const cases = [
  ['run.started', start[1], [], state => { assert.equal(state.running, true); assert.equal(state.thread.rows[0].text, '任务'); }],
  ['run.usage', { inputTokens: 100, outputTokens: 10, cachedInputTokens: 50, contextTokens: 20, contextLimit: 100, modelRequests: 1, exact: true }, [start], state => { assert.equal(state.runUsage.cachedInputTokens, 50); assert.equal(state.contextStatus.percent, 20); }],
  ['model.request', { report: { id: 'request', purpose: 'main', startedAt: 1 } }, [start], state => assert.equal(state.latestContextReport.id, 'request')],
  ['execution.updated', { mode: 'DIRECT', phase: 'EXECUTING' }, [], state => assert.equal(state.thread.rows.length, 0)],
  ['assistant.delta', { text: '正式内容' }, [start], state => assert.equal(turn(state).reply.text, '正式内容')],
  ['assistant.preview', { text: '预览' }, [start], state => { assert.equal(turn(state).reply.preview, '预览'); assert.equal(state.thread.cursor, 1); }],
  ['assistant.reasoning', { text: '推理' }, [start], state => assert.equal(turn(state).thinking.text, '推理')],
  ['assistant.block', { blockId: 'r:0:0', ordinal: 0, kind: 'text', revision: 2, text: '块正文', settled: true, phase: 'final' }, [start], state => {
    assert.equal(turn(state).hasNativeBlocks, true);
    assert.equal(turn(state).blocks[0].blockId, 'r:0:0');
    assert.equal(turn(state).reply.text, '块正文');
  }],
  ['assistant.block.preview', { blockId: 'r:0:0', ordinal: 0, kind: 'text', revision: 1, delta: '块预览' }, [start], state => {
    assert.equal(turn(state).hasNativeBlocks, true);
    assert.equal(turn(state).reply.preview, '块预览');
    assert.equal(state.thread.cursor, 1);
  }],
  ['context.compacted', { coveredMessages: 2, charactersBefore: 200, charactersAfter: 30, summary: '摘要' }, [], state => assert.equal(state.thread.rows[0].summary, '摘要')],
  ['plan.updated', { plan: [{ step: '验证', status: 'pending' }] }, [start], state => assert.equal(state.planItems[0].step, '验证')],
  ['run.steered', { input: '新方向', attachments: [], imagePositions: [] }, [start], state => assert.equal(state.thread.rows.at(-1).steered, true)],
  ['run.continued', { attempt: 1, maxAttempts: 3, reason: '继续' }, [start, ['run.failed', { code: 'MAX_STEPS', message: '暂停' }]], state => { assert.equal(state.running, true); assert.equal(state.thread.rows.find(row => row.type === 'result').continued, true); }],
  ['run.retrying', { attempt: 1, delayMs: 100, reason: '重试' }, [start], state => assert.ok(state.modelRetryUntil > 0)],
  ['subagent.started', agent[1], [start], state => assert.equal(state.agents.a.status, 'running')],
  ['subagent.finished', { agentId: 'a', summary: '真实协议结论', ok: true, childSessionId: 'ses_child', worktreePath: '/tmp/wt', worktreeBranch: 'pilot/wt_1', changedFiles: ['src/a.ts'] }, [start, agent], state => {
    assert.equal(state.agents.a.status, 'done');
    assert.equal(state.agents.a.result, '真实协议结论');
    assert.equal(state.agents.a.childSessionId, 'ses_child');
    assert.equal(state.agents.a.worktreeBranch, 'pilot/wt_1');
    assert.deepEqual(state.agents.a.changedFiles, ['src/a.ts']);
  }],
  ['task.updated', { taskId: 't', title: '任务契约', status: 'running', detail: '进行中' }, [], state => {
    assert.equal(state.task, undefined, '子任务更新不得污染主任务契约');
    assert.equal(state.timeline[0].title, '子任务 · 任务契约');
    assert.equal(state.timeline[0].status, 'running');
  }],
  ['multi.budget', { dispatchId: 'd', status: 'stopped', maxTotalTokens: 100, maxDispatchSeconds: 20, usedTokens: 100, estimatedTokens: 10, reservedTokens: 0, inFlightRequests: 0, cancellationRequested: true }, [], state => assert.equal(state.timeline[0].status, '软停止')],
  ['sandbox.diff', { sandboxId: 'box', agentId: 'a', taskId: 't', path: 'a.ts', added: 1, removed: 0 }, [], state => assert.equal(state.thread.rows[0].sandboxId, 'box')],
  ['arbitration.required', arbitration[1], [], state => { assert.equal(state.thread.rows[0].detail, '冲突报告'); assert.ok(state.pendingArbitrations.arb); }],
  ['arbitration.resolved', { arbitrationId: 'arb', choice: '保留' }, [arbitration], state => { assert.equal(state.thread.rows[0].resolution, '保留'); assert.equal(state.pendingArbitrations.arb, undefined); }],
  ['tool.started', tool[1], [start], state => assert.equal(turn(state).tools[0].status, 'run')],
  ['approval.required', approval[1], [start], state => { assert.ok(state.pendingApprovals.c); assert.equal(turn(state).tools[0].status, 'wait'); }],
  ['approval.resolved', { callId: 'c', decision: 'APPROVED' }, [start, approval], state => { assert.equal(state.pendingApprovals.c, undefined); assert.equal(turn(state).tools[0].status, 'run'); }],
  ['tool.completed', { callId: 'c', resultSummary: '内容', latencyMs: 10 }, [start, tool], state => { assert.equal(turn(state).tools[0].status, 'ok'); assert.equal(turn(state).tools[0].body, '内容'); }],
  ['run.failed', { code: 'MODEL_ERROR', message: '失败', retryable: false }, [start, tool], state => { assert.equal(state.lastOutcome, 'MODEL_ERROR'); assert.equal(turn(state).tools[0].status, 'interrupted'); }],
  ['run.ended', { outcome: 'PARTIAL', code: 'TASK_INCOMPLETE', summary: '部分交付', changedFiles: ['a.ts'], checks: [], planDone: 1, planTotal: 3, openSteps: ['验证'], blockedSteps: [], nextActions: ['继续'], resumable: true }, [start], state => {
    const row = state.thread.rows.at(-1);
    assert.equal(state.lastOutcome, 'PARTIAL');
    assert.equal(row.title, '本轮部分交付');
    assert.equal(row.changedFiles[0].path, 'a.ts');
    assert.equal(row.resumable, true);
  }],
  ['run.cancelled', { reason: '取消' }, [start], state => { assert.equal(state.running, false); assert.equal(state.thread.rows.at(-1).title, '运行已取消'); }],
  ['run.completed', { summary: '完成', changedFiles: [], checks: [] }, [start], state => { assert.equal(state.lastOutcome, 'completed'); assert.equal(state.thread.rows.at(-1).title, '执行结束'); }]
];
test('协议回归覆盖每个已注册的 SSE 类型且没有重复', () => {
  assert.deepEqual(cases.map(item => item[0]).toSorted(), [...EVENT_TYPES].sort());
});
test('工具行保留来源 runId，方便直接打开本轮文件差异', () => {
  let state = { thread: initialThread(), ui: { notice: null }, timeline: [], pendingInputs: [], queue: [],
    pendingApprovals: {}, pendingArbitrations: {}, agents: {}, running: false, runUsage: null, contextStatus: null };
  state = produce(state, draft => applyEvent(draft,
    { type: 'run.started', payload: { input: '任务' }, sequence: 1, runId: 'run-1' }, { live: true }));
  state = produce(state, draft => applyEvent(draft,
    { type: 'tool.started', payload: { callId: 'c', name: 'edit_file', summary: 'src/a.ts' }, sequence: 2, runId: 'run-1' }, { live: true }));
  assert.equal(turn(state).tools[0].runId, 'run-1');
});
for (const [type, payload, before, verify] of cases) {
  for (const live of [true, false]) test(`${type} 在${live ? '实时' : '回放'}中保持业务结果`, () => {
    let state = { thread: initialThread(), ui: { notice: null }, timeline: [], pendingInputs: [], queue: [], pendingApprovals: {}, pendingArbitrations: {}, agents: {}, running: false, runUsage: null, contextStatus: null };
    let sequence = 0;
    for (const [name, data] of [...before, [type, payload]]) {
      const event = { type: name, payload: data, sequence: ++sequence, runId: 'r', timestamp: '2026-11-06T00:00:00Z' };
      state = produce(state, draft => applyEvent(draft, event, { live }));
    }
    verify(state);
    if (['assistant.preview', 'assistant.reasoning', 'assistant.block.preview'].includes(type)) assert.ok(state.thread.windowEvents.every(event => event.type !== type));
    else assert.equal(state.thread.windowEvents.at(-1).type, type);
  });
}
test('一轮结束时，前面几段里还在转的工具一起停住', () => {
  let state = { thread: initialThread(), ui: { notice: null }, timeline: [], pendingInputs: [], queue: [], pendingApprovals: {}, pendingArbitrations: {}, agents: {}, running: false, runUsage: null };
  let sequence = 0;
  const apply = (type, payload) => {
    state = produce(state, draft => applyEvent(draft, { type, payload, sequence: ++sequence, runId: 'r', timestamp: '2026-11-18T00:00:00Z' }, { live: true }));
  };
  apply('run.started', { input: '任务' });
  apply('tool.started', { callId: 'a', name: 'command_status', summary: 'taskId=cmd_old,waitSeconds=5' });
  apply('run.steered', { input: '继续看', attachments: [], imagePositions: [] });
  assert.equal(state.thread.rows.find(row => row.type === 'turn').tools[0].status, 'interrupted');
  apply('tool.started', { callId: 'b', name: 'command_status', summary: 'taskId=cmd_old,waitSeconds=5' });
  apply('run.failed', { code: 'TASK_INCOMPLETE', message: '计划仍有未完成项' });
  const turns = state.thread.rows.filter(row => row.type === 'turn');
  assert.equal(turns.length, 2);
  assert.equal(turns[0].tools[0].status, 'interrupted');
  assert.equal(turns[1].tools[0].status, 'interrupted');
  assert.equal(state.running, false);
});
test('主任务取消后，底部 dock 里还在跑的子智能体一并停住', () => {
  let state = { thread: initialThread(), ui: { notice: null }, timeline: [], pendingInputs: [], queue: [], pendingApprovals: {}, pendingArbitrations: {}, agents: {}, running: false };
  let sequence = 0;
  const apply = (type, payload) => {
    state = produce(state, draft => applyEvent(draft, { type, payload, sequence: ++sequence, runId: 'r', timestamp: '2026-11-18T00:00:00Z' }, { live: true }));
  };
  apply('run.started', { input: '任务' });
  apply('subagent.started', { agentId: 'agent_alive', task: '还在跑', name: '检查' });
  assert.equal(state.agents.agent_alive.status, 'running');
  apply('run.cancelled', { reason: '取消' });
  assert.equal(state.running, false);
  assert.equal(state.agents.agent_alive.status, 'stopped');
});

test('计划没做完按可继续展示，不写成运行失败', () => {
  let state = { thread: initialThread(), ui: { notice: null }, timeline: [], pendingInputs: [], queue: [], pendingApprovals: {}, pendingArbitrations: {}, agents: {}, running: false };
  state = produce(state, draft => applyEvent(draft, { type: 'run.started', payload: { input: '任务' }, sequence: 1, runId: 'r' }, { live: true }));
  state = produce(state, draft => applyEvent(draft, { type: 'run.failed', payload: { code: 'TASK_INCOMPLETE', message: '计划仍有未完成项；已保存进度，可继续执行。' }, sequence: 2, runId: 'r' }, { live: true }));
  const row = state.thread.rows.find(item => item.type === 'result');
  assert.equal(row.title, '还有步骤没做完');
  assert.equal(row.resumable, true);
  assert.equal(row.tone, 'warn');
});
test('未知历史事件保留游标和原记录而不新增可见行', () => {
  const state = { thread: initialThread(), ui: {}, timeline: [] };
  applyEvent(state, { type: 'future.event', sequence: 7, payload: {} }, { live: false });
  assert.equal(state.thread.cursor, 7); assert.equal(state.thread.windowEvents[0].type, 'future.event'); assert.equal(state.thread.rows.length, 0);
});
for (const decision of ['APPROVED', 'DENIED']) test(`真实工具审批事件顺序在 Immer 中保持列表与索引一致：${decision}`, () => {
  let state = { thread: initialThread(), ui: {}, timeline: [], pendingInputs: [], queue: [], pendingApprovals: {}, agents: {} };
  let sequence = 0;
  const apply = ([type, payload]) => {
    state = produce(state, draft => applyEvent(draft, { type, payload, sequence: ++sequence, runId: 'r' }, { live: true }));
  };
  apply(start); apply(tool); apply(approval);
  assert.ok(turn(state).tools.every(row => row.status === 'wait'));
  apply(['approval.resolved', { callId: 'c', decision }]);
  assert.ok(turn(state).tools.every(row => row.status === (decision === 'APPROVED' ? 'run' : 'error')));
  apply(['tool.completed', { callId: 'c', resultSummary: decision === 'APPROVED' ? '内容' : 'ERROR: 用户拒绝', latencyMs: 10 }]);
  assert.ok(turn(state).tools.every(row => row.status === (decision === 'APPROVED' ? 'ok' : 'error')));
  assert.equal(turn(state).toolIndex.c.body, turn(state).tools[0].body);
});
