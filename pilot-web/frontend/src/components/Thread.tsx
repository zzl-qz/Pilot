import { lazy, memo, Suspense, useCallback, useMemo } from 'react';
import { useStore } from '../store.js';
import { formatTime } from '../thread-utils.js';
import { ErrorBoundary } from './ErrorBoundary.jsx';
import { TurnOutputsStrip } from './TurnOutputsStrip.js';
import { useThreadScroll, latestAnimation } from './thread/useThreadScroll.js';
import { ThreadEmptyState } from './thread/ThreadEmptyState.js';
import { RetryRow, ThreadBottomButton, ThreadLoadingSkeleton } from './thread/ThreadChrome.js';
import { LiveTurnWaiting, RowView } from './thread/TurnRowView.js';
import { buildThreadViewModel, type ThreadRowEntry } from './thread/thread-view-model.js';
import './conversation.css';
import './thread/thread-layout.css';
import './thread/process-narrative.css';
import './thread/markdown-prose.css';
import './thread/outcome-plan.css';

const ThreadRowList = memo(function ThreadRowList({
  entries,
  hasPinnedPlan,
}: {
  entries: readonly ThreadRowEntry[];
  hasPinnedPlan: boolean;
}) {
  return (
    <>
      {entries.map((entry) => (
        <RowView
          key={entry.row.key}
          row={entry.row}
          duplicate={entry.duplicate}
          hasPrecedingReply={entry.hasPrecedingReply}
          hasFollowingResultChecks={entry.hasFollowingResultChecks}
          hasFollowingErrorResult={entry.hasFollowingErrorResult}
          isLast={entry.isLast}
          isLastResult={entry.isLastResult}
          hasPinnedPlan={hasPinnedPlan}
        />
      ))}
    </>
  );
});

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
    handleTouchStart,
    handleTouchMove,
    handleTouchEnd,
    handleKeyDown,
    loadEarlierManually,
    requestLaterHistory
  } = useThreadScroll(rows);

  const threadView = useMemo(() => buildThreadViewModel(rows), [rows]);

  const sessionLoading = useStore((state) => state.sessionLoading);
  const running = useStore((state) => state.running);
  const returnToLatest = useStore((state) => state.returnToLatest);
  const hasPendingApprovals = useStore((state) => Object.keys(state.pendingApprovals || {}).length > 0);
  const hasPendingQuestions = useStore((state) => Object.keys(state.pendingQuestions || {}).length > 0);
  let bottomHint = '';
  if (hasPendingApprovals) bottomHint = '等待批准';
  else if (hasPendingQuestions) bottomHint = '等待选择';
  else if (running) bottomHint = '有新输出';

  const showPendingTurnPlaceholder = running && threadView.lastInteractionRow?.type === 'user';

  const handleBottomJump = useCallback(() => {
    if (history.hasNewer) void returnToLatest();
    else scrollToBottom({ animation: latestAnimation() });
  }, [history.hasNewer, returnToLatest, scrollToBottom]);

  const handleReturnLatest = useCallback(() => {
    void returnToLatest();
  }, [returnToLatest]);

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
        onTouchStart={handleTouchStart}
        onTouchMove={handleTouchMove}
        onTouchEnd={handleTouchEnd}
        onTouchCancel={handleTouchEnd}
        onKeyDown={handleKeyDown}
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
          <ThreadRowList entries={threadView.entries} hasPinnedPlan={threadView.hasActivePinnedPlan} />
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
        onJump={handleBottomJump}
        onReturnLatest={handleReturnLatest}
      />
      <div className="thread-footer-dock">
        {threadView.pinnedPlan && (
          <div className="thread-pinned-plan">
            <ErrorBoundary name="执行计划">
              <Suspense fallback={null}>
                <PlanCard row={threadView.pinnedPlan} />
              </Suspense>
            </ErrorBoundary>
          </div>
        )}
        <ErrorBoundary name="本轮产出">
          <TurnOutputsStrip hasPinnedPlan={Boolean(threadView.pinnedPlan)} />
        </ErrorBoundary>
      </div>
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
