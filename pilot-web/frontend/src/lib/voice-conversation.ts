import type { SpeechRecognitionEventLike, SpeechRecognitionLike } from '../types/input.js';
import {
  classifyApprovalRisk,
  parseSafetyTier,
  resolveApprovalSafetyTier,
  type PermissionSafetyTier
} from './attention.js';

export type VoiceConversationState = 'idle' | 'listening' | 'processing' | 'speaking' | 'waiting_screen_confirm';

export interface VoiceApprovalCandidate {
  callId?: string; id?: string; name?: string; tool?: string; title?: string; summary?: string;
  command?: string; args?: unknown; structuredArgs?: Record<string, unknown> | null;
  permissionTier?: string | null; safetyTier?: string | null; tier?: string | null;
  risk?: string | null; reversible?: boolean | null; readOnly?: boolean | null; reversibilityNote?: string | null;
}

export interface VoiceApprovalSafetyResult {
  eligible: boolean; tier: PermissionSafetyTier | 'UNKNOWN'; reason: string; matchedRules: string[];
}

export interface VoiceConversationSupport {
  supported: boolean; canListen: boolean; canSpeak: boolean;
  speechRecognition: boolean; speechSynthesis: boolean; isSecureContext: boolean; fallbackReason: string | null;
}

export interface VoiceConversationSnapshot {
  active: boolean; state: VoiceConversationState; muted: boolean; isSpeaking: boolean;
  userSpeaking: boolean; isAgentRunning: boolean; progressIntervalMs: number;
  interimTranscript: string; lastTranscript: string; lastAnnouncement: string;
  pendingApproval: VoiceApprovalCandidate | null; pendingApprovalSafety: VoiceApprovalSafetyResult | null;
  bargeInCount: number; fallbackReason: string | null; error: string | null; support: VoiceConversationSupport;
}

interface VoiceRecognitionLike extends Omit<SpeechRecognitionLike, 'onresult'> {
  onspeechstart?: (() => void) | null; onspeechend?: (() => void) | null;
  onresult: ((event: SpeechRecognitionEventLike) => void) | null;
}
type VoiceRecognitionCtor = new () => VoiceRecognitionLike;
interface SpeechSynthesisUtteranceLike {
  text: string; lang: string; rate: number;
  onstart: (() => void) | null; onend: (() => void) | null; onerror: ((event?: { error?: string }) => void) | null;
}
interface SpeechSynthesisLike { speaking?: boolean; pending?: boolean; speak(utterance: SpeechSynthesisUtteranceLike): void; cancel(): void }
interface VoiceConversationEnvironment {
  SpeechRecognition?: VoiceRecognitionCtor; webkitSpeechRecognition?: VoiceRecognitionCtor;
  speechSynthesis?: SpeechSynthesisLike; SpeechSynthesisUtterance?: new (text: string) => SpeechSynthesisUtteranceLike;
  navigator?: { language?: string }; isSecureContext?: boolean;
}

export interface VoiceConversationOptions {
  environment?: VoiceConversationEnvironment; lang?: string;
  progressIntervalMs?: number; bargeInEnergyThreshold?: number;
  isAgentRunning?: () => boolean; getProgressSummary?: () => string | null | undefined;
  getPendingApproval?: () => VoiceApprovalCandidate | null | undefined;
  onSendTask?: (text: string) => void | Promise<unknown>;
  onResolveApproval?: (callId: string, approved: boolean, reason?: string) => void | Promise<unknown>;
  onStateChange?: (snapshot: VoiceConversationSnapshot) => void;
  onSafetyBlocked?: (approval: VoiceApprovalCandidate, safety: VoiceApprovalSafetyResult) => void;
  setIntervalFn?: (fn: () => void, ms: number) => ReturnType<typeof setInterval>;
  clearIntervalFn?: (handle: ReturnType<typeof setInterval>) => void;
  setTimeoutFn?: (fn: () => void, ms: number) => ReturnType<typeof setTimeout>;
  clearTimeoutFn?: (handle: ReturnType<typeof setTimeout>) => void;
}

export interface VoiceConversationController {
  start(): boolean; stop(): void; interrupt(): void;
  speak(text: string, options?: { force?: boolean; preserveScreenConfirm?: boolean }): boolean;
  setMuted(muted: boolean): void; toggleMuted(): boolean; setProgressIntervalMs(ms: number): void;
  setAgentRunning(running: boolean): void; setPendingApproval(approval: VoiceApprovalCandidate | null): void;
  notifyMicEnergy(level: number): void; handleUserUtterance(text: string, isFinal?: boolean): Promise<void>;
  triggerProgressCheck(): boolean; getSnapshot(): VoiceConversationSnapshot; dispose(): void;
}

type VerbalIntentKind = 'approve' | 'deny' | 'status' | 'interrupt' | 'set_progress_interval' | 'task';
interface ParsedVerbalIntent { kind: VerbalIntentKind; raw: string; normalized: string; intervalSeconds?: number }

export const DEFAULT_PROGRESS_INTERVAL_MS = 20_000;
export const PROGRESS_INTERVAL_PRESETS_MS = [0, 20_000, 45_000] as const;
export const VOICE_SCREEN_CONFIRM_WARNING =
  '检测到高风险或不可逆操作（如删除、支付或对外发送），不能口头批准，请在屏幕上手动点击确认。';
export const VOICE_FALLBACK_UNSUPPORTED = '浏览器未提供语音识别/朗读接口，请使用文字或配置语音服务';

const DEFAULT_BARGE_IN_THRESHOLD = 0.08;
const MIN_INTERVAL_SECONDS = 5;
const MAX_INTERVAL_SECONDS = 300;
const RECOGNITION_RESTART_DELAY_MS = 180;

const HIGH_RISK_LEVELS = new Set(['high', 'critical', 'danger', 'severe']);
const DANGEROUS_TOOL_RE =
  /^(?:git_push|publish_release|send_webhook|send_email|send_mail|email|mail|payment|pay|checkout|transfer|deploy|publish|delete_.*|drop_.*|wipe_.*|purge_.*|kill_.*)$/i;
const BROWSER_SENSITIVE_VALUES = new Set(['payment', 'auth', 'upload', 'download', 'checkout', 'submit']);
const BROWSER_SUBMIT_TEXT_RE =
  /\b(?:submit|checkout|pay|payment|purchase|order|confirm_order|place_order|transfer|send)\b|提交|下单|支付|付款|结账|发送/i;

const DANGEROUS_VOICE_RULES: ReadonlyArray<{ id: string; label: string; pattern: RegExp }> = [
  { id: 'destructive_rm', label: '破坏性删除', pattern: /\brm\s+-[^\s]*[rf]|\brmdir\s+\/s|\bdel\s+\/[sqf]|\bremove-item\b[^\n]*-recurse|\b(?:mkfs|fdisk|shred|wipe|purge|destroy)\b|\bdd\s+if=/i },
  { id: 'destructive_sql', label: '删除数据或删库表', pattern: /\b(?:drop\s+(?:table|database|schema|index|view|collection)|truncate\s+table|delete\s+from)\b|\bdelete\b|删除|删库|删表|清空|销毁|抹除/i },
  { id: 'git_force_push', label: '仓库推送或强行重置', pattern: /\bgit\s+push\b|\bgit\s+reset\s+--hard\b|\bgit\s+clean\b[^\n]*-[^\s]*f|\bgit\s+branch\s+-D\b/i },
  { id: 'payment_financial', label: '支付或资金操作', pattern: /\b(?:pay|payment|checkout|purchase|billing|transfer|withdraw|charge|refund|stripe|alipay|wechatpay)\b|支付|付款|结账|转账|扣款|下单|充值|提现/i },
  { id: 'external_send', label: '对外发送或发布部署', pattern: /\b(?:send_?email|email|smtp|webhook|send_?webhook|send_?message|external[_ -]?send|publish|deploy|broadcast)\b|外发|对外发送|发送邮件|发邮件|推送|发布|部署|上线/i },
  { id: 'privilege_process', label: '系统提权或终止进程', pattern: /\b(?:sudo|chmod|chown|kill|killall|pkill|shutdown|reboot)\b|提权|强制结束/i },
  { id: 'credential_secret', label: '凭据或密钥敏感操作', pattern: /\b(?:secret|credential|api[_-]?key|access[_-]?token|private[_-]?key|password|passwd|ssh[_-]?key)\b|密钥|凭证|密码|私钥|令牌/i }
];

function safeStringify(value: unknown): string {
  if (value == null) return '';
  if (typeof value === 'string') return value;
  try { return JSON.stringify(value); } catch { return String(value); }
}

const readApprovalId = (approval: VoiceApprovalCandidate | null | undefined): string =>
  approval ? String(approval.callId ?? approval.id ?? '').trim() : '';

export function describeVoiceApproval(approval: VoiceApprovalCandidate | null | undefined): string {
  if (!approval) return '';
  const parts = [approval.title, approval.summary, approval.command, approval.name || approval.tool,
    typeof approval.args === 'string' ? approval.args : ''].map((v) => String(v || '').trim()).filter(Boolean);
  const first = parts[0] || '待审批操作';
  return first.length > 64 ? `${first.slice(0, 63)}…` : first;
}

/** 严格判定审批项是否允许口头批准；任何高危、不可逆、删除、支付、外发或凭据操作一律返回 eligible=false。 */
export function classifyVoiceApprovalSafety(
  approval: VoiceApprovalCandidate | null | undefined
): VoiceApprovalSafetyResult {
  if (!approval) {
    return { eligible: false, tier: 'UNKNOWN', reason: '当前没有待审批操作。', matchedRules: ['missing_approval'] };
  }
  const toolName = String(approval.name || approval.tool || '').trim();
  const normalizedTool = toolName.toLowerCase();
  const rawTier = approval.permissionTier ?? approval.safetyTier ?? approval.tier
    ?? approval.structuredArgs?.permissionTier ?? approval.structuredArgs?.safetyTier;
  const explicitTier = parseSafetyTier(rawTier);
  const rawTierUpper = String(rawTier ?? '').trim().toUpperCase();
  const risk = String(approval.risk ?? approval.structuredArgs?.risk ?? '').trim().toLowerCase();
  const inspectText = [
    toolName, approval.title, approval.summary, approval.command,
    safeStringify(approval.args), safeStringify(approval.structuredArgs), approval.reversibilityNote
  ].filter(Boolean).join('\n');

  const matchedRules: string[] = [];
  const matchedLabels: string[] = [];
  const addRule = (id: string, label: string) => {
    if (!matchedRules.includes(id)) matchedRules.push(id);
    if (!matchedLabels.includes(label)) matchedLabels.push(label);
  };

  if (rawTierUpper === 'OUT_OF_SANDBOX_IRREVERSIBLE' || explicitTier === 'OUT_OF_SANDBOX_IRREVERSIBLE') {
    addRule('tier:OUT_OF_SANDBOX_IRREVERSIBLE', '沙箱外不可逆权限');
  }
  if (HIGH_RISK_LEVELS.has(risk)) addRule(`risk:${risk}`, '高风险等级');
  if (approval.structuredArgs?.highRisk === true) addRule('flag:highRisk', '高风险标记');
  if (approval.reversible === false || approval.structuredArgs?.reversible === false) addRule('flag:irreversible', '不可逆操作');

  const resolvedMeta = resolveApprovalSafetyTier(toolName, inspectText, approval.structuredArgs, explicitTier, approval.reversibilityNote);
  if (resolvedMeta.tier === 'OUT_OF_SANDBOX_IRREVERSIBLE') addRule('resolved_tier:OUT_OF_SANDBOX_IRREVERSIBLE', '沙箱外不可逆操作');
  const riskInfo = classifyApprovalRisk(toolName, inspectText, approval.structuredArgs);
  if (riskInfo.highRisk) addRule('attention:highRisk', riskInfo.category || '高风险工具调用');
  if (normalizedTool && DANGEROUS_TOOL_RE.test(normalizedTool)) addRule(`tool:${normalizedTool}`, '敏感外部或破坏性工具');

  const browserAction = String(approval.structuredArgs?.browserAction ?? '').trim().toLowerCase();
  const browserSensitive = String(approval.structuredArgs?.browserSensitiveReason ?? '').trim().toLowerCase();
  if (BROWSER_SENSITIVE_VALUES.has(browserAction) || BROWSER_SENSITIVE_VALUES.has(browserSensitive)) {
    addRule(`browser:${browserSensitive || browserAction}`, '浏览器敏感交互');
  }
  if ((normalizedTool === 'browser' || normalizedTool === 'browser_agent') && BROWSER_SUBMIT_TEXT_RE.test(inspectText)) {
    addRule('browser:sensitive_submit', '浏览器支付或对外提交');
  }
  for (const rule of DANGEROUS_VOICE_RULES) {
    if (rule.pattern.test(inspectText)) addRule(rule.id, rule.label);
  }

  if (matchedRules.length > 0) {
    return {
      eligible: false,
      tier: resolvedMeta.tier,
      reason: `禁止口头批准（${matchedLabels.slice(0, 3).join('、')}），请在屏幕手动点击确认。`,
      matchedRules
    };
  }
  const safeTier = resolvedMeta.tier === 'IN_SANDBOX' || resolvedMeta.tier === 'OUT_OF_SANDBOX_REVERSIBLE';
  if (safeTier || approval.readOnly === true || approval.reversible === true || risk === 'low') {
    return { eligible: true, tier: resolvedMeta.tier, reason: '本地低风险/可逆操作，可口头说「批准」或「拒绝」。', matchedRules: [] };
  }
  return { eligible: false, tier: 'UNKNOWN', reason: '无法确认为沙箱内可逆操作，请在屏幕手动点击确认。', matchedRules: ['unverified_safety'] };
}

export function isApprovalEligibleForVoiceConfirm(approval: VoiceApprovalCandidate | null | undefined): boolean {
  return classifyVoiceApprovalSafety(approval).eligible;
}

const INTERRUPT_RE =
  /^(?:请|先|快)?(?:停一下|闭嘴|打断|别说了|停止播报|暂停播报|安静|先别说)(?:吧|啊|呀)?$|^(?:stop\s+talking|be\s+quiet|shut\s+up|interrupt|hold\s+on)$/i;
const DISABLE_PROGRESS_RE = /^(?:请)?(?:关闭|停止|取消|不用|别)(?:定时)?(?:进度)?播报(?:了)?$|^别报进度(?:了)?$/;
const SET_PROGRESS_INTERVAL_RE =
  /(?:每|每隔)\s*(\d{1,3})\s*秒(?:钟)?(?:报|汇报|播报|说)?(?:一下|一次)?进度|进度.*(?:每|每隔)\s*(\d{1,3})\s*秒/;
const STATUS_CHECK_RE =
  /^(?:现在|目前|当前)?(?:什么)?(?:进度|进展|状态)(?:怎么样|如何)?(?:了|啦|吗)?$|^(?:现在|目前)?(?:怎么样|咋样|进展如何)(?:了|啦|吗)?$|^(?:报|汇报|播报|说)(?:一下|下)?(?:当前)?(?:进度|进展|状态)$|^(?:progress|status|how(?:'s|\s+is)\s+it\s+going|what(?:'s|\s+is)\s+the\s+(?:progress|status))$/i;
const DENY_RE =
  /^(?:我|先|请)?(?:不同意|不批准|不可以|不确认|不行|拒绝|取消|不要|否决|驳回|停|停掉|停止执行)(?:吧|啊|了|掉|执行|这个|该操作)?$|^(?:no|nope|deny|reject|cancel|decline|refuse|stop)(?:\s+(?:it|this|that|please|thanks))?$/i;
const APPROVE_RE =
  /^(?:我|嗯|行|好|好的|好吧)?[，,\s]*(?:同意|批准|确认|可以|好的|行|通过|放行|允许)(?:吧|啊|的|了|执行|这个|该操作)?$|^(?:yes|yep|yeah|ok|okay|sure|approve|approved|confirm|confirmed|allow|proceed)(?:\s+(?:it|this|that|please))?$/i;

/** 解析语音转写文本中的控制意图：先判打断与否定，防止「不同意」被误判为「同意」。 */
export function parseVerbalApprovalIntent(transcript: string): ParsedVerbalIntent {
  const raw = String(transcript || '').trim();
  const normalized = raw.replace(/^[。，、！？,.!?\s]+|[。，、！？,.!?\s]+$/g, '').trim();
  if (!normalized) return { kind: 'task', raw, normalized };
  if (INTERRUPT_RE.test(normalized)) return { kind: 'interrupt', raw, normalized };
  if (DISABLE_PROGRESS_RE.test(normalized)) return { kind: 'set_progress_interval', raw, normalized, intervalSeconds: 0 };
  const intervalMatch = SET_PROGRESS_INTERVAL_RE.exec(normalized);
  if (intervalMatch) {
    const parsed = Number(intervalMatch[1] || intervalMatch[2]);
    return { kind: 'set_progress_interval', raw, normalized, intervalSeconds: Math.min(MAX_INTERVAL_SECONDS, Math.max(MIN_INTERVAL_SECONDS, parsed)) };
  }
  if (STATUS_CHECK_RE.test(normalized)) return { kind: 'status', raw, normalized };
  if (normalized.length <= 18 && DENY_RE.test(normalized)) return { kind: 'deny', raw, normalized };
  if (normalized.length <= 18 && APPROVE_RE.test(normalized)) return { kind: 'approve', raw, normalized };
  return { kind: 'task', raw, normalized };
}

const recognitionCtorOf = (env: VoiceConversationEnvironment): VoiceRecognitionCtor | null => {
  const ctor = env.SpeechRecognition || env.webkitSpeechRecognition;
  return typeof ctor === 'function' ? ctor : null;
};

export function detectVoiceConversationSupport(
  environment: VoiceConversationEnvironment = globalThis as unknown as VoiceConversationEnvironment
): VoiceConversationSupport {
  const env = environment || {};
  const speechRecognition = recognitionCtorOf(env) !== null;
  const speechSynthesis = Boolean(
    env.speechSynthesis && typeof env.speechSynthesis.speak === 'function' && typeof env.speechSynthesis.cancel === 'function'
  );
  const isSecureContext = env.isSecureContext !== false;
  const canListen = speechRecognition && isSecureContext;
  const canSpeak = speechSynthesis;
  let fallbackReason: string | null = null;
  if (!speechRecognition && !speechSynthesis) fallbackReason = VOICE_FALLBACK_UNSUPPORTED;
  else if (!isSecureContext && speechRecognition) fallbackReason = '当前页面非安全上下文，无法访问麦克风，请使用 HTTPS、localhost 或桌面端。';
  else if (!speechRecognition) fallbackReason = `${VOICE_FALLBACK_UNSUPPORTED}（当前缺少语音识别，仅支持进度朗读）`;
  else if (!speechSynthesis) fallbackReason = `${VOICE_FALLBACK_UNSUPPORTED}（当前缺少语音朗读，仍可语音下达任务）`;
  return { supported: canListen || canSpeak, canListen, canSpeak, speechRecognition, speechSynthesis, isSecureContext, fallbackReason };
}

function mapRecognitionError(code: string | undefined): { message: string; fatal: boolean } {
  if (code === 'not-allowed' || code === 'service-not-allowed') {
    return { message: '麦克风或语音识别权限被拒绝，请在浏览器设置中允许后重试。', fatal: true };
  }
  if (code === 'audio-capture') return { message: '未检测到可用麦克风，请检查音频设备。', fatal: true };
  if (code === 'network') return { message: '浏览器语音识别服务不可达，可改用文字输入或配置语音服务。', fatal: false };
  if (code === 'no-speech' || code === 'aborted') return { message: '', fatal: false };
  return { message: '语音识别出现异常，正在尝试恢复监听。', fatal: false };
}

export function createVoiceConversationController(options: VoiceConversationOptions = {}): VoiceConversationController {
  const env = options.environment ?? (globalThis as unknown as VoiceConversationEnvironment);
  const support = detectVoiceConversationSupport(env);
  const lang = options.lang || env.navigator?.language || 'zh-CN';
  const bargeInThreshold = options.bargeInEnergyThreshold ?? DEFAULT_BARGE_IN_THRESHOLD;
  const setIntervalFn = options.setIntervalFn ?? ((fn, ms) => globalThis.setInterval(fn, ms));
  const clearIntervalFn = options.clearIntervalFn ?? ((h) => globalThis.clearInterval(h));
  const setTimeoutFn = options.setTimeoutFn ?? ((fn, ms) => globalThis.setTimeout(fn, ms));
  const clearTimeoutFn = options.clearTimeoutFn ?? ((h) => globalThis.clearTimeout(h));
  let active = false, muted = false, isSpeaking = false, userSpeaking = false;
  let state: VoiceConversationState = 'idle', agentRunning = Boolean(options.isAgentRunning?.());
  let progressIntervalMs = Math.max(0, options.progressIntervalMs ?? DEFAULT_PROGRESS_INTERVAL_MS);
  let interimTranscript = '', lastTranscript = '', lastAnnouncement = '';
  let pendingApproval: VoiceApprovalCandidate | null = options.getPendingApproval?.() ?? null;
  let lastAnnouncedApprovalKey: string | null = null, lastError: string | null = null;
  let bargeInCount = 0, callGeneration = 0, ttsGeneration = 0;
  let recognition: VoiceRecognitionLike | null = null, activeUtterance: SpeechSynthesisUtteranceLike | null = null;
  let progressTimer: ReturnType<typeof setInterval> | null = null, restartTimer: ReturnType<typeof setTimeout> | null = null;
  const ttsQueue: Array<{ text: string; preserveScreenConfirm: boolean }> = [];

  const readAgentRunning = () => (options.isAgentRunning ? Boolean(options.isAgentRunning()) : agentRunning);
  const readPendingApproval = () => (options.getPendingApproval ? options.getPendingApproval() ?? null : pendingApproval);
  const approvalKeyOf = (item: VoiceApprovalCandidate | null) =>
    item ? `${readApprovalId(item)}|${item.name ?? item.tool ?? ''}|${item.summary ?? item.command ?? ''}` : null;
  const hasActiveSpeech = () => isSpeaking || state === 'speaking' || ttsQueue.length > 0;

  function getSnapshot(): VoiceConversationSnapshot {
    const currentApproval = readPendingApproval();
    return {
      active, state, muted, isSpeaking, userSpeaking, isAgentRunning: readAgentRunning(),
      progressIntervalMs, interimTranscript, lastTranscript, lastAnnouncement,
      pendingApproval: currentApproval,
      pendingApprovalSafety: currentApproval ? classifyVoiceApprovalSafety(currentApproval) : null,
      bargeInCount, fallbackReason: support.fallbackReason, error: lastError, support
    };
  }
  const emitSnapshot = () => { options.onStateChange?.(getSnapshot()); };

  function settleActiveState(): void {
    if (!active) { state = 'idle'; return; }
    const currentApproval = readPendingApproval();
    if (currentApproval && !classifyVoiceApprovalSafety(currentApproval).eligible) { state = 'waiting_screen_confirm'; return; }
    if (userSpeaking || interimTranscript) { state = 'listening'; return; }
    state = readAgentRunning() ? 'processing' : 'listening';
  }

  function syncProgressTimer(): void {
    if (progressTimer !== null) { clearIntervalFn(progressTimer); progressTimer = null; }
    if (active && progressIntervalMs > 0) progressTimer = setIntervalFn(() => { triggerProgressCheck(); }, progressIntervalMs);
  }

  function releaseRecognition(abort: boolean): void {
    if (restartTimer !== null) { clearTimeoutFn(restartTimer); restartTimer = null; }
    const current = recognition;
    recognition = null;
    if (!current) return;
    current.onstart = current.onspeechstart = current.onspeechend = current.onresult = current.onerror = current.onend = null;
    try { if (abort) current.abort(); else current.stop(); } catch { lastError = lastError ?? null; }
  }

  function cancelSpeech(): void {
    ttsGeneration += 1;
    ttsQueue.length = 0;
    if (activeUtterance) {
      activeUtterance.onstart = activeUtterance.onend = activeUtterance.onerror = null;
      activeUtterance = null;
    }
    isSpeaking = false;
    if (env.speechSynthesis && typeof env.speechSynthesis.cancel === 'function') {
      try { env.speechSynthesis.cancel(); } catch { lastError = '语音播报中断失败。'; }
    }
  }

  function flushSpeechQueue(): void {
    if (isSpeaking || ttsQueue.length === 0 || !support.canSpeak || !env.speechSynthesis) return;
    const next = ttsQueue.shift();
    if (!next) return;
    const Ctor = env.SpeechSynthesisUtterance;
    const utterance: SpeechSynthesisUtteranceLike = typeof Ctor === 'function'
      ? Object.assign(new Ctor(next.text), { lang })
      : { text: next.text, lang, rate: 1, onstart: null, onend: null, onerror: null };
    const token = ++ttsGeneration;
    activeUtterance = utterance;
    isSpeaking = true;
    state = next.preserveScreenConfirm ? 'waiting_screen_confirm' : 'speaking';
    emitSnapshot();

    const finish = () => {
      if (token !== ttsGeneration) return;
      activeUtterance = null;
      isSpeaking = false;
      if (ttsQueue.length > 0 && active) { flushSpeechQueue(); return; }
      settleActiveState();
      emitSnapshot();
    };
    utterance.onstart = () => {
      if (token !== ttsGeneration) return;
      isSpeaking = true;
      state = next.preserveScreenConfirm ? 'waiting_screen_confirm' : 'speaking';
      emitSnapshot();
    };
    utterance.onend = finish;
    utterance.onerror = finish;
    try { env.speechSynthesis.speak(utterance); } catch {
      activeUtterance = null; isSpeaking = false; lastError = '语音播报启动失败。'; settleActiveState(); emitSnapshot();
    }
  }

  function speak(text: string, speakOptions?: { force?: boolean; preserveScreenConfirm?: boolean }): boolean {
    const trimmed = String(text || '').trim();
    if (!trimmed) return false;
    lastAnnouncement = trimmed;
    if ((muted && !speakOptions?.force) || !support.canSpeak) { emitSnapshot(); return false; }
    ttsQueue.push({ text: trimmed, preserveScreenConfirm: Boolean(speakOptions?.preserveScreenConfirm) });
    flushSpeechQueue();
    return true;
  }

  function handleBargeIn(keepUserSpeaking: boolean): void {
    const wasSpeaking = hasActiveSpeech();
    cancelSpeech();
    if (wasSpeaking) bargeInCount += 1;
    userSpeaking = keepUserSpeaking;
    if (active) state = 'listening';
    emitSnapshot();
  }

  function startRecognition(token: number): void {
    if (!active || token !== callGeneration || !support.canListen || recognition) return;
    const Ctor = recognitionCtorOf(env);
    if (!Ctor) return;
    const rec = new Ctor();
    recognition = rec;
    rec.continuous = true;
    rec.interimResults = true;
    rec.lang = lang;
    let fatalError = false;

    rec.onstart = () => { if (active && token === callGeneration) { lastError = null; emitSnapshot(); } };
    rec.onspeechstart = () => { if (active && token === callGeneration) handleBargeIn(true); };
    rec.onspeechend = () => {
      if (!active || token !== callGeneration) return;
      userSpeaking = false;
      if (!isSpeaking && !interimTranscript) { settleActiveState(); emitSnapshot(); }
    };
    rec.onresult = (event) => {
      if (!active || token !== callGeneration) return;
      let finalChunk = '', interimChunk = '';
      for (let i = Math.max(0, event.resultIndex ?? 0); i < event.results.length; i += 1) {
        const res = event.results[i];
        const piece = res?.[0]?.transcript ?? '';
        if (res?.isFinal) finalChunk += piece;
        else interimChunk += piece;
      }
      const trimmedInterim = interimChunk.trim(), trimmedFinal = finalChunk.trim();
      if ((trimmedInterim || trimmedFinal) && hasActiveSpeech()) handleBargeIn(Boolean(trimmedInterim));
      if (trimmedFinal) { void handleUserUtterance(trimmedFinal, true); return; }
      if (trimmedInterim) { userSpeaking = true; interimTranscript = trimmedInterim; state = 'listening'; emitSnapshot(); }
    };
    rec.onerror = (event) => {
      if (!active || token !== callGeneration) return;
      const mapped = mapRecognitionError(event?.error);
      if (mapped.message) lastError = mapped.message;
      if (mapped.fatal) { fatalError = true; releaseRecognition(true); }
      emitSnapshot();
    };
    rec.onend = () => {
      if (recognition === rec) recognition = null;
      if (!active || token !== callGeneration || fatalError) return;
      if (restartTimer !== null) clearTimeoutFn(restartTimer);
      restartTimer = setTimeoutFn(() => { restartTimer = null; startRecognition(token); }, RECOGNITION_RESTART_DELAY_MS);
    };
    try { rec.start(); } catch { recognition = null; lastError = '语音识别启动失败，请检查麦克风权限或改用文字输入。'; emitSnapshot(); }
  }

  function announceApprovalIfNeeded(approval: VoiceApprovalCandidate | null): void {
    if (!active) return;
    const key = approvalKeyOf(approval);
    if (!approval) {
      lastAnnouncedApprovalKey = null;
      if (state === 'waiting_screen_confirm') { settleActiveState(); emitSnapshot(); }
      return;
    }
    const safety = classifyVoiceApprovalSafety(approval);
    if (!safety.eligible) {
      state = 'waiting_screen_confirm';
      if (key !== lastAnnouncedApprovalKey) {
        lastAnnouncedApprovalKey = key;
        options.onSafetyBlocked?.(approval, safety);
        cancelSpeech();
        speak(VOICE_SCREEN_CONFIRM_WARNING, { preserveScreenConfirm: true });
      }
      emitSnapshot();
      return;
    }
    if (key !== lastAnnouncedApprovalKey) {
      lastAnnouncedApprovalKey = key;
      if (!userSpeaking && !interimTranscript) speak(`有本地安全操作待审批：${describeVoiceApproval(approval)}。可以说批准或拒绝。`);
    }
  }

  function start(): boolean {
    if (!support.supported) { lastError = support.fallbackReason ?? VOICE_FALLBACK_UNSUPPORTED; state = 'idle'; emitSnapshot(); return false; }
    if (active) return true;
    callGeneration += 1; active = true; lastError = null; interimTranscript = ''; userSpeaking = false;
    settleActiveState(); startRecognition(callGeneration); syncProgressTimer();
    announceApprovalIfNeeded(readPendingApproval()); emitSnapshot();
    return true;
  }

  function stop(): void {
    callGeneration += 1; active = false; userSpeaking = false; interimTranscript = ''; lastAnnouncedApprovalKey = null;
    if (progressTimer !== null) { clearIntervalFn(progressTimer); progressTimer = null; }
    releaseRecognition(true); cancelSpeech(); state = 'idle'; emitSnapshot();
  }

  function interrupt(): void {
    if (!active) { cancelSpeech(); return; }
    handleBargeIn(true); startRecognition(callGeneration);
  }

  const setMuted = (nextMuted: boolean) => {
    muted = Boolean(nextMuted);
    if (muted) { cancelSpeech(); settleActiveState(); }
    emitSnapshot();
  };
  const setProgressIntervalMs = (ms: number) => {
    progressIntervalMs = Number.isFinite(ms) ? Math.max(0, Math.round(ms)) : DEFAULT_PROGRESS_INTERVAL_MS;
    syncProgressTimer(); emitSnapshot();
  };
  const setAgentRunning = (running: boolean) => {
    agentRunning = Boolean(running);
    if (active && !isSpeaking) settleActiveState();
    emitSnapshot();
  };
  const setPendingApproval = (approval: VoiceApprovalCandidate | null) => {
    pendingApproval = approval;
    if (active) announceApprovalIfNeeded(approval);
    emitSnapshot();
  };
  const notifyMicEnergy = (level: number) => {
    if (!active || !Number.isFinite(level) || level < bargeInThreshold) return;
    if (hasActiveSpeech()) { interrupt(); return; }
    if (state === 'processing') { userSpeaking = true; state = 'listening'; emitSnapshot(); }
  };

  function triggerProgressCheck(): boolean {
    if (!active || progressIntervalMs <= 0 || muted || !readAgentRunning()) return false;
    if (state === 'listening' || state === 'speaking' || state === 'waiting_screen_confirm') return false;
    if (userSpeaking || isSpeaking || interimTranscript) return false;
    const summary = String(options.getProgressSummary?.() ?? '').trim();
    return summary ? speak(summary) : false;
  }

  async function resolvePendingVerbalApproval(approval: VoiceApprovalCandidate, approved: boolean): Promise<void> {
    const safety = classifyVoiceApprovalSafety(approval);
    if (approved && !safety.eligible) {
      state = 'waiting_screen_confirm';
      options.onSafetyBlocked?.(approval, safety);
      cancelSpeech();
      speak(VOICE_SCREEN_CONFIRM_WARNING, { preserveScreenConfirm: true });
      emitSnapshot();
      return;
    }
    state = 'processing'; emitSnapshot();
    const callId = readApprovalId(approval);
    try {
      await options.onResolveApproval?.(callId, approved, approved ? 'voice_verbal_approve' : 'voice_verbal_deny');
      if (pendingApproval && readApprovalId(pendingApproval) === callId) {
        pendingApproval = null; lastAnnouncedApprovalKey = null;
      }
      if (active) {
        speak(approved ? '已批准该本地安全操作。' : '已拒绝该操作。');
        if (!isSpeaking) { settleActiveState(); emitSnapshot(); }
      }
    } catch {
      lastError = approved ? '口头批准提交失败，请在屏幕重试。' : '口头拒绝提交失败，请在屏幕重试。';
      settleActiveState(); emitSnapshot();
    }
  }

  async function handleUserUtterance(text: string, isFinal = true): Promise<void> {
    if (!active) return;
    const trimmed = String(text || '').trim();
    if (!trimmed) return;
    if (!isFinal) {
      if (hasActiveSpeech()) handleBargeIn(true);
      userSpeaking = true; interimTranscript = trimmed; state = 'listening'; emitSnapshot();
      return;
    }
    if (hasActiveSpeech()) handleBargeIn(false);
    interimTranscript = ''; userSpeaking = false; lastTranscript = trimmed;
    const intent = parseVerbalApprovalIntent(trimmed);

    if (intent.kind === 'interrupt') { cancelSpeech(); state = 'listening'; emitSnapshot(); return; }
    if (intent.kind === 'set_progress_interval') {
      const secs = intent.intervalSeconds ?? 0;
      setProgressIntervalMs(secs * 1000);
      speak(secs > 0 ? `好的，已改为每${secs}秒播报一次进度。` : '已关闭定时进度播报。');
      return;
    }
    if (intent.kind === 'status') {
      const currentApproval = readPendingApproval();
      if (currentApproval && !classifyVoiceApprovalSafety(currentApproval).eligible) {
        state = 'waiting_screen_confirm';
        speak(VOICE_SCREEN_CONFIRM_WARNING, { preserveScreenConfirm: true });
        emitSnapshot(); return;
      }
      const summary = String(options.getProgressSummary?.() ?? '').trim();
      speak(summary || (readAgentRunning() ? '任务正在执行中，请稍候。' : '当前没有正在执行的任务。'));
      return;
    }
    const currentApproval = readPendingApproval();
    if (currentApproval && (intent.kind === 'approve' || intent.kind === 'deny')) {
      await resolvePendingVerbalApproval(currentApproval, intent.kind === 'approve');
      return;
    }
    state = 'processing'; emitSnapshot();
    try { await options.onSendTask?.(trimmed); } catch { lastError = '语音任务发送失败，请重试。'; }
    if (active && !isSpeaking) { settleActiveState(); emitSnapshot(); }
  }

  return {
    start, stop, interrupt, speak, setMuted,
    toggleMuted: () => { setMuted(!muted); return muted; },
    setProgressIntervalMs, setAgentRunning, setPendingApproval,
    notifyMicEnergy, handleUserUtterance, triggerProgressCheck, getSnapshot, dispose: stop
  };
}
