// 已遵守 Clean Code 规范版本：v1.0
import { writeClipboard } from './clipboard.js';

export const PILOT_GITHUB_URL = 'https://github.com/zzl-qz/Pilot';

export interface OpenExternalResult {
  readonly ok: boolean;
  readonly copied: boolean;
  readonly url: string;
  readonly message: string;
}

export interface OpenExternalDeps {
  readonly desktopOpen?: (url: string) => Promise<{ readonly ok: boolean; readonly error?: string }>;
  readonly browserOpen?: (url: string, target: string, features: string) => unknown;
  readonly copyText?: (text: string) => Promise<boolean>;
}

function normalizeSafeHttpUrl(rawUrl: string): string {
  const trimmed = typeof rawUrl === 'string' ? rawUrl.trim() : '';
  if (!trimmed) return '';
  try {
    const parsed = new URL(trimmed);
    if (!['http:', 'https:'].includes(parsed.protocol)) return '';
    if (parsed.username || parsed.password) return '';
    return parsed.href;
  } catch (urlError) {
    console.debug('[external-links] 忽略无效外链地址', urlError);
    return '';
  }
}

/**
 * 判断链接是否为无凭据的 HTTP/HTTPS 安全外链。
 *
 * @example
 * isSafeExternalHttpUrl(PILOT_GITHUB_URL);
 * // => true
 */
export function isSafeExternalHttpUrl(rawUrl: string): boolean {
  return normalizeSafeHttpUrl(rawUrl).length > 0;
}

async function tryDesktopOpen(
  safeUrl: string,
  desktopOpen?: OpenExternalDeps['desktopOpen']
): Promise<boolean> {
  const opener = desktopOpen ?? globalThis.window?.pilotDesktop?.openExternalUrl;
  if (typeof opener !== 'function') return false;
  try {
    const outcome = await opener(safeUrl);
    return outcome?.ok === true;
  } catch (bridgeError) {
    console.debug('[external-links] 桌面桥打开外部链接失败，回退至浏览器打开', bridgeError);
    return false;
  }
}

function tryBrowserWindowOpen(
  safeUrl: string,
  browserOpen?: OpenExternalDeps['browserOpen']
): boolean {
  const opener = browserOpen ?? (typeof window !== 'undefined' ? window.open?.bind(window) : undefined);
  if (typeof opener !== 'function') return false;
  try {
    return Boolean(opener(safeUrl, '_blank', 'noopener,noreferrer'));
  } catch (browserError) {
    console.debug('[external-links] 浏览器 window.open 调用失败', browserError);
    return false;
  }
}

async function copyFallbackResult(
  safeUrl: string,
  deps: OpenExternalDeps
): Promise<OpenExternalResult> {
  const copyFn = deps.copyText ?? writeClipboard;
  const copied = await copyFn(safeUrl);
  const message = copied
    ? `未能直接唤起浏览器，已将链接复制到剪贴板：${safeUrl}`
    : `浏览器阻止了自动打开，请手动访问：${safeUrl}`;
  return { ok: false, copied, url: safeUrl, message };
}

/**
 * 安全打开外部网页链接：优先通过桌面端拉起系统默认浏览器，失败时尝试新标签页打开，受拦截时自动复制到剪贴板。
 *
 * @example
 * const result = await openExternalUrl(PILOT_GITHUB_URL);
 */
export async function openExternalUrl(
  rawUrl: string,
  deps: OpenExternalDeps = {}
): Promise<OpenExternalResult> {
  const safeUrl = normalizeSafeHttpUrl(rawUrl);
  if (!safeUrl) {
    return { ok: false, copied: false, url: '', message: '仅支持打开 HTTP 或 HTTPS 网页链接' };
  }
  if (await tryDesktopOpen(safeUrl, deps.desktopOpen)) {
    return { ok: true, copied: false, url: safeUrl, message: '' };
  }
  if (tryBrowserWindowOpen(safeUrl, deps.browserOpen)) {
    return { ok: true, copied: false, url: safeUrl, message: '' };
  }
  return copyFallbackResult(safeUrl, deps);
}
