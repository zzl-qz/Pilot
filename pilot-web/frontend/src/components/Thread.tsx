import { lazy, Suspense, useMemo } from 'react';
import type { ThreadRow, TurnRow } from '../types/thread.js';
import { duplicateResult } from '../lib/interaction.js';
import { extractLegacyHaltChecks } from '../lib/assistant-blocks.js';
import type { DisplayThreadRow } from '../lib/thread-display.js';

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
import { buildThreadDisplay } from '../lib/thread-display.js';
import { useStore } from '../store.js';
import { formatTime } from '../thread-utils.js';
import { ErrorBoundary } from './ErrorBoundary.jsx';
import { useThreadScroll, latestAnimation } from './thread/useThreadScroll.js';
import { ThreadEmptyState } from './thread/ThreadEmptyState.js';
import { RetryRow, ThreadBottomButton, ThreadLoadingSkeleton } from './thread/ThreadChrome.js';
import { LiveTurnWaiting, RowView } from './thread/TurnRowView.js';
import './conversation.css';
import './thread/thread-layout.css';
import './thread/process-narrative.css';
import './thread/markdown-prose.css';
import './thread/outcome-plan.css';

const ThreadNavigator = lazy(() => import('./ThreadNavigator.jsx'));
const PlanCard = lazy(() => import('./thread/PlanReview.jsx').then((m) => ({ default: m.PlanCard })));

/**
 * 消息流编排层：
 * - 跟手贴底、上滑解绑与元素级零漂移历史前插委托给 useThreadScroll；
 * - 空态引导、骨架/底栏、回合渲染各自高内聚拆分，流式输出仅重绘末尾活跃回合。
 */
export function Thread() {
  const rows = useStore((state) => state.thread.rows);
  const {
    history,
    eventCount,
    scrollRef,
    contentRef,
    topSentinelRef,
    isAtBottom,
    scrollToBottom,
    stopScroll,
    beforeNavigation,
    handleScroll,
    handlePointerDown,
    handleWheel,
    loadEarlierManually,
    requestLaterHistory
  } = useThreadScroll(rows);

  const display = useMemo(() => buildThreadDisplay(rows), [rows]);
  const sessionLoading = useStore((state) => state.sessionLoading);
  const running = useStore((state) => state.running);
  const returnToLatest = useStore((state) => state.returnToLatest);
  const hasPendingApprovals = useStore((state) => Object.keys(state.pendingApprovals || {}).length > 0);
  const hasPendingQuestions = useStore((state) => Object.keys(state.pendingQuestions || {}).length > 0);
  const bottomHint = hasPendingApprovals ? '等待批准' : hasPendingQuestions ? '等待选择' : running ? '有新输出' : '';
  const lastResultRow = display.rows.findLast((row) => row.type === 'result');
  const lastInteractionIndex = display.rows.findLastIndex((row) => row.type === 'turn' || row.type === 'user');
  const lastInteractionRow = lastInteractionIndex >= 0 ? display.rows[lastInteractionIndex] : null;
  const showPendingTurnPlaceholder = running && lastInteractionRow?.type === 'user';
  const hasActivePinnedPlan = Boolean(
    display.pinnedPlan && (display.pinnedPlan.items || []).some((item) => item.status !== 'completed' && item.status !== 'done')
  );

  if (sessionLoading && !rows.length && !eventCount) {
    return <ThreadLoadingSkeleton />;
  }

  if (!rows.length && !eventCount && !history.hasMore) {
    return <ThreadEmptyState />;
  }

  return (
    <div className="thread-scroll-region conversation-thread">
      <div
        className="thread"
        ref={scrollRef}
        role="region"
        aria-label="消息记录"
        tabIndex={0}
        onPointerDownCapture={handlePointerDown}
        onScroll={handleScroll}
        onWheel={handleWheel}
      >
        <div className="thread-column" ref={contentRef}>
          {history.hasMore && (
            <div ref={topSentinelRef} className="history-sentinel" role="status" aria-live="polite">
              {history.error ? (
                <RetryRow label="加载更早失败，点击重试" onClick={loadEarlierManually} />
              ) : history.loading ? (
                <span className="history-sentinel-status">正在加载更早消息…</span>
              ) : null}
            </div>
          )}
          {display.rows.map((row, index) => (
            <RowView
              key={row.key}
              row={row}
              duplicate={row.type === 'result' && duplicateResult(display.rows as ThreadRow[], index)}
              hasPrecedingReply={index > 0 && display.rows[index - 1]?.type === 'turn' && Boolean((display.rows[index - 1] as TurnRow).reply?.text)}
              hasFollowingResultChecks={hasFollowingChecks(display.rows, index)}
              hasFollowingErrorResult={row.type === 'turn' && hasFollowingNonCompletedResult(display.rows, index)}
              isLast={index >= lastInteractionIndex}
              isLastResult={Boolean(lastResultRow && row.key === lastResultRow.key)}
              hasPinnedPlan={hasActivePinnedPlan}
            />
          ))}
          {showPendingTurnPlaceholder && <LiveTurnWaiting />}
          {history.hasNewer && history.forwardError && (
            <RetryRow label="加载更新失败，点击重试" onClick={() => { void requestLaterHistory({ force: true }); }} />
          )}
        </div>
      </div>
      <ThreadBottomButton
        visible={!isAtBottom}
        hasNewer={history.hasNewer}
        hint={bottomHint}
        onJump={() => {
          if (history.hasNewer) void returnToLatest();
          else scrollToBottom({ animation: latestAnimation() });
        }}
        onReturnLatest={() => { void returnToLatest(); }}
      />
      {display.pinnedPlan && (
        <div className="thread-pinned-plan">
          <ErrorBoundary name="执行计划">
            <Suspense fallback={null}>
              <PlanCard row={display.pinnedPlan} />
            </Suspense>
          </ErrorBoundary>
        </div>
      )}
      {rows.length > 0 && (
        <ErrorBoundary name="对话导航">
          <Suspense fallback={null}>
            <ThreadNavigator
              rows={rows}
              scrollRef={scrollRef}
              contentRef={contentRef}
              stopFollowing={stopScroll}
              beforeJump={beforeNavigation}
            />
          </Suspense>
        </ErrorBoundary>
      )}
    </div>
  );
}

export { formatTime };
