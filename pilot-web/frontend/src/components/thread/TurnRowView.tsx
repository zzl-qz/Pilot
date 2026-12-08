import { lazy, memo, Suspense, useState } from 'react';
import type { RunUsage, TurnRow } from '../../types/thread.js';
import type { RequestReport } from '../../types/runtime.js';
import type { CompactionGroupRow, DisplayThreadRow } from '../../lib/thread-display.js';
import { cacheRatio, formatCache, totalCost } from '../../lib/request-usage.js';
import { formatClock, formatCount } from '../../thread-utils.js';
import { useStore } from '../../store.js';
import { ErrorBoundary } from '../ErrorBoundary.jsx';
import { UserMessage } from './UserMessageRow.js';
import { AssistantTurnBlocks } from './AssistantBlocks.js';
import { ResultCard } from './OutcomeCards.js';
import { ProcessChevron, elapsedSeconds, isSummaryClick, useSecondTick } from './process-helpers.js';

const RequestList = lazy(() => import('../RequestUsage.jsx').then((m) => ({ default: m.RequestList })));

export const RowView = memo(function RowView({
  row,
  isLast,
  duplicate,
  hasPrecedingReply = false,
  hasFollowingResultChecks = false,
  isLastResult = false,
  hasPinnedPlan = false
}: {
  row: DisplayThreadRow;
  isLast: boolean;
  duplicate: boolean;
  hasPrecedingReply?: boolean;
  hasFollowingResultChecks?: boolean;
  isLastResult?: boolean;
  hasPinnedPlan?: boolean;
}) {
  switch (row.type) {
    case 'user':
      return <UserMessage row={row} />;
    case 'turn':
      return <Turn row={row} isLast={isLast} hasPinnedPlan={hasPinnedPlan} hasFollowingResultChecks={hasFollowingResultChecks} />;
    case 'compaction-group':
      return <CompactionGroupCard row={row} />;
    case 'result':
      return (
        <ErrorBoundary name="运行结果">
          <ResultCard
            row={row}
            duplicate={duplicate}
            hasPrecedingReply={hasPrecedingReply}
            hasFollowingResultChecks={hasFollowingResultChecks}
            isLastResult={isLastResult}
          />
        </ErrorBoundary>
      );
    default:
      return null;
  }
});

const Turn = memo(function Turn({ row, isLast, hasPinnedPlan = false, hasFollowingResultChecks = false }: {
  row: TurnRow;
  isLast: boolean;
  hasPinnedPlan?: boolean;
  hasFollowingResultChecks?: boolean;
}) {
  // 历史回合不订阅全局 running，避免每次启停新任务都重绘整页历史消息。
  const activeRunning = useStore((state) => isLast && state.running);
  const agentCount = Object.keys(row.agents || {}).length;
  return (
    <div
      className={`turn-shell${row.reply.live || (isLast && activeRunning) ? ' is-live' : ''}`}
      data-row-key={row.key}
      data-run={row.runIds?.join(',') || undefined}
    >
      <AssistantTurnBlocks
        row={row}
        isLast={isLast}
        activeRunning={activeRunning}
        hasPinnedPlan={hasPinnedPlan}
        hasFollowingResultChecks={hasFollowingResultChecks}
      />
      <TurnStats stats={row.stats} reports={row.requests} agentCount={agentCount} />
    </div>
  );
});

const TurnStats = memo(function TurnStats({ stats, reports, agentCount }: {
  stats: RunUsage | null;
  reports?: RequestReport[];
  agentCount: number;
}) {
  const statsRunId = stats?.runId || null;
  const live = useStore((state) => Boolean(state.running && state.runId && (!statsRunId || statsRunId === state.runId)));
  const runStartedAt = useStore((state) => (live ? state.runStartedAt : 0));
  const showTurnStats = useStore((state) => Boolean(state.ui.showTurnStats));
  const [open, setOpen] = useState(false);
  useSecondTick(live);
  if (!stats) return null;

  const clockStart = live && runStartedAt
    ? Math.min(stats.startedAt || runStartedAt, runStartedAt)
    : stats.startedAt;
  const elapsed = !clockStart
    ? null
    : live
      ? elapsedSeconds(clockStart, null)
      : stats.finishedAt ? elapsedSeconds(clockStart, stats.finishedAt) : null;
  const elapsedLabel = elapsed == null ? '' : formatClock(elapsed);
  // 没有模型实测用量时是估算值，加 ≈
  const mark = stats.exact === false ? '≈' : '';
  const limit = Number(stats.contextLimit) || 0;
  const used = Number(stats.contextTokens) || 0;
  const ratio = limit > 0 ? used / limit : 0;
  const contextTone = ratio >= 0.92 ? ' is-critical' : ratio >= 0.8 ? ' is-warn' : '';
  const cacheLabel = formatCache(stats.details);
  const cacheSeen = cacheRatio(stats.details) != null;
  const priced = stats.details?.pricedRequests ?? 0;
  const requests = stats.details?.requests ?? stats.modelRequests ?? 0;

  let priceNote: string;
  if (!stats.details) {
    priceNote = '这是较早的记录，未包含缓存与单价明细。';
  } else if (priced === 0) {
    priceNote = '当前模型端点未返回计费单价，Token 与缓存统计正常可用。';
  } else {
    const incomplete = priced < requests ? '，合计不完整' : '';
    priceNote = `含压缩与子代理。可计价 ${priced}/${requests} 次${incomplete}。`;
  }

  return (
    <details
      className={`turn-stats-detail${!showTurnStats && !live ? ' is-quiet' : ''}`}
      onToggle={(event) => setOpen(event.currentTarget.open)}
    >
      <summary className="tabular-nums">
        <span>{elapsedLabel ? `${elapsedLabel} · ` : ''}用量详情</span>
        {cacheSeen && (
          <span
            className="turn-cache tabular-nums"
            title={`本轮累计命中缓存 ${formatCount(stats.cachedInputTokens)} / 总输入 ${formatCount(stats.inputTokens)}`}
          >
            缓存命中 {cacheLabel}
          </span>
        )}
        <span className="process-chevron" aria-hidden="true"><ProcessChevron /></span>
      </summary>
      <div className="turn-stats tabular-nums">
        {elapsedLabel && <span className="turn-stat"><span>耗时</span><b>{elapsedLabel}</b></span>}
        <span className="turn-stat"><span>模型请求</span><b>{stats.modelRequests == null ? '—' : `${stats.modelRequests} 次`}</b></span>
        {agentCount > 0 && <span className="turn-stat"><span>子智能体</span><b>{agentCount} 个</b></span>}
        <span className="turn-stat" title={String(stats.inputTokens ?? '')}><span>输入</span><b>{mark}{formatCount(stats.inputTokens)}</b></span>
        <span className="turn-stat" title={String(stats.outputTokens ?? '')}><span>输出</span><b>{mark}{formatCount(stats.outputTokens)}</b></span>
        <span className="turn-stat" title={`命中缓存 ${formatCount(stats.cachedInputTokens)} / 总输入 ${formatCount(stats.inputTokens)}`}>
          <span>缓存命中</span><b>{cacheLabel}</b>
        </span>
        <span className={`turn-stat is-context${contextTone}`} title={`当前上下文 ${used} / 有效输入预算 ${limit}（已扣除输出预留与安全余量）`}>
          <span>上下文</span><b>{formatCount(stats.contextTokens)}</b>
        </span>
        <span className="turn-stat"><span>费用估算</span><b>{priced > 0 ? totalCost(stats.details) : '未返回'}</b></span>
        <span className="turn-stat-note">{priceNote}</span>
      </div>
      {open && (reports?.length || 0) > 0 && (
        <ErrorBoundary name="请求用量">
          <Suspense fallback={null}>
            <RequestList reports={reports} />
          </Suspense>
        </ErrorBoundary>
      )}
    </details>
  );
});

function CompactionGroupCard({ row }: { row: CompactionGroupRow }) {
  const count = row.items.length;
  const latest = row.items[count - 1];
  const totalMessages = row.items.reduce((sum, item) => sum + (item.coveredMessages || 0), 0);
  const [open, setOpen] = useState(false);
  return (
    <details
      className="ctx-card is-divider"
      data-row-key={row.key}
      open={open}
      onClick={(event) => { if (isSummaryClick(event)) setOpen(!open); }}
    >
      <summary className="ctx-head">
        <span className="ctx-line" aria-hidden="true" />
        <span className="ctx-pill">
          {count > 1 ? `较早上下文已自动整理（${count} 次）` : '较早上下文已自动整理'}
          <span className="process-chevron" aria-hidden="true"><ProcessChevron /></span>
        </span>
        <span className="ctx-line" aria-hidden="true" />
      </summary>
      {open && (
        <div className="ctx-panel">
          <p className="ctx-note tabular-nums">
            共整理 {totalMessages} 条较早消息{count > 1 ? `（最近一次：${latest.charactersBefore} → ${latest.charactersAfter} 字符）` : `（${latest.charactersBefore} → ${latest.charactersAfter} 字符）`}。
          </p>
          <pre className="ctx-body">{latest.summary}</pre>
        </div>
      )}
    </details>
  );
}
