import type { SessionSummary } from '../../types/core.js';
import { samePath, sortSessions } from '../project/sessions.js';
import { safeLocalStorage, type StorageLike } from '../safe-storage.js';

export const DRAFT_AGENT_TAB_ID = '__draft__';
export const IDE_AGENT_TABS_STORAGE_KEY = 'pilot.ide.agentTabs.v1';
export const MAX_AGENT_TAB_WORKSPACES = 20;
export const MAX_AGENT_TABS_PER_WORKSPACE = 12;

interface PersistedWorkspaceTabs {
  ids: string[];
  updatedAt: number;
}

interface PersistedAgentTabsPayload {
  version: 1;
  workspaces: Record<string, PersistedWorkspaceTabs>;
}

interface CloseAgentTabResult {
  nextOpenIds: string[];
  nextActiveId: string | null;
  shouldStartNew: boolean;
}

interface FilterHistorySessionsOptions {
  scope: 'workspace' | 'all';
  workspace?: string | null;
  query?: string;
  sideChatIds?: ReadonlySet<string> | readonly string[];
  activeSessionId?: string | null;
}

/** 标准化工作区路径键：Windows 盘符/UNC 统一小写与斜杠，POSIX 保留大小写，与 samePath 语义一致。 */
export function normalizeAgentWorkspaceKey(workspace: string | null | undefined): string {
  const raw = String(workspace || '').trim().replace(/\\/g, '/');
  if (!raw) return '__default__';
  const stripped = raw.replace(/\/+$/, '') || (raw.startsWith('/') ? '/' : '');
  return /^(?:[a-z]:\/|\/\/)/i.test(raw) ? stripped.toLowerCase() : stripped;
}

function toIdSet(ids: ReadonlySet<string> | readonly string[] | null | undefined): Set<string> {
  if (!ids) return new Set();
  return ids instanceof Set ? new Set(ids) : new Set(ids);
}

function sanitizePersistedIds(ids: unknown): string[] {
  if (!Array.isArray(ids)) return [];
  const seen = new Set<string>();
  const cleaned: string[] = [];
  for (const item of ids) {
    if (typeof item !== 'string') continue;
    const trimmed = item.trim();
    if (!trimmed || trimmed === DRAFT_AGENT_TAB_ID || seen.has(trimmed)) continue;
    seen.add(trimmed);
    cleaned.push(trimmed);
  }
  return cleaned.slice(-MAX_AGENT_TABS_PER_WORKSPACE);
}

function readStoragePayload(storage: StorageLike): PersistedAgentTabsPayload {
  try {
    const raw = storage.getItem(IDE_AGENT_TABS_STORAGE_KEY);
    if (!raw) return { version: 1, workspaces: {} };
    const parsed = JSON.parse(raw) as Partial<PersistedAgentTabsPayload> | null;
    if (!parsed || typeof parsed !== 'object' || !parsed.workspaces || typeof parsed.workspaces !== 'object') {
      return { version: 1, workspaces: {} };
    }
    const workspaces: Record<string, PersistedWorkspaceTabs> = {};
    for (const [key, entry] of Object.entries(parsed.workspaces)) {
      if (!entry || typeof entry !== 'object') continue;
      const ids = sanitizePersistedIds((entry as PersistedWorkspaceTabs).ids);
      const updatedAt = Number((entry as PersistedWorkspaceTabs).updatedAt);
      workspaces[key] = {
        ids,
        updatedAt: Number.isFinite(updatedAt) ? updatedAt : 0
      };
    }
    return { version: 1, workspaces };
  } catch (error) {
    console.debug('[ide-agent-tabs-read]', error);
    return { version: 1, workspaces: {} };
  }
}

export function readAgentTabs(
  workspace: string | null | undefined,
  storage: StorageLike = safeLocalStorage()
): string[] {
  const key = normalizeAgentWorkspaceKey(workspace);
  const payload = readStoragePayload(storage);
  return payload.workspaces[key]?.ids ? [...payload.workspaces[key].ids] : [];
}

export function writeAgentTabs(
  workspace: string | null | undefined,
  openIds: readonly string[],
  storage: StorageLike = safeLocalStorage(),
  now = Date.now()
): string[] {
  const key = normalizeAgentWorkspaceKey(workspace);
  const cleaned = sanitizePersistedIds(openIds);
  try {
    const payload = readStoragePayload(storage);
    payload.workspaces[key] = { ids: cleaned, updatedAt: now };

    const entries = Object.entries(payload.workspaces);
    if (entries.length > MAX_AGENT_TAB_WORKSPACES) {
      entries.sort((a, b) => b[1].updatedAt - a[1].updatedAt);
      const kept = entries.slice(0, MAX_AGENT_TAB_WORKSPACES);
      payload.workspaces = Object.fromEntries(kept);
    }

    storage.setItem(IDE_AGENT_TABS_STORAGE_KEY, JSON.stringify(payload));
  } catch (error) {
    console.debug('[ide-agent-tabs-write]', error);
  }
  return cleaned;
}

function capTabList(ids: string[], pinnedId: string | null): string[] {
  if (ids.length <= MAX_AGENT_TABS_PER_WORKSPACE) return ids;
  const result = [...ids];
  while (result.length > MAX_AGENT_TABS_PER_WORKSPACE) {
    const dropIndex = result.findIndex((id) => id !== pinnedId);
    if (dropIndex < 0) break;
    result.splice(dropIndex, 1);
  }
  return result;
}

/**
 * 同步已打开标签与当前激活会话/草稿态：
 * - activeSessionId 未在列表中时，优先原地替换瞬态 '__draft__' 占位防闪烁与重复，否则追加；
 * - 清理已删除/已归档且非激活的失效 sessionId；
 * - 未物化草稿态（!activeSessionId && hasDraft）展示 '__draft__' 占位标签。
 */
export function syncOpenTabsWithActive(
  openIds: readonly string[],
  activeSessionId: string | null,
  hasDraft: boolean,
  validSessionIds: ReadonlySet<string> | readonly string[]
): string[] {
  const validSet = toIdSet(validSessionIds);
  const seen = new Set<string>();
  const next: string[] = [];

  for (const raw of openIds) {
    if (!raw || seen.has(raw)) continue;
    const isDraftToken = raw === DRAFT_AGENT_TAB_ID;
    const isActive = Boolean(activeSessionId && raw === activeSessionId);
    if (!isDraftToken && !isActive && !validSet.has(raw)) continue;
    seen.add(raw);
    next.push(raw);
  }

  if (activeSessionId) {
    const activeIdx = next.indexOf(activeSessionId);
    if (activeIdx >= 0) {
      const withoutDraft = next.filter((id) => id !== DRAFT_AGENT_TAB_ID);
      return capTabList(withoutDraft, activeSessionId);
    }
    const draftIdx = next.indexOf(DRAFT_AGENT_TAB_ID);
    if (draftIdx >= 0) {
      next[draftIdx] = activeSessionId;
    } else {
      next.push(activeSessionId);
    }
    return capTabList(next, activeSessionId);
  }

  if (hasDraft) {
    if (!next.includes(DRAFT_AGENT_TAB_ID)) {
      next.push(DRAFT_AGENT_TAB_ID);
    }
    return capTabList(next, DRAFT_AGENT_TAB_ID);
  }

  return capTabList(
    next.filter((id) => id !== DRAFT_AGENT_TAB_ID),
    null
  );
}

/**
 * 关闭标签（绝不删除后端会话）：
 * - 非激活标签：直接移除，激活项不变；
 * - 激活标签：优先切到右侧相邻标签，否则切到左侧相邻标签；
 * - 最后一个标签：返回 shouldStartNew: true。
 */
export function closeAgentTab(
  openIds: readonly string[],
  targetId: string,
  activeId: string | null
): CloseAgentTabResult {
  const index = openIds.indexOf(targetId);
  if (index < 0) {
    return { nextOpenIds: [...openIds], nextActiveId: activeId, shouldStartNew: false };
  }
  const nextOpenIds = openIds.filter((id) => id !== targetId);
  if (targetId !== activeId) {
    return { nextOpenIds, nextActiveId: activeId, shouldStartNew: false };
  }
  if (nextOpenIds.length === 0) {
    return { nextOpenIds: [], nextActiveId: null, shouldStartNew: true };
  }
  const nextActiveId = nextOpenIds[index] ?? nextOpenIds[index - 1] ?? null;
  return {
    nextOpenIds,
    nextActiveId,
    shouldStartNew: nextActiveId === null
  };
}

/** 历史会话浮层筛选：过滤侧聊/归档/非激活空白会话，支持当前工作区与跨工作区大小写不敏感搜索。 */
export function filterHistorySessions(
  sessions: readonly SessionSummary[],
  options: FilterHistorySessionsOptions
): SessionSummary[] {
  const sideIds = toIdSet(options.sideChatIds);
  const query = String(options.query || '').trim().toLowerCase();
  const activeId = options.activeSessionId ?? null;
  const workspace = String(options.workspace || '').trim();

  const filtered = (Array.isArray(sessions) ? sessions : []).filter((session) => {
    if (!session || !session.id) return false;
    if (sideIds.has(session.id)) return false;
    if (session.archived) return false;
    if (session.isBlank && session.id !== activeId) return false;
    if (options.scope === 'workspace' && workspace && !samePath(session.workspace, workspace)) {
      return false;
    }
    if (query) {
      const titleMatch = (session.title || '').toLowerCase().includes(query);
      const pathMatch = (session.workspace || '').toLowerCase().includes(query);
      if (!titleMatch && !pathMatch) return false;
    }
    return true;
  });

  return sortSessions(filtered);
}

/**
 * 检测当前工作区下是否存在未展示在打开标签中的后台活跃会话（运行中 / 待批准 / 待选择），
 * 用于在历史按钮上呈现轻语义提示点。
 */
export function hasBackgroundActivity(
  sessions: readonly SessionSummary[],
  openTabIds: readonly string[],
  activeId: string | null,
  workspace: string | null | undefined,
  pendingApprovalIds: ReadonlySet<string> | readonly string[],
  pendingQuestionIds: ReadonlySet<string> | readonly string[]
): boolean {
  const openSet = new Set(openTabIds);
  const approvals = toIdSet(pendingApprovalIds);
  const questions = toIdSet(pendingQuestionIds);
  const ws = String(workspace || '').trim();

  for (const session of sessions || []) {
    if (!session || !session.id || session.archived || session.isBlank) continue;
    if (session.id === activeId || openSet.has(session.id)) continue;
    if (ws && !samePath(session.workspace, ws)) continue;
    const status = String(session.status || '').trim().toLowerCase();
    if (
      status === 'running'
      || status === 'waiting_approval'
      || status === 'waiting_question'
      || approvals.has(session.id)
      || questions.has(session.id)
    ) {
      return true;
    }
  }
  return false;
}

/** 判断当前是否已处于未发送消息的空白草稿或 0 轮次 isBlank 会话，避免重复创建空白会话。 */
export function isAlreadyBlankAgentSession(state: {
  sessionId: string | null;
  draftSession: unknown;
  sessions: readonly SessionSummary[];
  threadRowsCount: number;
  hasRun: boolean;
  running: boolean;
}): boolean {
  if (state.running) return false;
  if (!state.sessionId && Boolean(state.draftSession)) return true;
  if (state.sessionId) {
    const current = state.sessions.find((item) => item.id === state.sessionId);
    if (current?.isBlank && state.threadRowsCount === 0 && !state.hasRun) return true;
  }
  return false;
}

/** 在当前工作区已打开标签中查找可复用的空白会话（未物化草稿或 isBlank 会话），避免标签条堆积多个空白标签。 */
export function findReusableBlankTabId(
  openTabIds: readonly string[],
  sessions: readonly SessionSummary[]
): string | null {
  const byId = new Map<string, SessionSummary>();
  for (const item of sessions || []) {
    if (item && item.id) byId.set(item.id, item);
  }
  for (const id of openTabIds) {
    if (id === DRAFT_AGENT_TAB_ID) return DRAFT_AGENT_TAB_ID;
    const match = byId.get(id);
    if (match && match.isBlank && !match.archived) return match.id;
  }
  return null;
}
