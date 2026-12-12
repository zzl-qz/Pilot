import { memo, useMemo, useState } from 'react';
import type { ChangeFile, DiffFile } from '../../../types/core.js';
import { normalizePath, parseDiff } from '../../../lib/diff.js';
import { errorInfo } from '../../../lib/errors.js';
import { useStore } from '../../../store.js';
import { ActionButton } from '../../ui/ActionButton.js';
import { EmptyState } from '../../ui/EmptyState.js';
import { StatusPill } from '../../ui/StatusPill.js';
import type { ReviewReport } from './shared.jsx';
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
  reviewedPaths: Set<string>;
  comments: QueuedDiffComment[];
  onAddComment: (comment: QueuedDiffComment) => void;
  onClearComments: () => void;
  onToggleReviewed: (path: string) => void;
  onSelectSingleFile: (path: string) => void;
}
/** 全部文件连续统一多文件 Diff 视图：一页滚动审阅全部改动，并支持跨文件批量收集行级评论一键交给 Agent。 */ export const MultiFileDiffView =
  memo(function MultiFileDiffView({
    report,
    files,
    scoped,
    reviewedPaths,
    comments,
    onAddComment,
    onClearComments,
    onToggleReviewed,
    onSelectSingleFile,
  }: MultiFileDiffViewProps) {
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
    const toggleCollapse = (filePath: string) => {
      setCollapsed((prev) => ({ ...prev, [filePath]: !prev[filePath] }));
    };
    const addDraftComment = () => {
      const text = draftBody.trim();
      if (!draftTarget || !text) return;
      onAddComment({
        id: `${draftTarget.path}:${draftTarget.line}:${Date.now()}`,
        path: draftTarget.path,
        line: draftTarget.line,
        snippet: draftTarget.snippet,
        body: text,
      });
      setDraftBody('');
      setDraftTarget(null);
      setSubmitError('');
    };
    const submitAllComments = async () => {
      if (!comments.length || submitting) return;
      setSubmitting(true);
      setSubmitError('');
      try {
        const accepted = await submitQueuedDiffComments(comments);
        if (!accepted) {
          setSubmitError('未能将评审意见发送给 Agent，待送回批注已保留，请重试。');
          return;
        }
        useStore.getState().showNotice(`已按 ${comments.length} 条批注发送修改请求`);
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
      <div className="multi-file-diff" role="region" aria-label="全部文件统一差异视图">
        {' '}
        {comments.length > 0 && (
          <div className="multi-diff-batch-bar">
            {' '}
            <StatusPill size="sm" tone="warn">
              {`待提交跨文件评论：${comments.length} 条`}
            </StatusPill>{' '}
            <div className="work-toolbar-actions">
              {' '}
              <ActionButton
                size="xs"
                variant="ghost"
                label="清空"
                disabled={submitting}
                onClick={onClearComments}
              />{' '}
              <ActionButton
                size="xs"
                variant="primary"
                label={submitting ? '提交中…' : `按批注改 (${comments.length})`}
                disabled={submitting}
                onClick={() => {
                  void submitAllComments();
                }}
              />{' '}
            </div>{' '}
          </div>
        )}
        {submitError && (
          <p className="changes-progress changes-alert" role="alert">
            {submitError}
          </p>
        )}
        {files.map((file) => {
          const diff = parsedMap.get(normalizePath(file.path));
          const isCollapsed = Boolean(collapsed[file.path]);
          const isReviewed = reviewedPaths.has(file.path);
          const fileComments = comments.filter((item) => item.path === file.path);
          return (
            <section
              key={file.path}
              className={`multi-diff-file${isReviewed ? ' is-reviewed' : ''}`}
            >
              {' '}
              <header className="multi-diff-file-head">
                {' '}
                <ActionButton
                  size="xs"
                  variant="ghost"
                  label={isCollapsed ? '展开' : '折叠'}
                  onClick={() => toggleCollapse(file.path)}
                />{' '}
                <code className="multi-diff-file-path" title={file.path}>
                  {file.path}
                </code>{' '}
                <StatusPill size="sm" mono>
                  {file.status || 'M'}
                </StatusPill>{' '}
                {(file.added != null || file.removed != null) && (
                  <span className="changes-line-counts">
                    {' '}
                    <span className="add">+{file.added ?? 0}</span>{' '}
                    <span className="del">−{file.removed ?? 0}</span>{' '}
                  </span>
                )}
                {fileComments.length > 0 && (
                  <StatusPill size="sm" tone="info">
                    {fileComments.length}
                    条评论
                  </StatusPill>
                )}
                <div className="work-toolbar-actions">
                  {' '}
                  <ActionButton
                    size="xs"
                    variant={isReviewed ? 'secondary' : 'ghost'}
                    label={isReviewed ? '已审阅' : '标为已审阅'}
                    onClick={() => onToggleReviewed(file.path)}
                  />{' '}
                  <ActionButton
                    size="xs"
                    variant="ghost"
                    label="单文件精查"
                    onClick={() => onSelectSingleFile(file.path)}
                  />{' '}
                </div>{' '}
              </header>{' '}
              {!isCollapsed && (
                <div className="multi-diff-file-body change-diff">
                  {' '}
                  {diff && diff.lines.length > 0 ? (
                    <div className="diff-unified-table">
                      {' '}
                      {diff.lines.slice(0, 600).map((line, index) => {
                        const lineNo = line.kind === 'del' ? line.old : line.next;
                        let sign = '';
                        if (line.kind === 'add') sign = '+';
                        else if (line.kind === 'del') sign = '−';
                        const targetLine = lineNo ?? index + 1;
                        return (
                          <div key={index} className={`diff-line is-${line.kind}`}>
                            {' '}
                            {line.kind === 'hunk' ? (
                              <span className="n" aria-hidden="true" />
                            ) : (
                              <ActionButton
                                size="xs"
                                variant="ghost"
                                className={`n multi-diff-gutter-btn${line.kind === 'del' ? ' is-old' : ''}`}
                                label={String(lineNo ?? '')}
                                aria-label={`评论 ${file.path} 第 ${targetLine} 行`}
                                title="点击行号添加跨文件评论"
                                onClick={() =>
                                  setDraftTarget({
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
                            <code className="diff-code">{line.text}</code>{' '}
                          </div>
                        );
                      })}
                      {diff.lines.length > 600 && (
                        <p className="work-hint">
                          该文件差异超过 600 行，点击右上角「单文件精查」查看完整补丁。
                        </p>
                      )}
                    </div>
                  ) : (
                    <p className="work-hint">
                      {' '}
                      {file.status === '??'
                        ? '未跟踪新文件，请点击「单文件精查」查看全文。'
                        : '当前汇总补丁未包含此文件细节，请点击「单文件精查」按需加载。'}
                    </p>
                  )}
                  {draftTarget?.path === file.path && (
                    <div className="multi-diff-comment-draft">
                      {' '}
                      <small>
                        评论{' '}
                        <code>
                          {file.path}:{draftTarget.line}
                        </code>
                      </small>{' '}
                      <textarea
                        rows={2}
                        placeholder="输入针对这一行的修改意见（Cmd/Ctrl+Enter 按批注改）…"
                        value={draftBody}
                        onChange={(event) => setDraftBody(event.target.value)}
                        onKeyDown={(event) => {
                          if (
                            !event.nativeEvent?.isComposing &&
                            event.keyCode !== 229 &&
                            (event.metaKey || event.ctrlKey) &&
                            event.key === 'Enter' &&
                            draftBody.trim()
                          ) {
                            event.preventDefault();
                            const nextItem: QueuedDiffComment = {
                              id: `${draftTarget.path}:${draftTarget.line}:${Date.now()}`,
                              path: draftTarget.path,
                              line: draftTarget.line,
                              snippet: draftTarget.snippet,
                              body: draftBody.trim(),
                            };
                            void submitQueuedDiffComments([...comments, nextItem]).then((ok) => {
                              if (ok) {
                                setDraftBody('');
                                setDraftTarget(null);
                                onClearComments();
                                useStore.getState().showNotice('已按批注发送修改请求');
                              }
                            });
                          }
                        }}
                      />{' '}
                      <div className="work-toolbar-actions">
                        {' '}
                        <ActionButton
                          size="xs"
                          variant="ghost"
                          label="取消"
                          onClick={() => setDraftTarget(null)}
                        />{' '}
                        <ActionButton
                          size="xs"
                          variant="secondary"
                          label="加入批注列表"
                          disabled={!draftBody.trim()}
                          onClick={addDraftComment}
                        />{' '}
                        <ActionButton
                          size="xs"
                          variant="primary"
                          label="按批注改"
                          disabled={!draftBody.trim() || submitting}
                          onClick={() => {
                            const nextItem: QueuedDiffComment = {
                              id: `${draftTarget.path}:${draftTarget.line}:${Date.now()}`,
                              path: draftTarget.path,
                              line: draftTarget.line,
                              snippet: draftTarget.snippet,
                              body: draftBody.trim(),
                            };
                            setSubmitting(true);
                            void submitQueuedDiffComments([...comments, nextItem])
                              .then((ok) => {
                                if (ok) {
                                  setDraftBody('');
                                  setDraftTarget(null);
                                  onClearComments();
                                  useStore.getState().showNotice('已按批注发送修改请求');
                                }
                              })
                              .finally(() => setSubmitting(false));
                          }}
                        />{' '}
                      </div>{' '}
                    </div>
                  )}
                </div>
              )}
            </section>
          );
        })}
      </div>
    );
  });
