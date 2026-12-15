#!/usr/bin/env node
/**
 * Cross-platform builder & release stager for the pilot-native Rust workspace (macOS / Linux / Windows).
 *
 * Usage:
 *   node scripts/build-native.mjs [--debug] [--test] [--out <dir>]
 */
import { spawnSync } from 'node:child_process';
import fs from 'node:fs';
import { access, chmod, cp, mkdir } from 'node:fs/promises';
import path from 'node:path';
import process from 'node:process';
import { fileURLToPath } from 'node:url';
import { isDirectRun } from './smoke-env.mjs';

const __dirname = path.dirname(fileURLToPath(import.meta.url));
const repoRoot = path.resolve(__dirname, '..');
const nativeDir = path.join(repoRoot, 'pilot-native');

/** 规范化目标平台架构三元组，与 Java 侧 PilotNativeLocator.platformTriple() 严格一致。 */
export function nativePlatformTriple(platform = process.platform, arch = process.arch) {
  let osPart = 'linux';
  if (platform === 'win32') osPart = 'win32';
  else if (platform === 'darwin') osPart = 'darwin';

  let archPart = arch;
  if (arch === 'arm64' || arch === 'aarch64') archPart = 'arm64';
  else if (arch === 'x64' || arch === 'amd64') archPart = 'x64';
  return `${osPart}-${archPart}`;
}

/** 返回目标平台对应的 FFM 动态库名与 pilot-exec 可执行文件名。 */
export function nativeArtifactNames(platform = process.platform) {
  let lib = 'libpilot_core_native.so';
  if (platform === 'win32') lib = 'pilot_core_native.dll';
  else if (platform === 'darwin') lib = 'libpilot_core_native.dylib';
  const exec = platform === 'win32' ? 'pilot-exec.exe' : 'pilot-exec';
  return { lib, exec };
}

async function fileExists(target) {
  try {
    await access(target);
    return true;
  } catch {
    return false;
  }
}

/**
 * 发现目标平台对应的 pilot-native 原生产物目录：
 * 1) 显式 --native-dir（先查 <dir>/<triple>，再查 <dir>）；
 * 2) 仓库多平台预置目录 .pilot/native/<triple>；
 * 3) 仅当目标平台与宿主机完全一致时，回退读取 pilot-native/target/release（防止跨平台打包误打入宿主机二进制）。
 */
export async function resolveNativeArtifactSource({
  platform = process.platform,
  arch = process.arch,
  nativeDir: explicitDir = '',
  root = repoRoot,
  hostPlatform = process.platform,
  hostArch = process.arch
} = {}) {
  const triple = nativePlatformTriple(platform, arch);
  const { lib, exec } = nativeArtifactNames(platform);
  const candidates = [];
  if (explicitDir) {
    const resolved = path.resolve(explicitDir);
    candidates.push(path.join(resolved, triple), resolved);
  }
  candidates.push(path.join(root, '.pilot', 'native', triple));
  const sameHost = nativePlatformTriple(hostPlatform, hostArch) === triple;
  if (sameHost) {
    candidates.push(path.join(root, 'pilot-native', 'target', 'release'));
  }

  let bestPartial = null;
  for (const dir of candidates) {
    const libPath = path.join(dir, lib);
    const execPath = path.join(dir, exec);
    const hasLib = await fileExists(libPath);
    const hasExec = await fileExists(execPath);
    if (!hasLib && !hasExec) continue;
    const files = [];
    const missing = [];
    if (hasLib) files.push({ name: lib, srcPath: libPath, executable: false });
    else missing.push(lib);
    if (hasExec) files.push({ name: exec, srcPath: execPath, executable: true });
    else missing.push(exec);
    const match = { sourceDir: dir, triple, files, missing };
    if (missing.length === 0) return match;
    if (!bestPartial) bestPartial = match;
  }
  return bestPartial || { sourceDir: null, triple, files: [], missing: [lib, exec] };
}

/**
 * 将 pilot-native 产物拷贝到发行包 appDir 上级的 native/<triple>/ 目录，
 * 与 PilotNativeLocator 自动发现路径完全对齐，用户无需额外配置环境变量。
 */
export async function stageNativeRuntime(appDir, options = {}) {
  const platform = options.platform || process.platform;
  const found = await resolveNativeArtifactSource(options);
  const targetDir = path.join(path.dirname(appDir), 'native', found.triple);
  if (found.files.length === 0) {
    return {
      bundled: false,
      triple: found.triple,
      targetDir,
      sourceDir: null,
      files: [],
      missing: found.missing
    };
  }
  await mkdir(targetDir, { recursive: true });
  const copied = [];
  for (const entry of found.files) {
    const dest = path.join(targetDir, entry.name);
    await cp(entry.srcPath, dest);
    if (entry.executable && process.platform !== 'win32' && platform !== 'win32') {
      await chmod(dest, 0o755);
    }
    copied.push(entry.name);
  }
  return {
    bundled: true,
    triple: found.triple,
    targetDir,
    sourceDir: found.sourceDir,
    files: copied,
    missing: found.missing
  };
}

function run(cmd, cmdArgs, cwd) {
  const res = spawnSync(cmd, cmdArgs, { cwd, stdio: 'inherit', shell: false });
  if (res.error) {
    console.error(`[build-native] Failed to invoke ${cmd}: ${res.error.message}`);
    process.exit(1);
  }
  if (res.status !== 0) {
    process.exit(res.status ?? 1);
  }
}

function main() {
  const args = process.argv.slice(2);
  const isDebug = args.includes('--debug');
  const runTests = args.includes('--test');
  const outIndex = args.indexOf('--out');
  if (outIndex >= 0 && (!args[outIndex + 1] || args[outIndex + 1].startsWith('--'))) {
    console.error('[build-native] --out requires a target directory path.');
    process.exit(2);
  }
  const outDir = outIndex >= 0 ? path.resolve(args[outIndex + 1]) : null;
  const triple = nativePlatformTriple();
  const { lib: libName, exec: execName } = nativeArtifactNames();

  const cargoCheck = spawnSync('cargo', ['--version'], { stdio: 'pipe' });
  if (cargoCheck.error || cargoCheck.status !== 0) {
    console.error('[build-native] Rust toolchain (cargo) not found in PATH.');
    console.error('  Install via https://rustup.rs/ (or `brew install rust` on macOS).');
    console.error('  Pilot will continue working using pure Java fallbacks when native artifacts are absent.');
    process.exit(1);
  }

  if (runTests) {
    console.log('[build-native] Running cargo test --workspace ...');
    run('cargo', ['test', '--workspace'], nativeDir);
  }

  const profile = isDebug ? 'debug' : 'release';
  const buildArgs = ['build', '--workspace'];
  if (!isDebug) {
    buildArgs.push('--release');
  }
  console.log(`[build-native] Building pilot-native (${profile}) for ${triple} ...`);
  run('cargo', buildArgs, nativeDir);

  const artifactDir = path.join(nativeDir, 'target', profile);
  const libPath = path.join(artifactDir, libName);
  const execPath = path.join(artifactDir, execName);

  if (!fs.existsSync(libPath) || !fs.existsSync(execPath)) {
    console.error(`[build-native] Expected artifacts missing in ${artifactDir}`);
    process.exit(1);
  }

  const probe = spawnSync(execPath, ['probe'], { encoding: 'utf8' });
  if (probe.error || probe.status !== 0) {
    const detail = probe.error ? probe.error.message : probe.stderr || probe.stdout;
    console.error(`[build-native] pilot-exec probe failed (exit=${probe.status}): ${detail}`);
    process.exit(1);
  }
  console.log(`[build-native] pilot-exec probe: ${(probe.stdout || '').trim()}`);

  if (outDir) {
    const staged = path.join(outDir, triple);
    fs.mkdirSync(staged, { recursive: true });
    fs.copyFileSync(libPath, path.join(staged, libName));
    fs.copyFileSync(execPath, path.join(staged, execName));
    if (process.platform !== 'win32') {
      fs.chmodSync(path.join(staged, execName), 0o755);
    }
    console.log(`[build-native] Staged native artifacts to ${staged}`);
  }
}

if (isDirectRun(import.meta.url)) {
  main();
}
