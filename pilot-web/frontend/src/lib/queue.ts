import type { QueueEntry, QueueResponse } from '../types/runtime.js';
import type { DraftAttachment } from '../types/input.js';
import type * as S from '../types/server.js';
import { attachmentUrl, splitAttachmentMarkers } from './attachments/attachments.js';
import { DEFAULT_SKILL_CONTENT, formatSkillPrefix } from './skills.js';
import type { QueueEditTarget } from '../types/store.js';

export function queueEntryBadges(
  entry: QueueEntry | null | undefined,
  skills?: readonly S.SkillsControllerSkillPayload[] | null
): Array<{ kind: 'mode' | 'skill'; label: string }> {
  const badges: Array<{ kind: 'mode' | 'skill'; label: string }> = [];
  if (entry?.mode === 'plan') {
    badges.push({ kind: 'mode', label: '分析模式' });
  }
  const skillLabel = formatSkillPrefix(entry?.skill, skills);
  if (skillLabel) {
    badges.push({ kind: 'skill', label: skillLabel });
  }
  return badges;
}

function hasCommandPrefix(text: string, command: string): boolean {
  return text === command || text.startsWith(command + ' ') || text.startsWith(command + '\n');
}

/**
 * 组装「放回输入框」后的草稿正文：
 * - 若排队消息绑定了技能，还原其真实斜杠命令并去除占位提示文本，避免重复前缀；
 * - 若输入框已有草稿且带技能，将技能命令置于首行，保证再次发送时 resolveSkillCommand 仍能命中。
 */
export function buildTakeBackDraftText(existingText: string, queuedText: string, skillCommand = ''): string {
  const existing = String(existingText || '');
  const trimmedExisting = existing.trim();
  const cmd = String(skillCommand || '').trim();
  const rawQueued = String(queuedText || '').trim();
  const cleanQueued = cmd && rawQueued === DEFAULT_SKILL_CONTENT ? '' : rawQueued;

  let restored = cleanQueued;
  if (cmd) {
    if (!cleanQueued) {
      restored = `${cmd} `;
    } else if (!hasCommandPrefix(cleanQueued, cmd)) {
      restored = `${cmd} ${cleanQueued}`;
    }
  }
  if (!restored) return existing;
  if (!trimmedExisting) return restored;
  if (cmd && !trimmedExisting.startsWith('/')) {
    return `${restored.trimEnd()}\n${existing.trimStart()}`;
  }
  return `${existing.replace(/\s+$/, '')}\n${restored}`;
}

/**
 * 排队消息的内容指纹：正文 + 附件 + 图片位置 + 执行模式 + 绑定技能 + 任务要求。
 * 只用下标会在刷新/自动取走队首后把编辑保存到另一条消息上；正文相同的两条也要靠附件、模式和技能区分。
 */
export function queueEntryKey(entry: QueueEntry | null | undefined): string {
  const text = entry?.text ?? entry?.content ?? '';
  const attachments = (Array.isArray(entry?.attachments) ? entry.attachments : [])
    .map(item => `${item?.name || ''}@${item?.url || item?.path || ''}#${item?.size ?? ''}`).join('|');
  const positions = (Array.isArray(entry?.imagePositions) ? entry.imagePositions : []).join(',');
  const mode = entry?.mode === 'plan' || entry?.mode === 'act' ? entry.mode : '';
  const skill = typeof entry?.skill === 'string' ? entry.skill.trim() : '';
  const requirements = JSON.stringify([entry?.requirements?.constraints || [], entry?.requirements?.acceptance || []]);
  return `${text}\u0000${attachments}\u0000${positions}\u0000${mode}\u0000${skill}\u0000${requirements}`;
}

/**
 * 找到编辑目标当前所在下标。原消息消失、或同一位置已经换成别的消息时返回 -1。
 * 仅当指纹在队列中唯一匹配时才认为「被移动了」，避免两条完全相同消息之间误改。
 */
export function locateQueueTarget(entries: readonly QueueEntry[] | null | undefined, target: QueueEditTarget | null | undefined): number {
  if (!target) return -1;
  const list = Array.isArray(entries) ? entries : [];
  const keys = list.map(queueEntryKey);
  if (keys[target.index] === target.key) return target.index;
  const matches = keys.map((key, index) => (key === target.key ? index : -1)).filter(index => index >= 0);
  return matches.length === 1 ? matches[0] : -1;
}
/** 排队接口统一读取结构化 entries 列表。 */
export function normalizeQueue(data: QueueResponse | null | undefined) {
  const entries = Array.isArray(data?.entries) ? data.entries : [];
  const texts = entries.map((entry) => entry?.content ?? '');
  const rows = entries.map((entry) => ({
    ...entry,
    text: entry?.content ?? ''
  }));
  return { texts, rows };
}

/** 会自动发出去的排队标题。0 条不显示。 */
export function queueHeader({ count = 0, held = false, waitingReason = '' }: { count?: number; held?: boolean; waitingReason?: string } = {}) {
  const n = Number(count) || 0;
  if (!n) {
    return null;
  }
  return {
    title: `${n} 条排队`,
    meta: waitingReason || (held ? '队列已暂停，等待你恢复' : '这轮结束后按顺序发送')
  };
}

export type QueueLane = 'send';

/** 所有排队消息统一按先进先出顺序发送，不做隐式拦截或分泳道。 */
export function queueLane(_text: string | null | undefined): QueueLane {
  return 'send';
}

/** 兼容导出：普通排队消息不再被客户端启发式规则拦截。 */
export function queueBlockReason(_text: string | null | undefined): string {
  return '';
}

/** 兼容导出：保留文本去除旧标记能力。 */
export function textWithoutParkedMark(text: string): string {
  return text.replace(/^遗留（不在本次范围）\s*[|｜]?\s*/, '').replace(/^遗留\s*[|｜]?\s*/, '').trim();
}

/** 输入框上方的继续条。需要补充和可续跑共用一个入口。 */
export function resumeBar({ running = false, needInput = false, resumable = false, outcome = '' }: { running?: boolean; needInput?: boolean; resumable?: boolean; outcome?: string } = {}) {
  if (running || (!needInput && !resumable)) {
    return null;
  }
  const messages: Record<string, string> = {
    PAUSED: '本轮已暂停，进度已保留，可以继续执行。',
    MAX_STEPS: '本轮达到步数上限，进度已保留，可以继续执行。',
    INTERRUPTED: '运行中断，进度已保留，可以继续执行。',
    CANCELLED: '本轮已取消，进度已保留，可以继续执行。',
    BLOCKED: '任务遇到阻塞，处理阻塞原因后可以继续。',
    PARTIAL: '本轮部分交付，还有步骤待处理。',
    TASK_INCOMPLETE: '还有步骤没完成，进度已保留，可以继续执行。',
    BUDGET_LIMITED: '本轮达到预算上限，进度已保留，可以继续执行。',
    BUDGET_EXHAUSTED: '本轮达到预算上限，进度已保留，可以继续执行。',
    WAITING: '本轮正在等待外部事件，也可以手动继续。',
    UNVERIFIED: '本轮结果尚未验证，可以继续补充验证。',
    VERIFICATION_FAILED: '本轮验证未通过，可以继续处理。',
    REVIEW_UNAVAILABLE: '本轮核验暂不可用，可以继续处理。',
    NO_PROGRESS: '本轮未取得有效进展，可以调整方向后继续。'
  };
  return {
    text: needInput ? '需要你补充。写完发送会继续这一轮。' : messages[outcome] || '本轮尚未完成，可以继续执行。',
    label: needInput ? '继续当前任务' : '继续执行'
  };
}

export interface MessageDraftSource {
  text?: string | null;
  content?: string | null;
  attachments?: readonly import('../types/runtime.js').MessageAttachment[] | null;
}

export interface FetchedMessageDraft {
  text: string;
  files: DraftAttachment[];
  imagePositions: number[];
  failedNames: string[];
}

/**
 * 把历史消息或排队消息还原成可放进输入框的草稿：去掉内联文件标记，图片与文件都按附件芯片带回。
 * - `allowPartial = false`（默认，用于排队收回）：任意附件读取失败即抛错，确保不误删排队项。
 * - `allowPartial = true`（用于回退/编辑历史消息）：个别旧附件丢失时保留正文与其余可用附件，并回报失败文件名。
 */
export async function fetchMessageDraft(
  sessionId: string,
  entry: MessageDraftSource,
  {
    fetcher = fetch,
    allowPartial = false,
    idPrefix = 'restored'
  }: { fetcher?: typeof fetch; allowPartial?: boolean; idPrefix?: string } = {}
): Promise<FetchedMessageDraft> {
  const spoken = splitAttachmentMarkers(entry.text ?? entry.content ?? '');
  const seen = new Set<string>();
  const sources: Array<{ name: string; mimeType?: string; size?: number; url: string; dataBase64?: string }> = [];
  const pushSource = (item: { name: string; mimeType?: string; size?: number; url: string; dataBase64?: string; path?: string }) => {
    const key = item.url || item.path || (item.dataBase64 ? `${item.name}:${item.dataBase64.slice(0, 64)}` : item.name);
    if (!key || seen.has(key)) return;
    seen.add(key);
    sources.push(item);
  };

  let imageCount = 0;
  for (const item of Array.isArray(entry.attachments) ? entry.attachments : []) {
    if (!item) continue;
    const isDataUri = typeof item.dataBase64 === 'string' && item.dataBase64.startsWith('data:');
    const url = isDataUri ? '' : attachmentUrl(sessionId, item);
    if (!isDataUri && !url) continue;
    imageCount += 1;
    pushSource({
      name: item.name || '附件',
      mimeType: item.mimeType,
      size: item.size,
      url,
      path: item.path,
      dataBase64: isDataUri ? item.dataBase64 : undefined
    });
  }
  for (const file of spoken.files) {
    const url = attachmentUrl(sessionId, { name: file.name, mimeType: file.mimeType, path: file.path || '' });
    if (!url) continue;
    pushSource({
      name: file.name,
      mimeType: file.mimeType,
      url,
      path: file.path
    });
  }

  const files: DraftAttachment[] = [];
  const failedNames: string[] = [];
  for (const source of sources) {
    if (source.dataBase64) {
      const mimeType = source.mimeType || 'application/octet-stream';
      files.push({
        id: `${idPrefix}-${files.length}-${Date.now().toString(36)}-${source.name}`,
        name: source.name,
        mimeType,
        size: source.size ?? Math.round((source.dataBase64.length * 3) / 4),
        dataBase64: source.dataBase64
      });
      continue;
    }
    try {
      const response = await fetcher(source.url);
      if (!response.ok) {
        throw new Error('读取附件「' + source.name + '」失败（' + response.status + '）');
      }
      const bytes = new Uint8Array(await response.arrayBuffer());
      if (!bytes.length) {
        throw new Error('附件「' + source.name + '」内容为空');
      }
      const headerMime = typeof response.headers?.get === 'function'
        ? (response.headers.get('content-type') || '').split(';')[0].trim()
        : '';
      const mimeType = source.mimeType || headerMime || 'application/octet-stream';
      files.push({
        id: `${idPrefix}-${files.length}-${Date.now().toString(36)}-${source.name}`,
        name: source.name,
        mimeType,
        size: bytes.length,
        dataBase64: 'data:' + mimeType + ';base64,' + base64Of(bytes)
      });
    } catch (error) {
      if (!allowPartial) throw error;
      failedNames.push(source.name);
    }
  }
  return {
    text: spoken.body,
    files,
    imagePositions: Array.from({ length: imageCount }, () => Number.POSITIVE_INFINITY),
    failedNames
  };
}

/**
 * 把排队消息还原成可放进输入框的草稿：去掉内联文件标记，图片与文件都按附件芯片带回。
 * 内容通过会话附件接口读取；任何一条读取失败都抛错，调用方保留原队列。
 */
export async function fetchQueuedDraft(
  sessionId: string,
  entry: QueueEntry,
  fetcher: typeof fetch = fetch
): Promise<{ text: string; files: DraftAttachment[]; imagePositions: number[] }> {
  const result = await fetchMessageDraft(sessionId, entry, { fetcher, allowPartial: false, idPrefix: 'queued' });
  return { text: result.text, files: result.files, imagePositions: result.imagePositions };
}

function base64Of(bytes: Uint8Array): string {
  let binary = '';
  for (let index = 0; index < bytes.length; index += 0x8000) {
    binary += String.fromCharCode(...bytes.subarray(index, index + 0x8000));
  }
  return btoa(binary);
}
