import type { PlanRow, ThreadRow, TurnRow } from '../../types/thread.js';
import { duplicateResult } from '../../lib/interaction.js';
import { extractLegacyHaltChecks } from '../../lib/assistant-blocks.js';
import { buildThreadDisplay, type DisplayThreadRow } from '../../lib/thread-display.js';

export interface ThreadRowEntry {
  row: DisplayThreadRow;
  duplicate: boolean;
  hasPrecedingReply: boolean;
  hasFollowingResultChecks: boolean;
  hasFollowingErrorResult: boolean;
  isLast: boolean;
  isLastResult: boolean;
}

interface ThreadViewModel {
  pinnedPlan: PlanRow | null;
  entries: ThreadRowEntry[];
  lastInteractionRow: DisplayThreadRow | null;
  hasActivePinnedPlan: boolean;
}

function rowHasChecks(row: DisplayThreadRow): boolean {
  if (row.type !== 'result' || row.continued) return false;
  return Boolean(row.checks?.length) || extractLegacyHaltChecks(row.detail || '').checks.length > 0;
}

function hasFollowingChecks(rows: readonly DisplayThreadRow[], index: number): boolean {
  for (let i = index + 1; i < rows.length; i += 1) {
    const candidate = rows[i];
    if (candidate.type === 'user') break;
    if (rowHasChecks(candidate)) return true;
  }
  return false;
}

/** 紧随其后的同轮结果卡是否为非正常完成（如运行失败 / 中止），用于消除原始错误兜底正文与错误卡的双重刷屏。 */
function hasFollowingNonCompletedResult(rows: readonly DisplayThreadRow[], index: number): boolean {
  for (let i = index + 1; i < rows.length; i += 1) {
    const candidate = rows[i];
    if (candidate.type === 'user') break;
    if (candidate.type === 'result' && !candidate.continued && candidate.outcome !== 'COMPLETED') {
      return true;
    }
  }
  return false;
}

export function buildThreadViewModel(rows: readonly ThreadRow[]): ThreadViewModel {
  const display = buildThreadDisplay(rows as ThreadRow[]);
  const lastResultRow = display.rows.findLast((row) => row.type === 'result');
  const lastInteractionIndex = display.rows.findLastIndex((row) => row.type === 'turn' || row.type === 'user');
  const lastInteractionRow = lastInteractionIndex >= 0 ? display.rows[lastInteractionIndex] : null;
  const hasActivePinnedPlan = Boolean(
    display.pinnedPlan && (display.pinnedPlan.items || []).some((item) => item.status !== 'completed' && item.status !== 'done'),
  );
  const entries: ThreadRowEntry[] = display.rows.map((row, index) => ({
    row,
    duplicate: row.type === 'result' && duplicateResult(display.rows as ThreadRow[], index),
    hasPrecedingReply:
      index > 0
      && display.rows[index - 1]?.type === 'turn'
      && Boolean((display.rows[index - 1] as TurnRow).reply?.text),
    hasFollowingResultChecks: hasFollowingChecks(display.rows, index),
    hasFollowingErrorResult: row.type === 'turn' && hasFollowingNonCompletedResult(display.rows, index),
    isLast: index >= lastInteractionIndex,
    isLastResult: Boolean(lastResultRow && row.key === lastResultRow.key),
  }));
  return {
    pinnedPlan: display.pinnedPlan,
    entries,
    lastInteractionRow,
    hasActivePinnedPlan,
  };
}
