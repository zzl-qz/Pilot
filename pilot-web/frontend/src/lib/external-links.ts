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
  readonly browserOpen?: (url: string, target: string, features: string) => Window | null;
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
  const opener = desktopOpen;
  if (typeof opener !== 'function') return false;
  try {
    const outcome = await opener(safeUrl);
    return outcome?.ok === true;
  } catch (bridgeError) {
    console.debug('[external-links] 桌面桥打开外部链接失败', bridgeError);
    return false;
  }
}

function tryBrowserWindowOpen(
  safeUrl: string,
  browserOpen?: OpenExternalDeps['browserOpen']
): boolean {
  const opener = browserOpen ?? (typeof window !== 'undefined' ? window.open?.bind(window) : undefined);
  if (typeof opener !== 'function') return false;
  let popup: Window | null = null;
  try {
    // noopener 会让成功打开也返回 null；先打开同源空页并断开 opener，再跳转以保留拦截检测。
    popup = opener('about:blank', '_blank', '');
    if (!popup) return false;
    popup.opener = null;
    const referrer = popup.document.createElement('meta');
    referrer.name = 'referrer';
    referrer.content = 'no-referrer';
    popup.document.head.append(referrer);
    popup.location.replace(safeUrl);
    return true;
  } catch (browserError) {
    popup?.close();
    console.debug('[external-links] 浏览器 window.open 调用失败', browserError);
    return false;
  }
}

async function copyFallbackResult(
  safeUrl: string,
  deps: OpenExternalDeps
): Promise<OpenExternalResult> {
  const copyFn = deps.copyText ?? writeClipboard;
  let copied = false;
  try {
    copied = await copyFn(safeUrl);
  } catch (copyError) {
    console.debug('[external-links] 复制外链失败', copyError);
  }
  const message = copied
    ? `未能直接唤起浏览器，已将链接复制到剪贴板：${safeUrl}`
    : `浏览器阻止了自动打开，请手动访问：${safeUrl}`;
  return { ok: false, copied, url: safeUrl, message };
}

/**
 * 安全打开外部网页链接：桌面端使用系统浏览器，Web 端同步打开新标签；失败时复制链接并返回提示。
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
  const desktopOpen = deps.desktopOpen ?? globalThis.window?.pilotDesktop?.openExternalUrl;
  // Web 端不能先 await：Safari/WebView 可能因此丢失用户激活，导致弹窗被拦截。
  // 桌面桥异步失败后同样不再尝试弹窗，避免重复打开或误报成功。
  const opened = typeof desktopOpen === 'function'
    ? await tryDesktopOpen(safeUrl, desktopOpen)
    : tryBrowserWindowOpen(safeUrl, deps.browserOpen);
  if (opened) {
    return { ok: true, copied: false, url: safeUrl, message: '' };
  }
  return copyFallbackResult(safeUrl, deps);
}
