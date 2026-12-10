// 已遵守 Clean Code 规范版本：v1.0
import { existsSync } from 'node:fs';
import { homedir } from 'node:os';
import path from 'node:path';

const MAX_ANCESTOR_SEARCH_DEPTH = 6;

function selectPathApi(platform) {
  return platform === 'win32' ? path.win32 : path.posix;
}

function assertOptionsObject(options) {
  if (!options || typeof options !== 'object' || Array.isArray(options)) {
    throw new TypeError(`Invalid options "${String(options)}": expected plain options object`);
  }
  return options;
}

function readEnvValue(env, key, platform) {
  if (!env || typeof env !== 'object') return '';
  if (typeof env[key] === 'string' && env[key].trim()) return env[key].trim();
  if (platform !== 'win32') return '';
  const target = key.toLowerCase();
  for (const [entryKey, entryValue] of Object.entries(env)) {
    if (entryKey.toLowerCase() === target && typeof entryValue === 'string' && entryValue.trim()) {
      return entryValue.trim();
    }
  }
  return '';
}

function logDefaultFallback(fallbackError) {
  const detail = fallbackError instanceof Error ? fallbackError.message : String(fallbackError);
  process.stderr.write(`[desktop-paths] state directory fallback: ${detail}\n`);
}

function findRepoRootFromStart(startDir, pathApi, hasFile) {
  let cursor = pathApi.resolve(startDir);
  for (let i = 0; i < MAX_ANCESTOR_SEARCH_DEPTH; i++) {
    const hasRootPom = hasFile(pathApi.join(cursor, 'pom.xml'));
    const hasServerPom = hasFile(pathApi.join(cursor, 'pilot-server', 'pom.xml'));
    if (hasRootPom && hasServerPom) return cursor;
    const parent = pathApi.dirname(cursor);
    if (parent === cursor) break;
    cursor = parent;
  }
  return '';
}

/**
 * 跨平台解析桌面内置浏览器数据目录（优先环境变量，其次仓库内 .pilot/browser，最后模块相对目录）。
 *
 * @example
 * const dir = resolveBrowserHome({ env: process.env, cwd: process.cwd(), moduleDir: here });
 */
export function resolveBrowserHome(options = {}) {
  const {
    env = process.env, cwd = process.cwd(), moduleDir = cwd, platform = process.platform, hasFile = existsSync
  } = assertOptionsObject(options);
  const pathApi = selectPathApi(platform);
  const envHome = readEnvValue(env, 'PILOT_BROWSER_HOME', platform);
  if (envHome) return pathApi.resolve(cwd, envHome);
  for (const startDir of [cwd, moduleDir]) {
    const repoRoot = findRepoRootFromStart(startDir, pathApi, hasFile);
    if (repoRoot) return pathApi.join(repoRoot, '.pilot', 'browser');
  }
  return pathApi.join(pathApi.resolve(moduleDir), '.pilot', 'browser');
}

/**
 * 跨平台解析桌面状态存储目录（Windows/macOS/Linux 优先 Electron userData，失败时显式记录诊断并回退）。
 *
 * @example
 * const dir = resolveStateDirectory({ getUserDataDir: () => app.getPath('userData'), fallbackDir: '/tmp' });
 */
export function resolveStateDirectory(options = {}) {
  const {
    env = process.env, platform = process.platform, cwd = process.cwd(),
    getUserDataDir = () => '', fallbackDir = '', onFallback = logDefaultFallback
  } = assertOptionsObject(options);
  const pathApi = selectPathApi(platform);
  const envHome = readEnvValue(env, 'PILOT_BROWSER_HOME', platform);
  if (envHome) return pathApi.resolve(cwd, envHome);
  try {
    const userDataDir = getUserDataDir();
    if (typeof userDataDir === 'string' && userDataDir.trim()) return userDataDir.trim();
  } catch (readError) {
    if (typeof onFallback === 'function') onFallback(readError);
    else logDefaultFallback(readError);
  }
  return fallbackDir;
}

/**
 * 跨平台解析桌面控制端点描述文件路径（兼容 Windows 大小写无关环境变量与相对路径归一化，对齐 pilot-server）。
 *
 * @example
 * const endpoint = resolveDefaultEndpointFile({ platform: 'win32', env: { LOCALAPPDATA: 'C:\\AppData' } });
 */
export function resolveDefaultEndpointFile(options = {}) {
  const {
    env = process.env, platform = process.platform, cwd = process.cwd(), homeDirectory = homedir()
  } = assertOptionsObject(options);
  if (typeof homeDirectory !== 'string' || !homeDirectory.trim()) {
    throw new TypeError(`Invalid homeDirectory "${String(homeDirectory)}": expected non-empty path string`);
  }
  const pathApi = selectPathApi(platform);
  const explicitEndpoint = readEnvValue(env, 'PILOT_DESKTOP_ENDPOINT', platform);
  if (explicitEndpoint) return pathApi.resolve(cwd, explicitEndpoint);
  const envHome = readEnvValue(env, 'PILOT_BROWSER_HOME', platform);
  if (envHome) return pathApi.join(pathApi.resolve(cwd, envHome), 'desktop-browser.json');
  const localAppData = readEnvValue(env, 'LOCALAPPDATA', platform);
  const baseDir = platform === 'win32' && localAppData
    ? pathApi.join(localAppData, 'Pilot')
    : pathApi.join(homeDirectory, '.pilot');
  return pathApi.join(baseDir, 'run', 'desktop-browser.json');
}
