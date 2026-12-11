/**
 * 跨平台无头常驻后台实例管理（Windows / macOS / Linux）：
 *   pilot daemon start [--host 0.0.0.0] [--port 9999] [--token <secret>] [--data-dir <dir>]
 *   pilot daemon status [--data-dir <dir>] [--json]
 *   pilot daemon stop [--data-dir <dir>] [--json]
 */
import { spawn, spawnSync } from 'node:child_process';
import { randomBytes } from 'node:crypto';
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import { fileURLToPath } from 'node:url';

const SCRIPTS_DIR = path.dirname(fileURLToPath(import.meta.url));
const LAUNCH_SCRIPT = path.join(SCRIPTS_DIR, 'pilot-launch.mjs');
const DEFAULT_PORT = 9999;

export function isLoopbackHost(host) {
  const clean = String(host || '').trim().toLowerCase();
  return clean === '' || clean === '127.0.0.1' || clean === 'localhost' || clean === '::1' || clean === '[::1]';
}

export function resolveDaemonDataDir({ dataDir = '', env = process.env } = {}) {
  const raw = String(dataDir || env?.PILOT_DATA_DIR || '').trim();
  return raw ? path.resolve(raw) : path.join(os.homedir(), '.pilot');
}

export function daemonStatePath(dataDir) {
  return path.join(dataDir, 'daemon.json');
}

export function daemonLogPath(dataDir) {
  return path.join(dataDir, 'daemon.log');
}

export function connectUrlForDaemon(host, port) {
  const cleanHost = String(host || '127.0.0.1').trim();
  if (!cleanHost || cleanHost === '0.0.0.0' || cleanHost === '::' || cleanHost === '[::]') {
    return `http://127.0.0.1:${port}`;
  }
  const formatted = cleanHost.includes(':') && !cleanHost.startsWith('[') ? `[${cleanHost}]` : cleanHost;
  return `http://${formatted}:${port}`;
}

export function buildDaemonLaunchArgs({ host = '127.0.0.1', port = DEFAULT_PORT, dataDir = '', jar = '' } = {}) {
  const args = ['--headless', '--host', host, '--port', String(port)];
  if (dataDir) args.push('--data-dir', dataDir);
  if (jar) args.push('--jar', jar);
  return args;
}

/** 跨平台终止进程（组）：Windows 使用 taskkill /PID /T /F；POSIX 优先发给进程组 -pid，失败再回退 pid。 */
export function terminateProcess(
  pid,
  signal = 'SIGTERM',
  { platform = process.platform, killFn = process.kill, spawnSyncFn = spawnSync } = {},
) {
  if (!Number.isInteger(pid) || pid <= 0) {
    throw new Error(`无效进程 PID：${pid}`);
  }
  if (platform === 'win32') {
    const result = spawnSyncFn('taskkill', ['/PID', String(pid), '/T', '/F'], {
      encoding: 'utf8',
      windowsHide: true,
    });
    if (result.error) {
      throw result.error;
    }
    if (result.status !== 0 && result.status !== 128) {
      const detail = [result.stderr, result.stdout].filter(Boolean).join('\n').trim();
      const err = new Error(detail || `taskkill 失败（退出码 ${result.status ?? 'unknown'}）`);
      err.status = result.status;
      throw err;
    }
    return;
  }
  try {
    killFn(-pid, signal);
    return;
  } catch (err) {
    if (err?.code !== 'ESRCH' && err?.code !== 'EPERM') {
      throw err;
    }
  }
  killFn(pid, signal);
}

export function isProcessAlive(pid) {
  if (!Number.isInteger(pid) || pid <= 0) return false;
  try {
    process.kill(pid, 0);
    return true;
  } catch (err) {
    return err?.code === 'EPERM';
  }
}

export function readDaemonState(dataDir) {
  const stateFile = daemonStatePath(dataDir);
  if (!fs.existsSync(stateFile)) return null;
  try {
    return JSON.parse(fs.readFileSync(stateFile, 'utf8'));
  } catch {
    return null;
  }
}

export function writeDaemonState(dataDir, state) {
  fs.mkdirSync(dataDir, { recursive: true });
  fs.writeFileSync(daemonStatePath(dataDir), `${JSON.stringify(state, null, 2)}\n`, 'utf8');
}

export function removeDaemonState(dataDir) {
  const stateFile = daemonStatePath(dataDir);
  if (fs.existsSync(stateFile)) {
    fs.rmSync(stateFile, { force: true });
  }
}

function defaultSpawnDaemon({ launchArgs, logFile, env }) {
  fs.mkdirSync(path.dirname(logFile), { recursive: true });
  const logFd = fs.openSync(logFile, 'a');
  try {
    const child = spawn(process.execPath, [LAUNCH_SCRIPT, ...launchArgs], {
      detached: true,
      stdio: ['ignore', logFd, logFd],
      windowsHide: true,
      env,
    });
    child.unref();
    return child.pid;
  } finally {
    fs.closeSync(logFd);
  }
}

function sleep(ms) {
  return new Promise((resolve) => setTimeout(resolve, ms));
}

async function handleStatus(opts, ctx) {
  const state = readDaemonState(ctx.dataDir);
  const pid = state?.pid || null;
  const alive = pid ? ctx.isAlive(pid) : false;
  const probeUrl = state?.url || opts.baseUrl;
  const health = await ctx.checkHealth(probeUrl, opts.token);
  const payload = {
    running: alive,
    healthy: health.ok,
    pid: alive ? pid : null,
    host: state?.host || null,
    port: state?.port || null,
    url: probeUrl,
    remote: Boolean(state?.remote),
    logFile: state?.logFile || daemonLogPath(ctx.dataDir),
    startedAt: state?.startedAt || null,
  };
  if (opts.json) {
    ctx.stdout.write(`${JSON.stringify(payload)}\n`);
  } else if (alive || health.ok) {
    const modeLabel = payload.remote ? '远程令牌模式' : '本机回环模式';
    ctx.stdout.write(`Pilot 无头后台实例运行中（PID ${payload.pid ?? '外部管理'}，${modeLabel}）：${probeUrl}\n日志：${payload.logFile}\n`);
  } else {
    ctx.stderr.write(`Pilot 无头后台实例未运行（数据目录：${ctx.dataDir}）\n`);
  }
  return alive || health.ok ? 0 : 2;
}

async function handleStart(opts, ctx) {
  const host = String(opts.host || '127.0.0.1').trim();
  const rawPort = String(opts.port || ctx.env?.PILOT_PORT || DEFAULT_PORT).trim();
  const port = Number(rawPort);
  if (!Number.isInteger(port) || port < 1 || port > 65535) {
    ctx.stderr.write(`错误：无效端口 ${rawPort}\n`);
    return 2;
  }
  const existing = readDaemonState(ctx.dataDir);
  if (existing && ctx.isAlive(existing.pid)) {
    const health = await ctx.checkHealth(existing.url || connectUrlForDaemon(host, port), opts.token);
    if (opts.json) {
      ctx.stdout.write(`${JSON.stringify({ started: false, alreadyRunning: true, healthy: health.ok, ...existing })}\n`);
    } else {
      ctx.stdout.write(`Pilot 后台实例已在运行（PID ${existing.pid}）：${existing.url}\n`);
    }
    return 0;
  }

  const remote = !isLoopbackHost(host);
  const generatedToken = remote && !opts.token ? randomBytes(16).toString('hex') : '';
  const token = opts.token || generatedToken;
  const probeUrl = connectUrlForDaemon(host, port);
  const logFile = daemonLogPath(ctx.dataDir);
  const launchArgs = buildDaemonLaunchArgs({ host, port, dataDir: ctx.dataDir, jar: opts.jar });
  const launchEnv = { ...ctx.env, PILOT_DATA_DIR: ctx.dataDir };
  if (token) {
    launchEnv.PILOT_SECURITY_TOKEN = token;
    launchEnv.PILOT_SECURITY_MODE = 'token';
  } else {
    delete launchEnv.PILOT_SECURITY_TOKEN;
  }

  let pid;
  try {
    pid = ctx.spawnDaemon({ launchArgs, logFile, env: launchEnv });
  } catch (err) {
    ctx.stderr.write(`启动无头后台实例失败：${err?.message || err}\n`);
    return 1;
  }
  if (!pid) {
    ctx.stderr.write(`启动无头后台实例失败：未能获取子进程 PID，请检查日志 ${logFile}\n`);
    return 1;
  }

  const state = {
    pid,
    host,
    port,
    url: probeUrl,
    remote,
    tokenConfigured: Boolean(token),
    logFile,
    startedAt: new Date().toISOString(),
  };
  writeDaemonState(ctx.dataDir, state);

  const deadline = Date.now() + ctx.waitMs;
  let healthy = false;
  while (Date.now() <= deadline) {
    if (!ctx.isAlive(pid)) {
      removeDaemonState(ctx.dataDir);
      ctx.stderr.write(`Pilot 无头后台实例启动后立即退出（PID ${pid}），请查看日志：${logFile}\n`);
      return 1;
    }
    const health = await ctx.checkHealth(probeUrl, token);
    if (health.ok) {
      healthy = true;
      break;
    }
    await sleep(ctx.pollMs);
  }

  if (opts.json) {
    ctx.stdout.write(`${JSON.stringify({ started: true, healthy, ...state, ...(generatedToken ? { generatedToken } : {}) })}\n`);
  } else {
    ctx.stdout.write(`Pilot 无头后台实例已启动（PID ${pid}，状态：${healthy ? '就绪' : '启动中'}）：${probeUrl}\n日志：${logFile}\n`);
    if (remote) {
      ctx.stdout.write(`远程访问已监听 ${host}:${port}（令牌认证模式）。\n`);
      if (generatedToken) {
        ctx.stdout.write(`自动生成一次性访问令牌（未写入 daemon.json，请妥善保存）：${generatedToken}\n`);
      }
      ctx.stdout.write(`远程 CLI 连接示例：pilot status --url http://<主机IP>:${port} --token <令牌>\n`);
    }
  }
  return 0;
}

async function waitForExit(pid, isAlive, timeoutMs, pollMs) {
  const deadline = Date.now() + Math.max(0, timeoutMs);
  while (isAlive(pid)) {
    if (Date.now() >= deadline) return false;
    await sleep(Math.min(pollMs, Math.max(1, deadline - Date.now())));
  }
  return true;
}

async function handleStop(opts, ctx) {
  const state = readDaemonState(ctx.dataDir);
  if (!state || !ctx.isAlive(state.pid)) {
    removeDaemonState(ctx.dataDir);
    if (opts.json) {
      ctx.stdout.write(`${JSON.stringify({ stopped: false, reason: 'not_running' })}\n`);
    } else {
      ctx.stdout.write('Pilot 无头后台实例当前未运行。\n');
    }
    return 0;
  }

  const sendSignal = (signal) => {
    try {
      ctx.killProcess(state.pid, signal);
      return { ok: true };
    } catch (err) {
      if (err?.code === 'ESRCH') {
        return { ok: true };
      }
      return { ok: false, error: err };
    }
  };

  const graceful = sendSignal('SIGTERM');
  if (!graceful.ok && ctx.isAlive(state.pid)) {
    ctx.stderr.write(`停止后台实例失败（PID ${state.pid}）：${graceful.error?.message || graceful.error}\n`);
    return 1;
  }

  let dead = await waitForExit(state.pid, ctx.isAlive, ctx.stopWaitMs, ctx.stopPollMs);
  let forced = false;
  if (!dead) {
    forced = true;
    const force = sendSignal('SIGKILL');
    if (!force.ok && ctx.isAlive(state.pid)) {
      ctx.stderr.write(`强制停止后台实例失败（PID ${state.pid}）：${force.error?.message || force.error}\n`);
      return 1;
    }
    dead = await waitForExit(state.pid, ctx.isAlive, ctx.forceWaitMs, ctx.stopPollMs);
  }

  if (!dead && ctx.isAlive(state.pid)) {
    if (opts.json) {
      ctx.stdout.write(`${JSON.stringify({ stopped: false, pid: state.pid, reason: 'still_running' })}\n`);
    } else {
      ctx.stderr.write(`停止后台实例失败：进程（PID ${state.pid}）仍未退出，已保留 daemon.json。\n`);
    }
    return 1;
  }

  removeDaemonState(ctx.dataDir);
  if (opts.json) {
    ctx.stdout.write(`${JSON.stringify({ stopped: true, pid: state.pid, ...(forced ? { forced: true } : {}) })}\n`);
  } else {
    ctx.stdout.write(`已${forced ? '强制' : ''}停止 Pilot 无头后台实例（PID ${state.pid}）。\n`);
  }
  return 0;
}

export async function runDaemonCommand(opts, io = {}) {
  const action = String(opts.daemonAction || 'status').trim().toLowerCase();
  const stdout = io.stdout || process.stdout;
  const stderr = io.stderr || process.stderr;
  if (!['start', 'stop', 'status'].includes(action)) {
    stderr.write(`未知 daemon 子命令：${action}（支持：start | status | stop）\n`);
    return 2;
  }
  const platform = io.platform || process.platform;
  const ctx = {
    stdout,
    stderr,
    env: io.env || process.env,
    dataDir: resolveDaemonDataDir({ dataDir: opts.dataDir, env: io.env || process.env }),
    checkHealth: io.checkHealth,
    spawnDaemon: io.spawnDaemon || defaultSpawnDaemon,
    isAlive: io.isAlive || isProcessAlive,
    killProcess: io.killProcess || ((pid, sig) => terminateProcess(pid, sig, { platform })),
    waitMs: io.waitMs ?? 15000,
    pollMs: io.pollMs ?? 250,
    stopWaitMs: io.stopWaitMs ?? 5000,
    forceWaitMs: io.forceWaitMs ?? 2000,
    stopPollMs: io.stopPollMs ?? 100,
  };
  if (action === 'status') return handleStatus(opts, ctx);
  if (action === 'start') return handleStart(opts, ctx);
  return handleStop(opts, ctx);
}
