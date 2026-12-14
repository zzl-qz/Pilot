import { memo, useCallback, useEffect, useMemo, useRef, useState, type ReactNode } from 'react';
import { DropdownMenu, type DropdownMenuItemData } from '@astryxdesign/core/DropdownMenu';
import type { ChangeFile, DiffFile, DiffLine } from '../../../types/core.js';
import { api } from '../../../api.js';
import { useStore } from '../../../store.js';
import { splitPath } from '../../../lib/changes.js';
import { reviewQuote } from '../../../lib/interaction.js';
import { hasDiffTruncation, parseDiff } from '../../../lib/diff.js';
import { supportsAnchoredLayers } from '../../../lib/theme.js';
import {
  buildSplitDiffRows,
  buildWordDiffMap,
  extractHunkPatch,
  type SplitDiffRow,
  type WordSegment,
} from '../../../lib/word-diff.js';
import {
  detectCodeLanguage,
  mergeTokensWithWordDiff,
  tokenizeCodeLines,
} from '../../../lib/code-highlight.js';
import { safeLocalStorage } from '../../../lib/safe-storage.js';
import { Icon } from '../../Icon.jsx';
import { ActionButton } from '../../ui/ActionButton.js';
import { EmptyState } from '../../ui/EmptyState.js';
import { IconActionButton } from '../../ui/IconActionButton.js';
import { StatusPill } from '../../ui/StatusPill.js';
import { formatSelectedRangeLabel } from '../diff-format.js';
import { DiffReviewFeedback } from './DiffReviewFeedback.jsx';
import { DiffHunkLabel } from './DiffHunkLabel.jsx';
import {
  buildVisibleDiffEntries,
  computeDiffWindow,
  DIFF_WINDOW_THRESHOLD,
} from './diff-window.js';
import { useMeasuredRowHeights } from './use-measured-row-heights.js';
import { type QueuedDiffComment } from './MultiFileDiffView.js';
import { DIFF_LINE_LIMIT, executeHunkAction, lineStat, type ReviewReport } from './shared.jsx';
/**
 * 轻量级差异行号格按钮（Wave 1 高密度虚拟格例外）：
 * 单文件最多渲染 4,000 行（分栏模式最高 8,000 格），避免为每行挂载 Astryx Button 的 15+ hooks 与 live region，
 * 同时保留 `button.n` 选择器与键盘/ARIA 语义契约。
 */ function DiffLineGutterButton({
  className,
  label,
  selected,
  lineNumber,
  onClick,
}: {
  className: string;
  label: string;
  selected: boolean;
  lineNumber: number | string | undefined;
  onClick: (shiftKey: boolean) => void;
}) {
  return (
    <button
      type="button"
      className={className}
      aria-label={label}
      aria-description="点击行号添加批注，按住 Shift 多选"
      aria-pressed={selected}
      title="点击行号添加批注 · Shift + 点击多选"
      onClick={(event) => onClick(event.shiftKey)}
    >
      {' '}
      {lineNumber}
    </button>
  );
}
const LINE_SIGN_CHAR: Record<string, string> = {
  add: '+',
  del: '−',
};

const DiffLinesBody = memo(function DiffLinesBody({
  diffMode,
  lines,
  splitRows,
  renderedCodeLines,
  selStart,
  selEnd,
  canDiscardHunk,
  busy,
  acceptingHunk,
  discardingHunk,
  collapsedHunks,
  scrollTop,
  viewportHeight,
  rowHeights,
  onToggleHunkCollapse,
  onSelectLine,
  onAcceptHunk,
  onDiscardHunk,
}: {
  diffMode: 'unified' | 'split';
  lines: DiffLine[];
  splitRows: SplitDiffRow[];
  renderedCodeLines: ReactNode[];
  selStart: number;
  selEnd: number;
  canDiscardHunk: boolean;
  busy: boolean;
  acceptingHunk: number | null;
  discardingHunk: number | null;
  collapsedHunks: Readonly<Record<number, boolean>>;
  scrollTop: number;
  viewportHeight: number;
  rowHeights: ReadonlyMap<number, number>;
  onToggleHunkCollapse: (hunkIndex: number) => void;
  onSelectLine: (lineIndex: number, shiftKey: boolean) => void;
  onAcceptHunk?: (hunkIndex: number) => void | Promise<void>;
  onDiscardHunk: (hunkIndex: number) => void | Promise<void>;
}) {
  const isLineSelected = (lineIndex: number | null | undefined) =>
    lineIndex != null && selStart >= 0 && lineIndex >= selStart && lineIndex <= selEnd;
  const hunkBusy = acceptingHunk != null || discardingHunk != null;
  const renderHunkActions = (hunkIndex: number) =>
    canDiscardHunk && (
      <span className="diff-hunk-actions">
        {' '}
        {onAcceptHunk && (
          <ActionButton
            size="xs"
            variant="ghost"
            className="diff-hunk-accept"
            label={acceptingHunk === hunkIndex ? '接受中…' : '接受'}
            title="接受并暂存这一改动块"
            disabled={busy || hunkBusy}
            onClick={() => onAcceptHunk(hunkIndex)}
          />
        )}
        <ActionButton
          size="xs"
          variant="ghost"
          className="diff-hunk-reject diff-hunk-undo"
          label={discardingHunk === hunkIndex ? '拒绝中…' : '拒绝'}
          title="拒绝并还原这一改动块"
          disabled={busy || hunkBusy}
          onClick={() => onDiscardHunk(hunkIndex)}
        />{' '}
      </span>
    );

  const visibleSplitEntries = useMemo(
    () =>
      diffMode === 'split'
        ? buildVisibleDiffEntries(
            splitRows,
            (row) => row.kind === 'hunk',
            collapsedHunks,
            (row) => (row.kind === 'hunk' ? row.index : -1),
          )
        : [],
    [diffMode, splitRows, collapsedHunks],
  );

  const visibleUnifiedEntries = useMemo(
    () =>
      diffMode === 'unified'
        ? buildVisibleDiffEntries(lines, (line) => line.kind === 'hunk', collapsedHunks)
        : [],
    [diffMode, lines, collapsedHunks],
  );

  if (diffMode === 'split') {
    const windowRange = computeDiffWindow({
      total: visibleSplitEntries.length,
      scrollTop,
      viewportHeight,
      rowHeights,
    });
    const windowedEntries = visibleSplitEntries.slice(windowRange.start, windowRange.end);
    return (
      <div
        className="diff-split-table"
        role="region"
        aria-label="左右分栏差异"
        data-windowed={windowRange.virtualized ? 'true' : undefined}
      >
        {windowRange.topSpacerPx > 0 && (
          <div className="diff-window-spacer" style={{ height: windowRange.topSpacerPx }} aria-hidden="true" />
        )}
        {windowedEntries.map((entry, offset) => {
          const row = entry.item;
          if (row.kind === 'hunk') {
            return (
              <div
                key={`hunk:${row.index}`}
                className="diff-line is-hunk diff-split-hunk"
                data-diff-row={windowRange.start + offset}
              >
                {' '}
                <span className="n" aria-hidden="true" />{' '}
                <div className="diff-code diff-hunk-slot" title={row.text}>
                  <DiffHunkLabel
                    rawText={row.text}
                    hunkIndex={row.index}
                    collapsed={Boolean(collapsedHunks[row.index])}
                    hiddenCount={entry.hiddenCount}
                    onToggleCollapse={onToggleHunkCollapse}
                  />
                </div>{' '}
                {renderHunkActions(row.index)}
              </div>
            );
          }
          const leftSelected = isLineSelected(row.leftIndex);
          const rightSelected = isLineSelected(row.rightIndex);
          return (
            <div
              key={`split:${entry.sourceIndex}`}
              className="diff-split-row"
              data-diff-row={windowRange.start + offset}
            >
              {' '}
              <div
                className={`diff-line diff-split-cell ${
                  row.left ? `is-${row.left.kind}` : 'is-empty'
                }${leftSelected ? ' is-selected' : ''}`}
              >
                {' '}
                {row.left && row.leftIndex != null ? (
                  <>
                    {' '}
                    <DiffLineGutterButton
                      className="n is-old"
                      label={`选择原文件第 ${row.left.old} 行`}
                      selected={leftSelected}
                      lineNumber={row.left.old}
                      onClick={(shiftKey) => onSelectLine(row.leftIndex!, shiftKey)}
                    />{' '}
                    <span className="diff-sign" aria-hidden="true">
                      {row.left.kind === 'del' ? '−' : ''}
                    </span>{' '}
                    <code className="diff-code">
                      {renderedCodeLines[row.leftIndex] ?? row.left.text}
                    </code>{' '}
                  </>
                ) : (
                  <>
                    <span className="n" />
                    <span className="diff-sign" aria-hidden="true" />
                    <code className="diff-code" />
                  </>
                )}
              </div>{' '}
              <div
                className={`diff-line diff-split-cell ${
                  row.right ? `is-${row.right.kind}` : 'is-empty'
                }${rightSelected ? ' is-selected' : ''}`}
              >
                {' '}
                {row.right && row.rightIndex != null ? (
                  <>
                    {' '}
                    <DiffLineGutterButton
                      className="n"
                      label={`选择现文件第 ${row.right.next} 行`}
                      selected={rightSelected}
                      lineNumber={row.right.next}
                      onClick={(shiftKey) => onSelectLine(row.rightIndex!, shiftKey)}
                    />{' '}
                    <span className="diff-sign" aria-hidden="true">
                      {row.right.kind === 'add' ? '+' : ''}
                    </span>{' '}
                    <code className="diff-code">
                      {renderedCodeLines[row.rightIndex] ?? row.right.text}
                    </code>{' '}
                  </>
                ) : (
                  <>
                    <span className="n" />
                    <span className="diff-sign" aria-hidden="true" />
                    <code className="diff-code" />
                  </>
                )}
              </div>{' '}
            </div>
          );
        })}
        {windowRange.bottomSpacerPx > 0 && (
          <div className="diff-window-spacer" style={{ height: windowRange.bottomSpacerPx }} aria-hidden="true" />
        )}
      </div>
    );
  }

  const windowRange = computeDiffWindow({
    total: visibleUnifiedEntries.length,
    scrollTop,
    viewportHeight,
    rowHeights,
  });
  const windowedEntries = visibleUnifiedEntries.slice(windowRange.start, windowRange.end);
  return (
    <div
      className="diff-unified-table"
      role="region"
      aria-label="统一差异"
      data-windowed={windowRange.virtualized ? 'true' : undefined}
    >
      {windowRange.topSpacerPx > 0 && (
        <div className="diff-window-spacer" style={{ height: windowRange.topSpacerPx }} aria-hidden="true" />
      )}
      {windowedEntries.map((entry, offset) => {
        const line = entry.item;
        const lineIndex = entry.sourceIndex;
        const lineSelected = isLineSelected(lineIndex);
        const sign = LINE_SIGN_CHAR[line.kind] || '';
        const targetArea = line.kind === 'del' ? '原文件' : '现文件';
        const targetNo = line.kind === 'del' ? line.old : line.next;
        return (
          <div
            key={lineIndex}
            className={`diff-line is-${line.kind}${lineSelected ? ' is-selected' : ''}`}
            data-diff-row={windowRange.start + offset}
          >
            {' '}
            {line.kind === 'hunk' ? (
              <span className="n" aria-hidden="true" />
            ) : (
              <DiffLineGutterButton
                className={`n${line.kind === 'del' ? ' is-old' : ''}`}
                label={`选择${targetArea}第 ${targetNo} 行`}
                selected={lineSelected}
                lineNumber={targetNo}
                onClick={(shiftKey) => onSelectLine(lineIndex, shiftKey)}
              />
            )}
            {line.kind !== 'hunk' && (
              <span className="diff-sign" aria-hidden="true">
                {sign}
              </span>
            )}
            {line.kind === 'hunk' ? (
              <div className="diff-code diff-hunk-slot" title={line.text}>
                <DiffHunkLabel
                  rawText={line.text}
                  hunkIndex={lineIndex}
                  collapsed={Boolean(collapsedHunks[lineIndex])}
                  hiddenCount={entry.hiddenCount}
                  onToggleCollapse={onToggleHunkCollapse}
                />
              </div>
            ) : (
              <code className="diff-code">
                {renderedCodeLines[lineIndex] ?? line.text}
              </code>
            )}
            {' '}
            {line.kind === 'hunk' && renderHunkActions(lineIndex)}
          </div>
        );
      })}
      {windowRange.bottomSpacerPx > 0 && (
        <div className="diff-window-spacer" style={{ height: windowRange.bottomSpacerPx }} aria-hidden="true" />
      )}
    </div>
  );
});
export interface DiffViewProps {
  report: ReviewReport | null;
  scoped: boolean;
  path: string;
  change?: ChangeFile;
  preParsedFile?: DiffFile;
  preParsedTruncated?: boolean;
  prevPath: string | null;
  nextPath: string | null;
  index: number;
  total: number;
  diffMode: 'unified' | 'split';
  reviewed: boolean;
  onToggleReviewed: (path: string) => void;
  canUndo: boolean;
  busy: boolean;
  onUndo: (path: string, isUntracked: boolean) => void | Promise<boolean>;
  onClose: () => void;
  onQueueComment?: (comment: QueuedDiffComment) => void;
  queuedComments?: QueuedDiffComment[];
  onSubmitQueuedComments?: (extraComment?: QueuedDiffComment) => Promise<boolean>;
}
export const DiffView = memo(function DiffView({
  report,
  scoped,
  path,
  change,
  preParsedFile,
  preParsedTruncated = false,
  prevPath,
  nextPath,
  index,
  total,
  diffMode,
  reviewed,
  onToggleReviewed,
  canUndo,
  busy,
  onUndo,
  onClose,
  onQueueComment,
  queuedComments = [],
  onSubmitQueuedComments,
}: DiffViewProps) {
  const sessionId = useStore((state) => state.sessionId);
  const untracked = change?.status === '??';
  const anchored = supportsAnchoredLayers();
  /*
   * 后端把整份补丁放在 report.diff 里，files 每项只有状态与增删行。
   * 整份补丁有 200k 字符上限：改动一多，后面的文件在补丁里根本没有内容，
   * 这时按需再取一次单文件补丁，既不把正文当 diff 展示，也不用一次拉全仓库。
   */ const { summaryFile, summaryTruncated } = useMemo(() => {
    if (!scoped)
      return {
        summaryFile: preParsedFile,
        summaryTruncated: preParsedTruncated,
      };
    const summary = change?.diff;
    const parsed = parseDiff(summary);
    return {
      summaryFile: parsed[0],
      summaryTruncated: hasDiffTruncation(summary ?? undefined),
    };
  }, [scoped, change?.diff, preParsedFile, preParsedTruncated]);
  const [confirming, setConfirming] = useState(false);
  const [moreOpen, setMoreOpen] = useState(false);
  const [fileCollapsed, setFileCollapsed] = useState(false);
  const [collapsedHunks, setCollapsedHunks] = useState<Record<number, boolean>>({});
  const diffContainerRef = useRef<HTMLDivElement | null>(null);
  const scrollRafRef = useRef<number | null>(null);
  const [scrollMetrics, setScrollMetrics] = useState({ scrollTop: 0, viewportHeight: 640 });
  const [diffWrap, setDiffWrap] = useState<boolean>(
    () => safeLocalStorage().getItem('pilot.diffWrap') !== 'false',
  );
  /** 按需取回的单文件补丁：{ file, truncated }。 */ const [patch, setPatch] = useState<{
    file: DiffFile | null;
    truncated: boolean;
  } | null>(null);
  const [patchState, setPatchState] = useState('');
  /** 未跟踪文件不在补丁里，直接展示正文。 */ const [content, setContent] = useState<string | null>(
    null,
  );
  const [selection, setSelection] = useState<{
    anchor: number;
    end: number;
  } | null>(null);
  useEffect(() => {
    if (summaryFile || !sessionId || scoped) {
      setPatch(null);
      setPatchState('');
      return undefined;
    }
    let alive = true;
    if (untracked) {
      setContent(null);
      api
        .file(sessionId, path)
        .then((data) => {
          if (alive) setContent(data?.content ?? '');
        })
        .catch(() => {
          if (alive) setContent('（无法读取该文件）');
        });
      return () => {
        alive = false;
      };
    }
    setPatch(null);
    setPatchState('loading');
    api
      .fileDiff(sessionId, path)
      .then((data) => {
        if (!alive) return;
        const files = parseDiff(data?.diff || '');
        setPatch({
          file: files[0] || null,
          truncated: Boolean(data?.truncated) || hasDiffTruncation(data?.diff),
        });
        setPatchState('');
      })
      .catch(() => {
        if (alive) {
          setPatch(null);
          setPatchState('error');
        }
      });
    return () => {
      alive = false;
    };
  }, [summaryFile, path, sessionId, untracked, scoped, report]);
  const file = summaryFile || patch?.file || null;
  const truncated = summaryTruncated || Boolean(patch?.truncated);
  const displayableLines = useMemo(
    () => (file?.lines || []).filter((line) => line.kind !== 'meta'),
    [file],
  );
  const lines = useMemo(() => displayableLines.slice(0, DIFF_LINE_LIMIT), [displayableLines]);
  const codeLang = useMemo(() => detectCodeLanguage(path), [path]);
  const diffTokens = useMemo(() => {
    if (!codeLang || lines.length > 2500) return null; // 统一按代码行做状态化词法着色；hunk 头留原样，del/add/ctx 按原代码文本着色。
    return tokenizeCodeLines(
      lines.map((line) => (line.kind === 'hunk' ? '' : line.text)),
      codeLang,
    );
  }, [codeLang, lines]);
  const rawTokens = useMemo(() => {
    if (!untracked || content == null || !codeLang) return null;
    const rawLines = content.split(/\r\n|\r|\n/);
    if (rawLines.length > 2500) return null;
    return tokenizeCodeLines(rawLines, codeLang);
  }, [untracked, content, codeLang]);
  const wordDiffMap = useMemo(() => buildWordDiffMap(lines), [lines]);
  const [acceptingHunk, setAcceptingHunk] = useState<number | null>(null);
  const [discardingHunk, setDiscardingHunk] = useState<number | null>(null);
  const splitRows = useMemo(
    () => (diffMode === 'split' ? buildSplitDiffRows(lines) : []),
    [diffMode, lines],
  );
  const canDiscardHunk = Boolean(canUndo && !scoped && !untracked && sessionId && !truncated);
  const extractPatchForHunk = useCallback(
    (hunkIndex: number) => {
      if (!sessionId || !file) return null;
      const targetHunk = displayableLines[hunkIndex];
      const rawIndex = targetHunk ? file.lines.indexOf(targetHunk) : -1;
      return rawIndex >= 0 ? extractHunkPatch(file.lines, rawIndex) : null;
    },
    [sessionId, file, displayableLines],
  );
  const handleAcceptHunk = useCallback(
    async (hunkIndex: number) => {
      if (!sessionId || acceptingHunk != null || discardingHunk != null) return;
      const hunkPatch = extractPatchForHunk(hunkIndex);
      if (!hunkPatch) return;
      setAcceptingHunk(hunkIndex);
      try {
        await executeHunkAction({ action: 'accept', sessionId, path, hunkPatch });
      } finally {
        setAcceptingHunk(null);
      }
    },
    [sessionId, path, acceptingHunk, discardingHunk, extractPatchForHunk],
  );
  const handleDiscardHunk = useCallback(
    async (hunkIndex: number) => {
      if (!sessionId || acceptingHunk != null || discardingHunk != null) return;
      const hunkPatch = extractPatchForHunk(hunkIndex);
      if (!hunkPatch) return;
      setDiscardingHunk(hunkIndex);
      try {
        await executeHunkAction({ action: 'discard', sessionId, path, hunkPatch });
      } finally {
        setDiscardingHunk(null);
      }
    },
    [sessionId, path, acceptingHunk, discardingHunk, extractPatchForHunk],
  );
  const toggleDiffWrap = useCallback(() => {
    setDiffWrap((prev) => {
      const next = !prev;
      safeLocalStorage().setItem('pilot.diffWrap', String(next));
      return next;
    });
  }, []);
  useEffect(() => {
    setSelection(null);
    setMoreOpen(false);
    setFileCollapsed(false);
    setCollapsedHunks({});
    setScrollMetrics((prev) => ({ ...prev, scrollTop: 0 }));
  }, [path, report]);

  const toggleHunkCollapse = useCallback((hunkIndex: number) => {
    setCollapsedHunks((prev) => ({ ...prev, [hunkIndex]: !prev[hunkIndex] }));
  }, []);

  const totalRowCount = diffMode === 'split' ? splitRows.length : lines.length;
  const shouldWindowRows = totalRowCount > DIFF_WINDOW_THRESHOLD;

  useEffect(() => {
    const container = diffContainerRef.current;
    if (!container || fileCollapsed || !shouldWindowRows) return undefined;
    const syncSize = () => {
      setScrollMetrics({
        scrollTop: container.scrollTop,
        viewportHeight: container.clientHeight || 640,
      });
    };
    syncSize();
    if (typeof ResizeObserver === 'undefined') return undefined;
    const observer = new ResizeObserver(syncSize);
    observer.observe(container);
    return () => {
      observer.disconnect();
    };
  }, [fileCollapsed, shouldWindowRows, diffMode, path]);

  // 折行模式下长行会占 2~6 个基准行高，虚拟化必须按实测行高定位，否则滚动偏移与占位会漂移、底部被裁切。
  // 同路径补丁被改写时行数/正文长度都会变，必须让旧行高缓存失效。
  const measuredRowKey = useMemo(
    () => `${path}|${diffWrap}|${diffMode}|${totalRowCount}|${change?.diff?.length ?? 0}|${Object.keys(collapsedHunks).filter((key) => collapsedHunks[Number(key)]).sort().join(',')}`,
    [path, diffWrap, diffMode, totalRowCount, change?.diff, collapsedHunks]
  );
  const rowHeights = useMeasuredRowHeights(diffContainerRef, shouldWindowRows && !fileCollapsed, measuredRowKey);

  useEffect(() => () => {
    if (scrollRafRef.current != null && typeof cancelAnimationFrame === 'function') {
      cancelAnimationFrame(scrollRafRef.current);
    }
  }, []);

  const handleDiffScroll = useCallback(() => {
    if (!shouldWindowRows) return;
    const container = diffContainerRef.current;
    if (!container) return;
    if (typeof requestAnimationFrame !== 'function') {
      setScrollMetrics({
        scrollTop: container.scrollTop,
        viewportHeight: container.clientHeight || 640,
      });
      return;
    }
    if (scrollRafRef.current != null) return;
    scrollRafRef.current = requestAnimationFrame(() => {
      scrollRafRef.current = null;
      const node = diffContainerRef.current;
      if (!node) return;
      setScrollMetrics({
        scrollTop: node.scrollTop,
        viewportHeight: node.clientHeight || 640,
      });
    });
  }, [shouldWindowRows]);
  const selStart = selection ? Math.min(selection.anchor, selection.end) : -1;
  const selEnd = selection ? Math.max(selection.anchor, selection.end) : -1;
  const selectLine = useCallback((lineIndex: number, shiftKey: boolean) => {
    setSelection((current) => ({
      anchor: shiftKey && current ? current.anchor : lineIndex,
      end: lineIndex,
    }));
  }, []);
  const selected = useMemo(
    () => (selection ? lines.slice(selStart, selEnd + 1) : []),
    [selection, lines, selStart, selEnd],
  );
  const selectionLabel = useMemo(() => formatSelectedRangeLabel(selected), [selected]);
  const renderNoDiffFallback = () => {
    if (truncated || change?.note) return null;
    if (untracked && !scoped) {
      if (rawTokens) {
        return (
          <pre className="diff-raw">
            {' '}
            {rawTokens.map((tokens, i) => (
              <span key={i} className="preview-source-line">
                {' '}
                {tokens.map((tok, j) =>
                  tok.kind === 'plain' ? (
                    tok.text
                  ) : (
                    <span key={j} className={`tok-${tok.kind}`}>
                      {tok.text}
                    </span>
                  ),
                )}
                {'\n'}
              </span>
            ))}
          </pre>
        );
      }
      return <pre className="diff-raw">{content ?? '读取中…'}</pre>;
    }
    if (patchState === 'loading') return <p className="diff-empty">读取差异中…</p>;
    if (patchState === 'error') {
      return (
        <div className="diff-empty">
          {' '}
          <EmptyState borderless title="读取差异失败" description="点右上角的刷新再试一次。" />{' '}
        </div>
      );
    }
    return (
      <div className="diff-empty">
        {' '}
        <EmptyState
          borderless
          title="没有可显示的文本差异"
          description="该文件可能是二进制、纯重命名或权限变更。"
        />{' '}
      </div>
    );
  };
  const addFeedback = (feedbackText: string) => {
    const state = useStore.getState();
    const quote = reviewQuote(path, selected, feedbackText);
    if (!quote || !state.composerApi) return;
    state.composerApi.appendText(quote);
    state.setUi({ reviewExpanded: false });
    setSelection(null);
    requestAnimationFrame(() => state.composerApi?.focus());
  };
  const buildQueuedItem = (feedbackText: string): QueuedDiffComment | null => {
    const trimmed = feedbackText.trim();
    if (!trimmed) return null;
    const first = selected[0];
    const targetLine = first
      ? ((first.kind === 'del' ? first.old : first.next) ?? selStart + 1)
      : 1;
    const snippet = selected
      .filter((item) => item.kind !== 'hunk')
      .map((item) => item.text)
      .join('\n')
      .trim();
    return {
      id: `${path}:${targetLine}:${Date.now()}`,
      path,
      line: targetLine,
      snippet,
      body: trimmed,
    };
  };
  const queueFeedback = (feedbackText: string) => {
    const item = buildQueuedItem(feedbackText);
    if (!item || !onQueueComment) return;
    onQueueComment(item);
    setSelection(null);
    useStore.getState().showNotice('已加入待送回批注列表');
  };
  const sendFeedbackNow = (feedbackText: string) => {
    const state = useStore.getState();
    const extra = buildQueuedItem(feedbackText);
    if (queuedComments.length > 0 && onSubmitQueuedComments) {
      state.setUi({ reviewExpanded: false });
      setSelection(null);
      void onSubmitQueuedComments(extra || undefined);
      return;
    }
    const quote = reviewQuote(path, selected, feedbackText);
    if (!quote) return;
    state.setUi({ reviewExpanded: false });
    setSelection(null);
    void state.submitInput(quote);
  }; // 预计算每行词级 diff 与语法高亮片段，点击选行时零重复运行 mergeTokensWithWordDiff。
  const renderedCodeLines = useMemo<ReactNode[]>(
    () =>
      lines.map((line, lineIndex) => {
        if (line.kind === 'hunk') return line.text;
        const segments: WordSegment[] | undefined = wordDiffMap.get(lineIndex);
        const tokens = diffTokens?.[lineIndex];
        const cls = line.kind === 'del' ? 'diff-word-del' : 'diff-word-add';
        if (tokens) {
          const spans = mergeTokensWithWordDiff(tokens, segments);
          return spans.map((span, idx) => {
            const inner =
              span.kind === 'plain' ? (
                span.text
              ) : (
                <span className={`tok-${span.kind}`}>{span.text}</span>
              );
            return span.changed ? (
              <mark key={idx} className={cls}>
                {inner}
              </mark>
            ) : (
              <span key={idx}>{inner}</span>
            );
          });
        }
        if (!segments) return line.text;
        return segments.map((seg, idx) =>
          seg.changed ? (
            <mark key={idx} className={cls}>
              {seg.text}
            </mark>
          ) : (
            <span key={idx}>{seg.text}</span>
          ),
        );
      }),
    [lines, diffTokens, wordDiffMap],
  );
  const openSideFile = useCallback(() => {
    void useStore.getState().openPreview(path);
  }, [path]);
  const openEditor = useCallback(() => {
    const state = useStore.getState();
    state.setUi({ reviewExpanded: false, previewEdit: true });
    void state.openPreview(path);
  }, [path]);
  const select = (target: string | null) => {
    setConfirming(false);
    useStore.getState().setUi({ changeView: target });
  };
  const overflowItems = useMemo<DropdownMenuItemData[]>(() => {
    const items: DropdownMenuItemData[] = [
      {
        id: 'toggle-wrap',
        label: diffWrap ? '切换为横向滚动' : '开启自动换行',
        icon: <Icon name="code" />,
        onClick: toggleDiffWrap,
      },
    ];
    if (!scoped && change?.status !== 'D') {
      items.push({
        id: 'edit',
        label: '在预览中编辑',
        icon: <Icon name="edit" />,
        onClick: openEditor,
      });
    }
    if (canUndo) {
      items.push({
        id: 'discard',
        label: untracked ? '删除未跟踪文件…' : '放弃改动…',
        icon: <Icon name="trash" />,
        variant: 'destructive',
        isDisabled: busy,
        onClick: () => setConfirming(true),
      });
    }
    return items;
  }, [diffWrap, toggleDiffWrap, scoped, change?.status, openEditor, canUndo, untracked, busy]); // 能解析出这个文件的补丁时，行数来自补丁本身，一定可信；否则用报告里的结论
  const viewFile =
    change?.countsKnown === false &&
    (!file?.lines.some((line) => line.kind === 'hunk') || truncated)
      ? change
      : file &&
        (change?.countsKnown !== false && change?.added != null && change.removed != null
          ? change
          : file);
  const viewStat = viewFile ? lineStat(viewFile, 'change-view-stat') : null;
  const { name: fileName, dir: fileDir } = splitPath(path);
  let truncatedNote = '补丁超过展示上限，暂无可预览的片段。';
  if (summaryTruncated && !scoped) {
    truncatedNote = '工作区补丁超过展示上限，当前文件可能未显示完整。';
  } else if (lines.length > 0) {
    truncatedNote = '补丁超过展示上限，只显示了前一部分。';
  }
  return (
    <div
      className="change-view"
      onKeyDown={(event) => {
        if (
          selection &&
          !event.nativeEvent?.isComposing &&
          event.keyCode !== 229 &&
          event.key === 'Escape'
        ) {
          event.preventDefault();
          event.stopPropagation();
          setSelection(null);
        }
      }}
    >
      <div className="change-view-bar">
        <div className="change-view-file">
          <IconActionButton
            size="xs"
            variant="ghost"
            className={`change-file-collapse-btn${fileCollapsed ? ' is-collapsed' : ''}`}
            icon={<Icon name="chevron" />}
            label={fileCollapsed ? `展开 ${path} 差异` : `折叠 ${path} 差异`}
            title={fileCollapsed ? '展开文件差异' : '折叠文件差异'}
            aria-expanded={!fileCollapsed}
            onClick={() => setFileCollapsed((prev) => !prev)}
          />
          <span className="change-view-path" title={path}>
            {fileDir ? <span className="change-view-dir">{fileDir}</span> : null}
            <span className="change-view-name">{fileName}</span>
          </span>
          {viewStat ??
            (untracked ? (
              <StatusPill size="sm" tone="neutral" className="change-view-tag">
                未跟踪
              </StatusPill>
            ) : null)}
          {total > 0 && index > 0 && (
            <span className="change-view-index">
              {`${index}/${total}`}
            </span>
          )}
        </div>
        {canUndo && confirming ? (
          <div className="change-view-actions">
            <span className="change-view-confirm">
              {untracked ? '删除这个未跟踪文件？' : '放弃未暂存改动？'}
            </span>
            <ActionButton
              size="xs"
              variant="danger"
              label="确认"
              disabled={busy}
              onClick={() =>
                void Promise.resolve(onUndo(path, untracked)).then((ok) => {
                  if (ok) setConfirming(false);
                })
              }
            />
            <ActionButton
              size="xs"
              variant="ghost"
              label="取消"
              onClick={() => setConfirming(false)}
            />
          </div>
        ) : (
          <div className="change-view-actions">
            <IconActionButton
              size="xs"
              variant="ghost"
              className="diff-nav"
              title="上一个改动文件"
              label="上一个改动文件"
              disabled={!prevPath}
              icon={<Icon name="chevron" className="diff-nav-prev" />}
              onClick={() => select(prevPath)}
            />
            <IconActionButton
              size="xs"
              variant="ghost"
              className="diff-nav"
              title="下一个改动文件"
              label="下一个改动文件"
              disabled={!nextPath}
              icon={<Icon name="chevron" className="diff-nav-next" />}
              onClick={() => select(nextPath)}
            />
            <ActionButton
              size="xs"
              variant={reviewed ? 'secondary' : 'ghost'}
              className={`change-review-toggle${reviewed ? ' is-reviewed' : ''}`}
              aria-pressed={reviewed}
              label={reviewed ? '已审阅 ✓' : '标为已审阅'}
              onClick={() => onToggleReviewed(path)}
            >
              {reviewed ? '已审阅 ✓' : '已审阅'}
            </ActionButton>
            {!scoped && change?.status !== 'D' && (
              <IconActionButton
                size="xs"
                variant="ghost"
                className="change-view-open-btn"
                title="在侧栏打开文件（保留差异）"
                label="在侧栏打开文件"
                icon={<Icon name="file" />}
                onClick={openSideFile}
              />
            )}
            <div className="change-view-more" data-workbench-menu-open={moreOpen || undefined}>
              {' '}
              <DropdownMenu
                aria-label="文件差异操作"
                menuWidth={180}
                placement="below"
                alignment="end"
                presentation={anchored ? 'popover' : 'bottom-sheet'}
                isMenuOpen={moreOpen}
                onOpenChange={setMoreOpen}
                renderTrigger={(props) => (
                  <IconActionButton
                    {...props}
                    size="xs"
                    variant="ghost"
                    className="change-view-more-btn"
                    label="文件差异操作"
                    title="更多操作（换行 / 编辑 / 放弃改动）"
                    icon={<Icon name="more" />}
                  />
                )}
                items={overflowItems}
              />{' '}
            </div>{' '}
            <IconActionButton
              size="xs"
              variant="ghost"
              className="change-view-close"
              title="关闭差异"
              label="关闭差异"
              icon={<Icon name="close" />}
              onClick={onClose}
            />{' '}
          </div>
        )}
      </div>{' '}
      {fileCollapsed ? (
        <div id="change-diff" className="change-diff is-collapsed">
          <div className="diff-file-collapsed-note">
            <span>{`已折叠 ${path}（共 ${totalRowCount} 行可展示差异）`}</span>
            <ActionButton
              size="xs"
              variant="secondary"
              label="展开差异"
              onClick={() => setFileCollapsed(false)}
            />
          </div>
        </div>
      ) : (
        <div
          id="change-diff"
          ref={diffContainerRef}
          onScroll={handleDiffScroll}
          className={`change-diff${diffMode === 'split' ? ' is-split' : ''}${diffWrap ? '' : ' is-nowrap'}`}
        >
          {' '}
          {change?.note && <p className="diff-empty">{change.note}</p>}
          {truncated && (
            <p className="diff-truncated" role="status">
              {truncatedNote}
            </p>
          )}
          {file ? (
            <>
              {' '}
              {shouldWindowRows && (
                <p className="diff-window-banner" role="status">
                  {`大差异已启用窗口化渲染（共 ${totalRowCount} 行，仅挂载可视区域）`}
                </p>
              )}
              <DiffLinesBody
                diffMode={diffMode}
                lines={lines}
                splitRows={splitRows}
                renderedCodeLines={renderedCodeLines}
                selStart={selStart}
                selEnd={selEnd}
                canDiscardHunk={canDiscardHunk}
                busy={busy}
                acceptingHunk={acceptingHunk}
                discardingHunk={discardingHunk}
                collapsedHunks={collapsedHunks}
                scrollTop={scrollMetrics.scrollTop}
                viewportHeight={scrollMetrics.viewportHeight}
                rowHeights={rowHeights}
                onToggleHunkCollapse={toggleHunkCollapse}
                onSelectLine={selectLine}
                onAcceptHunk={handleAcceptHunk}
                onDiscardHunk={handleDiscardHunk}
              />{' '}
              {/* 生成出来的大文件动辄上万行，全铺出来会卡住滚动；先给一个明确的截断提示 */}
              {displayableLines.length > DIFF_LINE_LIMIT && (
                <p className="diff-truncated">
                  {' '}
                  只显示前 {DIFF_LINE_LIMIT}
                  行，还有 {displayableLines.length - DIFF_LINE_LIMIT}
                  行未渲染。{' '}
                </p>
              )}
            </>
          ) : (
            renderNoDiffFallback()
          )}
        </div>
      )}{' '}
      {selection && (
        <DiffReviewFeedback
          selectionLabel={selectionLabel}
          onAdd={addFeedback}
          onQueue={onQueueComment ? queueFeedback : undefined}
          onSend={sendFeedbackNow}
          onCancel={() => setSelection(null)}
        />
      )}
    </div>
  );
});
