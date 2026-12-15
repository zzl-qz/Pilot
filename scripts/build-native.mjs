#!/usr/bin/env node
/**
 * Cross-platform builder for the pilot-native Rust workspace (macOS / Linux / Windows).
 *
 * Usage:
 *   node scripts/build-native.mjs [--debug] [--test] [--out <dir>]
 */
import { spawnSync } from 'node:child_process';
import fs from 'node:fs';
import path from 'node:path';
import process from 'node:process';
import { fileURLToPath } from 'node:url';

const __dirname = path.dirname(fileURLToPath(import.meta.url));
const repoRoot = path.resolve(__dirname, '..');
const nativeDir = path.join(repoRoot, 'pilot-native');

const args = process.argv.slice(2);
const isDebug = args.includes('--debug');
const runTests = args.includes('--test');
const outIndex = args.indexOf('--out');
const outDir = outIndex >= 0 && args[outIndex + 1] ? path.resolve(args[outIndex + 1]) : null;

function platformTriple() {
  const osPart = process.platform === 'win32' ? 'win32' : process.platform === 'darwin' ? 'darwin' : 'linux';
  const archPart = process.arch === 'arm64' ? 'arm64' : process.arch === 'x64' ? 'x64' : process.arch;
  return `${osPart}-${archPart}`;
}

function libFileName() {
  if (process.platform === 'win32') {
    return 'pilot_core_native.dll';
  }
  if (process.platform === 'darwin') {
    return 'libpilot_core_native.dylib';
  }
  return 'libpilot_core_native.so';
}

function execFileName() {
  return process.platform === 'win32' ? 'pilot-exec.exe' : 'pilot-exec';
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
console.log(`[build-native] Building pilot-native (${profile}) for ${platformTriple()} ...`);
run('cargo', buildArgs, nativeDir);

const artifactDir = path.join(nativeDir, 'target', profile);
const libPath = path.join(artifactDir, libFileName());
const execPath = path.join(artifactDir, execFileName());

if (!fs.existsSync(libPath) || !fs.existsSync(execPath)) {
  console.error(`[build-native] Expected artifacts missing in ${artifactDir}`);
  process.exit(1);
}

const probe = spawnSync(execPath, ['probe'], { encoding: 'utf8' });
if (probe.status !== 0) {
  console.error(`[build-native] pilot-exec probe failed (exit=${probe.status}): ${probe.stderr || probe.stdout}`);
  process.exit(1);
}
console.log(`[build-native] pilot-exec probe: ${(probe.stdout || '').trim()}`);

if (outDir) {
  const staged = path.join(outDir, platformTriple());
  fs.mkdirSync(staged, { recursive: true });
  fs.copyFileSync(libPath, path.join(staged, libFileName()));
  fs.copyFileSync(execPath, path.join(staged, execFileName()));
  if (process.platform !== 'win32') {
    fs.chmodSync(path.join(staged, execFileName()), 0o755);
  }
  console.log(`[build-native] Staged native artifacts to ${staged}`);
}
