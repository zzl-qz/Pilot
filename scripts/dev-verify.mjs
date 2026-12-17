#!/usr/bin/env node
// 跨平台本地开发统一验证入口（Windows / macOS / Linux），自动探测 JDK 25，避免记忆零散脚本。
// 用法：node scripts/dev-verify.mjs [--quick | --docs | --frontend | --desktop | --backend | --all] [--dry-run]
import { existsSync, readdirSync } from 'node:fs';
import { spawnSync } from 'node:child_process';
import { dirname, join, resolve } from 'node:path';
import { fileURLToPath } from 'node:url';

const MODES = new Set(['quick', 'docs', 'frontend', 'desktop', 'backend', 'all']);
const MIN_JAVA_MAJOR = 25;

export function parseArgs(argv) {
  let mode = 'quick';
  let dryRun = false;
  let help = false;
  for (const arg of argv) {
    if (arg === '--help' || arg === '-h') help = true;
    else if (arg === '--dry-run') dryRun = true;
    else if (arg.startsWith('--') && MODES.has(arg.slice(2))) mode = arg.slice(2);
    else throw new Error(`未知参数：${arg}（可选：--quick / --docs / --frontend / --desktop / --backend / --all / --dry-run）`);
  }
  return { mode, dryRun, help };
}

export function parseJavaMajor(output) {
  const prop = /java\.specification\.version\s*=\s*(\d+)/.exec(String(output || ''));
  if (prop) return Number(prop[1]);
  const banner = /version\s+"(\d+)(?:\.|\b)/.exec(String(output || ''));
  return banner ? Number(banner[1]) : 0;
}

export function candidateJavaHomes({ env = process.env, platform = process.platform, repoRoot, probeCommand }) {
  const candidates = [];
  const push = (dir) => {
    if (dir && !candidates.includes(dir)) candidates.push(dir);
  };
  if (env.JAVA_HOME) push(env.JAVA_HOME);
  if (platform === 'darwin' && probeCommand) {
    const out = probeCommand('/usr/libexec/java_home', ['-v', String(MIN_JAVA_MAJOR)]);
    if (out) push(out.trim());
  }
  const cacheDir = env.PILOT_BOOTSTRAP_DIR || join(env.PILOT_DATA_DIR || join(repoRoot, '.pilot'), 'bootstrap');
  if (existsSync(cacheDir)) {
    for (const entry of readdirSync(cacheDir)) {
      if (!entry.toLowerCase().includes('jdk')) continue;
      const base = join(cacheDir, entry);
      if (platform === 'darwin') push(join(base, 'Contents', 'Home'));
      push(base);
    }
  }
  return candidates;
}

export function detectJava25Home({ env = process.env, platform = process.platform, repoRoot, probeJava, probeCommand }) {
  const exe = platform === 'win32' ? 'java.exe' : 'java';
  const javac = platform === 'win32' ? 'javac.exe' : 'javac';
  for (const home of candidateJavaHomes({ env, platform, repoRoot, probeCommand })) {
    const javaBin = join(home, 'bin', exe);
    const javacBin = join(home, 'bin', javac);
    if (!existsSync(javaBin) || !existsSync(javacBin)) continue;
    const major = probeJava(javaBin);
    if (major >= MIN_JAVA_MAJOR) return home;
  }
  return null;
}

export function buildPlan(mode, { platform = process.platform, repoRoot, nodeExec = process.execPath }) {
  const isWin = platform === 'win32';
  const npmCmd = isWin ? 'npm.cmd' : 'npm';
  const mvnCmd = isWin ? join(repoRoot, 'mvnw.cmd') : 'sh';
  const mvnPrefix = isWin ? [] : [join(repoRoot, 'mvnw')];
  const frontendDir = join(repoRoot, 'pilot-web', 'frontend');
  const tauriDir = join(repoRoot, 'pilot-desktop-tauri', 'src-tauri');

  const docs = [
    { name: '文档链接巡检', cmd: nodeExec, args: ['scripts/check-doc-links.mjs'], cwd: repoRoot, needsJava: false },
    { name: '质量规则同步检查', cmd: nodeExec, args: ['scripts/quality-sync.mjs'], cwd: repoRoot, needsJava: false }
  ];
  const frontend = [
    { name: '前端类型检查与构建', cmd: npmCmd, args: ['run', 'check'], cwd: frontendDir, needsJava: false },
    { name: '前端纯逻辑单元测试', cmd: npmCmd, args: ['run', 'test:unit'], cwd: frontendDir, needsJava: false }
  ];
  const desktop = [
    { name: 'Tauri 桌面端单元测试', cmd: 'cargo', args: ['test'], cwd: tauriDir, needsJava: false }
  ];
  const backendFast = [
    {
      name: '后端编译与 Spotless 校验',
      cmd: mvnCmd,
      args: [...mvnPrefix, '-B', '-ntp', '-pl', 'pilot-kit,pilot-core,pilot-server', 'test-compile', 'spotless:check'],
      cwd: repoRoot,
      needsJava: true
    }
  ];
  const backendFull = [
    {
      name: '后端完整 Maven verify',
      cmd: mvnCmd,
      args: [...mvnPrefix, '-B', '-ntp', 'verify'],
      cwd: repoRoot,
      needsJava: true
    }
  ];

  switch (mode) {
    case 'docs': return docs;
    case 'frontend': return frontend;
    case 'desktop': return desktop;
    case 'backend': return backendFull;
    case 'all': return [...docs, ...frontend, ...desktop, ...backendFull];
    case 'quick':
    default: return [...docs, ...frontend, ...desktop, ...backendFast];
  }
}

function defaultProbeCommand(cmd, args) {
  const res = spawnSync(cmd, args, { encoding: 'utf8', stdio: ['ignore', 'pipe', 'ignore'] });
  return res.status === 0 ? res.stdout : '';
}

function defaultProbeJava(javaBin) {
  const res = spawnSync(javaBin, ['-XshowSettings:properties', '-version'], {
    encoding: 'utf8',
    stdio: ['ignore', 'pipe', 'pipe']
  });
  return res.status === 0 ? parseJavaMajor(`${res.stdout}\n${res.stderr}`) : 0;
}

function printUsage() {
  console.log([
    '用法：node scripts/dev-verify.mjs [--quick | --docs | --frontend | --desktop | --backend | --all] [--dry-run]',
    '  --quick    默认：文档链接 + 质量同步 + 前端 check/test:unit + 桌面单测 + 后端 test-compile/spotless',
    '  --docs     文档相对链接与质量规则同步检查',
    '  --frontend 前端 TypeScript 校验、构建与纯单元测试',
    '  --desktop  Tauri 桌面端单元测试',
    '  --backend  后端完整 Maven verify（自动定位 JDK 25）',
    '  --all      执行全部检查（docs + frontend + desktop + backend verify）',
    '  --dry-run  仅打印执行计划，不运行命令'
  ].join('\n'));
}

function runMain() {
  const repoRoot = resolve(dirname(fileURLToPath(import.meta.url)), '..');
  const { mode, dryRun, help } = parseArgs(process.argv.slice(2));
  if (help) {
    printUsage();
    return;
  }
  const steps = buildPlan(mode, { repoRoot });
  const env = { ...process.env };
  if (steps.some((step) => step.needsJava)) {
    const javaHome = detectJava25Home({
      env,
      repoRoot,
      probeJava: defaultProbeJava,
      probeCommand: defaultProbeCommand
    });
    if (!javaHome) {
      console.error('未检测到 JDK 25+：请安装 JDK 25，或先运行 bash start.sh / .\\start.cmd 自动准备私有运行时。');
      process.exit(1);
    }
    env.JAVA_HOME = javaHome;
    const sep = process.platform === 'win32' ? ';' : ':';
    env.PATH = `${join(javaHome, 'bin')}${sep}${env.PATH || ''}`;
    console.log(`[dev-verify] 使用 JAVA_HOME=${javaHome}`);
  }
  for (const step of steps) {
    console.log(`\n==> ${step.name}`);
    console.log(`    ${step.cmd} ${step.args.join(' ')}`);
    if (dryRun) continue;
    const res = spawnSync(step.cmd, step.args, { cwd: step.cwd, env, stdio: 'inherit' });
    if (res.error) {
      console.error(`[dev-verify] 启动失败：${res.error.message}`);
      process.exit(1);
    }
    if (res.status !== 0) {
      console.error(`[dev-verify] 步骤失败（exit ${res.status}）：${step.name}`);
      process.exit(res.status ?? 1);
    }
  }
  console.log(`\n[dev-verify] 全部通过（模式：${mode}，共 ${steps.length} 步）`);
}

const isDirect = process.argv[1] && resolve(process.argv[1]) === fileURLToPath(import.meta.url);
if (isDirect) runMain();
