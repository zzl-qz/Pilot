import { apiJson, sessionBase } from '../../api/client.js';
import type { E2eReportPayload } from '../../types/coordination.js';

type JsonRequester = <T = unknown>(url: string, init?: RequestInit) => Promise<T | null>;

function asRecord(value: unknown): Record<string, unknown> | null {
  return value && typeof value === 'object' && !Array.isArray(value)
    ? value as Record<string, unknown>
    : null;
}

function asNonNegativeInt(value: unknown): number {
  return typeof value === 'number' && Number.isFinite(value) && value >= 0 ? Math.floor(value) : 0;
}

export function unavailableE2eReport(sessionId = ''): E2eReportPayload {
  return {
    available: false,
    sessionId,
    passed: false,
    passedCount: 0,
    failedCount: 0,
    totalCount: 0,
    updatedAt: null,
    markdown: ''
  };
}

/** 规范化 GET /api/sessions/{sessionId}/e2e-report 载荷；缺省或异常形态回落为不可用。 */
export function normalizeE2eReport(payload: unknown, fallbackSessionId = ''): E2eReportPayload {
  const row = asRecord(payload);
  if (!row || row.available !== true) {
    return unavailableE2eReport(
      typeof row?.sessionId === 'string' && row.sessionId.trim() ? row.sessionId.trim() : fallbackSessionId
    );
  }
  const passedCount = asNonNegativeInt(row.passedCount);
  const failedCount = asNonNegativeInt(row.failedCount);
  const rawTotal = asNonNegativeInt(row.totalCount);
  const totalCount = rawTotal >= passedCount + failedCount ? rawTotal : passedCount + failedCount;
  return {
    available: true,
    sessionId: typeof row.sessionId === 'string' && row.sessionId.trim() ? row.sessionId.trim() : fallbackSessionId,
    passed: row.passed === true,
    passedCount,
    failedCount,
    totalCount,
    updatedAt: typeof row.updatedAt === 'string' && row.updatedAt.trim() ? row.updatedAt.trim() : null,
    markdown: typeof row.markdown === 'string' ? row.markdown : ''
  };
}

/**
 * 读取指定会话的 E2E 验收报告；遇到 404 或网络异常时优雅降级为 available: false，不向上抛错。
 */
export async function fetchSessionE2eReport(
  sessionId: string,
  requester: JsonRequester = apiJson
): Promise<E2eReportPayload> {
  const id = sessionId.trim();
  if (!id) return unavailableE2eReport('');
  try {
    const raw = await requester(`${sessionBase(id)}/e2e-report`, { method: 'GET' });
    return normalizeE2eReport(raw, id);
  } catch {
    return unavailableE2eReport(id);
  }
}
