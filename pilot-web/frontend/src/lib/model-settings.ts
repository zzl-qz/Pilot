import type { ModelRuntimeSettingsView, SettingsControllerSettingsResponse } from '../types/server.js';
/**
 * 模型设置的前端纯逻辑：请求体拼装、保存结果文案、错误归类。
 *
 * <p>与 DOM 解耦，便于 node:test 覆盖「留空保持 / 明确清除 / 401 提示」等交互语义。
 */

/** 主流云端模型厂商的一键填入模板：给出标准端点与推荐窗口，避免新用户手搓 URL 或查文档。 */
export interface CloudModelTemplate {
  readonly id: string;
  readonly label: string;
  readonly endpoint: string;
  readonly model: string;
  readonly contextTokens: number | null;
  readonly maxOutputTokens: number | null;
  readonly hint: string;
}

export const CLOUD_MODEL_TEMPLATES: readonly CloudModelTemplate[] = [
  {
    id: 'openai',
    label: 'OpenAI',
    endpoint: 'https://api.openai.com/v1/responses',
    model: 'gpt-5.2',
    contextTokens: 256000,
    maxOutputTokens: 32000,
    hint: '原生 OpenAI Responses 协议，填入 API Key 即可保存或探测可用模型。'
  },
  {
    id: 'anthropic',
    label: 'Anthropic',
    endpoint: 'https://api.anthropic.com/v1/messages',
    model: 'claude-sonnet-4-5',
    contextTokens: 200000,
    maxOutputTokens: 16000,
    hint: '原生 Anthropic Messages 协议，自动启用 Prompt Caching。'
  },
  {
    id: 'gemini',
    label: 'Gemini',
    endpoint: 'https://generativelanguage.googleapis.com/v1beta',
    model: 'gemini-2.5-pro',
    contextTokens: 1000000,
    maxOutputTokens: 32000,
    hint: '原生 Google Gemini GenerateContent 协议，完整支持思考签名回放。'
  },
  {
    id: 'deepseek',
    label: 'DeepSeek',
    endpoint: 'https://api.deepseek.com/v1/chat/completions',
    model: 'deepseek-chat',
    contextTokens: 128000,
    maxOutputTokens: 8192,
    hint: 'DeepSeek 官方接口，支持前缀缓存与思考模型自动兼容。'
  },
  {
    id: 'glm',
    label: '智谱 GLM',
    endpoint: 'https://open.bigmodel.cn/api/paas/v4/chat/completions',
    model: 'glm-5.4',
    contextTokens: null,
    maxOutputTokens: null,
    hint: '使用智谱开放平台的标准 API Key。'
  },
  {
    id: 'zai',
    label: 'Z.ai',
    endpoint: 'https://api.z.ai/api/paas/v4/chat/completions',
    model: 'glm-5.4',
    contextTokens: null,
    maxOutputTokens: null,
    hint: '使用 Z.ai 国际站的标准 API Key。'
  },
  {
    id: 'openrouter',
    label: 'OpenRouter',
    endpoint: 'https://openrouter.ai/api/v1/chat/completions',
    model: 'anthropic/claude-sonnet-4.5',
    contextTokens: 200000,
    maxOutputTokens: 16000,
    hint: '多厂商聚合网关，填入 API Key 后可点「探测可用模型」挑选模型。'
  }
] as const;

const LEGACY_PROVIDERS: Record<string, string> = {
  auto: '自动识别', generic: '通用兼容端点', openai: 'OpenAI', deepseek: 'DeepSeek',
  anthropic: 'Anthropic', 'anthropic-compatible': 'Anthropic 兼容网关', gemini: 'Google Gemini'
};

const MODEL_PROTOCOLS: Record<string, string> = {
  'chat-completions': 'Chat Completions', 'openai-responses': 'OpenAI Responses',
  'anthropic-messages': 'Anthropic Messages', 'gemini-generate-content': 'Gemini GenerateContent'
};

export const EFFORT_LABELS: Record<string, string> = {
  off: '关闭', minimal: '最低', low: '低', medium: '中', high: '高', xhigh: '极高', max: '最高'
};
const EFFECTIVE_EFFORTS: Record<string, string> = { ...EFFORT_LABELS, auto: '自动', enabled: '开启' };

/** 由当前端点报告能力。相同的模型名经过不同网关时，协议与可请求档位可能不同。 */
export function modelRuntimeControls(view: ModelRuntimeSettingsView) {
  const legacy = !view.providerOptions && !view.effectiveProtocol;
  const providers = view.providerOptions ?? (legacy ? LEGACY_PROVIDERS : { ...LEGACY_PROVIDERS, glm: '智谱 GLM / Z.ai' });
  const protocols = Object.entries(MODEL_PROTOCOLS).filter(([id]) => !legacy || id !== 'chat-completions');
  const provider = view.effective?.provider;
  const protocol = view.effectiveProtocol;
  const applied = view.effectiveReasoningEffort;
  const supported = view.supportedReasoningEfforts;
  // 这些供应商的两档请求用 high 表示开启，Mistral 的同名档位则确实表示高强度。
  const toggle = ['glm', 'qwen', 'kimi', 'groq', 'minimax'].includes(provider)
    && supported?.length === 2 && supported.includes('off') && supported.includes('high');
  const efforts = [{ value: '', label: '自动' }];
  for (const [value, label] of Object.entries(EFFORT_LABELS)) {
    if (legacy && value === 'minimal') continue;
    if (supported == null || supported.includes(value)) {
      efforts.push({ value, label: toggle && value === 'high' ? '开启' : label });
    }
  }
  const effective = toggle && applied === 'high' ? 'enabled' : applied;
  const summary = [
    provider && (providers[provider] || provider),
    protocol && (MODEL_PROTOCOLS[protocol] || protocol),
    effective && `推理${EFFECTIVE_EFFORTS[effective] || effective}`
  ].filter(Boolean).join(' · ');
  const notes = [];
  if (supported == null) notes.push('可用档位尚未确认，实际以端点响应为准。');
  else if (provider === 'openai' && protocol === 'chat-completions' && supported.length === 1 && supported[0] === 'off') {
    notes.push('当前模型在 Chat 中使用工具时只能关闭思考。如需调整力度，请切换到 OpenAI Responses。');
  } else if (!supported.length) notes.push('当前模型或协议不支持指定推理力度。');
  else if (!supported.includes('off')) notes.push('此模型在当前协议下无法关闭思考。');
  if (view.rejectedParameters?.length) notes.push(`已跳过端点拒绝的参数 ${view.rejectedParameters.join('、')}。`);
  return { legacy, providers, protocols, efforts, summary, hint: notes.join('') };
}

interface ModelCapacityHint {
  readonly contextTokens: number;
  readonly maxOutputTokens: number;
  readonly family: string;
}

/** 按常见模型家族给出上下文与输出窗口建议；未知模型返回 null，不替用户暗箱猜测。 */
export function recommendModelCapacity(modelName: string | null | undefined): ModelCapacityHint | null {
  const raw = String(modelName ?? '').trim().toLowerCase();
  if (!raw || raw.includes('codex')) return null;
  if (/claude-(?:opus|sonnet|haiku|3|4)/.test(raw)) {
    return { contextTokens: 200000, maxOutputTokens: 16000, family: 'Claude' };
  }
  if (/gemini-(?:1\.5|2|3|4)/.test(raw)) {
    return { contextTokens: 1000000, maxOutputTokens: 32000, family: 'Gemini' };
  }
  if (/\bgpt-4\.1\b|gpt-4\.1-/.test(raw)) {
    return { contextTokens: 1000000, maxOutputTokens: 32768, family: 'GPT-4.1' };
  }
  if (/gpt-5|\bo3\b|\bo4-mini\b/.test(raw)) {
    return { contextTokens: 256000, maxOutputTokens: 32000, family: 'OpenAI 推理/编程' };
  }
  if (/gpt-4o/.test(raw)) {
    return { contextTokens: 128000, maxOutputTokens: 16384, family: 'GPT-4o' };
  }
  if (/^deepseek-(?:chat|reasoner)$/.test(raw)) {
    return { contextTokens: 128000, maxOutputTokens: 8192, family: 'DeepSeek' };
  }
  return null;
}

/** 按主模型家族推荐更轻快的浏览器子代理模型（不强行覆盖，仅供一键填入参考）。 */
export function recommendLightBrowserModel(mainModel: string | null | undefined): string | null {
  const raw = String(mainModel ?? '').trim().toLowerCase();
  if (!raw) return null;
  if (/claude-(?:opus|sonnet)/.test(raw)) return 'claude-haiku-4-5';
  if (/gemini-2\.5-pro|gemini-3(?:\.\d+)?-pro/.test(raw)) return 'gemini-2.5-flash';
  if (/gpt-5(?:\.\d+)?(?:-pro)?$/.test(raw)) return 'gpt-5-mini';
  if (/\bgpt-4\.1\b(?!-mini|-nano)/.test(raw)) return 'gpt-4.1-mini';
  if (/\bgpt-4o\b(?!-mini)/.test(raw)) return 'gpt-4o-mini';
  if (/deepseek-reasoner|deepseek-r1/.test(raw)) return 'deepseek-chat';
  return null;
}

/**
 * 拼装 PUT /api/settings/model 的请求体。
 *
 * <p>勾选「清除已保存密钥」时必须把 apiKey 置空：否则后端会先看到显式 key
 * 再看到 clear 标记，语义容易含糊。clearApiKey 单独为 true 才是唯一信号。
 */
export function buildModelUpdate({ model, endpoint, apiKey, clearKey, contextTokens, maxOutputTokens, childModel, browserModel, planningModel, executionModel }: { model?: string; endpoint?: string; apiKey?: string; clearKey?: boolean; contextTokens?: string | number | null; maxOutputTokens?: string | number | null; childModel?: string; browserModel?: string; planningModel?: string; executionModel?: string } = {}) {
  const clearApiKey = Boolean(clearKey);
  const body: { model: string; endpoint: string; apiKey: string; clearApiKey: boolean; contextTokens?: number; maxOutputTokens?: number; childModel?: string; browserModel?: string; planningModel?: string; executionModel?: string } = {
    model: String(model ?? '').trim(),
    endpoint: String(endpoint ?? '').trim(),
    apiKey: clearApiKey ? '' : String(apiKey ?? '').trim(),
    clearApiKey
  };
  if (childModel !== undefined) body.childModel = String(childModel).trim();
  if (browserModel !== undefined) body.browserModel = String(browserModel).trim();
  if (planningModel !== undefined) body.planningModel = String(planningModel).trim();
  if (executionModel !== undefined) body.executionModel = String(executionModel).trim();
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

/** 与服务端 EndpointSecurity.sameOrigin 的 HTTP(S) 密钥复用条件保持一致。 */
export function sameModelOrigin(left: string, right: string): boolean {
  try {
    const source = new URL(left);
    const target = new URL(right);
    return ['http:', 'https:'].includes(source.protocol) && target.protocol === source.protocol && source.origin === target.origin;
  } catch {
    return false;
  }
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
      hint: 'API Key 未配置或已失效：前往「模型设置」填入密钥后重试。',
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
