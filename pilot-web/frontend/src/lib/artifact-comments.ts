import { errorInfo } from './errors.js';
import { isImeComposing } from './ime-guard.js';
import { platformModifier } from './interaction.js';
import type { ApiResults } from '../types/api.js';
import type { ComposerBridge, StoreState } from '../types/store.js';

type CommentItem = ApiResults['artifactComments'][number];
type CommentDisplayStatus = 'open' | 'resolved' | 'submitted';
type CommentStatusOverride = 'open' | 'resolved';

const STATUS_STORAGE_PREFIX = 'pilot.artifact.comment-status:';
const LEGACY_RESOLVED_PREFIX = 'pilot.artifact.resolved:';
const BLOCK_SELECTOR = 'h1, h2, h3, h4, h5, h6, p, li, tr, blockquote, pre, td, th';
const HEADING_SELECTOR = 'h1, h2, h3, h4, h5, h6';

export interface ArtifactCommentProductMeta {
  title?: string | null;
  kind?: string | null;
  filename?: string | null;
}

/** 跨平台批注提交快捷键提示（macOS 显示 ⌘+Enter，Windows/Linux 显示 Ctrl+Enter）。 */
export function formatCommentSubmitShortcut(
  nav?: { platform?: string; userAgentData?: { platform?: string } }
): string {
  return platformModifier(nav) === '⌘' ? '⌘+Enter' : 'Ctrl+Enter';
}

/** 查找指定会话当前待处理的计划审批（兼容当前会话与全局挂起列表）。 */
export function findPendingPlanApproval(
  state: Pick<StoreState, 'sessionId' | 'pendingApprovals' | 'globalPendingApprovals'>,
  session: string
): { callId: string; busy: boolean } | null {
  if (state.sessionId === session) {
    for (const item of Object.values(state.pendingApprovals || {})) {
      const name = item.name || (item as { tool?: string }).tool || '';
      if (name === 'request_plan_approval' && item.callId) {
        return { callId: item.callId, busy: Boolean(item.busy) };
      }
    }
  }
  const globalMatch = (state.globalPendingApprovals || []).find(
    (item) => item.sessionId === session && item.toolName === 'request_plan_approval' && item.callId
  );
  return globalMatch ? { callId: globalMatch.callId, busy: false } : null;
}

function commentKindLabel(kind: string | null | undefined): string {
  if (kind === 'implementation_plan' || kind === 'plan') return '实施计划';
  if (kind === 'walkthrough') return '走查文档';
  if (kind === 'task_list') return '任务清单';
  return '交付成果';
}

function normalizeSearchText(value: string): string {
  return value.replace(/\s+/g, ' ').trim().toLowerCase();
}

/** 从位置标注中提取 1-based 行号（支持「第 42 行」「行 42」「L42」「line 42」「file:42」），不误命中「第 2 节」。 */
export function parseCommentLineNumber(anchor: string | null | undefined): number | null {
  const raw = String(anchor || '').trim();
  if (!raw) return null;
  const patterns = [
    /第\s*(\d+)\s*行/,
    /(?:^|[\s/，,；;（(])行\s*[:：#]?\s*(\d+)\b/,
    /\bline\s*[:：#]?\s*(\d+)\b/i,
    /(?:^|[\s/，,；;（(])L(\d+)(?:\s*[-~–]\s*L?\d+)?(?=$|[\s/，,；;）)])/i,
    /:(\d+)(?:\s*[-~–]\s*\d+)?$/
  ];
  for (const pattern of patterns) {
    const match = pattern.exec(raw);
    if (match) {
      const parsed = Number.parseInt(match[1], 10);
      if (Number.isInteger(parsed) && parsed > 0) return parsed;
    }
  }
  return null;
}

/** 跨平台 Cmd/Ctrl+Enter 提交批注守卫：严格排除 IME 组合态、AltGr 与 Shift+Enter。 */
export function shouldSubmitCommentOnKeyDown(
  event: {
    key?: string;
    metaKey?: boolean;
    ctrlKey?: boolean;
    altKey?: boolean;
    shiftKey?: boolean;
    isComposing?: boolean;
    keyCode?: number;
    nativeEvent?: { isComposing?: boolean; keyCode?: number };
    getModifierState?: (key: 'AltGraph') => boolean;
  } | null | undefined,
  composing = false
): boolean {
  if (!event || event.key !== 'Enter') return false;
  if (composing || isImeComposing(event)) return false;
  if (event.altKey || event.shiftKey || event.getModifierState?.('AltGraph')) return false;
  return Boolean(event.metaKey || event.ctrlKey);
}

function statusStorageKey(session: string, productId: string): string {
  return `${STATUS_STORAGE_PREFIX}${session}:${productId}`;
}

/** 读取指定产物批注的本地状态覆盖表（支持「已解决」与重新打开为「未处理」）。 */
export function readCommentStatusOverrides(
  session: string,
  productId: string
): Record<string, CommentStatusOverride> {
  if (!session || !productId || typeof globalThis.localStorage === 'undefined') return {};
  try {
    const raw = globalThis.localStorage.getItem(statusStorageKey(session, productId));
    if (raw) {
      const parsed: unknown = JSON.parse(raw);
      if (parsed && typeof parsed === 'object' && !Array.isArray(parsed)) {
        const out: Record<string, CommentStatusOverride> = {};
        for (const [id, status] of Object.entries(parsed)) {
          if (id && (status === 'open' || status === 'resolved')) out[id] = status;
        }
        return out;
      }
    }
    const legacy = globalThis.localStorage.getItem(`${LEGACY_RESOLVED_PREFIX}${session}:${productId}`);
    if (!legacy) return {};
    const parsedLegacy: unknown = JSON.parse(legacy);
    if (!Array.isArray(parsedLegacy)) return {};
    const migrated: Record<string, CommentStatusOverride> = {};
    for (const item of parsedLegacy) {
      if (typeof item === 'string' && item) migrated[item] = 'resolved';
    }
    return migrated;
  } catch (err) {
    void err;
    return {};
  }
}

/** 持久化指定产物的批注本地状态覆盖表。 */
export function writeCommentStatusOverrides(
  session: string,
  productId: string,
  overrides: Readonly<Record<string, CommentStatusOverride>>
): void {
  if (!session || !productId || typeof globalThis.localStorage === 'undefined') return;
  try {
    const key = statusStorageKey(session, productId);
    const entries = Object.entries(overrides).filter(([, status]) => status === 'open' || status === 'resolved');
    if (entries.length === 0) globalThis.localStorage.removeItem(key);
    else globalThis.localStorage.setItem(key, JSON.stringify(Object.fromEntries(entries)));
  } catch (err) {
    void err;
  }
}

/** 计算单条批注的展示状态：优先响应用户的未处理/已解决切换，其次沿用后端状态。 */
export function resolveCommentDisplayStatus(
  comment: Pick<CommentItem, 'id' | 'status'>,
  overrides: Readonly<Record<string, CommentStatusOverride>>
): CommentDisplayStatus {
  const override = overrides[comment.id];
  if (override === 'resolved') return 'resolved';
  if (override === 'open') return 'open';
  if (comment.status === 'resolved') return 'resolved';
  if (comment.status === 'submitted') return 'submitted';
  return 'open';
}

/** 在预览容器内按划选节点推断章节标题或源码行号作为默认位置标注。 */
export function inferSelectionAnchor(container: HTMLElement | null, selection: Selection | null): string {
  if (!container || !selection || selection.rangeCount === 0 || selection.isCollapsed) return '';
  const anchorNode = selection.anchorNode;
  if (!anchorNode || !container.contains(anchorNode)) return '';
  const originEl = anchorNode.nodeType === 1 ? (anchorNode as Element) : anchorNode.parentElement;
  if (!originEl) return '';

  const pre = originEl.closest('pre');
  if (pre && container.contains(pre)) {
    const range = selection.getRangeAt(0);
    const prefixRange = document.createRange();
    prefixRange.selectNodeContents(pre);
    prefixRange.setEnd(range.startContainer, range.startOffset);
    const line = prefixRange.toString().split('\n').length;
    if (line > 0) return `第 ${line} 行`;
  }

  const headings = Array.from(container.querySelectorAll<HTMLElement>(HEADING_SELECTOR));
  let matchedHeading = '';
  for (const heading of headings) {
    if (heading.contains(originEl) || heading === originEl) {
      matchedHeading = (heading.textContent || '').replace(/\s+/g, ' ').trim();
      break;
    }
    const relation = heading.compareDocumentPosition(originEl);
    if (relation & Node.DOCUMENT_POSITION_FOLLOWING) {
      matchedHeading = (heading.textContent || '').replace(/\s+/g, ' ').trim();
    }
  }
  return matchedHeading.slice(0, 80);
}

function findDeepestTextMatch(elements: readonly HTMLElement[], needle: string): HTMLElement | null {
  let best: HTMLElement | null = null;
  let bestLen = Number.POSITIVE_INFINITY;
  for (const element of elements) {
    const text = normalizeSearchText(element.textContent || '');
    if (!text || !text.includes(needle)) continue;
    if (text.length < bestLen) {
      best = element;
      bestLen = text.length;
    }
  }
  return best;
}

function anchorCandidates(anchor: string): string[] {
  const full = normalizeSearchText(anchor);
  if (!full) return [];
  const parts = anchor
    .split(/[/|·—–]/)
    .map((part) => normalizeSearchText(part))
    .filter((part) => part.length >= 2 && part !== full && !/^(?:第\s*\d+\s*行|l\d+|line\s*\d+)$/i.test(part));
  return [full, ...parts];
}

/** 在产物预览 DOM 中定位批注对应的原文段落、章节标题或源码行。 */
export function locateCommentInPreview(
  container: HTMLElement | null,
  comment: Pick<CommentItem, 'anchor' | 'quote'>
): { element: HTMLElement; line: number | null; matchedBy: 'quote' | 'anchor' | 'line' } | null {
  if (!container) return null;
  const blocks = Array.from(container.querySelectorAll<HTMLElement>(BLOCK_SELECTOR));
  const normalizedQuote = normalizeSearchText(comment.quote || '');
  if (normalizedQuote) {
    const snippet = normalizedQuote.length > 48 ? normalizedQuote.slice(0, 48) : normalizedQuote;
    const matched = findDeepestTextMatch(blocks, normalizedQuote) ?? findDeepestTextMatch(blocks, snippet);
    if (matched) return { element: matched, line: parseCommentLineNumber(comment.anchor), matchedBy: 'quote' };
  }

  const line = parseCommentLineNumber(comment.anchor);
  const candidates = anchorCandidates(String(comment.anchor || ''));
  if (candidates.length > 0) {
    const headings = Array.from(container.querySelectorAll<HTMLElement>(HEADING_SELECTOR));
    for (const candidate of candidates) {
      const headingMatch = findDeepestTextMatch(headings, candidate);
      if (headingMatch) return { element: headingMatch, line, matchedBy: 'anchor' };
    }
    for (const candidate of candidates) {
      const blockMatch = findDeepestTextMatch(blocks, candidate);
      if (blockMatch) return { element: blockMatch, line, matchedBy: 'anchor' };
    }
  }

  if (line !== null) {
    const pre = container.querySelector<HTMLElement>('pre');
    if (pre) return { element: pre, line, matchedBy: 'line' };
  }
  return null;
}

/** 滚动并短暂高亮定位到的原文元素，双帧等待展开布局落稳并尊重减弱动态效果偏好。 */
export function scrollAndHighlightCommentTarget(
  match: { element: HTMLElement; line: number | null; matchedBy: 'quote' | 'anchor' | 'line' },
  previousEl: HTMLElement | null,
  onClearTimer: () => void,
  onScheduleClear: (callback: () => void) => void
): HTMLElement {
  const reduced = typeof window !== 'undefined' && window.matchMedia?.('(prefers-reduced-motion: reduce)').matches;
  previousEl?.classList.remove('is-comment-located');
  onClearTimer();
  match.element.classList.add('is-comment-located');
  requestAnimationFrame(() => {
    requestAnimationFrame(() => {
      match.element.scrollIntoView({ behavior: reduced ? 'auto' : 'smooth', block: 'center' });
      if (match.matchedBy === 'line' && match.line && match.element.tagName === 'PRE') {
        const totalLines = Math.max(1, (match.element.textContent || '').split('\n').length);
        const ratio = Math.max(0, Math.min(1, (match.line - 1) / totalLines));
        match.element.scrollTop = Math.round(match.element.scrollHeight * ratio);
      }
    });
  });
  onScheduleClear(() => {
    match.element.classList.remove('is-comment-located');
  });
  return match.element;
}

/** 在真正投递前先汇编结构化批注修订指令，确保空列表安全且多行意见缩进清晰。 */
export function buildArtifactCommentsPrompt(
  comments: readonly Pick<CommentItem, 'anchor' | 'quote' | 'body'>[],
  productMeta?: ArtifactCommentProductMeta | null
): string {
  const valid = comments.filter((item) => String(item.body || '').trim().length > 0);
  if (!valid.length) return '';
  const title = String(productMeta?.title || '').trim() || '当前产物';
  const kind = commentKindLabel(productMeta?.kind);
  const filename = String(productMeta?.filename || '').trim();
  const filePart = filename ? `，文件：${filename}` : '';
  const lines = [
    `请根据我对产物《${title}》（类型：${kind}${filePart}）的以下 ${valid.length} 条评审评论吸收修改并继续推进：`,
    ''
  ];
  valid.forEach((item, index) => {
    const anchor = String(item.anchor || '').trim();
    const prefix = anchor ? `【位置：${anchor}】` : '';
    const bodyLines = String(item.body || '').trim().split(/\r?\n/);
    lines.push(`${index + 1}. ${prefix}${bodyLines[0]}`);
    for (let i = 1; i < bodyLines.length; i += 1) {
      lines.push(`   ${bodyLines[i]}`);
    }
    const quote = String(item.quote || '').replace(/\r?\n/g, ' ').replace(/\s+/g, ' ').trim();
    if (quote) lines.push(`   > 原文摘录：${quote}`);
  });
  lines.push('', '请在修改并验证完成后，同步更新对应计划或走查产物并说明改动要点。');
  return lines.join('\n').trim();
}

/** 将未解决批注组装成结构化修订指令并填入对话输入框（重复点击自动去重）。 */
export function fillArtifactCommentsToComposer({
  comments,
  productMeta,
  composerApi
}: {
  comments: readonly Pick<CommentItem, 'anchor' | 'quote' | 'body'>[];
  productMeta?: ArtifactCommentProductMeta | null;
  composerApi: Pick<ComposerBridge, 'getText' | 'setText' | 'appendText' | 'focus'> | null | undefined;
}): { filled: boolean; count: number; prompt: string; deduplicated: boolean } {
  const valid = comments.filter((item) => String(item.body || '').trim().length > 0);
  const prompt = buildArtifactCommentsPrompt(valid, productMeta);
  if (!prompt || !composerApi) return { filled: false, count: 0, prompt: '', deduplicated: false };
  const current = composerApi.getText().trim();
  if (current.includes(prompt)) {
    composerApi.focus();
    return { filled: true, count: valid.length, prompt, deduplicated: true };
  }
  if (!current) composerApi.setText(prompt);
  else composerApi.appendText(`\n\n${prompt}`);
  composerApi.focus();
  return { filled: true, count: valid.length, prompt, deduplicated: false };
}

/** 投递待提交批注：若有挂起计划审批则直连驳回该审批，否则发往对话输入；仅在投递成功后才回调持久化标记 submitted。 */
export async function deliverArtifactComments({
  session,
  currentSessionId,
  pendingPlanCallId,
  comments,
  productMeta,
  resolveApproval,
  submitInput,
  markSubmitted
}: {
  session: string;
  currentSessionId: string | null;
  pendingPlanCallId: string | null;
  comments: readonly Pick<CommentItem, 'anchor' | 'quote' | 'body'>[];
  productMeta?: ArtifactCommentProductMeta | null;
  resolveApproval: (callId: string, approved: boolean, sessionId?: string, reason?: string) => Promise<boolean>;
  submitInput: (text: string) => Promise<boolean>;
  markSubmitted?: () => Promise<{ count?: number } | null | undefined>;
}): Promise<{ delivered: boolean; count: number; viaPlanApproval: boolean; markError?: string }> {
  const valid = comments.filter((item) => String(item.body || '').trim().length > 0);
  const prompt = buildArtifactCommentsPrompt(valid, productMeta);
  const viaPlanApproval = Boolean(pendingPlanCallId);
  if (!prompt) return { delivered: false, count: 0, viaPlanApproval };
  const delivered = pendingPlanCallId
    ? await resolveApproval(pendingPlanCallId, false, currentSessionId === session ? undefined : session, prompt)
    : await submitInput(prompt);
  if (!delivered) return { delivered: false, count: 0, viaPlanApproval };
  if (!markSubmitted) return { delivered: true, count: valid.length, viaPlanApproval };
  try {
    const res = await markSubmitted();
    return { delivered: true, count: res?.count ?? valid.length, viaPlanApproval };
  } catch (err) {
    return {
      delivered: true,
      count: valid.length,
      viaPlanApproval,
      markError: errorInfo(err).message || '请刷新重试'
    };
  }
}
