import test from 'node:test';
import assert from 'node:assert/strict';
import { produce } from 'immer';
import { initialThread, prependHistoryPage, appendHistoryPage, advanceHistoryCursor, liveRunState, keepLiveRunState } from '../src/thread-reducer.js';

// 回归：历史跳转/向后翻页不能破坏实时 SSE 游标，也不能让中间一段历史永久不可达。

const iso = (seconds) => new Date(Date.parse('2026-12-01T00:00:00Z') + seconds * 1000).toISOString();
const event = (type, payload, sequence, runId = 'old-run') => ({ type, payload, sequence, runId, timestamp: iso(sequence) });

function emptyState() {
  return {
    thread: initialThread(), ui: {}, timeline: [], pendingInputs: [], queue: [],
    pendingApprovals: {}, pendingQuestions: {}, agents: {}, running: false, runUsage: null, planItems: []
  };
}

// 中间那段（5~9）从未加载：锚点窗口只拿到 1~2 与 10。
const anchorPage = [event('run.started', { input: '旧任务' }, 10)];

test('锚点跳转不把正在跑的这一轮推成已结束，也不清空待审批与子代理', () => {
  const base = produce(emptyState(), (draft) => {
    draft.running = true;
    draft.runId = 'live-run';
    draft.runStartedAt = 9000;
    draft.runUsage = { runId: 'live-run', modelRequests: 3 };
    draft.planItems = [{ text: '第一步', status: 'running' }];
    draft.pendingApprovals = { 'call-1': { callId: 'call-1', name: 'run_command', args: '' } };
    draft.agents = { 'agent-a': { id: 'agent-a', status: 'running', tools: [], result: '' } };
  });
  const live = liveRunState(base);
  const next = produce(base, (draft) => {
    prependHistoryPage(draft, anchorPage);
    keepLiveRunState(draft, live);
  });
  assert.equal(next.running, true, '仍在跑的运行不能被历史事件改成已结束');
  assert.equal(next.runId, 'live-run');
  assert.equal(next.planItems.length, 1);
  assert.deepEqual(Object.keys(next.pendingApprovals), ['call-1'], '待审批命令不能在翻历史时被清掉');
  assert.equal(next.agents['agent-a'].status, 'running');
});

test('锚点窗口的游标不落后于已看到的实时位置', () => {
  const base = produce(emptyState(), (draft) => { draft.thread.cursor = 4; });
  const next = produce(base, (draft) => { prependHistoryPage(draft, anchorPage); });
  assert.equal(next.thread.cursor, 4, '前插更早的页不推进游标');
  assert.equal(advanceHistoryCursor({ cursor: 4 }, [event('run.started', {}, 10)]), 10);
});

test('向后翻页推进 thread.cursor，重连不会从旧位置再回放一遍', () => {
  const base = produce(emptyState(), (draft) => { draft.thread.cursor = 10; });
  const page = [event('run.started', { input: '下一轮' }, 11, 'next-run'), event('run.completed', {}, 12, 'next-run')];
  const next = produce(base, (draft) => { appendHistoryPage(draft, page); });
  assert.equal(next.thread.cursor, 12, '游标要推到这一页的末尾');
  const again = produce(next, (draft) => { appendHistoryPage(draft, page); });
  assert.equal(again.thread.cursor, 12, '重复页不改变游标');
  assert.equal(again.thread.windowEvents.filter(item => item.sequence === 12).length, 1, '重复页不重复入窗');
});

test('更早的页不会把游标往回拨', () => {
  const base = produce(emptyState(), (draft) => { draft.thread.cursor = 10; });
  const next = produce(base, (draft) => { appendHistoryPage(draft, [event('run.started', {}, 3)]); });
  assert.equal(next.thread.cursor, 10);
});

test('实时运行态快照是独立副本，重建窗口时不会写回旧对象', () => {
  const base = produce(emptyState(), (draft) => {
    draft.runUsage = { runId: 'r', modelRequests: 1 };
    draft.thread.rows = [];
    draft.agents = { a: { id: 'a', tools: [], result: '' } };
  });
  const live = liveRunState(base);
  live.runUsage.modelRequests = 99;
  assert.equal(base.runUsage.modelRequests, 1, '快照必须是深拷贝');
});

test('锚点窗口重建后游标不回拨到旧页末尾', () => {
  const base = produce(emptyState(), (draft) => {
    draft.thread.cursor = 500;
  });
  const live = liveRunState(base);
  assert.equal(live.cursor, 500, '实时快照要带上跳转前的最大游标');
  const next = produce(base, (draft) => {
    draft.thread = initialThread();
    keepLiveRunState(draft, live);
    draft.thread.cursor = advanceHistoryCursor(draft.thread, anchorPage);
  });
  assert.equal(next.thread.cursor, 500, '重连不能从旧页末尾（10）重新回放');
});

