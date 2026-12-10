// 已遵守 Clean Code 规范版本：v1.0
import type { Draft } from 'immer';
import type { ApiResults, SessionSnapshotPayload } from '../types/api.js';
import type { StoreState } from '../types/store.js';
import type { PlanItem } from '../types/thread.js';
import { planInOpenSegment } from '../thread-reducer.js';
import { normalizeQueue } from '../lib/queue.js';

export type { SessionSnapshotPayload };

/**
 * 将队列响应同步至会话状态切片（纯状态函数，零网络与 DOM 依赖）。
 *
 * @example
 * applyQueueSnapshot(draft, queueResponse);
 */
export function applyQueueSnapshot(draft: Draft<StoreState>, data: ApiResults['queue'] | null | undefined): void {
  const normalized = normalizeQueue(data);
  draft.queue = normalized.texts;
  draft.queueEntries = normalized.rows;
  draft.queueRevision = data?.revision || null;
  draft.queueHeld = Boolean(data?.held);
  draft.queueWaitingReason = data?.waitingReason || '';
}

/**
 * 将计划条目同步至会话根状态与当前对话流中的计划卡片行（纯状态函数）。
 *
 * @example
 * applyPlanSnapshot(draft, planItems);
 */
export function applyPlanSnapshot(draft: Draft<StoreState>, items: readonly PlanItem[]): void {
  const planList = [...items];
  if (planList.length > 0) {
    const existing = planInOpenSegment(draft.thread.rows);
    if (existing) {
      existing.items = planList;
    } else if (!draft.thread.rows.some((row) => row.type === 'user')) {
      draft.thread.rows.push({
        key: `plan:live:${draft.thread.cursor}`,
        type: 'plan',
        items: planList,
        start: draft.thread.cursor,
        end: draft.thread.cursor
      });
    }
  }
  draft.planItems = planList;
}

/**
 * 将后端聚合快照一次性写入会话 Store 切片与对话计划行，避免切换会话时并发瀑布拉取 6 个接口。
 *
 * @example
 * applySessionSnapshot(draft, snapshotPayload);
 */
export function applySessionSnapshot(draft: Draft<StoreState>, snapshot: SessionSnapshotPayload): void {
  if (Array.isArray(snapshot.plan)) applyPlanSnapshot(draft, snapshot.plan);
  if (snapshot.queue) applyQueueSnapshot(draft, snapshot.queue);
  if (snapshot.task !== undefined && !draft.taskDirty) draft.task = snapshot.task ?? null;
  if (snapshot.context !== undefined) draft.contextStatus = snapshot.context ?? null;
  if (snapshot.activeRunId && !draft.running) {
    draft.runId = snapshot.activeRunId;
    draft.running = true;
  }
}
