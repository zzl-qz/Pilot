// 已遵守 Clean Code 规范版本：v1.0
import type { Draft } from 'immer';
import type { ApiResults, WorkbenchSnapshotPayload } from '../types/api.js';
import type { StoreState } from '../types/store.js';
import { errorInfo } from '../lib/errors.js';
import { normalizePermission } from '../lib/permission.js';
import { sortSessions } from '../lib/project/sessions.js';

export type { WorkbenchSnapshotPayload };

interface SnapshotApplyGuards {
  readonly canApplyProjects?: boolean;
  readonly canApplySessions?: boolean;
  readonly canApplySettings?: boolean;
}

function isPlainObject(value: unknown): value is Record<string, unknown> {
  return Boolean(value && typeof value === 'object' && !Array.isArray(value));
}

/**
 * 运行时严格校验聚合快照载荷结构，拒绝数组伪装对象或缺失关键字段的响应。
 *
 * @example
 * if (isValidWorkbenchSnapshot(raw)) applyWorkbenchSnapshot(draft, raw);
 */
export function isValidWorkbenchSnapshot(candidate: unknown): candidate is WorkbenchSnapshotPayload {
  if (!isPlainObject(candidate)) return false;
  const health = candidate.health;
  const hasValidHealth = isPlainObject(health) && typeof health.status === 'string';
  const hasValidSettings = candidate.settings === null || isPlainObject(candidate.settings);
  return hasValidHealth && hasValidSettings && Array.isArray(candidate.projects) && Array.isArray(candidate.sessions);
}

/**
 * 判断首屏快照请求失败是否属于旧版服务端不支持端点（仅 404/405/501 允许回退分接口，避免 429/503 重试风暴）。
 *
 * @example
 * if (isLegacySnapshotFallbackError(error)) await loadIndividually();
 */
export function isLegacySnapshotFallbackError(error: unknown): boolean {
  const { status } = errorInfo(error);
  return status === 404 || status === 405 || status === 501;
}

function applySettingsSnapshot(draft: Draft<StoreState>, settings: ApiResults['settings'] | null): void {
  draft.settingsData = settings;
  if (settings?.permissionMode) draft.permissionMode = normalizePermission(settings.permissionMode);
  if (typeof settings?.completionChecks === 'boolean') draft.completionChecks = settings.completionChecks;
  if (typeof settings?.planApprovalBeforeEdit === 'boolean') draft.planApprovalBeforeEdit = settings.planApprovalBeforeEdit;
  if (typeof settings?.sandboxEnabled === 'boolean') draft.sandboxEnabled = settings.sandboxEnabled;
  if (typeof settings?.sandboxStatus === 'string') draft.sandboxStatus = settings.sandboxStatus;
  draft.modelOptions = Array.isArray(settings?.modelOptions) ? settings.modelOptions : [];
}

/**
 * 将工作台首屏聚合快照按序号守卫安全写入 Store 切片（纯状态函数，不覆盖并发更新的新数据）。
 *
 * @example
 * applyWorkbenchSnapshot(draft, payload, { canApplyProjects: true, canApplySessions: true, canApplySettings: true });
 */
export function applyWorkbenchSnapshot(
  draft: Draft<StoreState>,
  payload: WorkbenchSnapshotPayload,
  guards: SnapshotApplyGuards = {}
): void {
  const isHealthy = payload.health.status === 'ok';
  draft.ui.connection = isHealthy ? { status: 'ok', text: '已连接' } : { status: 'error', text: '后端状态异常' };
  if (guards.canApplyProjects !== false) draft.projects = [...payload.projects];
  if (guards.canApplySettings !== false && !draft.modelSave.busy) applySettingsSnapshot(draft, payload.settings);
  if (guards.canApplySessions !== false) {
    const sortedSessions = sortSessions(payload.sessions);
    draft.sessions = sortedSessions;
    draft.ui.syncError = '';
    const currentSession = sortedSessions.find((item) => item.id === draft.sessionId);
    if (currentSession) draft.sessionTitle = currentSession.title;
  }
}
