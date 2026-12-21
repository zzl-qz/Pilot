#!/usr/bin/env node
/**
 * Pilot 跨平台薄 CLI（macOS / Windows / Linux）：
 *   pilot [dir]              在浏览器打开 Pilot 工作台并切到目标工作区（默认当前目录）
 *   pilot open [dir]         同上；支持 --print-url 仅输出地址不唤起浏览器
 *   pilot exec [opts] <msg>  无头命令行执行任务，实时流式输出正文与进度，按结果返回退出码
 *   pilot status             检查本机或指定 Pilot 服务健康状态
 */
import { spawn } from 'node:child_process';
import { randomUUID } from 'node:crypto';
import fs from 'node:fs';
import path from 'node:path';
import { pathToFileURL } from 'node:url';
import { runDaemonCommand } from './pilot-daemon.mjs';

const DEFAULT_PORT = 9999;
const DEFAULT_TIMEOUT_SECONDS = 600;
const HEALTH_TIMEOUT_MS = 2500;
const MAX_SSE_RECONNECTS = 5;
const VALID_EFFORTS = new Set(['low', 'medium', 'high', 'max', 'minimal', 'none']);
const VALID_PERMISSION_MODES = new Set(['READ_ONLY', 'ASK', 'AUTO_EDIT', 'AUTO']);

export function usageText() {
  return [
    'Pilot CLI — 从终端快速打开工作台或以无头模式执行任务',
    '',
    '用法:',
    '  pilot [dir]                        在 Pilot 工作台打开指定目录（默认当前目录）',
    '  pilot open [dir] [options]         同上',
    '  pilot exec [options] <prompt>      无头模式执行任务并流式输出结果（支持管道 stdin）',
    '  pilot status [options]             检查 Pilot 服务运行状态',
    '  pilot daemon <start|status|stop>   管理无头常驻后台实例（支持远程令牌访问）',
    '',
    '通用选项:',
    '  --url <http://host:port>           指定 Pilot 服务地址（默认 http://127.0.0.1:9999 或 $PILOT_URL）',
    '  --host <addr>                      daemon 监听地址（默认 127.0.0.1；远程连接用 0.0.0.0）',
    '  --port <port>                      仅覆盖本机端口（或 $PILOT_PORT）',
    '  --token <token>                    远程令牌模式下的访问令牌（或 $PILOT_SECURITY_TOKEN）',
    '  --data-dir <dir>                   daemon 数据与日志目录（默认 $PILOT_DATA_DIR 或 ~/.pilot）',
    '  --jar <path>                       daemon 指定可运行 Jar 路径',
    '  -h, --help                         显示本帮助',
    '',
    'open 选项:',
    '  --print-url                        仅打印目标 URL，不自动打开浏览器',
    '',
    'exec 选项:',
    '  -C, --workspace <dir>              指定任务工作区目录（默认当前目录）',
    '  --session <id>                     复用已有会话 ID（默认新建会话）',
    '  --plan                             以只读规划模式（plan）执行',
    '  --act                              以执行模式（act，默认）执行',
    '  --model <profileId>                单次运行覆盖模型预设 ID',
    '  --effort <level>                   单次运行推理强度（low / medium / high / max）',
    '  --permission-mode <mode>           覆盖会话权限模式（read_only / ask / auto_edit / auto）',
    '  --timeout <seconds>                单次任务等待超时秒数（默认 600）',
    '  --json                             以 NDJSON 输出原始事件与最终汇总',
    '  -q, --quiet                        静默进度日志，仅在 stdout 输出助手正文',
    '',
    '示例:',
    '  pilot .',
    '  pilot exec "修复登录表单空值报错并跑单测"',
    '  git diff | pilot exec --plan "审查这些改动有没有边界隐患"',
  ].join('\n');
}

export function resolveBaseUrl({ url = '', port = '', env = process.env } = {}) {
  const rawUrl = String(url || env?.PILOT_URL || '').trim();
  if (rawUrl) {
    return rawUrl.replace(/\/+$/, '');
  }
  const rawPort = String(port || env?.PILOT_PORT || DEFAULT_PORT).trim();
  const parsed = Number(rawPort);
  if (!Number.isInteger(parsed) || parsed < 1 || parsed > 65535) {
    throw new Error(`无效端口：${rawPort}`);
  }
  return `http://127.0.0.1:${parsed}`;
}

export function parseCliArgs(argv, { cwd = process.cwd(), env = process.env } = {}) {
  const args = [...argv];
  let url = '';
  let host = '';
  let port = '';
  let token = String(env?.PILOT_SECURITY_TOKEN || '').trim();
  let dataDir = '';
  let jar = '';
  let workspace = '';
  let sessionId = '';
  let mode = 'act';
  let model = '';
  let effort = '';
  let permissionMode = '';
  let timeoutSeconds = DEFAULT_TIMEOUT_SECONDS;
  let json = false;
  let quiet = false;
  let printUrl = false;
  let help = false;
  const positional = [];

  for (let i = 0; i < args.length; i++) {
    const arg = args[i];
    if (arg === '--') {
      positional.push(...args.slice(i + 1));
      break;
    }
    const eqIdx = arg.startsWith('--') ? arg.indexOf('=') : -1;
    const flag = eqIdx > 0 ? arg.slice(0, eqIdx) : arg;
    const takeValue = () => (eqIdx > 0 ? arg.slice(eqIdx + 1) : (args[++i] ?? ''));
    if (flag === '-h' || flag === '--help') help = true;
    else if (flag === '--url') url = takeValue();
    else if (flag === '--host') host = takeValue();
    else if (flag === '--port') port = takeValue();
    else if (flag === '--token') token = takeValue();
    else if (flag === '--data-dir') dataDir = takeValue();
    else if (flag === '--jar') jar = takeValue();
    else if (flag === '-C' || flag === '--workspace') workspace = takeValue();
    else if (flag === '--session') sessionId = takeValue();
    else if (flag === '--model') model = takeValue();
    else if (flag === '--effort') {
      const raw = takeValue().trim().toLowerCase();
      if (!VALID_EFFORTS.has(raw)) {
        throw new Error(`无效 --effort：${raw}（支持 low / medium / high / max）`);
      }
      effort = raw;
    } else if (flag === '--permission-mode') {
      const raw = takeValue().trim().toUpperCase().replaceAll('-', '_');
      if (!VALID_PERMISSION_MODES.has(raw)) {
        throw new Error(`无效 --permission-mode：${raw}（支持 read_only / ask / auto_edit / auto）`);
      }
      permissionMode = raw;
    } else if (flag === '--plan') mode = 'plan';
    else if (flag === '--act') mode = 'act';
    else if (flag === '--json') json = true;
    else if (flag === '-q' || flag === '--quiet') quiet = true;
    else if (flag === '--print-url') printUrl = true;
    else if (flag === '--timeout') {
      const val = Number(takeValue());
      if (!Number.isFinite(val) || val < 1) throw new Error('无效 --timeout 秒数，必须为正数');
      timeoutSeconds = Math.round(val);
    } else if (arg.startsWith('-')) {
      throw new Error(`未知参数：${arg}（运行 pilot --help 查看用法）`);
    } else {
      positional.push(arg);
    }
  }

  if (help) return { command: 'help' };

  const first = positional[0];
  let command = 'open';
  let rest = positional;
  if (first === 'open' || first === 'exec' || first === 'status' || first === 'daemon' || first === 'help') {
    command = first;
    rest = positional.slice(1);
  }
  if (command === 'help') return { command: 'help' };

  const baseUrl = resolveBaseUrl({ url, port, env });
  const targetDir = path.resolve(cwd, command === 'open' ? (rest[0] || workspace || '.') : (workspace || '.'));
  const prompt = command === 'exec' ? rest.join(' ').trim() : '';
  const daemonAction = command === 'daemon' ? (rest[0] || 'status') : '';

  return {
    command,
    daemonAction,
    baseUrl,
    host: host.trim(),
    port: port.trim(),
    dataDir: dataDir.trim(),
    jar: jar.trim(),
    token: token.trim(),
    workspace: targetDir,
    sessionId: sessionId.trim(),
    mode,
    model: model.trim(),
    effort,
    permissionMode,
    timeoutSeconds,
    json,
    quiet,
    printUrl,
    prompt,
  };
}

/** 跨平台浏览器打开命令（macOS / Windows / Linux）。 */
export function browserOpenCommand(targetUrl, platform = process.platform) {
  if (platform === 'darwin') return { bin: 'open', args: [targetUrl] };
  if (platform === 'win32') return { bin: 'cmd.exe', args: ['/c', 'start', '', targetUrl.replaceAll('&', '^&')] };
  return { bin: 'xdg-open', args: [targetUrl] };
}

function authHeaders(token, extra = {}) {
  const headers = { ...extra };
  if (token) headers.Authorization = `Bearer ${token}`;
  return headers;
}

async function fetchJson(url, { method = 'GET', body, token = '', headers = {}, timeoutMs = 15000, signal } = {}) {
  const controller = new AbortController();
  const timer = timeoutMs > 0 ? setTimeout(() => controller.abort(), timeoutMs) : null;
  const onParentAbort = () => controller.abort();
  signal?.addEventListener('abort', onParentAbort, { once: true });
  try {
    const res = await fetch(url, {
      method,
      headers: authHeaders(token, body !== undefined ? { 'Content-Type': 'application/json', ...headers } : headers),
      body: body !== undefined ? JSON.stringify(body) : undefined,
      signal: controller.signal,
    });
    const text = await res.text();
    let data = null;
    try { data = text ? JSON.parse(text) : null; } catch { data = text; }
    if (!res.ok) {
      const msg = (data && typeof data === 'object' && (data.message || data.error)) || text || `HTTP ${res.status}`;
      const err = new Error(String(msg));
      err.status = res.status;
      throw err;
    }
    return data;
  } finally {
    if (timer) clearTimeout(timer);
    signal?.removeEventListener('abort', onParentAbort);
  }
}

async function checkHealth(baseUrl, token) {
  try {
    const data = await fetchJson(`${baseUrl}/api/health`, { token, timeoutMs: HEALTH_TIMEOUT_MS });
    return { ok: true, data };
  } catch (error) {
    return { ok: false, error };
  }
}

function offlineGuidance(baseUrl) {
  const startCmd = process.platform === 'win32' ? '.\\start.cmd' : 'bash start.sh';
  return `无法连接到 Pilot 服务（${baseUrl}）。请先启动 Pilot 桌面端，或在仓库目录运行：${startCmd}`;
}

async function openUrlInBrowser(targetUrl, platform = process.platform) {
  const spec = browserOpenCommand(targetUrl, platform);
  return new Promise((resolve) => {
    try {
      const child = spawn(spec.bin, spec.args, { detached: true, stdio: 'ignore', windowsHide: true });
      child.once('error', (err) => resolve({ ok: false, error: err.message }));
      child.unref();
      resolve({ ok: true });
    } catch (err) {
      resolve({ ok: false, error: err?.message || String(err) });
    }
  });
}

async function readStdinText(stdin = process.stdin) {
  if (!stdin || stdin.isTTY) return '';
  const chunks = [];
  for await (const chunk of stdin) {
    chunks.push(typeof chunk === 'string' ? Buffer.from(chunk) : chunk);
  }
  return Buffer.concat(chunks).toString('utf8').trim();
}

/** 增量解析 SSE 流，每完整事件调用一次 onEvent({ id, event, data })（支持异步回调）。 */
export async function consumeSseStream(response, onEvent) {
  const reader = response.body?.getReader();
  if (!reader) return;
  const decoder = new TextDecoder();
  let buffer = '';
  let eventName = '';
  let eventId = '';
  let dataLines = [];

  const flush = async () => {
    if (!dataLines.length) {
      eventName = '';
      eventId = '';
      return false;
    }
    const rawData = dataLines.join('\n');
    const name = eventName || 'message';
    const id = eventId;
    eventName = '';
    eventId = '';
    dataLines = [];
    return (await onEvent({ id, event: name, data: rawData })) === false;
  };

  while (true) {
    const { value, done } = await reader.read();
    if (done) break;
    buffer += decoder.decode(value, { stream: true });
    let idx;
    while ((idx = buffer.indexOf('\n')) !== -1) {
      const line = buffer.slice(0, idx).replace(/\r$/, '');
      buffer = buffer.slice(idx + 1);
      if (line === '') {
        if (await flush()) {
          try { await reader.cancel(); } catch {}
          return;
        }
        continue;
      }
      if (line.startsWith(':')) continue;
      if (line.startsWith('id:')) eventId = line.slice(3).trim();
      else if (line.startsWith('event:')) eventName = line.slice(6).trim();
      else if (line.startsWith('data:')) dataLines.push(line.slice(5).trimStart());
    }
  }
  await flush();
}

function sleepAbortable(ms, signal) {
  return new Promise((resolve, reject) => {
    if (signal?.aborted) {
      reject(new Error('aborted'));
      return;
    }
    const t = setTimeout(() => {
      signal?.removeEventListener('abort', onAbort);
      resolve();
    }, ms);
    const onAbort = () => {
      clearTimeout(t);
      reject(new Error('aborted'));
    };
    signal?.addEventListener('abort', onAbort, { once: true });
  });
}

async function resolveInitialCursor(baseUrl, sessionId, token, signal) {
  try {
    const hist = await fetchJson(
      `${baseUrl}/api/sessions/${encodeURIComponent(sessionId)}/history?limit=1`,
      { token, timeoutMs: 5000, signal },
    );
    let maxSeq = Number(hist?.latestSequence ?? hist?.lastSequence ?? 0) || 0;
    const events = Array.isArray(hist?.events) ? hist.events : [];
    for (const ev of events) {
      const seq = Number(ev?.sequence ?? 0);
      if (Number.isFinite(seq) && seq > maxSeq) maxSeq = seq;
    }
    const revision = Number(hist?.historyRevision ?? 0) || 0;
    return { cursor: maxSeq, revision };
  } catch {
    return { cursor: 0, revision: 0 };
  }
}

export async function runCli(argv, io = {}) {
  const stdout = io.stdout || process.stdout;
  const stderr = io.stderr || process.stderr;
  const stdin = io.stdin || process.stdin;
  const cwd = io.cwd || process.cwd();
  const env = io.env || process.env;
  const platform = io.platform || process.platform;
  const openBrowser = io.openBrowser || ((u) => openUrlInBrowser(u, platform));

  let opts;
  try {
    opts = parseCliArgs(argv, { cwd, env });
  } catch (error) {
    stderr.write(`错误：${error.message}\n`);
    return 2;
  }

  if (opts.command === 'help') {
    stdout.write(`${usageText()}\n`);
    return 0;
  }

  if (opts.command === 'daemon') {
    return runDaemonCommand(opts, { checkHealth, ...io, stdout, stderr, env });
  }

  if (opts.command === 'status') {
    const health = await checkHealth(opts.baseUrl, opts.token);
    if (opts.json) {
      stdout.write(`${JSON.stringify({ ok: health.ok, baseUrl: opts.baseUrl, ...(health.ok ? { health: health.data } : { error: health.error?.message || 'offline' }) })}\n`);
    } else if (health.ok) {
      stdout.write(`Pilot 在线：${opts.baseUrl}\n`);
    } else {
      stderr.write(`${offlineGuidance(opts.baseUrl)}\n`);
    }
    return health.ok ? 0 : 2;
  }

  if (opts.command === 'open') {
    if (!fs.existsSync(opts.workspace) || !fs.statSync(opts.workspace).isDirectory()) {
      stderr.write(`目录不存在：${opts.workspace}\n`);
      return 2;
    }
    const health = await checkHealth(opts.baseUrl, opts.token);
    if (!health.ok) {
      stderr.write(`${offlineGuidance(opts.baseUrl)}\n`);
      return 2;
    }
    const targetUrl = `${opts.baseUrl}/?workspace=${encodeURIComponent(opts.workspace)}`;
    if (opts.printUrl) {
      stdout.write(`${targetUrl}\n`);
      return 0;
    }
    const opened = await openBrowser(targetUrl);
    if (opened.ok) {
      stdout.write(`已在 Pilot 打开工作区：${opts.workspace}\n${targetUrl}\n`);
      return 0;
    }
    stderr.write(`无法自动拉起系统浏览器（${opened.error || '无图形会话'}），请手动打开：\n${targetUrl}\n`);
    return 0;
  }

  // exec: 无头命令行执行
  if (!fs.existsSync(opts.workspace) || !fs.statSync(opts.workspace).isDirectory()) {
    stderr.write(`工作区目录不存在：${opts.workspace}\n`);
    return 2;
  }
  const piped = await readStdinText(stdin);
  const promptText = opts.prompt && piped && opts.prompt !== '-'
    ? `${opts.prompt}\n\n---\n${piped}`
    : (opts.prompt && opts.prompt !== '-' ? opts.prompt : piped);
  if (!promptText) {
    stderr.write('缺少任务内容。用法：pilot exec "你的任务描述"（或通过 stdin 管道输入）\n');
    return 2;
  }

  const health = await checkHealth(opts.baseUrl, opts.token);
  if (!health.ok) {
    stderr.write(`${offlineGuidance(opts.baseUrl)}\n`);
    return 2;
  }

  let sessionId = opts.sessionId;
  if (!sessionId) {
    const title = promptText.replace(/\s+/g, ' ').slice(0, 48);
    const created = await fetchJson(`${opts.baseUrl}/api/sessions`, {
      method: 'POST',
      token: opts.token,
      body: { title, workspace: opts.workspace, replaceBlank: false },
    });
    sessionId = created?.id || '';
    if (!sessionId) {
      stderr.write('创建会话失败：服务端未返回会话 ID\n');
      return 1;
    }
  }

  let requestId = randomUUID();
  try {
    const tok = await fetchJson(`${opts.baseUrl}/api/submissions/token`, { token: opts.token, timeoutMs: 5000 });
    if (tok?.requestId) requestId = tok.requestId;
  } catch {
    // 兼容未提供 token 端点的环境
  }

  const abortController = new AbortController();
  let activeRunId = '';
  let exitCode = 0;
  let printedLength = 0;
  let activeBlockId = '';
  let finished = false;
  let timedOut = false;
  let cancelPromise = null;

  const cancelActiveRun = () => {
    if (!activeRunId || cancelPromise) return cancelPromise || Promise.resolve();
    const cancelCtrl = new AbortController();
    const cancelTimer = setTimeout(() => cancelCtrl.abort(), 1500);
    cancelPromise = fetch(`${opts.baseUrl}/api/runs/${encodeURIComponent(activeRunId)}/cancel`, {
      method: 'POST',
      headers: authHeaders(opts.token),
      signal: cancelCtrl.signal,
    }).catch(() => {}).finally(() => clearTimeout(cancelTimer));
    return cancelPromise;
  };

  const timer = setTimeout(() => {
    timedOut = true;
    void cancelActiveRun();
    abortController.abort();
  }, opts.timeoutSeconds * 1000);

  const onSignal = (code) => () => {
    void cancelActiveRun();
    exitCode = code;
    abortController.abort();
  };
  const onSigInt = onSignal(130);
  const onSigTerm = onSignal(143);
  process.once('SIGINT', onSigInt);
  process.once('SIGTERM', onSigTerm);

  try {
    if (opts.permissionMode) {
      await fetchJson(`${opts.baseUrl}/api/sessions/${encodeURIComponent(sessionId)}/permission-mode`, {
        method: 'PUT',
        token: opts.token,
        body: { mode: opts.permissionMode },
        timeoutMs: 10000,
        signal: abortController.signal,
      });
    }

    let lastSeq = 0;
    let historyRevision = 0;
    if (opts.sessionId) {
      const initial = await resolveInitialCursor(opts.baseUrl, sessionId, opts.token, abortController.signal);
      lastSeq = initial.cursor;
      historyRevision = initial.revision;
    }
    let lastEventId = lastSeq > 0 ? String(lastSeq) : '';

    const openEventsStream = () => {
      const params = new URLSearchParams({ after: String(lastSeq) });
      if (historyRevision > 0) params.set('revision', String(historyRevision));
      const eventsUrl = `${opts.baseUrl}/api/sessions/${encodeURIComponent(sessionId)}/events?${params.toString()}`;
      const extraHeaders = { Accept: 'text/event-stream' };
      if (lastEventId) extraHeaders['Last-Event-ID'] = lastEventId;
      return fetch(eventsUrl, {
        headers: authHeaders(opts.token, extraHeaders),
        signal: abortController.signal,
      });
    };

    const ssePromise = openEventsStream();

    const messageBody = { content: promptText, mode: opts.mode };
    if (opts.model) messageBody.modelProfileId = opts.model;
    if (opts.effort) messageBody.reasoningEffort = opts.effort;

    const sent = await fetchJson(`${opts.baseUrl}/api/sessions/${encodeURIComponent(sessionId)}/messages`, {
      method: 'POST',
      token: opts.token,
      headers: { 'X-Pilot-Request-Id': requestId },
      body: messageBody,
      timeoutMs: 120000,
      signal: abortController.signal,
    });
    activeRunId = sent?.runId || '';
    if (!opts.quiet && !opts.json) {
      stderr.write(`[pilot] session=${sessionId}${activeRunId ? ` run=${activeRunId}` : ''} mode=${opts.mode}\n`);
    }

    let sseRes = await ssePromise;
    if (!sseRes.ok) {
      stderr.write(`订阅事件流失败：HTTP ${sseRes.status}\n`);
      return 1;
    }

    const dispatchEnvelope = (envelope, fallbackEvent) => {
      if (!envelope || typeof envelope !== 'object') return true;
      const seq = Number(envelope.sequence ?? 0);
      if (Number.isFinite(seq) && seq > 0) {
        if (seq <= lastSeq) return true;
        lastSeq = seq;
        lastEventId = String(seq);
      }
      const type = envelope.type || fallbackEvent;
      const payload = envelope.payload || envelope || {};
      if (activeRunId && envelope.runId && envelope.runId !== activeRunId) {
        return true;
      }
      if (!activeRunId && envelope.runId) {
        activeRunId = envelope.runId;
      }
      if (opts.json) {
        stdout.write(`${JSON.stringify(envelope)}\n`);
      }

      if (type === 'assistant.block.preview' && payload?.kind === 'text') {
        const blockId = String(payload.blockId || '');
        const text = String(payload.text || '');
        if (blockId !== activeBlockId) {
          activeBlockId = blockId;
          printedLength = 0;
        }
        if (!opts.json && text.length > printedLength) {
          stdout.write(text.slice(printedLength));
          printedLength = text.length;
        }
      } else if (type === 'assistant.block' && payload?.kind === 'text') {
        const blockId = String(payload.blockId || '');
        const text = String(payload.text || '');
        if (blockId !== activeBlockId) {
          activeBlockId = blockId;
          printedLength = 0;
        }
        if (!opts.json) {
          if (text.length > printedLength) {
            stdout.write(text.slice(printedLength));
          }
          if (text && !text.endsWith('\n')) stdout.write('\n');
          printedLength = text.length;
        }
      } else if (type === 'tool.started' && !opts.quiet && !opts.json) {
        const name = payload.tool || payload.name || 'tool';
        stderr.write(`[tool] -> ${name}\n`);
      } else if (type === 'tool.completed' && !opts.quiet && !opts.json) {
        const name = payload.tool || payload.name || 'tool';
        const status = payload.success === false ? 'failed' : 'ok';
        stderr.write(`[tool] <- ${name} (${status})\n`);
      } else if (type === 'approval.required' && !opts.json) {
        const sessionUrl = `${opts.baseUrl}/?session=${encodeURIComponent(sessionId)}`;
        stderr.write(`[approval] 需要人工批准（${payload.tool || '操作'}），请打开工作台处理：${sessionUrl}\n`);
      } else if (type === 'question.required' && !opts.json) {
        const sessionUrl = `${opts.baseUrl}/?session=${encodeURIComponent(sessionId)}`;
        const summary = payload.question || payload.title || '需要补充信息';
        stderr.write(`[question] ${summary}，请打开工作台回复：${sessionUrl}\n`);
      } else if (type === 'run.completed') {
        finished = true;
        exitCode = 0;
        return false;
      } else if (type === 'run.ended') {
        finished = true;
        const status = String(payload.status || '').toUpperCase();
        exitCode = status === 'COMPLETED' ? 0 : 3;
        if (!opts.json && exitCode !== 0) {
          stderr.write(`[pilot] 任务未完全完成（${status || 'ENDED'}）：${payload.summary || payload.reason || ''}\n`);
        }
        return false;
      } else if (type === 'run.failed') {
        finished = true;
        exitCode = 1;
        if (!opts.json) {
          stderr.write(`[pilot] 运行失败：${payload.message || payload.error || '未知错误'}\n`);
        }
        return false;
      } else if (type === 'run.cancelled') {
        finished = true;
        exitCode = 130;
        if (!opts.json) {
          stderr.write('[pilot] 任务已取消\n');
        }
        return false;
      }
      return true;
    };

    const handleSseFrame = async ({ id, event, data }) => {
      if (id) {
        const parsedId = Number(id);
        if (Number.isFinite(parsedId) && parsedId > lastSeq) {
          lastEventId = id;
        }
      }
      let parsed = null;
      try { parsed = JSON.parse(data); } catch { return true; }
      const type = parsed?.type || event;
      const payload = parsed?.payload || parsed || {};
      if (type === 'stream.ready' || type === 'stream.reset') {
        const rev = Number(payload?.historyRevision ?? 0);
        if (Number.isFinite(rev) && rev > 0) historyRevision = rev;
        return true;
      }
      if (type === 'stream.error') {
        if (!opts.json) {
          stderr.write(`[pilot] 事件流错误：${payload?.message || '未知错误'}\n`);
        }
        return true;
      }
      if (type === 'stream.event') {
        const seq = Number(payload?.sequence ?? 0);
        const rev = Number(payload?.historyRevision ?? historyRevision);
        if (Number.isFinite(rev) && rev > 0) historyRevision = rev;
        if (Number.isFinite(seq) && seq > lastSeq) {
          const revQuery = historyRevision > 0 ? `?revision=${encodeURIComponent(String(historyRevision))}` : '';
          const fetched = await fetchJson(
            `${opts.baseUrl}/api/sessions/${encodeURIComponent(sessionId)}/events/${seq}${revQuery}`,
            { token: opts.token, timeoutMs: 15000, signal: abortController.signal },
          );
          const fullEnvelope = fetched?.event || fetched;
          if (fullEnvelope && typeof fullEnvelope === 'object') {
            if (!fullEnvelope.sequence) fullEnvelope.sequence = seq;
            return dispatchEnvelope(fullEnvelope, fullEnvelope.type || 'message');
          }
        }
        return true;
      }
      const result = dispatchEnvelope(parsed, event);
      if (id) {
        const parsedId = Number(id);
        if (Number.isFinite(parsedId) && parsedId > lastSeq) {
          lastSeq = parsedId;
          lastEventId = id;
        }
      }
      return result;
    };

    const maxReconnects = Number.isInteger(io.maxReconnects) ? io.maxReconnects : MAX_SSE_RECONNECTS;
    const baseReconnectMs = Number.isFinite(io.reconnectDelayMs) ? io.reconnectDelayMs : 200;

    for (let attempt = 0; attempt <= maxReconnects; attempt++) {
      try {
        await consumeSseStream(sseRes, handleSseFrame);
      } catch (streamError) {
        if (finished || timedOut || abortController.signal.aborted || exitCode !== 0) {
          throw streamError;
        }
        if (attempt >= maxReconnects) {
          throw streamError;
        }
      }
      if (finished || timedOut || abortController.signal.aborted || exitCode !== 0) {
        break;
      }
      if (attempt >= maxReconnects) {
        break;
      }
      const delayMs = Math.min(2000, baseReconnectMs * (2 ** attempt));
      if (!opts.quiet && !opts.json) {
        stderr.write(`[pilot] 事件流中断，${delayMs}ms 后按 Last-Event-ID=${lastEventId || lastSeq} 自动重连 (${attempt + 1}/${maxReconnects})...\n`);
      }
      await sleepAbortable(delayMs, abortController.signal);
      sseRes = await openEventsStream();
      if (!sseRes.ok) {
        if (attempt >= maxReconnects - 1) {
          stderr.write(`重连事件流失败：HTTP ${sseRes.status}\n`);
          exitCode = 1;
          break;
        }
      }
    }

    if (!finished && !timedOut && exitCode === 0) {
      stderr.write('[pilot] 事件流提前关闭，未收到任务结束事件\n');
      exitCode = 1;
    }
    return exitCode;
  } catch (error) {
    if (cancelPromise) await cancelPromise;
    if (timedOut) {
      stderr.write(`[pilot] 等待任务超时（${opts.timeoutSeconds}s），已请求中止运行，会话 ID：${sessionId}\n`);
      return 124;
    }
    if (exitCode === 130 || exitCode === 143) return exitCode;
    stderr.write(`[pilot] 执行异常：${error?.message || error}\n`);
    return 1;
  } finally {
    clearTimeout(timer);
    process.removeListener('SIGINT', onSigInt);
    process.removeListener('SIGTERM', onSigTerm);
  }
}

const isMain = process.argv[1] && import.meta.url === pathToFileURL(path.resolve(process.argv[1])).href;
if (isMain) {
  runCli(process.argv.slice(2)).then((code) => {
    process.exitCode = code;
  });
}
