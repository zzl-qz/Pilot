import type {
  ActionResponse,
  ApiResults,
  BrowserRecordingReplay,
  CostBudgetUpdateRequest,
  InputMessage,
  ModelProfileSaveRequest,
  SessionSnapshotPayload,
  SkillStateRequest,
  SubmissionResult,
  Update,
  ScheduleDraft,
  ScheduleInput,
  WebSearchSettingsUpdate,
  WebSearchTestRequest,
  WorkbenchSnapshotPayload,
} from './types/api.js';
import type { BackgroundConfig } from './lib/background.js';
import type * as S from './types/server.js';
import { errorInfo } from './lib/errors.js';
import { voiceFilename, type VoiceDictationContext } from './lib/voice-input.js';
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
declare module './types/api.js' {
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
const NATIVE_FETCH = resolveDefaultFetch();
const REQUEST_TIMEOUT_MS = 20000;
const MODEL_SCAN_TIMEOUT_MS = 5000;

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
      const res = await NATIVE_FETCH('/', {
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
    const response = await NATIVE_FETCH(input, { ...init, signal: controller.signal });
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
const jsonBody = (method: string, body: unknown, headers?: Record<string, string>) => ({
  method,
  headers: { 'Content-Type': 'application/json', ...headers },
  body: JSON.stringify(body),
});
/** 会话与文件工作台的根路径；会话 id 必须转义，避免路径注入。 */ const sessionBase = (
  id: string,
) => `/api/sessions/${encodeURIComponent(id)}`;
const workbenchBase = (session: string) => `${sessionBase(session)}/workbench/files`;
const mcpServersBase = (id?: string | null) => {
  const trimmed = id?.trim();
  return trimmed ? `${sessionBase(trimmed)}/mcp/servers` : '/api/mcp/servers';
};
export const api = {
  /* 文件工作台：所有端点都指向会话工作区里的真实文件，没有第二套可编辑源。 */ workbenchFiles: (
    session: string,
    signal?: AbortSignal,
  ) => apiJson<ApiResults['workbenchFiles']>(`${workbenchBase(session)}`, { signal }),
  attachmentPreviewText: (session: string, file: string, signal?: AbortSignal) =>
    apiJson<{ text: string }>(
      `${sessionBase(session)}/attachments/${encodeURIComponent(file)}/preview-text`,
      { signal },
    ),
  workbenchFile: (session: string, id: string, signal?: AbortSignal) =>
    apiJson<ApiResults['workbenchFile']>(`${workbenchBase(session)}/${encodeURIComponent(id)}`, {
      signal,
    }),
  workbenchText: (session: string, id: string, signal?: AbortSignal) =>
    apiJson<{ text: string }>(`${workbenchBase(session)}/${encodeURIComponent(id)}/text`, {
      signal,
    }),
  workbenchPreview: (session: string, id: string, signal?: AbortSignal) =>
    apiJson<ApiResults['workbenchPreview']>(
      `${workbenchBase(session)}/${encodeURIComponent(id)}/preview`,
      { signal },
      60000,
    ),
  /** 预览图需要走带鉴权的 fetch，转成 object URL 供 img 使用，调用方负责 revoke。 */ workbenchPreviewImage:
    async (session: string, id: string, page: number, signal?: AbortSignal) => {
      const response = await apiFetch(
        `${workbenchBase(session)}/${encodeURIComponent(id)}/preview/${page}`,
        { signal },
        60000,
      );
      if (!response.ok) throw await readApiError(response, `预览失败（${response.status}）`);
      return URL.createObjectURL(await response.blob());
    },
  workbenchDownload: async (session: string, id: string, signal?: AbortSignal) => {
    const response = await apiFetch(
      `${workbenchBase(session)}/${encodeURIComponent(id)}/download`,
      { signal },
      60000,
    );
    if (!response.ok) throw await readApiError(response, `下载失败（${response.status}）`);
    return response.blob();
  },
  workbenchOpen: (session: string, id: string) =>
    apiJson<ApiResults['workbenchOpen']>(
      `${workbenchBase(session)}/${encodeURIComponent(id)}/open`,
      { method: 'POST' },
      60000,
    ),
  workbenchPublish: (
    session: string,
    id: string,
    body: {
      title?: string;
      summary?: string;
    },
  ) =>
    apiJson<Record<string, unknown>>(
      `${workbenchBase(session)}/${encodeURIComponent(id)}/publish`,
      jsonBody('POST', body),
    ),
  workbenchVersions: (session: string, id: string, signal?: AbortSignal) =>
    apiJson<ApiResults['workbenchVersions']>(
      `${workbenchBase(session)}/${encodeURIComponent(id)}/versions`,
      { signal },
    ),
  workbenchSnapshot: (session: string, id: string, label: string) =>
    apiJson<ApiResults['workbenchVersion']>(
      `${workbenchBase(session)}/${encodeURIComponent(id)}/versions`,
      jsonBody('POST', { label }),
    ),
  workbenchRevert: (session: string, id: string, version: number) =>
    apiJson<ApiResults['workbenchVersion']>(
      `${workbenchBase(session)}/${encodeURIComponent(id)}/revert`,
      jsonBody('POST', { version }),
    ),
  workbenchAnnotations: (session: string, id: string, signal?: AbortSignal) =>
    apiJson<ApiResults['workbenchAnnotations']>(
      `${workbenchBase(session)}/${encodeURIComponent(id)}/annotations`,
      { signal },
    ),
  workbenchAnnotate: (
    session: string,
    id: string,
    body: {
      page: number;
      anchor?: string;
      text: string;
    },
  ) =>
    apiJson<ApiResults['workbenchAnnotation']>(
      `${workbenchBase(session)}/${encodeURIComponent(id)}/annotations`,
      jsonBody('POST', body),
    ),
  workbenchChangeRequest: (session: string, id: string, annotationId: string) =>
    apiJson<ApiResults['workbenchChangeRequest']>(
      `${workbenchBase(session)}/${encodeURIComponent(id)}/annotations/${encodeURIComponent(annotationId)}/request`,
      { method: 'POST' },
    ),
  workbenchPdfOperations: (session: string, id: string, operations: Record<string, unknown>) =>
    apiJson<ApiResults['workbenchFile']>(
      `${workbenchBase(session)}/${encodeURIComponent(id)}/pdf-operations`,
      jsonBody('POST', operations),
      60000,
    ),
  workProducts: (session: string, signal?: AbortSignal) =>
    apiJson<ApiResults['workProducts']>(`${sessionBase(session)}/products`, { signal }),
  productPreview: (session: string, id: string, signal?: AbortSignal) =>
    apiJson<ApiResults['productPreview']>(
      `${sessionBase(session)}/products/${encodeURIComponent(id)}/preview`,
      { signal },
    ),
  generateWalkthrough: (session: string) =>
    apiJson<ApiResults['generateWalkthrough']>(`${sessionBase(session)}/products/walkthrough`, {
      method: 'POST',
    }),
  artifactComments: (session: string, id: string, signal?: AbortSignal) =>
    apiJson<ApiResults['artifactComments']>(
      `${sessionBase(session)}/products/${encodeURIComponent(id)}/comments`,
      { signal },
    ),
  addArtifactComment: (
    session: string,
    id: string,
    body: {
      anchor?: string;
      quote?: string;
      body: string;
    },
  ) =>
    apiJson<ApiResults['artifactComment']>(
      `${sessionBase(session)}/products/${encodeURIComponent(id)}/comments`,
      jsonBody('POST', body),
    ),
  deleteArtifactComment: (session: string, id: string, commentId: string) =>
    apiJson<null>(
      `${sessionBase(session)}/products/${encodeURIComponent(id)}/comments/${encodeURIComponent(commentId)}`,
      { method: 'DELETE' },
    ),
  submitArtifactComments: (session: string, id: string) =>
    apiJson<ApiResults['submitArtifactComments']>(
      `${sessionBase(session)}/products/${encodeURIComponent(id)}/comments/submit`,
      { method: 'POST' },
    ),
  skillDrafts: (session: string, signal?: AbortSignal) =>
    apiJson<ApiResults['skillDrafts']>(`${sessionBase(session)}/skill-drafts`, { signal }),
  decideSkill: (session: string, id: string, action: string, version: number) =>
    apiJson<ApiResults['decideSkill']>(
      `${sessionBase(session)}/skill-drafts/${encodeURIComponent(id)}/${action}`,
      jsonBody('POST', { version }),
    ),
  downloadProduct: async (session: string, id: string, signal?: AbortSignal) => {
    const response = await apiFetch(
      `${sessionBase(session)}/products/${encodeURIComponent(id)}/download`,
      { signal },
    );
    if (!response.ok) throw await readApiError(response, `下载失败（${response.status}）`);
    return response.blob();
  },
  recurring: () => apiJson<ApiResults['recurring']>('/api/automation/series'),
  createRecurring: (body: { task: ScheduleInput; cron: string; misfire: string }) =>
    apiJson<ApiResults['createRecurring']>('/api/automation/series', jsonBody('POST', body)),
  controlRecurring: (
    id: string,
    body: {
      action: string;
      version: number;
    },
  ) =>
    apiJson<ApiResults['controlRecurring']>(
      `/api/automation/series/${encodeURIComponent(id)}`,
      jsonBody('POST', body),
    ),
  scheduleTimes: (body: { localTime: string; timezone: string; cron?: string }) =>
    apiJson<ApiResults['scheduleTimes']>('/api/automation/times', jsonBody('POST', body)),
  templates: () => apiJson<ApiResults['templates']>('/api/automation/templates'),
  saveTemplate: (body: {
    id?: string | null;
    version: number;
    name: string;
    task: ScheduleDraft;
  }) => apiJson<ApiResults['saveTemplate']>('/api/automation/templates', jsonBody('POST', body)),
  deleteTemplate: (id: string, version: number) =>
    apiJson<ApiResults['deleteTemplate']>(
      `/api/automation/templates/${encodeURIComponent(id)}?version=${version}`,
      { method: 'DELETE' },
    ),
  searchMessages: ({
    q = '',
    sessionId = '',
    saved = false,
    offset = 0,
    role = '',
    projectId = '',
  }: {
    q?: string;
    sessionId?: string;
    saved?: boolean;
    offset?: number;
    role?: '' | 'user' | 'assistant';
    projectId?: string;
  }) => {
    const params = new URLSearchParams({
      q,
      sessionId,
      saved: String(saved),
      offset: String(offset),
    });
    if (role) params.set('role', role);
    if (projectId) params.set('projectId', projectId);
    return apiJson<ApiResults['searchMessages']>('/api/library/search?' + params);
  },
  bookmarks: (session: string) =>
    apiJson<ApiResults['bookmarks']>(`/api/library/${encodeURIComponent(session)}/bookmarks`),
  saveBookmark: (session: string, sequence: number) =>
    apiJson<ApiResults['saveBookmark']>(
      `/api/library/${encodeURIComponent(session)}/bookmarks/${sequence}`,
      { method: 'PUT' },
    ),
  deleteBookmark: (session: string, sequence: number) =>
    apiJson<ApiResults['deleteBookmark']>(
      `/api/library/${encodeURIComponent(session)}/bookmarks/${sequence}`,
      { method: 'DELETE' },
    ),
  saveBlockBookmark: (session: string, blockId: string) =>
    apiJson<ApiResults['saveBookmark']>(
      `/api/library/${encodeURIComponent(session)}/bookmarks/blocks/${encodeURIComponent(blockId)}`,
      { method: 'PUT' },
    ),
  deleteBlockBookmark: (session: string, blockId: string) =>
    apiJson<ApiResults['deleteBookmark']>(
      `/api/library/${encodeURIComponent(session)}/bookmarks/blocks/${encodeURIComponent(blockId)}`,
      { method: 'DELETE' },
    ),
  deliverySettings: () => apiJson<ApiResults['deliverySettings']>('/api/deliveries/settings'),
  saveDeliverySettings: (
    body: Pick<S.DeliveryServiceSettings, 'version' | 'desktop' | 'webhookUrl'>,
  ) =>
    apiJson<ApiResults['saveDeliverySettings']>('/api/deliveries/settings', jsonBody('PUT', body)),
  deliveries: () => apiJson<ApiResults['deliveries']>('/api/deliveries'),
  claimDelivery: () =>
    apiJson<ApiResults['claimDelivery']>('/api/deliveries/claim', { method: 'POST' }),
  deliveryReceipt: (
    id: string,
    body: {
      lease: string;
      success: boolean;
      error?: string;
    },
  ) =>
    apiJson<ApiResults['deliveryReceipt']>(
      `/api/deliveries/${encodeURIComponent(id)}/receipt`,
      jsonBody('POST', body),
    ),
  retryDelivery: (id: string, version: number) =>
    apiJson<ApiResults['retryDelivery']>(
      `/api/deliveries/${encodeURIComponent(id)}/retry`,
      jsonBody('POST', { version }),
    ),
  voiceSettings: () => apiJson<ApiResults['voiceSettings']>('/api/voice/settings'),
  saveVoiceSettings: (body: Update<S.VoiceServiceUpdate>) =>
    apiJson<ApiResults['saveVoiceSettings']>('/api/voice/settings', jsonBody('PUT', body)),
  transcribeVoice: (blob: Blob, signal?: AbortSignal, context?: VoiceDictationContext) => {
    const body = new FormData();
    body.append('file', blob, voiceFilename(blob.type));
    if (context?.terms?.length) body.append('terms', JSON.stringify(context.terms));
    if (context?.recentContext?.trim()) body.append('recentContext', context.recentContext.trim());
    if (context?.cursorText?.trim()) body.append('cursorText', context.cursorText.trim());
    return apiJson<
      ApiResults['transcribeVoice'] & {
        rawText?: string;
        contextApplied?: string;
      }
    >('/api/voice/transcriptions', { method: 'POST', body, signal }, 75000);
  },
  correctVoiceText: (
    payload: {
      text: string;
      terms?: string[];
      cursorText?: string;
      recentContext?: string;
    },
    signal?: AbortSignal,
  ) =>
    apiJson<{
      text: string;
      rawText?: string;
      changed?: string;
    }>('/api/voice/correct', { ...jsonBody('POST', payload), signal }, 10000),
  health: () => apiFetch('/api/health'),
  workbenchBootstrap: () => apiJson<WorkbenchSnapshotPayload>('/api/workbench/snapshot'),
  openBrowserWindow: () =>
    apiJson<ApiResults['openBrowserWindow']>(
      '/api/desktop/browser-window',
      { method: 'POST' },
      70000,
    ),
  sessions: () => apiJson<ApiResults['sessions']>('/api/sessions'),
  session: (id: string) => apiJson<ApiResults['session']>(sessionBase(id)),
  sessionSnapshot: (id: string) => apiJson<SessionSnapshotPayload>(`${sessionBase(id)}/snapshot`),
  createSession: (body: {
    title?: string;
    workspace?: string;
    projectId?: string;
    replaceBlank?: boolean;
  }) => apiJson<ApiResults['createSession']>('/api/sessions', jsonBody('POST', body || {})),
  /** 从当前对话分叉一条临时侧边对话（对齐 Codex 的 /side）。 */ createSideChat: (id: string) =>
    apiJson<ApiResults['createSideChat']>(`${sessionBase(id)}/side`, { method: 'POST' }),
  renameSession: (id: string, title: string) =>
    apiJson<ApiResults['renameSession']>(sessionBase(id), jsonBody('PATCH', { title })),
  diagnosticsEnvironment: () =>
    apiJson<ApiResults['diagnosticsEnvironment']>('/api/diagnostics/environment'),
  sessionPreferences: (
    id: string,
    body: {
      pinned?: boolean;
      unread?: boolean;
    },
  ) =>
    apiJson<ApiResults['sessionPreferences']>(
      `${sessionBase(id)}/preferences`,
      jsonBody('PATCH', body),
    ),
  sessionSandboxMode: (id: string) =>
    apiJson<ApiResults['sessionSandboxMode']>(`${sessionBase(id)}/sandbox-mode`),
  saveSessionSandboxMode: (id: string, mode: string | null) =>
    apiJson<ApiResults['saveSessionSandboxMode']>(
      `${sessionBase(id)}/sandbox-mode`,
      jsonBody('PUT', { mode }),
    ),
  sessionPermissionMode: (id: string) =>
    apiJson<ApiResults['sessionPermissionMode']>(`${sessionBase(id)}/permission-mode`),
  saveSessionPermissionMode: (id: string, mode: string | null) =>
    apiJson<ApiResults['saveSessionPermissionMode']>(
      `${sessionBase(id)}/permission-mode`,
      jsonBody('PUT', { mode }),
    ),
  archiveSession: (id: string, archived: boolean = true) =>
    apiJson<ApiResults['archiveSession']>(
      `${sessionBase(id)}/archive`,
      jsonBody('PATCH', { archived }),
    ),
  switchWorkspace: (id: string, workspace: string) =>
    apiJson<ApiResults['switchWorkspace']>(
      `${sessionBase(id)}/workspace`,
      jsonBody('PATCH', { workspace }),
    ),
  submissionToken: () =>
    apiJson<{ requestId: string }>('/api/submissions/token', { cache: 'no-store' }),
  submissionResult: (requestId: string) =>
    apiJson<SubmissionResult>('/api/submissions/result', {
      headers: { 'X-Pilot-Request-Id': requestId },
      cache: 'no-store',
    }),
  acknowledgeSubmission: (requestId: string) =>
    apiJson('/api/submissions/ack', jsonBody('POST', { requestId })),
  sendMessage: (id: string, body: InputMessage, requestId: string) =>
    apiJson<S.SessionControllerMessageResponse>(
      `${sessionBase(id)}/messages`,
      jsonBody('POST', body, { 'X-Pilot-Request-Id': requestId }),
      120000,
    ),
  resend: (
    id: string,
    body: {
      sequence: number;
      content: string;
    },
    requestId: string,
  ) =>
    apiJson<ApiResults['resend']>(
      `${sessionBase(id)}/resend`,
      jsonBody('POST', body, { 'X-Pilot-Request-Id': requestId }),
    ),
  steer: (
    id: string,
    body: {
      content: string;
      runId?: string | null;
    },
    requestId: string,
  ) =>
    apiJson<ApiResults['steer']>(
      `${sessionBase(id)}/steer`,
      jsonBody('POST', body, { 'X-Pilot-Request-Id': requestId }),
    ),
  continueRun: (id: string, requestId: string) =>
    apiJson<ApiResults['continueRun']>(`${sessionBase(id)}/continue`, {
      method: 'POST',
      headers: { 'X-Pilot-Request-Id': requestId },
    }),
  pauseRun: (runId: string) =>
    apiJson<ApiResults['pauseRun']>(`/api/runs/${encodeURIComponent(runId)}/pause`, {
      method: 'POST',
    }),
  cancelRun: (runId: string) =>
    apiJson<ApiResults['cancelRun']>(`/api/runs/${encodeURIComponent(runId)}/cancel`, {
      method: 'POST',
    }),
  activeRun: (id: string) => apiJson<ApiResults['activeRun']>(`${sessionBase(id)}/runs/active`),
  approval: (
    callId: string,
    approved: boolean,
    reason?: string,
    trustScope?: 'once' | 'session_domain' | 'always_domain' | 'always_hook',
  ) => {
    const payload: {
      approved: boolean;
      reason?: string;
      trustScope?: 'once' | 'session_domain' | 'always_domain' | 'always_hook';
    } = { approved };
    if (reason && reason.trim()) payload.reason = reason.trim();
    if (trustScope) payload.trustScope = trustScope;
    return apiJson<ApiResults['approval']>(
      `/api/approvals/${encodeURIComponent(callId)}`,
      jsonBody('POST', payload),
    );
  },
  answerQuestion: (id: string, callId: string, choice: string) =>
    apiJson<ApiResults['answerQuestion']>(
      `${sessionBase(id)}/questions/${encodeURIComponent(callId)}`,
      jsonBody('POST', { choice }),
    ),
  pendingInteractions: () =>
    apiJson<ApiResults['pendingInteractions']>('/api/interactions/pending'),
  history: (
    id: string,
    {
      limit,
      before,
      after,
      around,
      compactTools,
      alignTurns,
      minTurns,
      includeRunChanges,
    }: {
      limit?: number;
      before?: number;
      after?: number;
      around?: number;
      compactTools?: boolean;
      alignTurns?: boolean;
      minTurns?: number;
      includeRunChanges?: boolean;
    } = {},
  ) => {
    const params = new URLSearchParams();
    if (limit) params.set('limit', String(limit));
    if (before != null) params.set('before', String(before));
    if (after != null) params.set('after', String(after));
    if (around != null) params.set('around', String(around));
    if (compactTools) params.set('compactTools', 'true');
    if (alignTurns) params.set('alignTurns', 'true');
    if (minTurns && minTurns > 0) params.set('minTurns', String(minTurns));
    if (includeRunChanges) params.set('includeRunChanges', 'true');
    return apiJson<ApiResults['history']>(`${sessionBase(id)}/history?${params}`);
  },
  event: (id: string, sequence: number, revision: number) =>
    apiJson<{
      event: import('./types/events.js').EventEnvelope;
      historyRevision: number;
    }>(`${sessionBase(id)}/events/${sequence}?revision=${revision}`),
  checkpoints: (id: string, sequence: number) =>
    apiJson<ApiResults['checkpoints']>(`${sessionBase(id)}/checkpoints?sequence=${sequence}`), // 回退必须带 mode（code / conversation / both），分支带上 revision 做乐观锁
  restoreCheckpoint: (
    id: string,
    body: {
      sequence: number;
      mode: string;
      revision?: number;
      operationId?: string;
      force?: boolean;
    },
  ) =>
    apiJson<ApiResults['restoreCheckpoint']>(
      `${sessionBase(id)}/checkpoints/restore`,
      jsonBody('POST', body || {}),
    ),
  undoRestoreCheckpoint: (
    id: string,
    body?: {
      token?: string;
      force?: boolean;
      operationId?: string;
    },
  ) =>
    apiJson<ApiResults['undoRestoreCheckpoint']>(
      `${sessionBase(id)}/checkpoints/undo-restore`,
      jsonBody('POST', body || {}),
    ),
  forkCheckpoint: (
    id: string,
    body: {
      sequence: number;
      revision?: number;
    },
  ) =>
    apiJson<ApiResults['forkCheckpoint']>(
      `${sessionBase(id)}/checkpoints/fork`,
      jsonBody('POST', body || {}),
    ),
  summarizeCheckpoint: (
    id: string,
    body: {
      sequence: number;
      revision?: number;
      focus?: string;
    },
  ) =>
    apiJson<ApiResults['summarizeCheckpoint']>(
      `${sessionBase(id)}/checkpoints/summarize`,
      jsonBody('POST', body || {}),
    ),
  nextStepSuggestion: (
    id: string,
    options: {
      force?: boolean;
      signal?: AbortSignal;
    } = {},
  ) =>
    apiJson<ApiResults['nextStepSuggestion']>(`${sessionBase(id)}/next-step-suggestion`, {
      ...jsonBody('POST', { force: Boolean(options.force) }),
      signal: options.signal,
    }),
  task: (id: string) => apiJson<ApiResults['task']>(`${sessionBase(id)}/task`),
  saveTask: (id: string, body: Update<S.TaskControlServiceRequirements>) =>
    apiJson<ApiResults['saveTask']>(`${sessionBase(id)}/task`, jsonBody('PUT', body)),
  queue: (id: string) => apiJson<ApiResults['queue']>(`${sessionBase(id)}/queue`),
  holdQueue: (id: string, held: boolean) =>
    apiJson<ApiResults['holdQueue']>(`${sessionBase(id)}/queue/hold`, jsonBody('POST', { held })),
  updateQueueItem: (
    id: string,
    index: number,
    body: {
      content: string;
      revision?: string | null;
      constraints?: string[];
      acceptance?: string[];
    },
  ) =>
    apiJson<ApiResults['updateQueueItem']>(
      `${sessionBase(id)}/queue/${index}`,
      jsonBody('PUT', body),
    ),
  deleteQueueItem: (id: string, index: number, revision?: string | null) =>
    apiJson<ApiResults['deleteQueueItem']>(
      `${sessionBase(id)}/queue/${index}?revision=${encodeURIComponent(revision || '')}`,
      { method: 'DELETE' },
    ),
  moveQueueItem: (id: string, from: number, to: number, revision?: string | null) =>
    apiJson<ApiResults['moveQueueItem']>(
      `${sessionBase(id)}/queue/${from}/move?to=${to}&revision=${encodeURIComponent(revision || '')}`,
      { method: 'POST' },
    ),
  steerQueueItem: (
    id: string,
    index: number,
    body: {
      runId?: string | null;
      revision?: string | null;
    },
  ) =>
    apiJson<ApiResults['steerQueueItem']>(
      `${sessionBase(id)}/queue/${index}/steer`,
      jsonBody('POST', body),
    ),
  plan: (id: string) => apiJson<ApiResults['plan']>(`${sessionBase(id)}/plan`),
  context: (id: string) => apiJson<ApiResults['context']>(`${sessionBase(id)}/context`),
  compactContext: (id: string, focus?: string) =>
    apiJson<ApiResults['compactContext']>(
      `${sessionBase(id)}/context/compact`,
      focus?.trim() ? jsonBody('POST', { focus: focus.trim() }) : { method: 'POST' },
    ),
  subagents: (id: string) => apiJson<ApiResults['subagents']>(`${sessionBase(id)}/subagents`),
  subagentDetail: (id: string, agentId: string) =>
    apiJson<ApiResults['subagentDetail']>(
      `${sessionBase(id)}/subagents/${encodeURIComponent(agentId)}`,
    ),
  subagentCancel: (id: string, agentId: string, discardWorktree = false) =>
    apiJson<ApiResults['subagentCancel']>(
      `${sessionBase(id)}/subagents/${encodeURIComponent(agentId)}/cancel?discardWorktree=${discardWorktree ? 'true' : 'false'}`,
      { method: 'POST' },
    ),
  subagentMerge: (
    id: string,
    agentId: string,
    options: {
      expectedRevision: string;
      allowConflicts?: boolean;
      deleteBranch?: boolean;
    },
  ) =>
    apiJson<ApiResults['subagentMerge']>(
      `${sessionBase(id)}/subagents/${encodeURIComponent(agentId)}/merge`,
      jsonBody('POST', options),
    ),
  subagentDiscard: (id: string, agentId: string) =>
    apiJson<ApiResults['subagentDiscard']>(
      `${sessionBase(id)}/subagents/${encodeURIComponent(agentId)}/discard`,
      { method: 'POST' },
    ),
  subagentSteer: (id: string, agentId: string, message: string) =>
    apiJson<ApiResults['subagentSteer']>(
      `${sessionBase(id)}/subagents/${encodeURIComponent(agentId)}/message`,
      jsonBody('POST', { message }),
    ),
  swarmBoard: (id: string) =>
    apiJson<ApiResults['swarmBoard']>(`${sessionBase(id)}/subagents/swarm`),
  swarmPost: (id: string, content: string, topic = 'update') =>
    apiJson<ApiResults['swarmPost']>(
      `${sessionBase(id)}/subagents/swarm/messages`,
      jsonBody('POST', { content, topic }),
    ),
  diff: (id: string) => apiJson<ApiResults['diff']>(`${sessionBase(id)}/diff`),
  /** 单文件补丁：整份 diff 被截断时按需再取一次。 */ fileDiff: (id: string, path: string) =>
    apiJson<ApiResults['fileDiff']>(
      `${sessionBase(id)}/diff/file?path=${encodeURIComponent(path)}`,
    ),
  restoreChanges: (
    id: string,
    body: {
      paths?: string[];
      all?: boolean;
    },
  ) =>
    apiJson<ApiResults['restoreChanges']>(
      `${sessionBase(id)}/diff/restore`,
      jsonBody('POST', body || {}),
    ),
  gitLog: (id: string, limit = 15, signal?: AbortSignal) =>
    apiJson<ApiResults['gitLog']>(`${sessionBase(id)}/git/log?limit=${limit}`, { signal }),
  gitBranches: (id: string) =>
    apiJson<ApiResults['gitBranches']>(`${sessionBase(id)}/git/branches`),
  gitSwitch: (id: string, branch: string) =>
    apiJson<ApiResults['gitOperation']>(
      `${sessionBase(id)}/git/switch`,
      jsonBody('POST', { branch }),
    ),
  gitStashes: (id: string) => apiJson<ApiResults['gitStashes']>(`${sessionBase(id)}/git/stash`),
  gitStashPush: (id: string, message: string) =>
    apiJson<ApiResults['gitOperation']>(
      `${sessionBase(id)}/git/stash/push`,
      jsonBody('POST', { message }),
    ),
  gitStashPop: (id: string, reference: string) =>
    apiJson<ApiResults['gitOperation']>(
      `${sessionBase(id)}/git/stash/pop`,
      jsonBody('POST', { reference }),
    ),
  discardUnstaged: (id: string, path: string) =>
    apiJson<ApiResults['gitOperation']>(
      `${sessionBase(id)}/diff/discard-unstaged`,
      jsonBody('POST', { path }),
    ),
  stageHunk: (id: string, path: string, hunkPatch: string) =>
    apiJson<ApiResults['gitOperation']>(
      `${sessionBase(id)}/diff/stage-hunk`,
      jsonBody('POST', { path, hunkPatch }),
    ),
  unstageHunk: (id: string, path: string, hunkPatch: string) =>
    apiJson<ApiResults['gitOperation']>(
      `${sessionBase(id)}/diff/unstage-hunk`,
      jsonBody('POST', { path, hunkPatch }),
    ),
  discardHunk: (id: string, path: string, hunkPatch: string) =>
    apiJson<ApiResults['gitOperation']>(
      `${sessionBase(id)}/diff/discard-hunk`,
      jsonBody('POST', { path, hunkPatch }),
    ),
  gitDraftMessage: (
    id: string,
    body: {
      paths: string[];
      all?: boolean;
    },
  ) =>
    apiJson<ApiResults['gitDraftMessage']>(
      `${sessionBase(id)}/git/commit-message`,
      jsonBody('POST', body),
    ),
  gitCommit: (
    id: string,
    body: {
      paths: string[];
      all?: boolean;
      message: string;
    },
  ) => apiJson<ApiResults['gitCommit']>(`${sessionBase(id)}/git/commit`, jsonBody('POST', body)),
  capabilities: (id: string) =>
    apiJson<ApiResults['capabilities']>(`${sessionBase(id)}/capabilities`),
  /** MCP：合并视图只读、写用户级配置、信任管理；无会话时回退全局用户级路由。 */ mcpServers: (
    id?: string | null,
  ) => apiJson<ApiResults['mcpServers']>(mcpServersBase(id)),
  mcpAddServer: (id: string | null | undefined, body: Update<S.McpConfigControllerAddRequest>) =>
    apiJson<ApiResults['mcpAddServer']>(mcpServersBase(id), jsonBody('POST', body)),
  mcpImportServers: (
    id: string | null | undefined,
    body: Update<S.McpConfigControllerImportRequest>,
  ) =>
    apiJson<ApiResults['mcpImportServers']>(`${mcpServersBase(id)}/import`, jsonBody('POST', body)),
  /** 测试连接：真正启动服务器并读工具清单；npx 首次拉包可能较慢，放宽超时。 */ mcpProbeServer: (
    id: string | null | undefined,
    name: string,
  ) =>
    apiJson<ApiResults['mcpProbeServer']>(
      `${mcpServersBase(id)}/${encodeURIComponent(name)}/probe`,
      jsonBody('POST', {}),
      120000,
    ),
  mcpDeleteServer: (id: string | null | undefined, name: string) =>
    apiJson<ApiResults['mcpDeleteServer']>(`${mcpServersBase(id)}/${encodeURIComponent(name)}`, {
      method: 'DELETE',
    }),
  mcpTrust: (id: string, body: Update<S.McpTrustControllerTrustRequest>) =>
    apiJson<ApiResults['mcpTrust']>(`${sessionBase(id)}/mcp/trust`, jsonBody('POST', body)),
  browserStatus: (id: string) =>
    apiJson<ApiResults['browserStatus']>(`${sessionBase(id)}/browser/status`),
  resumeBrowserHandoff: (
    id: string,
    body: {
      browserSessionId?: string;
      note?: string;
    } = {},
  ) =>
    apiJson<ApiResults['browserHandoffResume']>(
      `${sessionBase(id)}/browser/handoff/resume`,
      jsonBody('POST', body),
    ),
  cancelBrowserHandoff: (
    id: string,
    body: {
      browserSessionId?: string;
      reason?: string;
    } = {},
  ) =>
    apiJson<ApiResults['browserHandoffCancel']>(
      `${sessionBase(id)}/browser/handoff/cancel`,
      jsonBody('POST', body),
    ),
  selectBrowserLane: (id: string, browserSessionId: string) =>
    apiJson<ApiResults['browserLane']>(
      `${sessionBase(id)}/browser/lane`,
      jsonBody('POST', { browserSessionId }),
    ),
  stopBrowserControl: (id: string, browserSessionId?: string) =>
    apiJson<ApiResults['browserStopControl']>(
      `${sessionBase(id)}/browser/stop-control`,
      jsonBody('POST', browserSessionId ? { browserSessionId } : {}),
    ),
  browserEvidence: (id: string, runId = '', limit = 80) => {
    const params = new URLSearchParams();
    if (runId) params.set('runId', runId);
    params.set('limit', String(limit));
    return apiJson<ApiResults['browserEvidence']>(`${sessionBase(id)}/browser/evidence?${params}`);
  },
  browserEvidenceImageUrl: (id: string, evidenceId: string) =>
    `${sessionBase(id)}/browser/evidence/${encodeURIComponent(evidenceId)}/image`,
  browserEvidenceRecording: (id: string, evidenceId: string) =>
    apiJson<BrowserRecordingReplay>(
      `${sessionBase(id)}/browser/evidence/${encodeURIComponent(evidenceId)}/recording`,
    ),
  browserNavigate: (id: string, url: string, browserSessionId?: string, signal?: AbortSignal) =>
    apiJson<ActionResponse & { text?: string }>(`${sessionBase(id)}/browser/navigate`, {
      ...jsonBody('POST', browserSessionId ? { url, browserSessionId } : { url }),
      signal,
    }),
  browserBack: (id: string, browserSessionId?: string) =>
    apiJson<ActionResponse & { text?: string }>(
      `${sessionBase(id)}/browser/back`,
      jsonBody('POST', browserSessionId ? { browserSessionId } : {}),
    ),
  browserForward: (id: string, browserSessionId?: string) =>
    apiJson<ActionResponse & { text?: string }>(
      `${sessionBase(id)}/browser/forward`,
      jsonBody('POST', browserSessionId ? { browserSessionId } : {}),
    ),
  browserReload: (id: string, browserSessionId?: string) =>
    apiJson<ActionResponse & { text?: string }>(
      `${sessionBase(id)}/browser/reload`,
      jsonBody('POST', browserSessionId ? { browserSessionId } : {}),
    ),
  browserStop: (id: string, browserSessionId?: string) =>
    apiJson<ActionResponse & { text?: string }>(
      `${sessionBase(id)}/browser/stop`,
      jsonBody('POST', browserSessionId ? { browserSessionId } : {}),
    ),
  browserPointer: (
    id: string,
    body: {
      action: string;
      x: number;
      y: number;
      targetX?: number;
      targetY?: number;
      button?: 'left' | 'right' | 'middle';
      deltaX?: number;
      deltaY?: number;
      browserSessionId?: string;
    },
  ) =>
    apiJson<ActionResponse & { text?: string }>(
      `${sessionBase(id)}/browser/pointer`,
      jsonBody('POST', body),
    ),
  browserPick: (
    id: string,
    body: {
      x: number;
      y: number;
      browserSessionId?: string;
    },
  ) =>
    apiJson<ActionResponse & { text?: string }>(
      `${sessionBase(id)}/browser/pick`,
      jsonBody('POST', body),
    ),
  browserKeys: (
    id: string,
    body: {
      key?: string;
      text?: string;
      keys?: string[];
      browserSessionId?: string;
    },
  ) =>
    apiJson<ActionResponse & { text?: string }>(
      `${sessionBase(id)}/browser/keys`,
      jsonBody('POST', body),
    ),
  browserResize: (
    id: string,
    body: {
      width: number;
      height: number;
      browserSessionId?: string;
    },
  ) =>
    apiJson<ActionResponse & { text?: string }>(
      `${sessionBase(id)}/browser/resize`,
      jsonBody('POST', body),
    ),
  browserLogs: (
    id: string,
    body: {
      network?: boolean;
      level?: string;
      failedOnly?: boolean;
      includeBody?: boolean;
      filter?: string;
      clear?: boolean;
      browserSessionId?: string;
    },
  ) =>
    apiJson<
      ActionResponse & {
        text?: string;
        consoleErrors?: number;
        failedRequests?: number;
        blockedOrigins?: string[];
      }
    >(`${sessionBase(id)}/browser/logs`, jsonBody('POST', body)),
  browserTabs: (id: string, browserSessionId?: string) =>
    apiJson<BrowserTabsPayload>(
      `${sessionBase(id)}/browser/tabs${
        browserSessionId ? `?browserSessionId=${encodeURIComponent(browserSessionId)}` : ''
      }`,
    ),
  browserNewTab: (
    id: string,
    body: {
      url?: string;
      browserSessionId?: string;
    } = {},
  ) =>
    apiJson<
      BrowserTabsPayload & {
        tabId?: string;
        text?: string;
      }
    >(`${sessionBase(id)}/browser/tabs/new`, jsonBody('POST', body)),
  browserSwitchTab: (
    id: string,
    body: {
      tabId: string;
      browserSessionId?: string;
    },
  ) =>
    apiJson<BrowserTabsPayload & { text?: string }>(
      `${sessionBase(id)}/browser/tabs/switch`,
      jsonBody('POST', body),
    ),
  browserCloseTab: (
    id: string,
    body: {
      tabId: string;
      browserSessionId?: string;
    },
  ) =>
    apiJson<BrowserTabsPayload & { text?: string }>(
      `${sessionBase(id)}/browser/tabs/close`,
      jsonBody('POST', body),
    ),
  browserEmulate: (
    id: string,
    body: {
      colorScheme?: 'dark' | 'light' | 'no-preference';
      reducedMotion?: 'reduce' | 'no-preference';
      offline?: boolean;
      device?: string;
      browserSessionId?: string;
    },
  ) =>
    apiJson<ActionResponse & { text?: string }>(
      `${sessionBase(id)}/browser/emulate`,
      jsonBody('POST', body),
    ),
  runCommand: (
    id: string,
    body: {
      command: string;
      workdir?: string;
      timeoutSeconds?: number;
    },
  ) =>
    apiJson<ApiResults['stopCommand']>(`${sessionBase(id)}/commands/run`, jsonBody('POST', body)),
  commandInput: (id: string, taskId: string, text: string, endInput = false) =>
    apiJson<ApiResults['stopCommand']>(
      `${sessionBase(id)}/commands/${encodeURIComponent(taskId)}/input?text=${encodeURIComponent(text)}&endInput=${endInput ? 'true' : 'false'}`,
      { method: 'POST' },
    ),
  stopCommand: (id: string, taskId: string) =>
    apiJson<ApiResults['stopCommand']>(
      `${sessionBase(id)}/commands/${encodeURIComponent(taskId)}/stop`,
      { method: 'POST' },
    ),
  runChanges: (runId: string, summary = false) =>
    apiJson<ApiResults['runChanges']>(
      `/api/runs/${encodeURIComponent(runId)}/changes${summary ? '?summary=true' : ''}`,
    ),
  rollbackRun: (runId: string) =>
    apiJson<ApiResults['rollbackRun']>(`/api/runs/${encodeURIComponent(runId)}/rollback`, {
      method: 'POST',
    }),
  branch: (id: string, name: string) =>
    apiJson<ApiResults['branch']>(`${sessionBase(id)}/branch`, jsonBody('POST', { name })),
  files: (id: string, path?: string) =>
    apiJson<ApiResults['files']>(`${sessionBase(id)}/files?path=${encodeURIComponent(path || '')}`),
  workspaceTree: (root: string, path: string = '') =>
    apiJson<ApiResults['workspaceTree']>(
      `/api/workspaces/files?root=${encodeURIComponent(root)}&path=${encodeURIComponent(path)}`,
    ),
  workspaceFile: (root: string, path: string) =>
    apiJson<ApiResults['workspaceFile']>(
      `/api/workspaces/file?root=${encodeURIComponent(root)}&path=${encodeURIComponent(path)}`,
    ),
  filesFlat: (id: string) => apiJson<ApiResults['filesFlat']>(`${sessionBase(id)}/files/flat`),
  workspaceFiles: (path: string) =>
    apiJson<ApiResults['workspaceFiles']>(
      `/api/workspaces/files/flat?path=${encodeURIComponent(path)}`,
    ),
  file: (id: string, path: string) =>
    apiJson<ApiResults['file']>(`${sessionBase(id)}/file?path=${encodeURIComponent(path)}`),
  fileRawUrl: (
    sessionId: string | null,
    workspace: string,
    path: string,
    download = false,
    headBytes?: number,
  ) => {
    const dl = download ? '&download=true' : '';
    const head = headBytes && headBytes > 0 ? `&headBytes=${Math.trunc(headBytes)}` : '';
    return sessionId
      ? `${sessionBase(sessionId)}/file/raw?path=${encodeURIComponent(path)}${dl}${head}`
      : `/api/workspaces/file/raw?root=${encodeURIComponent(workspace)}&path=${encodeURIComponent(path)}${dl}${head}`;
  },
  openFileNative: (
    sessionId: string | null,
    workspace: string,
    path: string,
    mode: 'open' | 'reveal' | 'terminal' | 'ide' = 'open',
    line?: number | null,
  ) =>
    sessionId
      ? apiJson<{
          ok: boolean;
          message: string;
          alternative?: string;
        }>(
          `${sessionBase(sessionId)}/file/open`,
          jsonBody('POST', {
            path,
            mode,
            ...(line && line > 0 ? { line } : {}),
          }),
        )
      : apiJson<{
          ok: boolean;
          message: string;
          alternative?: string;
        }>(
          '/api/workspaces/file/open',
          jsonBody('POST', {
            root: workspace,
            path,
            mode,
            ...(line && line > 0 ? { line } : {}),
          }),
        ),
  saveFile: (
    sessionId: string | null,
    workspace: string,
    path: string,
    content: string,
    expectedHash?: string | null,
  ) =>
    sessionId
      ? apiJson<{
          path: string;
          size: number;
          sha256: string;
        }>(
          `${sessionBase(sessionId)}/file/save`,
          jsonBody('POST', { path, content, expectedHash: expectedHash || undefined }),
        )
      : apiJson<{
          path: string;
          size: number;
          sha256: string;
        }>(
          '/api/workspaces/file/save',
          jsonBody('POST', {
            root: workspace,
            path,
            content,
            expectedHash: expectedHash || undefined,
          }),
        ),
  projects: () => apiJson<ApiResults['projects']>('/api/projects'),
  createProject: (body: { name: string; folders?: string[]; agents?: string }) =>
    apiJson<ApiResults['createProject']>('/api/projects', jsonBody('POST', body)),
  renameProject: (id: string, body: { name: string }) =>
    apiJson<ApiResults['renameProject']>(
      `/api/projects/${encodeURIComponent(id)}`,
      jsonBody('PATCH', body),
    ),
  saveProjectFolders: (id: string, folders: string[]) =>
    apiJson<ApiResults['saveProjectFolders']>(
      `/api/projects/${encodeURIComponent(id)}/folders`,
      jsonBody('PUT', { folders }),
    ),
  saveProjectAgents: (id: string, text: string) =>
    apiJson<ApiResults['saveProjectAgents']>(
      `/api/projects/${encodeURIComponent(id)}/agents`,
      jsonBody('PUT', { text }),
    ),
  readProjectAgents: (id: string) =>
    apiJson<ApiResults['readProjectAgents']>(`/api/projects/${encodeURIComponent(id)}/agents`),
  deleteProject: (id: string) =>
    apiJson<ApiResults['deleteProject']>(`/api/projects/${encodeURIComponent(id)}`, {
      method: 'DELETE',
    }),
  worktrees: (body: {
    workspace: string;
    branch?: string;
    title?: string;
    projectId?: string | null;
    includeUncommitted?: boolean;
  }) => apiJson<ApiResults['worktrees']>('/api/worktrees', jsonBody('POST', body)),
  worktreeInfo: (path?: string) =>
    apiJson<ApiResults['worktreeInfo']>(`/api/worktrees?path=${encodeURIComponent(path || '')}`),
  worktreeList: (workspace?: string) =>
    apiJson<ApiResults['worktreeList']>(
      `/api/worktrees/list${workspace ? `?workspace=${encodeURIComponent(workspace)}` : ''}`,
    ),
  worktreeRemove: (path?: string, deleteBranch = false) =>
    apiJson<ApiResults['worktreeRemove']>(
      `/api/worktrees?path=${encodeURIComponent(path || '')}&deleteBranch=${deleteBranch}`,
      { method: 'DELETE' },
    ),
  worktreeHandoff: (
    sessionId: string,
    options?: {
      threeWay?: boolean;
      allowConflicts?: boolean;
      cleanup?: boolean;
      deleteBranch?: boolean;
    },
  ) => {
    const params = new URLSearchParams({ sessionId });
    if (options?.threeWay !== undefined) params.set('threeWay', String(options.threeWay));
    if (options?.allowConflicts !== undefined)
      params.set('allowConflicts', String(options.allowConflicts));
    if (options?.cleanup !== undefined) params.set('cleanup', String(options.cleanup));
    if (options?.deleteBranch !== undefined)
      params.set('deleteBranch', String(options.deleteBranch));
    return apiJson<ApiResults['worktreeHandoff']>(`/api/worktrees/handoff?${params.toString()}`, {
      method: 'POST',
    });
  },
  worktreePrune: (deleteBranch = true) =>
    apiJson<ApiResults['worktreePrune']>(`/api/worktrees/prune?deleteBranch=${deleteBranch}`, {
      method: 'POST',
    }),
  workspaceRoots: () => apiJson<ApiResults['workspaceRoots']>('/api/workspaces/roots'),
  /** 工作区看板：一次拿到该目录下所有会话在做什么；只读，改动仍走各会话自己的接受入口。 */ workspaceOverview:
    (path: string) =>
      apiJson<ApiResults['workspaceOverview']>(
        `/api/workspaces/overview?path=${encodeURIComponent(path)}`,
      ),
  workspaceBrowse: (path?: string) =>
    apiJson<ApiResults['workspaceBrowse']>(
      `/api/workspaces/browse?path=${encodeURIComponent(path || '')}`,
    ), // 会话间协调：所有动作都以 sessionId 作为发起方，越权与占用冲突由服务端拒绝并带原因
  coordinationBoard: (sessionId: string) =>
    apiJson<ApiResults['coordinationBoard']>(`${sessionBase(sessionId)}/coordination`),
  coordinationRequest: (
    sessionId: string,
    body: {
      toSessionId: string;
      reason: string;
      taskId?: string;
    },
  ) =>
    apiJson<ApiResults['coordinationRequest']>(
      `${sessionBase(sessionId)}/coordination/requests`,
      jsonBody('POST', body),
    ),
  coordinationResolveRequest: (
    sessionId: string,
    requestId: string,
    action: 'accept' | 'decline' | 'withdraw',
  ) =>
    apiJson<ApiResults['coordinationRequest']>(
      `${sessionBase(sessionId)}/coordination/requests/${encodeURIComponent(requestId)}/${action}`,
      { method: 'POST' },
    ),
  coordinationClaim: (
    sessionId: string,
    body: {
      path: string;
      kind?: 'FILE' | 'DIRECTORY';
      ttlSeconds?: number;
    },
  ) =>
    apiJson<ApiResults['coordinationClaim']>(
      `${sessionBase(sessionId)}/coordination/claims`,
      jsonBody('POST', body),
    ),
  coordinationReleaseClaim: (sessionId: string, claimId: string) =>
    apiJson<ApiResults['coordinationClaim']>(
      `${sessionBase(sessionId)}/coordination/claims/${encodeURIComponent(claimId)}`,
      { method: 'DELETE' },
    ),
  coordinationHandoff: (
    sessionId: string,
    body: {
      toSessionId: string;
      taskId: string;
      summary: string;
    },
  ) =>
    apiJson<ApiResults['coordinationHandoff']>(
      `${sessionBase(sessionId)}/coordination/handoffs`,
      jsonBody('POST', body),
    ),
  coordinationResolveHandoff: (
    sessionId: string,
    handoffId: string,
    action: 'accept' | 'decline',
  ) =>
    apiJson<ApiResults['coordinationHandoff']>(
      `${sessionBase(sessionId)}/coordination/handoffs/${encodeURIComponent(handoffId)}/${action}`,
      { method: 'POST' },
    ),
  settings: (signal?: AbortSignal) => apiJson<ApiResults['settings']>('/api/settings', { signal }), // 后端是 PUT：之前发 POST 会 405，权限与模型保存点了没反应
  appearanceSettings: (signal?: AbortSignal) =>
    apiJson<BackgroundConfig>('/api/settings/appearance', { signal }),
  saveAppearanceSettings: (
    body: Partial<
      Pick<
        BackgroundConfig,
        'mode' | 'presetId' | 'scope' | 'opacity' | 'blur' | 'recommendedAccent'
      >
    >,
  ) => apiJson<BackgroundConfig>('/api/settings/appearance', jsonBody('PUT', body)),
  uploadAppearanceBackground: (file: File, recommendedAccent?: string) => {
    const body = new FormData();
    body.append('file', file, file.name || 'background.png');
    if (recommendedAccent) body.append('recommendedAccent', recommendedAccent);
    return apiJson<BackgroundConfig>(
      '/api/settings/appearance/background',
      { method: 'POST', body },
      30000,
    );
  },
  deleteAppearanceBackground: () =>
    apiJson<BackgroundConfig>('/api/settings/appearance/background', { method: 'DELETE' }),
  savePermissionMode: (mode: string) =>
    apiJson<ApiResults['savePermissionMode']>(
      '/api/settings/permission-mode',
      jsonBody('PUT', { mode }),
    ),
  saveCompletionChecks: (enabled: boolean) =>
    apiJson<ApiResults['saveCompletionChecks']>(
      '/api/settings/completion-checks',
      jsonBody('PUT', { enabled }),
    ),
  savePlanApproval: (enabled: boolean) =>
    apiJson<ApiResults['savePlanApproval']>(
      '/api/settings/plan-approval',
      jsonBody('PUT', { enabled }),
    ),
  saveSandboxEnabled: (enabled: boolean) =>
    apiJson<ApiResults['saveSandboxEnabled']>(
      '/api/settings/sandbox',
      jsonBody('PUT', { enabled }),
    ),
  saveSandboxMode: (mode: string) =>
    apiJson<ApiResults['saveSandboxMode']>(
      '/api/settings/sandbox',
      jsonBody('PUT', { mode }),
    ),
  saveBudgetSettings: (body: CostBudgetUpdateRequest) =>
    apiJson<ApiResults['saveBudgetSettings']>(
      '/api/settings/budget',
      jsonBody('PUT', body),
    ),
  /** 工作区 .pilot/settings.json 的 allow/deny/ask 规则；每次请求都重新读盘，改完立即生效。 */ permissionRules:
    (workspace: string, signal?: AbortSignal) =>
      apiJson<ApiResults['permissionRules']>(
        `/api/permission-rules?workspace=${encodeURIComponent(workspace)}`,
        { signal },
      ),
  savePermissionRules: (body: {
    workspace: string;
    allow: string[];
    deny: string[];
    ask: string[];
  }) => apiJson<ApiResults['savePermissionRules']>('/api/permission-rules', jsonBody('PUT', body)),
  appendAllowPermissionRule: (body: { workspace: string; rule: string }) =>
    apiJson<ApiResults['savePermissionRules']>(
      '/api/permission-rules/allow',
      jsonBody('POST', body),
    ),
  saveModel: (body: Update<S.SettingsControllerModelRequest>) =>
    apiJson<ApiResults['saveModel']>('/api/settings/model', jsonBody('PUT', body)),
  clearModelKey: () =>
    apiJson<ApiResults['clearModelKey']>('/api/settings/model/api-key', { method: 'DELETE' }),
  modelProfiles: (signal?: AbortSignal) =>
    apiJson<ApiResults['modelProfiles']>('/api/settings/model/profiles', { signal }),
  createModelProfile: (body: ModelProfileSaveRequest) =>
    apiJson<ApiResults['createModelProfile']>(
      '/api/settings/model/profiles',
      jsonBody('POST', body),
    ),
  updateModelProfile: (id: string, body: ModelProfileSaveRequest) =>
    apiJson<ApiResults['updateModelProfile']>(
      `/api/settings/model/profiles/${encodeURIComponent(id)}`,
      jsonBody('PUT', body),
    ),
  deleteModelProfile: (id: string) =>
    apiJson<ApiResults['deleteModelProfile']>(
      `/api/settings/model/profiles/${encodeURIComponent(id)}`,
      { method: 'DELETE' },
    ),
  activateModelProfile: (id: string) =>
    apiJson<ApiResults['activateModelProfile']>(
      `/api/settings/model/profiles/${encodeURIComponent(id)}/activate`,
      { method: 'POST' },
    ),
  setFallbackModelProfile: (profileId: string) =>
    apiJson<ApiResults['setFallbackModelProfile']>(
      '/api/settings/model/profiles/fallback',
      jsonBody('PUT', { profileId }),
    ),
  modelRuntime: () => apiJson<ApiResults['modelRuntime']>('/api/settings/model/runtime'),
  saveModelRuntime: (body: Update<S.ModelRuntimeControllerUpdate>) =>
    apiJson<ApiResults['saveModelRuntime']>('/api/settings/model/runtime', jsonBody('PUT', body)),
  probeModels: (body: Update<S.SettingsControllerModelsRequest>) =>
    apiJson<ApiResults['probeModels']>('/api/settings/model/models', jsonBody('POST', body)),
  scanLocalModels: () =>
    apiJson<ApiResults['scanLocalModels']>(
      '/api/settings/model/scan-local',
      { method: 'POST' },
      MODEL_SCAN_TIMEOUT_MS,
    ),
  webSearchSettings: (signal?: AbortSignal) =>
    apiJson<ApiResults['webSearchSettings']>('/api/settings/web-search', { signal }),
  saveWebSearchSettings: (body: WebSearchSettingsUpdate) =>
    apiJson<ApiResults['saveWebSearchSettings']>('/api/settings/web-search', jsonBody('PUT', body)),
  clearWebSearchApiKey: (provider?: string) =>
    apiJson<ApiResults['clearWebSearchApiKey']>(
      `/api/settings/web-search/api-key${provider ? `?provider=${encodeURIComponent(provider)}` : ''}`,
      { method: 'DELETE' },
    ),
  testWebSearch: (body: WebSearchTestRequest) =>
    apiJson<ApiResults['testWebSearch']>(
      '/api/settings/web-search/test',
      jsonBody('POST', body),
      35000,
    ),
  restartLocalWebSearch: () =>
    apiJson<ApiResults['restartLocalWebSearch']>(
      '/api/settings/web-search/restart-local',
      { method: 'POST' },
      70000,
    ),
  browserSettings: (signal?: AbortSignal) =>
    apiJson<BrowserSettingsPayload>('/api/settings/browser', { signal }),
  prepareBrowserRuntime: () =>
    apiJson<BrowserSettingsPayload>('/api/settings/browser/prepare', { method: 'POST' }),
  saveBrowserSettings: (body: {
    cdpEndpoint?: string;
    persistentProfile?: boolean;
    cdpAllowHosts?: string;
    engineMode?: 'builtin' | 'cdp' | 'ego';
    trustedDomains?: string;
  }) => apiJson<BrowserSettingsPayload>('/api/settings/browser', jsonBody('PUT', body)),
  probeBrowserCdp: (body: { cdpEndpoint: string }) =>
    apiJson<BrowserCdpProbePayload>('/api/settings/browser/probe-cdp', jsonBody('POST', body)),
  probeBrowserEgo: () =>
    apiJson<BrowserEgoProbePayload>('/api/settings/browser/probe-ego', { method: 'POST' }),
  discoverBrowserCdp: () =>
    apiJson<BrowserCdpDiscoverPayload>('/api/settings/browser/discover-cdp', { method: 'POST' }),
  launchBrowserCdp: (body: { port?: number } = {}) =>
    apiJson<BrowserCdpLaunchPayload>(
      '/api/settings/browser/launch-cdp',
      jsonBody('POST', body),
      35000,
    ),
  skills: (sessionId?: string) =>
    apiJson<ApiResults['skills']>(
      `/api/skills${sessionId ? `?sessionId=${encodeURIComponent(sessionId)}` : ''}`,
    ),
  skillDetail: (name: string, sessionId?: string, signal?: AbortSignal) => {
    const params = new URLSearchParams({ name });
    if (sessionId) params.set('sessionId', sessionId);
    return apiJson<ApiResults['skillDetail']>(`/api/skills/detail?${params.toString()}`, {
      signal,
    });
  },
  skillSetState: (body: SkillStateRequest) =>
    apiJson<ApiResults['skillSetState']>('/api/skills/state', jsonBody('PUT', body)),
  skillUninstall: (name: string, source: 'project' | 'user', sessionId?: string) => {
    const params = new URLSearchParams({ name, source });
    if (sessionId) params.set('sessionId', sessionId);
    return apiJson<ApiResults['skillUninstall']>(`/api/skills?${params.toString()}`, {
      method: 'DELETE',
    });
  },
  agentProfiles: (sessionId?: string) =>
    apiJson<ApiResults['agentProfiles']>(
      `/api/agents${sessionId ? `?sessionId=${encodeURIComponent(sessionId)}` : ''}`,
    ),
  saveAgentProfile: (name: string, content: string) =>
    apiJson<S.AgentProfilesControllerProfilePayload>(
      `/api/agents/${encodeURIComponent(name)}`,
      jsonBody('PUT', { content }),
    ),
  deleteAgentProfile: (name: string) =>
    apiJson<null>(`/api/agents/${encodeURIComponent(name)}`, { method: 'DELETE' }),
  skillsPreview: (body: Update<S.SkillsControllerPreviewRequest>) =>
    apiJson<ApiResults['skillsPreview']>('/api/skills/preview', jsonBody('POST', body), 150000),
  skillsInstall: (body: Update<S.SkillsControllerInstallRequest>) =>
    apiJson<ApiResults['skillsInstall']>('/api/skills/install', jsonBody('POST', body)),
  memoryOverview: (workspace?: string) =>
    apiJson<ApiResults['memoryOverview']>(
      `/api/memory${workspace ? `?workspace=${encodeURIComponent(workspace)}` : ''}`,
    ),
  memoryDraftCount: (workspace?: string) =>
    apiJson<ApiResults['memoryDraftCount']>(
      `/api/memory/drafts/count${workspace ? `?workspace=${encodeURIComponent(workspace)}` : ''}`,
    ),
  memoryApproveDraft: (
    id: string,
    body: {
      workspace?: string;
      scope: 'project' | 'user';
      type?: string;
      title?: string;
      note?: string;
      why?: string;
    },
  ) =>
    apiJson<ApiResults['memoryApproveDraft']>(
      `/api/memory/drafts/${encodeURIComponent(id)}/approve`,
      jsonBody('POST', body),
    ),
  memoryDiscardDraft: (id: string, workspace?: string) =>
    apiJson<ApiResults['memoryDiscardDraft']>(
      `/api/memory/drafts/${encodeURIComponent(id)}${
        workspace ? `?workspace=${encodeURIComponent(workspace)}` : ''
      }`,
      { method: 'DELETE' },
    ),
  memoryCreateEntry: (body: {
    workspace?: string;
    scope: 'project' | 'user';
    type: string;
    title?: string;
    note: string;
    why?: string;
  }) => apiJson<ApiResults['memoryCreateEntry']>('/api/memory/entries', jsonBody('POST', body)),
  memoryUpdateEntry: (
    slug: string,
    body: {
      workspace?: string;
      scope: 'project' | 'user';
      type: string;
      title?: string;
      note: string;
      why?: string;
    },
  ) =>
    apiJson<ApiResults['memoryUpdateEntry']>(
      `/api/memory/entries/${encodeURIComponent(slug)}`,
      jsonBody('PUT', body),
    ),
  memoryDeleteEntry: (slug: string, scope: 'project' | 'user', workspace?: string) =>
    apiJson<ApiResults['memoryDeleteEntry']>(
      `/api/memory/entries/${encodeURIComponent(slug)}?scope=${encodeURIComponent(scope)}${
        workspace ? `&workspace=${encodeURIComponent(workspace)}` : ''
      }`,
      { method: 'DELETE' },
    ),
  usage: (days: number) => apiJson<ApiResults['usage']>(`/api/usage?days=${days}`),
  diagnostics: (id: string) => apiJson<ApiResults['diagnostics']>(`${sessionBase(id)}/diagnostics`),
  exportDiagnostics: async (sessionId?: string | null, signal?: AbortSignal) => {
    const url = `/api/diagnostics/export${
      sessionId ? `?sessionId=${encodeURIComponent(sessionId)}` : ''
    }`;
    const response = await apiFetch(url, { signal }, 60000);
    if (!response.ok) {
      throw await readApiError(response, `导出诊断包失败（HTTP ${response.status}）`);
    }
    const disposition = response.headers?.get?.('content-disposition') || '';
    const match = disposition.match(/filename\*?=(?:UTF-8'')?["']?([^"';]+)["']?/i);
    let rawName = '';
    if (match?.[1]) {
      try {
        rawName = decodeURIComponent(match[1].trim());
      } catch {
        rawName = match[1].trim();
      }
    }
    const filename =
      rawName.replace(/[\\/]/g, '_') ||
      `pilot-diagnostics-${new Date().toISOString().replace(/[:.]/g, '-')}.json`;
    return { blob: await response.blob(), filename };
  },
  validation: (id: string) => apiJson<ApiResults['validation']>(`${sessionBase(id)}/validation`),
  recovery: () => apiJson<ApiResults['recovery']>('/api/recovery'),
  maintenanceStatus: () => apiJson<ApiResults['maintenanceStatus']>('/api/maintenance/status'),
  pluginCompat: (sessionId?: string) =>
    apiJson<ApiResults['pluginCompat']>(
      `/api/maintenance/plugin-compat${
        sessionId ? `?session=${encodeURIComponent(sessionId)}` : ''
      }`,
    ),
  backupNow: () =>
    apiJson<ApiResults['backupNow']>('/api/maintenance/backup', { method: 'POST' }, 120000),
  verifyBackup: () =>
    apiJson<ApiResults['verifyBackup']>(
      '/api/maintenance/backup/verify',
      { method: 'POST' },
      120000,
    ),
  purgeNow: () =>
    apiJson<ApiResults['purgeNow']>('/api/maintenance/purge', { method: 'POST' }, 120000),
  results: () => apiJson<ApiResults['results']>('/api/results'),
  result: (id: string) => apiJson<ApiResults['result']>(`/api/results/${encodeURIComponent(id)}`),
  resultReceipt: (
    id: string,
    body: {
      action: string;
      revision?: string;
    },
  ) =>
    apiJson<ApiResults['resultReceipt']>(
      `/api/results/${encodeURIComponent(id)}/receipt`,
      jsonBody('POST', body),
    ),
  sessionResearch: (id: string) =>
    apiJson<ApiResults['sessionResearch']>(`/api/results/research/${encodeURIComponent(id)}`),
  scheduleHandoffPreview: (id: string) =>
    apiJson<ApiResults['scheduleHandoffPreview']>(
      `/api/schedules/${encodeURIComponent(id)}/handoff`,
    ),
  scheduleHandoff: (id: string, body: { revision: string }) =>
    apiJson<ApiResults['scheduleHandoff']>(
      `/api/schedules/${encodeURIComponent(id)}/handoff`,
      jsonBody('POST', body),
    ),
  schedules: () => apiJson<ApiResults['schedules']>('/api/schedules'),
  createSchedule: (body: ScheduleInput) =>
    apiJson<ApiResults['createSchedule']>('/api/schedules', jsonBody('POST', body)),
  controlSchedule: (
    id: string,
    body: {
      action: string;
      runAt?: string;
    },
  ) =>
    apiJson<ApiResults['controlSchedule']>(
      `/api/schedules/${encodeURIComponent(id)}/control`,
      jsonBody('POST', body),
    ),
  metrics: () => apiJson<ApiResults['metrics']>('/api/metrics'),
  regenerate: (id: string, requestId: string) =>
    apiJson<ApiResults['regenerate']>(`${sessionBase(id)}/regenerate`, {
      method: 'POST',
      headers: { 'X-Pilot-Request-Id': requestId },
    }),
  deleteSession: (id: string) =>
    apiJson<ApiResults['deleteSession']>(sessionBase(id), { method: 'DELETE' }),
  browserFocus: (id: string) => apiFetch(`${sessionBase(id)}/browser/focus`, { method: 'POST' }),
  browserToggle: (id: string, paused: boolean) =>
    apiFetch(`${sessionBase(id)}/browser/${paused ? 'resume' : 'pause'}`, { method: 'POST' }),
  instructions: (id: string) =>
    apiJson<ApiResults['instructions']>(`${sessionBase(id)}/instructions`),
  saveInstructions: (id: string, content: string) =>
    apiJson<ApiResults['instructions']>(
      `${sessionBase(id)}/instructions`,
      jsonBody('PUT', { content }),
    ),
  workspaceInstructions: (workspace: string) =>
    apiJson<ApiResults['instructions']>(
      `/api/workspaces/instructions?workspace=${encodeURIComponent(workspace)}`,
    ),
  saveWorkspaceInstructions: (workspace: string, content: string) =>
    apiJson<ApiResults['instructions']>(
      `/api/workspaces/instructions?workspace=${encodeURIComponent(workspace)}`,
      jsonBody('PUT', { content }),
    ),
};
export type ApiClient = typeof api;
