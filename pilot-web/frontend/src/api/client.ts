import { errorInfo } from "../lib/errors.js";

export interface BrowserSettingsPayload {
  cdpEndpoint: string;
  activeMode: 'builtin' | 'cdp' | 'ego';
  available: boolean;
  reason: string;
  headless: boolean;
  persistentProfile?: boolean;
  cdpAllowHosts?: string;
  desktopAvailable?: boolean;
  lazyDeferred?: boolean;
  egoAvailable?: boolean;
  egoVersion?: string;
  egoPath?: string;
  trustedDomains?: string[];
}
export interface BrowserEgoProbePayload {
  ok: boolean;
  executable: string;
  version: string;
  error: string;
}
export interface BrowserCdpProbePayload {
  ok: boolean;
  endpoint: string;
  browser: string;
  protocolVersion: string;
  error: string;
}
export interface BrowserCdpCandidate {
  endpoint: string;
  browser: string;
  protocolVersion: string;
  tabCount: number;
  source: string;
}
export interface BrowserCdpDiscoverPayload {
  candidates: BrowserCdpCandidate[];
}
export interface BrowserCdpLaunchPayload {
  ok: boolean;
  endpoint: string;
  browser: string;
  protocolVersion: string;
  alreadyRunning: boolean;
  error: string;
}
export interface BrowserTabItem {
  id: string;
  title: string;
  url: string;
  active: boolean;
  openedBy?: string;
  agentId?: string;
  lane?: string;
  profileId?: string;
  background?: boolean;
  busy?: boolean;
}
export interface BrowserTabsPayload {
  ok: boolean;
  activeTabId?: string;
  tabs?: BrowserTabItem[];
  url?: string;
  title?: string;
  error?: string;
}
declare module '../types/api.js' {
  interface BrowserStatus {
    externalCdp?: boolean;
    cdpEndpoint?: string;
    engineMode?: 'builtin' | 'cdp' | 'ego';
    consoleErrors?: number;
    failedRequests?: number;
  }
}
/**
 * 非流式请求入口：超时与取消覆盖响应头和完整正文（包括下载）。
 * 后端卡住或网络断开时抛可读错误，界面据此提示。
 */ function resolveDefaultFetch(): typeof fetch {
  if (typeof window !== 'undefined' && typeof window.fetch === 'function')
    return window.fetch.bind(window);
  if (typeof globalThis.fetch === 'function') return globalThis.fetch.bind(globalThis);
  return (() =>
    Promise.reject(new Error('Missing fetch implementation in current runtime'))) as typeof fetch;
}
// 优先沿用浏览器/单测挂载的 window.fetch，无 window 的纯 Node 单测回退到 globalThis.fetch。
let activeFetch: typeof fetch = resolveDefaultFetch();

/** 供门面模块在加载（含测试隔离动态重载）时同步当前运行时的默认 fetch。 */
export function syncDefaultFetch(): void {
  activeFetch = resolveDefaultFetch();
}

const REQUEST_TIMEOUT_MS = 20000;
export const MODEL_SCAN_TIMEOUT_MS = 5000;

interface ApiAuthHandlers {
  onUnauthorized?: (detail: string) => void;
  onAuthorized?: () => void;
}

let apiAuthHandlers: ApiAuthHandlers = {};
let controlGuardRefreshFlight: Promise<boolean> | null = null;

/** 注册全局认证状态监听：当任意请求返回 HTTP 401 或随后恢复 2xx 时通知应用状态层。 */
export function setApiAuthHandlers(handlers: ApiAuthHandlers): void {
  apiAuthHandlers = handlers;
}

/**
 * 刷新本地工作台控制令牌 Cookie（PILOT_LOCAL_GUARD）。
 * 服务端重启后会轮换内存令牌，通过一次同源 HTML 探针即可重新种下最新 Cookie，避免写接口持续 403。
 */
export async function refreshLocalControlGuardCookie(): Promise<boolean> {
  if (controlGuardRefreshFlight) return controlGuardRefreshFlight;
  controlGuardRefreshFlight = (async () => {
    try {
      const res = await activeFetch('/', {
        method: 'GET',
        headers: { Accept: 'text/html' },
        credentials: 'same-origin',
        cache: 'no-store',
      });
      return res.ok;
    } catch {
      return false;
    } finally {
      controlGuardRefreshFlight = null;
    }
  })();
  return controlGuardRefreshFlight;
}

function isControlTokenRejection(status: number, bodyText: string): boolean {
  if (status !== 403 || !bodyText) return false;
  return bodyText.includes('X-Pilot-Control-Token') || bodyText.includes('工作台会话令牌');
}

function isReplayableMutation(init: RequestInit): boolean {
  const method = (init.method || 'GET').toUpperCase();
  if (method === 'GET' || method === 'HEAD' || method === 'OPTIONS') return false;
  return !(typeof ReadableStream !== 'undefined' && init.body instanceof ReadableStream);
}

export async function apiFetch(
  input: RequestInfo | URL,
  init: RequestInit = {},
  timeoutMs = REQUEST_TIMEOUT_MS,
) {
  return apiFetchInternal(input, init, timeoutMs, true);
}

async function apiFetchInternal(
  input: RequestInfo | URL,
  init: RequestInit,
  timeoutMs: number,
  allowControlGuardRetry: boolean,
): Promise<Response> {
  const controller = new AbortController();
  const abort = () => controller.abort();
  if (init.signal?.aborted) controller.abort();
  init.signal?.addEventListener('abort', abort, { once: true });
  const timer = setTimeout(() => controller.abort(), timeoutMs);
  try {
    controller.signal.throwIfAborted();
    const response = await activeFetch(input, { ...init, signal: controller.signal });
    if (response.status === 401) {
      try {
        apiAuthHandlers.onUnauthorized?.(response.statusText || 'Unauthorized');
      } catch (listenerError) {
        console.debug('[api] 401 handler ignored error', listenerError);
      }
    } else if (response.ok) {
      try {
        apiAuthHandlers.onAuthorized?.();
      } catch (listenerError) {
        console.debug('[api] authorized handler ignored error', listenerError);
      }
    }
    // Chromium 可能为无正文状态提供空流，Response 构造器仍要求正文为 null。
    if (!response.body || [204, 205, 304].includes(response.status)) return response;
    // fetch 收到响应头就会返回；在清理信号前读取正文，避免慢正文永久挂起。
    // Blob 可供后续 json/text/blob 调用读取；SSE 使用独立的流式连接。
    const body = await response.blob();
    controller.signal.throwIfAborted();
    if (allowControlGuardRetry && response.status === 403 && isReplayableMutation(init)) {
      const text = await body.text();
      if (isControlTokenRejection(response.status, text)) {
        const refreshed = await refreshLocalControlGuardCookie();
        if (refreshed) {
          return apiFetchInternal(input, init, timeoutMs, false);
        }
      }
    }
    const buffered = new Response(body, {
      status: response.status,
      statusText: response.statusText,
      headers: response.headers,
    });
    Object.defineProperties(buffered, {
      url: { value: response.url },
      redirected: { value: response.redirected },
      type: { value: response.type },
    });
    return buffered;
  } catch (error) {
    if (init.signal?.aborted) throw new DOMException('请求已取消', 'AbortError');
    if (errorInfo(error).name === 'AbortError') {
      throw new Error(`请求超时（${Math.round(timeoutMs / 1000)} 秒）`);
    }
    throw error;
  } finally {
    clearTimeout(timer);
    init.signal?.removeEventListener('abort', abort);
  }
}
/**
 * 后端错误体 → 语义化 ApiError（message → detail，忽略 Spring 占位文案）。
 */ export async function readApiError(
  response: Response,
  fallback = `HTTP ${response.status}`,
): Promise<ApiError> {
  let message = fallback;
  let uncertain = false;
  let payload: Record<string, unknown> | null = null;
  try {
    const body = (await response.json()) as Record<string, unknown> | null;
    if (body && typeof body === 'object' && !Array.isArray(body)) {
      payload = body;
      uncertain = body.uncertain === true;
      for (const key of ['message', 'detail'] as const) {
        const value = body[key];
        const text = typeof value === 'string' ? value.trim() : '';
        if (text && text !== 'No message available') {
          message = text;
          break;
        }
      }
    }
  } catch {
    return new ApiError(fallback, response.status, false, null);
  }
  return new ApiError(message, response.status, uncertain, payload);
}
export async function apiJson<T = unknown>(
  url: RequestInfo | URL,
  init?: RequestInit,
  timeoutMs?: number,
): Promise<T | null> {
  const response = await apiFetch(url, init, timeoutMs);
  if (!response.ok) throw await readApiError(response);
  // 204 / 空响应没有 JSON 正文：直接 return response.json() 会抛「Unexpected end of JSON input」，
  // 让删除会话、删除项目这类「成功但无返回体」的接口看起来全部失败
  if (response.status === 204 || response.headers?.get?.('content-length') === '0') {
    return null;
  }
  if (typeof response.text === 'function') {
    const text = await response.text();
    if (!text.trim()) return null;
    try {
      return JSON.parse(text) as T;
    } catch {
      throw new ApiError('服务端返回了非预期的非 JSON 响应', response.status);
    }
  }
  return response.json() as Promise<T>;
}
export class ApiError extends Error {
  readonly status: number;
  readonly uncertain: boolean;
  readonly payload: Record<string, unknown> | null;
  constructor(
    message: string,
    status: number,
    uncertain = false,
    payload: Record<string, unknown> | null = null,
  ) {
    super(message);
    this.status = status;
    this.uncertain = uncertain;
    this.payload = payload;
  }
}
export const jsonBody = (method: string, body: unknown, headers?: Record<string, string>) => ({
  method,
  headers: { 'Content-Type': 'application/json', ...headers },
  body: JSON.stringify(body),
});
/** 会话与文件工作台的根路径；会话 id 必须转义，避免路径注入。 */
export const sessionBase = (
  id: string,
) => `/api/sessions/${encodeURIComponent(id)}`;
export const workbenchBase = (session: string) => `${sessionBase(session)}/workbench/files`;
export const mcpServersBase = (id?: string | null) => {
  const trimmed = id?.trim();
  return trimmed ? `${sessionBase(trimmed)}/mcp/servers` : '/api/mcp/servers';
};
