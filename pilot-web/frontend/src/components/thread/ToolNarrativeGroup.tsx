import type React from 'react';
import { memo, useEffect, useLayoutEffect, useMemo, useRef, useState } from 'react';
import { Spinner } from '@astryxdesign/core/Spinner';
import { StatusDot } from '@astryxdesign/core/StatusDot';
import type { ToolRow as ToolView } from '../../types/thread.js';
import type { ProcessTimelineStep } from '../../lib/assistant-blocks.js';
import { useStore } from '../../store.js';
import { api } from '../../api.js';
import { writeClipboard } from '../../lib/clipboard.js';
import {
  TOOL_STATUS_TITLES,
  computeToolSpanSeconds,
  formatLatency,
  formatProcessDuration,
  parseToolDisplay,
  summarizeActiveTool,
  toolLabel
} from '../../lib/tool-meta.js';
import { formatClock } from '../../thread-utils.js';
import { Icon } from '../Icon.jsx';
import { MarkdownBody } from '../MarkdownBody.jsx';
import { ActionButton } from '../ui/index.js';
import { ProcessChevron, elapsedSeconds, useSecondTick } from './process-helpers.js';
import { ProcessKindIcon } from './ProcessKindIcon.js';
import { ProcessScrollViewport } from './ProcessScrollViewport.js';
import { LiveActivityStrip, LiveCommandTail } from './LiveActivityStrip.js';

const EXPLORE_TOOL_NAMES = new Set([
  'read_file', 'search_text', 'glob_files', 'list_dir', 'code_symbol',
  'rg_search', 'grep', 'ripgrep', 'find_files', 'workspace_overview'
]);
const INITIAL_TOOL_SEGMENTS = 40;
const TOOL_SEGMENT_STEP = 80;
/** 只有失败和等待批准会在展开组内自动露出详情；「已中断」只是收尾常态，不替用户撑开行。 */
const AUTO_REVEAL_STATUS = new Set(['error', 'wait']);

type ToolSegment =
  | { kind: 'item'; tool: ToolView }
  | { kind: 'cluster'; key: string; tools: ToolView[] }
  | { kind: 'thinking'; key: string; text: string; startedAt?: number; finishedAt?: number | null };

function isFoldableExploreTool(tool: ToolView, sessionLive: boolean): boolean {
  if (!EXPLORE_TOOL_NAMES.has(tool.name)) return false;
  const shown = tool.status === 'run' && !sessionLive ? 'interrupted' : tool.status;
  return shown === 'ok';
}

function partitionToolSegments(tools: ToolView[], sessionLive: boolean, steps?: ProcessTimelineStep[]): ToolSegment[] {
  const segments: ToolSegment[] = [];
  let buffer: ToolView[] = [];
  const flush = () => {
    if (buffer.length >= 3) {
      segments.push({ kind: 'cluster', key: `cluster:${buffer[0].callId}`, tools: buffer });
    } else {
      for (const item of buffer) segments.push({ kind: 'item', tool: item });
    }
    buffer = [];
  };
  if (steps && steps.length > 0) {
    for (const step of steps) {
      if (step.kind === 'thinking') {
        flush();
        segments.push({
          kind: 'thinking',
          key: `think:${step.key}`,
          text: step.text,
          startedAt: step.startedAt,
          finishedAt: step.finishedAt
        });
      } else if (isFoldableExploreTool(step.tool, sessionLive)) {
        buffer.push(step.tool);
      } else {
        flush();
        segments.push({ kind: 'item', tool: step.tool });
      }
    }
    flush();
    return segments;
  }
  for (const tool of tools) {
    if (isFoldableExploreTool(tool, sessionLive)) buffer.push(tool);
    else {
      flush();
      segments.push({ kind: 'item', tool });
    }
  }
  flush();
  return segments;
}

/** 「计划 1 · 命令 3 · 读取 2」：按首次出现顺序，带次数。 */
function toolCounts(tools: ToolView[]) {
  const order: string[] = [];
  const counts = new Map<string, number>();
  for (const tool of tools) {
    const label = toolLabel(tool.name);
    if (!counts.has(label)) {
      counts.set(label, 0);
      order.push(label);
    }
    counts.set(label, (counts.get(label) || 0) + 1);
  }
  return order.map((label) => `${label} ${counts.get(label)}`).join(' · ');
}

/** 只给真正的增删行着色，文件头的 +++ / --- 保持原样。 */
function diffLineKind(line: string) {
  if (line.startsWith('+') && !line.startsWith('+++')) return 'added';
  if (line.startsWith('-') && !line.startsWith('---')) return 'removed';
  return '';
}

const ExploreCluster = memo(function ExploreCluster({ tools }: { tools: ToolView[] }) {
  const threadDensity = useStore((state) => state.ui.threadDensity || 'normal');
  const [expanded, setExpanded] = useState(() => threadDensity === 'verbose');
  useEffect(() => {
    setExpanded(threadDensity === 'verbose');
  }, [threadDensity]);
  const spanSeconds = computeToolSpanSeconds(tools, false);
  const durationLabel = spanSeconds != null && spanSeconds >= 1 ? formatProcessDuration(spanSeconds) : '';
  const summaryText = toolCounts(tools);
  return (
    <div className={`tool-explore-cluster${expanded ? ' is-open' : ''}`}>
      <ActionButton
        variant="ghost"
        size="sm"
        width="100%"
        className="tool-explore-toggle"
        aria-expanded={expanded}
        label={`探索 ${tools.length} 项 ${summaryText}`}
        onClick={() => setExpanded((prev) => !prev)}
      >
        <span className="tool-explore-inner">
          <span className="tool-explore-badge">探索 {tools.length} 项</span>
          <span className="tool-explore-summary">{summaryText}</span>
          {durationLabel && <span className="tool-explore-meta tabular-nums">{durationLabel}</span>}
          <span className="tool-row-chevron" aria-hidden="true"><ProcessChevron /></span>
        </span>
      </ActionButton>
      {expanded && (
        <div className="tool-explore-items">
          {tools.map((tool) => <ToolRow key={tool.callId} tool={tool} />)}
        </div>
      )}
    </div>
  );
});

export interface ToolGroupProps {
  tools: ToolView[];
  steps?: ProcessTimelineStep[];
  startedAt?: number;
  finishedAt?: number | null;
}

function stepsEqual(a?: ProcessTimelineStep[], b?: ProcessTimelineStep[]): boolean {
  if (a === b) return true;
  if (!a || !b || a.length !== b.length) return false;
  return a.every((step, index) => {
    const other = b[index];
    if (step.kind !== other.kind || step.key !== other.key) return false;
    return step.kind === 'tool' && other.kind === 'tool'
      ? step.tool === other.tool
      : step.kind === 'thinking' && other.kind === 'thinking' && step.text === other.text;
  });
}

const ThinkingStepRow = memo(function ThinkingStepRow({
  text,
  startedAt,
  finishedAt
}: {
  text: string;
  startedAt?: number;
  finishedAt?: number | null;
}) {
  const threadDensity = useStore((state) => state.ui.threadDensity || 'normal');
  const [open, setOpen] = useState(() => threadDensity !== 'normal');
  useEffect(() => {
    setOpen(threadDensity !== 'normal');
  }, [threadDensity]);
  const preview = text.trim().split(/\r?\n/).find(Boolean) || '思考笔记';
  const sec = elapsedSeconds(startedAt, finishedAt);
  const dur = startedAt != null && finishedAt != null && sec >= 1 ? formatProcessDuration(sec) : '';
  return (
    <details
      className="process-step-thinking"
      open={open}
      onToggle={(event) => setOpen(event.currentTarget.open)}
    >
      <summary className="process-step-thinking-head">
        <Icon name="note" className="tool-row-kind-icon" />
        <span className="process-step-thinking-label">思考笔记</span>
        <span className="process-step-thinking-preview" title={preview}>{preview}</span>
        {dur && <span className="process-step-thinking-dur tabular-nums">{dur}</span>}
        <span className="tool-row-chevron" aria-hidden="true"><ProcessChevron /></span>
      </summary>
      <div className="process-step-thinking-body">{text}</div>
    </details>
  );
});

function resolveToolGroupTitle(options: {
  running: number;
  total: number;
  needsAttention: boolean;
  isPureExplore: boolean;
}): string {
  if (options.running > 0) return `${options.running} 项正在执行`;
  if (options.needsAttention) return `${options.total} 项操作`;
  if (options.isPureExplore) return `已探索工作区 · ${options.total} 项操作`;
  return `已完成 ${options.total} 项操作`;
}

function resolveToolGroupTone(running: number, failed: boolean, needsAttention: boolean): string {
  if (running > 0) return 'is-live';
  if (failed) return 'is-error';
  if (needsAttention) return 'is-attention';
  return 'is-done';
}

function renderToolSegment(seg: ReturnType<typeof partitionToolSegments>[number]) {
  if (seg.kind === 'cluster') return <ExploreCluster key={seg.key} tools={seg.tools} />;
  if (seg.kind === 'thinking') {
    return <ThinkingStepRow key={seg.key} text={seg.text} startedAt={seg.startedAt} finishedAt={seg.finishedAt} />;
  }
  return <ToolRow key={seg.tool.callId} tool={seg.tool} />;
}

/**
 * 操作组单独 memo：流式输出时只有 reply 在变，tools 与 steps 未变时直接跳过比对。
 * 默认收起为单行摘要，展开后按时间序呈现在思考笔记与操作记录，并在固定最大高度内滚动。
 */
export const ToolGroup = memo(function ToolGroup({ tools, steps, startedAt, finishedAt }: ToolGroupProps) {
  const hasActive = useMemo(() => tools.some((tool) => tool.status === 'run'), [tools]);
  const sessionLive = useStore((state) => hasActive && state.running);
  const threadDensity = useStore((state) => state.ui.threadDensity || 'normal');
  const running = useMemo(
    () => (sessionLive ? tools.filter((tool) => tool.status === 'run').length : 0),
    [sessionLive, tools],
  );
  // 会话已停时，还停在 run 的行界面上会当成中断；组头统计也要跟显示一致，别再写「正在执行」。
  const attention = useMemo(() => tools.filter((tool) => {
    const status = tool.status === 'run' && !sessionLive ? 'interrupted' : tool.status;
    return ['error', 'wait', 'interrupted'].includes(status);
  }), [tools, sessionLive]);
  const needsAttention = attention.length > 0;
  const failed = useMemo(() => attention.some((tool) => tool.status === 'error'), [attention]);
  const isPureExplore = useMemo(
    () => tools.length > 0 && tools.every((tool) => EXPLORE_TOOL_NAMES.has(tool.name)),
    [tools],
  );
  // 操作组一律收起，除非用户自己点开或切换到详细密度：滚动历史或新建回合时不自动撑开。
  const [open, setOpen] = useState(() => threadDensity === 'verbose');
  useEffect(() => {
    setOpen(threadDensity === 'verbose');
  }, [threadDensity]);
  const [attentionOnly, setAttentionOnly] = useState(false);
  const [visibleLimit, setVisibleLimit] = useState(INITIAL_TOOL_SEGMENTS);
  const detailsRef = useRef<HTMLDetailsElement>(null);
  useSecondTick(running > 0);
  const filterAttention = attentionOnly && needsAttention;
  const visibleTools = filterAttention ? attention : tools;
  const segments = useMemo(
    () => (filterAttention ? visibleTools.map((tool) => ({ kind: 'item' as const, tool })) : partitionToolSegments(visibleTools, sessionLive, steps)),
    [filterAttention, visibleTools, sessionLive, steps]
  );
  const countsLabel = useMemo(() => toolCounts(tools), [tools]);
  const toolSpan = computeToolSpanSeconds(tools, running > 0);
  const spanEnd = running > 0 ? Date.now() : finishedAt;
  const overallSpan = startedAt != null && spanEnd != null ? Math.max(0, Math.round((spanEnd - startedAt) / 1000)) : null;
  const spanSeconds = overallSpan != null ? Math.max(toolSpan ?? 0, overallSpan) : toolSpan;
  const durationLabel = spanSeconds != null && spanSeconds >= 1 ? formatProcessDuration(spanSeconds) : '';
  const activePeek = running > 0 ? summarizeActiveTool(tools) : '';
  const lastTool = tools[tools.length - 1];
  const groupTitle = resolveToolGroupTitle({
    running,
    total: tools.length,
    needsAttention,
    isPureExplore,
  });
  const groupTone = resolveToolGroupTone(running, failed, needsAttention);

  const toggleAttentionFilter = (event: React.MouseEvent<HTMLButtonElement>) => {
    event.preventDefault();
    event.stopPropagation();
    if (!open) {
      setOpen(true);
      setAttentionOnly(true);
    } else {
      setAttentionOnly((prev) => !prev);
    }
  };

  const jumpToLatest = (event: React.MouseEvent<HTMLButtonElement>) => {
    event.preventDefault();
    event.stopPropagation();
    const list = detailsRef.current?.querySelector<HTMLElement>('.tool-group-list');
    if (list) list.scrollTop = list.scrollHeight;
  };

  const hiddenSegments = !filterAttention && segments.length > visibleLimit ? segments.length - visibleLimit : 0;
  const renderedSegments = hiddenSegments > 0 ? segments.slice(-visibleLimit) : segments;
  const focusSelector = needsAttention ? '.tool-row.is-attention' : undefined;
  const activeTools = running > 0 ? tools.filter((tool) => tool.status === 'run').slice(-2) : [];

  return (
    <div className="process-live-shell">
      <details
        ref={detailsRef}
        className={`tool-group conversation-tools${running > 0 ? ' is-live' : ''}`}
        open={open}
        onToggle={(event) => setOpen(event.currentTarget.open)}
      >
        <summary className="tool-group-head" aria-expanded={open}>
          {running > 0 && !needsAttention && <Spinner size="sm" shade="subtle" aria-hidden="true" />}
          {!(running > 0 && !needsAttention) && (
            <span className={`tool-group-state-dot ${groupTone}`} aria-hidden="true" />
          )}
          <span className={`tool-group-label tabular-nums${running > 0 ? ' pilot-shimmer process-live-shimmer' : ''}`}>
            {groupTitle}
          </span>
          <span className="tool-group-count">{countsLabel}</span>
          {durationLabel && <span className="tool-group-duration tabular-nums">{durationLabel}</span>}
          {!open && activePeek && <span className="tool-group-peek" title={activePeek}>{activePeek}</span>}
          {needsAttention && (
            <ActionButton
              variant="subtle"
              size="xs"
              className="conversation-tool-attention"
              active={filterAttention}
              title={filterAttention ? '当前仅显示需留意项，点击恢复全部' : '点击仅查看需留意的操作'}
              icon={<StatusDot variant={failed ? 'error' : 'warning'} label="需要留意" aria-hidden="true" />}
              label={filterAttention ? `仅看 ${attention.length} 项` : `${attention.length} 项需留意`}
              onClick={toggleAttentionFilter}
            />
          )}
          {open && !filterAttention && tools.length >= 25 && (
            <ActionButton
              variant="ghost"
              size="xs"
              className="tool-group-jump"
              title="滚动到最近一条操作"
              label="跳到最新"
              onClick={jumpToLatest}
            />
          )}
          <span className="tool-group-chevron" aria-hidden="true"><ProcessChevron /></span>
        </summary>
        {/* 收起时不挂载内部行：只有展开后才付出正文解析、diff 高亮与 Markdown 成本。 */}
        {open && (
          <ProcessScrollViewport
            active
            className="tool-group-list"
            autoFollow={running > 0 && !needsAttention}
            followKey={`${visibleTools.length}:${lastTool?.callId ?? ''}:${lastTool?.status ?? ''}:${filterAttention ? 'attn' : 'all'}`}
            focusSelector={focusSelector}
          >
            {hiddenSegments > 0 && (
              <ActionButton
                variant="subtle"
                size="xs"
                className="tool-group-earlier"
                label={`显示更早的 ${hiddenSegments} 组记录（当前优先展示最近步骤）`}
                onClick={() => setVisibleLimit((prev) => prev + TOOL_SEGMENT_STEP)}
              />
            )}
            {renderedSegments.map((seg) => renderToolSegment(seg))}
          </ProcessScrollViewport>
        )}
      </details>
      {!open && activeTools.length > 0 && <LiveActivityStrip tools={activeTools} />}
    </div>
  );
}, (prev, next) => (
  (prev.tools === next.tools
    || (prev.tools.length === next.tools.length && prev.tools.every((item, index) => item === next.tools[index])))
  && stepsEqual(prev.steps, next.steps)
  && prev.startedAt === next.startedAt
  && prev.finishedAt === next.finishedAt
));

/**
 * 单条操作叙事行：14px 统一线性图标 + 动词短语 + 等宽目标胶囊 + 增减行/耗时；
 * 默认收起为单行，点击展开后以 1px 发丝线框呈现参数与结果。
 */
const ToolRow = memo(function ToolRow({ tool }: { tool: ToolView }) {
  const sequence = tool.detailSequence;
  const autoReveal = sequence == null && AUTO_REVEAL_STATUS.has(tool.status);
  const threadDensity = useStore((state) => state.ui.threadDensity || 'normal');
  const [open, setOpen] = useState(() => autoReveal || threadDensity === 'verbose');
  const [detail, setDetail] = useState<{ key: string; state: 'loading' | 'error' | 'ready'; body?: string }>();
  const [copied, setCopied] = useState(false);
  const [bodyFilter, setBodyFilter] = useState('');
  const [imagePreviewFailed, setImagePreviewFailed] = useState(false);
  const rowRef = useRef<HTMLDivElement>(null);
  const userToggled = useRef(false);
  const copyTimer = useRef<ReturnType<typeof setTimeout> | undefined>(undefined);

  useEffect(() => {
    setOpen(autoReveal || threadDensity === 'verbose');
  }, [autoReveal, threadDensity]);
  useEffect(() => () => clearTimeout(copyTimer.current), []);

  const sessionLive = useStore((state) => tool.status === 'run' && state.running);
  const sessionId = useStore((state) => state.sessionId);
  const sessionEpoch = useStore((state) => state.sessionEpoch);
  const historyRevision = useStore((state) => state.historyRevision);
  const detailKey = JSON.stringify([sessionId, sessionEpoch, historyRevision, sequence, tool.callId]);
  const currentDetail = detail?.key === detailKey ? detail : undefined;
  const detailBody = (sequence == null ? (tool.body || '') : (currentDetail?.body || '')).trim();

  const loadDetail = async () => {
    if (sequence == null || currentDetail?.state === 'ready' || currentDetail?.state === 'loading') return;
    setDetail({ key: detailKey, state: 'loading' });
    try {
      if (!sessionId || historyRevision == null) throw new Error('缺少历史版本');
      const result = await api.event(sessionId, sequence, historyRevision);
      const current = useStore.getState();
      if (current.sessionId !== sessionId || current.sessionEpoch !== sessionEpoch || current.historyRevision !== historyRevision) return;
      const event = result?.event;
      if (result?.historyRevision !== historyRevision || event?.sequence !== sequence || event.type !== 'tool.completed'
        || event.sessionId !== sessionId || event.payload.callId !== tool.callId) throw new Error('历史版本已变化');
      setDetail((previous) => (previous?.key === detailKey
        ? { key: detailKey, state: 'ready', body: event.payload.resultSummary || '' } : previous));
    } catch {
      setDetail((previous) => (previous?.key === detailKey ? { key: detailKey, state: 'error' } : previous));
    }
  };

  const running = tool.status === 'run' && sessionLive;
  const shownStatus = tool.status === 'run' && !sessionLive ? 'interrupted' : tool.status;
  const attention = ['error', 'wait', 'interrupted'].includes(shownStatus);
  // 协议里失败正文常带 ERROR: 前缀，界面改成「失败：」。
  const body = tool.status === 'error' && /^ERROR:\s*/i.test(detailBody)
    ? detailBody.replace(/^ERROR:\s*/i, '失败：')
    : detailBody;
  useSecondTick(running);
  const seconds = running ? elapsedSeconds(tool.startedAt, tool.finishedAt) : 0;
  const meta = formatLatency(tool.meta === '未返回结果' ? '' : (tool.meta || ''));
  const display = parseToolDisplay(currentDetail?.body == null ? tool : { ...tool, body: currentDetail.body });
  const imagePreview = tool.name === 'read_file' && /^图片\s/.test(body)
    && /\.(png|jpe?g|gif|webp)$/i.test(display.filePath) && sessionId
    ? `/api/sessions/${encodeURIComponent(sessionId)}/file/image?path=${encodeURIComponent(display.filePath)}`
    : '';
  const isWebResult = tool.name === 'web_search' || tool.name === 'web_fetch';
  const hasUnifiedDiff = /^(?:diff --git |@@ |\+\+\+ |--- )/m.test(body);
  const canOpenDiff = ['edit_file', 'write_file', 'create_file', 'apply_patch'].includes(tool.name) && Boolean(display.filePath);
  const status = TOOL_STATUS_TITLES[shownStatus] || '状态未知';
  const hasDetail = Boolean(body) || sequence != null;
  const verbLabel = toolLabel(tool.name);
  const detailLabel = display.fullTarget
    ? `${display.fullTarget}${display.lineRange ? ` ${display.lineRange}` : ''}`
    : `${verbLabel} · ${status.split('：')[0]}`;

  /* 正文按内容换渲染：网页结果走 markdown，大文本支持行内快速过滤，unified diff 逐行着色。 */
  const bodyLines = useMemo(() => (body ? body.split('\n') : []), [body]);
  const filterableBody = !isWebResult && bodyLines.length > 20;
  const trimmedFilter = bodyFilter.trim().toLowerCase();
  const filteredLines = useMemo(() => (
    filterableBody && trimmedFilter
      ? bodyLines.filter((line) => line.toLowerCase().includes(trimmedFilter))
      : bodyLines
  ), [bodyLines, filterableBody, trimmedFilter]);

  const renderBody = () => {
    if (isWebResult) return <div className="tool-web-result"><MarkdownBody text={body} /></div>;
    const shownLines = trimmedFilter ? filteredLines : bodyLines;
    if (trimmedFilter && shownLines.length === 0) {
      return <p className="tool-output-note" role="status">没有包含「{bodyFilter.trim()}」的输出行。</p>;
    }
    if (!hasUnifiedDiff) return <pre tabIndex={0}>{trimmedFilter ? shownLines.join('\n') : body}</pre>;
    return (
      <pre className="tool-output-diff" tabIndex={0}>
        {shownLines.map((line, index) => {
          const kind = diffLineKind(line);
          return <span key={index} className={kind ? `is-${kind}` : undefined}>{line || '\u200b'}{'\n'}</span>;
        })}
      </pre>
    );
  };

  /* 点击展开靠近限高视口底部的行时，只微调内部滚动列表，确保详情立即可见而不牵动外层消息流。 */
  useLayoutEffect(() => {
    if (!open || !hasDetail || !userToggled.current) return;
    userToggled.current = false;
    const row = rowRef.current;
    const container = row?.closest<HTMLElement>('.tool-group-list');
    if (!row || !container) return;
    const view = container.getBoundingClientRect();
    const box = row.getBoundingClientRect();
    if (box.bottom > view.bottom - 12) {
      const overflow = box.bottom - (view.bottom - 16);
      const maxAdvance = Math.max(0, box.top - view.top - 12);
      container.scrollTop += Math.min(overflow, maxAdvance);
    } else if (box.top < view.top + 8) { container.scrollTop -= (view.top + 12) - box.top; }
  }, [open, hasDetail]);

  const copyDetail = async () => {
    const ok = await writeClipboard(body);
    if (!ok) {
      useStore.getState().showNotice('复制失败，请手动选择文本');
      return;
    }
    setCopied(true);
    clearTimeout(copyTimer.current);
    copyTimer.current = setTimeout(() => setCopied(false), 1400);
  };

  const lineContent = (
    <span className="conversation-tool-line-inner">
      <ProcessKindIcon kind={display.kind} />
      <span className={`conversation-tool-name${running ? ' pilot-shimmer process-live-shimmer' : ''}`}>
        {verbLabel}
      </span>
      {display.primary && (
        <span className="tool-args" title={display.fullTarget || undefined}>{display.primary}</span>
      )}
      {display.lineRange && <span className="tool-line-range tabular-nums">{display.lineRange}</span>}
      {display.diff && (
        <span className="tool-diff tabular-nums" aria-label={`新增 ${display.diff.added} 行，删除 ${display.diff.removed} 行`}>
          <span className="tool-diff-add">+{display.diff.added}</span>
          <span className="tool-diff-del">-{display.diff.removed}</span>
        </span>
      )}
      {display.exitCode != null && (
        <span className="tool-exit-code tabular-nums">· 退出码 {display.exitCode}</span>
      )}
      {(running || attention) && (
        <span className={`conversation-tool-state is-${shownStatus} tabular-nums`} title={status}>
          {running ? <Spinner size="sm" shade="subtle" aria-hidden="true" /> : <Icon name="info" />}
          {running && seconds >= 3 ? formatClock(seconds) : status.split('：')[0]}
        </span>
      )}
      {meta && !running && <span className="tool-meta tabular-nums" title={meta}>{meta}</span>}
      {hasDetail && (
        <span className="tool-row-chevron" aria-hidden="true"><ProcessChevron /></span>
      )}
    </span>
  );

  return (
    <div
      ref={rowRef}
      className={`tool-row${open && hasDetail ? ' is-open' : ''}${attention ? ' is-attention' : ''}${shownStatus === 'error' ? ' is-error' : ''}${running ? ' is-running' : ''}`}
    >
      {hasDetail ? (
        <ActionButton
          variant="ghost"
          size="sm"
          width="100%"
          className="conversation-tool-line"
          aria-expanded={open}
          label={`${verbLabel} ${display.primary || ''}`.trim()}
          onClick={() => {
            userToggled.current = true;
            setOpen(!open);
            if (!open) void loadDetail();
          }}
        >
          {lineContent}
        </ActionButton>
      ) : (
        <div className="conversation-tool-line">{lineContent}</div>
      )}
      {open && hasDetail && (
        <div className="tool-body">
          {currentDetail?.state === 'loading' && <p className="tool-body-status" role="status">正在加载操作详情…</p>}
          {sequence != null && (!currentDetail || currentDetail.state === 'error') && (
            <p className="tool-body-status" role="alert">
              <span>{currentDetail ? '详情加载失败。' : '详情尚未加载。'}</span>
              <ActionButton
                variant="ghost"
                size="xs"
                className="tool-body-action"
                label={currentDetail ? '重试' : '加载'}
                onClick={() => void loadDetail()}
              />
            </p>
          )}
          {currentDetail?.state === 'ready' && !body && <p className="tool-body-status">没有操作详情。</p>}
          {body && (
            <>
              <div className="tool-body-bar">
                <span className="tool-body-target" title={detailLabel}>{detailLabel}</span>
                {filterableBody && (
                  <div className="tool-body-filter">
                    <input
                      type="search"
                      className="tool-body-filter-input"
                      value={bodyFilter}
                      aria-label="筛选操作输出行"
                      placeholder={`筛选 ${bodyLines.length} 行输出…`}
                      onChange={(event) => setBodyFilter(event.target.value)}
                    />
                    {trimmedFilter && (
                      <span className="tool-body-filter-count tabular-nums" aria-live="polite">
                        {filteredLines.length}/{bodyLines.length}
                      </span>
                    )}
                  </div>
                )}
                <div className="tool-body-actions">
                  {display.filePath && (
                    <ActionButton
                      variant="ghost"
                      size="xs"
                      className="tool-body-action"
                      label="预览文件"
                      onClick={() => useStore.getState().openPreview(display.filePath, display.startLine)}
                    />
                  )}
                  {canOpenDiff && (
                    <ActionButton
                      variant="ghost"
                      size="xs"
                      className="tool-body-action"
                      label="查看差异"
                      onClick={() => {
                        const state = useStore.getState();
                        if (tool.runId) state.setUi({ inspectorOpen: true, inspectorTab: 'changes', reviewRunId: tool.runId, changeView: display.filePath, ideMode: false });
                        else state.openPreview(display.filePath);
                      }}
                    />
                  )}
                  {tool.name === 'run_command' && tool.status === 'error' && (
                    <ActionButton
                      variant="ghost"
                      size="xs"
                      className="tool-body-action"
                      label="查看命令"
                      onClick={() => useStore.getState().setUi({ inspectorOpen: true, inspectorTab: 'commands' })}
                    />
                  )}
                  <ActionButton
                    variant="ghost"
                    size="xs"
                    className={`tool-body-action${copied ? ' is-done' : ''}`}
                    label={copied ? '已复制' : '复制'}
                    onClick={copyDetail}
                  />
                </div>
              </div>
              {imagePreview && !imagePreviewFailed && (
                <img
                  className="tool-image-preview"
                  src={imagePreview}
                  alt={`图片预览：${display.primary}`}
                  loading="lazy"
                  onError={() => setImagePreviewFailed(true)}
                />
              )}
              {imagePreviewFailed && <p className="tool-output-note" role="status">图片预览加载失败，文件可能已移动或无法读取。</p>}
              {renderBody()}
            </>
          )}
        </div>
      )}
      {running && tool.name === 'ask_user' && <p className="tool-output-note" role="status">请在下方选择卡片中回答</p>}
      {running && tool.name === 'run_command' && seconds >= 3 && (
        <LiveCommandTail seconds={seconds} />
      )}
    </div>
  );
});
