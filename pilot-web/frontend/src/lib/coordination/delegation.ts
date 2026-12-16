import { ApiError, apiJson, jsonBody, sessionBase } from '../../api/client.js';
import type {
  DispatchSessionDelegationInput,
  MergeSessionDelegationResult,
  SessionDelegationStatus,
  SessionDelegationView,
  SessionDelegationsPayload,
  SteerSessionDelegationResult,
  WatchdogPatrolRecord,
  WatchdogStatusPayload
} from '../../types/coordination.js';
import type { StatusPillTone } from '../../components/ui/StatusPill.js';

type JsonRequester = <T = unknown>(url: string, init?: RequestInit) => Promise<T | null>;

export interface SessionDelegationsResult extends SessionDelegationsPayload {
  unavailable?: boolean;
  error?: string;
}

const VALID_DELEGATION_STATUSES = new Set<string>([
  'PENDING', 'DISPATCHED', 'RUNNING', 'WAITING_APPROVAL', 'STALLED',
  'COMPLETED', 'FAILED', 'INTERRUPTED', 'CANCELLED'
]);

const ACTIVE_DELEGATION_STATUSES = new Set<string>([
  'PENDING', 'DISPATCHED', 'RUNNING', 'WAITING_APPROVAL', 'STALLED', 'INTERRUPTED'
]);

const DELEGATION_STATUS_LABELS: Record<string, string> = {
  PENDING: '待派发',
  DISPATCHED: '已派发',
  RUNNING: '执行中',
  WAITING_APPROVAL: '待审批',
  STALLED: '已停滞',
  COMPLETED: '已完成',
  FAILED: '已失败',
  INTERRUPTED: '已中断',
  CANCELLED: '已取消'
};

const WATCHDOG_EVENTS = new Set<string>([
  'delegation.created',
  'delegation.updated',
  'watchdog.patrol'
]);

function asRecord(value: unknown): Record<string, unknown> | null {
  return value && typeof value === 'object' && !Array.isArray(value)
    ? value as Record<string, unknown>
    : null;
}

function asString(value: unknown, fallback = ''): string {
  return typeof value === 'string' ? value : fallback;
}

function asNullableString(value: unknown): string | null {
  return typeof value === 'string' && value.length > 0 ? value : null;
}

function asNumber(value: unknown, fallback = 0): number {
  return typeof value === 'number' && Number.isFinite(value) ? value : fallback;
}

function asDelegationStatus(value: unknown): SessionDelegationStatus {
  const normalized = typeof value === 'string' ? value.trim().toUpperCase() : '';
  if (VALID_DELEGATION_STATUSES.has(normalized)) {
    return normalized as SessionDelegationStatus;
  }
  return 'PENDING';
}

export function normalizeDelegationView(payload: unknown): SessionDelegationView | null {
  const row = asRecord(payload);
  if (!row) return null;
  const id = asString(row.id).trim();
  if (!id) return null;
  return {
    id,
    masterSessionId: asString(row.masterSessionId),
    masterTitle: asNullableString(row.masterTitle),
    workerSessionId: asString(row.workerSessionId),
    workerTitle: asNullableString(row.workerTitle),
    title: asString(row.title) || id,
    objective: asString(row.objective),
    acceptanceCriteria: asNullableString(row.acceptanceCriteria),
    workspace: asString(row.workspace),
    worktreeIsolated: row.worktreeIsolated === true,
    worktreeMerged: row.worktreeMerged === true,
    mergedAt: asNullableString(row.mergedAt),
    status: asDelegationStatus(row.status),
    autoRetry: row.autoRetry === true,
    retryCount: asNumber(row.retryCount),
    maxRetries: asNumber(row.maxRetries),
    nudgeCount: asNumber(row.nudgeCount),
    maxNudges: asNumber(row.maxNudges),
    resultSummary: asNullableString(row.resultSummary),
    errorDetail: asNullableString(row.errorDetail),
    lastActivityAt: asNullableString(row.lastActivityAt),
    createdAt: asString(row.createdAt),
    updatedAt: asString(row.updatedAt),
    completedAt: asNullableString(row.completedAt)
  };
}

function normalizeDelegationList(value: unknown): SessionDelegationView[] {
  if (!Array.isArray(value)) return [];
  const out: SessionDelegationView[] = [];
  for (const item of value) {
    const normalized = normalizeDelegationView(item);
    if (normalized) out.push(normalized);
  }
  return out;
}

export function normalizeSessionDelegations(payload: unknown): SessionDelegationsPayload {
  const row = asRecord(payload);
  if (!row) return { masterDelegations: [], workerDelegations: [] };
  return {
    masterDelegations: normalizeDelegationList(row.masterDelegations),
    workerDelegations: normalizeDelegationList(row.workerDelegations)
  };
}

export function normalizePatrolRecord(payload: unknown): WatchdogPatrolRecord | null {
  const row = asRecord(payload);
  if (!row) return null;
  const timestamp = asString(row.timestamp);
  if (!timestamp && typeof row.summary !== 'string') return null;
  return {
    timestamp,
    durationMs: asNumber(row.durationMs),
    sweptClaimsAndRequests: asNumber(row.sweptClaimsAndRequests),
    deadlocksDetected: asNumber(row.deadlocksDetected),
    stalledSessionsDetected: asNumber(row.stalledSessionsDetected),
    delegationsChecked: asNumber(row.delegationsChecked),
    nudgesSent: asNumber(row.nudgesSent),
    autoRetriesTriggered: asNumber(row.autoRetriesTriggered),
    masterWakeupsTriggered: asNumber(row.masterWakeupsTriggered),
    summary: asString(row.summary)
  };
}

export function normalizeWatchdogStatus(payload: unknown): WatchdogStatusPayload | null {
  const row = asRecord(payload);
  if (!row || typeof row.enabled !== 'boolean') return null;
  const recentRaw = Array.isArray(row.recentPatrols) ? row.recentPatrols : [];
  const recentPatrols: WatchdogPatrolRecord[] = [];
  for (const item of recentRaw) {
    const record = normalizePatrolRecord(item);
    if (record) recentPatrols.push(record);
  }
  return {
    enabled: row.enabled,
    intervalMs: asNumber(row.intervalMs),
    stallTimeoutSeconds: asNumber(row.stallTimeoutSeconds),
    lastPatrolAt: asNullableString(row.lastPatrolAt),
    totalPatrols: asNumber(row.totalPatrols),
    activeDelegations: asNumber(row.activeDelegations),
    stalledDelegations: asNumber(row.stalledDelegations),
    totalNudges: asNumber(row.totalNudges),
    totalAutoRetries: asNumber(row.totalAutoRetries),
    totalMasterWakeups: asNumber(row.totalMasterWakeups),
    recentPatrols
  };
}

function isNotFoundError(error: unknown): boolean {
  if (error instanceof ApiError) return error.status === 404;
  const record = asRecord(error);
  return record?.status === 404;
}

function formatReadableError(error: unknown, fallback: string): string {
  if (isNotFoundError(error)) return '服务端尚未启用多会话委派与看门狗接口';
  if (error instanceof TypeError) return '网络连接异常，请确认服务端在线后重试';
  if (error instanceof Error && error.message.trim()) return error.message.trim();
  return fallback;
}

/** 读取当前会话的派出与收到委派列表；遇到 404 或网络异常时优雅降级返回空列表。 */
export async function fetchSessionDelegations(
  sessionId: string,
  requester: JsonRequester = apiJson
): Promise<SessionDelegationsResult> {
  const id = sessionId.trim();
  if (!id) return { masterDelegations: [], workerDelegations: [], unavailable: false, error: '' };
  try {
    const raw = await requester(`${sessionBase(id)}/delegations`, { method: 'GET' });
    return { ...normalizeSessionDelegations(raw), unavailable: false, error: '' };
  } catch (error) {
    return {
      masterDelegations: [],
      workerDelegations: [],
      unavailable: true,
      error: isNotFoundError(error) ? '' : formatReadableError(error, '读取委派任务失败')
    };
  }
}

/** 由主会话派发一个新的执行会话委派任务。 */
export async function dispatchSessionDelegation(
  sessionId: string,
  input: DispatchSessionDelegationInput,
  requester: JsonRequester = apiJson
): Promise<SessionDelegationView> {
  const id = sessionId.trim();
  if (!id) throw new Error('缺少来源会话标识');
  try {
    const raw = await requester(`${sessionBase(id)}/delegations`, jsonBody('POST', input));
    const normalized = normalizeDelegationView(raw);
    if (!normalized) throw new Error('派发委派响应无法识别');
    return normalized;
  } catch (error) {
    throw new Error(formatReadableError(error, '派发委派任务失败'));
  }
}

/** 向活跃执行会话发送纠偏指令（Steer）。 */
export async function steerSessionDelegation(
  sessionId: string,
  delegationId: string,
  message: string,
  requester: JsonRequester = apiJson
): Promise<SteerSessionDelegationResult> {
  const sid = sessionId.trim();
  const did = delegationId.trim();
  const text = message.trim();
  if (!sid || !did) throw new Error('缺少会话或委派任务标识');
  if (!text) throw new Error('请填写纠偏说明');
  try {
    const url = `${sessionBase(sid)}/delegations/${encodeURIComponent(did)}/steer`;
    const raw = await requester(url, jsonBody('POST', { message: text }));
    const row = asRecord(raw);
    const delegation = normalizeDelegationView(row?.delegation);
    if (!row || !delegation) throw new Error('纠偏响应无法识别');
    return { delivered: row.delivered === true, delegation };
  } catch (error) {
    throw new Error(formatReadableError(error, '发送纠偏指令失败'));
  }
}

/** 取消一条活跃的委派任务。 */
export async function cancelSessionDelegation(
  sessionId: string,
  delegationId: string,
  reason?: string,
  requester: JsonRequester = apiJson
): Promise<SessionDelegationView> {
  const sid = sessionId.trim();
  const did = delegationId.trim();
  if (!sid || !did) throw new Error('缺少会话或委派任务标识');
  const trimmedReason = reason?.trim();
  const body = trimmedReason ? { reason: trimmedReason } : {};
  try {
    const url = `${sessionBase(sid)}/delegations/${encodeURIComponent(did)}/cancel`;
    const raw = await requester(url, jsonBody('POST', body));
    const delegation = normalizeDelegationView(raw);
    if (!delegation) throw new Error('取消委派响应无法识别');
    return delegation;
  } catch (error) {
    throw new Error(formatReadableError(error, '取消委派任务失败'));
  }
}

export function normalizeMergeDelegationResult(payload: unknown): MergeSessionDelegationResult | null {
  const row = asRecord(payload);
  if (!row || typeof row.merged !== 'boolean') return null;
  const delegation = normalizeDelegationView(row.delegation);
  if (!delegation) return null;
  const conflictFiles = Array.isArray(row.conflictFiles)
    ? row.conflictFiles
      .filter((item): item is string => typeof item === 'string')
      .map((item) => item.trim())
      .filter(Boolean)
    : [];
  return {
    merged: row.merged,
    branch: asString(row.branch).trim(),
    targetBranch: asString(row.targetBranch).trim(),
    summary: asString(row.summary).trim(),
    conflictFiles,
    delegation
  };
}

/** 合并已完成的独立 Worktree 子会话分支回目标分支；冲突时原样返回 conflictFiles 供人工处理。 */
export async function mergeSessionDelegation(
  sessionId: string,
  delegationId: string,
  requester: JsonRequester = apiJson
): Promise<MergeSessionDelegationResult> {
  const sid = sessionId.trim();
  const did = delegationId.trim();
  if (!sid || !did) throw new Error('缺少会话或委派任务标识');
  try {
    const url = `${sessionBase(sid)}/delegations/${encodeURIComponent(did)}/merge`;
    const raw = await requester(url, jsonBody('POST', {}));
    const result = normalizeMergeDelegationResult(raw);
    if (!result) throw new Error('合并分支响应无法识别');
    return result;
  } catch (error) {
    throw new Error(formatReadableError(error, '合并工作树分支失败'));
  }
}

export function canMergeDelegation(
  item: Pick<SessionDelegationView, 'status' | 'worktreeIsolated' | 'worktreeMerged'>,
  role: 'master' | 'worker'
): boolean {
  return role === 'master'
    && item.status === 'COMPLETED'
    && item.worktreeIsolated === true
    && item.worktreeMerged !== true;
}

/** 读取全局看门狗巡检状态；遇到 404 或网络异常时优雅降级返回 null。 */
export async function fetchWatchdogStatus(
  requester: JsonRequester = apiJson
): Promise<WatchdogStatusPayload | null> {
  try {
    const raw = await requester('/api/coordination/watchdog/status', { method: 'GET' });
    return normalizeWatchdogStatus(raw);
  } catch {
    return null;
  }
}

/** 立即触发一次全局看门狗巡检并返回最新巡检记录。 */
export async function triggerWatchdogPatrol(
  requester: JsonRequester = apiJson
): Promise<WatchdogPatrolRecord> {
  try {
    const raw = await requester('/api/coordination/watchdog/patrol', jsonBody('POST', {}));
    const record = normalizePatrolRecord(raw);
    if (!record) throw new Error('巡检响应无法识别');
    return record;
  } catch (error) {
    throw new Error(formatReadableError(error, '立即巡检失败'));
  }
}

export function isActiveDelegation(status: string | undefined | null): boolean {
  const key = String(status || '').trim().toUpperCase();
  return ACTIVE_DELEGATION_STATUSES.has(key);
}

export function delegationStatusLabel(status: string | undefined | null): string {
  const key = String(status || '').trim().toUpperCase();
  return (key && DELEGATION_STATUS_LABELS[key]) || status || '未知';
}

export function delegationStatusTone(status: string | undefined | null): StatusPillTone {
  const key = String(status || '').trim().toUpperCase();
  if (key === 'RUNNING' || key === 'DISPATCHED') return 'info';
  if (key === 'COMPLETED') return 'ok';
  if (key === 'WAITING_APPROVAL' || key === 'STALLED') return 'warn';
  if (key === 'FAILED' || key === 'INTERRUPTED') return 'danger';
  return 'neutral';
}

export function formatWatchdogInterval(intervalMs: number): string {
  if (!Number.isFinite(intervalMs) || intervalMs <= 0) return '未配置';
  if (intervalMs < 60_000) return `${Math.max(1, Math.round(intervalMs / 1000))} 秒`;
  if (intervalMs < 3_600_000) return `${Math.round(intervalMs / 60_000)} 分钟`;
  const hours = (intervalMs / 3_600_000).toFixed(1).replace(/\.0$/, '');
  return `${hours} 小时`;
}

export function isDelegationOrWatchdogEvent(type: string | undefined | null): boolean {
  return Boolean(type && WATCHDOG_EVENTS.has(type));
}
