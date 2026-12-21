#!/usr/bin/env node
/**
 * 跨平台统一启动 shim（P7）：兼容 Windows / macOS / Linux，优先使用内置 jlink 运行时，
 * 回退到 JAVA_HOME / JDK 25+，并在存在匹配的 AppCDS 归档（.jsa）时自动启用加速启动。
 *
 * 用法：
 *   node scripts/pilot-launch.mjs [--jar <path>] [--runtime <dir>] [--cds <path>]
 *                                 [--build-cds] [--no-cds] [--headless] [--host <addr>]
 *                                 [--port <n>] [--token <secret>] [--data-dir <dir>]
 *                                 [--dry-run] [-- <extra spring args>]
 */
import { execFileSync, spawn, spawnSync } from 'node:child_process';
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import { fileURLToPath } from 'node:url';
import { nativePlatformTriple } from './build-native.mjs';
import { checkJdkMajor, isDirectRun, resolveJava } from './smoke-env.mjs';

const ROOT = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '..');

export function parseLaunchArgs(argv) {
  const opts = {
    jar: path.join(ROOT, 'pilot-server/target/pilot-server-0.0.1-SNAPSHOT.jar'),
    runtime: '',
    cds: '',
    buildCds: false,
    noCds: false,
    headless: false,
    host: '127.0.0.1',
    port: '',
    token: '',
    dataDir: process.env.PILOT_DATA_DIR || path.join(os.homedir(), '.pilot'),
    nativeDir: '',
    dryRun: false,
    extraArgs: [],
  };
  for (let i = 0; i < argv.length; i++) {
    const arg = argv[i];
    if (arg === '--') {
      opts.extraArgs.push(...argv.slice(i + 1));
      break;
    }
    if (arg === '--jar') opts.jar = path.resolve(argv[++i] || opts.jar);
    else if (arg === '--runtime') opts.runtime = path.resolve(argv[++i] || '');
    else if (arg === '--cds') opts.cds = path.resolve(argv[++i] || '');
    else if (arg === '--build-cds') opts.buildCds = true;
    else if (arg === '--no-cds') opts.noCds = true;
    else if (arg === '--headless') opts.headless = true;
    else if (arg === '--host') opts.host = argv[++i] || opts.host;
    else if (arg === '--port') opts.port = argv[++i] || '';
    else if (arg === '--token') opts.token = argv[++i] || '';
    else if (arg === '--data-dir') opts.dataDir = path.resolve(argv[++i] || opts.dataDir);
    else if (arg === '--native-dir') opts.nativeDir = path.resolve(argv[++i] || '');
    else if (arg === '--dry-run') opts.dryRun = true;
    else opts.extraArgs.push(arg);
  }
  if (!opts.cds) {
    opts.cds = opts.jar.replace(/\.jar$/i, '') + '.jsa';
  }
  return opts;
}

export function locateJavaBinary({ runtimeDir = '', javaHome = process.env.JAVA_HOME || '', platform = process.platform } = {}) {
  const exe = platform === 'win32' ? 'java.exe' : 'java';
  if (runtimeDir) {
    const bundled = path.join(runtimeDir, 'bin', exe);
    if (fs.existsSync(bundled)) return bundled;
  }
  if (javaHome) {
    return resolveJava(javaHome, platform);
  }
  if (platform === 'darwin') {
    try {
      const detected = execFileSync('/usr/libexec/java_home', ['-v', '25'], { encoding: 'utf8' }).trim();
      if (detected) return path.join(detected, 'bin', exe);
    } catch {
      return exe;
    }
  }
  return exe;
}

export function detectNativeDir({
  jarPath = '',
  explicitDir = '',
  baseEnv = process.env,
  platform = process.platform,
  arch = process.arch,
  root = ROOT,
  existsFn = fs.existsSync,
} = {}) {
  if (explicitDir) return explicitDir;
  if (baseEnv?.PILOT_NATIVE_DIR) return baseEnv.PILOT_NATIVE_DIR;
  const triple = nativePlatformTriple(platform, arch);
  const candidates = [];
  if (jarPath) {
    const jarDir = path.dirname(jarPath);
    const jarParent = path.dirname(jarDir);
    candidates.push(
      path.join(jarDir, 'native', triple),
      path.join(jarParent, 'native', triple),
      path.join(jarDir, 'native'),
      path.join(jarParent, 'native'),
    );
  }
  candidates.push(
    path.join(root, '.pilot', 'native', triple),
    path.join(root, 'pilot-native', 'target', 'release'),
    path.join(root, 'pilot-native', 'target', 'debug'),
  );
  for (const dir of candidates) {
    if (existsFn(dir)) return dir;
  }
  return '';
}

export function buildLaunchCommand(opts, { javaBin, hasCds = false, baseEnv = process.env, existsFn = fs.existsSync } = {}) {
  const jvmArgs = ['--enable-native-access=ALL-UNNAMED'];
  if (!opts.noCds && hasCds && opts.cds) {
    jvmArgs.push(`-XX:SharedArchiveFile=${opts.cds}`);
  }
  const host = opts.host || '127.0.0.1';
  const appArgs = [`--server.address=${host}`];
  if (opts.port) appArgs.push(`--server.port=${opts.port}`);
  if (opts.headless) {
    appArgs.push('--pilot.desktop.launch=false', '--pilot.desktop.provision=false');
  }
  const env = { ...baseEnv, PILOT_DATA_DIR: opts.dataDir };
  const nativeDir = detectNativeDir({
    jarPath: opts.jar,
    explicitDir: opts.nativeDir || '',
    baseEnv: env,
    existsFn,
  });
  if (nativeDir) {
    env.PILOT_NATIVE_DIR = nativeDir;
  }
  const effectiveToken = String(opts.token || env.PILOT_SECURITY_TOKEN || '').trim();
  if (effectiveToken) {
    appArgs.push('--pilot.security.mode=token');
    env.PILOT_SECURITY_TOKEN = effectiveToken;
  }
  appArgs.push(...opts.extraArgs);
  return {
    javaBin,
    args: [...jvmArgs, '-jar', opts.jar, ...appArgs],
    env,
  };
}

export function verifyJavaVersion(javaBin, { minMajor = 25, spawnSyncFn = spawnSync } = {}) {
  const result = spawnSyncFn(javaBin, ['-version'], {
    encoding: 'utf8',
    stdio: ['ignore', 'pipe', 'pipe'],
    windowsHide: true,
  });
  if (result.error) {
    throw new Error(`无法执行 Java（${javaBin}）：${result.error.message}`);
  }
  const output = [result.stderr, result.stdout].filter(Boolean).join('\n').trim();
  if (result.status !== 0) {
    const firstLine = output ? `：${output.split(/\r?\n/)[0]}` : '';
    throw new Error(`Java 版本检查失败（退出码 ${result.status ?? 'unknown'}）${firstLine}`);
  }
  return checkJdkMajor(output, minMajor, 'pilot-launch');
}

function signalExitCode(signal) {
  const num = signal && os.constants.signals?.[signal];
  return Number.isInteger(num) ? 128 + num : 1;
}

export function launchChildProcess(cmd, { spawnFn = spawn, proc = process, forceKillMs = 5000 } = {}) {
  return new Promise((resolve) => {
    const child = spawnFn(cmd.javaBin, cmd.args, {
      env: cmd.env,
      stdio: 'inherit',
      windowsHide: true,
    });
    let shuttingDown = false;
    let forceTimer = null;

    const cleanup = () => {
      if (forceTimer) {
        clearTimeout(forceTimer);
        forceTimer = null;
      }
      proc.removeListener('SIGTERM', onSigTerm);
      proc.removeListener('SIGINT', onSigInt);
    };

    const sendToChild = (signal) => {
      if (child.exitCode !== null || child.signalCode !== null) return;
      try {
        child.kill(signal);
      } catch (error) {
        if (error?.code !== 'ESRCH') {
          console.error(`[pilot-launch] 向子进程发送 ${signal} 失败：${error?.message || error}`);
        }
      }
    };

    const forwardSignal = (signal) => {
      if (shuttingDown) {
        sendToChild('SIGKILL');
        return;
      }
      shuttingDown = true;
      sendToChild(signal);
      if (forceKillMs > 0) {
        forceTimer = setTimeout(() => sendToChild('SIGKILL'), forceKillMs);
        forceTimer.unref?.();
      }
    };

    const onSigTerm = () => forwardSignal('SIGTERM');
    const onSigInt = () => forwardSignal('SIGINT');
    proc.on('SIGTERM', onSigTerm);
    proc.on('SIGINT', onSigInt);

    child.once('error', (error) => {
      cleanup();
      console.error(`[pilot-launch] 启动 Java 进程失败：${error?.message || error}`);
      resolve(1);
    });
    child.once('exit', (code, signal) => {
      cleanup();
      resolve(code ?? signalExitCode(signal));
    });
  });
}

export function buildCdsArchive(javaBin, jarPath, cdsPath, tempDataDir) {
  fs.mkdirSync(path.dirname(cdsPath), { recursive: true });
  const args = [
    '--enable-native-access=ALL-UNNAMED',
    `-XX:ArchiveClassesAtExit=${cdsPath}`,
    '-Dspring.context.exit=onRefresh',
    '-jar', jarPath,
    '--server.address=127.0.0.1',
    '--server.port=0',
    '--pilot.desktop.launch=false',
    '--pilot.runtime.provision=false',
    '--pilot.browser.enabled=false',
    '--pilot.web-search.local=false',
  ];
  execFileSync(javaBin, args, {
    env: { ...process.env, PILOT_DATA_DIR: tempDataDir },
    stdio: 'pipe',
    windowsHide: true,
    timeout: 60_000,
  });
  return fs.existsSync(cdsPath);
}

async function main() {
  const opts = parseLaunchArgs(process.argv.slice(2));
  const javaBin = locateJavaBinary({ runtimeDir: opts.runtime });
  verifyJavaVersion(javaBin, { minMajor: 25 });

  if (opts.buildCds) {
    const tmp = fs.mkdtempSync(path.join(os.tmpdir(), 'pilot-cds-train-'));
    try {
      const ok = buildCdsArchive(javaBin, opts.jar, opts.cds, tmp);
      console.log(ok ? `[pilot-launch] AppCDS 归档已生成：${opts.cds}` : '[pilot-launch] 未能生成 AppCDS 归档');
    } finally {
      fs.rmSync(tmp, { recursive: true, force: true });
    }
    if (opts.dryRun) return;
  }

  const hasCds = !opts.noCds && fs.existsSync(opts.cds);
  const cmd = buildLaunchCommand(opts, { javaBin, hasCds });
  if (opts.dryRun) {
    console.log(JSON.stringify({
      javaBin: cmd.javaBin,
      args: cmd.args,
      cdsActive: hasCds,
      tokenViaEnv: Boolean(cmd.env.PILOT_SECURITY_TOKEN),
    }, null, 2));
    return;
  }
  const exitCode = await launchChildProcess(cmd);
  process.exit(exitCode);
}

if (isDirectRun(import.meta.url)) {
  main().catch((error) => {
    console.error(`[pilot-launch] ${error?.message || error}`);
    process.exit(1);
  });
}
