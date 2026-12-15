import { memo, useCallback, useEffect, useRef, useState } from 'react';
import type { GitBranchReport, GitCommitLogReport, GitStashReport } from '../../../types/api.js';
import { api } from '../../../api.js';
import { errorInfo } from '../../../lib/errors.js';
import { shortcut } from '../../../lib/interaction.js';
import { useStore } from '../../../store.js';
import { Icon } from '../../Icon.jsx';
import { ActionButton } from '../../ui/ActionButton.js';
import { IconActionButton } from '../../ui/IconActionButton.js';
import { SelectField } from '../../ui/SelectField.js';
import type { GitFeedbackBanner } from './shared.jsx';
export type GitActionRunner = (
  action: () => Promise<{
    ok: boolean;
    error: string | null;
  } | null>,
  successText?: string,
  fallbackError?: string,
  refreshTools?: boolean,
) => Promise<boolean>;
/** 集中管理本地分支/stash 查询、串行 Git 操作与提交历史版本号，避免主变更面板承担 Git 细节状态。 */
export function useGitTools(sessionId: string | null, workspace: string) {
  const [historyRevision, setHistoryRevision] = useState(0);
  const [branches, setBranches] = useState<GitBranchReport | null>(null);
  const [stashes, setStashes] = useState<GitStashReport | null>(null);
  const [gitBusy, setGitBusy] = useState(false);
  const [gitError, setGitError] = useState('');
  const [gitFeedback, setGitFeedback] = useState('');
  const loadGitTools = useCallback(async () => {
    if (!sessionId) return;
    try {
      const [branchReport, stashReport] = await Promise.all([
        api.gitBranches(sessionId),
        api.gitStashes(sessionId),
      ]);
      setBranches(branchReport);
      setStashes(stashReport);
      const err = branchReport?.error || stashReport?.error || '';
      if (err) setGitError(err);
    } catch (error) {
      setGitError(errorInfo(error).message || '读取 Git 状态失败');
    }
  }, [sessionId]);
  useEffect(() => {
    setBranches(null);
    setStashes(null);
    setGitError('');
    setGitFeedback('');
  }, [sessionId, workspace]);
  const clearGitFeedback = useCallback(() => {
    setGitError('');
    setGitFeedback('');
  }, []);
  const bumpHistory = useCallback(() => {
    setHistoryRevision((value) => value + 1);
  }, []);
  const runGitAction = useCallback<GitActionRunner>(
    async (action, successText, fallbackError = 'Git 操作失败', refreshTools = true) => {
      if (gitBusy || useStore.getState().running) return false;
      setGitBusy(true);
      setGitError('');
      setGitFeedback('');
      try {
        const result = await action();
        if (!result?.ok) {
          setGitError(result?.error || fallbackError);
          return false;
        }
        if (successText) setGitFeedback(successText);
        await useStore.getState().loadChanges();
        if (refreshTools) await loadGitTools();
        setHistoryRevision((value) => value + 1);
        return true;
      } catch (error) {
        setGitError(errorInfo(error).message || fallbackError);
        return false;
      } finally {
        setGitBusy(false);
      }
    },
    [gitBusy, loadGitTools],
  );
  return {
    branches,
    stashes,
    gitBusy,
    gitError,
    gitFeedback,
    historyRevision,
    loadGitTools,
    runGitAction,
    clearGitFeedback,
    bumpHistory,
  };
}

/** 独立持有 commitMessage 状态并呈现在底部按需抽屉中，键入提交说明时不触发 Diff 重渲染。 */
export const GitCommitBar = memo(function GitCommitBar({
  sessionId,
  fileCount,
  selectedPaths,
  allPaths,
  onSelectAll,
  onClearSelection,
  onCommitted,
  onFeedback,
  onClose,
  onBusyChange,
}: {
  sessionId: string;
  fileCount: number;
  selectedPaths: string[];
  allPaths: string[];
  onSelectAll: (paths: string[]) => void;
  onClearSelection: () => void;
  onCommitted: () => void;
  onFeedback?: (feedback: GitFeedbackBanner) => void;
  onClose?: () => void;
  onBusyChange: (committing: boolean) => void;
}) {
  const [commitMessage, setCommitMessage] = useState('');
  const [committing, setCommitting] = useState(false);
  const [drafting, setDrafting] = useState(false);
  const [commitError, setCommitError] = useState('');
  const inputRef = useRef<HTMLTextAreaElement>(null);

  useEffect(() => {
    setCommitMessage('');
    setCommitError('');
  }, [sessionId]);

  useEffect(() => {
    requestAnimationFrame(() => inputRef.current?.focus());
  }, []);

  const setCommittingState = (value: boolean) => {
    setCommitting(value);
    onBusyChange(value);
  };

  const generateDraft = async () => {
    if (!sessionId || drafting || !selectedPaths.length) return;
    setDrafting(true);
    setCommitError('');
    try {
      const res = await api.gitDraftMessage(sessionId, { paths: selectedPaths, all: false });
      if (res?.message) setCommitMessage(res.message);
    } catch (error) {
      setCommitError(errorInfo(error).message || '生成草稿失败');
    } finally {
      setDrafting(false);
    }
  };

  const submitCommit = async () => {
    if (!sessionId || committing || useStore.getState().running) return;
    const message = commitMessage.trim();
    if (!selectedPaths.length) {
      setCommitError('请先勾选至少一个要提交的文件。');
      return;
    }
    if (!message) {
      setCommitError('请填写提交说明。');
      return;
    }
    setCommittingState(true);
    setCommitError('');
    try {
      const res = await api.gitCommit(sessionId, { paths: selectedPaths, all: false, message });
      if (!res?.ok) {
        setCommitError(res?.error || '提交失败');
        return;
      }
      setCommitMessage('');
      const summary = `已提交 ${res.shortHash || ''}：${res.subject || message.split('\n')[0]}`;
      onFeedback?.({ text: summary });
      useStore.getState().showNotice(`Git 提交成功（${res.shortHash || 'HEAD'}）`);
      await useStore.getState().loadChanges();
      onCommitted();
      onClose?.();
    } catch (error) {
      setCommitError(errorInfo(error).message || '提交失败');
    } finally {
      setCommittingState(false);
    }
  };

  return (
    <div id="git-commit-panel" className="review-drawer-sheet-body git-commit-bar is-open" role="region" aria-label="提交改动">
      <div className="review-drawer-sheet-head">
        <span className="git-commit-count">{`已选 ${selectedPaths.length}/${fileCount} 个改动文件`}</span>
        <div className="git-commit-select-actions">
          <ActionButton
            size="xs"
            variant="ghost"
            label="全选"
            disabled={committing}
            onClick={() => onSelectAll(allPaths)}
          />
          <ActionButton
            size="xs"
            variant="ghost"
            label="清空"
            disabled={committing}
            onClick={onClearSelection}
          />
          {onClose && (
            <IconActionButton
              size="xs"
              variant="ghost"
              label="收起提交框"
              icon={<Icon name="close" />}
              disabled={committing}
              onClick={onClose}
            />
          )}
        </div>
      </div>
      <div id="git-commit-drawer" className="git-commit-drawer">
        <textarea
          ref={inputRef}
          className="git-commit-input"
          rows={2}
          aria-label="Git 提交说明"
          placeholder={`输入提交说明（${shortcut('Enter')} 提交选中文件）`}
          disabled={committing}
          value={commitMessage}
          onChange={(event) => {
            setCommitMessage(event.target.value);
            if (commitError) setCommitError('');
          }}
          onKeyDown={(event) => {
            if (!event.nativeEvent.isComposing && event.keyCode !== 229 && event.key === 'Escape') {
              event.preventDefault();
              event.stopPropagation();
              onClose?.();
              return;
            }
            if (
              !event.nativeEvent.isComposing &&
              event.keyCode !== 229 &&
              (event.metaKey || event.ctrlKey) &&
              event.key === 'Enter'
            ) {
              event.preventDefault();
              void submitCommit();
            }
          }}
        />
        <div className="git-commit-foot">
          <ActionButton
            size="xs"
            variant="ghost"
            label={drafting ? '生成中…' : '生成草稿'}
            title="根据选中改动自动生成提交说明"
            disabled={committing || drafting || !selectedPaths.length}
            onClick={() => void generateDraft()}
          />
          <div className="git-commit-submit-actions">
            {commitError && (
              <span className="git-commit-feedback is-error" role="alert">
                {commitError}
              </span>
            )}
            <ActionButton
              size="xs"
              variant="primary"
              label={committing ? '提交中…' : `提交 (${selectedPaths.length})`}
              isLoading={committing}
              disabled={committing || !selectedPaths.length || !commitMessage.trim()}
              onClick={() => void submitCommit()}
            />
          </div>
        </div>
      </div>
    </div>
  );
});

/** 独立持有 stashMessage 状态：展示切换本地分支、暂存 stash 与修改上次提交入口。 */
export const GitToolsDrawer = memo(function GitToolsDrawer({
  sessionId,
  workspace,
  branches,
  stashes,
  gitBusy,
  running,
  onLoadTools,
  onOpenAmend,
  onClose,
  onRunGitAction,
}: {
  sessionId: string;
  workspace: string;
  branches: GitBranchReport | null;
  stashes: GitStashReport | null;
  gitBusy: boolean;
  running: boolean;
  onLoadTools: () => Promise<void>;
  onOpenAmend?: () => void;
  onClose?: () => void;
  onRunGitAction: GitActionRunner;
}) {
  const [stashMessage, setStashMessage] = useState('');
  useEffect(() => {
    setStashMessage('');
  }, [sessionId, workspace]);

  const branchList = Array.isArray(branches?.branches) ? branches.branches : [];
  const stashList = Array.isArray(stashes?.stashes) ? stashes.stashes : [];

  return (
    <div
      id="git-tools-drawer"
      className="review-drawer-sheet-body"
      role="region"
      aria-label="本地 Git 工具"
      onKeyDown={(event) => {
        if (!event.nativeEvent.isComposing && event.keyCode !== 229 && event.key === 'Escape') {
          event.preventDefault();
          event.stopPropagation();
          onClose?.();
        }
      }}
    >
      <div className="review-drawer-sheet-head">
        <span className="review-drawer-sheet-title">
          {`本地 Git 工具${branches?.current ? ` · ${branches.current}` : ''}`}
        </span>
        <div className="git-commit-select-actions">
          {onOpenAmend && (
            <ActionButton
              size="xs"
              variant="ghost"
              label="修改上次提交"
              disabled={gitBusy || running}
              onClick={onOpenAmend}
            />
          )}
          <ActionButton
            size="xs"
            variant="ghost"
            label="刷新"
            disabled={gitBusy}
            onClick={() => void onLoadTools()}
          />
          {onClose && (
            <IconActionButton
              size="xs"
              variant="ghost"
              label="关闭本地 Git 工具"
              icon={<Icon name="close" />}
              onClick={onClose}
            />
          )}
        </div>
      </div>
      <div className="git-history-list git-tools-body">
        <div className="git-tools-branch">
          <SelectField
            label="切换分支"
            size="sm"
            aria-label="切换本地分支"
            disabled={gitBusy || running || !branchList.length}
            value={branches?.current || ''}
            onChange={(event) => {
              const target = event.target.value;
              if (!target || target === branches?.current) return;
              void onRunGitAction(
                () => api.gitSwitch(sessionId, target),
                `已切换到分支 ${target}`,
              );
            }}
          >
            {!branches?.current && (
              <option value="" disabled>
                游离 HEAD
              </option>
            )}
            {branchList.map((branch) => (
              <option key={branch} value={branch}>
                {branch}
              </option>
            ))}
          </SelectField>
        </div>
        <form
          className="git-tools-stash-form"
          onSubmit={(event) => {
            event.preventDefault();
            void onRunGitAction(async () => {
              const result = await api.gitStashPush(sessionId, stashMessage);
              if (result?.ok) setStashMessage('');
              return result;
            }, '已保存本地暂存（stash）');
          }}
        >
          <input
            aria-label="stash 说明"
            placeholder="可选：输入 stash 说明"
            value={stashMessage}
            onChange={(event) => setStashMessage(event.target.value)}
            disabled={gitBusy || running}
          />
          <ActionButton
            type="submit"
            size="sm"
            variant="secondary"
            label="保存 stash"
            disabled={gitBusy || running}
          />
        </form>
        {stashes && !stashList.length && (
          <p className="git-history-empty">暂无本地暂存（stash）。</p>
        )}
        {stashList.map((stash) => (
          <div key={stash.reference} className="git-history-item git-tools-stash-row">
            <code className="git-history-hash">{stash.reference}</code>
            <span className="git-history-subject" title={stash.message}>
              {stash.message}
            </span>
            <ActionButton
              size="xs"
              variant="ghost"
              label="弹出"
              disabled={gitBusy || running}
              onClick={() =>
                void onRunGitAction(
                  () => api.gitStashPop(sessionId, stash.reference),
                  `已弹出 ${stash.reference}`,
                )
              }
            />
          </div>
        ))}
      </div>
    </div>
  );
});

export const GitHistoryDrawer = memo(function GitHistoryDrawer({
  sessionId,
  isGit,
  refreshRevision,
  onClose,
}: {
  sessionId: string;
  isGit: boolean;
  refreshRevision: number;
  onClose?: () => void;
}) {
  const [gitLog, setGitLog] = useState<GitCommitLogReport | null>(null);
  const [loading, setLoading] = useState(false);

  const loadGitLog = useCallback(async () => {
    if (!sessionId || !isGit) return;
    setLoading(true);
    try {
      const data = await api.gitLog(sessionId, 15);
      setGitLog(data);
    } catch {
      /* 历史读取失败不阻塞变更审阅 */
    } finally {
      setLoading(false);
    }
  }, [sessionId, isGit]);

  useEffect(() => {
    setGitLog(null);
  }, [sessionId]);

  useEffect(() => {
    if (isGit && sessionId) void loadGitLog();
  }, [isGit, sessionId, refreshRevision, loadGitLog]);

  const commits = Array.isArray(gitLog?.commits) ? gitLog.commits : [];

  return (
    <div
      id="git-history-drawer"
      className="review-drawer-sheet-body"
      role="region"
      aria-label="近期提交"
      onKeyDown={(event) => {
        if (!event.nativeEvent.isComposing && event.keyCode !== 229 && event.key === 'Escape') {
          event.preventDefault();
          event.stopPropagation();
          onClose?.();
        }
      }}
    >
      <div className="review-drawer-sheet-head">
        <span className="review-drawer-sheet-title">
          {`近期提交${gitLog?.branch ? ` · ${gitLog.branch}` : ''}`}
        </span>
        <div className="git-commit-select-actions">
          <ActionButton
            size="xs"
            variant="ghost"
            label="刷新"
            disabled={loading}
            onClick={() => void loadGitLog()}
          />
          {onClose && (
            <IconActionButton
              size="xs"
              variant="ghost"
              label="关闭近期提交"
              icon={<Icon name="close" />}
              onClick={onClose}
            />
          )}
        </div>
      </div>
      {loading && !gitLog && <p className="git-history-empty">读取提交历史中…</p>}
      {gitLog && !commits.length && (
        <p className="git-history-empty">当前仓库尚无提交记录。</p>
      )}
      {commits.length > 0 && (
        <ul className="git-history-list">
          {commits.map((entry) => (
            <li
              key={entry.hash}
              className="git-history-item"
              title={`${entry.hash} · ${entry.author} · ${entry.date}`}
            >
              <code className="git-history-hash">{entry.shortHash}</code>
              <span className="git-history-subject">{entry.subject}</span>
              <span className="git-history-meta">{entry.author}</span>
            </li>
          ))}
        </ul>
      )}
    </div>
  );
});
