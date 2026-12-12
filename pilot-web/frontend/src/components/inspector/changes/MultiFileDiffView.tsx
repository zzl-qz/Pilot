import { memo, useCallback, useEffect, useMemo, useRef, useState, type ReactNode } from 'react';
import type { ChangeFile, DiffFile } from '../../../types/core.js';
import { splitPath, statusKind } from '../../../lib/changes.js';
import { detectCodeLanguage, tokenizeCodeLines } from '../../../lib/code-highlight.js';
import { normalizePath, parseDiff } from '../../../lib/diff.js';
import { errorInfo } from '../../../lib/errors.js';
import { extractHunkPatch } from '../../../lib/word-diff.js';
import { useStore } from '../../../store.js';
import { Icon } from '../../Icon.jsx';
import { ActionButton } from '../../ui/ActionButton.js';
import { EmptyState } from '../../ui/EmptyState.js';
import { IconActionButton } from '../../ui/IconActionButton.js';
import { StatusPill } from '../../ui/StatusPill.js';
import { statusLetter } from '../diff-format.js';
import { DiffModeSwitch } from './ChangesStatusParts.jsx';
import { DiffHunkLabel } from './DiffHunkLabel.jsx';
import { buildVisibleDiffEntries, computeDiffWindow, DIFF_WINDOW_THRESHOLD } from './diff-window.js';
import { DIFF_LINE_LIMIT, executeHunkAction, type ReviewReport } from './shared.jsx';

const LINE_SIGN_CHAR: Record<string, string> = {
  add: '+',
  del: '−',
};
export function formatQueuedDiffCommentsPrompt(comments: readonly QueuedDiffComment[]): string {
  if (!comments.length) return '';
  const lines = [
    `请根据以下 ${comments.length} 条 Diff 评审批注修改代码并重新验证：`,
    '',
    ...comments.map((item, idx) => {
      const quote = item.snippet ? `\n   > \`${item.snippet.slice(0, 140)}\`` : '';
      return `${idx + 1}. \`${item.path}:${item.line}\`：${item.body}${quote}`;
    }),
  ];
  return lines.join('\n');
}
export async function submitQueuedDiffComments(
  comments: readonly QueuedDiffComment[],
): Promise<boolean> {
  const prompt = formatQueuedDiffCommentsPrompt(comments);
  if (!prompt) return false;
  return Boolean(await useStore.getState().submitInput(prompt));
}
export interface QueuedDiffComment {
  id: string;
  path: string;
  line: number | string;
  snippet: string;
  body: string;
}
interface MultiFileDiffViewProps {
  report: ReviewReport | null;
  files: ChangeFile[];
  scoped: boolean;
  canUndo?: boolean;
  reviewedPaths: Set<string>;
  comments: QueuedDiffComment[];
  onChangeDiffMode?: (next: 'unified' | 'split' | 'all') => void;
  onAddComment: (comment: QueuedDiffComment) => void;
  onClearComments: () => void;
  onToggleReviewed: (path: string) => void;
  onSelectSingleFile: (path: string) => void;
}

function renderPlainSyntaxLine(tokens: ReturnType<typeof tokenizeCodeLines>[number] | undefined, fallback: string): ReactNode {
  if (!tokens) return fallback;
  return tokens.map((tok, idx) =>
    tok.kind === 'plain' ? tok.text : <span key={idx} className={`tok-${tok.kind}`}>{tok.text}</span>
  );
}

const MultiDiffFileCard = memo(function MultiDiffFileCard({
  file,
  diff,
  scoped,
  canUndo,
  sessionId,
  isCollapsed,
  isReviewed,
  fileCommentsCount,
  draftTargetLine,
  draftTargetSnippet,
  draftBody,
  submitting,
  onToggleCollapse,
  onToggleReviewed,
  onSelectSingleFile,
  onStartComment,
  onCancelComment,
  onChangeDraftBody,
  onQueueComment,
  onSubmitWithDraft,
}: {
  file: ChangeFile;
  diff: DiffFile | undefined;
  scoped: boolean;
  canUndo: boolean;
  sessionId: string | null;
  isCollapsed: boolean;
  isReviewed: boolean;
  fileCommentsCount: number;
  draftTargetLine: number | string | null;
  draftTargetSnippet: string;
  draftBody: string;
  submitting: boolean;
  onToggleCollapse: (path: string) => void;
  onToggleReviewed: (path: string) => void;
  onSelectSingleFile: (path: string) => void;
  onStartComment: (target: { path: string; line: number | string; snippet: string }) => void;
  onCancelComment: () => void;
  onChangeDraftBody: (value: string) => void;
  onQueueComment: () => void;
  onSubmitWithDraft: () => void;
}) {
  const [busyHunk, setBusyHunk] = useState<string | null>(null);
  const [collapsedHunks, setCollapsedHunks] = useState<Record<number, boolean>>({});
  const bodyRef = useRef<HTMLDivElement | null>(null);
  const scrollRafRef = useRef<number | null>(null);
  const [scrollMetrics, setScrollMetrics] = useState({ scrollTop: 0, viewportHeight: 520 });
  const { name, dir } = splitPath(file.path);
  const allDisplayableLines = useMemo(() => (diff?.lines || []).filter((line) => line.kind !== 'meta'), [diff]);
  const displayLines = useMemo(() => allDisplayableLines.slice(0, DIFF_LINE_LIMIT), [allDisplayableLines]);
  const tokens = useMemo(() => {
    const lang = detectCodeLanguage(file.path);
    if (!lang || !displayLines.length || displayLines.length > 1200) return null;
    return tokenizeCodeLines(displayLines.map((line) => (line.kind === 'hunk' ? '' : line.text)), lang);
  }, [file.path, displayLines]);
  const visibleEntries = useMemo(
    () => buildVisibleDiffEntries(displayLines, (line) => line.kind === 'hunk', collapsedHunks),
    [displayLines, collapsedHunks],
  );
  const shouldWindow = visibleEntries.length > DIFF_WINDOW_THRESHOLD;
  const windowRange = computeDiffWindow({
    total: visibleEntries.length,
    scrollTop: scrollMetrics.scrollTop,
    viewportHeight: scrollMetrics.viewportHeight,
  });
  const windowedEntries = visibleEntries.slice(windowRange.start, windowRange.end);
  const toggleHunkCollapse = useCallback((hunkIdx: number) => {
    setCollapsedHunks((prev) => ({ ...prev, [hunkIdx]: !prev[hunkIdx] }));
  }, []);
  const handleBodyScroll = useCallback(() => {
    if (!shouldWindow || !bodyRef.current) return;
    if (typeof requestAnimationFrame !== 'function') {
      setScrollMetrics({ scrollTop: bodyRef.current.scrollTop, viewportHeight: bodyRef.current.clientHeight || 520 });
      return;
    }
    if (scrollRafRef.current != null) return;
    scrollRafRef.current = requestAnimationFrame(() => {
      scrollRafRef.current = null;
      if (!bodyRef.current) return;
      setScrollMetrics({ scrollTop: bodyRef.current.scrollTop, viewportHeight: bodyRef.current.clientHeight || 520 });
    });
  }, [shouldWindow]);
  useEffect(() => () => {
    if (scrollRafRef.current != null && typeof cancelAnimationFrame === 'function') cancelAnimationFrame(scrollRafRef.current);
  }, []);
  const allowHunkActions = Boolean(canUndo && !scoped && file.status !== '??' && sessionId && diff);

  const runHunk = async (action: 'accept' | 'discard', lineIndex: number) => {
    if (!sessionId || !diff || busyHunk) return;
    const lineObj = displayLines[lineIndex];
    const rawIdx = lineObj ? diff.lines.indexOf(lineObj) : -1;
    const hunkPatch = rawIdx >= 0 ? extractHunkPatch(diff.lines, rawIdx) : null;
    if (!hunkPatch) return;
    setBusyHunk(`${action}:${lineIndex}`);
    try {
      await executeHunkAction({ action, sessionId, path: file.path, hunkPatch });
    } finally {
      setBusyHunk(null);
    }
  };

  return (
    <section className={`multi-diff-file${isReviewed ? ' is-reviewed' : ''}`}>
      <header className="multi-diff-file-head">
        <IconActionButton
          size="xs"
          variant="ghost"
          className={`multi-diff-collapse-btn${isCollapsed ? ' is-collapsed' : ''}`}
          icon={<Icon name="chevron" />}
          label={isCollapsed ? `展开 ${file.path}` : `折叠 ${file.path}`}
          onClick={() => onToggleCollapse(file.path)}
        />
        <span className={`change-status is-${statusKind(file.status)}`}>{statusLetter(file.status)}</span>
        <span className="multi-diff-file-path" title={file.path}>
          {dir ? <span className="change-view-dir">{dir}</span> : null}
          <span className="change-view-name">{name}</span>
        </span>
        {(file.added != null || file.removed != null) && (
          <span className="changes-line-counts">
            <span className="add">{`+${file.added ?? 0}`}</span>
            <span className="del">{`−${file.removed ?? 0}`}</span>
          </span>
        )}
        {fileCommentsCount > 0 && (
          <StatusPill size="sm" tone="info">
            {`${fileCommentsCount} 条批注`}
          </StatusPill>
        )}
        <div className="work-toolbar-actions">
          <ActionButton
            size="xs"
            variant={isReviewed ? 'secondary' : 'ghost'}
            label={isReviewed ? '已审阅 ✓' : '已审阅'}
            onClick={() => onToggleReviewed(file.path)}
          />
          {!scoped && file.status !== 'D' && (
            <IconActionButton
              size="xs"
              variant="ghost"
              label={`在侧栏打开 ${file.path}`}
              title="在侧栏打开文件（保留差异）"
              icon={<Icon name="file" />}
              onClick={() => void useStore.getState().openPreview(file.path)}
            />
          )}
          <ActionButton
            size="xs"
            variant="ghost"
            label="单文件"
            title="切到单文件视图精查"
            onClick={() => onSelectSingleFile(file.path)}
          />
        </div>
      </header>
      {!isCollapsed && (
        <div
          ref={bodyRef}
          onScroll={handleBodyScroll}
          className={`multi-diff-file-body change-diff${shouldWindow ? ' is-windowed' : ''}`}
        >
          {diff && displayLines.length > 0 ? (
            <div className="diff-unified-table" data-windowed={windowRange.virtualized ? 'true' : undefined}>
              {shouldWindow && (
                <p className="diff-window-banner" role="status">
                  {`大文件已启用窗口化渲染（共 ${visibleEntries.length} 行）`}
                </p>
              )}
              {windowRange.topSpacerPx > 0 && (
                <div className="diff-window-spacer" style={{ height: windowRange.topSpacerPx }} aria-hidden="true" />
              )}
              {windowedEntries.map((entry) => {
                const line = entry.item;
                const index = entry.sourceIndex;
                const lineNo = line.kind === 'del' ? line.old : line.next;
                const sign = LINE_SIGN_CHAR[line.kind] || '';
                const targetLine = lineNo ?? index + 1;
                return (
                  <div key={index} className={`diff-line is-${line.kind}`}>
                    {line.kind === 'hunk' ? (
                      <span className="n" aria-hidden="true" />
                    ) : (
                      <ActionButton
                        size="xs"
                        variant="ghost"
                        className={`n multi-diff-gutter-btn${line.kind === 'del' ? ' is-old' : ''}`}
                        label={String(lineNo ?? '')}
                        aria-label={`批注 ${file.path} 第 ${targetLine} 行`}
                        title="点击行号添加批注"
                        onClick={() =>
                          onStartComment({
                            path: file.path,
                            line: targetLine,
                            snippet: line.text,
                          })
                        }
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
                          hunkIndex={index}
                          collapsed={Boolean(collapsedHunks[index])}
                          hiddenCount={entry.hiddenCount}
                          onToggleCollapse={toggleHunkCollapse}
                        />
                      </div>
                    ) : (
                      <code className="diff-code">
                        {renderPlainSyntaxLine(tokens?.[index], line.text)}
                      </code>
                    )}
                    {line.kind === 'hunk' && allowHunkActions && (
                      <span className="diff-hunk-actions">
                        <ActionButton
                          size="xs"
                          variant="ghost"
                          className="diff-hunk-accept"
                          label={busyHunk === `accept:${index}` ? '接受中…' : '接受'}
                          disabled={Boolean(busyHunk)}
                          onClick={() => void runHunk('accept', index)}
                        />
                        <ActionButton
                          size="xs"
                          variant="ghost"
                          className="diff-hunk-reject diff-hunk-undo"
                          label={busyHunk === `discard:${index}` ? '拒绝中…' : '拒绝'}
                          disabled={Boolean(busyHunk)}
                          onClick={() => void runHunk('discard', index)}
                        />
                      </span>
                    )}
                  </div>
                );
              })}
              {windowRange.bottomSpacerPx > 0 && (
                <div className="diff-window-spacer" style={{ height: windowRange.bottomSpacerPx }} aria-hidden="true" />
              )}
              {allDisplayableLines.length > DIFF_LINE_LIMIT && (
                <p className="work-hint">
                  {`该文件差异超过 ${DIFF_LINE_LIMIT} 行，点击右上角「单文件」查看完整补丁。`}
                </p>
              )}
            </div>
          ) : (
            <p className="work-hint">
              {file.status === '??'
                ? '未跟踪新文件，请点击「单文件」或打开文件查看全文。'
                : '当前汇总补丁未包含此文件细节，请点击「单文件」按需加载。'}
            </p>
          )}
          {draftTargetLine !== null && (
            <div className="multi-diff-comment-draft" data-snippet={draftTargetSnippet || undefined}>
              <small>
                {`批注 `}
                <code>{`${file.path}:${draftTargetLine}`}</code>
              </small>
              <textarea
                rows={2}
                placeholder="输入针对这一行的修改意见（Cmd/Ctrl+Enter 按批注改）…"
                value={draftBody}
                onChange={(event) => onChangeDraftBody(event.target.value)}
                onKeyDown={(event) => {
                  if (
                    !event.nativeEvent?.isComposing &&
                    event.keyCode !== 229 &&
                    (event.metaKey || event.ctrlKey) &&
                    event.key === 'Enter' &&
                    draftBody.trim()
                  ) {
                    event.preventDefault();
                    onSubmitWithDraft();
                  }
                }}
              />
              <div className="work-toolbar-actions">
                <ActionButton size="xs" variant="ghost" label="取消" onClick={onCancelComment} />
                <ActionButton
                  size="xs"
                  variant="secondary"
                  label="加入批注"
                  disabled={!draftBody.trim()}
                  onClick={onQueueComment}
                />
                <ActionButton
                  size="xs"
                  variant="primary"
                  label="按批注改"
                  disabled={!draftBody.trim() || submitting}
                  onClick={onSubmitWithDraft}
                />
              </div>
            </div>
          )}
        </div>
      )}
    </section>
  );
});

/** 全部文件连续统一多文件 Diff 视图：一页滚动审阅全部改动，支持块级接受/拒绝与跨文件批注。 */
export const MultiFileDiffView = memo(function MultiFileDiffView({
  report,
  files,
  scoped,
  canUndo = false,
  reviewedPaths,
  comments,
  onChangeDiffMode,
  onAddComment,
  onClearComments,
  onToggleReviewed,
  onSelectSingleFile,
}: MultiFileDiffViewProps) {
  const sessionId = useStore((state) => state.sessionId);
  const [collapsed, setCollapsed] = useState<Record<string, boolean>>({});
  const [draftTarget, setDraftTarget] = useState<{
    path: string;
    line: number | string;
    snippet: string;
  } | null>(null);
  const [draftBody, setDraftBody] = useState('');
  const [submitting, setSubmitting] = useState(false);
  const [submitError, setSubmitError] = useState('');

  const parsedMap = useMemo(() => {
    const byPath = new Map<string, DiffFile>();
    if (!scoped && report?.diff) {
      for (const parsed of parseDiff(report.diff)) {
        byPath.set(normalizePath(parsed.path), parsed);
      }
      return byPath;
    }
    for (const file of files) {
      if (file.diff) {
        const parsed = parseDiff(file.diff)[0];
        if (parsed) byPath.set(normalizePath(file.path), parsed);
      }
    }
    return byPath;
  }, [scoped, report?.diff, files]);

  const allCollapsed = files.length > 0 && files.every((file) => collapsed[file.path]);
  const toggleAllCollapsed = () => {
    if (allCollapsed) {
      setCollapsed({});
      return;
    }
    const next: Record<string, boolean> = {};
    for (const file of files) next[file.path] = true;
    setCollapsed(next);
  };
  const toggleCollapse = (filePath: string) => {
    setCollapsed((prev) => ({ ...prev, [filePath]: !prev[filePath] }));
  };

  const makeDraftComment = (): QueuedDiffComment | null => {
    const text = draftBody.trim();
    if (!draftTarget || !text) return null;
    return {
      id: `${draftTarget.path}:${draftTarget.line}:${Date.now()}`,
      path: draftTarget.path,
      line: draftTarget.line,
      snippet: draftTarget.snippet,
      body: text,
    };
  };

  const addDraftComment = () => {
    const nextItem = makeDraftComment();
    if (!nextItem) return;
    onAddComment(nextItem);
    setDraftBody('');
    setDraftTarget(null);
    setSubmitError('');
  };

  const submitAllComments = async (extra?: QueuedDiffComment) => {
    const payload = extra ? [...comments, extra] : comments;
    if (!payload.length || submitting) return;
    setSubmitting(true);
    setSubmitError('');
    try {
      const accepted = await submitQueuedDiffComments(payload);
      if (!accepted) {
        setSubmitError('未能将评审意见发送给 Agent，待送回批注已保留，请重试。');
        return;
      }
      useStore.getState().showNotice(`已按 ${payload.length} 条批注发送修改请求`);
      setDraftBody('');
      setDraftTarget(null);
      onClearComments();
    } catch (error) {
      const message = errorInfo(error).message || '按批注改发送失败，请重试。';
      setSubmitError(message);
      useStore.getState().showNotice(`提交失败：${message}`);
    } finally {
      setSubmitting(false);
    }
  };

  if (!files.length) {
    return (
      <EmptyState borderless title="暂无可展示的改动" description="工作区目前没有未提交变更。" />
    );
  }

  return (
    <>
      <div className="changes-toolbar">
        <div className="changes-toolbar-left">
          <span className="changes-toolbar-label">{`全部文件 ${files.length}`}</span>
          <ActionButton
            size="xs"
            variant="ghost"
            label={allCollapsed ? '全部展开' : '全部折叠'}
            onClick={toggleAllCollapsed}
          />
        </div>
        {onChangeDiffMode && (
          <div className="changes-toolbar-right">
            <DiffModeSwitch diffMode="all" onChange={onChangeDiffMode} />
          </div>
        )}
      </div>
      <div className="multi-file-diff" role="region" aria-label="全部文件统一差异视图">
        {comments.length > 0 && (
          <div className="multi-diff-batch-bar">
            <StatusPill size="sm" tone="warn">
              {`待提交跨文件评论：${comments.length} 条`}
            </StatusPill>
            <div className="work-toolbar-actions">
              <ActionButton
                size="xs"
                variant="ghost"
                label="清空"
                disabled={submitting}
                onClick={onClearComments}
              />
              <ActionButton
                size="xs"
                variant="primary"
                label={submitting ? '提交中…' : `按批注改 (${comments.length})`}
                disabled={submitting}
                onClick={() => void submitAllComments()}
              />
            </div>
          </div>
        )}
        {submitError && (
          <p className="changes-progress changes-alert" role="alert">
            {submitError}
          </p>
        )}
        {files.map((file) => {
          const isTarget = draftTarget?.path === file.path;
          return (
            <MultiDiffFileCard
              key={file.path}
              file={file}
              diff={parsedMap.get(normalizePath(file.path))}
              scoped={scoped}
              canUndo={canUndo}
              sessionId={sessionId}
              isCollapsed={Boolean(collapsed[file.path])}
              isReviewed={reviewedPaths.has(file.path)}
              fileCommentsCount={comments.filter((item) => item.path === file.path).length}
              draftTargetLine={isTarget ? draftTarget.line : null}
              draftTargetSnippet={isTarget ? draftTarget.snippet : ''}
              draftBody={isTarget ? draftBody : ''}
              submitting={submitting}
              onToggleCollapse={toggleCollapse}
              onToggleReviewed={onToggleReviewed}
              onSelectSingleFile={onSelectSingleFile}
              onStartComment={setDraftTarget}
              onCancelComment={() => setDraftTarget(null)}
              onChangeDraftBody={setDraftBody}
              onQueueComment={addDraftComment}
              onSubmitWithDraft={() => {
                const extra = makeDraftComment();
                if (extra) void submitAllComments(extra);
              }}
            />
          );
        })}
      </div>
    </>
  );
});
