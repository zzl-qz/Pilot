// 已遵守 Clean Code 规范版本：v1.0
import { execFileSync } from 'node:child_process';
import { existsSync, readdirSync, realpathSync, statSync } from 'node:fs';
import path from 'node:path';
import { fileURLToPath } from 'node:url';

const SKIPPED_DIRS = new Set(['node_modules', 'dist', 'release', 'out']);

function validateRootDirectory(rootDir) {
  if (typeof rootDir !== 'string' || !rootDir.trim()) {
    throw new TypeError(`Invalid rootDir "${String(rootDir)}": expected non-empty directory path`);
  }
  const resolved = path.resolve(rootDir);
  if (!existsSync(resolved) || !statSync(resolved).isDirectory()) {
    throw new Error(`Invalid rootDir "${rootDir}": expected an existing directory`);
  }
  return resolved;
}

function collectModuleFiles(directory, results) {
  for (const entry of readdirSync(directory, { withFileTypes: true })) {
    if (entry.name.startsWith('.') || SKIPPED_DIRS.has(entry.name)) continue;
    const fullPath = path.join(directory, entry.name);
    if (entry.isDirectory()) collectModuleFiles(fullPath, results);
    else if (entry.name.endsWith('.mjs')) results.push(fullPath);
  }
}

function isDirectCliInvocation(moduleFile) {
  if (!process.argv[1]) return false;
  try {
    return realpathSync(process.argv[1]) === realpathSync(moduleFile);
  } catch (pathError) {
    process.stderr.write(`[desktop-syntax] realpath comparison fallback: ${pathError.message}\n`);
    return path.resolve(process.argv[1]) === path.resolve(moduleFile);
  }
}

/**
 * 跨平台校验桌面端全部 .mjs 模块的 JavaScript 语法正确性（自动跳过隐藏与构建目录）。
 *
 * @example
 * const checkedCount = checkDesktopSyntax('/repo/pilot-desktop');
 */
export function checkDesktopSyntax(rootDir) {
  const resolvedRoot = validateRootDirectory(rootDir);
  const files = [];
  collectModuleFiles(resolvedRoot, files);
  files.sort();
  for (const filePath of files) {
    execFileSync(process.execPath, ['--check', '--', filePath], { stdio: 'inherit' });
  }
  return files.length;
}

const currentFile = fileURLToPath(import.meta.url);
if (isDirectCliInvocation(currentFile)) {
  const desktopRoot = path.resolve(path.dirname(currentFile), '..');
  const count = checkDesktopSyntax(desktopRoot);
  process.stdout.write(`[desktop-syntax] PASS (${count} .mjs files checked).\n`);
}
