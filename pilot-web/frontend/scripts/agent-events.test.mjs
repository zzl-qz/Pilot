import test from 'node:test';
import assert from 'node:assert/strict';
import { produce } from 'immer';
import React from 'react';
import { renderToStaticMarkup } from 'react-dom/server';
import { HypothesisLedgerStrip } from '../src/components/HypothesisLedgerStrip.js';
import { applyEvent, initialThread, appendHistoryPage } from '../src/thread-reducer.js';
import { agentStatusLabel, summarizeAgents } from '../src/lib/agents.js';

// 使用真实 Immer 更新，普通可变对象会掩盖 thread.agents 与根 agents 的别名失效。
function session(live = true) {
  let state = { thread: initialThread(), ui: {}, timeline: [], agents: {}, pendingInputs: [], queue: [], pendingApprovals: {}, pendingArbitrations: {}, contextStatus: null };
  let sequence = 0;
  return {
    get state() { return state; },
    send(type, payload = {}, runId = 'run-a') {
      state = produce(state, draft => applyEvent(draft, { type, payload, runId, sequence: ++sequence, timestamp: 1700000000000 + sequence * 1000 }, { live }));
      return state;
    },
    agent(id) { return state.thread.rows.find(row => row.agents?.[id])?.agents[id]; }
  };
}

for (const live of [true, false]) {
  test(`${live ? 'SSE' : '历史回放'}：主上下文跟踪规划和执行，晚到的其他运行用量不覆盖当前任务`, () => {
    const s = session(live);
    s.send('run.started', { input: '任务甲' });
    s.send('run.usage', { modelRequests: 1, contextTokens: 60, contextLimit: 100 });
    s.send('run.completed', { finalText: '任务甲已交付' });
    s.send('run.started', { input: '任务乙' }, 'run-b');
    for (const [startedAt, purpose] of ['planning', 'execution', 'browser', 'adversarial-review'].entries()) {
      s.send('model.request', { report: { id: purpose, purpose, startedAt } }, 'run-b');
      assert.equal(s.state.latestContextReport?.purpose, startedAt === 0 ? 'planning' : 'execution');
    }
    s.send('run.usage', { modelRequests: 4, contextTokens: 40, contextLimit: 100 }, 'run-b');
    s.send('run.usage', { modelRequests: 2, contextTokens: 60, contextLimit: 100 });
    assert.equal(s.state.runUsage.runId, 'run-b');
    assert.equal(s.state.contextStatus.usedTokens, 40);
    assert.equal(s.state.thread.rows.find(row => row.runIds?.includes('run-a')).stats.modelRequests, 2);
  });

  test(`${live ? 'SSE' : '历史回放'}：假设条保留核验来源，拒绝旧轮次和上次运行迟到的事件`, () => {
    const s = session(live);
    s.send('run.started', { input: '排查重复提交' });
    const legacy = { hypothesisId: 'H1', title: '按钮双击', status: 'OPEN', round: 1 };
    s.send('hypothesis.updated', legacy);
    assert.equal(s.state.hypotheses.H1.title, legacy.title);
    s.send('hypothesis.updated', {
      ...legacy, status: 'REFUTED', round: 2, evidenceCallId: 'clicks', evidenceVersion: 3,
      evidence: 'clicks=1 requests=2', reason: '一次点击也发出了两次请求'
    });
    s.send('hypothesis.updated', legacy);
    const current = s.state.hypotheses.H1;
    assert.equal(current.status, 'REFUTED');
    assert.equal(current.evidenceCallId, 'clicks');
    assert.equal(current.evidenceVersion, 3);
    assert.equal(current.reason, '一次点击也发出了两次请求');
    const html = renderToStaticMarkup(React.createElement(HypothesisLedgerStrip, { hypotheses: s.state.hypotheses }));
    assert.match(html, /已证伪 · R2/);
    assert.match(html, /<code>clicks<\/code> · v3/);
    assert.match(html, /一次点击也发出了两次请求/);
    s.send('run.started', { input: '检查刷新路径' }, 'run-b');
    assert.deepEqual(s.state.hypotheses, {});
    s.send('hypothesis.updated', { ...legacy, title: '刷新触发' }, 'run-b');
    s.send('hypothesis.updated', { ...legacy, round: 4 });
    assert.equal(s.state.hypotheses.H1.title, '刷新触发');
  });

  for (const ok of [true, false]) test(`${live ? 'SSE' : '历史回放'}：${ok ? '完成' : '失败'}同步线程与全局状态`, () => {
    const s = session(live);
    s.send('run.started', { input: '检查附件入口' });
    s.send('subagent.started', { agentId: 'agent-a', task: '检查附件' });
    for (let i = 0; i < 6; i++) s.send('model.request', { report: { id: `r${i}`, purpose: 'subagent', status: 'completed' } });
    s.send('subagent.finished', { agentId: 'agent-a', result: '检查完毕', ok });
    assert.equal(s.agent('agent-a').status, ok ? 'done' : 'failed');
    assert.equal(s.state.agents['agent-a'].status, s.agent('agent-a').status);
    assert.equal(s.state.agents['agent-a'].result, '检查完毕');
    assert.equal(Object.keys(s.state.agents).length, 1);
    assert.equal(summarizeAgents(Object.values(s.state.agents)).running, 0);
    assert.equal(s.state.requestReports.length, 6);
  });

  for (const type of ['run.completed', 'run.failed']) test(`${live ? 'SSE' : '历史回放'}：${type} 中止未结束子任务但保留已完成状态`, () => {
    const s = session(live);
    s.send('run.started', { input: '检查附件入口' });
    s.send('subagent.started', { agentId: 'done', task: '检查文件' });
    s.send('subagent.finished', { agentId: 'done', ok: true });
    s.send('subagent.started', { agentId: 'pending', task: '检查桌面端' });
    s.send(type, { code: 'CANCELLED' });
    assert.equal(s.agent('pending').status, 'stopped');
    assert.equal(s.state.agents.pending.status, 'stopped');
    assert.equal(s.state.agents.done.status, 'done');
    assert.equal(summarizeAgents(Object.values(s.state.agents)).running, 0);
  });
}

test('重复开始事件不新增智能体，迟到的完成事件归属原回合', () => {
  const s = session();
  s.send('run.started', { input: '第一轮' });
  s.send('subagent.started', { agentId: 'old', task: '检查旧任务' });
  s.send('subagent.started', { agentId: 'old', task: '检查旧任务' });
  s.send('run.failed', { code: 'CANCELLED' });
  s.send('user.message', { input: '第二轮' }, 'run-b');
  s.send('run.started', { input: '第二轮' }, 'run-b');
  s.send('subagent.started', { agentId: 'new', task: '新任务' }, 'run-b');
  s.send('subagent.finished', { agentId: 'old', result: '旧任务结论', ok: true });
  assert.equal(s.agent('old').status, 'done');
  assert.equal(s.state.agents.old.status, 'done');
  assert.equal(s.state.agents.new.status, 'running');
  assert.equal(Object.keys(s.state.agents).length, 2);
});

test('旧的 interrupted 状态与停止状态均有明确文案', () => {
  assert.equal(agentStatusLabel('interrupted'), '已中止');
  assert.equal(summarizeAgents([{ status: 'interrupted' }, { status: 'stopped' }]).stopped, 2);
});

test('子任务触顶阶段交付时标为 partial 而不是失败，并汇总为阶段交付', () => {
  for (const live of [true, false]) {
    const s = session(live);
    s.send('run.started', { input: '分析大型仓库结构' });
    s.send('subagent.started', { agentId: 'agent-p', name: '查 harness 附件 UI', task: '检查附件 UI' });
    s.send('subagent.finished', {
      agentId: 'agent-p',
      ok: false,
      partial: true,
      stopReason: 'MAX_STEPS',
      summary: '[子代理阶段结算：达到探索步数上限]\n\n已定位 AttachmentRail.tsx:42'
    });
    assert.equal(s.agent('agent-p').status, 'partial');
    assert.equal(s.agent('agent-p').stopReason, 'MAX_STEPS');
    assert.equal(s.state.agents['agent-p'].status, 'partial');
    assert.equal(agentStatusLabel('partial'), '阶段交付');
    const summary = summarizeAgents(Object.values(s.state.agents));
    assert.equal(summary.failed, 0);
    assert.equal(summary.partial, 1);
    assert.match(summary.text, /1 阶段交付/);
    assert.doesNotMatch(summary.text, /失败/);
  }
});
