import test from 'node:test';
import assert from 'node:assert/strict';

globalThis.localStorage = { getItem: () => null, setItem() {}, removeItem() {} };
globalThis.window = { fetch: async () => Response.json({ tasks: [] }) };
globalThis.document = { title: '', hidden: false, querySelector: () => null };
globalThis.EventSource = class { addEventListener() {} close() {} };
const { useStore, closeStreams } = await import('../src/store.js');
const { api } = await import('../src/api.js');
const { initialThread } = await import('../src/thread-reducer.js');
const originalApi = { ...api };
const originalState = useStore.getState();
const deferred = () => {
  let resolve, reject;
  const promise = new Promise((yes, no) => { resolve = yes; reject = no; });
  return { promise, resolve, reject };
};
const tick = () => new Promise(resolve => setImmediate(resolve));
let notices;
test.beforeEach(() => {
  closeStreams();
  notices = [];
  useStore.setState({ ...originalState, thread: initialThread(), sessionId: 'a', sessionEpoch: 1,
    showNotice: text => notices.push(text), loadSessions: async () => [], loadPlan: async () => {},
    loadQueue: async () => {}, loadTask: async () => {}, refreshContext: async () => {}, refreshActiveRun: async () => {} });
});
test.afterEach(() => { closeStreams(); Object.assign(api, originalApi); });

for (const [action, busy] of [['pauseRun', 'pausing'], ['cancelRun', 'cancelling']]) {
  test(`${action} 同一运行只提交一次，失败后恢复按钮并允许重试`, async () => {
    const gate = deferred();
    let calls = 0;
    api[action] = () => { calls++; return gate.promise; };
    useStore.setState({ runId: 'current', running: true });
    const first = useStore.getState()[action]();
    await useStore.getState()[action]();
    assert.equal(calls, 1);
    gate.reject(Error('暂时不可用'));
    await first;
    assert.equal(useStore.getState()[busy], false);
    assert.match(notices[0], /暂时不可用/);
    api[action] = async () => { calls++; };
    await useStore.getState()[action]();
    assert.equal(calls, 2);
    // 控制请求成功后在收到结束事件前保持忙碌态，拦截重复点击，收到结束事件后再复位。
    assert.equal(useStore.getState()[busy], true);
    await useStore.getState()[action]();
    assert.equal(calls, 2);
    useStore.getState().handleEvent({ sessionId: 'a', runId: 'current', sequence: 2, type: 'run.cancelled', payload: {} });
    useStore.getState().flushEvents();
    assert.equal(useStore.getState().running, false);
    assert.equal(useStore.getState()[busy], false);
  });
  test(`${action} 收到 404 时主动对账并收尾，不弹出错误提示`, async () => {
    api[action] = async () => { const err = Error('HTTP 404'); err.status = 404; throw err; };
    api.activeRun = async () => ({ runId: null });
    useStore.setState({ runId: 'gone', running: true });
    await useStore.getState()[action]();
    await tick();
    assert.equal(useStore.getState().running, false);
    assert.equal(useStore.getState()[busy], false);
    assert.deepEqual(notices, []);
  });
  for (const fails of [false, true]) test(`${action} 的迟到${fails ? '失败' : '成功'}不能清除新运行的忙碌状态`, async () => {
    const old = deferred(), current = deferred();
    api[action] = runId => runId === 'old' ? old.promise : current.promise;
    useStore.setState({ runId: 'old', running: true });
    const first = useStore.getState()[action]();
    useStore.setState({ sessionEpoch: 2, runId: 'new', running: true, [busy]: false });
    const second = useStore.getState()[action]();
    try {
      if (fails) old.reject(Error('旧运行失败')); else old.resolve({});
      await first;
      assert.equal(useStore.getState()[busy], true);
      assert.deepEqual(notices, []);
    } finally { current.resolve({}); await second; }
    assert.equal(useStore.getState()[busy], true);
    useStore.getState().handleEvent({ sessionId: 'a', runId: 'new', sequence: 3, type: 'run.cancelled', payload: {} });
    useStore.getState().flushEvents();
    assert.equal(useStore.getState()[busy], false);
  });
}

test('同一草稿并发创建只发送一次，失败后可以明确重试', async () => {
  useStore.getState().startNewSession();
  let calls = 0;
  const gate = deferred();
  api.createSession = () => { calls++; return gate.promise; };
  const first = useStore.getState().ensureSession();
  const second = useStore.getState().ensureSession();
  try { assert.equal(calls, 1); }
  finally { gate.reject(Error('创建失败')); await Promise.allSettled([first, second]); }
  api.createSession = async () => { calls++; return { id: 'created' }; };
  assert.equal(await useStore.getState().ensureSession(), 'created');
  assert.equal(calls, 2);
});

test('旧草稿创建完成不能抢占新草稿，也不能清掉新草稿创建中的请求', async () => {
  const old = deferred(), next = deferred();
  let calls = 0;
  api.createSession = () => ++calls === 1 ? old.promise : next.promise;
  useStore.getState().startNewSession();
  const first = useStore.getState().ensureSession();
  useStore.getState().startNewSession();
  const second = useStore.getState().ensureSession();
  old.resolve({ id: 'old' });
  await assert.rejects(first, /会话已切换/);
  const third = useStore.getState().ensureSession();
  try { assert.equal(calls, 2); }
  finally { next.resolve({ id: 'new' }); await Promise.allSettled([second, third]); }
  assert.equal(useStore.getState().sessionId, 'new');
});

test('切换会话后旧历史预取不触发新会话分页，也不解除新请求的去重', async () => {
  const old = deferred(), next = deferred(), calls = [];
  const setPage = id => useStore.setState(draft => {
    draft.sessionId = id;
    draft.thread.history.hasMore = true;
    draft.thread.windowEvents = [{ type: 'run.started', sessionId: id, sequence: 30, payload: { input: id } }];
  });
  api.history = id => { calls.push(id); return id === 'a' ? old.promise : next.promise; };
  setPage('a');
  void useStore.getState().prefetchEarlier();
  const first = useStore.getState().requestEarlierHistory();
  useStore.getState().startNewSession();
  setPage('b');
  const second = useStore.getState().requestEarlierHistory();
  old.resolve({ hasMore: false, events: [] });
  await tick();
  const third = useStore.getState().requestEarlierHistory();
  try { assert.deepEqual(calls, ['a', 'b']); }
  finally { next.resolve({ hasMore: false, events: [] }); await Promise.allSettled([first, second, third]); }
  assert.equal(await first, false);
});

test('A→B→A 快速切换只应用最后一次会话详情和历史', async () => {
  const old = deferred();
  let calls = 0;
  api.session = id => ++calls === 1 ? old.promise : Promise.resolve({ sessionId: id, title: '最新-' + id });
  api.history = async id => ({ hasMore: false, historyRevision: 0, events: [
    { type: 'run.started', sessionId: id, sequence: 5, payload: { input: '最新消息-' + id } }
  ] });
  useStore.setState({ loadSkills: async () => {} });
  const first = useStore.getState().activate('a');
  await useStore.getState().activate('b');
  await useStore.getState().activate('a');
  old.resolve({ sessionId: 'a', title: '过期标题' });
  assert.equal(await first, false);
  assert.equal(useStore.getState().sessionTitle, '最新-a');
  assert.equal(useStore.getState().thread.cursor, 5);
  assert.equal(useStore.getState().thread.rows.filter(row => row.type === 'user').length, 1);
  assert.equal(useStore.getState().thread.rows.find(row => row.type === 'user').text, '最新消息-a');
});

test('活跃运行查询的迟到响应不能把已经完成的运行重新标为执行中', async () => {
  const gate = deferred();
  api.activeRun = () => gate.promise;
  const pending = originalState.refreshActiveRun();
  for (const [sequence, type] of [[1, 'run.started'], [2, 'run.completed']]) {
    useStore.getState().handleEvent({ sessionId: 'a', runId: 'finished', sequence, type, payload: { input: '任务', summary: '完成' } });
  }
  useStore.getState().flushEvents();
  assert.equal(useStore.getState().running, false);
  const completedRunId = useStore.getState().runId;
  gate.resolve({ runId: 'finished' });
  await pending;
  assert.equal(useStore.getState().running, false);
  assert.equal(useStore.getState().runId, completedRunId);
});

test('活跃运行查询正常恢复状态，并只接受最后发出的查询', async () => {
  const old = deferred(), next = deferred();
  let calls = 0;
  api.activeRun = () => ++calls === 1 ? old.promise : next.promise;
  const first = originalState.refreshActiveRun(), second = originalState.refreshActiveRun();
  next.resolve({ runId: 'newest' }); await second;
  old.resolve({ runId: 'older' }); await first;
  assert.equal(useStore.getState().runId, 'newest');
  assert.equal(useStore.getState().running, true);
});

test('断线重连也不能用迟到的活跃查询覆盖结束事件', async t => {
  t.mock.timers.enable({ apis: ['setTimeout'] });
  const gate = deferred();
  let calls = 0;
  api.activeRun = () => { calls++; return gate.promise; };
  useStore.setState({ refreshActiveRun: originalState.refreshActiveRun });
  useStore.getState().scheduleReconnect('a');
  t.mock.timers.tick(1000);
  assert.equal(calls, 1);
  useStore.getState().handleEvent({ sessionId: 'a', runId: 'finished', sequence: 2, type: 'run.completed', payload: { summary: '完成' } });
  useStore.getState().flushEvents();
  gate.resolve({ runId: 'finished' }); await tick();
  assert.equal(useStore.getState().running, false);
});

for (const [name, args, reply] of [
  ['compactContext', [], {}],
  ['restoreCheckpoint', [4, 'both', 0], { applied: true, input: '旧任务' }],
  ['forkCheckpoint', [4, 0], { sessionId: 'fork', input: '旧任务' }],
  ['switchWorkspace', ['old-target'], {}],
  ['openWorktree', [], { sessionId: 'worktree', branch: 'test' }],
  ['handoffWorktree', [], { workspace: 'old-target' }]
]) for (const fails of [false, true]) test(`${name} 的迟到${fails ? '失败' : '成功'}不切回旧会话或改动新面板`, async () => {
  const gate = deferred(), activations = [], refreshed = [];
  const apiName = { openWorktree: 'worktrees', handoffWorktree: 'worktreeHandoff' }[name] || name;
  api[apiName] = () => gate.promise;
  useStore.setState({ workspace: 'old', activate: async id => { activations.push(id); return true; },
    refreshContext: async () => { refreshed.push(useStore.getState().sessionId); } });
  const pending = useStore.getState()[name](...args);
  useStore.setState(draft => {
    draft.sessionId = 'b'; draft.sessionEpoch = 2; draft.workspace = 'new'; draft.compactingContext = true;
    draft.ui.checkpointDialog = { sequence: 99, applying: true };
  });
  if (fails) gate.reject(Error('旧任务失败')); else gate.resolve(reply);
  await pending;
  assert.deepEqual(activations, []);
  assert.deepEqual(refreshed, []);
  assert.deepEqual(notices, []);
  assert.equal(useStore.getState().workspace, 'new');
  assert.equal(useStore.getState().compactingContext, true);
  assert.deepEqual(useStore.getState().ui.checkpointDialog, { sequence: 99, applying: true });
});

test('旧审批失败不能解除新会话的同名审批状态；切换会话清除旧压缩状态', async () => {
  const gate = deferred();
  api.approval = () => gate.promise;
  useStore.setState({ compactingContext: true, pendingApprovals: { call: { busy: false } } });
  const pending = useStore.getState().resolveApproval('call', true);
  useStore.getState().startNewSession();
  assert.equal(useStore.getState().compactingContext, false);
  useStore.setState({ sessionId: 'b', pendingApprovals: { call: { busy: true } } });
  gate.reject(Error('旧审批失败')); await pending;
  assert.equal(useStore.getState().pendingApprovals.call.busy, true);
  assert.deepEqual(notices, []);
});

test('仍在原会话时压缩、检查点和工作区操作正常刷新及回填', async () => {
  const activated = [], texts = [];
  let refreshed = 0;
  useStore.setState({ workspace: 'source', activate: async id => { activated.push(id); return true; },
    refreshContext: async () => { refreshed++; }, composerApi: {
      getText: () => '', setText: text => texts.push(text), appendText: text => texts.push(text), focus() {}
    } });
  let compactFocus;
  api.compactContext = async (_id, focus) => { compactFocus = focus; return {}; };
  api.restoreCheckpoint = async () => ({ applied: true, input: '恢复内容' });
  api.forkCheckpoint = async () => ({ sessionId: 'fork', input: '分支内容' });
  api.switchWorkspace = async () => ({});
  api.worktrees = async () => ({ sessionId: 'worktree', branch: 'test' });
  api.worktreeHandoff = async () => ({ workspace: 'parent' });
  const compacted = await useStore.getState().compactContext('保留接口契约');
  assert.equal(compacted, true);
  assert.equal(compactFocus, '保留接口契约');
  assert.equal(refreshed, 1);
  assert.equal(useStore.getState().compactingContext, false);
  await useStore.getState().restoreCheckpoint(4, 'both', 0);
  await useStore.getState().forkCheckpoint(4, 0);
  await useStore.getState().switchWorkspace('target');
  await useStore.getState().openWorktree();
  await useStore.getState().handoffWorktree();
  assert.deepEqual(activated, ['a', 'fork', 'a', 'worktree']);
  assert.deepEqual(texts, ['恢复内容', '分支内容']);
  assert.equal(useStore.getState().workspace, 'parent');
  assert.equal(useStore.getState().ui.checkpointDialog, null);
});

test('待审记忆计数忽略过期工作区响应并在 remember 工具完成后刷新', async () => {
  const first = deferred();
  let calls = 0;
  api.memoryDraftCount = (workspace) => {
    calls++;
    if (workspace === '/repo/a') return first.promise;
    return Promise.resolve({ count: 3 });
  };
  useStore.setState({ workspace: '/repo/a', pendingMemoryDrafts: 0 });
  const stale = useStore.getState().refreshMemoryDraftCount('/repo/a');
  useStore.setState({ workspace: '/repo/b' });
  await useStore.getState().refreshMemoryDraftCount('/repo/b');
  assert.equal(useStore.getState().pendingMemoryDrafts, 3);
  first.resolve({ count: 99 });
  await stale;
  assert.equal(useStore.getState().pendingMemoryDrafts, 3, '旧工作区迟到响应不能覆盖当前计数');

  let rememberRefresh = 0;
  useStore.setState({
    workspace: '/repo/c',
    refreshMemoryDraftCount: async () => { rememberRefresh++; },
    thread: {
      ...initialThread(),
      rows: [{
        id: 't1',
        type: 'turn',
        user: '记住规则',
        assistant: '',
        reasoning: '',
        tools: [],
        toolIndex: { call_mem_1: { id: 'call_mem_1', name: 'remember', args: '{}', result: '', status: 'completed' } }
      }]
    }
  });
  useStore.getState().settleEvent(
    { type: 'tool.completed', sessionId: 'a', runId: 'r1', payload: { callId: 'call_mem_1' } },
    useStore.getState()
  );
  assert.equal(rememberRefresh, 1);
  assert.equal(calls, 2);
});
