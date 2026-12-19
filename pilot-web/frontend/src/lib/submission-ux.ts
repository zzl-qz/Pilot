import type { ExecutionMode, InputMessage, SettingsWithBudget } from '../types/api.js';
import type { DraftAttachment } from '../types/input.js';
import type { QueueEntry } from '../types/runtime.js';
import type * as S from '../types/server.js';
import type { ComposerDraftRollback } from '../types/store.js';
import type { ThreadRow } from '../types/thread.js';
import { attachmentBatchError, requireAttachmentLimits } from './attachments/attachments.js';
import { hasAnyLeadingComposableMode, hasLeadingComposableMode, parseSlashCommand } from './commands.js';
import { EFFORT_LABELS } from './model-settings.js';
import { DEFAULT_SKILL_CONTENT, resolveSkillCommand, toSkillCommands } from './skills.js';
import type { PendingSubmission } from './submissions.js';
import { safeLocalStorage, safeSetItem } from './safe-storage.js';

export const SESSIONS_SYNC_KEY = 'pilot.sessions.sync.v1';

const uncertainRollbacks = new Map<string, ComposerDraftRollback>();

/** 跨窗口/标签页通知会话列表变更（创建、发送、重命名、归档、删除），让其他窗口无需等待 15s 轮询。 */
export function broadcastSessionsChanged(storage: Pick<Storage, 'setItem'> = safeLocalStorage()): void {
  safeSetItem(storage, SESSIONS_SYNC_KEY, `${Date.now()}:${Math.random().toString(36).slice(2, 8)}`);
}

/** 订阅来自其他窗口/标签页的会话列表变更通知；存储事件仅在其他窗口写入时触发，不会自循环。 */
export function watchSessionsChanged(listener: () => void, win: Pick<Window, 'addEventListener' | 'removeEventListener'> = window): () => void {
  const onStorage = (event: StorageEvent) => {
    if (!event.key || event.key === SESSIONS_SYNC_KEY) listener();
  };
  win.addEventListener('storage', onStorage);
  return () => win.removeEventListener('storage', onStorage);
}

/** 暂存「提交结果待确认」消息的完整草稿（含富文本芯片与附件），仅在服务端明确拒绝时放回输入框。 */
export function rememberUncertainRollback(sessionId: string, snapshot: ComposerDraftRollback | undefined): void {
  if (!sessionId || !snapshot) return;
  uncertainRollbacks.set(sessionId, {
    html: snapshot.html,
    text: snapshot.text,
    attachments: snapshot.attachments ? [...snapshot.attachments] : undefined
  });
}

export function takeUncertainRollback(sessionId: string): ComposerDraftRollback | null {
  const saved = uncertainRollbacks.get(sessionId) || null;
  if (saved) uncertainRollbacks.delete(sessionId);
  return saved;
}

export function dropUncertainRollback(sessionId: string): void {
  uncertainRollbacks.delete(sessionId);
}

function normalizeMatchText(value: string | null | undefined): string {
  return String(value || '').trim();
}

/**
 * 判断输入框当前内容是否仍是「刚刚提交/待确认的那条消息」。
 * 仅在匹配时才清理，避免误清用户发完后立刻开始输入的新消息。
 */
export function draftMatchesSubmission(
  currentText: string,
  attachmentCount: number,
  expectedTextOrPreview?: string | null
): boolean {
  const current = normalizeMatchText(currentText);
  if (!current && attachmentCount === 0) return false;
  if (expectedTextOrPreview === undefined || expectedTextOrPreview === null) return true;
  const expected = normalizeMatchText(expectedTextOrPreview);
  if (!expected) return true;
  if (expected === '附件消息') return !current && attachmentCount > 0;
  if (current === expected) return true;
  if (current.slice(0, 100) === expected) return true;
  if (expected.length >= 80 && current.startsWith(expected)) return true;
  // /plan xxx 或 /effort high xxx 在发送时正文会被剥掉前缀，preview 只保留任务正文。
  if (/^\/[a-zA-Z0-9_-]+\s+/.test(current)) {
    const stripped = current.replace(/^\/[a-zA-Z0-9_-]+(?:\s+\S+)?\s+/, '').trim();
    if (stripped === expected || stripped.slice(0, 100) === expected) return true;
    const singlePrefix = current.replace(/^\/[a-zA-Z0-9_-]+\s+/, '').trim();
    if (singlePrefix === expected || singlePrefix.slice(0, 100) === expected) return true;
  }
  return false;
}

function textMatchesPreview(content: string | null | undefined, preview: string, hasAttachments: boolean): boolean {
  const trimmed = normalizeMatchText(content);
  const exp = normalizeMatchText(preview);
  if (!exp) return false;
  if (exp === '附件消息') return !trimmed && hasAttachments;
  return trimmed === exp || trimmed.slice(0, 100) === exp || (exp.length >= 80 && trimmed.startsWith(exp));
}

/**
 * 检查「待确认」提交是否已经通过 SSE/历史记录或队列实际送达。
 * 仅信任带服务端序号且时间戳不早于提交发起时刻的用户消息，避免误把更早的同名消息（如「继续」）当成本次送达。
 */
export function submissionAlreadyDelivered(
  rows: readonly ThreadRow[] | null | undefined,
  queueEntries: readonly QueueEntry[] | null | undefined,
  record: Pick<PendingSubmission, 'preview' | 'createdAt' | 'status'>
): boolean {
  if (record.status === 'in-flight') return false;
  const earliestAcceptedAt = (record.createdAt || 0) - 15_000;
  for (const row of rows || []) {
    if (row.type !== 'user' || row.sequence == null) continue;
    if (typeof row.at !== 'number' || row.at < earliestAcceptedAt) continue;
    if (textMatchesPreview(row.text, record.preview, Boolean(row.attachments?.length))) return true;
  }
  for (const entry of queueEntries || []) {
    if (textMatchesPreview(entry.content || entry.text, record.preview, Boolean(entry.attachments?.length))) return true;
  }
  return false;
}

/** 为新会话生成 0ms 乐观侧栏标题，服务端正式命名返回后自动无缝覆盖。 */
export function provisionalSessionTitle(text: string, hasAttachments: boolean): string {
  const collapsed = String(text || '').replace(/\s+/g, ' ').trim();
  if (!collapsed) return hasAttachments ? '附件任务' : '新对话';
  const chars = [...collapsed];
  return chars.length > 36 ? `${chars.slice(0, 36).join('')}…` : collapsed;
}

interface PreparedOutgoingPayload {
  body: InputMessage;
  mode: ExecutionMode;
  skill?: string;
}

/** 统一解析普通发送与历史重发的附件预算、技能指令、斜杠模式、推理力度与 boost 载荷，避免两处漂移。 */
export function buildOutgoingMessagePayload(params: {
  text: string;
  attachments?: DraftAttachment[];
  imagePositions?: number[];
  skills?: readonly S.SkillsControllerSkillPayload[] | null;
  executionMode: ExecutionMode;
  overrideMode?: ExecutionMode;
  reasoningEffort?: string;
  conflictPolicy?: InputMessage['conflictPolicy'];
  attachmentLimits?: SettingsWithBudget['attachmentLimits'] | null;
  allowScheduleRewrite?: boolean;
}): { ok: true; value: PreparedOutgoingPayload } | { ok: false; notice: string } {
  const { text, attachments, imagePositions, skills, executionMode, overrideMode, reasoningEffort, conflictPolicy, attachmentLimits, allowScheduleRewrite } = params;
  const trimmed = String(text || '').trim();
  if (attachments?.length) {
    const budget = requireAttachmentLimits(attachmentLimits);
    const batchErr = attachmentBatchError(attachments, budget);
    if (batchErr) return { ok: false, notice: '无法发送附件：' + batchErr };
  }
  const skillCall = resolveSkillCommand(text, toSkillCommands(skills || []));
  const slashCall = skillCall ? null : parseSlashCommand(trimmed);
  let messageEffort: string | undefined;
  let messageTask: string | undefined;
  if (slashCall?.command === '/effort') {
    const [level] = slashCall.args.split(/\s+/, 1);
    const requested = level.toLowerCase();
    if (!['default', 'auto', 'none'].includes(requested) && !Object.hasOwn(EFFORT_LABELS, requested)) {
      return { ok: false, notice: `请输入 /effort auto 或选择档位 ${Object.keys(EFFORT_LABELS).join('、')}，后面可加任务正文。` };
    }
    if (requested === 'none') messageEffort = 'off';
    else if (requested === 'auto' || requested === 'default') messageEffort = '';
    else messageEffort = requested;
    messageTask = slashCall.args.slice(level.length).trim();
  }
  let payloadContent: string;
  let mode: ExecutionMode = overrideMode ?? (executionMode === 'plan' ? 'plan' : 'act');
  if (skillCall) {
    if (skillCall.skill.toLowerCase() === 'ego-browser') mode = overrideMode ?? 'act';
    payloadContent = skillCall.args || DEFAULT_SKILL_CONTENT;
  } else if (slashCall?.command === '/plan') {
    mode = overrideMode ?? 'plan';
    payloadContent = slashCall.args;
  } else if (allowScheduleRewrite && slashCall?.command === '/schedule' && slashCall.args) {
    payloadContent = `请帮我创建或规划以下定时任务，并在确认时间表达式、工作区与执行要求后完成配置：${slashCall.args}`;
  } else if (slashCall?.command === '/grill-me') {
    mode = overrideMode ?? 'plan';
    payloadContent = text;
  } else if (slashCall?.command === '/goal' || slashCall?.command === '/browser'
    || slashCall?.command === '/ego-browser' || slashCall?.command === '/boost'
    || slashCall?.command === '/swarm' || slashCall?.command === '/teamwork') {
    mode = overrideMode ?? 'act';
    payloadContent = text;
  } else {
    payloadContent = messageTask ?? text;
    if (!overrideMode && hasAnyLeadingComposableMode(payloadContent)) mode = 'act';
  }
  const body: InputMessage = { content: payloadContent, attachments: attachments || [], imagePositions: imagePositions || [], mode };
  const uiEffort = messageEffort ?? reasoningEffort;
  if (uiEffort) body.reasoningEffort = uiEffort;
  if (slashCall?.command === '/boost' || hasLeadingComposableMode(payloadContent, '/boost')) body.boost = true;
  if (skillCall) body.skill = skillCall.skill;
  if (conflictPolicy) body.conflictPolicy = conflictPolicy;
  const maxRequestBytes = attachmentLimits?.maxRequestBytes;
  if (maxRequestBytes && new TextEncoder().encode(JSON.stringify(body)).length > maxRequestBytes) {
    return { ok: false, notice: '消息正文和附件合计超过请求预算，请减少内容后重试。' };
  }
  return { ok: true, value: { body, mode, skill: skillCall?.skill } };
}
