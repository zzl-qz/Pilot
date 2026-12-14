import { classifyModelError } from './model-settings.js';

export type ErrorRecoveryAction = 'model-settings' | 'reconnect' | 'compact' | 'retry' | 'reload';

export interface HumanizedError {
  message: string;
  detail?: string;
  action?: ErrorRecoveryAction | null;
}

/** 只读取错误对象提供的字段；非 Error 的拒绝值也能使用原来的 UI 回退文案。 */
export function errorInfo(value: unknown): { name?: string; message?: string; status?: number } {
  if (!value || typeof value !== 'object') return {};
  const name = 'name' in value && typeof value.name === 'string' ? value.name : undefined;
  const message = 'message' in value && typeof value.message === 'string' ? value.message : undefined;
  const status = 'status' in value && typeof value.status === 'number' ? value.status : undefined;
  return { name, message, status };
}

const CJK_RE = /[\u4e00-\u9fff]/;
const TECHNICAL_PREFIX_RE = /^(?:(?:TypeError|SyntaxError|ReferenceError|RangeError|Error|DOMException|FetchError)\s*:|java\.[a-z0-9_.]+Exception\b|HTTP\s+\d{3}\b)/i;
const STACK_LINE_RE = /\n\s*at\s+/;
const NETWORK_ERR_RE = /\b(failed to fetch|load failed|networkerror|econnrefused|connection refused|err_connection_refused|err_network|enotfound|econnreset|socket hang up|network request failed)\b|net::err_/i;
const TIMEOUT_ERR_RE = /\b(timeout|timed out|sockettimeoutexception|econnaborted)\b/i;
const CONTEXT_ERR_RE = /context[ _-]?length|maximum context|context[ _-]?window|context[ _-]?too[ _-]?large|too many tokens|prompt is too long/i;

function isPlainChineseError(raw: string): boolean {
  if (!CJK_RE.test(raw)) return false;
  if (TECHNICAL_PREFIX_RE.test(raw) || STACK_LINE_RE.test(raw) || NETWORK_ERR_RE.test(raw)) return false;
  return true;
}

function extractHttpStatus(raw: string, status?: number): number | undefined {
  if (typeof status === 'number' && status >= 400) return status;
  const matched = raw.match(/\bHTTP\s+(\d{3})\b/i);
  if (matched) return Number(matched[1]);
  return undefined;
}

/**
 * 将原始网络/HTTP/模型/运行时异常收拢为人话提示与唯一恢复动作。
 *
 * <p>已是清晰中文业务错误的内容原样透传，只转译裸英文堆栈、浏览器断网错、裸 HTTP 状态码与模型报错。
 */
export function humanizeError(
  value: unknown,
  options: { context?: 'model' | 'api' | 'stream'; code?: string | null; fallback?: string } = {}
): HumanizedError {
  const info = errorInfo(value);
  const raw = (typeof value === 'string' ? value : info.message || (value != null && typeof value !== 'object' ? String(value) : '')).trim();
  const fallback = options.fallback || '操作暂时未能完成，请稍后重试。';
  if (!raw && !info.status) return { message: fallback, action: 'retry' };

  const code = String(options.code || '').toUpperCase();
  if (code === 'CONTEXT_TOO_LARGE' || CONTEXT_ERR_RE.test(raw)) {
    return {
      message: '当前对话上下文已超出模型窗口限制：请先压缩上下文或新开任务后再重试。',
      detail: raw || undefined,
      action: 'compact'
    };
  }

  if (code === 'MODEL_NETWORK') {
    return {
      message: '模型连接暂时中断，进度已保存；若自动重连未恢复，可直接点击继续执行。',
      detail: raw || undefined,
      action: 'retry'
    };
  }

  if (options.context === 'model' || code === 'MODEL_ERROR') {
    const model = classifyModelError(raw);
    if (model.kind !== 'unknown' && model.hint) {
      const action: ErrorRecoveryAction | null = model.action === 'model-settings'
        ? 'model-settings'
        : model.action === 'compact'
          ? 'compact'
          : (model.action === 'retry' || model.kind === 'quota' ? 'retry' : null);
      return { message: model.hint, detail: raw && raw !== model.hint ? raw : undefined, action };
    }
  }

  if (isPlainChineseError(raw)) return { message: raw };

  if (NETWORK_ERR_RE.test(raw)) {
    return {
      message: options.context === 'model'
        ? '无法连接到模型端点，请确认模型服务已启动并检查端点设置。'
        : '无法连接到 Pilot 服务，请确认服务正在运行后重试。',
      detail: raw,
      action: options.context === 'model' ? 'model-settings' : 'reconnect'
    };
  }

  if (info.name === 'AbortError' || TIMEOUT_ERR_RE.test(raw)) {
    return {
      message: '请求超时，服务响应较慢或连接已中断，请稍后重试。',
      detail: raw || undefined,
      action: 'retry'
    };
  }

  const httpStatus = extractHttpStatus(raw, info.status);
  if (httpStatus === 401 || httpStatus === 403) {
    return {
      message: `鉴权失败或无访问权限（HTTP ${httpStatus}），请检查凭据或模型 API Key 设置。`,
      detail: raw || `HTTP ${httpStatus}`,
      action: 'model-settings'
    };
  }
  if (httpStatus === 404) {
    return {
      message: '请求的接口或资源不存在（HTTP 404），请刷新后重试或检查端点配置。',
      detail: raw || 'HTTP 404',
      action: options.context === 'model' ? 'model-settings' : 'retry'
    };
  }
  if (httpStatus === 409) {
    return { message: '状态已发生变化（HTTP 409），请刷新后重试。', detail: raw || 'HTTP 409', action: 'retry' };
  }
  if (httpStatus === 413) {
    return { message: '提交的内容或附件超出大小限制（HTTP 413），请精简后重试。', detail: raw || 'HTTP 413', action: null };
  }
  if (httpStatus === 429) {
    return { message: '请求过于频繁或已触发限流（HTTP 429），请稍后重试。', detail: raw || 'HTTP 429', action: 'retry' };
  }
  if (httpStatus && httpStatus >= 500) {
    return { message: `服务端暂时不可用（HTTP ${httpStatus}），请稍后重试。`, detail: raw || `HTTP ${httpStatus}`, action: 'retry' };
  }

  if (TECHNICAL_PREFIX_RE.test(raw) || STACK_LINE_RE.test(raw) || !CJK_RE.test(raw)) {
    return {
      message: options.context === 'model'
        ? '模型调用失败，可展开技术详情核对原因，或在模型设置中检查配置后重试。'
        : fallback,
      detail: raw,
      action: options.context === 'model' ? 'model-settings' : 'retry'
    };
  }

  return { message: raw };
}

/** 提取自动重试原因中的可读错误信息，避免把上游接口的原始 JSON 报错整段贴进进度副文。 */
export function formatRetryReason(raw: string | null | undefined): string {
  const text = (raw || '').trim();
  if (!text) return '';
  const braceIdx = text.indexOf('{');
  if (braceIdx >= 0) {
    const prefix = text.slice(0, braceIdx).replace(/[：:\s]+$/, '').trim();
    try {
      const parsed = JSON.parse(text.slice(braceIdx)) as { error?: { message?: unknown }; message?: unknown; detail?: unknown };
      const msg = [parsed?.error?.message, parsed?.message, parsed?.detail]
        .find((v): v is string => typeof v === 'string' && v.trim().length > 0)?.trim();
      if (msg) return prefix ? `${prefix}：${msg}` : msg;
    } catch {
      // 非法 JSON 片段时回退原始文本
    }
  }
  return text.length > 140 ? `${text.slice(0, 140).trimEnd()}…` : text;
}
