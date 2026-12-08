import { memo, useCallback, useEffect, useMemo, useState, type ReactNode } from 'react';
import type { ChangeFile, DiffFile, DiffLine } from '../../../types/core.js';
import { api } from '../../../api.js';
import { useStore } from '../../../store.js';
import { errorInfo } from '../../../lib/errors.js';
import { reviewQuote } from '../../../lib/interaction.js';
import { hasDiffTruncation, parseDiff } from '../../../lib/diff.js';
import { buildSplitDiffRows, buildWordDiffMap, extractHunkPatch, type SplitDiffRow, type WordSegment } from '../../../lib/word-diff.js';
import { detectCodeLanguage, mergeTokensWithWordDiff, tokenizeCodeLines } from '../../../lib/code-highlight.js';
import { safeLocalStorage } from '../../../lib/safe-storage.js';
import { Icon } from '../../Icon.jsx';
import { ActionButton } from '../../ui/ActionButton.js';
import { EmptyState } from '../../ui/EmptyState.js';
import { IconActionButton } from '../../ui/IconActionButton.js';
import { StatusPill } from '../../ui/StatusPill.js';
import { DiffReviewFeedback } from './DiffReviewFeedback.jsx';
import { DIFF_LINE_LIMIT, lineStat, type ReviewReport } from './shared.jsx';

/**
 * 轻量级差异行号格按钮（Wave 1 高密度虚拟格例外）：
 * 单文件最多渲染 4,000 行（分栏模式最高 8,000 格），避免为每行挂载 Astryx Button 的 15+ hooks 与 live region，
 * 同时保留 `button.n` 选择器与键盘/ARIA 语义契约。
 */
function DiffLineGutterButton({
  className,
  label,
  selected,
  lineNumber,
  onClick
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
      aria-pressed={selected}
      onClick={(event) => onClick(event.shiftKey)}
    >
      {lineNumber}
    </button>
  );
}

const DiffLinesBody = memo(function DiffLinesBody({
  diffMode,
  lines,
  splitRows,
  renderedCodeLines,
  selStart,
  selEnd,
  canDiscardHunk,
  busy,
  discardingHunk,
  onSelectLine,
  onDiscardHunk
}: {
  diffMode: 'unified' | 'split';
  lines: DiffLine[];
  splitRows: SplitDiffRow[];
  renderedCodeLines: ReactNode[];
  selStart: number;
  selEnd: number;
  canDiscardHunk: boolean;
  busy: boolean;
  discardingHunk: number | null;
  onSelectLine: (lineIndex: number, shiftKey: boolean) => void;
  onDiscardHunk: (hunkIndex: number) => void | Promise<void>;
}) {
  const isLineSelected = (lineIndex: number | null | undefined) =>
    lineIndex != null && selStart >= 0 && lineIndex >= selStart && lineIndex <= selEnd;

  const renderHunkUndo = (hunkIndex: number) => canDiscardHunk && (
    <ActionButton
      size="xs"
      variant="ghost"
      className="diff-hunk-undo"
      label={discardingHunk === hunkIndex ? '撤销中…' : '撤销此块'}
      disabled={busy || discardingHunk != null}
      onClick={() => onDiscardHunk(hunkIndex)}
    />
  );

  if (diffMode === 'split') {
    return (
      <div className="diff-split-table" role="region" aria-label="左右分栏差异">
        {splitRows.map((row, rowIdx) => {
          if (row.kind === 'hunk') {
            return (
              <div key={rowIdx} className="diff-line is-hunk diff-split-hunk">
                <span className="n" />
                <code>{row.text}</code>
                {renderHunkUndo(row.index)}
              </div>
            );
          }
          const leftSelected = isLineSelected(row.leftIndex);
          const rightSelected = isLineSelected(row.rightIndex);
          return (
            <div key={rowIdx} className="diff-split-row">
              <div className={`diff-line diff-split-cell ${row.left ? `is-${row.left.kind}` : 'is-empty'}${leftSelected ? ' is-selected' : ''}`}>
                {row.left && row.leftIndex != null ? (
                  <>
                    <DiffLineGutterButton
                      className="n is-old"
                      label={`选择原文件第 ${row.left.old} 行`}
                      selected={leftSelected}
                      lineNumber={row.left.old}
                      onClick={(shiftKey) => onSelectLine(row.leftIndex!, shiftKey)}
                    />
                    <code>{renderedCodeLines[row.leftIndex] ?? row.left.text}</code>
                  </>
                ) : <><span className="n" /><code /></>}
              </div>
              <div className={`diff-line diff-split-cell ${row.right ? `is-${row.right.kind}` : 'is-empty'}${rightSelected ? ' is-selected' : ''}`}>
                {row.right && row.rightIndex != null ? (
                  <>
                    <DiffLineGutterButton
                      className="n"
                      label={`选择现文件第 ${row.right.next} 行`}
                      selected={rightSelected}
                      lineNumber={row.right.next}
                      onClick={(shiftKey) => onSelectLine(row.rightIndex!, shiftKey)}
                    />
                    <code>{renderedCodeLines[row.rightIndex] ?? row.right.text}</code>
                  </>
                ) : <><span className="n" /><code /></>}
              </div>
            </div>
          );
        })}
      </div>
    );
  }

  return (
    <>
      {lines.map((line, index) => {
        const lineSelected = isLineSelected(index);
        return (
          <div key={index} className={`diff-line is-${line.kind}${lineSelected ? ' is-selected' : ''}`}>
            {line.kind === 'hunk' ? (
              <span className="n" />
            ) : (
              <DiffLineGutterButton
                className={`n${line.kind === 'del' ? ' is-old' : ''}`}
                label={`选择${line.kind === 'del' ? '原文件' : '现文件'}第 ${line.kind === 'del' ? line.old : line.next} 行`}
                selected={lineSelected}
                lineNumber={line.kind === 'del' ? line.old : line.next}
                onClick={(shiftKey) => onSelectLine(index, shiftKey)}
              />
            )}
            <code>{renderedCodeLines[index] ?? line.text}</code>
            {line.kind === 'hunk' && renderHunkUndo(index)}
          </div>
        );
      })}
    </>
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
  reviewed: boolean;
  onToggleReviewed: (path: string) => void;
  canUndo: boolean;
  busy: boolean;
  onUndo: (path: string, isUntracked: boolean) => void | Promise<boolean>;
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
  reviewed,
  onToggleReviewed,
  canUndo,
  busy,
  onUndo
}: DiffViewProps) {
  const sessionId = useStore((state) => state.sessionId);
  const untracked = change?.status === '??';

  /*
   * 后端把整份补丁放在 report.diff 里，files 每项只有状态与增删行。
   * 整份补丁有 200k 字符上限：改动一多，后面的文件在补丁里根本没有内容，
   * 这时按需再取一次单文件补丁，既不把正文当 diff 展示，也不用一次拉全仓库。
   */
  const { summaryFile, summaryTruncated } = useMemo(() => {
    if (!scoped) return { summaryFile: preParsedFile, summaryTruncated: preParsedTruncated };
    const summary = change?.diff;
    const parsed = parseDiff(summary);
    return { summaryFile: parsed[0], summaryTruncated: hasDiffTruncation(summary ?? undefined) };
  }, [scoped, change?.diff, preParsedFile, preParsedTruncated]);

  const [confirming, setConfirming] = useState(false);
  /** 按需取回的单文件补丁：{ file, truncated }。 */
  const [patch, setPatch] = useState<{ file: DiffFile | null; truncated: boolean } | null>(null);
  const [patchState, setPatchState] = useState('');
  /** 未跟踪文件不在补丁里，直接展示正文。 */
  const [content, setContent] = useState<string | null>(null);
  const [selection, setSelection] = useState<{ anchor: number; end: number } | null>(null);

  useEffect(() => {
    if (summaryFile || !sessionId || scoped) {
      setPatch(null);
      setPatchState('');
      return undefined;
    }
    let alive = true;
    if (untracked) {
      setContent(null);
      api.file(sessionId, path)
        .then((data) => { if (alive) setContent(data?.content ?? ''); })
        .catch(() => { if (alive) setContent('（无法读取该文件）'); });
      return () => { alive = false; };
    }
    setPatch(null);
    setPatchState('loading');
    api.fileDiff(sessionId, path)
      .then((data) => {
        if (!alive) return;
        const files = parseDiff(data?.diff || '');
        setPatch({ file: files[0] || null, truncated: Boolean(data?.truncated) || hasDiffTruncation(data?.diff) });
        setPatchState('');
      })
      .catch(() => {
        if (alive) {
          setPatch(null);
          setPatchState('error');
        }
      });
    return () => { alive = false; };
  }, [summaryFile, path, sessionId, untracked, scoped, report]);

  const file = summaryFile || patch?.file || null;
  const truncated = summaryTruncated || Boolean(patch?.truncated);
  const displayableLines = useMemo(() => (file?.lines || []).filter((line) => line.kind !== 'meta'), [file]);
  const lines = useMemo(() => displayableLines.slice(0, DIFF_LINE_LIMIT), [displayableLines]);
  const codeLang = useMemo(() => detectCodeLanguage(path), [path]);
  const diffTokens = useMemo(() => {
    if (!codeLang || lines.length > 2500) return null;
    // 统一按代码行做状态化词法着色；hunk 头留原样，del/add/ctx 按原代码文本着色。
    return tokenizeCodeLines(lines.map((line) => (line.kind === 'hunk' ? '' : line.text)), codeLang);
  }, [codeLang, lines]);
  const rawTokens = useMemo(() => {
    if (!untracked || content == null || !codeLang) return null;
    const rawLines = content.split(/\r\n|\r|\n/);
    if (rawLines.length > 2500) return null;
    return tokenizeCodeLines(rawLines, codeLang);
  }, [untracked, content, codeLang]);
  const wordDiffMap = useMemo(() => buildWordDiffMap(lines), [lines]);
  const [diffMode, setDiffMode] = useState<'unified' | 'split'>(() => (safeLocalStorage().getItem('pilot.diffMode') === 'split' ? 'split' : 'unified'));
  const [discardingHunk, setDiscardingHunk] = useState<number | null>(null);
  const splitRows = useMemo(() => (diffMode === 'split' ? buildSplitDiffRows(lines) : []), [diffMode, lines]);
  const canDiscardHunk = Boolean(canUndo && !scoped && !untracked && sessionId && !truncated);

  const handleDiscardHunk = useCallback(async (hunkIndex: number) => {
    if (!sessionId || !file || discardingHunk != null) return;
    const targetHunk = displayableLines[hunkIndex];
    const rawIndex = targetHunk ? file.lines.indexOf(targetHunk) : -1;
    const hunkPatch = rawIndex >= 0 ? extractHunkPatch(file.lines, rawIndex) : null;
    if (!hunkPatch) return;
    setDiscardingHunk(hunkIndex);
    try {
      const result = await api.discardHunk(sessionId, path, hunkPatch);
      if (result?.ok) {
        useStore.getState().showNotice('已撤销该改动块');
        await useStore.getState().loadChanges();
      } else {
        useStore.getState().showNotice(result?.error || '撤销此改动块失败');
      }
    } catch (error) {
      useStore.getState().showNotice('撤销此改动块失败：' + errorInfo(error).message);
    } finally {
      setDiscardingHunk(null);
    }
  }, [sessionId, file, discardingHunk, displayableLines, path]);

  const toggleDiffMode = (next: 'unified' | 'split') => {
    setDiffMode(next);
    safeLocalStorage().setItem('pilot.diffMode', next);
  };

  useEffect(() => { setSelection(null); }, [path, report]);

  const selStart = selection ? Math.min(selection.anchor, selection.end) : -1;
  const selEnd = selection ? Math.max(selection.anchor, selection.end) : -1;

  const selectLine = useCallback((lineIndex: number, shiftKey: boolean) => {
    setSelection((current) => ({ anchor: shiftKey && current ? current.anchor : lineIndex, end: lineIndex }));
  }, []);

  const selected = selection ? lines.slice(selStart, selEnd + 1) : [];

  const renderNoDiffFallback = () => {
    if (truncated || change?.note) return null;
    if (untracked && !scoped) {
      if (rawTokens) {
        return (
          <pre className="diff-raw">
            {rawTokens.map((tokens, i) => (
              <span key={i} className="preview-source-line">
                {tokens.map((tok, j) => tok.kind === 'plain' ? tok.text : <span key={j} className={`tok-${tok.kind}`}>{tok.text}</span>)}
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
          <EmptyState borderless title="读取差异失败" description="点右上角的刷新再试一次。" />
        </div>
      );
    }
    return (
      <div className="diff-empty">
        <EmptyState borderless title="没有可显示的文本差异" description="该文件可能是二进制、纯重命名或权限变更。" />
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

  const sendFeedbackNow = (feedbackText: string) => {
    const state = useStore.getState();
    const quote = reviewQuote(path, selected, feedbackText);
    if (!quote) return;
    state.setUi({ reviewExpanded: false });
    setSelection(null);
    void state.submitInput(quote);
  };

  // 预计算每行词级 diff 与语法高亮片段，点击选行时零重复运行 mergeTokensWithWordDiff。
  const renderedCodeLines = useMemo<ReactNode[]>(() => lines.map((line, lineIndex) => {
    const segments: WordSegment[] | undefined = wordDiffMap.get(lineIndex);
    const tokens = diffTokens?.[lineIndex];
    const cls = line.kind === 'del' ? 'diff-word-del' : 'diff-word-add';
    if (tokens) {
      const spans = mergeTokensWithWordDiff(tokens, segments);
      return spans.map((span, idx) => {
        const inner = span.kind === 'plain' ? span.text : <span className={`tok-${span.kind}`}>{span.text}</span>;
        return span.changed ? <mark key={idx} className={cls}>{inner}</mark> : <span key={idx}>{inner}</span>;
      });
    }
    if (!segments) return line.text;
    return segments.map((seg, idx) => (seg.changed ? <mark key={idx} className={cls}>{seg.text}</mark> : <span key={idx}>{seg.text}</span>));
  }), [lines, diffTokens, wordDiffMap]);

  const openEditor = () => {
    const state = useStore.getState();
    state.setUi({ reviewExpanded: false, previewEdit: true });
    void state.openPreview(path);
  };

  const close = () => useStore.getState().setUi({ changeView: '' });

  const select = (target: string | null) => {
    setConfirming(false);
    useStore.getState().setUi({ changeView: target });
  };

  // 能解析出这个文件的补丁时，行数来自补丁本身，一定可信；否则用报告里的结论
  const viewFile = change?.countsKnown === false && (!file?.lines.some((line) => line.kind === 'hunk') || truncated)
    ? change
    : file && (change?.countsKnown !== false && change?.added != null && change.removed != null ? change : file);
  const viewStat = viewFile ? lineStat(viewFile, 'change-view-stat') : null;

  return (
    <div className="change-view">
      <div className="change-view-bar">
        <span className="change-view-path" title={path}>{path}</span>
        {viewStat ?? (untracked ? <StatusPill size="sm" tone="neutral" className="change-view-tag">未跟踪</StatusPill> : null)}
        {total > 0 && index > 0 && <span className="change-view-index">{index} / {total}</span>}
        {file && (
          <div className="diff-mode-switch" role="group" aria-label="差异展示模式">
            <ActionButton
              size="xs"
              variant="ghost"
              label="统一"
              active={diffMode === 'unified'}
              onClick={() => toggleDiffMode('unified')}
            />
            <ActionButton
              size="xs"
              variant="ghost"
              label="分栏"
              active={diffMode === 'split'}
              onClick={() => toggleDiffMode('split')}
            />
          </div>
        )}
        <IconActionButton
          size="xs"
          variant="ghost"
          className="diff-nav"
          title="上一个改动文件"
          label="上一个改动文件"
          disabled={!prevPath}
          icon={<span aria-hidden="true">‹</span>}
          onClick={() => select(prevPath)}
        />
        <IconActionButton
          size="xs"
          variant="ghost"
          className="diff-nav"
          title="下一个改动文件"
          label="下一个改动文件"
          disabled={!nextPath}
          icon={<span aria-hidden="true">›</span>}
          onClick={() => select(nextPath)}
        />
        <ActionButton
          size="sm"
          variant={reviewed ? 'secondary' : 'ghost'}
          className={`change-review-toggle${reviewed ? ' is-reviewed' : ''}`}
          aria-pressed={reviewed}
          label={reviewed ? '已审阅 ✓' : '标为已审阅'}
          onClick={() => onToggleReviewed(path)}
        />
        {!scoped && change?.status !== 'D' && (
          <ActionButton size="sm" variant="ghost" label="编辑" title="在预览面板直接微调此文件" onClick={openEditor} />
        )}
        {canUndo && (confirming ? (
          <>
            <span className="change-view-confirm">{untracked ? '删除这个未跟踪文件？' : '放弃未暂存改动？'}</span>
            <ActionButton
              size="sm"
              variant="danger"
              label="确认"
              disabled={busy}
              onClick={() => void Promise.resolve(onUndo(path, untracked)).then((ok) => { if (ok) setConfirming(false); })}
            />
            <ActionButton size="sm" variant="ghost" label="取消" onClick={() => setConfirming(false)} />
          </>
        ) : (
          <ActionButton
            size="sm"
            variant="danger"
            className="change-view-undo"
            label="撤销"
            title="撤销这个文件的改动"
            disabled={busy}
            onClick={() => setConfirming(true)}
          />
        ))}
        <IconActionButton
          size="xs"
          variant="ghost"
          className="change-view-close"
          title="关闭差异"
          label="关闭差异"
          icon={<Icon name="close" />}
          onClick={close}
        />
      </div>
      <p className="review-line-hint">点击行号选择，Shift + 点击选择多行，再添加审阅意见。</p>
      {selection && (
        <DiffReviewFeedback
          onAdd={addFeedback}
          onSend={sendFeedbackNow}
          onCancel={() => setSelection(null)}
        />
      )}
      <div id="change-diff" className={`change-diff${diffMode === 'split' ? ' is-split' : ''}`}>
        {change?.note && <p className="diff-empty">{change.note}</p>}
        {truncated && (
          <p className="diff-truncated" role="status">
            {summaryTruncated && !scoped
              ? '工作区补丁超过展示上限，当前文件可能未显示完整。'
              : lines.length ? '补丁超过展示上限，只显示了前一部分。' : '补丁超过展示上限，暂无可预览的片段。'}
          </p>
        )}
        {file
          ? (
            <>
              <DiffLinesBody
                diffMode={diffMode}
                lines={lines}
                splitRows={splitRows}
                renderedCodeLines={renderedCodeLines}
                selStart={selStart}
                selEnd={selEnd}
                canDiscardHunk={canDiscardHunk}
                busy={busy}
                discardingHunk={discardingHunk}
                onSelectLine={selectLine}
                onDiscardHunk={handleDiscardHunk}
              />
              {/* 生成出来的大文件动辄上万行，全铺出来会卡住滚动；先给一个明确的截断提示 */}
              {displayableLines.length > DIFF_LINE_LIMIT && (
                <p className="diff-truncated">
                  只显示前 {DIFF_LINE_LIMIT} 行，还有 {displayableLines.length - DIFF_LINE_LIMIT} 行未渲染。
                </p>
              )}
            </>
          )
          : renderNoDiffFallback()}
      </div>
    </div>
  );
});
