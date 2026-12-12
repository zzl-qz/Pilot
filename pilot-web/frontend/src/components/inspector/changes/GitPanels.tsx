import { memo, useCallback, useEffect, useRef, useState } from 'react';
import type { GitBranchReport, GitCommitLogReport, GitStashReport } from '../../../types/api.js';
import { api } from '../../../api.js';
import { errorInfo } from '../../../lib/errors.js';
import { shortcut } from '../../../lib/interaction.js';
import { useStore } from '../../../store.js';
import { ActionButton } from '../../ui/ActionButton.js';
export type GitActionRunner = (
  action: () => Promise<{
    ok: boolean;
    error: string | null;
  } | null>,
  successText?: string,
  fallbackError?: string,
  refreshTools?: boolean,
) => Promise<boolean>;
/** 集中管理本地分支/stash 查询、串行 Git 操作与提交历史版本号，避免主变更面板承担 Git 细节状态。 */ export function useGitTools(
  sessionId: string | null,
  workspace: string,
) {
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
/** 独立持有 commitMessage 与折叠状态，默认单行收折（32–36px），键入提交说明时不触发 4,000 行 diff 重渲染。 */ export const GitCommitBar =
  memo(function GitCommitBar({
    sessionId,
    fileCount,
    selectedPaths,
    allPaths,
    openRequest = 0,
    onSelectAll,
    onClearSelection,
    onCommitted,
    onBusyChange,
  }: {
    sessionId: string;
    fileCount: number;
    selectedPaths: string[];
    allPaths: string[];
    openRequest?: number;
    onSelectAll: (paths: string[]) => void;
    onClearSelection: () => void;
    onCommitted: () => void;
    onBusyChange: (committing: boolean) => void;
  }) {
    const [open, setOpen] = useState(false);
    const [commitMessage, setCommitMessage] = useState('');
    const [committing, setCommitting] = useState(false);
    const [drafting, setDrafting] = useState(false);
    const [commitFeedback, setCommitFeedback] = useState<{
      text: string;
      error?: boolean;
    } | null>(null);
    const inputRef = useRef<HTMLTextAreaElement>(null);
    useEffect(() => {
      setOpen(false);
      setCommitMessage('');
      setCommitFeedback(null);
    }, [sessionId]);
    useEffect(() => {
      if (!openRequest) return;
      setOpen(true);
      requestAnimationFrame(() => inputRef.current?.focus());
    }, [openRequest]);
    const setCommittingState = (value: boolean) => {
      setCommitting(value);
      onBusyChange(value);
    };
    const generateDraft = async () => {
      if (!sessionId || drafting || !selectedPaths.length) return;
      setDrafting(true);
      setCommitFeedback(null);
      try {
        const res = await api.gitDraftMessage(sessionId, { paths: selectedPaths, all: false });
        if (res?.message) setCommitMessage(res.message);
      } catch (error) {
        setCommitFeedback({ text: errorInfo(error).message || '生成草稿失败', error: true });
      } finally {
        setDrafting(false);
      }
    };
    const submitCommit = async () => {
      if (!sessionId || committing || useStore.getState().running) return;
      const message = commitMessage.trim();
      if (!selectedPaths.length) {
        setCommitFeedback({ text: '请先勾选至少一个要提交的文件。', error: true });
        return;
      }
      if (!message) {
        setCommitFeedback({ text: '请填写提交说明。', error: true });
        return;
      }
      setCommittingState(true);
      setCommitFeedback(null);
      try {
        const res = await api.gitCommit(sessionId, { paths: selectedPaths, all: false, message });
        if (!res?.ok) {
          setCommitFeedback({ text: res?.error || '提交失败', error: true });
          return;
        }
        setCommitMessage('');
        setOpen(false);
        setCommitFeedback({
          text: `已提交 ${res.shortHash || ''}：${res.subject || message.split('\n')[0]}`,
        });
        useStore.getState().showNotice(`Git 提交成功（${res.shortHash || 'HEAD'}）`);
        await useStore.getState().loadChanges();
        onCommitted();
      } catch (error) {
        setCommitFeedback({ text: errorInfo(error).message || '提交失败', error: true });
      } finally {
        setCommittingState(false);
      }
    };
    return (
      <div className={`git-commit-bar${open ? ' is-open' : ''}`} id="git-commit-panel">
        {' '}
        <div className="git-commit-head">
          {' '}
          <div className="git-commit-summary">
            {' '}
            <span className="git-commit-count">
              {`已选 ${selectedPaths.length}/${fileCount} 个改动文件`}
            </span>{' '}
            {!open && commitFeedback && (
              <span
                className={`git-commit-feedback${commitFeedback.error ? ' is-error' : ' is-ok'}`}
                role={commitFeedback.error ? 'alert' : 'status'}
              >
                {' '}
                {commitFeedback.text}
              </span>
            )}
          </div>{' '}
          <ActionButton
            size="xs"
            variant={open ? 'ghost' : 'subtle'}
            className="git-commit-toggle"
            aria-expanded={open}
            aria-controls="git-commit-drawer"
            label={open ? '收起' : '准备提交'}
            onClick={() => {
              setOpen((prev) => {
                const next = !prev;
                if (next) requestAnimationFrame(() => inputRef.current?.focus());
                return next;
              });
            }}
          />{' '}
        </div>{' '}
        {open && (
          <div id="git-commit-drawer" className="git-commit-drawer">
            {' '}
            <textarea
              ref={inputRef}
              className="git-commit-input"
              rows={2}
              aria-label="Git 提交说明"
              placeholder={`输入提交说明（${shortcut('Enter')} 提交选中文件）`}
              disabled={committing}
              value={commitMessage}
              onChange={(event) => setCommitMessage(event.target.value)}
              onKeyDown={(event) => {
                if (
                  !event.nativeEvent.isComposing &&
                  event.keyCode !== 229 &&
                  event.key === 'Escape'
                ) {
                  event.preventDefault();
                  event.stopPropagation();
                  setOpen(false);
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
            />{' '}
            <div className="git-commit-foot">
              {' '}
              <div className="git-commit-select-actions">
                {' '}
                <ActionButton
                  size="xs"
                  variant="ghost"
                  label="全选"
                  disabled={committing}
                  onClick={() => onSelectAll(allPaths)}
                />{' '}
                <ActionButton
                  size="xs"
                  variant="ghost"
                  label="清空"
                  disabled={committing}
                  onClick={onClearSelection}
                />{' '}
                <ActionButton
                  size="xs"
                  variant="ghost"
                  label={drafting ? '生成中…' : '生成草稿'}
                  title="根据选中改动自动生成提交说明"
                  disabled={committing || drafting || !selectedPaths.length}
                  onClick={() => void generateDraft()}
                />{' '}
              </div>{' '}
              <div className="git-commit-submit-actions">
                {' '}
                {commitFeedback && (
                  <span
                    className={`git-commit-feedback${commitFeedback.error ? ' is-error' : ' is-ok'}`}
                    role={commitFeedback.error ? 'alert' : 'status'}
                  >
                    {' '}
                    {commitFeedback.text}
                  </span>
                )}
                <ActionButton
                  size="xs"
                  variant="primary"
                  label={committing ? '提交中…' : `提交 (${selectedPaths.length})`}
                  isLoading={committing}
                  disabled={committing || !selectedPaths.length || !commitMessage.trim()}
                  onClick={() => void submitCommit()}
                />{' '}
              </div>{' '}
            </div>{' '}
          </div>
        )}
      </div>
    );
  });
/** 独立持有 stashMessage 状态，键入 stash 说明时不触发 DiffView 重渲染。 */ export const GitToolsDrawer =
  memo(function GitToolsDrawer({
    sessionId,
    workspace,
    branches,
    stashes,
    gitBusy,
    running,
    onLoadTools,
    onRunGitAction,
  }: {
    sessionId: string;
    workspace: string;
    branches: GitBranchReport | null;
    stashes: GitStashReport | null;
    gitBusy: boolean;
    running: boolean;
    onLoadTools: () => Promise<void>;
    onRunGitAction: GitActionRunner;
  }) {
    const [open, setOpen] = useState(false);
    const [stashMessage, setStashMessage] = useState('');
    useEffect(() => {
      setStashMessage('');
    }, [sessionId, workspace]);
    return (
      <details
        className="git-history-box"
        open={open}
        onToggle={(event) => {
          setOpen(event.currentTarget.open);
          if (event.currentTarget.open) void onLoadTools();
        }}
      >
        {' '}
        <summary>本地 Git 工具{branches?.current ? ` · ${branches.current}` : ''}</summary>{' '}
        <div className="git-history-list git-tools-body">
          {' '}
          <label className="git-tools-branch">
            {' '}
            <span>切换分支</span>{' '}
            <select
              aria-label="切换本地分支"
              disabled={gitBusy || running || !branches?.branches?.length}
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
              {' '}
              {!branches?.current && (
                <option value="" disabled>
                  游离 HEAD
                </option>
              )}
              {(branches?.branches || []).map((branch) => (
                <option key={branch} value={branch}>
                  {branch}
                </option>
              ))}
            </select>{' '}
          </label>{' '}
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
            {' '}
            <input
              aria-label="stash 说明"
              placeholder="可选：输入 stash 说明"
              value={stashMessage}
              onChange={(event) => setStashMessage(event.target.value)}
              disabled={gitBusy || running}
            />{' '}
            <ActionButton
              type="submit"
              size="sm"
              variant="secondary"
              label="保存 stash"
              disabled={gitBusy || running}
            />{' '}
          </form>{' '}
          {stashes && !stashes.stashes.length && (
            <p className="git-history-empty">暂无本地暂存（stash）。</p>
          )}
          {(stashes?.stashes || []).map((stash) => (
            <div key={stash.reference} className="git-history-item git-tools-stash-row">
              {' '}
              <code className="git-history-hash">{stash.reference}</code>{' '}
              <span className="git-history-subject" title={stash.message}>
                {stash.message}
              </span>{' '}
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
              />{' '}
            </div>
          ))}
        </div>{' '}
      </details>
    );
  });
export const GitHistoryDrawer = memo(function GitHistoryDrawer({
  sessionId,
  isGit,
  refreshRevision,
}: {
  sessionId: string;
  isGit: boolean;
  refreshRevision: number;
}) {
  const [open, setOpen] = useState(false);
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
    if (open && isGit && sessionId) void loadGitLog();
  }, [open, isGit, sessionId, refreshRevision, loadGitLog]);
  return (
    <details
      className="git-history-box"
      open={open}
      onToggle={(event) => setOpen(event.currentTarget.open)}
    >
      {' '}
      <summary>
        {' '}
        <span>近期提交{gitLog?.branch ? ` · ${gitLog.branch}` : ''}</span>{' '}
        {open && (
          <ActionButton
            size="xs"
            variant="ghost"
            label="刷新"
            disabled={loading}
            onClick={(event) => {
              event.preventDefault();
              event.stopPropagation();
              void loadGitLog();
            }}
          />
        )}
      </summary>{' '}
      {loading && !gitLog && <p className="git-history-empty">读取提交历史中…</p>}
      {gitLog && !gitLog.commits.length && (
        <p className="git-history-empty">当前仓库尚无提交记录。</p>
      )}
      {gitLog && gitLog.commits.length > 0 && (
        <ul className="git-history-list">
          {' '}
          {gitLog.commits.map((entry) => (
            <li
              key={entry.hash}
              className="git-history-item"
              title={`${entry.hash} · ${entry.author} · ${entry.date}`}
            >
              {' '}
              <code className="git-history-hash">{entry.shortHash}</code>{' '}
              <span className="git-history-subject">{entry.subject}</span>{' '}
              <span className="git-history-meta">{entry.author}</span>{' '}
            </li>
          ))}
        </ul>
      )}
    </details>
  );
});
