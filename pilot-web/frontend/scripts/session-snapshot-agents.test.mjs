import assert from 'node:assert/strict';
import { test } from 'node:test';

globalThis.localStorage = { getItem: () => null, setItem() {}, removeItem() {} };
globalThis.window = { fetch: async () => { throw Error('unexpected network'); } };
globalThis.document = { title: '', hidden: false, querySelector: () => null };
globalThis.EventSource = class FakeEventSource {
  constructor() { this.readyState = 1; }
  addEventListener() {}
  close() { this.readyState = 2; }
};
globalThis.requestAnimationFrame = () => 1;
globalThis.cancelAnimationFrame = () => {};

const { initialThread, applyEvent } = await import('../src/thread-reducer.js');
const { useStore, closeStreams } = await import('../src/store.js');
const { api } = await import('../src/api.js');

// 回归：会话 LRU 缓存切回后，子代理执行步骤与活动流不能再消失。

function makeDraft(events = []) {
  const draft = {
    thread: initialThread(), timeline: [], pendingInputs: [], queue: [], streamCard: null,
    ui: { notice: null }, running: false, cancelling: false, pausing: false, lastOutcome: null,
    pendingApprovals: {}, pendingQuestions: {}, pendingArbitrations: {}
  };
  for (const event of events) applyEvent(draft, event, { live: false });
  return draft;
}

test('切回已访问的会话：LRU 快照保留 agents 与 timeline', async () => {
  const saved = useStore.getState();
  const originalApi = { ...api };
  api.session = async (id) => ({ id, title: id, workspace: '/workspace/pilot', status: 'IDLE', running: false, historyRevision: 1 });
  api.history = async (id) => ({
    events: [
      { sequence: 1, type: 'run.started', runId: `run_${id}`, payload: { input: `来自 ${id}` } },
      { sequence: 2, type: 'subagent.started', runId: `run_${id}`, payload: { agentId: 'agent-a', task: '读代码' } },
      { sequence: 3, type: 'tool.started', runId: `run_${id}`, payload: { callId: 'c1', name: 'grep', summary: 'src', agentId: 'agent-a' } },
      { sequence: 4, type: 'tool.completed', runId: `run_${id}`, payload: { callId: 'c1', resultSummary: 'ok', latencyMs: 7 } },
      { sequence: 5, type: 'run.completed', runId: `run_${id}`, payload: { summary: 'ok' } }
    ],
    hasMore: false, hasNewer: false, total: 5, historyRevision: 1, runChanges: {}
  });
  api.task = async () => null;
  api.queue = async () => ({ items: [], messages: [], held: false, waitingReason: '' });
  api.context = async () => null;
  api.sessions = async () => [];
  api.projects = async () => ({ items: [] });

  const draft = makeDraft([
    { sequence: 1, type: 'run.started', runId: 'run_a', payload: { input: '会话 A' } },
    { sequence: 2, type: 'run.completed', runId: 'run_a', payload: { summary: 'ok' } }
  ]);
  useStore.setState({
    sessionId: 'ses-a', sessionTitle: 'A', sessionEpoch: 1, historyRevision: 1, sessionLoading: false,
    thread: draft.thread, requestReports: draft.requestReports, latestContextReport: draft.latestContextReport,
    agents: { 'agent-a': { id: 'agent-a', name: '侦察', status: 'completed', tools: [{ callId: 'c1', name: 'grep', args: '', status: 'ok', meta: '7 ms', body: 'ok', agentId: 'agent-a' }], result: '已读代码' } },
    timeline: [{ key: 'tl-1', sequence: 2, type: 'run', status: 'ok', title: '运行完成', tone: 'ok' }],
    connectEvents: () => {}, loadSessions: async () => [], loadTask: async () => {},
    loadQueue: async () => {}, refreshContext: async () => {}, loadFiles: async () => {},
    loadWorkspaceChanges: async () => {}, loadNotes: async () => {}
  });

  try {
    await useStore.getState().activate('ses-b');
    // 切回缓存命中：子代理与活动流要立即呈现，而不是等后台重建。
    const back = useStore.getState().activate('ses-a');
    assert.equal(useStore.getState().agents['agent-a']?.tools?.[0]?.callId, 'c1', '切回后 AgentDock 仍有子代理执行步骤');
    assert.equal(useStore.getState().timeline.length, 1, '切回后活动流不整段消失');
    assert.deepEqual(useStore.getState().agents['agent-a'].tools.map((tool) => tool.name), ['grep']);
    await back;
  } finally {
    closeStreams();
    Object.assign(api, originalApi);
    useStore.setState(saved);
  }
});
