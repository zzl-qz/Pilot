#!/usr/bin/env node
/**
 * 跨平台轻量 Tauri v2 桌面壳构建脚本（macOS WKWebView / Windows WebView2 / Linux WebKitGTK）。
 *
 * 用法：
 *   node pilot-desktop-tauri/scripts/build-tauri-desktop.mjs [--debug|--release] [--target <rust-triple>] [--out <dir>]
 */
import { spawn } from 'node:child_process';
import { realpathSync } from 'node:fs';
import { access, chmod, copyFile, mkdir } from 'node:fs/promises';
import path from 'node:path';
import { fileURLToPath } from 'node:url';

const SCRIPT_DIR = path.dirname(fileURLToPath(import.meta.url));
const TAURI_ROOT = path.resolve(SCRIPT_DIR, '..');
const SRC_TAURI = path.join(TAURI_ROOT, 'src-tauri');

export function parseBuildArgs(argv) {
  const options = {
    release: true,
    target: '',
    outDir: ''
  };
  for (let i = 0; i < argv.length; i++) {
    const arg = argv[i];
    if (arg === '--debug') options.release = false;
    else if (arg === '--release') options.release = true;
    else if (arg === '--target') options.target = argv[++i] || '';
    else if (arg === '--out') options.outDir = argv[++i] || '';
    else throw new Error(`未知参数：${arg}`);
  }
  return options;
}

export function tauriBinaryName(platform = process.platform) {
  return platform === 'win32' ? 'pilot-desktop-tauri.exe' : 'pilot-desktop-tauri';
}

export function resolveCargoBinaryPath({ release = true, target = '', platform = process.platform } = {}) {
  const profile = release ? 'release' : 'debug';
  const parts = [SRC_TAURI, 'target'];
  if (target) parts.push(target);
  parts.push(profile, tauriBinaryName(platform));
  return path.join(...parts);
}

function runCargo(args) {
  return new Promise((resolve, reject) => {
    const child = spawn('cargo', args, {
      cwd: SRC_TAURI,
      stdio: 'inherit',
      windowsHide: true
    });
    child.once('error', reject);
    child.once('exit', (code) => {
      if (code === 0) resolve();
      else reject(new Error(`cargo ${args.join(' ')} 退出码 ${code}`));
    });
  });
}

async function main() {
  const options = parseBuildArgs(process.argv.slice(2));
  const cargoArgs = ['build', '--manifest-path', path.join(SRC_TAURI, 'Cargo.toml')];
  if (options.release) cargoArgs.push('--release');
  if (options.target) cargoArgs.push('--target', options.target);

  await runCargo(cargoArgs);

  const targetPlatform = options.target.includes('windows')
    ? 'win32'
    : options.target.includes('apple-darwin')
      ? 'darwin'
      : options.target.includes('linux')
        ? 'linux'
        : process.platform;
  const builtBinary = resolveCargoBinaryPath({
    release: options.release,
    target: options.target,
    platform: targetPlatform
  });
  await access(builtBinary);
  console.log(`[pilot-desktop-tauri] 构建完成：${builtBinary}`);

  if (options.outDir) {
    const outDir = path.resolve(options.outDir);
    await mkdir(outDir, { recursive: true });
    const destination = path.join(outDir, path.basename(builtBinary));
    await copyFile(builtBinary, destination);
    if (targetPlatform !== 'win32') await chmod(destination, 0o755);
    console.log(`[pilot-desktop-tauri] 已复制产物至：${destination}`);
  }
}

function canonicalPath(filePath) {
  try {
    return realpathSync(filePath);
  } catch {
    return path.resolve(filePath);
  }
}

const isDirect = Boolean(process.argv[1])
  && canonicalPath(path.resolve(process.argv[1])) === canonicalPath(fileURLToPath(import.meta.url));
if (isDirect) {
  main().catch((error) => {
    console.error(`[pilot-desktop-tauri] 构建失败：${error.message}`);
    process.exitCode = 1;
  });
}
