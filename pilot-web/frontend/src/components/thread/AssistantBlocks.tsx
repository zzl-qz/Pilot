import { lazy, memo, Suspense, useEffect, useMemo, useRef, useState } from 'react';
import { api } from '../../api.js';
import { writeClipboard } from '../../lib/clipboard.js';
import { bookmarksChanged } from '../../lib/bookmark-sync.js';
import { errorInfo } from '../../lib/errors.js';
import { appendQuote } from '../../lib/side-chat.js';
import { formatTime } from '../../thread-utils.js';
import { extractLegacyHaltChecks, groupBlocksForDisplay, isRedundantFailureFallback, resolveTurnBlocks, type TurnDisplaySegment } from '../../lib/assistant-blocks.js';
import { ChecksSummaryCard } from './OutcomeCards.js';
import { TurnArtifactList } from './InlineArtifactCard.js';
import { useStore } from '../../store.js';
import type { AssistantBlock, ToolRow, TurnRow } from '../../types/thread.js';
import { ErrorBoundary } from '../ErrorBoundary.jsx';
import { Icon } from '../Icon.jsx';
import { MarkdownBody } from '../MarkdownBody.jsx';
import { IconActionButton, StatusPill } from '../ui/index.js';
import { AgentGroup, ThinkingBlock, ToolGroup } from './ProcessDetails.jsx';

const PlanReplyReview = lazy(() => import('./PlanReview.jsx').then((m) => ({ default: m.PlanReplyReview })));

/** 复制按钮：图标点一下变对勾、1.4 秒后复原，走跨平台双通道剪贴板。 */
export const BlockCopyButton = memo(function BlockCopyButton({ text, label = '复制这条回复' }: { text: string; label?: string }) {
  const [done, setDone] = useState(false);
  const timer = useRef<ReturnType<typeof setTimeout> | undefined>(undefined);
  useEffect(() => () => clearTimeout(timer.current), []);
  async function copy() {
    const ok = await writeClipboard(text);
    if (!ok) {
      useStore.getState().showNotice('复制失败，请手动选择文本');
      return;
    }
    setDone(true);
    clearTimeout(timer.current);
    timer.current = setTimeout(() => setDone(false), 1400);
  }
  return (
    <IconActionButton
      className={`copy-control message-action${done ? ' is-done' : ''}`}
      label={done ? '已复制' : label}
      size="sm"
      variant="ghost"
      icon={<Icon name={done ? 'check' : 'copy'} />}
      onClick={copy}
    />
  );
});

const BlockQuoteButton = memo(function BlockQuoteButton({ text, label = '引用到输入框' }: { text: string; label?: string }) {
  function quote() {
    const composer = useStore.getState().composerApi;
    if (!composer) {
      useStore.getState().showNotice('当前无法引用到输入框');
      return;
    }
    appendQuote(composer.getText, composer.appendText, text.slice(0, 4000));
    composer.focus();
  }
  return (
    <IconActionButton
      className="message-action block-quote-action"
      label={label}
      size="sm"
      variant="ghost"
      icon={<Icon name="quote" />}
      onClick={quote}
    />
  );
});

const BlockBookmarkButton = memo(function BlockBookmarkButton({ blockId, sequence }: {
  blockId?: string;
  sequence?: number;
}) {
  const sessionId = useStore((state) => state.sessionId);
  const [saved, setSaved] = useState(false);
  const [busy, setBusy] = useState(false);
  useEffect(() => { setSaved(false); }, [sessionId, blockId, sequence]);
  if (!sessionId || (!blockId && !Number.isFinite(sequence))) return null;

  async function toggleBookmark() {
    if (!sessionId || busy) return;
    setBusy(true);
    try {
      if (saved) {
        if (blockId) {
          await api.deleteBlockBookmark(sessionId, blockId);
        } else if (typeof sequence === 'number' && Number.isFinite(sequence)) {
          await api.deleteBookmark(sessionId, sequence);
        } else {
          return;
        }
        bookmarksChanged(sessionId);
        setSaved(false);
        useStore.getState().showNotice('已取消收藏');
      } else {
        if (blockId) {
          await api.saveBlockBookmark(sessionId, blockId);
        } else if (typeof sequence === 'number' && Number.isFinite(sequence)) {
          await api.saveBookmark(sessionId, sequence);
        } else {
          return;
        }
        bookmarksChanged(sessionId);
        setSaved(true);
        useStore.getState().showNotice('已收藏到书签');
      }
    } catch (failure) {
      useStore.getState().showNotice(`${saved ? '取消收藏' : '收藏'}失败：${errorInfo(failure).message}`);
    } finally {
      setBusy(false);
    }
  }

  return (
    <IconActionButton
      className={`message-action block-bookmark-action${saved ? ' is-done' : ''}`}
      label={saved ? '已收藏到书签' : '收藏这个消息块'}
      size="sm"
      variant="ghost"
      disabled={busy}
      icon={<Icon name={saved ? 'check' : 'bookmark'} />}
      onClick={toggleBookmark}
    />
  );
});

const CommentaryBlockItem = memo(function CommentaryBlockItem({ block }: { block: AssistantBlock }) {
  const text = block.text || '';
  return (
    <div
      className="turn-commentary"
      data-block-id={block.blockId}
      data-block-kind="text"
      data-block-phase="commentary"
      data-sequence={block.sequence ?? undefined}
    >
      <MarkdownBody text={text} streaming={!block.settled} />
      {block.settled && text.trim() && (
        <div className="block-micro-actions" role="group" aria-label="过程说明操作">
          <BlockCopyButton text={text} label="复制这段过程说明" />
          <BlockQuoteButton text={text} label="引用这段过程说明" />
          <BlockBookmarkButton blockId={block.blockId} sequence={block.sequence} />
        </div>
      )}
    </div>
  );
});

const FinalReplySegment = memo(function FinalReplySegment({
  segment,
  isLast,
  activeRunning,
  replyTime,
  hasPinnedPlan = false,
  hasFollowingResultChecks = false,
  showArtifacts = false,
  turnTools,
  turnRunIds
}: {
  segment: Extract<TurnDisplaySegment, { kind: 'final' }>;
  isLast: boolean;
  activeRunning: boolean;
  replyTime: string;
  hasPinnedPlan?: boolean;
  hasFollowingResultChecks?: boolean;
  showArtifacts?: boolean;
  turnTools?: readonly ToolRow[];
  turnRunIds?: readonly string[];
}) {
  const sessionId = useStore((state) => (isLast ? state.sessionId : null));
  const isPlanMode = useStore((state) => isLast && state.ui.executionMode === 'plan');
  const canRegenerate = isLast && !activeRunning && !segment.live && Boolean(segment.text);
  const showPlanReview = isPlanMode && !activeRunning && !segment.live && !hasPinnedPlan && Boolean(segment.text.trim());
  const legacySplit = useMemo(
    () => (!segment.live && segment.text ? extractLegacyHaltChecks(segment.text) : { bodyText: segment.text, checks: [] }),
    [segment.live, segment.text]
  );
  const displayText = legacySplit.bodyText;
  const legacyChecks = legacySplit.checks;
  const lastBlockIndex = segment.blocks.length - 1;
  const single = segment.blocks.length === 1;
  return (
    <article
      className={`msg msg-assistant${segment.live ? ' is-streaming' : ''}`}
      data-block-id={segment.primaryBlockId}
      data-block-kind="text"
      data-block-phase="final"
      data-sequence={segment.primarySequence ?? undefined}
    >
      <header className="conversation-reply-head">
        <span className="who">Pilot</span>
        {segment.live && (
          <StatusPill className="conversation-streaming" tone="info" size="sm" pulse role="status">
            正在输出
          </StatusPill>
        )}
      </header>
      {displayText && single && (
        <div className="bubble">
          <MarkdownBody key={segment.blocks[0].blockId} text={displayText} streaming={!segment.blocks[0].settled} />
        </div>
      )}
      {displayText && !single && (
        <div className="bubble">
          {segment.blocks.map((block, index) => {
            const blockText = !segment.live && index === lastBlockIndex && legacyChecks.length > 0
              ? extractLegacyHaltChecks(block.text || '').bodyText
              : (block.text || '');
            if (!segment.live && !blockText) return null;
            return (
              <div
                key={block.blockId}
                className="assistant-text-block"
                data-block-id={block.blockId}
                data-block-kind="text"
                data-block-phase="final"
                data-sequence={block.sequence ?? undefined}
              >
                <MarkdownBody text={blockText} streaming={!block.settled} />
              </div>
            );
          })}
        </div>
      )}
      {!hasFollowingResultChecks && legacyChecks.length > 0 && (
        <ChecksSummaryCard checks={legacyChecks} />
      )}
      {showArtifacts && (
        <TurnArtifactList tools={turnTools} runIds={turnRunIds} />
      )}
      {segment.text && (
        <footer className={`conversation-reply-foot${segment.live ? ' is-placeholder' : ''}`} aria-hidden={segment.live || undefined}>
          {!segment.live && (
            <>
              <BlockCopyButton text={segment.text} label="复制这条回复" />
              <BlockQuoteButton text={segment.text} label="引用到输入框" />
              <BlockBookmarkButton blockId={segment.primaryBlockId} sequence={segment.primarySequence} />
              {canRegenerate && (
                <IconActionButton
                  className="message-action"
                  size="sm"
                  variant="ghost"
                  label="重新生成"
                  icon={<Icon name="refresh" />}
                  onClick={() => useStore.getState().regenerate()}
                />
              )}
              {replyTime && <span className="conversation-reply-time tabular-nums">{replyTime}</span>}
            </>
          )}
        </footer>
      )}
      {showPlanReview && (
        <Suspense fallback={null}>
          <PlanReplyReview
            scopeKey={`${sessionId || 'draft'}:${segment.primaryBlockId || segment.key}`}
            text={segment.text}
            disabled={activeRunning}
          />
        </Suspense>
      )}
    </article>
  );
});

/**
 * 按块渲染一整个助手回合：块边界完全由装配层/旧会话适配器给出，
 * 渲染层不再从扁平字符串推断块，同时保留流式单块增量渲染与折叠操作组手感。
 */
export const AssistantTurnBlocks = memo(function AssistantTurnBlocks({
  row,
  isLast,
  activeRunning,
  hasPinnedPlan = false,
  hasFollowingResultChecks = false,
  hasFollowingErrorResult = false
}: {
  row: TurnRow;
  isLast: boolean;
  activeRunning: boolean;
  hasPinnedPlan?: boolean;
  hasFollowingResultChecks?: boolean;
  hasFollowingErrorResult?: boolean;
}) {
  const blocks = useMemo(() => resolveTurnBlocks(row), [row]);
  const suppressFailureFallback = hasFollowingErrorResult || activeRunning;
  const segments = useMemo(() => {
    const raw = groupBlocksForDisplay(blocks, row);
    if (!suppressFailureFallback) return raw;
    return raw.filter((seg) => !(seg.kind === 'final' && !seg.live && isRedundantFailureFallback(seg.text)));
  }, [blocks, row, suppressFailureFallback]);
  const hasAgents = Object.keys(row.agents || {}).length > 0;
  const replyAt = row.stats?.finishedAt || row.stats?.startedAt;
  const replyTime = formatTime(replyAt);

  // 把子智能体卡片放在最后一组过程块之后、最终答复之前；若没有最终答复则跟在末尾。
  const finalIndex = segments.findIndex((seg) => seg.kind === 'final');
  const lastFinalKey = [...segments].reverse().find((seg) => seg.kind === 'final')?.key;
  const beforeFinal = finalIndex >= 0 ? segments.slice(0, finalIndex) : segments;
  const afterFinal = finalIndex >= 0 ? segments.slice(finalIndex) : [];

  const renderSegment = (segment: TurnDisplaySegment) => {
    if (segment.kind === 'commentary') {
      return (
        <div key={segment.key} className="turn-commentaries">
          {segment.blocks.map((block) => (
            <CommentaryBlockItem key={block.blockId} block={block} />
          ))}
        </div>
      );
    }
    if (segment.kind === 'thinking') {
      return (
        <ErrorBoundary key={segment.key} name="思考过程">
          <div className="turn-process" data-block-id={segment.key} data-block-kind="reasoning" data-sequence={segment.sequence ?? undefined}>
            <ThinkingBlock
              thinking={{
                text: segment.text,
                live: segment.live,
                action: segment.action,
                startedAt: segment.startedAt,
                finishedAt: segment.finishedAt
              }}
            />
          </div>
        </ErrorBoundary>
      );
    }
    if (segment.kind === 'tools') {
      return (
        <ErrorBoundary key={segment.key} name="运行详情">
          <div className="turn-process" data-block-id={segment.key} data-block-kind="tool">
            <ToolGroup
              tools={segment.tools}
              steps={segment.steps}
              startedAt={segment.startedAt}
              finishedAt={segment.finishedAt}
            />
          </div>
        </ErrorBoundary>
      );
    }
    return (
      <FinalReplySegment
        key={segment.key}
        segment={segment}
        isLast={isLast}
        activeRunning={activeRunning}
        replyTime={replyTime}
        hasPinnedPlan={hasPinnedPlan}
        hasFollowingResultChecks={hasFollowingResultChecks || segment.key !== lastFinalKey}
        showArtifacts={segment.key === lastFinalKey}
        turnTools={row.tools}
        turnRunIds={row.runIds}
      />
    );
  };

  return (
    <>
      {beforeFinal.map(renderSegment)}
      {hasAgents && (
        <ErrorBoundary name="子智能体">
          <div className="turn-process">
            <AgentGroup agents={row.agents} />
          </div>
        </ErrorBoundary>
      )}
      {afterFinal.map(renderSegment)}
      {!lastFinalKey && <TurnArtifactList tools={row.tools} runIds={row.runIds} />}
    </>
  );
});
