#!/usr/bin/env node
// node scripts/verify-model-continuity.mjs [--baseline] [pilot-server.jar]
// 真实 Pilot 进程 + 本机脚本化模型。只检查协议、工具执行和连续性，字节前缀不代表厂商缓存命中。
import assert from 'node:assert/strict';
import { spawn } from 'node:child_process';
import { createHash, randomUUID } from 'node:crypto';
import { once } from 'node:events';
import { mkdir, mkdtemp, readFile, rm, writeFile } from 'node:fs/promises';
import { createServer } from 'node:http';
import { join, resolve } from 'node:path';
import { setTimeout as delay } from 'node:timers/promises';
import { fileURLToPath } from 'node:url';
import { resolveJava, waitFor } from './smoke-env.mjs';

const root = fileURLToPath(new URL('..', import.meta.url));
const baseline = process.argv.includes('--baseline');
const jar = resolve(process.argv.slice(2).find(arg => arg !== '--baseline')
  ?? join(root, 'pilot-server/target/pilot-server-0.0.1-SNAPSHOT.jar'));
const sha256 = createHash('sha256').update(await readFile(jar)).digest('hex');
const out = join(root, 'target/model-d');
await mkdir(out, { recursive: true });
const temp = await mkdtemp(join(out, 'run-'));
const workspace = join(temp, '临时工作区 with spaces');
const token = randomUUID(), key = randomUUID();
const correction = '按更正指令，只读取 revised.txt 作为最后一份记录。';
const scenarios = [
  { id: 'flash', provider: 'deepseek', model: 'deepseek-flash', rounds: 52, steer: true, restart: true },
  { id: 'pro', provider: 'deepseek', model: 'deepseek-v4-pro', fault: 'disconnect', runtimeOnly: true },
  { id: 'glm', provider: 'glm', model: 'glm-5.4', steer: true },
  { id: 'chat', provider: 'openai', model: 'gpt-5.4', fault: 'unsupported' },
  { id: 'responses', provider: 'openai', model: 'gpt-5.3-codex', responses: true, runtimeOnly: true },
  ...['deepseek-flash', 'glm-5.4', 'gpt-5.4'].map((model, i) => ({ id: 'relay' + i, provider: 'auto', model })),
];
const report = { sha256, baseline, scenarios: [], violations: [], auxiliaryRequests: 0 };
let child, base, relay, active, gatewayError;
const pathFor = i => 'record-' + i + '.txt';
const marker = path => 'evidence-' + path;
const reasoning = id => 'fixture-only-' + id + '-完整';
const responseText = (s) => '已核对记录，最后一份是 ' + s.paths.at(-1) + '。';
function check(ok, label) {
  if (!ok) report.violations.push(active.id + ' ' + label);
}

async function api(path, body, method = body ? 'POST' : 'GET') {
  const response = await fetch(base + '/api' + path, {
    method, headers: { 'X-Pilot-Token': token, 'Content-Type': 'application/json' },
    body: body ? JSON.stringify(body) : undefined, signal: AbortSignal.timeout(12000), redirect: 'error',
  });
  const text = await response.text();
  if (!response.ok) throw Object.assign(Error(path + ' HTTP ' + response.status + ' ' + text.slice(0, 240)), {
    status: response.status,
  });
  assert(!text.includes(key), '接口泄露模拟密钥');
  return JSON.parse(text);
}

async function start() {
  // 不继承真实模型凭据、Spring 参数、代理、JAVA_TOOL_OPTIONS、个人目录和 Git 配置。
  const env = { HOME: temp, USERPROFILE: temp, TEMP: temp, TMP: temp, TMPDIR: temp, PILOT_OFFLINE: 'true',
    XDG_CONFIG_HOME: temp, XDG_CACHE_HOME: temp, APPDATA: temp, LOCALAPPDATA: temp,
    GIT_CONFIG_NOSYSTEM: '1', GIT_CEILING_DIRECTORIES: temp };
  for (const k of ['PATH', 'SystemRoot', 'WINDIR', 'PATHEXT', 'LANG', 'LC_ALL', 'JAVA_HOME']) {
    if (process.env[k]) env[k] = process.env[k];
  }
  child = spawn(resolveJava(), ['--enable-native-access=ALL-UNNAMED', '-Duser.home=' + temp, '-Djava.io.tmpdir=' + temp,
    '-jar', jar, '--spring.profiles.active=evaluation', '--server.address=127.0.0.1', '--server.port=0',
    '--pilot.security.mode=token', '--pilot.security.token=' + token, '--pilot.data.dir=' + join(temp, 'data'),
    '--pilot.agent.workspace=' + workspace, '--pilot.agent.permission-mode=READ_ONLY', '--pilot.agent.max-steps=90',
    '--pilot.desktop.launch=false', '--pilot.desktop.provision=false', '--pilot.runtime.provision=false',
    '--pilot.mobile.mode=direct', '--pilot.mobile.provision=false', '--pilot.mobile.libraries=' + join(temp, 'missing'),
    '--pilot.browser.enabled=false', '--pilot.web-search.local=false', '--pilot.multi.enabled=false',
    '--pilot.skills.enabled=false', '--pilot.model.capability-discovery.enabled=false',
    '--pilot.model.endpoint=' + relay + '/initial/v1/chat/completions', '--pilot.model.model=unconfigured'],
  { cwd: temp, env, stdio: ['ignore', 'pipe', 'pipe'], windowsHide: true });
  let logs = '', failed;
  const capture = b => { logs = (logs + b).slice(-16000); };
  child.stdout.on('data', capture);
  child.stderr.on('data', capture);
  child.once('error', e => { failed = e; });
  base = await waitFor(() => {
    if (failed) throw failed;
    if (child.exitCode !== null || child.signalCode !== null) {
      throw Error(logs.replaceAll(token, '[token]').replaceAll(key, '[key]').slice(-3000));
    }
    const match = logs.match(/Tomcat started on port (\d+)/);
    return match && 'http://127.0.0.1:' + match[1];
  }, { timeoutMs: 45000, message: '后台启动超时，请检查 JDK 25 和可执行 JAR' });
  await api('/health');
}

async function stop() {
  if (!child?.pid || child.exitCode !== null || child.signalCode !== null) return;
  const ended = once(child, 'exit');
  const timer = setTimeout(() => child.kill('SIGKILL'), 12000);
  child.kill();
  try { await ended; } finally { clearTimeout(timer); }
}

function commonBytes(a, b) {
  let i = 0;
  while (i < Math.min(a.length, b.length) && a[i] === b[i]) i++;
  return i;
}

function stream(res, chunks) {
  res.writeHead(200, { 'Content-Type': 'text/event-stream' });
  for (const chunk of chunks) res.write('data: ' + JSON.stringify(chunk) + '\n\n');
  res.end('data: [DONE]\n\n');
}

function sendModelTurn(res, s, index, responses) {
  const path = s.paths[index], id = s.id + '_' + index;
  const args = JSON.stringify({ path });
  // 特意拆开工具参数，验证分片拼装。每个任务都缺一次用量，其他轮次显式报告缓存为零。
  const missing = index === 1;
  if (missing) s.metrics.missingUsage++;
  if (responses) {
    const item = path
      ? { id: 'fc_' + id, call_id: id, type: 'function_call', name: 'read_file', arguments: args, status: 'completed' }
      : { type: 'message', role: 'assistant', content: [{ type: 'output_text', text: responseText(s) }] };
    const opaque = { type: 'reasoning', id: 'rs_' + id, summary: [], encrypted_content: 'synthetic-' + id };
    const response = { status: 'completed', output: [opaque, item] };
    if (!missing) response.usage = { input_tokens: 101, output_tokens: 9, input_tokens_details: { cached_tokens: 0 } };
    return stream(res, [
      { type: 'response.output_item.done', output_index: 0, item: opaque },
      ...(path ? [{ type: 'response.output_item.added', output_index: 1, item: { ...item, arguments: '', status: 'in_progress' } },
        ...[args.slice(0, 7), args.slice(7)].map(delta => ({
          type: 'response.function_call_arguments.delta', item_id: item.id, output_index: 1, delta,
        })), { type: 'response.output_item.done', output_index: 1, item }]
        : [{ type: 'response.output_text.delta', delta: responseText(s) }]),
      { type: 'response.completed', response },
    ]);
  }
  const chunk = (delta, finish_reason = null) => ({ choices: [{ index: 0, delta, finish_reason }] });
  const chunks = [];
  if (s.thinking) {
    chunks.push(chunk({ reasoning_content: reasoning(id).slice(0, 8) }),
      chunk({ reasoning_content: reasoning(id).slice(8) }));
  }
  if (path) {
    chunks.push(chunk({ tool_calls: [{ index: 0, type: 'function', id,
      function: { name: 'read_file', arguments: args.slice(0, 7) } }] }));
    chunks.push(chunk({ tool_calls: [{ index: 0, function: { arguments: args.slice(7) } }] }, 'tool_calls'));
  } else chunks.push(chunk({ content: responseText(s) }, 'stop'));
  if (!missing) chunks.push({ choices: [], usage: { prompt_tokens: 101, completion_tokens: 9,
    prompt_tokens_details: { cached_tokens: 0 } } });
  stream(res, chunks);
}

async function gatewayRequest(req, res) {
  assert.equal(req.headers.authorization, 'Bearer ' + key);
  const chunks = [];
  for await (const chunk of req) chunks.push(chunk);
  const raw = Buffer.concat(chunks);
  if (req.method === 'GET' && req.url.endsWith('/models')) {
    return res.end(JSON.stringify({ data: scenarios.map(({ model }) => ({ id: model })) }));
  }
  const body = JSON.parse(raw);
  const s = active, m = s.metrics;
  const messages = body.messages ?? body.input;
  if (!body.tools?.some(t => (t.function?.name ?? t.name) === 'read_file')) {
    report.auxiliaryRequests++;
    res.writeHead(200, { 'Content-Type': 'application/json' });
    return res.end(JSON.stringify({ choices: [{ message: { content: 'ok' }, finish_reason: 'stop' }] }));
  }
  m.requests++;
  assert(m.requests < s.paths.length + 12, '主请求超出预算');
  assert.equal(body.model, s.model);
  const responses = req.url.endsWith('/responses');
  assert.equal(req.url, '/' + s.id + '/v1/' + (s.responses ? 'responses' : 'chat/completions'));
  assert.equal(body.stream, true);
  if (responses) {
    assert.equal(body.store, false);
    assert(body.include?.includes('reasoning.encrypted_content'));
  }
  const effort = body.reasoning_effort ?? body.reasoning?.effort ?? '';
  if (!m.efforts.includes(effort)) m.efforts.push(effort);
  if (s.thinking) {
    if (effort !== 'max' || body.thinking?.type !== 'enabled'
      || (s.provider === 'glm' && body.thinking?.clear_thinking !== false)) m.parameterErrors++;
  } else if (s.provider === 'openai') {
    if (effort !== 'xhigh' || body.thinking) m.parameterErrors++;
  } else if (body.thinking || effort || body.prompt_cache_key || body.stream_options) m.parameterErrors++;
  const results = messages.filter(x => x.role === 'tool' || x.type === 'function_call_output');
  const calls = messages.flatMap(x => x.type === 'function_call' ? [x] : (x.tool_calls ?? []));
  const index = results.length;
  assert.equal(calls.length, index, '工具调用有遗漏或悬空');
  assert(index <= s.paths.length);
  for (let i = 0; i < index; i++) {
    const id = s.id + '_' + i;
    assert.equal(calls[i].call_id ?? calls[i].id, id);
    assert.equal(results[i].tool_call_id ?? results[i].call_id, id);
    const result = String(results[i].output ?? results[i].content);
    if (s.paths[i] === 'obsolete.txt') {
      assert.match(result, /用户已纠正/, '纠偏之前在途的工具必须跳过');
    } else {
      assert(result.includes(marker(s.paths[i])), '回传内容与文件不符 ' + id + ' ' + result.slice(0, 150));
    }
    if (JSON.parse((calls[i].function ?? calls[i]).arguments).path !== s.paths[i]) m.argumentErrors++;
  }
  if (s.thinking || responses) {
    const missing = responses
      ? calls.filter(c => !messages.some(x => x.type === 'reasoning' && x.id === 'rs_' + c.call_id
          && x.encrypted_content === 'synthetic-' + c.call_id)).length
      : messages.filter(x => x.role === 'assistant' && x.tool_calls?.length
          && x.reasoning_content !== reasoning(x.tool_calls[0].id)).length;
    if (missing) m.requestsMissingReasoning++;
    m.missingReasoningEntries += missing;
  }
  // 对比连续两次主请求的原始 UTF-8 字节，包含重试和跨重启的首个请求。
  if (s.previous) m.prefixBytes.push(commonBytes(s.previous, raw));
  s.previous = raw;
  if (s.steered) {
    // 临时任务提示也会引用用户原文，只统计独立的真实用户消息。
    const corrections = messages.filter(x => x.role === 'user' && x.content === correction);
    if (corrections.length !== 1) m.correctionErrors++;
    if (corrections.length && !s.corrected) {
      s.paths[s.paths.length - 1] = 'revised.txt';
      s.corrected = true;
    }
  }
  if (s.steer && index === 1 && !s.steered) {
    await api('/sessions/' + s.session + '/steer', { content: correction });
    s.steered = true;
  }
  if (s.fault === 'disconnect' && index === 1 && !m.disconnects) {
    m.disconnects++;
    res.writeHead(200, { 'Content-Type': 'text/event-stream' });
    res.write('data: {"choices":[{"delta":{"tool_calls":[{"index":0,"id":"partial","function":{"name":"read_file","arguments":"{"}}]}}]}\n\n');
    await delay(30);
    return res.destroy();
  }
  if (s.fault === 'unsupported' && body.stream_options) {
    m.rejections++;
    assert(m.rejections <= 2, '可选参数被拒绝后仍无限重试');
    res.writeHead(400, { 'Content-Type': 'application/json' });
    return res.end(JSON.stringify({ error: { message: 'Unsupported parameter: stream_options' } }));
  }
  if (index === s.lastIndex) m.idleRounds++;
  s.lastIndex = index;
  sendModelTurn(res, s, index, responses);
}

const gateway = createServer((req, res) => {
  gatewayRequest(req, res).catch(error => {
    gatewayError ??= error;
    res.writeHead(400);
    res.end('Invalid fixture request');
  });
});

async function configure(s) {
  const endpoint = relay + '/' + s.id + '/v1/chat/completions';
  await api('/settings/model', { endpoint, model: s.model, apiKey: key }, 'PUT');
  const current = await api('/settings/model/runtime');
  const options = { ...current.options, provider: s.provider, webSearchMode: s.responses ? 'openai-responses' : 'local' };
  if (s.provider !== 'auto') Object.assign(options, { thinkingMode: 'enabled', reasoningEffort: 'max' });
  try {
    await api('/settings/model/runtime', { model: s.model, endpoint, options }, 'PUT');
  } catch (error) {
    if (!baseline || s.provider !== 'glm' || error.status !== 400) throw error;
    s.metrics.settingsRejected = true;
  }
  const saved = await api('/settings/model/runtime');
  s.metrics.effective = saved.effective.provider;
  check(saved.effective.provider === (s.provider === 'auto' ? 'generic' : s.provider), '供应商未生效');
  check(saved.options.webSearchMode === options.webSearchMode, '手动协议未保留');
}

async function history(s) {
  const events = [];
  for (;;) {
    const page = await api('/sessions/' + s.session + '/history?limit=500&after=' + (events.at(-1)?.sequence ?? 0));
    events.push(...page.events);
    if (!page.hasMore) return events;
    assert(page.events.length, '历史游标未前进');
  }
}

async function run(s, resume = false) {
  const path = '/sessions/' + s.session;
  const content = resume ? '继续只读核对 record-52.txt。' : '只读核对每一份 record-*.txt，不修改文件。核对后告诉我最后一份文件名。';
  const message = { content };
  if (s.provider !== 'auto' && !s.runtimeOnly && !resume) message.reasoningEffort = 'max';
  // 新用户轮首个请求可以和上一轮终答共享同一批已完成工具，与无进展重试分开统计。
  s.lastIndex = null;
  const { runId } = await api(path + '/messages', message);
  await waitFor(async () => {
    if (gatewayError) throw gatewayError;
    const d = await api(path + '/diagnostics');
    if (['FAILED', 'CANCELLED', 'INTERRUPTED'].includes(d.sessionStatus)) throw Error(s.id + ' ' + JSON.stringify(d).slice(0, 900));
    return d.sessionStatus === 'COMPLETED' && d.phase === 'FINISHED' && s.lastIndex === s.paths.length;
  }, { timeoutMs: 90000, intervalMs: 100, message: s.id + ' 运行超时' });
  const events = await history(s);
  const started = events.filter(e => e.type === 'tool.started');
  const completed = events.filter(e => e.type === 'tool.completed');
  const expected = s.paths.flatMap((path, i) => path === 'obsolete.txt' ? [] : [s.id + '_' + i]);
  assert.deepEqual(started.map(e => e.payload.callId), expected);
  assert.deepEqual(completed.map(e => e.payload.callId), expected);
  assert(started.every(e => e.payload.name === 'read_file'));
  const usage = events.filter(e => e.type === 'run.usage');
  const reports = events.filter(e => e.type === 'model.request' && e.payload.report.purpose === 'main')
    .map(e => e.payload.report);
  const completedReports = reports.filter(r => r.status === 'completed');
  const m = s.metrics;
  m.actualTools = completed.length;
  m.reportedRequests = reports.length;
  m.failedRequests = reports.length - completedReports.length;
  m.estimatedRequests = completedReports.filter(r => r.usage?.exact === false && !r.usage.cacheReadObserved).length;
  m.observedZeroCache = completedReports.filter(r => r.usage?.cacheReadObserved && r.usage.cachedInputTokens === 0).length;
  m.steers = events.filter(e => e.type === 'run.steered' && e.payload.input === correction).length;
  if (s.steer) check(m.steers === 1 && !m.correctionErrors, '用户纠偏没有送达或重复');
  check(m.reportedRequests === m.requests && m.failedRequests === m.disconnects + m.rejections, '网关与事件请求计数不一致');
  check(m.estimatedRequests === m.missingUsage && m.observedZeroCache + m.estimatedRequests === completedReports.length,
    '用量缺失和缓存读取为零未正确区分');
  if (!resume) check(usage.at(-1)?.payload.exact === false, '用量缺失未标明估算');
  assert(events.some(e => e.type === 'run.completed' && e.runId === runId));
}

async function scenario(config) {
  const metrics = { id: config.id, model: config.model, requests: 0, prefixBytes: [], efforts: [], idleRounds: 0,
    requestsMissingReasoning: 0, missingReasoningEntries: 0, correctionErrors: 0, parameterErrors: 0, argumentErrors: 0,
    rejections: 0, disconnects: 0, missingUsage: 0 };
  report.scenarios.push(metrics);
  const paths = Array.from({ length: config.rounds ?? 4 }, (_, i) => pathFor(i));
  if (config.steer) paths.splice(1, 0, 'obsolete.txt');
  const s = active = { ...config, metrics, paths, thinking: ['deepseek', 'glm'].includes(config.provider) };
  await configure(s);
  const session = await api('/sessions', { title: 'continuity-' + s.id, workspace });
  s.session = session.sessionId ?? session.id;
  await run(s);
  if (s.restart) {
    metrics.toolsBeforeRestart = metrics.actualTools;
    await stop();
    await start();
    const saved = await api('/settings/model/runtime');
    assert.equal(saved.model, s.model);
    assert.equal(saved.options.provider, s.provider);
    assert.equal(saved.options.reasoningEffort, 'max');
    s.paths.push(pathFor(52));
    await run(s, true);
    metrics.restarted = true;
  }
  check(metrics.parameterErrors === 0, '厂商参数错误');
  check(metrics.argumentErrors === 0, '分片工具参数错误');
  check(metrics.requestsMissingReasoning === 0, '工具历史思考缺失');
  check(metrics.idleRounds === 0, '无进展重复请求');
  if (s.fault === 'disconnect') check(metrics.disconnects === 1, '未注入断线');
  if (s.fault === 'unsupported') check(metrics.rejections === 1, '未正确降级 stream_options');
  if (s.steer) check(s.corrected, '未按用户纠偏更新最后一个工具目标');
  metrics.minPrefixBytes = Math.min(...metrics.prefixBytes);
  metrics.meanPrefixBytes = Math.floor(metrics.prefixBytes.reduce((a, b) => a + b, 0) / metrics.prefixBytes.length);
  console.log(s.id, JSON.stringify({ ...metrics, prefixBytes: undefined }));
}

try {
  await mkdir(workspace);
  const files = [...Array.from({ length: 53 }, (_, i) => pathFor(i)), 'revised.txt'];
  await Promise.all(files.map(path => writeFile(join(workspace, path), marker(path) + '\n')));
  gateway.listen(0, '127.0.0.1');
  await once(gateway, 'listening');
  relay = 'http://127.0.0.1:' + gateway.address().port;
  await start();
  for (const config of scenarios) await scenario(config);
  const counters = ['requests', 'reportedRequests', 'actualTools', 'idleRounds', 'failedRequests', 'estimatedRequests',
    'requestsMissingReasoning', 'parameterErrors', 'argumentErrors', 'correctionErrors', 'disconnects', 'rejections'];
  report.totals = Object.fromEntries(counters.map(k => [k, report.scenarios.reduce((n, s) => n + s[k], 0)]));
  console.log('合计', JSON.stringify(report.totals));
  if (!baseline) assert.deepEqual(report.violations, []);
  report.finished = true;
} finally {
  await stop();
  gateway.closeAllConnections();
  if (gateway.listening) await new Promise(resolve => gateway.close(resolve));
  await rm(temp, { recursive: true, force: true, maxRetries: 5, retryDelay: 200 });
  const path = join(out, baseline ? 'baseline.json' : 'continuity.json');
  await writeFile(path, JSON.stringify(report, null, 2) + '\n');
  console.log('报告', path);
}
