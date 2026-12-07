import type { SettingsControllerSettingsResponse } from '../types/server.js';
/**
 * 模型设置的前端纯逻辑：请求体拼装、保存结果文案、错误归类。
 *
 * <p>与 DOM 解耦，便于 node:test 覆盖「留空保持 / 明确清除 / 401 提示」等交互语义。
 */

/**
 * 拼装 PUT /api/settings/model 的请求体。
 *
 * <p>勾选「清除已保存密钥」时必须把 apiKey 置空：否则后端会先看到显式 key
 * 再看到 clear 标记，语义容易含糊。clearApiKey 单独为 true 才是唯一信号。
 */
export function buildModelUpdate({ model, endpoint, apiKey, clearKey, contextTokens, maxOutputTokens, childModel }: { model?: string; endpoint?: string; apiKey?: string; clearKey?: boolean; contextTokens?: string | number | null; maxOutputTokens?: string | number | null; childModel?: string } = {}) {
  const clearApiKey = Boolean(clearKey);
  const body: { model: string; endpoint: string; apiKey: string; clearApiKey: boolean; contextTokens?: number; maxOutputTokens?: number; childModel?: string } = {
    model: String(model ?? '').trim(),
    endpoint: String(endpoint ?? '').trim(),
    apiKey: clearApiKey ? '' : String(apiKey ?? '').trim(),
    clearApiKey
  };
  if (childModel !== undefined) body.childModel = String(childModel).trim();
  if (contextTokens !== undefined) body.contextTokens = blankWindow(contextTokens);
  if (maxOutputTokens !== undefined) body.maxOutputTokens = blankWindow(maxOutputTokens);
  return body;
}

function blankWindow(value: string | number | null) {
  if (value == null || String(value).trim() === '') return 0;
  const parsed = Number(value);
  return Number.isFinite(parsed) ? parsed : 0;
}

/** 保存成功后的提示文案；clearKey 优先于「密钥已更新」。 */
export function describeModelSaved(data: Pick<SettingsControllerSettingsResponse, 'model'> | null | undefined, { clearKey = false, keyChanged = false }: { clearKey?: boolean; keyChanged?: boolean } = {}) {
  const model = (data && data.model) || '未设置';
  if (clearKey) {
    return `已清除保存的 API Key：模型「${model}」保留，填好新密钥前模型调用会失败。`;
  }
  if (keyChanged) {
    return `已保存：模型「${model}」，API Key 已更新，下一次请求即生效。`;
  }
  return `已保存：模型「${model}」，下一次请求即生效。`;
}

/**
 * 拼装 POST /api/settings/model/models 的请求体。
 *
 * <p>两个字段留空都表示「用已保存的值」，由服务端回退；密钥只在本次探测中使用，
 * 不落盘。
 */
export function buildModelProbe({ endpoint, apiKey }: { endpoint?: string; apiKey?: string } = {}) {
  return {
    endpoint: String(endpoint ?? '').trim(),
    apiKey: String(apiKey ?? '').trim()
  };
}

/** 模型 ID 区分大小写；忽略空值与重复值，保证数量和可选行一致。 */
export function normalizeModelNames(models: unknown): string[] {
  return [...new Set((Array.isArray(models) ? models : [])
    .filter(model => typeof model === 'string').map(model => model.trim()).filter(Boolean))];
}

/** 「获取可用模型」成功后的状态行文案：有结果引导点击选择，无结果提示手填。 */
export function describeModelsFetched(data: { models?: unknown } | null | undefined, { endpoint = '' }: { endpoint?: string } = {}) {
  const models = normalizeModelNames(data?.models);
  const from = endpoint ? `，来自 ${endpoint}` : '';
  if (!models.length) {
    return `端点已连通，但没有返回任何模型${from}：请手动填写模型名。`;
  }
  return `已获取 ${models.length} 个可用模型${from}，点击列表中的模型即可选择。`;
}

/** 判断端点是否指向本机或局域网私有服务（如本机/内网/Docker 的 Ollama、LM Studio、vLLM），允许免密钥使用。 */
export function isLocalEndpoint(endpoint: string | null | undefined): boolean {
  const raw = String(endpoint ?? '').trim();
  if (!raw) return false;
  try {
    const host = new URL(raw).hostname.toLowerCase();
    return host === 'localhost' || host.endsWith('.localhost') || host.endsWith('.local')
      || host === 'host.docker.internal' || host === '127.0.0.1'
      || host === '::1' || host === '[::1]' || host === '0.0.0.0'
      || /^127\.\d+\.\d+\.\d+$/.test(host)
      || /^10\.\d+\.\d+\.\d+$/.test(host)
      || /^192\.168\.\d+\.\d+$/.test(host)
      || /^172\.(1[6-9]|2\d|3[01])\.\d+\.\d+$/.test(host);
  } catch {
    return false;
  }
}

/** 判定当前模型配置是否完整可用；本地环回端点（如 Ollama/LM Studio）允许免密钥。 */
export function isModelConfigured(
  settings: Pick<SettingsControllerSettingsResponse, 'model' | 'modelEndpoint' | 'modelApiKeySet'> | null | undefined
): boolean {
  if (!settings) return false;
  const model = String(settings.model ?? '').trim();
  if (!model) return false;
  const endpoint = settings.modelEndpoint === undefined ? undefined : String(settings.modelEndpoint ?? '').trim();
  if (endpoint !== undefined && !endpoint) return false;
  return Boolean(settings.modelApiKeySet || (endpoint && isLocalEndpoint(endpoint)));
}

/**
 * 把「模型调用失败」的原始报错翻译成可行动的提示。
 *
 * @returns {{kind: string, hint: string, action: string|null}}
 */
export function classifyModelError(message: unknown) {
  const text = String(message ?? '');
  if (/\b(401|403)\b/.test(text) || /unauthori[sz]ed|invalid[^;]*key|api[ _-]?key/i.test(text)) {
    return {
      kind: 'auth',
      hint: 'API Key 未配置或已失效：打开下方「模型」填入密钥后重试。',
      action: 'model-settings'
    };
  }
  if (/\b404\b/.test(text)) {
    return {
      kind: 'endpoint',
      hint: '模型接口返回 404：多半是端点路径或模型名不对，检查「端点」与「模型」。',
      action: 'model-settings'
    };
  }
  if (/\b429\b/.test(text) || /rate[ _-]?limit|too many requests|quota/i.test(text)) {
    return {
      kind: 'quota',
      hint: '模型接口限流或额度不足（HTTP 429）：稍后重试，或更换密钥/模型。',
      action: null
    };
  }
  if (/timeout|timed out|sockettimeout|超时/i.test(text)) {
    return {
      kind: 'timeout',
      hint: '模型请求超时：请检查连接，或在模型设置中调整当前端点与模型的等待时限，再继续执行。',
      action: 'model-settings'
    };
  }
  if (/context[ _-]?length|maximum context|context[ _-]?window|context[ _-]?too[ _-]?large|too many tokens|prompt is too long|上下文超限|超出上下文/i.test(text)) {
    return {
      kind: 'context',
      hint: '当前对话上下文已超出模型窗口限制：请先压缩上下文或新开任务后再重试。',
      action: 'compact'
    };
  }
  if (/econnrefused|connection refused|failed to fetch|load failed|networkerror|enotfound|econnreset|socket hang up|无法连接/i.test(text)) {
    return {
      kind: 'network',
      hint: '无法连接到模型端点：请确认模型服务已启动且网络畅通，或在模型设置中检查端点地址。',
      action: 'model-settings'
    };
  }
  if (/\b(500|502|503|504)\b/.test(text) || /bad gateway|service unavailable|internal server error|overloaded/i.test(text)) {
    return {
      kind: 'server',
      hint: '模型服务暂时不可用（HTTP 5xx）：请稍后重试，或切换备用模型。',
      action: 'retry'
    };
  }
  return { kind: 'unknown', hint: '', action: null };
}

/** 留空继承服务端默认值；0 仅用于让无数据等待跟随总时限。 */
export function requestTimeoutOptions(value: { timeoutSeconds?: number | string | null; idleTimeoutSeconds?: number | string | null }) {
  const parse = (raw: number | string | null | undefined, minimum: number, label: string) => {
    if (raw == null || String(raw).trim() === '') return null;
    const seconds = Number(raw);
    if (!Number.isInteger(seconds) || seconds < minimum || seconds > 86400) throw new Error(`${label}必须为 ${minimum} 至 86400 的整数秒，留空使用服务端默认值。`);
    return seconds;
  };
  return { timeoutSeconds: parse(value.timeoutSeconds, 1, '单次请求总时限'), idleTimeoutSeconds: parse(value.idleTimeoutSeconds, 0, '无数据等待时限') };
}
