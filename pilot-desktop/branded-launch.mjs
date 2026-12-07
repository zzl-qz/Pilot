import { posix, win32 } from 'node:path';

/**
 * Windows 直接运行 electron.exe 时，任务栏会沿用 Electron 图标。
 * 若同目录已有品牌壳 Pilot.exe，返回它供主进程重启；否则返回 null。
 *
 * @param {string} execPath 当前进程可执行文件
 * @param {{platform?: string, exists?: (path: string) => boolean, smoke?: boolean, env?: Record<string, string | undefined>}} [options]
 * @returns {string | null}
 */
export function brandedExecutableFor(execPath, options = {}) {
  const platform = options.platform ?? process.platform;
  const exists = options.exists ?? (() => false);
  const env = options.env ?? process.env;
  if (platform !== 'win32' || options.smoke || env.PILOT_DESKTOP_RELAUNCHED === '1') return null;
  const pathApi = platform === 'win32' ? win32 : posix;
  if (pathApi.basename(execPath).toLowerCase() !== 'electron.exe') return null;
  const candidate = pathApi.join(pathApi.dirname(execPath), 'Pilot.exe');
  return exists(candidate) ? candidate : null;
}
