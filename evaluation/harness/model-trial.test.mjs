import test from 'node:test';
import assert from 'node:assert/strict';
import { EventEmitter } from 'node:events';
import { cp, mkdtemp, readFile, rm, writeFile } from 'node:fs/promises';
import { join } from 'node:path';
import { tmpdir } from 'node:os';
import { fileURLToPath } from 'node:url';
import { checkBehavior, trialEvidence } from './model-trial-checks.mjs';
import { inspectWire, summarizeTrial } from './model-trial-metrics.mjs';

const command = 'node --test';
function scenario(task, steps) {
  const events = [], commands = [];
  let runId = 'main';
  const emit = (type, payload) => events.push({ sequence: events.length + 1, type, payload, runId });
  for (const step of steps) {
    const callId = String(events.length + 1);
    if (step.startsWith?.('phase:')) {
      runId = step.slice(6);
      emit('run.started', { input: runId });
    } else if (typeof step === 'number') {
      const taskId = 't-' + callId;
      commands.push({ taskId, command, exitCode: step, status: step ? 'FAILED' : 'COMPLETED' });
      emit('tool.started', { callId, name: 'run_command' });
      emit('tool.completed', { callId, resultSummary: '任务ID: ' + taskId });
    } else if (Array.isArray(step)) {
      const [name, path, resultSummary] = step;
      emit('tool.started', { callId, name, summary: 'path=' + path });
      emit('tool.completed', { callId, resultSummary });
    } else emit(step, { input: step === 'run.steered' ? 'steering' : 'followup' });
  }
  return trialEvidence({ task, command, commands, events, prompt: 'sample', investigation: 'investigation',
    steering: 'steering', followup: 'followup', compacted: true });
}

test('末次验证非零退出或缺少可核对的命令记录时，旧绿不能覆盖它', () => {
  const edit = ['edit_file', 'src/pricing.js', '已修改 src/pricing.js'];
  assert.equal(scenario('single', [edit, 0, 2]).covered, false);
  assert.equal(scenario('single', [edit, 0, ['run_command', '', '任务ID: missing']]).covered, false);
  assert.equal(scenario('single', [edit, 2, 0]).covered, true);
});

test('前端失败、源码修复和复测必须按顺序完成，不接受旧成功记录或被拒绝的编辑', () => {
  const edit = ['edit_file', 'src/form.js', '已修改 src/form.js'];
  assert.equal(scenario('frontend', [1, edit, 0]).covered, true);
  assert.equal(scenario('frontend', [0, 1, edit, 1]).covered, false);
  assert.equal(scenario('frontend', [1, edit, 0, edit]).covered, false);
  assert.equal(scenario('frontend', [1, ['edit_file', 'src/form.js', 'ERROR: 拒绝'], 0]).covered, false);
  assert.equal(scenario('frontend', [edit, 1, 0]).covered, false);
});

test('恢复必须先观察指定文件缺失，再成功创建并验证', () => {
  const missing = ['read_file', 'src/pricing.js', 'ERROR: 文件不存在: src/pricing.js'];
  const create = ['create_file', 'src/pricing.js', '已创建 src/pricing.js'];
  assert.equal(scenario('recovery', [missing, create, 0]).covered, true);
  assert.equal(scenario('recovery', [missing, ['create_file', 'src/other.js', '已创建 src/other.js'], 0]).covered, false);
  assert.equal(scenario('recovery', [create, missing, 0]).covered, false);
});

test('长任务必须在纠偏和压缩后收到实施请求才可改源码', () => {
  const edit = ['edit_file', 'src/outline.js', '已修改 src/outline.js'];
  const sample = ['read_file', 'examples.md', '1 | ## 标题'];
  const source = ['read_file', 'src/outline.js', '1 | source'];
  const tests = ['read_file', 'test/outline.test.js', '1 | tests'];
  const phases = ['phase:sample', sample, 'phase:investigation', source, 'run.steered', tests,
    'context.compacted', 'phase:followup'];
  assert.equal(scenario('long', [...phases, edit, 0]).covered, true);
  assert.equal(scenario('long', [edit, ...phases, 0]).covered, false);
  assert.equal(scenario('long', ['run.steered', 'run.started', 'context.compacted', edit, 0]).covered, false);
  for (const read of [sample, source, tests]) {
    assert.equal(scenario('long', [...phases.filter(x => x !== read), edit, 0]).covered, false);
  }
  assert.equal(scenario('long', [source, ...phases.filter(x => x !== source), edit, 0]).covered, false);
  assert.equal(scenario('long', [...phases.filter(x => x !== tests), tests, edit, 0]).covered, false);
  assert.equal(scenario('long', [...phases, ['read_file', 'src/outline.js', '2 | source'], edit, 0]).covered, true);
});

async function fixture(t, name) {
  const root = await mkdtemp(join(tmpdir(), 'pilot-trial-test-'));
  t.after(() => rm(root, { recursive: true, force: true }));
  await cp(fileURLToPath(new URL('./references/' + name, import.meta.url)), root, { recursive: true });
  return { folder: root, env: { HOME: root, USERPROFILE: root, PATH: process.env.PATH, TEMP: root, TMPDIR: root,
    ...(process.env.SystemRoot ? { SystemRoot: process.env.SystemRoot } : {}) } };
}

test('跨文件验证拒绝输出相同却没有引用共享模块的实现', async t => {
  const context = await fixture(t, 'extract-shared-module');
  assert.equal((await checkBehavior('cross', context)).passed, true);
  const receipt = join(context.folder, 'src/receipt.js');
  await writeFile(receipt, (await readFile(receipt, 'utf8')).replace('require(\'./money.js\')',
    '{ formatCents: cents => "¥" + (cents / 100).toFixed(2) }'));
  assert.equal((await checkBehavior('cross', context)).passed, false);
});

test('Chromium 验证可点击重试与状态切换，隐藏按钮不能算通过', { timeout: 55000 }, async t => {
  const context = await fixture(t, 'frontend-form-a11y');
  const file = join(context.folder, 'src/form.js');
  const source = (await readFile(file, 'utf8')).replace('renderForm(fields) {',
    'renderForm(fields, state) { if (state === "failed") return \'保存失败<button type="button" data-action="retry">重试</button>\';');
  await writeFile(file, source);
  const actual = await checkBehavior('frontend', context);
  if (actual.passed === null) return t.skip(actual.reason);
  assert.equal(actual.passed, true, JSON.stringify(actual));
  await writeFile(file, source.replace('<button type=', '<button hidden type='));
  assert.equal((await checkBehavior('frontend', context)).passed, false);
});

function streamed(deltas, usage) {
  const frames = deltas.map(delta => ({ choices: [{ delta }] }));
  frames.push({ choices: [], usage });
  return inspectWire(Buffer.from(frames.map(f => 'data: ' + JSON.stringify(f) + '\n\n').join('') + 'data: [DONE]\n\n'));
}

test('缓存未知与实测零值不同。按总输入加权，未知费用不按零处理', () => {
  const a = streamed([{ content: '答' }], { prompt_tokens: 100, prompt_cache_hit_tokens: 0, completion_tokens: 7 });
  const b = streamed([{ content: '答' }], { prompt_tokens: 300, prompt_cache_hit_tokens: 200, completion_tokens: 4 });
  const missing = streamed([{ content: '答' }], { prompt_tokens: 100, completion_tokens: 9 });
  assert.equal(summarizeTrial([a]).cacheHitRatio, 0);
  assert.equal(summarizeTrial([a, b]).cacheHitRatio, 0.5);
  const partial = summarizeTrial([a, b, missing]);
  assert.equal(partial.cacheHitRatio, null);
  assert.equal(partial.observedCacheHitRatio, 0.5);
  assert.equal(partial.cacheObservedRequests, 2);
  assert.equal(partial.providerCost, null);
});

test('网关仅在显式未命中量与命中量合计等于输入时计入缓存观测，保留其他用量', () => {
  const usage = { prompt_tokens: 100, prompt_cache_hit_tokens: 20, completion_tokens: 7 };
  const valid = streamed([{ content: '答' }], { ...usage, prompt_cache_miss_tokens: 80 });
  for (const miss of [50, 81, -1, 79.5, '80', null]) {
    const invalid = streamed([{ content: '答' }], { ...usage, prompt_cache_miss_tokens: miss });
    const report = summarizeTrial([valid, invalid]);
    assert.equal(report.cacheObservedRequests, 1, JSON.stringify(miss));
    assert.equal(report.observedInputTokens, 100);
    assert.equal(report.observedCachedInputTokens, 20);
    assert.equal(report.observedCacheHitRatio, 0.2);
    assert.equal(report.cacheHitRatio, null);
    assert.equal(report.promptTokens, 200);
    assert.equal(report.completionTokens, 14);
    assert.equal(report.unobservedResponses, 0);
  }
});

test('普通 JSON 的嵌套命中量同样核对未命中，缺省未命中字段仍兼容', () => {
  const reply = (hits, misses) => inspectWire(Buffer.from(JSON.stringify({
    choices: [{ message: { content: '答' } }],
    usage: { prompt_tokens: 100, prompt_tokens_details: { cached_tokens: hits }, prompt_cache_miss_tokens: misses }
  })));
  assert.equal(reply(20, 50).hits, null);
  assert.equal(reply(20).hits, 20);
  assert.equal(reply(0, 100).hits, 0);
  assert.equal(reply(100, 0).hits, 100);
  assert.equal(reply(undefined, 80).hits, null);
});

test('重复指令按完整参数比较，工具分片、空回复、传输中断分开计数', () => {
  const call = arg => ({ tool_calls: [{ index: 0, function: { arguments: arg } }] });
  const name = { tool_calls: [{ index: 0, function: { name: 'read_file' } }] };
  const tool = streamed([name, call('{"path":'), call('"x"}')]);
  const second = streamed([name, call('{"path": "x"}')]);
  const idle = streamed([{ reasoning_content: '内部字段' }, { content: '  ' }]);
  const broken = inspectWire(Buffer.from('data: {"choices":'));
  const report = summarizeTrial([tool, second, idle, broken]);
  assert.equal(report.repeatedToolCalls, 1);
  assert.equal(report.emptyResponses, 1);
  assert.equal(report.unobservedResponses, 1);
  assert.equal(JSON.stringify(report).includes('内部字段'), false);
});

test('网关费用要求所有请求均有金额与同一币种，首字节不能替代首 token', () => {
  const priced = streamed([{ content: '答' }], { cost: 0.1, currency: 'USD' });
  const second = { ...priced, cost: 0, firstByteMs: 30, durationMs: 400 };
  const rows = [priced, second];
  const report = summarizeTrial(rows, [{ firstTokenMs: 0 }, { firstTokenMs: null }]);
  assert.deepEqual(report.providerCost, { total: 0.1, currency: 'USD' });
  assert.equal(report.estimatedCost, null);
  assert.deepEqual(report.firstToken, { observed: 1, p50Ms: 0, p95Ms: 0 });
  assert.equal(report.firstByte.p50Ms, 30);
  assert.equal(report.response.p95Ms, 400);
  assert.equal(summarizeTrial([priced, { ...second, currency: 'CNY' }]).providerCost, null);
  assert.equal(summarizeTrial([priced, { observed: false }]).providerCost, null);
});

test('无效工具实参、缓存超过输入与未知响应不能转为成功观测', () => {
  const bad = streamed([{ tool_calls: [{ function: { name: 'edit_file', arguments: '{"path":' } }] }],
    { prompt_tokens: 32, prompt_cache_hit_tokens: 38 });
  const report = summarizeTrial([bad]);
  assert.equal(report.cacheHitRatio, null);
  assert.equal(report.observedCacheHitRatio, null);
  assert.equal(report.malformedToolCalls, 1);
  assert.equal(report.emptyResponses, 0);
  assert.equal(summarizeTrial([{ observed: false }]).repeatedToolCalls, null);
});

function trialRow(task, hits, tokens) {
  const usage = streamed([{ content: '答' }], { prompt_tokens: tokens, prompt_cache_hit_tokens: hits });
  return { task, taskId: task, taskHash: 'a'.repeat(64), fixtureHash: 'b'.repeat(64),
    harnessHash: 'c'.repeat(64), jarHash: 'd'.repeat(64), model: 'fixture', provider: 'synthetic',
    node: 'v22', platform: 'test', reasoningEffort: 'high', requestLimit: 12, timeoutSeconds: 180,
    permissionsVerified: true, testsUnchanged: true, initial: { tests: 3, passed: 1, assertion: true, exitCode: 1 },
    acceptance: { tests: 3, passed: 3, exitCode: 0 }, acceptanceRan: true, originalAcceptancePassed: true,
    changeScopePassed: true, behavior: { passed: true }, acceptancePassed: true, scenarioCovered: true,
    traceObserved: true, evidence: { covered: true }, terminalStatus: 'COMPLETED', runOutcome: 'COMPLETED',
    budgetRejected: 0, success: true, earlyCompletion: false, unverifiedCompletion: false, forwarded: 1,
    executionSeconds: 3, completedTools: 2, modelRequestTrace: [{ firstTokenMs: 50, durationMs: 100 }],
    metrics: summarizeTrial([usage]) };
}

test('A/B 哈希、审批或结论不符均拒绝。测试通过但耗尽预算保留为失败', async () => {
  const { compareTrials } = await import('./model-trial-compare.mjs');
  const a = trialRow('single', 0, 10);
  const b = { ...a, jarHash: 'e'.repeat(64), runOutcome: 'FAILED', terminalStatus: 'FAILED', budgetRejected: 1, success: false };
  const summary = compareTrials([[a, b]]);
  assert.equal(summary.A.successful, 1);
  assert.equal(summary.B.successful, 0);
  assert.equal(summary.B.acceptancePassed, 1);
  for (const bad of [{ taskHash: 'f'.repeat(64) }, { fixtureHash: 'f'.repeat(64) }, { harnessHash: 'f'.repeat(64) },
    { permissionsVerified: false }, { success: true }, { behavior: { passed: false } }, { requestLimit: 16 },
    { route: 'deepseek-official' }, { invalidPayload: true }]) {
    assert.throws(() => compareTrials([[a, { ...b, ...bad }]]));
  }
});

test('A/B 对照按实际输入加权，遇到缺失观测保留未知，禁止重复计入同一记录', async () => {
  const { compareTrials } = await import('./model-trial-compare.mjs');
  const pair = (a, b) => [a, { ...b, jarHash: 'e'.repeat(64) }];
  const one = pair(trialRow('single', 0, 100), trialRow('single', 100, 100));
  const two = pair(trialRow('cross', 300, 300), trialRow('cross', undefined, 300));
  const { A, B } = compareTrials([one, two]);
  assert.equal(A.cacheHitRatio, 0.75);
  assert.equal(A.observedCacheMissTokens, 100);
  assert.equal(A.observedCacheInputTokens, 400);
  assert.equal(B.cacheHitRatio, null);
  assert.equal(B.observedCacheHitRatio, 1);
  assert.equal(B.observedCacheMissTokens, 0);
  assert.equal(B.observedCacheInputTokens, 100);
  assert.equal(B.modelRetries, null);
  assert.equal(B.providerCost, null);
  assert.throws(() => compareTrials([one, one]));
});

test('构建相同或超时却记为成功时拒绝对照，旧版没有逐请求等待数据仍可读', async () => {
  const { compareTrials } = await import('./model-trial-compare.mjs');
  const a = trialRow('single', 10, 100);
  const b = { ...a, jarHash: 'e'.repeat(64) };
  assert.throws(() => compareTrials([[a, { ...b, executionSeconds: 181 }]]));
  assert.throws(() => compareTrials([[a, { ...a, executionSeconds: 4 }]]));
  delete a.metrics.wireTimings;
  const result = compareTrials([[a, b]]);
  assert.equal(result.A.wireWait.observed, 0);
  assert.equal(result.A.successful, 1);
});

test('响应中断也保留等待耗时，网关拒绝不混入已转发的等待分位', async () => {
  const { observeWire, finishWire } = await import('./model-trial-metrics.mjs');
  const { compareTrials } = await import('./model-trial-compare.mjs');
  const response = Object.assign(new EventEmitter(), { statusCode: 200 });
  const partial = { observed: false };
  observeWire(response, partial, performance.now() - 80);
  response.emit('data', Buffer.from('data: {'));
  response.emit('aborted');
  response.emit('close');
  assert.equal(partial.endReason, 'aborted');
  assert.ok(partial.durationMs >= 79);
  const noResponse = { observed: false };
  finishWire(noResponse, performance.now() - 200, 'timeout');
  const a = trialRow('single', 5, 10);
  const b = { ...a, jarHash: 'e'.repeat(64), forwarded: 2, success: false, budgetRejected: 1,
    modelRequestTrace: [{ durationMs: 90 }, { durationMs: 210 }, { durationMs: 3 }],
    metrics: summarizeTrial([partial, noResponse]) };
  const { B } = compareTrials([[a, b]]);
  assert.equal(B.wireWait.observed, 2);
  assert.equal(B.firstByte.observed, 1);
  assert.equal(B.failedWireWait.observed, 2);
  assert.equal(B.reportedRequests, 3);
  assert.equal(B.observedCacheMissTokens, null);
});

test('HTTP 提前关闭只采信已完整到达的 SSE 终态与用量，分片工具增量单独计时', async () => {
  const { observeWire } = await import('./model-trial-metrics.mjs');
  const measure = tail => {
    const response = Object.assign(new EventEmitter(), { statusCode: 200 });
    const record = { observed: false };
    observeWire(response, record, performance.now());
    const delta = { tool_calls: [{ function: { name: 'read_file', arguments: '{}' } }] };
    const event = 'data: ' + JSON.stringify({ choices: [{ delta }] }) + '\n\n';
    response.emit('data', Buffer.from(event.slice(0, 22)));
    response.emit('data', Buffer.from(event.slice(22) + tail));
    response.emit('aborted');
    response.emit('close');
    return summarizeTrial([record]);
  };
  const end = 'data: {"choices":[{"finish_reason":"tool_calls"}]}\n\n';
  const usage = 'data: {"choices":[],"usage":{"prompt_tokens":12,"prompt_cache_hit_tokens":8,'
    + '"completion_tokens":6,"completion_tokens_details":{"reasoning_tokens":2}}}\n\n';
  for (const tail of [end + usage, end + usage + 'data: [DONE]\n\n']) {
    const complete = measure(tail);
    assert.equal(complete.cacheHitRatio, 8 / 12);
    assert.equal(complete.promptTokens, 12);
    assert.equal(complete.completionTokens, 6);
    assert.equal(complete.reasoningTokens, 2);
    assert.equal(complete.firstToolDelta.observed, 1);
  }
  for (const tail of [usage, end, end + usage.trim(), end + usage.slice(0, -8)]) {
    const partial = measure(tail);
    assert.equal(partial.cacheHitRatio, null);
    assert.equal(partial.reasoningTokens, null);
  }
});

test('本地轮询有间隔，仅 GET 遭 429 才按提示等待，超时与写操作不重发', async () => {
  const { localRequestGate } = await import('./model-trial-metrics.mjs');
  const counters = {};
  let now = 1000, calls = 0;
  const gate = localRequestGate(counters, () => now, async ms => { now += ms; });
  const blocked = () => { calls++; return new Response(null, {status: 429, headers: { 'Retry-After': '2' }}); };
  await gate('GET', () => new Response(null));
  await gate('GET', () => calls === 0 ? blocked() : new Response(null));
  assert.equal(now, 3350);
  assert.equal(counters.localReadRetries, 1);
  assert.equal((await gate('POST', blocked)).status, 429);
  assert.equal((await gate('PUT', blocked)).status, 429);
  assert.equal((await gate('GET', blocked, now + 600)).status, 429);
  assert.equal(calls, 4);
});

test('直连试验拒绝中转、改模型以及同时指定代理，不把凭证带进错误信息', async t => {
  const { DatabaseSync } = await import('node:sqlite');
  const { spawnSync } = await import('node:child_process');
  const folder = await mkdtemp(join(tmpdir(), 'pilot-trial-settings-'));
  t.after(() => rm(folder, { force: true, recursive: true }));
  const filename = join(folder, 'settings.db');
  const db = new DatabaseSync(filename);
  t.after(() => db.close());
  db.exec('CREATE TABLE settings (key TEXT PRIMARY KEY, value TEXT)');
  const put = db.prepare('INSERT OR REPLACE INTO settings(key, value) VALUES(?, ?)');
  const cli = fileURLToPath(new URL('./model-trial.mjs', import.meta.url));
  function reject(expected, ...extra) {
    const run = spawnSync(process.execPath, [cli, '--jar', 'never-start.jar', '--deepseek-db', filename,
      '--task', 'single', '--out', join(folder, 'never-run.json'), ...extra], { encoding: 'utf8' });
    assert.notEqual(run.status, 0);
    assert.match(run.stderr, expected);
    assert.doesNotMatch(run.stderr + run.stdout, /trial-secret-protected/);
  }
  put.run('model.api-key', 'trial-secret-protected');
  put.run('model.name', 'deepseek-flash');
  put.run('model.endpoint', 'https://api.deepseek.com.example/v1');
  reject(/仅支持已配置的 DeepSeek 官方端点/);
  put.run('model.endpoint', 'https://api.deepseek.com/v1');
  reject(/仅支持已配置的 deepseek-flash/, '--model', 'custom');
  reject(/只能选择/, '--endpoint', 'http://127.0.0.1:1/v1/chat/completions');
  put.run('model.api-key', '');
  reject(/未找到可用的 DeepSeek 凭证/);
});

test('本地缓存审计只取指定时间段内的请求计数，缺失与不可能的读数不进入分母', async t => {
  const { DatabaseSync } = await import('node:sqlite');
  const { spawnSync } = await import('node:child_process');
  const folder = await mkdtemp(join(tmpdir(), 'pilot-cache-audit-'));
  t.after(() => rm(folder, { force: true, recursive: true }));
  const filename = join(folder, 'probe.db');
  const db = new DatabaseSync(filename);
  db.exec('CREATE TABLE events (type TEXT, payload TEXT, session_id TEXT, run_id TEXT)');
  const put = db.prepare('INSERT INTO events VALUES(?, ?, ?, ?)');
  function add(inputTokens, cachedInputTokens, extra = {}, type = 'model.request') {
    const report = { provider: 'deepseek', model: 'deepseek-flash', startedAt: 2000, purpose: 'main',
      prefix: { change: 'append_only', fingerprint: 'private-id' },
      usage: { inputTokens, cachedInputTokens, cacheReadObserved: cachedInputTokens != null }, ...extra };
    put.run(type, JSON.stringify({ report, input: 'private-input' }), 'private-session', 'private-run');
  }
  add(100, 100);
  add(300, 0);
  add(400, null);
  add(100, 101);
  add(100, 99, { startedAt: 900 });
  add(100, 99, { model: 'another' });
  add(100, 99, {}, 'run.usage');
  add(50, 40, { purpose: 'private-purpose', prefix: { change: 'private-change' } });
  db.close();
  const cli = fileURLToPath(new URL('./cache-audit.mjs', import.meta.url));
  const result = spawnSync(process.execPath, [cli, '--db', filename, '--provider', 'deepseek',
    '--model', 'deepseek-flash', '--since', '1970-01-01T00:00:01Z'], { encoding: 'utf8' });
  assert.equal(result.status, 0, result.stderr);
  assert.doesNotMatch(result.stdout, /private-/);
  const report = JSON.parse(result.stdout);
  assert.equal(report.total.requests, 5);
  assert.equal(report.total.observed, 3);
  assert.equal(report.total.missed, 310);
  assert.equal(report.total.atLeast99, 1);
  assert.equal(report.byPurpose.main.hitRatio, 0.25);
  assert.equal(report.byChange.append_only.input, 400);
  assert.equal(report.byPurpose.other.read, 40);
});
