import test from 'node:test';
import assert from 'node:assert/strict';
globalThis.localStorage = { getItem: () => null, setItem() {}, removeItem() {} };
let fetchHandler = async () => { throw Error('unexpected network'); };
globalThis.window = { fetch: (...args) => fetchHandler(...args) };
globalThis.document = { title: '', hidden: false, querySelector: () => null };
globalThis.requestAnimationFrame = () => 1;
globalThis.cancelAnimationFrame = () => {};
const { useStore, closeStreams } = await import('../src/store.js');
const { initialThread } = await import('../src/thread-reducer.js');
const { canAutoApproveUnsandboxed } = await import('../src/components/composer/ComposerToolbar.js');

const deferred = () => { let resolve; const promise = new Promise(accept => { resolve = accept; }); return { promise, resolve }; };
const isoSec = (seconds) => new Date(Date.parse('2026-12-01T00:00:00Z') + seconds * 1000).toISOString();
const historyEvent = (type, payload, sequence, runId = 'hist-run') => ({ type, payload, sequence, runId, timestamp: isoSec(sequence) });

function reset() {
  useStore.getState().startNewSession();
  useStore.setState({ sessionId: 's', sessionEpoch: 1, thread: initialThread(),
    loadSessions: async () => [], loadTask: async () => {}, loadQueue: async () => {}, refreshContext: async () => {} });
}

/* ---------- 缺陷 1：跨会话完全权限泄漏 ---------- */

test('切会话/新建会话会清空会话级沙箱与权限模式，不留给下一个会话', () => {
  useStore.setState({ sessionSandboxMode: 'DANGER_FULL_ACCESS', sessionSandboxSource: 'SESSION',
    sessionPermissionMode: 'DANGER_FULL_ACCESS', sessionPermissionSource: 'SESSION' });
  useStore.getState().startNewSession();
  const state = useStore.getState();
  assert.equal(state.sessionSandboxMode, null);
  assert.equal(state.sessionSandboxSource, null);
  assert.equal(state.sessionPermissionMode, null);
  assert.equal(state.sessionPermissionSource, null);
});

test('从完全权限会话切到沙箱会话时，模式返回前不自动放行 unsandboxed_once', () => {
  // 上一会话是 DANGER_FULL_ACCESS，切到新会话后新值尚未返回：沿用旧值会误放行。
  assert.equal(canAutoApproveUnsandboxed({ sessionId: 'new', readySessionId: 'old', loading: true, sandboxMode: 'DANGER_FULL_ACCESS' }), false);
  assert.equal(canAutoApproveUnsandboxed({ sessionId: 'new', readySessionId: null, loading: true, sandboxMode: 'DANGER_FULL_ACCESS' }), false);
  assert.equal(canAutoApproveUnsandboxed({ sessionId: 'new', readySessionId: 'new', loading: true, sandboxMode: 'DANGER_FULL_ACCESS' }), false);
  assert.equal(canAutoApproveUnsandboxed({ sessionId: 'new', readySessionId: 'new', loading: false, sandboxMode: 'WORKSPACE_WRITE' }), false);
  assert.equal(canAutoApproveUnsandboxed({ sessionId: null, readySessionId: 'x', loading: false, sandboxMode: 'DANGER_FULL_ACCESS' }), false);
  // 只有「当前会话的模式已拉回且确为完全权限」才放行。
  assert.equal(canAutoApproveUnsandboxed({ sessionId: 'new', readySessionId: 'new', loading: false, sandboxMode: 'DANGER_FULL_ACCESS' }), true);
});

test('两个并行请求都回来后，会话模式才算就绪', () => {
  reset();
  useStore.setState({ sessionSettingsLoading: false, sessionSettingsSessionId: null });
  useStore.getState().beginSessionModeLoad('s');
  useStore.getState().beginSessionModeLoad('s');
  assert.equal(useStore.getState().sessionSettingsLoading, true);
  assert.equal(useStore.getState().sessionSettingsSessionId, 's');
  useStore.getState().finishSessionModeLoad('s');
  assert.equal(useStore.getState().sessionSettingsLoading, true, '还有一个请求在途');
  useStore.getState().finishSessionModeLoad('s');
  assert.equal(useStore.getState().sessionSettingsLoading, false);
});

test('旧会话的模式迟到返回不解除新会话的就绪等待', () => {
  reset();
  useStore.getState().beginSessionModeLoad('old');
  useStore.setState({ sessionId: 'new', sessionEpoch: 2 });
  useStore.getState().beginSessionModeLoad('new');
  useStore.getState().finishSessionModeLoad('old');
  assert.equal(useStore.getState().sessionSettingsLoading, true, '新会话仍在加载');
  assert.equal(useStore.getState().sessionSettingsSessionId, 'new');
});

test('切换会话后，旧会话的沙箱/权限模式迟到响应不覆盖新会话', async () => {
  reset();
  const saved = useStore.getState();
  const { api } = await import('../src/api.js');
  const original = { ...api };
  const sandboxGate = deferred();
  const permissionGate = deferred();
  api.sessionSandboxMode = () => sandboxGate.promise;
  api.sessionPermissionMode = () => permissionGate.promise;
  try {
    useStore.setState({ sessionSandboxMode: null, sessionPermissionMode: null });
    const pending = [useStore.getState().loadSessionSandboxMode(), useStore.getState().loadSessionPermissionMode()];
    useStore.setState({ sessionId: 'other', sessionEpoch: 2 });
    sandboxGate.resolve({ sessionId: 's', sandboxMode: 'DANGER_FULL_ACCESS', sandboxEnabled: true, source: 'SESSION' });
    permissionGate.resolve({ sessionId: 's', permissionMode: 'DANGER_FULL_ACCESS', source: 'SESSION' });
    await Promise.all(pending);
    const state = useStore.getState();
    assert.equal(state.sessionSandboxMode, null, '旧会话的全权档位不能落到新会话');
    assert.equal(state.sessionPermissionMode, null);
  } finally { Object.assign(api, original); useStore.setState(saved); }
});

test('同一会话的模式返回后确实写入状态', async () => {
  reset();
  const saved = useStore.getState();
  const { api } = await import('../src/api.js');
  const original = { ...api };
  api.sessionSandboxMode = async () => ({ sessionId: 's', sandboxMode: 'DANGER_FULL_ACCESS', sandboxEnabled: true, source: 'SESSION' });
  api.sessionPermissionMode = async () => ({ sessionId: 's', permissionMode: 'READ_ONLY', source: 'SESSION' });
  try {
    useStore.setState({ sessionSandboxMode: null, sessionPermissionMode: null });
    await useStore.getState().loadSessionSandboxMode();
    await useStore.getState().loadSessionPermissionMode();
    assert.equal(useStore.getState().sessionSandboxMode, 'DANGER_FULL_ACCESS');
    assert.equal(useStore.getState().sessionPermissionMode, 'READ_ONLY');
  } finally { Object.assign(api, original); useStore.setState(saved); }
});

test('并行加载中权限模式先返回时，会话模式加载态不能被提前解除', async () => {
  reset();
  const saved = useStore.getState();
  const { api } = await import('../src/api.js');
  const original = { ...api };
  const sandboxGate = deferred();
  const permissionGate = deferred();
  api.sessionSandboxMode = () => sandboxGate.promise;
  api.sessionPermissionMode = () => permissionGate.promise;
  try {
    useStore.setState({ sessionSettingsLoading: false, sessionSettingsSessionId: null });
    const pending = [useStore.getState().loadSessionSandboxMode(), useStore.getState().loadSessionPermissionMode()];
    assert.equal(useStore.getState().sessionSettingsLoading, true);
    permissionGate.resolve({ sessionId: 's', permissionMode: 'READ_ONLY', source: 'SESSION' });
    await new Promise((resolve) => setTimeout(resolve, 0));
    assert.equal(useStore.getState().sessionSettingsLoading, true, '沙箱模式还没回来，loading 不能提前结束');
    sandboxGate.resolve({ sessionId: 's', sandboxMode: 'WORKSPACE_WRITE', sandboxEnabled: true, source: 'SESSION' });
    await Promise.all(pending);
    assert.equal(useStore.getState().sessionSettingsLoading, false, '两个请求都回来后才算就绪');
  } finally { Object.assign(api, original); useStore.setState(saved); }
});

test('新建会话把会话模式加载态与就绪会话清空', () => {
  reset();
  useStore.setState({ sessionSettingsLoading: true, sessionSettingsSessionId: 's' });
  useStore.getState().startNewSession();
  assert.equal(useStore.getState().sessionSettingsLoading, false);
  assert.equal(useStore.getState().sessionSettingsSessionId, null);
});

test('保存会话级沙箱模式不把结果写进全局沙箱开关', async () => {
  reset();
  const saved = useStore.getState();
  const { api } = await import('../src/api.js');
  const original = { ...api };
  api.saveSessionSandboxMode = async () => ({ sessionId: 's', sandboxMode: 'DANGER_FULL_ACCESS', sandboxEnabled: false, source: 'SESSION' });
  try {
    useStore.setState({ sandboxEnabled: true });
    assert.equal(await useStore.getState().saveSessionSandboxMode('DANGER_FULL_ACCESS'), true);
    assert.equal(useStore.getState().sessionSandboxMode, 'DANGER_FULL_ACCESS');
    assert.equal(useStore.getState().sandboxEnabled, true, '全局开关只由全局设置决定');
  } finally { Object.assign(api, original); useStore.setState(saved); }
});

/* ---------- 缺陷 2：历史跳转与实时 SSEL ---------- */

test('锚点跳转期间收到实时事件：不拼到旧窗口尾部，回到最新后补回', async () => {
  reset();
  const saved = fetchHandler;
  const around = deferred();
  fetchHandler = (url) => {
    if (String(url).includes('around=')) return around.promise;
    return Promise.resolve(Response.json({ events: [] }));
  };
  try {
    const state = useStore.getState();
    state.handleEvent({ type: 'run.started', sessionId: 's', sequence: 1, runId: 'live-run', payload: { input: '当前任务' } });
    state.flushEvents();
    const pending = useStore.getState().loadHistoryAround(10);
    // 锚点请求在途时实时事件照常应用。
    useStore.getState().handleEvent({ type: 'tool.started', sessionId: 's', sequence: 2, runId: 'live-run', payload: { callId: 'c0', name: 'grep', summary: 'src' } });
    useStore.getState().flushEvents();
    assert.equal(useStore.getState().thread.windowEvents.some(item => item.sequence === 2), true);
    around.resolve(Response.json({
      historyRevision: 1,
      events: [historyEvent('run.started', { input: '很久以前' }, 10)],
      hasMore: true,
      hasNewer: true
    }));
    assert.equal(await pending, true);
    assert.equal(useStore.getState().running, true, '锚点跳转后仍在跑，不能被旧事件推成结束');
    const before = useStore.getState().thread.windowEvents.map(item => item.sequence);
    assert.equal(before.includes(10), true, '锚点窗口已载入');
    // 中间历史（3~9）未加载：新事件不能直接拼到旧窗口尾部。
    useStore.getState().handleEvent({ type: 'tool.started', sessionId: 's', sequence: 12, runId: 'live-run', payload: { callId: 'c1', name: 'grep', summary: 'src' } });
    useStore.getState().flushEvents();
    const after = useStore.getState().thread.windowEvents.map(item => item.sequence);
    assert.deepEqual(after, before);
    assert.equal(useStore.getState().thread.history.hasNewer, true);
    // 回到最新（重新加载窗口）后停泊的实时事件补回，不丢这轮的工具结果。
    useStore.getState().flushParkedEvents();
    const replayed = useStore.getState().thread.windowEvents.map(item => item.sequence);
    assert.deepEqual(replayed, before, '旧窗口仍有中间缺口时不补到旧窗口');
    assert.equal(useStore.getState().thread.cursor >= 12, true, '最新序号要追上，重连不能从旧位置再回放');
  } finally { fetchHandler = saved; }
});

test('向后翻页后 thread.cursor 推进到页尾', async () => {
  reset();
  const saved = fetchHandler;
  fetchHandler = async (url) => {
    const target = new URL(String(url), 'http://localhost');
    const after = Number(target.searchParams.get('after') || 0);
    return Response.json({
      historyRevision: 1,
      events: [historyEvent('run.started', { input: '下一页' }, after + 1, 'next-run'), historyEvent('run.completed', {}, after + 2, 'next-run')],
      hasMore: false
    });
  };
  try {
    useStore.setState(draft => {
      draft.thread.windowEvents = [{ type: 'run.started', payload: {}, sequence: 5, runId: 'old', timestamp: isoSec(5) }];
      draft.thread.cursor = 5;
      draft.thread.history.hasNewer = true;
    });
    await useStore.getState().loadLater();
    assert.equal(useStore.getState().thread.cursor, 7);
    assert.equal(useStore.getState().thread.history.hasNewer, false);
  } finally { fetchHandler = saved; }
});

test('锚点跳转保留跳转前的最大 SSE 游标', async () => {
  reset();
  const saved = fetchHandler;
  fetchHandler = async (url) => {
    if (String(url).includes('around=')) {
      return Response.json({
        historyRevision: 1,
        events: [historyEvent('run.started', { input: '很久以前' }, 130)],
        hasMore: true,
        hasNewer: true
      });
    }
    return Response.json({ events: [] });
  };
  try {
    useStore.setState(draft => {
      draft.historyRevision = 1;
      draft.thread.cursor = 500;
    });
    assert.equal(await useStore.getState().loadHistoryAround(130), true);
    assert.equal(useStore.getState().thread.cursor, 500, '重连不能把 131..500 再回放一遍');
  } finally { fetchHandler = saved; }
});

test('锚点跳转不清空停泊区，翻回最新时补回停泊事件', async () => {
  reset();
  const saved = fetchHandler;
  fetchHandler = async (url) => {
    const target = new URL(String(url), 'http://localhost');
    if (target.searchParams.get('around')) {
      return Response.json({
        historyRevision: 1,
        events: [historyEvent('run.started', { input: '很久以前' }, 10)],
        hasMore: true,
        hasNewer: true
      });
    }
    if (target.searchParams.get('after')) {
      // 模拟服务端分页边界：这一页里没有实时事件 12。
      return Response.json({ historyRevision: 1, events: [], hasMore: false });
    }
    return Response.json({ events: [] });
  };
  try {
    useStore.setState(draft => { draft.historyRevision = 1; });
    useStore.getState().handleEvent({ type: 'run.started', sessionId: 's', sequence: 1, runId: 'live-run', payload: { input: '当前任务' } });
    useStore.getState().flushEvents();
    assert.equal(await useStore.getState().loadHistoryAround(10), true);
    // 锚点窗口建立后到达的实时事件被停泊。
    useStore.getState().handleEvent({ type: 'tool.started', sessionId: 's', sequence: 12, runId: 'live-run', payload: { callId: 'c12', name: 'grep', summary: 'src' } });
    useStore.getState().flushEvents();
    assert.equal(useStore.getState().thread.windowEvents.some(item => item.sequence === 12), false, '中间历史未加载时不拼到旧窗口尾部');
    // 再次跳到锚点：旧实现会在收尾时把停泊区清空。
    assert.equal(await useStore.getState().loadHistoryAround(10), true);
    assert.equal(await useStore.getState().loadLater(), true);
    assert.equal(useStore.getState().thread.history.hasNewer, false);
    assert.equal(useStore.getState().thread.windowEvents.some(item => item.sequence === 12), true, '翻回最新后停泊的实时事件必须补回');
  } finally { fetchHandler = saved; }
});
