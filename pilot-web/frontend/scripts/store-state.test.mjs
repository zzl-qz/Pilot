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
const deferred = () => { let resolve; const promise = new Promise(accept => { resolve = accept; }); return { promise, resolve }; };

test('附件草稿发送前重新校验服务端预算，拒绝时不发布消息或丢失草稿', async () => {
  reset();
  const saved = useStore.getState();
  const previousFetch = fetchHandler;
  let requests = 0;
  const notices = [];
  const attachmentLimits = { maxFiles: 1, maxFileBytes: 2, maxTotalBytes: 2, maxRequestBytes: 300 };
  useStore.setState({ modelReady: () => true, settingsData: { attachmentLimits }, showNotice: message => notices.push(message) });
  fetchHandler = async () => { requests++; throw Error('不应提交'); };
  try {
    const state = useStore.getState();
    assert.equal(await state.submitInput('', [{ name: 'a.txt', size: 3, dataBase64: 'YWJj' }]), false);
    assert.equal(await state.submitInput('x'.repeat(400), [{ name: 'a.txt', size: 1, dataBase64: 'YQ==' }]), false);
    assert.equal(requests, 0);
    assert.equal(useStore.getState().thread.rows.length, 0);
    assert.match(notices.join(' '), /单个.*请求预算/);
  } finally { fetchHandler = previousFetch; useStore.setState(saved); }
});

test('读取附件预算期间切换会话，不向新会话发送旧附件', async () => {
  reset();
  const saved = useStore.getState();
  const previousFetch = fetchHandler;
  const pending = deferred();
  const urls = [];
  useStore.setState({ modelReady: () => true, settingsData: null });
  fetchHandler = url => { urls.push(url); return pending.promise; };
  try {
    const operation = useStore.getState().submitInput('', [{ name: 'a.txt', size: 1, dataBase64: 'YQ==' }]);
    useStore.setState({ sessionId: 'other', sessionEpoch: 2 });
    pending.resolve(new Response(JSON.stringify({ attachmentLimits: { maxFiles: 1, maxFileBytes: 2, maxTotalBytes: 2, maxRequestBytes: 300 } })));
    assert.equal(await operation, false);
    assert.deepEqual(urls, ['/api/settings']);
  } finally { fetchHandler = previousFetch; useStore.setState(saved); }
});
test('回滚本轮：按服务端报告如实提示，只有完整回滚才记为已撤销', async () => {
  reset();
  const saved = useStore.getState();
  const previousFetch = fetchHandler;
  const notices = [];
  const reports = {
    run_ok: { runId: 'run_ok', restored: ['a.txt'], deleted: ['b.txt'], failed: [], conflicts: [] },
    run_conflict: { runId: 'run_conflict', restored: ['a.txt'], deleted: [], failed: [], conflicts: ['src/App.tsx'] },
    run_failed: { runId: 'run_failed', restored: [], deleted: [], failed: ['locked.bin'], conflicts: [] },
    run_empty: { runId: 'run_empty', restored: [], deleted: [], failed: [], conflicts: [] }
  };
  useStore.setState({ loadChanges: async () => {}, showNotice: message => notices.push(message), rolledBackRuns: {} });
  fetchHandler = async url => new Response(JSON.stringify(reports[String(url).split('/')[3]]));
  try {
    for (const runId of Object.keys(reports)) await useStore.getState().rollbackRun(runId);
    const marked = useStore.getState().rolledBackRuns;
    assert.deepEqual(Object.keys(marked).sort(), ['run_empty', 'run_ok'], '冲突和失败的轮次不能显示成已撤销');
    assert.match(notices[0], /2 个文件/);
    assert.match(notices[1], /1 个因后续修改被保留：src\/App\.tsx/);
    assert.match(notices[2], /1 个失败：locked\.bin/);
    assert.match(notices[3], /没有需要回滚/);
  } finally { fetchHandler = previousFetch; useStore.setState(saved); }
});
function reset() {
  useStore.getState().startNewSession();
  useStore.setState({ sessionId: 's', sessionEpoch: 1, thread: initialThread(),
    loadSessions: async () => [], loadTask: async () => {}, loadQueue: async () => {}, refreshContext: async () => {} });
}
test('旧提交的迟到成功不能清除同一会话后来保存的新草稿', async () => {
  reset();
  const saved=useStore.getState(), originalStorage=globalThis.localStorage;
  const {api}=await import('../src/api.js');const original={...api};const pending=deferred();const data=new Map();
  globalThis.localStorage={get length(){return data.size;},key:i=>[...data.keys()][i],getItem:k=>data.get(k)??null,setItem:(k,v)=>data.set(k,v),removeItem:k=>data.delete(k)};
  api.submissionToken=async()=>({requestId:'draft-race'});api.acknowledgeSubmission=async()=>({});api.sendMessage=()=>pending.promise;
  useStore.setState({running:true,modelReady:()=>true});
  try {
    const send=useStore.getState().submitInput('旧草稿');
    await new Promise(resolve=>setImmediate(resolve));
    useStore.setState({sessionEpoch:2});localStorage.setItem('pilot.draft.s','重新打开会话后写的新草稿');
    pending.resolve({sessionId:'s',runId:'r'});assert.equal(await send,true);
    assert.equal(localStorage.getItem('pilot.draft.s'),'重新打开会话后写的新草稿');
  } finally {Object.assign(api,original);globalThis.localStorage=originalStorage;useStore.setState(saved);}
});
test('引导、继续、历史重发与重新生成也携带凭据，未知结果不会再次执行', async () => {
  reset();const saved=useStore.getState(), originalStorage=globalThis.localStorage;
  const {api}=await import('../src/api.js');const original={...api};const data=new Map();let nonce=0;
  globalThis.localStorage={get length(){return data.size;},key:i=>[...data.keys()][i],getItem:k=>data.get(k)??null,setItem:(k,v)=>data.set(k,v),removeItem:k=>data.delete(k)};
  api.submissionToken=async()=>({requestId:'action-'+(++nonce)});api.submissionResult=async()=>({state:'unknown'});
  try {
    for(const [name,action] of [['steer',s=>s.steer('引导')],['continueRun',s=>s.continueRun()],['resend',s=>s.resendMessage(1,'修改后的任务')],['regenerate',s=>s.regenerate()]]) {
      data.clear();const calls=[];api[name]=async(...args)=>{calls.push(args);throw TypeError('执行后断线');};
      useStore.setState({running:false,modelReady:()=>true,showNotice:()=>{}});
      await action(useStore.getState());await action(useStore.getState());
      assert.equal(calls.length,1,name);assert.match(calls[0].at(-1),/^action-/);
      assert.equal(useStore.getState().steering,false);
    }
  } finally {Object.assign(api,original);globalThis.localStorage=originalStorage;useStore.setState(saved);}
});
test('各运行入口通过真实 API 封装发送独立凭据并正确处理成功回执', async () => {
  reset();const saved=useStore.getState(), originalStorage=globalThis.localStorage, originalFetch=fetchHandler;
  const data=new Map(), writes=[];let nonce=0;
  globalThis.localStorage={get length(){return data.size;},key:i=>[...data.keys()][i],getItem:k=>data.get(k)??null,setItem:(k,v)=>data.set(k,v),removeItem:k=>data.delete(k)};
  fetchHandler=async(url,init)=>{
    if(url==='/api/submissions/token')return Response.json({requestId:'accepted-'+(++nonce)});
    if(url==='/api/submissions/ack')return Response.json({acknowledged:true});
    writes.push({url,requestId:init.headers['X-Pilot-Request-Id']});
    return Response.json(url.endsWith('/steer')?{ok:true}:{sessionId:'s',runId:'accepted-run'});
  };
  useStore.setState({running:false,modelReady:()=>true,showNotice:()=>{}});
  try {
    assert.equal(await useStore.getState().steer('新的引导'),true);
    assert.equal(await useStore.getState().continueRun(),true);
    assert.equal(useStore.getState().running,true);
    assert.equal(useStore.getState().runId,'accepted-run');
    useStore.setState({running:false,runId:null});
    assert.equal(await useStore.getState().resendMessage(1,'新的内容'),true);
    await useStore.getState().regenerate();
    assert.deepEqual(writes.map(r=>r.url.split('/').at(-1)),['steer','continue','resend','regenerate']);
    assert.equal(new Set(writes.map(r=>r.requestId)).size,4);assert.ok(writes.every(r=>r.requestId?.startsWith('accepted-')));
    assert.equal(useStore.getState().running,true);
  } finally {fetchHandler=originalFetch;globalThis.localStorage=originalStorage;useStore.setState(saved);}
});

test('切会话后能力、浏览器与验证的迟到响应不覆盖当前状态', async () => {
  reset();
  const saved = useStore.getState();
  const { api } = await import('../src/api.js');
  const original = { ...api };
  const gates = Object.fromEntries(['capabilities', 'browserStatus', 'validation'].map(name => [name, deferred()]));
  for (const name of Object.keys(gates)) api[name] = () => gates[name].promise;
  try {
    const actions = ['loadCapabilities', 'loadBrowserStatus', 'loadValidation'];
    const pending = actions.map(name => useStore.getState()[name]());
    useStore.setState({ sessionId: 'other', sessionEpoch: 2 });
    for (const gate of Object.values(gates)) {
      gate.resolve({ marker: 'old' });
    }
    await Promise.all(pending);
    const state = useStore.getState();
    assert.equal(state.capabilities, null);
    assert.equal(state.ui.browserStatus, null);
    assert.equal(state.validation, null);
  } finally { Object.assign(api, original); useStore.setState(saved); }
});
test('重新生成互斥且失败或切会话的响应不制造无 runId 运行态', async () => {
  reset();
  const saved = useStore.getState();
  const { api } = await import('../src/api.js');
  const original = { ...api };
  const originalStorage = globalThis.localStorage;
  const storageData = new Map();
  globalThis.localStorage = { get length() { return storageData.size; }, key: index => [...storageData.keys()][index], getItem: key => storageData.get(key) ?? null,
    setItem: (key, value) => storageData.set(key, value), removeItem: key => storageData.delete(key) };
  const gate = deferred();
  let calls = 0;
  api.submissionToken = async () => ({ requestId: 'regenerate-race' });
  api.acknowledgeSubmission = async () => ({});
  api.regenerate = () => { calls += 1; return gate.promise; };
  useStore.setState({ running: false, runId: null, modelReady: () => true, showNotice: () => {} });
  try {
    const first = useStore.getState().regenerate();
    const second = useStore.getState().regenerate();
    for (let attempt = 0; attempt < 8 && calls === 0; attempt += 1) await new Promise(resolve => setImmediate(resolve));
    assert.equal(calls, 1);
    gate.resolve({ sessionId: 's', runId: 'generated-run' });
    await Promise.all([first, second]);
    assert.equal(useStore.getState().running, true);
    assert.equal(useStore.getState().runId, 'generated-run');

    useStore.setState({ running: false, runId: null });
    const stale = deferred();
    api.regenerate = () => { calls += 1; return stale.promise; };
    const pending = useStore.getState().regenerate();
    useStore.setState({ sessionId: 'other', sessionEpoch: 2, running: false, runId: null });
    stale.resolve({ sessionId: 's', runId: 'stale-run' });
    await pending;
    assert.equal(useStore.getState().running, false);
    assert.equal(useStore.getState().runId, null);

    useStore.setState({ sessionId: 's', sessionEpoch: 1 });
    api.regenerate = async () => { throw new Error('server failure'); };
    await useStore.getState().regenerate();
    assert.equal(useStore.getState().running, false);
    assert.equal(useStore.getState().runId, null);
    assert.equal(calls, 1);
  } finally { Object.assign(api, original); globalThis.localStorage = originalStorage; useStore.setState(saved); }
});

test('SSE 同帧批处理保留顺序，临时预览不占正式游标', () => {
  reset(); const state = useStore.getState();
  state.handleEvent({ type: 'run.started', sessionId: 's', sequence: 1, runId: 'r', payload: { input: '任务' } });
  state.handleEvent({ type: 'assistant.block.preview', sessionId: 's', sequence: 2, runId: 'r', payload: { blockId: 'r:0:0', ordinal: 0, kind: 'text', phase: 'final', revision: 1, delta: '预览' } });
  state.handleEvent({ type: 'assistant.block', sessionId: 's', sequence: 2, runId: 'r', payload: { blockId: 'r:0:0', ordinal: 0, kind: 'text', phase: 'final', revision: 2, settled: true, text: '结果' } });
  assert.equal(useStore.getState().thread.rows.length, 0);
  state.flushEvents();
  assert.equal(useStore.getState().thread.rows.at(-1).reply.text, '结果');
  assert.equal(useStore.getState().thread.cursor, 2);
});
test('已提交游标前的重复事件和其它会话的事件不进入当前线程', () => {
  reset(); useStore.setState(draft => { draft.thread.cursor = 5; });
  const state = useStore.getState();
  state.handleEvent({ type: 'assistant.block', sessionId: 's', sequence: 4, payload: { blockId: 'r:0:0', ordinal: 0, kind: 'text', phase: 'final', revision: 1, settled: true, text: '重复' } });
  state.handleEvent({ type: 'run.started', sequence: 6, sessionId: 'other', payload: { input: '别的会话' } });
  state.handleEvent({ type: 'run.started', sequence: 6, payload: { input: '缺少会话 ID' } });
  state.flushEvents(); assert.equal(useStore.getState().thread.rows.length, 0);
});
test('切换至新任务会清空尚未提交的 SSE 事件', () => {
  reset(); const state = useStore.getState();
  state.handleEvent({ type: 'run.started', sessionId: 's', sequence: 1, payload: { input: '旧任务' } });
  state.startNewSession(); state.flushEvents();
  assert.equal(useStore.getState().thread.rows.length, 0);
  assert.equal(useStore.getState().running, false); closeStreams();
});
test('同一帧内重复的正式 SSE 事件只能应用一次', () => {
  reset(); const state = useStore.getState();
  state.handleEvent({ type: 'run.started', sessionId: 's', sequence: 1, payload: { input: '任务' } });
  const event = { type: 'assistant.block', sessionId: 's', sequence: 2, payload: { blockId: 'r:0:0', ordinal: 0, kind: 'text', phase: 'final', revision: 1, settled: true, text: '一次' } };
  state.handleEvent(event); state.handleEvent(event); state.flushEvents();
  assert.equal(useStore.getState().thread.rows.at(-1).reply.text, '一次');
});
test('会话切换后，已排队的旧会话事件不会写入新会话', () => {
  reset(); const state = useStore.getState();
  state.handleEvent({ type: 'run.started', sessionId: 's', sequence: 1, payload: { input: '旧会话任务' } });
  useStore.setState(draft => { draft.sessionId = 'new'; draft.sessionEpoch = 2; draft.thread = initialThread(); });
  state.flushEvents();
  assert.equal(useStore.getState().thread.rows.length, 0);
  assert.equal(useStore.getState().running, false);
});
test('命令任务列表的迟到响应不能覆盖新会话', async () => {
  const pending = deferred(); const saved = fetchHandler;
  try {
    reset(); fetchHandler = () => pending.promise;
    const operation = useStore.getState().loadCommandTasks();
    useStore.setState({ sessionId: 'new', sessionEpoch: 2, commandTasks: [] });
    pending.resolve(new Response(JSON.stringify({ tasks: [{ taskId: 'old' }] }))); await operation;
    assert.deepEqual(useStore.getState().commandTasks, []);
  } finally { fetchHandler = saved; }
});
test('命令日志按服务端 Unicode 码点游标续读而不重复从零拉取', async () => {
  reset(); const offsets = []; const saved = fetchHandler;
  fetchHandler = async url => {
    offsets.push(Number(new URL(url, 'http://localhost').searchParams.get('offset')));
    const offset = offsets.length === 1 ? 0 : 2;
    return new Response(JSON.stringify({ offset, nextOffset: offset + 2, text: '中文', eof: false }));
  };
  try {
    await useStore.getState().loadCommandLog({ taskId: 'c' });
    await useStore.getState().loadCommandLog({ taskId: 'c' });
    assert.deepEqual(offsets, [0, 2]); assert.equal(useStore.getState().commandLog.text, '中文中文');
  } finally { fetchHandler = saved; }
});
test('命令日志使用后端上限，失败写入可见错误并可重试', async () => {
  reset(); const urls = []; const saved = fetchHandler; let fail = true;
  fetchHandler = async url => {
    urls.push(String(url));
    if (fail) throw new Error('网络暂不可用');
    return Response.json({ offset: 0, nextOffset: 2, text: 'ok', eof: false });
  };
  try {
    await useStore.getState().loadCommandLog({ taskId: 'c' });
    assert.match(urls[0], /limit=65536/);
    assert.match(useStore.getState().commandLogError, /网络暂不可用/);
    fail = false;
    await useStore.getState().loadCommandLog(useStore.getState().commandDetail);
    assert.equal(useStore.getState().commandLogError, '');
    assert.equal(useStore.getState().commandLog.text, 'ok');
  } finally { fetchHandler = saved; }
});
test('命令列表加载失败保存可见错误并在重试成功后清除', async () => {
  reset(); const saved = fetchHandler; let fail = true;
  fetchHandler = async () => { if (fail) throw new Error('列表不可用'); return Response.json({ tasks: [] }); };
  try {
    await useStore.getState().loadCommandTasks();
    assert.match(useStore.getState().commandTasksError, /列表不可用/);
    fail = false; await useStore.getState().loadCommandTasks();
    assert.equal(useStore.getState().commandTasksError, '');
  } finally { fetchHandler = saved; }
});
test('同名命令在离开会话后返回旧日志时不会覆盖当前内容', async () => {
  reset(); const pending = deferred(); const saved = fetchHandler;
  fetchHandler = () => pending.promise;
  try {
    const operation = useStore.getState().loadCommandLog({ taskId: 'c' });
    useStore.setState({ sessionId: 'new', sessionEpoch: 2, commandLog: { text: '新日志', offset: 3 } });
    pending.resolve(new Response(JSON.stringify({ text: '旧日志', offset: 0, nextOffset: 3 })));
    await operation; assert.equal(useStore.getState().commandLog.text, '新日志');
  } finally { fetchHandler = saved; }
});


test('任务契约保存的迟到响应不会覆盖新会话，也不会解除新会话的保存状态', async () => {
  for (const fail of [false, true]) {
    reset();
    const pending = deferred(); const saved = fetchHandler;
    fetchHandler = () => pending.promise;
    try {
      useStore.setState({ task: { goal: '原任务' }, taskDirty: true });
      const operation = useStore.getState().saveTask(['原约束'], []);
      useStore.getState().startNewSession();
      assert.equal(useStore.getState().taskBusy, false);
      useStore.setState({ sessionId: 'new', task: { goal: '新任务' }, taskDirty: true, taskBusy: true });
      pending.resolve(fail ? Promise.reject(new Error('旧请求失败')) : new Response(JSON.stringify({ goal: '原任务已保存' })));
      await operation;
      assert.equal(useStore.getState().task.goal, '新任务');
      assert.equal(useStore.getState().taskDirty, true);
      assert.equal(useStore.getState().taskBusy, true);
    } finally { fetchHandler = saved; }
  }
});

test('任务保存期间继续编辑会保留新草稿，重复保存不会并发发送', async () => {
  reset(); const pending = deferred(); const saved = fetchHandler; let calls = 0;
  fetchHandler = () => { calls++; return pending.promise; };
  try {
    useStore.setState({ task: { goal: '草稿' }, taskDirty: true });
    const operation = useStore.getState().saveTask(['提交内容'], []);
    await useStore.getState().saveTask(['重复提交'], []);
    assert.equal(calls, 1);
    useStore.setState(draft => { draft.taskDraftRevision++; });
    pending.resolve(new Response(JSON.stringify({ goal: '服务端旧内容' })));
    await operation;
    assert.equal(useStore.getState().task.goal, '草稿');
    assert.equal(useStore.getState().taskDirty, true);
    assert.equal(useStore.getState().taskBusy, false);
  } finally { fetchHandler = saved; }
});

test('同一会话保存成功会更新契约并清除未保存标记', async () => {
  reset(); const saved = fetchHandler;
  fetchHandler = async () => new Response(JSON.stringify({ goal: '已保存' }));
  try {
    useStore.setState({ taskDirty: true });
    await useStore.getState().saveTask([], []);
    assert.equal(useStore.getState().task.goal, '已保存');
    assert.equal(useStore.getState().taskDirty, false);
    assert.equal(useStore.getState().taskBusy, false);
  } finally { fetchHandler = saved; }
});

test('浏览器订阅轻量状态流，忽略截图及旧会话的迟到事件', () => {
  const saved = globalThis.EventSource;
  const streams = [];
  globalThis.EventSource = class {
    readyState = 1;
    listeners = new Map();
    constructor(url) { this.url = url; streams.push(this); }
    addEventListener(kind, callback) { this.listeners.set(kind, callback); }
    emit(kind, payload) { this.listeners.get(kind)?.({ data: JSON.stringify(payload) }); }
    close() { this.readyState = 2; }
  };
  try {
    reset(); useStore.getState().ensureMirror();
    const first = streams[0];
    assert.equal(first.url, '/api/sessions/s/browser/state-stream');
    assert.equal(first.listeners.has('frame'), false);
    first.emit('state', { headless: false });
    first.emit('nav', { url: 'https://first.test' });
    assert.deepEqual(useStore.getState().ui.mirror, {
      mode: 'live',
      url: 'https://first.test',
      headless: false,
      paused: false,
      agentControlled: false,
      controlStatus: '',
      activeLane: '',
      lanes: [],
      handoffs: [],
      lastAction: null,
      evidenceCount: 0,
      evidenceVersion: 0
    });
    first.listeners.get('state')({ data: '{invalid' });
    assert.equal(useStore.getState().ui.mirror.headless, false);
    useStore.getState().startNewSession();
    useStore.setState({ sessionId: 'new' }); useStore.getState().ensureMirror();
    const second = streams[1];
    second.emit('state', { headless: false });
    second.emit('nav', { url: 'https://second.test' });
    second.emit('frame', { url: 'https://ignored.test', frame: 'not retained' });
    first.emit('nav', { url: 'https://stale.test' }); first.emit('closed'); first.emit('state', { headless: true });
    assert.deepEqual(useStore.getState().ui.mirror, {
      mode: 'live',
      url: 'https://second.test',
      headless: false,
      paused: false,
      agentControlled: false,
      controlStatus: '',
      activeLane: '',
      lanes: [],
      handoffs: [],
      lastAction: null,
      evidenceCount: 0,
      evidenceVersion: 0
    });
    second.emit('closed'); assert.equal(useStore.getState().ui.mirror.mode, 'closed');
  } finally { closeStreams(); globalThis.EventSource = saved; }
});

test('后台暂停 rAF 时由定时兜底应用事件，迟到帧不会重复提交', t => {
  t.mock.timers.enable({ apis: ['setTimeout'] });
  const saved = globalThis.requestAnimationFrame; let frame;
  globalThis.requestAnimationFrame = callback => { frame = callback; return 10; };
  try {
    reset();
    useStore.getState().handleEvent({ type: 'run.started', sessionId: 's', sequence: 1, payload: { input: '后台任务' } });
    t.mock.timers.tick(50);
    assert.equal(useStore.getState().thread.cursor, 1);
    const rows = useStore.getState().thread.rows.length;
    frame();
    assert.equal(useStore.getState().thread.rows.length, rows);
  } finally { closeStreams(); globalThis.requestAnimationFrame = saved; }
});

function fakeStreams() {
  const saved = globalThis.EventSource; const streams = [];
  globalThis.EventSource = class {
    listeners = new Map(); closed = false;
    constructor(url) { this.url = url; streams.push(this); }
    addEventListener(kind, callback) { this.listeners.set(kind, callback); }
    emit(event) { this.listeners.get(event.type)?.({ data: JSON.stringify(event) }); }
    close() { this.closed = true; }
  };
  return { streams, restore() { closeStreams(); globalThis.EventSource = saved; } };
}

test('异常批次回滚游标并阻止后续越过，重复坏事件有限重试后明确停止', t => {
  t.mock.timers.enable({ apis: ['setTimeout'] });
  const fixture = fakeStreams();
  try {
    reset(); useStore.setState({ _reconnectAttempt: 0 });
    useStore.getState().connectSse('s', 0);
    for (let attempt = 0; attempt < 4; attempt++) {
      const source = fixture.streams.at(-1);
      assert.match(source.url, /after=0/);
      source.emit({ type: 'run.started', sessionId: 's', sequence: 1, payload: { input: '不能跳过的正常事件' } });
      source.emit({ type: 'plan.updated', sessionId: 's', sequence: 2, payload: { plan: [null] } });
      useStore.getState().flushEvents();
      assert.equal(useStore.getState().thread.cursor, 0);
      assert.equal(useStore.getState().thread.rows.length, 0);
      assert.equal(source.closed, true);
      useStore.getState().handleEvent({ type: 'run.started', sessionId: 's', sequence: 3, payload: { input: '不能越过' } });
      useStore.getState().flushEvents();
      assert.equal(useStore.getState().thread.cursor, 0);
      t.mock.timers.tick(20000);
    }
    assert.equal(fixture.streams.length, 4);
    assert.equal(useStore.getState().ui.connection.text, '事件恢复失败，请刷新');
  } finally { fixture.restore(); }
});

test('解析失败关闭当前连接并从已确认游标恢复', t => {
  t.mock.timers.enable({ apis: ['setTimeout'] });
  const fixture = fakeStreams();
  try {
    reset(); useStore.setState(draft => { draft.thread.cursor = 7; draft._reconnectAttempt = 0; });
    useStore.getState().connectSse('s', 7);
    fixture.streams[0].listeners.get('run.started')({ data: '{broken' });
    assert.equal(fixture.streams[0].closed, true);
    t.mock.timers.tick(1000);
    assert.equal(fixture.streams.length, 2);
    assert.match(fixture.streams[1].url, /after=7/);
    assert.equal(useStore.getState().thread.cursor, 7);
  } finally { fixture.restore(); }
});

test('前端积压达到数量预算时主动消费，切换会话取消定时兜底', t => {
  t.mock.timers.enable({ apis: ['setTimeout'] });
  reset();
  for (let sequence = 1; sequence <= 2050; sequence++) {
    useStore.getState().handleEvent({ type: 'assistant.block', sessionId: 's', sequence, payload: { blockId: `b:${sequence}`, ordinal: sequence, kind: 'text', phase: 'final', revision: 1, settled: true, text: '字' } });
  }
  assert.equal(useStore.getState().thread.cursor, 2048);
  useStore.getState().startNewSession();
  t.mock.timers.tick(100);
  assert.equal(useStore.getState().thread.cursor, 0);
  assert.equal(useStore.getState().thread.rows.length, 0);
  closeStreams();
});

test('连续打开即断开的连接累积退避，稳定十秒后才重置，旧回调无效', t => {
  t.mock.timers.enable({ apis: ['setTimeout'] });
  const fixture = fakeStreams(); const savedRandom = Math.random;
  Math.random = () => 0;
  try {
    reset(); useStore.getState().connectSse('s', 0);
    for (const delay of [800, 1600, 3200, 6400, 12800]) {
      const source = fixture.streams.at(-1); const count = fixture.streams.length;
      source.onopen(); source.onerror();
      t.mock.timers.tick(delay - 1);
      assert.equal(fixture.streams.length, count);
      t.mock.timers.tick(1);
      assert.equal(fixture.streams.length, count + 1);
      source.onopen(); source.onerror();
      assert.equal(useStore.getState()._reconnectAttempt, count);
    }
    const source = fixture.streams.at(-1); source.onopen();
    t.mock.timers.tick(9999);
    assert.equal(useStore.getState()._reconnectAttempt, 5);
    t.mock.timers.tick(1);
    assert.equal(useStore.getState()._reconnectAttempt, 0);
    source.onerror();
    t.mock.timers.tick(800);
    assert.equal(fixture.streams.length, 7);
    useStore.getState().startNewSession();
    t.mock.timers.tick(20000);
    assert.equal(fixture.streams.length, 7);
    assert.equal(useStore.getState()._reconnectAttempt, 0);
  } finally { fixture.restore(); Math.random = savedRandom; }
});

test('历史版本失效会重建显示和续订，保留输入附件草稿并拒绝旧分页响应', async () => {
  const fixture = fakeStreams(); const saved = fetchHandler; const oldPage = deferred();
  try {
    reset(); useStore.setState({ historyRevision: 0 });
    useStore.getState().handleEvent({ type: 'run.started', sessionId: 's', sequence: 5, payload: { input: '已删消息' } });
    useStore.getState().flushEvents();
    useStore.setState(draft => { draft.ui.draftFiles = [{ id: 'draft', name: '草稿附件' }]; });
    fetchHandler = url => String(url).includes('before=') ? oldPage.promise : Promise.resolve(new Response(JSON.stringify({
      historyRevision: 1, hasMore: false, events: [{ type: 'run.started', sessionId: 's', sequence: 6, payload: { input: '新历史' } }]
    })));
    const earlier = useStore.getState().loadEarlier();
    useStore.getState().connectSse('s', 5);
    fixture.streams[0].listeners.get('stream.reset')({ data: JSON.stringify({ sessionId: 's', payload: { historyRevision: 1 } }) });
    await new Promise(resolve => setImmediate(resolve));
    assert.equal(useStore.getState().historyRevision, 1);
    assert.equal(useStore.getState().thread.cursor, 6);
    assert.match(fixture.streams.at(-1).url, /after=6&revision=1/);
    assert.equal(useStore.getState().ui.draftFiles[0].name, '草稿附件');
    oldPage.resolve(new Response(JSON.stringify({ historyRevision: 0, hasMore: false, events: [{ type: 'run.started', sessionId: 's', sequence: 2, payload: { input: '旧分页' } }] })));
    assert.equal(await earlier, false);
    assert.equal(useStore.getState().thread.rows.some(row => row.text === '旧分页' || row.text === '已删消息'), false);
  } finally { fetchHandler = saved; fixture.restore(); }
});

test('大事件引用获取并应用成功后才推进游标，期间关闭连接避免积压', async () => {
  const fixture = fakeStreams(); const saved = fetchHandler; const pending = deferred();
  try {
    reset(); useStore.setState({ historyRevision: 0 });
    fetchHandler = url => { assert.match(String(url), /events\/2\?revision=0/); return pending.promise; };
    useStore.getState().connectSse('s', 0);
    const source = fixture.streams[0];
    source.emit({ type: 'run.started', sessionId: 's', sequence: 1, payload: { input: '先应用' } });
    const operation = source.listeners.get('stream.event')({ data: JSON.stringify({ sessionId: 's', payload: { sequence: 2, historyRevision: 0 } }) });
    assert.equal(source.closed, true); assert.equal(useStore.getState().thread.cursor, 1);
    pending.resolve(new Response(JSON.stringify({ historyRevision: 0, event: { type: 'assistant.block', sequence: 2, sessionId: 's', payload: { blockId: 'b:0:0', ordinal: 0, kind: 'text', phase: 'final', revision: 1, settled: true, text: '长正文' } } })));
    await operation;
    assert.equal(useStore.getState().thread.cursor, 2);
    assert.equal(useStore.getState().thread.rows.at(-1).reply.text, '长正文');
    assert.match(fixture.streams.at(-1).url, /after=2&revision=0/);
  } finally { fetchHandler = saved; fixture.restore(); }
});

test('不可恢复事件明确停止，不依靠反复重连跳过', t => {
  t.mock.timers.enable({ apis: ['setTimeout'] }); const fixture = fakeStreams();
  try {
    reset(); useStore.getState().connectSse('s', 0);
    fixture.streams[0].listeners.get('stream.error')({ data: JSON.stringify({ sessionId: 's', payload: { message: '单条事件过大' } }) });
    t.mock.timers.tick(60000);
    assert.equal(fixture.streams.length, 1); assert.equal(fixture.streams[0].closed, true);
    assert.equal(useStore.getState().thread.cursor, 0);
    assert.equal(useStore.getState().ui.connection.text, '单条事件过大');
  } finally { fixture.restore(); }
});

test('断线快照在正式历史后替换预览，边界后的增量去重且不保存在历史窗口', () => {
  const fixture = fakeStreams();
  try {
    reset(); useStore.getState().connectSse('s', 0); const source = fixture.streams.at(-1);
    source.emit({ type: 'stream.ready', sessionId: 's', payload: { historyRevision: 0 } });
    source.emit({ type: 'run.started', sessionId: 's', runId: 'r', sequence: 1, payload: { input: '任务' } });
    source.emit({ type: 'assistant.block.preview', sessionId: 's', runId: 'r', sequence: 1, payload: { blockId: 'r:0:1', ordinal: 1, kind: 'text', phase: 'final', revision: 1, delta: '过时' } });
    const snapshot = {
      type: 'stream.preview',
      sessionId: 's',
      payload: {
        runId: 'r',
        previewId: 'p',
        previewOffset: 2,
        baseSequence: 1,
        historyRevision: 0,
        complete: true,
        blocks: [
          { blockId: 'r:0:0', ordinal: 0, kind: 'reasoning', revision: 1, settled: false, text: '想法' },
          { blockId: 'r:0:1', ordinal: 1, kind: 'text', phase: 'final', revision: 2, settled: false, text: '头' }
        ]
      }
    };
    source.emit(snapshot);
    const event = { type: 'assistant.block.preview', sessionId: 's', runId: 'r', sequence: 1, previewId: 'p', previewOffset: 3, payload: { blockId: 'r:0:1', ordinal: 1, kind: 'text', phase: 'final', revision: 3, delta: '尾' } };
    source.emit(event); source.emit(event); useStore.getState().flushEvents();
    const state = useStore.getState();
    assert.equal(state.thread.rows.at(-1).reply.preview, '头尾');
    assert.equal(state.thread.rows.at(-1).thinking.text, '想法');
    assert.equal(state.thread.windowEvents.length, 1); assert.equal(state.thread.cursor, 1);
    source.emit({ type: 'assistant.block', sessionId: 's', runId: 'r', sequence: 2, payload: { blockId: 'r:0:1', ordinal: 1, kind: 'text', phase: 'final', revision: 4, settled: true, text: '头尾' } });
    useStore.getState().flushEvents();
    assert.equal(useStore.getState().thread.rows.at(-1).reply.text, '头尾');
    assert.equal(useStore.getState().thread.rows.at(-1).reply.preview, '');
    useStore.getState().connectSse('s', 2);
    source.emit(snapshot); // 已关闭连接的迟到快照不能覆盖新状态
    assert.equal(useStore.getState().thread.rows.at(-1).reply.preview, '');
  } finally { fixture.restore(); }
});

test('更晚历史并发请求合并，返回事件按 sequence 去重', async () => {
  const saved = fetchHandler; const pending = deferred(); let requests = 0;
  try {
    reset();
    useStore.setState(draft => {
      draft.thread.windowEvents = [{ type: 'user.message', sessionId: 's', sequence: 1, payload: { text: '已有' } }];
      draft.thread.history.hasNewer = true;
    });
    fetchHandler = () => { requests++; return pending.promise; };
    const first = useStore.getState().loadLater();
    const second = useStore.getState().loadLater();
    assert.equal(requests, 1);
    pending.resolve(new Response(JSON.stringify({ events: [
      { type: 'assistant.block', sessionId: 's', sequence: 1, payload: { blockId: 'r:0:0', ordinal: 0, kind: 'text', phase: 'final', revision: 1, settled: true, text: '重复' } },
      { type: 'run.started', sessionId: 's', sequence: 2, payload: { input: '新事件' } }
    ], hasMore: false })));
    assert.equal(await first, true);
    assert.equal(requests, 1);
    assert.equal(useStore.getState().thread.windowEvents.filter(event => event.sequence === 1).length, 1);
    assert.equal(useStore.getState().thread.windowEvents.at(-1).sequence, 2);
  } finally { fetchHandler = saved; }
});

test('重试和恢复只替换当前推理，不清除先前已完成的说明与已落定思考', () => {
  reset(); const state = useStore.getState();
  for (const [sequence, type, payload] of [
    [1, 'run.started', { input: '任务' }],
    [2, 'assistant.block', { blockId: 'r:0:0', ordinal: 0, kind: 'reasoning', revision: 1, settled: true, text: '首段思考。' }],
    [3, 'assistant.block', { blockId: 'r:0:1', ordinal: 1, kind: 'text', phase: 'commentary', revision: 1, settled: true, text: '先检查' }],
    [4, 'tool.started', { callId: 'c', name: 'read_file', summary: '读文件' }],
    [4, 'assistant.block.preview', { blockId: 'r:0:2', ordinal: 2, kind: 'reasoning', revision: 1, delta: '旧思考' }],
    [4, 'assistant.block.preview', { blockId: 'r:0:2', ordinal: 2, kind: 'reasoning', revision: 2, reset: true }],
    [4, 'assistant.block.preview', { blockId: 'r:0:2', ordinal: 2, kind: 'reasoning', revision: 3, delta: '新思考' }]
  ]) {
    state.handleEvent({ sequence, type, payload, sessionId: 's', runId: 'r' });
  }
  state.flushEvents();
  const turn = useStore.getState().thread.rows.at(-1);
  assert.deepEqual(turn.commentaries, ['先检查']);
  assert.equal(turn.thinking.text, '首段思考。\n\n新思考');
  closeStreams();
});

test('清空历史后从零游标恢复快照，随后接受不连续但递增的新事件', async () => {
  const fixture = fakeStreams(); const saved = fetchHandler;
  try {
    reset(); useStore.setState({ historyRevision: 0 });
    useStore.getState().handleEvent({ type: 'run.started', sessionId: 's', runId: 'old', sequence: 10, payload: { input: '被删除' } });
    useStore.getState().flushEvents();
    fetchHandler = async () => new Response(JSON.stringify({ historyRevision: 1, hasMore: false, events: [] }));
    useStore.getState().connectSse('s', 10);
    fixture.streams.at(-1).emit({ type: 'stream.reset', sessionId: 's', payload: { historyRevision: 1 } });
    await new Promise(resolve => setImmediate(resolve));
    const current = fixture.streams.at(-1);
    assert.match(current.url, /after=0&revision=1/);
    current.emit({ type: 'stream.preview', sessionId: 's', payload: { historyRevision: 1, baseSequence: 0, runId: '', previewId: '', previewOffset: 0, blocks: [], complete: true } });
    assert.equal(current.closed, false);
    assert.equal(useStore.getState().thread.rows.length, 0);
    current.emit({ type: 'run.started', sessionId: 's', runId: 'new', sequence: 11, payload: { input: '新消息' } });
    useStore.getState().flushEvents();
    assert.equal(useStore.getState().thread.cursor, 11);
    assert.equal(useStore.getState().runId, 'new');
  } finally { fetchHandler = saved; fixture.restore(); }
});

test('Agent 安装技能后立即刷新当前会话的快捷指令', async () => {
  reset();
  const saved = useStore.getState();
  const previousFetch = fetchHandler;
  const requests = [];
  fetchHandler = async url => {
    requests.push(url);
    return Response.json({ available: [{ name: 'new-skill', description: 'new', command: '/new-skill' }], invalid: [] });
  };
  try {
    useStore.getState().handleEvent({ type: 'tool.started', sessionId: 's', runId: 'r', sequence: 1, payload: { callId: 'install-1', name: 'install_skill', summary: 'download' } });
    useStore.getState().handleEvent({ type: 'tool.completed', sessionId: 's', runId: 'r', sequence: 2, payload: { callId: 'install-1', resultSummary: 'installed', latencyMs: 10 } });
    useStore.getState().flushEvents();
    await new Promise(resolve => setImmediate(resolve));
    assert.deepEqual(requests, ['/api/skills?sessionId=s']);
    assert.ok(useStore.getState().quickCommands.some(command => command.name === '/new-skill'));
  } finally { fetchHandler = previousFetch; useStore.setState(saved); }
});

test('旧技能列表响应不能覆盖安装后刷新或另一个会话', async () => {
  reset();
  const saved = useStore.getState();
  const previousFetch = fetchHandler;
  const older = deferred();
  let calls = 0;
  fetchHandler = () => ++calls === 1 ? older.promise : Promise.resolve(Response.json({ available: [{ name: 'installed', command: '/installed' }] }));
  try {
    const loading = useStore.getState().loadSkills();
    await useStore.getState().loadSkills();
    older.resolve(Response.json({ available: [{ name: 'stale' }] }));
    await loading;
    assert.equal(useStore.getState().skills[0].name, 'installed');
    const pending = deferred();
    fetchHandler = () => pending.promise;
    const previousSession = useStore.getState().loadSkills();
    useStore.setState({ sessionId: 'other', sessionEpoch: 2, skills: [] });
    pending.resolve(Response.json({ available: [{ name: 'wrong-workspace' }] }));
    await previousSession;
    assert.deepEqual(useStore.getState().skills, []);
  } finally { fetchHandler = previousFetch; useStore.setState(saved); }
});

test('长会话先显示最近一页，向上翻不重复已有事件', async () => {
  reset();
  const previousFetch = fetchHandler;
  fetchHandler = url => {
    const text = String(url);
    if (!text.includes('/history')) return Promise.resolve(new Response('{}'));
    if (text.includes('before=')) {
      return Promise.resolve(new Response(JSON.stringify({
        historyRevision: 1, hasMore: false,
        events: [
          { type: 'run.started', sessionId: 's', sequence: 1, payload: { input: '更早' } },
          { type: 'run.started', sessionId: 's', sequence: 2, payload: { input: '最近' } }
        ]
      })));
    }
    return Promise.resolve(new Response(JSON.stringify({
      historyRevision: 1, hasMore: true,
      events: [{ type: 'run.started', sessionId: 's', sequence: 2, payload: { input: '最近' } }]
    })));
  };
  try {
    const texts = () => useStore.getState().thread.rows.map(row => row.text).filter(Boolean);
    assert.equal(await useStore.getState().loadHistory(), true);
    assert.equal(useStore.getState().thread.history.hasMore, true);
    assert.deepEqual(texts(), ['最近']);
    assert.equal(await useStore.getState().loadEarlier(), true);
    assert.deepEqual(texts(), ['更早', '最近']);
  } finally { fetchHandler = previousFetch; }
});

test('历史回放用已保存的运行差异替换只有路径的占位文件', async () => {
  reset();
  const saved = useStore.getState(), { api } = await import('../src/api.js'), original = { ...api };
  api.history = async () => ({ historyRevision: 1, hasMore: false, events: [
    { type: 'run.started', sessionId: 's', sequence: 1, runId: 'run_history', payload: { input: '改任务收件箱' } },
    { type: 'run.ended', sessionId: 's', sequence: 2, runId: 'run_history', payload: {
      outcome: 'PARTIAL', code: 'TASK_INCOMPLETE', summary: '已编辑文件', changedFiles: ['ResultInbox.tsx']
    } }
  ] });
  api.runChanges = async () => ({ files: [{ path: 'ResultInbox.tsx', added: 39, removed: 34 }] });
  try {
    assert.equal(await useStore.getState().loadHistory(), true);
    await new Promise(resolve => setImmediate(resolve));
    const result = useStore.getState().thread.rows.find(row => row.type === 'result');
    assert.equal(result.changedFiles[0].added, 39);
    assert.equal(result.changedFiles[0].removed, 34);
  } finally { Object.assign(api, original); useStore.setState(saved); }
});

test('init 解析 /api/health Response 检测过期构建，并在非 2xx 时标记连接异常', async () => {
  reset();
  const saved = useStore.getState();
  const previousFetch = fetchHandler;
  const previousDocument = globalThis.document;
  const { api } = await import('../src/api.js');
  const original = { ...api };
  const notices = [];
  globalThis.document = { ...previousDocument, documentElement: { dataset: {} }, querySelector: () => null };
  globalThis.EventSource = undefined;
  api.skills = async () => ({ available: [], invalid: [] });
  api.memoryDraftCount = async () => ({ count: 0 });
  api.projects = async () => [];
  api.settings = async () => ({ model: 'm', modelEndpoint: 'https://e.test', modelApiKeySet: true, permissionMode: 'AUTO', modelOptions: [] });
  api.sessions = async () => [];
  api.pendingInteractions = async () => ({ approvals: [], questions: [] });
  useStore.setState({ showNotice: message => notices.push(message), startNewSession: () => {} });
  try {
    fetchHandler = async () => Response.json({ status: 'ok', frontendStale: true });
    await useStore.getState().init(null);
    assert.equal(useStore.getState().ui.connection.status, 'ok');
    assert.ok(notices.some(text => text.includes('界面资源不是最新构建')));

    notices.length = 0;
    fetchHandler = async () => new Response('down', { status: 503 });
    await useStore.getState().init(null);
    assert.equal(useStore.getState().ui.connection.status, 'error');
    assert.equal(useStore.getState().ui.connection.text, '无法连接后端');
    assert.ok(useStore.getState().ui.syncError.length > 0);
    assert.ok(notices.some(text => text.includes('无法读取工作区数据')));
  } finally {
    closeStreams();
    Object.assign(api, original);
    fetchHandler = previousFetch;
    globalThis.document = previousDocument;
    delete globalThis.EventSource;
    useStore.setState(saved);
  }
});

test('init 没有任何对话但已有项目时，新任务直接落在第一个项目目录上', async () => {
  reset();
  const saved = useStore.getState();
  const previousFetch = fetchHandler;
  const previousDocument = globalThis.document;
  const { api } = await import('../src/api.js');
  const original = { ...api };
  const started = [];
  globalThis.document = { ...previousDocument, documentElement: { dataset: {} }, querySelector: () => null };
  globalThis.EventSource = undefined;
  api.skills = async () => ({ available: [], invalid: [] });
  api.memoryDraftCount = async () => ({ count: 0 });
  api.projects = async () => [{ id: 'p-empty', name: '空', folders: [] }, { id: 'p1', name: 'pilot', folders: ['/tmp/pilot'] }];
  api.settings = async () => ({ model: 'm', modelEndpoint: 'https://e.test', modelApiKeySet: true, permissionMode: 'AUTO', modelOptions: [] });
  api.sessions = async () => [];
  api.pendingInteractions = async () => ({ approvals: [], questions: [] });
  useStore.setState({ startNewSession: options => started.push(options) });
  try {
    fetchHandler = async () => Response.json({ status: 'ok' });
    await useStore.getState().init(null);
    assert.deepEqual(started, [{ projectId: 'p1', workspace: '/tmp/pilot' }]);

    started.length = 0;
    api.projects = async () => [];
    await useStore.getState().init(null);
    assert.deepEqual(started, [undefined]);
  } finally {
    closeStreams();
    Object.assign(api, original);
    fetchHandler = previousFetch;
    globalThis.document = previousDocument;
    delete globalThis.EventSource;
    useStore.setState(saved);
  }
});

test('activate 切换会话后不再晚到调用 composerApi.setText 抹除已恢复的附件与 mention 草稿', async () => {
  reset();
  const saved = useStore.getState();
  const fixture = fakeStreams();
  const { api } = await import('../src/api.js');
  const original = { ...api };
  let setTextCalls = 0;
  localStorage.setItem('pilot.draft.s-draft', '保留草稿');
  api.session = async id => ({ id, title: '带草稿会话', workspace: '/tmp/ws', projectId: null, permissionMode: 'AUTO' });
  api.history = async () => ({ historyRevision: 1, hasMore: false, events: [] });
  api.plan = async () => ({ items: [] });
  api.queue = async () => ({ entries: [] });
  api.task = async () => null;
  api.notes = async () => ({ notes: [] });
  api.contextStatus = async () => ({ tokens: 0, limit: 1000 });
  api.skills = async () => ({ available: [], invalid: [] });
  api.memoryDraftCount = async () => ({ count: 0 });
  api.validation = async () => null;
  api.activeRun = async () => ({ running: false });
  useStore.setState({
    composerApi: {
      setText() { setTextCalls += 1; },
      getText() { return ''; },
      insertAttachments() {},
      prepareReload() { return { ok: true }; }
    }
  });
  try {
    useStore.getState().setUi({ splitCompareSessionId: 'other' });
    assert.equal(await useStore.getState().activate('s-draft'), true);
    assert.equal(useStore.getState().ui.splitCompareSessionId, null, '切换主会话后不能继续向旧的对照会话发消息');
    assert.equal(setTextCalls, 0);
  } finally {
    closeStreams();
    fixture.restore();
    localStorage.removeItem('pilot.draft.s-draft');
    Object.assign(api, original);
    useStore.setState(saved);
  }
});

test('setQueueHeld 同步更新 queue 与 queueEntries，不出现漂移', async () => {
  reset();
  const saved = useStore.getState();
  const { api } = await import('../src/api.js');
  const original = { ...api };
  api.holdQueue = async () => ({
    held: true,
    revision: 'rev-2',
    waitingReason: '手动暂停',
    entries: [{ content: '排队一', attachments: [], imagePositions: [] }, { content: '排队二', attachments: [], imagePositions: [] }]
  });
  try {
    assert.equal(await useStore.getState().setQueueHeld(true), true);
    const state = useStore.getState();
    assert.equal(state.queueHeld, true);
    assert.equal(state.queueRevision, 'rev-2');
    assert.deepEqual(state.queue, ['排队一', '排队二']);
    assert.equal(state.queueEntries.length, 2);
  } finally { Object.assign(api, original); useStore.setState(saved); }
});

test('askConfirm 回调仅触发一次、外部清空不挂起且旧取消异常不阻断新弹窗', async () => {
  reset();
  const saved = useStore.getState();
  try {
    let confirmCalls = 0;
    let cancelCalls = 0;
    const p1 = useStore.getState().askConfirm({
      title: '确认',
      message: '操作一',
      onConfirm: async () => { confirmCalls += 1; },
      onCancel: () => { cancelCalls += 1; }
    });
    const dialog1 = useStore.getState().ui.confirm;
    const run = dialog1.onConfirm();
    useStore.getState().setUi({ confirm: null });
    await dialog1.onConfirm();
    dialog1.onCancel();
    await run;
    assert.equal(await p1, true);
    assert.equal(confirmCalls, 1);
    assert.equal(cancelCalls, 0);

    let clearedCancel = 0;
    const p2 = useStore.getState().askConfirm({
      title: '外部关闭',
      message: '操作二',
      onCancel: () => { clearedCancel += 1; }
    });
    useStore.getState().setUi({ confirm: null });
    assert.equal(await p2, false);
    assert.equal(clearedCancel, 1);

    const p3 = useStore.getState().askConfirm({
      title: '抛错取消',
      message: '操作三',
      onCancel: () => { throw new Error('boom'); }
    });
    const p4 = useStore.getState().askConfirm({ title: '新确认', message: '操作四' });
    assert.equal(await p3, false);
    assert.equal(useStore.getState().ui.confirm?.title, '新确认');
    useStore.getState().ui.confirm.onCancel();
    assert.equal(await p4, false);
  } finally { useStore.setState(saved); }
});

test('严格收尾门禁设置读取、切换防乱序覆盖与失败反馈正确', async () => {
  reset();
  const saved = useStore.getState();
  const previousFetch = fetchHandler;
  const notices = [];
  const staleLoad = deferred();
  let saveAttempts = 0;
  useStore.setState({
    completionChecks: false,
    settingsData: { permissionMode: 'AUTO', completionChecks: false },
    showNotice: message => notices.push(message)
  });
  fetchHandler = async (url, init) => {
    if (url === '/api/settings') return staleLoad.promise;
    if (url === '/api/settings/completion-checks') {
      saveAttempts += 1;
      assert.equal(init.method, 'PUT');
      const body = JSON.parse(init.body);
      if (saveAttempts === 1) {
        return Response.json({ permissionMode: 'AUTO', completionChecks: body.enabled });
      }
      return new Response(JSON.stringify({ message: '设置存储只读' }), { status: 500, headers: { 'Content-Type': 'application/json' } });
    }
    throw Error('unexpected url: ' + url);
  };
  try {
    const inFlightLoad = useStore.getState().loadSettings();
    const ok = await useStore.getState().saveCompletionChecks(true);
    assert.equal(ok, true);
    assert.equal(useStore.getState().completionChecks, true);
    assert.equal(useStore.getState().settingsData?.completionChecks, true);
    assert.match(notices.at(-1), /严格收尾门禁已开启/);

    // 迟到的旧 loadSettings 绝不可覆盖刚刚保存成功的开关状态
    staleLoad.resolve(Response.json({ permissionMode: 'AUTO', completionChecks: false }));
    await inFlightLoad;
    assert.equal(useStore.getState().completionChecks, true);

    // 保存失败时返回 false、保留原值并给出明确失败反馈
    const failed = await useStore.getState().saveCompletionChecks(false);
    assert.equal(failed, false);
    assert.equal(useStore.getState().completionChecks, true);
    assert.match(notices.at(-1), /保存严格收尾门禁失败.*设置存储只读/);
  } finally { fetchHandler = previousFetch; useStore.setState(saved); }
});

test('savePlanApproval 立即生效、防止旧快照回写覆盖，并在失败时明确提示', async () => {
  reset();
  const saved = useStore.getState();
  const previousFetch = fetchHandler;
  const notices = [];
  const staleLoad = deferred();
  let saveAttempts = 0;
  useStore.setState({
    planApprovalBeforeEdit: false,
    settingsData: { permissionMode: 'AUTO', completionChecks: false, planApprovalBeforeEdit: false },
    showNotice: message => notices.push(message)
  });
  fetchHandler = async (url, init) => {
    if (url === '/api/settings') return staleLoad.promise;
    if (url === '/api/settings/plan-approval') {
      saveAttempts += 1;
      assert.equal(init.method, 'PUT');
      const body = JSON.parse(init.body);
      if (saveAttempts === 1) {
        return Response.json({ permissionMode: 'AUTO', planApprovalBeforeEdit: body.enabled });
      }
      return new Response(JSON.stringify({ message: '工作流配置只读' }), { status: 500, headers: { 'Content-Type': 'application/json' } });
    }
    throw Error('unexpected url: ' + url);
  };
  try {
    const inFlightLoad = useStore.getState().loadSettings();
    const ok = await useStore.getState().savePlanApproval(true);
    assert.equal(ok, true);
    assert.equal(useStore.getState().planApprovalBeforeEdit, true);
    assert.equal(useStore.getState().settingsData?.planApprovalBeforeEdit, true);
    assert.match(notices.at(-1), /编码前计划审批已开启/);

    staleLoad.resolve(Response.json({ permissionMode: 'AUTO', planApprovalBeforeEdit: false }));
    await inFlightLoad;
    assert.equal(useStore.getState().planApprovalBeforeEdit, true);

    const failed = await useStore.getState().savePlanApproval(false);
    assert.equal(failed, false);
    assert.equal(useStore.getState().planApprovalBeforeEdit, true);
    assert.match(notices.at(-1), /保存编码前计划审批失败.*工作流配置只读/);
  } finally { fetchHandler = previousFetch; useStore.setState(saved); }
});

test('排队消息收回与删除采用 0ms 乐观更新且只发 1 次 DELETE，不再额外轮询 GET /queue', async () => {
  reset();
  const saved = useStore.getState();
  const { api } = await import('../src/api.js');
  const original = { ...api };
  const notices = [];
  let draftText = '';
  let loadQueueCalls = 0;
  let deleteCalls = 0;
  const gate = deferred();
  api.queue = async () => {
    loadQueueCalls += 1;
    return { entries: [], revision: 'r-reloaded', held: false, waitingReason: '' };
  };
  api.deleteQueueItem = async (_id, index, revision) => {
    deleteCalls += 1;
    assert.equal(index, 0);
    assert.equal(revision, 'r1');
    return gate.promise;
  };
  useStore.setState({
    queue: ['第一条排队', '第二条排队'],
    queueEntries: [
      { content: '第一条排队', text: '第一条排队', attachments: [], imagePositions: [] },
      { content: '第二条排队', text: '第二条排队', attachments: [], imagePositions: [] }
    ],
    queueRevision: 'r1',
    showNotice: message => notices.push(message),
    composerApi: {
      getText: () => draftText,
      setText: value => { draftText = value; },
      replaceText: value => { draftText = value; },
      appendText: value => { draftText += value; },
      getDraft: () => ({ text: draftText, imagePositions: [] }),
      focus: () => {}
    }
  });
  try {
    // 收回：点击当下即放回输入框并移出队列（无需等 DELETE 返回）
    const takeBackPromise = useStore.getState().takeBackQueueItem(0);
    assert.equal(draftText, '第一条排队', '点击收回当下即填回输入框');
    assert.deepEqual(useStore.getState().queue, ['第二条排队'], '点击收回当下即乐观移出队列');
    gate.resolve({
      entries: [{ content: '第二条排队', attachments: [], imagePositions: [] }],
      revision: 'r2',
      held: false,
      waitingReason: ''
    });
    assert.equal(await takeBackPromise, true);
    assert.equal(deleteCalls, 1);
    assert.equal(loadQueueCalls, 0, '直接消费 DELETE 返回的队列快照，不再多余 GET /queue');
    assert.equal(useStore.getState().queueRevision, 'r2');

    // 删除：点击当下即乐观移出，且直接消费 DELETE 响应
    const removeGate = deferred();
    api.deleteQueueItem = async (_id, index, revision) => {
      deleteCalls += 1;
      assert.equal(index, 0);
      assert.equal(revision, 'r2');
      return removeGate.promise;
    };
    const removePromise = useStore.getState().removeQueueItem(0);
    assert.deepEqual(useStore.getState().queue, [], '点击删除当下即乐观移除');
    removeGate.resolve({ entries: [], revision: 'r3', held: false, waitingReason: '' });
    assert.equal(await removePromise, true);
    assert.equal(deleteCalls, 2);
    assert.equal(loadQueueCalls, 0);
    assert.equal(useStore.getState().queueRevision, 'r3');
  } finally { Object.assign(api, original); useStore.setState(saved); }
});

test('运行中发送排队消息在 /token 返回前即乐观入队，拒绝时干净回滚', async () => {
  reset();
  const saved = useStore.getState();
  const originalStorage = globalThis.localStorage;
  const { api, ApiError } = await import('../src/api.js');
  const original = { ...api };
  const data = new Map();
  globalThis.localStorage = {
    get length() { return data.size; },
    key: i => [...data.keys()][i],
    getItem: k => data.get(k) ?? null,
    setItem: (k, v) => data.set(k, v),
    removeItem: k => data.delete(k)
  };
  const tokenGate = deferred();
  api.submissionToken = () => tokenGate.promise;
  api.sendMessage = async () => { throw new ApiError('被拒测试', 400); };
  api.acknowledgeSubmission = async () => ({});
  useStore.setState({ running: true, modelReady: () => true, showNotice: () => {} });
  try {
    const sending = useStore.getState().submitInput('马上排队');
    assert.deepEqual(useStore.getState().queue, ['马上排队'], '不等 /token 返回即先乐观展示在队列中');
    tokenGate.resolve({ requestId: 'opt-q-1' });
    assert.equal(await sending, false);
    assert.deepEqual(useStore.getState().queue, [], '服务端拒绝后自动回滚乐观排队条目');
  } finally { Object.assign(api, original); globalThis.localStorage = originalStorage; useStore.setState(saved); }
});

test('队列立即发送、调整顺序与带图乐观入队保留 0ms 响应、缩略图预览与失败回滚', async () => {
  reset();
  const saved = useStore.getState();
  const originalStorage = globalThis.localStorage;
  const { api } = await import('../src/api.js');
  const original = { ...api };
  const data = new Map();
  const notices = [];
  globalThis.localStorage = {
    get length() { return data.size; },
    key: i => [...data.keys()][i],
    getItem: k => data.get(k) ?? null,
    setItem: (k, v) => data.set(k, v),
    removeItem: k => data.delete(k)
  };
  let loadQueueCalls = 0;
  api.queue = async () => {
    loadQueueCalls += 1;
    return { entries: useStore.getState().queueEntries, revision: 'r-sync', held: false, waitingReason: '' };
  };
  api.submissionToken = async () => ({ requestId: 'img-q-1' });
  api.acknowledgeSubmission = async () => ({});
  api.sendMessage = async () => ({ sessionId: 's', queued: true });
  useStore.setState({
    running: true,
    runId: 'run-live',
    modelReady: () => true,
    settingsData: { attachmentLimits: { maxFiles: 4, maxFileBytes: 1024 * 1024, maxTotalBytes: 2 * 1024 * 1024, maxRequestBytes: 2 * 1024 * 1024 } },
    showNotice: message => notices.push(message),
    queue: ['第一条', '第二条'],
    queueEntries: [
      { content: '第一条', text: '第一条', attachments: [], imagePositions: [] },
      { content: '第二条', text: '第二条', attachments: [], imagePositions: [] }
    ],
    queueRevision: 'r1'
  });
  try {
    // 1) 上移重排：0ms 乐观交换顺序，失败时回滚
    const moveGate = deferred();
    api.moveQueueItem = async (_id, from, to, revision) => {
      assert.equal(from, 1);
      assert.equal(to, 0);
      assert.equal(revision, 'r1');
      return moveGate.promise;
    };
    const movePromise = useStore.getState().moveQueueItem(1, 0);
    assert.deepEqual(useStore.getState().queue, ['第二条', '第一条'], '点击上移当下即交换顺序');
    moveGate.resolve({
      entries: [
        { content: '第二条', attachments: [], imagePositions: [] },
        { content: '第一条', attachments: [], imagePositions: [] }
      ],
      revision: 'r2',
      held: false,
      waitingReason: ''
    });
    assert.equal(await movePromise, true);
    assert.equal(useStore.getState().queueRevision, 'r2');
    assert.equal(loadQueueCalls, 0);

    api.moveQueueItem = async () => { throw new Error('顺序冲突'); };
    assert.equal(await useStore.getState().moveQueueItem(1, 0), false);
    assert.deepEqual(useStore.getState().queue, ['第二条', '第一条'], '重排失败回滚原顺序');
    assert.match(notices.at(-1), /调整顺序失败：顺序冲突/);

    // 2) 立即发送（插队）：0ms 乐观移出队列，成功消费快照并提示，失败时完整回滚
    const steerGate = deferred();
    loadQueueCalls = 0;
    api.steerQueueItem = async (_id, index, body) => {
      assert.equal(index, 0);
      assert.deepEqual(body, { runId: 'run-live', revision: 'r2' });
      return steerGate.promise;
    };
    const steerPromise = useStore.getState().steerQueueItem(0);
    assert.deepEqual(useStore.getState().queue, ['第一条'], '点击立即发送当下即移出队列');
    steerGate.resolve({
      entries: [{ content: '第一条', attachments: [], imagePositions: [] }],
      revision: 'r3',
      held: false,
      waitingReason: ''
    });
    assert.equal(await steerPromise, true);
    assert.equal(loadQueueCalls, 0);
    assert.match(notices.at(-1), /已插队到当前任务处理/);

    api.steerQueueItem = async () => { throw new Error('当前轮已结束'); };
    assert.equal(await useStore.getState().steerQueueItem(0), false);
    assert.deepEqual(useStore.getState().queue, ['第一条'], '插队失败回滚保留排队消息');
    assert.match(notices.at(-1), /立即发送失败：当前轮已结束/);

    // 3) 带图乐观入队保留 dataBase64，0ms 即可渲染缩略图
    const imgDataUrl = 'data:image/png;base64,iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+aBv8AAAAASUVORK5CYII=';
    const imgSubmit = useStore.getState().submitInput('带图排队', [
      { id: 'att-1', name: 'shot.png', mimeType: 'image/png', size: 68, dataBase64: imgDataUrl }
    ], [0]);
    const queuedImgEntry = useStore.getState().queueEntries.at(-1);
    assert.equal(queuedImgEntry?.attachments?.[0]?.dataBase64, imgDataUrl, '乐观入队须保留图片 dataBase64 以供立即渲染缩略图');
    assert.equal(await imgSubmit, true);
  } finally { Object.assign(api, original); globalThis.localStorage = originalStorage; useStore.setState(saved); }
});
