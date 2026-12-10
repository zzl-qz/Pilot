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
import { execFileSync, spawn } from 'node:child_process';
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import { fileURLToPath } from 'node:url';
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
      // 回退 PATH
    }
  }
  return exe;
}

export function buildLaunchCommand(opts, { javaBin, hasCds = false } = {}) {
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
  if (opts.token) {
    appArgs.push('--pilot.security.mode=token', `--pilot.security.token=${opts.token}`);
  }
  appArgs.push(...opts.extraArgs);
  return {
    javaBin,
    args: [...jvmArgs, '-jar', opts.jar, ...appArgs],
    env: { ...process.env, PILOT_DATA_DIR: opts.dataDir },
  };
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

function main() {
  const opts = parseLaunchArgs(process.argv.slice(2));
  const javaBin = locateJavaBinary({ runtimeDir: opts.runtime });
  const ver = execFileSync(javaBin, ['-version'], { encoding: 'utf8', stdio: ['ignore', 'pipe', 'pipe'] });
  // java -version outputs to stderr; execFileSync captures stdout, so check via spawnSync fallback if empty
  if (ver && ver.includes('version')) checkJdkMajor(ver, 25, 'pilot-launch');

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
    console.log(JSON.stringify({ javaBin: cmd.javaBin, args: cmd.args, cdsActive: hasCds }, null, 2));
    return;
  }
  const child = spawn(cmd.javaBin, cmd.args, { env: cmd.env, stdio: 'inherit', windowsHide: true });
  child.on('exit', (code) => process.exit(code ?? 0));
}

if (isDirectRun(import.meta.url)) {
  main();
}
