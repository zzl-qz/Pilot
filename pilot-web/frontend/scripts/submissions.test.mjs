import test from 'node:test';
import assert from 'node:assert/strict';
globalThis.window = { fetch: async () => { throw Error('unexpected network'); } };
const { createSubmissions } = await import('../src/lib/submissions.js');
const { ApiError } = await import('../src/api.js');
const deferred = () => { let resolve; const promise = new Promise(r => { resolve = r; }); return { promise, resolve }; };
function fixture() {
  const data = new Map();
  const storage = { get length() { return data.size; }, key: i => [...data.keys()][i], getItem: k => data.get(k) ?? null, setItem: (k,v) => data.set(k,v), removeItem: k => data.delete(k) };
  const calls = []; let id = 0;
  const client = {
    submissionToken: async () => ({ requestId: `request-${++id}` }),
    sendMessage: async (sessionId, body, requestId) => { calls.push({ sessionId, body, requestId }); return { sessionId, runId: 'r' }; },
    submissionResult: async () => ({ state: 'unknown' }),
    acknowledgeSubmission: async () => {}
  };
  return { data, storage, calls, client, manager: createSubmissions(client, () => storage) };
}
test('凭据先持久化再发送，成功后清理；相同正文的两次明确意图使用不同标识', async () => {
  const f = fixture();
  f.client.sendMessage = async (sessionId, body, requestId) => {
    assert.equal(f.manager.pending(sessionId)[0].requestId, requestId);
    assert.equal([...f.data.values()][0].includes('dataBase64'), false);
    f.calls.push(requestId); return { sessionId };
  };
  for (let i=0;i<2;i++) assert.equal((await f.manager.submit('s', { content: '任务', attachments: [{ dataBase64:'abc' }] }, () => true)).state, 'accepted');
  assert.equal(f.data.size, 0); assert.equal(new Set(f.calls).size, 2);
});
test('执行后丢失响应只查询一次回执，不重发 POST', async () => {
  const f = fixture();
  f.client.sendMessage = async (...args) => { f.calls.push(args); throw TypeError('响应丢失'); };
  f.client.submissionResult = async () => ({ state: 'accepted' });
  assert.equal((await f.manager.submit('s', {content:'任务'}, () => true)).state, 'accepted');
  assert.equal(f.calls.length,1); assert.equal(f.manager.pending('s').length,0);
});
test('未知结果跨刷新保留，连续点击不会重新申请凭据或重复提交', async () => {
  const f = fixture(); f.client.sendMessage = async (...args) => { f.calls.push(args); throw Error('超时'); };
  assert.equal((await f.manager.submit('s', { content:'任务' }, () => true)).state, 'unknown');
  const reopened = createSubmissions(f.client, () => f.storage);
  for (let i=0;i<3;i++) assert.equal((await reopened.submit('s', {content:'任务'}, () => true)).state,'blocked');
  assert.equal(f.calls.length,1);
  f.client.submissionResult = async () => ({state:'accepted'});
  assert.equal((await reopened.check(reopened.pending('s')[0])).state,'accepted');
  assert.equal(f.calls.length,1); assert.equal(f.manager.pending('s').length,0);
});
test('回执确认失败跨刷新保留确认凭据，重新联网只重试确认而不执行消息', async () => {
  const f=fixture();let acknowledgments=0;
  f.client.acknowledgeSubmission=async()=>{acknowledgments++;throw Error('确认丢包');};
  assert.equal((await f.manager.submit('s',{content:'任务'},()=>true)).state,'accepted');
  await new Promise(resolve=>setImmediate(resolve));
  assert.equal(f.data.size,1);assert.equal(f.manager.pending('s').length,0);
  await new Promise(resolve=>setImmediate(resolve));
  f.client.acknowledgeSubmission=async()=>{acknowledgments++;};
  const reopened=createSubmissions(f.client,()=>f.storage);
  assert.equal(reopened.pending('another-session').length,0);
  await new Promise(resolve=>setImmediate(resolve));
  assert.equal(f.data.size,0);assert.equal(f.calls.length,1);assert.ok(acknowledgments>=2);
});
test('明确 4xx 拒绝允许修改后新提交；未知 409 与 5xx 保留凭据', async () => {
  for (const [error, expected] of [[new ApiError('校验失败',400),'rejected'],[new ApiError('执行中',409,true),'unknown'],[new ApiError('磁盘失败',507),'unknown']]) {
    const f=fixture(); f.client.sendMessage=async()=>{throw error;};
    assert.equal((await f.manager.submit('s',{content:'任务'},()=>true)).state,expected);
    assert.equal(f.manager.pending('s').length,expected==='rejected'?0:1);
  }
});
test('凭据获取失败、存储不可用时不发送业务请求，锁会释放', async () => {
  const f=fixture(); const token=f.client.submissionToken;
  f.client.submissionToken=async()=>{throw Error('offline');};
  assert.equal((await f.manager.submit('s',{content:'任务'},()=>true)).state,'rejected');
  f.client.submissionToken=token;
  f.storage.setItem=()=>{throw Error('QuotaExceeded');};
  assert.equal((await f.manager.submit('s',{content:'任务'},()=>true)).state,'rejected');
  assert.equal(f.calls.length,0);
});

test('一条损坏的旧凭据不再阻止其他会话发送，并可导出和删除', async () => {
  const f=fixture();
  f.data.set('pilot.pending-submission:broken','{not json');
  // 正常会话照常发送：损坏记录不能把整个读取打断
  assert.equal((await f.manager.submit('s1',{content:'任务'},()=>true)).state,'accepted');
  assert.deepEqual(f.manager.pending('s1'),[]);
  const broken = f.manager.corrupted();
  assert.equal(broken.length,1);
  assert.equal(broken[0].key,'pilot.pending-submission:broken');
  assert.equal(broken[0].raw,'{not json');
  assert.match(f.manager.exportCorrupted(), /\{not json/);
  // 损坏记录跨刷新仍然存在，且仍不阻塞
  const reopened = createSubmissions(f.client, () => f.storage);
  assert.equal(reopened.corrupted().length,1);
  assert.equal((await reopened.submit('s2',{content:'任务'},()=>true)).state,'accepted');
  // 人工删除后才消失；删除不会发送任何请求
  const before = f.calls.length;
  reopened.forgetCorrupted('pilot.pending-submission:broken');
  assert.equal(reopened.corrupted().length,0);
  assert.equal(f.calls.length,before);
  assert.equal(f.data.has('pilot.pending-submission:broken'),false);
});

test('损坏凭据与正常待确认凭据共存时，正常凭据仍阻止自己的会话', async () => {
  const f=fixture(); f.client.sendMessage=async(sessionId)=>{ if (sessionId==='s1') throw Error('超时'); f.calls.push(sessionId); return { sessionId }; };
  assert.equal((await f.manager.submit('s1',{content:'任务'},()=>true)).state,'unknown');
  f.data.set('pilot.pending-submission:broken','null');
  assert.equal(f.manager.corrupted().length,1);
  assert.equal(f.manager.pending('s1').length,1);
  // 同一会话仍有真实待确认凭据：继续保持阻止，不能因为损坏记录被跳过而重复发送
  assert.equal((await f.manager.submit('s1',{content:'任务'},()=>true)).state,'blocked');
  // 其他会话不受影响
  assert.equal((await f.manager.submit('s2',{content:'任务'},()=>true)).state,'accepted');
  assert.deepEqual(f.calls, ['s2']);
});
test('同窗口并发提交只执行一次；令牌期间切换会话取消尚未发送的任务', async () => {
  const f=fixture(), gate=deferred(); f.client.submissionToken=()=>gate.promise;
  const first=f.manager.submit('s',{content:'任务'},()=>false);
  assert.equal((await f.manager.submit('s',{content:'任务'},()=>true)).state,'blocked');
  gate.resolve({requestId:'id'}); assert.equal((await first).state,'blocked');
  assert.equal(f.calls.length,0); assert.equal(f.data.size,0);
  f.client.submissionToken=async()=>({requestId:'next'});
  assert.equal((await f.manager.submit('s',{content:'任务'},()=>true)).state,'accepted');
});
test('另一标签页识别在途租约；租约过期仍保留崩溃恢复防重发', async () => {
  const f = fixture();
  const gate = deferred();
  f.client.sendMessage = async () => gate.promise;
  const firstTab = createSubmissions(f.client, () => f.storage, 'tab-a');
  const secondTab = createSubmissions(f.client, () => f.storage, 'tab-b');
  const first = firstTab.submit('shared', { content: '任务' }, () => true);
  await new Promise(resolve => setImmediate(resolve));
  assert.equal(firstTab.pending('shared')[0].tabId, 'tab-a');
  assert.equal((await secondTab.submit('shared', { content: '另一任务' }, () => true)).message, '另一标签页正在提交，请等待本次结果。');
  assert.equal(f.calls.length, 0);
  const record = firstTab.pending('shared')[0];
  f.data.set('pilot.pending-submission:' + record.requestId, JSON.stringify({ ...record, leaseUntil: Date.now() - 1 }));
  assert.equal((await secondTab.submit('shared', { content: '重试' }, () => true)).state, 'blocked');
  assert.equal(f.calls.length, 0);
  gate.resolve({ sessionId: 'shared', runId: 'r' });
  assert.equal((await first).state, 'accepted');
});

test('查询失败、空响应和确认回执失败均不会自动重做任务', async () => {
  const f=fixture(); f.client.sendMessage=async(...args)=>{f.calls.push(args);return null;};
  f.client.submissionResult=async()=>{throw Error('offline');};
  assert.equal((await f.manager.submit('s',{content:'任务'},()=>true)).state,'unknown');
  const record=f.manager.pending('s')[0];
  assert.equal((await f.manager.check(record)).state,'unknown');
  f.client.submissionResult=async()=>({state:'rejected',response:{message:'无效消息'}});
  f.client.acknowledgeSubmission=async()=>{throw Error('offline');};
  assert.deepEqual(await f.manager.check(record),{state:'rejected',message:'无效消息',response:{message:'无效消息'}});
  assert.equal(f.calls.length,1); assert.equal(f.data.size,1); assert.equal(f.manager.pending('s').length,0);
});

test('工作区写锁 409 透传结构化冲突载荷并释放凭据以便一键重试', async () => {
  const f = fixture();
  const conflict = { code: 'WORKSPACE_BUSY', occupantSessionId: 'ses-a', occupantSessionTitle: '主会话', gitRepository: true };
  f.client.sendMessage = async () => { throw new ApiError('工作区正被主会话写入', 409, false, conflict); };
  const outcome = await f.manager.submit('s', { content: '改代码' }, () => true);
  assert.equal(outcome.state, 'rejected');
  assert.equal(outcome.status, 409);
  assert.deepEqual(outcome.payload, conflict);
  assert.equal(f.manager.pending('s').length, 0);
});
