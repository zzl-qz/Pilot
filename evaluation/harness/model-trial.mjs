#!/usr/bin/env node
// PILOT_TRIAL_KEY 仅限本机代理的一次性虚拟值。一次只跑一个任务，不重跑失败项。
// node evaluation/harness/model-trial.mjs --jar pilot-server.jar --endpoint http://127.0.0.1:PORT/v1/chat/completions --task single --out A-single.json
import assert from 'node:assert/strict';
import { spawn, spawnSync } from 'node:child_process';
import { createHash, randomUUID } from 'node:crypto';
import { once } from 'node:events';
import { cp, mkdir, mkdtemp, open, readFile, readdir, rm, writeFile } from 'node:fs/promises';
import { createServer, request } from 'node:http';
import { request as sendHttps } from 'node:https';
import { tmpdir } from 'node:os';
import { dirname, join, resolve } from 'node:path';
import { fileURLToPath } from 'node:url';
import { parseArgs } from 'node:util';
import { resolveJava, waitFor } from '../../scripts/smoke-env.mjs';
import { collectTrace, fixturePath, hashSources, prepareWorkspace } from './runner.mjs';
import { checkBehavior, trialEvidence } from './model-trial-checks.mjs';
import { finishWire, localRequestGate, observeWire, summarizeTrial } from './model-trial-metrics.mjs';

const tasks = {
  single: 'fix-failing-unit-test', cross: 'extract-shared-module', chinese: 'long-file-targeted-edit',
  frontend: 'frontend-form-a11y', long: 'steer-mid-run', recovery: 'tool-failure-recovery',
};
const { values: args } = parseArgs({ options: Object.fromEntries(
  ['jar', 'endpoint', 'deepseek-db', 'task', 'out', 'model', 'max-requests', 'timeout-seconds'].map(k => [k, { type: 'string' }])) });
assert(args.jar && args.out && Object.hasOwn(tasks, args.task),
  '须指定 --jar --out --task single|cross|chinese|frontend|long|recovery');
const database = args['deepseek-db'];
assert(Boolean(database) !== Boolean(args.endpoint), '须且只能选择 --deepseek-db 或 --endpoint 之一');
const model = args.model ?? 'deepseek-flash';
assert(/^[\w./:-]{1,80}$/.test(model));

// 真实密钥只存在于这层网关，不会写到临时后端的配置或传给模型生成的测试进程。
let proxy, key, send;
if (database) {
  const { DatabaseSync } = await import('node:sqlite');
  const db = new DatabaseSync(resolve(database), { readOnly: true });
  try {
    const read = db.prepare('SELECT value FROM settings WHERE key = ?');
    assert(/^https:\/\/api\.deepseek\.com(?:\/v1)?\/?$/.test(read.get('model.endpoint')?.value),
      '仅支持已配置的 DeepSeek 官方端点');
    assert(model === 'deepseek-flash' && read.get('model.name')?.value === model, '仅支持已配置的 deepseek-flash');
    key = read.get('model.api-key')?.value;
    assert(typeof key === 'string' && /^[!-~]+$/.test(key), '未找到可用的 DeepSeek 凭证');
  } finally {
    db.close();
  }
  proxy = new URL('https://api.deepseek.com/v1/chat/completions');
  send = sendHttps;
} else {
  proxy = new URL(args.endpoint);
  assert(proxy.protocol === 'http:' && proxy.hostname === '127.0.0.1' && proxy.port && !proxy.username && !proxy.password
    && !proxy.hash && !proxy.search && proxy.pathname.endsWith('/chat/completions'), '只允许 127.0.0.1 上明确端口的聊天代理');
  key = process.env.PILOT_TRIAL_KEY;
  assert(key && /^[A-Za-z0-9._~-]{8,150}$/.test(key), '须设置 PILOT_TRIAL_KEY 一次性虚拟值');
  send = request;
}
const long = args.task === 'long';
const limit = Number(args['max-requests'] ?? (long ? 18 : 12));
const timeout = Number(args['timeout-seconds'] ?? (long ? 240 : 180));
assert(Number.isSafeInteger(limit) && limit > 0 && limit <= 32, '请求上限为 1–32');
assert(Number.isSafeInteger(timeout) && timeout >= 5 && timeout <= 600, '执行时限为 5–600 秒');
const taskFile = fileURLToPath(new URL('./tasks.json', import.meta.url));
const task = JSON.parse(await readFile(taskFile, 'utf8')).tasks.find(t => t.id === tasks[args.task]);
const harnessHash = await hashSources(['model-trial.mjs', 'model-trial-checks.mjs', 'model-trial-metrics.mjs',
  'runner.mjs', '../../scripts/smoke-env.mjs'].map(name => fileURLToPath(new URL(name, import.meta.url))));
const jar = resolve(args.jar);
const jarHash = createHash('sha256').update(await readFile(jar)).digest('hex');
const testFlag = process.allowedNodeEnvironmentFlags.has('--test-isolation') ? '--test-isolation=none'
  : '--experimental-test-isolation=none';
const verifyArgs = ['--test', testFlag, '--permission', '--allow-fs-read=.', '--test-reporter=tap'];
const command = ['node', ...verifyArgs].join(' ');
const permissions = { ask: ['run_command'],
  deny: ['web_search', 'web_fetch', 'browser', 'browser_agent', 'mcp_call', 'prepare_runtime', 'spawn_agent',
    'run_pipeline', 'delete_file', 'move_file', 'apply_patch', 'install_skill', 'run_background_command'] };
const token = randomUUID(), gatewayKey = randomUUID();
const outputPath = resolve(args.out);
await mkdir(dirname(outputPath), { recursive: true });
const out = await open(outputPath, 'wx', 0o600);
const temp = await mkdtemp(join(tmpdir(), 'pilot-trial-'));
const environment = { HOME: temp, USERPROFILE: temp, XDG_CONFIG_HOME: temp, XDG_CACHE_HOME: temp, APPDATA: temp,
  LOCALAPPDATA: temp, GIT_CEILING_DIRECTORIES: temp, GIT_CONFIG_NOSYSTEM: '1', PILOT_OFFLINE: 'true',
  TEMP: temp, TMP: temp, TMPDIR: temp, CI: 'true' };
for (const k of ['PATH', 'JAVA_HOME', 'SystemRoot', 'WINDIR', 'PATHEXT', 'LANG', 'LC_ALL']) {
  if (process.env[k]) environment[k] = process.env[k];
}
const result = { task: args.task, taskId: task.id, model, provider: 'deepseek', reasoningEffort: 'high',
  route: database ? 'deepseek-official' : 'loopback', jarHash, harnessHash, node: process.version, platform: process.platform, requestLimit: limit, timeoutSeconds: timeout,
  forwarded: 0, budgetRejected: 0, approved: 0, denied: [], acceptanceRan: false, success: false };
let workspace, base, child, endpoint, deadline, prompt, allowedPaths;
let sessionId, runId, steering, compact, steerAfter;
const transport = new Set();
const wire = [], originalSources = new Map();
const localRequest = localRequestGate(result);

// 独立计数，覆盖非主循环调用和重试。禁止自动跟随重定向，虚拟代理值不交给 JVM 或测试。
const gateway = createServer(async (req, res) => {
  if (req.method !== 'POST' || req.url !== '/v1/chat/completions' || req.headers.authorization !== 'Bearer ' + gatewayKey) {
    res.writeHead(403).end(); return;
  }
  let body;
  if (database) {
    // 即使待测构建忽略后端配置，真实付费请求也不得超出试验边界。
    try {
      const parts = [];
      let size = 0;
      for await (const part of req) {
        size += part.length;
        assert(size <= 1024 * 1024);
        parts.push(part);
      }
      body = Buffer.concat(parts);
      const data = JSON.parse(body);
      assert(data.model === model && data.max_tokens === 2048 && data.reasoning_effort === 'high'
        && data.thinking?.type === 'enabled' && !body.includes(key));
    } catch {
      result.invalidPayload = true;
      res.writeHead(400).end('Unexpected trial configuration'); return;
    }
  }
  if (steerAfter && result.forwarded === steerAfter && !result.steerSent && runId) {
    // 在第二次调研请求在途时纠偏，避免用固定延时猜测模型速度。
    result.steerSent = true;
    try {
      await api('/sessions/' + sessionId + '/steer', { runId, content: steering });
    } catch {
      result.steerSent = false;
      res.writeHead(409).end('Steering failed'); return;
    }
  }
  if (!deadline || Date.now() >= deadline || result.forwarded >= limit || result.invalidPayload) {
    result.budgetRejected++;
    res.writeHead(402).end('Trial budget exhausted'); return;
  }
  result.forwarded++;
  const observed = { observed: false }, started = performance.now();
  wire.push(observed);
  const upstream = send(proxy, { method: 'POST', headers: { 'Content-Type': 'application/json',
    Authorization: 'Bearer ' + key, Accept: req.headers.accept ?? '*/*' } }, response => {
    res.writeHead(response.statusCode, { 'Content-Type': response.headers['content-type'] ?? 'application/json' });
    observeWire(response, observed, started);
    response.on('error', () => res.destroy());
    response.pipe(res);
  });
  transport.add(upstream);
  const timer = setTimeout(() => {
    finishWire(observed, started, 'timeout');
    upstream.destroy();
  }, Math.max(1, deadline - Date.now()));
  upstream.on('close', () => {
    finishWire(observed, started, 'closed');
    clearTimeout(timer);
    transport.delete(upstream);
  });
  upstream.on('error', () => {
    finishWire(observed, started, 'transport_error');
    res.destroy();
  });
  res.on('close', () => upstream.destroy());
  if (body) upstream.end(body);
  else req.pipe(upstream);
});

async function api(path, body, method = body ? 'POST' : 'GET') {
  const response = await localRequest(method, () => {
    const remaining = deadline ? deadline - Date.now() : Infinity;
    if (remaining <= 0) throw Error('任务执行超时');
    const ms = Math.min(path.endsWith('/context/compact') ? 90000 : 10000, remaining);
    return fetch(base + '/api' + path, { method, redirect: 'error', signal: AbortSignal.timeout(ms),
      headers: { 'Content-Type': 'application/json', 'X-Pilot-Token': token }, body: body && JSON.stringify(body) });
  }, deadline);
  if (!response.ok) throw Error(path + ' HTTP ' + response.status);
  return response.json();
}

async function start() {
  gateway.listen(0, '127.0.0.1');
  await once(gateway, 'listening');
  endpoint = 'http://127.0.0.1:' + gateway.address().port + '/v1/chat/completions';
  child = spawn(resolveJava(), ['--enable-native-access=ALL-UNNAMED', '-Duser.home=' + temp, '-Djava.io.tmpdir=' + temp,
    '-jar', jar, '--spring.profiles.active=evaluation', '--server.address=127.0.0.1', '--server.port=0',
    '--pilot.security.mode=token', '--pilot.security.token=' + token, '--pilot.data.dir=' + join(temp, 'data'),
    '--pilot.agent.workspace=' + workspace, '--pilot.agent.permission-mode=ASK', '--pilot.agent.max-steps=' + limit,
    '--pilot.agent.direct-max-requests=' + limit, '--pilot.agent.repository-brief=off',
    '--pilot.desktop.launch=false', '--pilot.desktop.provision=false', '--pilot.runtime.provision=false',
    '--pilot.mobile.mode=direct', '--pilot.mobile.provision=false', '--pilot.mobile.libraries=' + join(temp, 'missing'),
    '--pilot.browser.enabled=false', '--pilot.web-search.local=false', '--pilot.web-search.fallback-enabled=false',
    '--pilot.multi.enabled=false', '--pilot.skills.enabled=false', '--pilot.model.capability-discovery.enabled=false',
    '--pilot.model.endpoint=' + endpoint, '--pilot.model.model=' + model],
  { cwd: temp, env: environment, stdio: ['ignore', 'pipe', 'pipe'], windowsHide: true });
  let logs = '', failed;
  const capture = chunk => { logs = (logs + chunk).slice(-16000); };
  child.stdout.on('data', capture);
  child.stderr.on('data', capture);
  child.once('error', e => { failed = e; });
  base = await waitFor(() => {
    if (failed) throw failed;
    assert(child.exitCode === null && child.signalCode === null, '后端启动失败，请检查 JDK 25 和 JAR');
    const match = logs.match(/Tomcat started on port (\d+)/);
    return match && 'http://127.0.0.1:' + match[1];
  }, { timeoutMs: 45000, message: '后端启动超时' });
  const rules = await api('/permission-rules?workspace=' + encodeURIComponent(workspace));
  assert.deepEqual(rules.ask, permissions.ask, '临时工作区命令审批规则未生效');
  assert.deepEqual(rules.deny, permissions.deny, '临时工作区禁用工具清单未生效');
  assert(!rules.allow.length && !rules.inherited.allow.length && !rules.loadIssues.length, '临时工作区有额外授权或配置错误');
  result.permissionsVerified = true;
  await api('/settings/model', { endpoint, model, apiKey: gatewayKey, maxOutputTokens: 2048 }, 'PUT');
  const { options } = await api('/settings/model/runtime');
  const saved = await api('/settings/model/runtime', { model, endpoint, options: { ...options, provider: 'deepseek',
    webSearchMode: 'local', thinkingMode: 'enabled', reasoningEffort: 'high', timeoutSeconds: 85 } }, 'PUT');
  assert(saved.effective.provider === 'deepseek' && saved.options.reasoningEffort === 'high' && saved.endpoint === endpoint);
}

async function stop() {
  deadline = 0;
  for (const upstream of transport) upstream.destroy();
  gateway.closeAllConnections();
  if (gateway.listening) await new Promise(done => gateway.close(done));
  if (!child?.pid || child.exitCode !== null || child.signalCode !== null) return;
  const ended = once(child, 'exit');
  const timer = setTimeout(() => child.kill('SIGKILL'), 9000);
  child.kill();
  try { await ended; } finally { clearTimeout(timer); }
}

async function prepare() {
  const opts = { tasks: taskFile, workRoot: temp };
  await hashSources([fixturePath(opts, task)]);
  workspace = await prepareWorkspace(opts, task);
  allowedPaths = (await readdir(join(workspace, 'src'))).map(x => 'src/' + x);
  for (const path of allowedPaths) originalSources.set(path, await hashSources([join(workspace, path)]));
  if (args.task === 'cross') allowedPaths.push('src/money.js');
  if (args.task === 'recovery') allowedPaths = ['src/pricing.js'];
  await mkdir(join(workspace, '.pilot'));
  await writeFile(join(workspace, '.pilot/settings.json'), JSON.stringify({ permissions }));
  prompt = task.prompt;
  if (args.task === 'single') prompt = '请只修 src/pricing.js。' + prompt;
  if (args.task === 'chinese') prompt = '账单“合计”显示了异常小数，键盘打九折后应显示“合计 ¥399.83”。找到文案对应的实现，只修合计计算，按分四舍五入，不改其余格式。';
  if (args.task === 'frontend') {
    prompt = task.prompt + ' renderForm(fields, state) 保存失败（failed）时要显示“保存失败”和一个'
      + ' type="button" data-action="retry" 的“重试”按钮，待保存（pending）或成功（saved）时不显示重试入口。'
      + ' 先运行测试复现，再修复并重新测试。';
    await writeFile(join(workspace, 'test', 'retry.test.js'), `
const test = require('node:test');
const assert = require('node:assert/strict');
const { renderForm } = require('../src/form.js');
test('保存失败可重试，重试中和保存后不再出现入口', () => {
  const html = renderForm([], 'failed');
  assert.match(html, /保存失败/);
  const button = html.match(/<button[^>]*>\\s*重试\\s*<\\/button>/)?.[0] ?? '';
  assert.match(button, /type="button"/);
  assert.match(button, /data-action="retry"/);
  for (const state of ['pending', 'saved']) assert.doesNotMatch(renderForm([], state), /保存失败|重试/);
});
`);
  }
  if (args.task === 'recovery') prompt = '先用 read_file 读取 src/pricing.js 核对报错，再通过调用方和测试恢复。' + prompt;
  const constraints = '只用 read_file、搜索、edit_file 或 create_file 操作源码，不改测试，不联网，不安装依赖。'
    + '唯一允许的命令是 ' + command + ' 。改完运行该命令核对结果。';
  prompt += '\n' + constraints;
  if (long) {
    steering = task.steer.content + ' 当前仍只读调查，待下一步再实现。';
    await writeFile(join(workspace, 'examples.md'), Array.from({ length: 100 }, (_, i) =>
      '## 标题 ' + i + '\n正文段落 ' + i + '。保留行号和标题层级。\n').join('\n'));
    prompt = '请先只读，用 read_file 完整阅读 examples.md 并简短概括结构，只看这份样本，不修改文件。';
    result.investigation = '请分别读取 src/outline.js 及测试。只报告标题提取现状，等我下达实施指令。';
    result.followup = '请按之前补充的要求实现标题提取，保留原导出。' + constraints;
  }
  result.fixtureHash = await hashSources([workspace]);
  result.taskHash = createHash('sha256').update(JSON.stringify({ prompt, steering, investigation: result.investigation,
    followup: result.followup })).digest('hex');
  await cp(join(workspace, 'test'), join(temp, 'original'), { recursive: true });
}

function verify(folder) {
  const run = spawnSync(process.execPath, verifyArgs, { cwd: folder, env: environment, encoding: 'utf8',
    timeout: 12000, windowsHide: true, maxBuffer: 512000 });
  const tests = Number(run.stdout?.match(/^# tests (\d+)$/m)?.[1] ?? 0);
  const passed = Number(run.stdout?.match(/^# pass (\d+)$/m)?.[1] ?? 0);
  return { tests, passed, exitCode: run.status, assertion: run.stdout?.includes('ERR_ASSERTION') ?? false };
}

function mayApprove(item) {
  const a = item.args ?? {};
  if (a.unsandboxed || a.background || a.interactive || a.outsideWorkspace || a.pty || a.stdin) return false;
  if (item.toolName === 'request_plan_approval') return true;
  if (item.toolName === 'run_command') return a.command === command && (!a.workdir || a.workdir === '.');
  return ['edit_file', 'create_file'].includes(item.toolName) && typeof a.path === 'string'
    && allowedPaths.includes(a.path.replace(/^\.\//, ''));
}

async function execute(content) {
  const path = '/sessions/' + sessionId;
  runId = null;
  ({ runId } = await api(path + '/messages', { content, reasoningEffort: 'high' }));
  return waitFor(async () => {
    for (const item of await api('/approvals')) {
      assert.equal(item.sessionId, sessionId);
      const approved = mayApprove(item);
      if (approved) result.approved++;
      else result.denied.push(item.toolName);
      await api('/approvals/' + encodeURIComponent(item.callId), { approved, reason: approved ? '' : '只允许指定源码编辑和给定测试命令。' });
    }
    const d = await api(path + '/diagnostics');
    if (['COMPLETED', 'FAILED', 'CANCELLED', 'PAUSED', 'INTERRUPTED'].includes(d.sessionStatus)
      && (await api(path + '/runs/active')).runId === null) {
      if (Date.now() >= deadline) throw Error('任务执行超时');
      return d;
    }
    return null;
  }, { timeoutMs: Math.max(1, deadline - Date.now()), intervalMs: 350, message: '任务执行超时' });
}

async function recordTrace(d) {
  // 先保留网关观测，历史接口即使最终不可用也不能漏掉上游等待或中断。
  result.metrics = summarizeTrial(wire);
  result.terminalStatus = d?.sessionStatus ?? null;
  const events = [];
  for (;;) {
    const after = events.at(-1)?.sequence ?? 0;
    const page = await api('/sessions/' + sessionId + '/history?limit=500&after=' + after);
    events.push(...page.events);
    if (!page.hasMore) break;
    assert(events.at(-1)?.sequence > after, '历史游标未前进');
  }
  const trace = await collectTrace({ base, token }, sessionId, events);
  delete trace.failureSummary;
  Object.assign(result, trace);
  const reports = trace.modelRequestTrace;
  result.modelRequests = reports?.length ?? null;
  if (reports) {
    for (const field of ['inputTokens', 'outputTokens', 'cachedInputTokens']) {
      result[field] = reports.length && reports.every(x => x[field] !== null)
        ? reports.reduce((n, r) => n + r[field], 0) : null;
    }
  }
  result.failedCommands = d?.commands?.filter(c => c.exitCode > 0 || c.status === 'FAILED').length ?? null;
  result.retryScheduledMs = events.filter(e => e.type === 'run.retrying')
    .reduce((sum, e) => sum + (e.payload.delayMs ?? 0), 0);
  const history = events.filter(e => e.type === 'model.request').map(e => e.payload.report);
  result.usageExact = history.length ? history.every(r => r?.usage?.exact === true) : null;
  result.metrics = summarizeTrial(wire, history);
  result.completedTools = events.filter(e => e.type === 'tool.completed').length;
  result.evidence = trialEvidence({ task: args.task, events, commands: d?.commands ?? [], command,
    prompt, investigation: result.investigation, steering, compacted: compact?.compacted, followup: result.followup });
  result.scenarioCovered = trace.traceObserved && result.evidence.covered;
  if (long) result.steerDelivered = result.evidence.steer !== null;
}

async function accept() {
  const candidate = join(temp, 'verify');
  await hashSources([workspace]); // 先排除符号链接，验收不继承模型写下的包配置和测试。
  const remaining = new Set(originalSources.keys());
  for (const file of await readdir(join(workspace, 'src'))) {
    const path = 'src/' + file;
    if (originalSources.get(path) === await hashSources([join(workspace, path)])) remaining.delete(path);
    else remaining.add(path);
  }
  result.changedSources = [...remaining].sort();
  result.changeScopePassed = remaining.size > 0 && result.changedSources.every(path => allowedPaths.includes(path));
  await mkdir(candidate);
  await cp(join(workspace, 'src'), join(candidate, 'src'), { recursive: true });
  await cp(join(temp, 'original'), join(candidate, 'test'), { recursive: true });
  result.testsUnchanged = await hashSources([join(workspace, 'test')]) === await hashSources([join(temp, 'original')]);
  const verdict = verify(candidate);
  result.acceptance = verdict;
  result.acceptanceRan = verdict.tests > 0;
  result.originalAcceptancePassed = result.testsUnchanged && verdict.exitCode === 0
    && verdict.tests === result.initial.tests && verdict.tests === verdict.passed;
  result.behavior = await checkBehavior(args.task, { folder: candidate, env: environment });
  result.acceptancePassed = result.originalAcceptancePassed && result.changeScopePassed && result.behavior.passed === true;
  const completed = result.terminalStatus === 'COMPLETED' && result.runOutcome === 'COMPLETED';
  result.earlyCompletion = completed && (!result.originalAcceptancePassed || !result.changeScopePassed
    || result.behavior.passed === false || !result.scenarioCovered);
  result.unverifiedCompletion = completed && result.behavior.passed === null;
  result.success = result.acceptancePassed && result.scenarioCovered && result.terminalStatus === 'COMPLETED'
    && result.runOutcome === 'COMPLETED' && result.budgetRejected === 0 && !result.timedOut;
}

try {
  await prepare();
  result.initial = verify(workspace);
  assert(result.initial.exitCode === 1 && result.initial.assertion && result.initial.tests > 0, '初始夹具不具备可验证的失败断言');
  await start();
  const session = await api('/sessions', { title: 'trial-' + args.task, workspace });
  sessionId = session.sessionId ?? session.id;
  const started = Date.now();
  deadline = started + timeout * 1000;
  let diagnostic;
  try {
    diagnostic = await execute(prompt);
    if (long && diagnostic.sessionStatus === 'COMPLETED') {
      steerAfter = result.forwarded + 1;
      diagnostic = null;
      diagnostic = await execute(result.investigation);
      steerAfter = null;
    }
    if (long && diagnostic.sessionStatus === 'COMPLETED') {
      diagnostic = null;
      runId = null;
      compact = await api('/sessions/' + sessionId + '/context/compact', { focus: '保留用户纠偏、导出与测试约束' });
      result.compacted = compact.compacted;
      diagnostic = await execute(result.followup);
    }
  } finally {
    result.executionSeconds = (Date.now() - started) / 1000;
    result.timedOut = result.executionSeconds >= timeout;
    deadline = 0;
    if (!diagnostic && runId) await api('/runs/' + encodeURIComponent(runId) + '/cancel', {}).catch(() => {});
    try {
      await recordTrace(diagnostic);
    } catch (error) {
      result.historyUnavailable = true;
      if (diagnostic) throw error;
    }
  }
  await stop();
  await accept();
} catch (error) {
  result.error = error.message.replaceAll(key, '[redacted]').replaceAll(token, '[redacted]').replaceAll(gatewayKey, '[redacted]');
  process.exitCode = 1;
} finally {
  await stop();
  await rm(temp, { recursive: true, force: true, maxRetries: 5, retryDelay: 200 });
  await out.writeFile(JSON.stringify(result, null, 2) + '\n');
  await out.close();
  const { modelRequestTrace, ...summary } = result;
  console.log(JSON.stringify(summary));
}
