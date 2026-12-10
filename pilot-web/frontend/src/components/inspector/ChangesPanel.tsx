import type { ChangeFile, DiffFile } from '../../types/core.js';
import { useCallback, useEffect, useMemo, useRef, useState } from 'react';
import { useStore } from '../../store.js';
import { api } from '../../api.js';
import { ReviewActions } from '../ReviewActions.jsx';
import { hasDiffTruncation, normalizePath, parseDiff } from '../../lib/diff.js';
import { countChangeFiles, sortChangeFiles, sumChangeLines } from '../../lib/changes.js';
import { safeLocalStorage } from '../../lib/safe-storage.js';
import { ActionButton } from '../ui/ActionButton.js';
import { EmptyState } from '../ui/EmptyState.js';
import { StatusPill } from '../ui/StatusPill.js';
import { ChangeFilesSection } from './changes/ChangeRow.jsx';
import { DiffView } from './changes/DiffView.jsx';
import { MultiFileDiffView } from './changes/MultiFileDiffView.jsx';
import { GitCommitBar, GitHistoryDrawer, GitToolsDrawer, useGitTools } from './changes/GitPanels.jsx';
import { readReviewedSet, useChangesKeyboard, writeReviewedSet, type ReviewReport } from './changes/shared.jsx';
import './inspector.css';
import './universal-preview.css';

/* ---------- 变更面板 ---------- */

export function ChangesPanel() {
  const workspaceReport = useStore((state) => state.changeReport);
  const expanded = useStore((state) => state.ui.reviewExpanded);
  const lastRunId = useStore((state) => state.running ? state.runId || state.lastRunId : state.lastRunId || state.runId);
  const reviewRunId = useStore((state) => state.ui.reviewRunId);
  const activeRunId = useStore((state) => state.running ? state.runId || state.lastRunId : null);
  const [preferredScope, setPreferredScope] = useState('workspace');
  const isGit = workspaceReport?.gitRepository !== false;
  const runId = reviewRunId || lastRunId;
  const scope = reviewRunId && reviewRunId !== lastRunId ? 'selected' : reviewRunId || !isGit ? 'run' : preferredScope;
  const scoped = scope !== 'workspace';
  const runActive = Boolean(runId && activeRunId === runId);
  const [runReview, setRunReview] = useState<{ runId: string; epoch: number; report?: ReviewReport; error?: string } | null>(null);
  const [refresh, setRefresh] = useState(0);
  const state = useStore((state) => state.changesState);
  const running = useStore((state) => state.running);
  const sessionId = useStore((state) => state.sessionId);
  const view = useStore((state) => state.ui.changeView);
  const sessionEpoch = useStore((state) => state.sessionEpoch);
  const workspace = useStore((state) => state.workspace);
  const currentReview = runReview?.runId === runId && runReview?.epoch === sessionEpoch && !runActive ? runReview : null;
  const runReport = currentReview?.report;
  const runError = currentReview?.error;
  const report = scoped ? runReport ?? null : workspaceReport;
  const loading = scoped ? Boolean(runId && !runActive && !currentReview) : state === 'loading';
  const [showUntracked, setShowUntracked] = useState(() => {
    const initial = countChangeFiles(report);
    return initial.tracked === 0 && initial.untracked > 0;
  });
  /** 单文件撤销的行内确认。 */
  const [confirm, setConfirm] = useState<{ type: 'one'; path: string } | null>(null);
  const [selectedPaths, setSelectedPaths] = useState<string[]>([]);
  const [selectionTouched, setSelectionTouched] = useState(false);
  const [committing, setCommitting] = useState(false);
  const [diffMode, setDiffMode] = useState<'unified' | 'split' | 'all'>(() => {
    const saved = safeLocalStorage().getItem('pilot.diffMode');
    if (saved === 'split' || saved === 'all') return saved;
    return 'unified';
  });
  const contextKey = `${sessionId || ''}:${sessionEpoch}:${scope}:${runId || ''}`;
  const [dismissedContext, setDismissedContext] = useState<string | null>(null);
  const {
    branches,
    stashes,
    gitBusy,
    gitError,
    gitFeedback,
    historyRevision,
    loadGitTools,
    runGitAction,
    clearGitFeedback,
    bumpHistory
  } = useGitTools(sessionId, workspace);
  const [reviewedPaths, setReviewedPaths] = useState<Set<string>>(() => readReviewedSet(sessionId));

  useEffect(() => {
    setReviewedPaths(readReviewedSet(sessionId));
  }, [sessionId]);

  const toggleReviewed = useCallback((filePath: string) => {
    setReviewedPaths((prev) => {
      const next = new Set(prev);
      if (next.has(filePath)) next.delete(filePath);
      else next.add(filePath);
      writeReviewedSet(sessionId, next);
      return next;
    });
  }, [sessionId]);

  const toggleDiffMode = useCallback((next: 'unified' | 'split' | 'all') => {
    setDiffMode(next);
    safeLocalStorage().setItem('pilot.diffMode', next);
  }, []);

  /*
   * 后端 /diff 的 files 是数组、没有顶层 totals：增删行要从每个文件累加；
   * 未跟踪文件（git status 的 ??）单列，不混入总计。
   */
  const files = useMemo(() => sortChangeFiles<ChangeFile>(Array.isArray(report?.files) ? report.files : []), [report]);
  const counts = useMemo(() => countChangeFiles(files), [files]);
  const tracked = useMemo(() => files.filter((file) => file.status !== '??'), [files]);
  const untracked = useMemo(() => files.filter((file) => file.status === '??'), [files]);
  const totals = useMemo(() => sumChangeLines(tracked), [tracked]);
  const empty = counts.total === 0;
  const restoring = state === 'restoring';
  const canUndo = !scoped && isGit && !empty && state !== 'error';

  let emptyMessage = scoped && runReport?.snapshot ? '本轮没有改动' : '暂无未提交改动';
  if (scoped && !runId) emptyMessage = '还没有运行记录';
  if (scoped && runActive) emptyMessage = '本轮结束后显示逐行差异';
  if (loading) emptyMessage = '读取中…';
  if (scoped ? runError : state === 'error') emptyMessage = '变更读取失败';
  const totalSummary = loading || (scoped && (runActive || !runId || runError)) || (!scoped && state === 'error')
    ? emptyMessage
    : '0 个文件';

  const trackedPaths = useMemo(() => tracked.map((file) => file.path), [tracked]);
  const untrackedPaths = useMemo(() => untracked.map((file) => file.path), [untracked]);
  const allPaths = useMemo(() => files.map((file) => file.path), [files]);
  const navPaths = useMemo(
    () => (showUntracked || trackedPaths.length === 0 ? [...trackedPaths, ...untrackedPaths] : trackedPaths),
    [showUntracked, trackedPaths, untrackedPaths]
  );
  const selectedSet = useMemo(() => new Set(selectedPaths), [selectedPaths]);
  // 整份工作区 diff 最高 200KB：在面板层只解析一次并建路径索引，切换文件不再重复全量 parseDiff。
  const workspaceDiffIndex = useMemo(() => {
    const raw = scoped ? undefined : report?.diff;
    if (!raw) return { byPath: new Map<string, DiffFile>(), lastFile: undefined as DiffFile | undefined, truncated: false };
    const parsed = parseDiff(raw);
    const byPath = new Map<string, DiffFile>();
    for (const item of parsed) byPath.set(normalizePath(item.path), item);
    return { byPath, lastFile: parsed.at(-1), truncated: hasDiffTruncation(raw) };
  }, [scoped, report?.diff]);
  const viewIndex = navPaths.indexOf(view || '');
  const canCommit = !scoped && isGit && !empty && state !== 'error';
  const autoExpandedUntrackedRef = useRef<string | null>(showUntracked ? contextKey : null);

  // 同步待提交文件勾选集合：首次自动全选已跟踪改动，文件列表刷新时自动剔除已消失的文件
  useEffect(() => {
    if (!canCommit) {
      setSelectedPaths([]);
      setSelectionTouched(false);
      return;
    }
    const existing = new Set(allPaths);
    setSelectedPaths((prev) => {
      if (!selectionTouched) return trackedPaths.length ? trackedPaths : allPaths;
      return prev.filter((item) => existing.has(item));
    });
  }, [canCommit, allPaths, trackedPaths, selectionTouched]);

  useEffect(() => {
    if (sessionId) useStore.getState().loadChanges();
  }, [sessionId]);

  useEffect(() => {
    setPreferredScope('workspace');
    setRunReview(null);
    setConfirm(null);
    setSelectionTouched(false);
    setDismissedContext(null);
    setShowUntracked(false);
    autoExpandedUntrackedRef.current = null;
  }, [sessionId]);

  // 仅剩未跟踪文件时自动展开列表，避免自动选中的文件被藏在折叠抽屉里
  useEffect(() => {
    if (counts.tracked === 0 && counts.untracked > 0) {
      if (autoExpandedUntrackedRef.current !== contextKey) {
        autoExpandedUntrackedRef.current = contextKey;
        setShowUntracked(true);
      }
    } else if (autoExpandedUntrackedRef.current === contextKey) {
      autoExpandedUntrackedRef.current = null;
    }
  }, [counts.tracked, counts.untracked, contextKey]);

  useEffect(() => {
    if (!scoped || !runId || runActive) return;
    let alive = true;
    setRunReview(null);
    api.runChanges(runId).then((data) => {
      if (!data) throw new Error('任务改动返回空响应');
      if (alive) setRunReview({ runId, epoch: sessionEpoch, report: data, error: data.error || undefined });
    }).catch(() => {
      if (alive) setRunReview({ runId, epoch: sessionEpoch, error: '读取本轮改动失败，请刷新重试。' });
    });
    return () => { alive = false; };
  }, [scoped, runId, runActive, sessionEpoch, refresh]);

  // 自动选中首个有实质差异的文件；若用户主动点击 × 关闭当前文件，记住意图直至切换会话/范围或手动打开其他文件
  useEffect(() => {
    if (empty) {
      if (dismissedContext) setDismissedContext(null);
      return;
    }
    if (view && dismissedContext === contextKey) {
      setDismissedContext(null);
      return;
    }
    if (loading) return;
    if (view && files.some((file) => file.path === view)) return;
    if (view) {
      useStore.getState().setUi({ changeView: null });
      return;
    }
    if (dismissedContext === contextKey) return;
    const first = tracked[0]?.path ?? files[0]?.path;
    if (first) useStore.getState().setUi({ changeView: first });
  }, [empty, loading, view, files, tracked, dismissedContext, contextKey]);

  // 换了文件就把上一行的「确认撤销」收起来，免得确认框停在一个已经不显示的文件上
  useEffect(() => {
    setConfirm((current) => (current?.type === 'one' && current.path !== view ? null : current));
  }, [view]);

  const handleCloseView = useCallback(() => {
    setDismissedContext(contextKey);
    useStore.getState().setUi({ changeView: '' });
  }, [contextKey]);

  const handleCancelUndo = useCallback(() => setConfirm(null), []);
  useChangesKeyboard(view, viewIndex, navPaths, Boolean(confirm), handleCancelUndo, handleCloseView);

  const handleUndoFile = useCallback(async (path: string, isUntracked: boolean) => {
    if (isUntracked) {
      setConfirm(null);
      if (!canUndo || restoring || useStore.getState().running) return false;
      clearGitFeedback();
      await useStore.getState().restoreChanges([path], false);
      return true;
    }
    if (!sessionId || !canUndo || restoring) return false;
    const ok = await runGitAction(
      () => api.discardUnstaged(sessionId, path),
      `已放弃 ${path} 的未暂存改动`,
      '放弃未暂存改动失败',
      false
    );
    if (ok) setConfirm(null);
    return ok;
  }, [canUndo, restoring, sessionId, clearGitFeedback, runGitAction]);

  const toggleSelected = useCallback((filePath: string) => {
    setSelectionTouched(true);
    setSelectedPaths((prev) => prev.includes(filePath) ? prev.filter((item) => item !== filePath) : [...prev, filePath]);
  }, []);

  const handleSelectAll = useCallback((paths: string[]) => {
    setSelectionTouched(true);
    setSelectedPaths(paths);
  }, []);

  const handleClearSelection = useCallback(() => {
    setSelectionTouched(true);
    setSelectedPaths([]);
  }, []);

  const handleCommitted = useCallback(() => {
    setSelectionTouched(false);
    bumpHistory();
  }, [bumpHistory]);

  const handleAskUndo = useCallback((path: string) => setConfirm({ type: 'one', path }), []);
  const toggleUntracked = useCallback(() => setShowUntracked((open) => !open), []);

  const primaryFiles = counts.tracked > 0 ? tracked : untracked;
  const reviewedCount = useMemo(() => primaryFiles.filter((file) => reviewedPaths.has(file.path)).length, [primaryFiles, reviewedPaths]);
  const activeChange = useMemo(() => (view ? files.find((file) => file.path === view) : undefined), [files, view]);

  // 还没开始任务时没有会话，也就没有工作区可读；给一句明确的话，别显示「没有改动」
  if (!sessionId) {
    return (
      <div className="panel-empty">
        <EmptyState borderless title="尚无改动记录" description="开始一个任务后，这里会显示工作区的改动与差异。" />
      </div>
    );
  }

  const preParsed = view && !scoped ? workspaceDiffIndex.byPath.get(normalizePath(view)) : undefined;
  const preParsedTruncated = Boolean(view && !scoped && workspaceDiffIndex.truncated && preParsed !== undefined && preParsed === workspaceDiffIndex.lastFile);
  const scopeHint = scope === 'workspace'
    ? '包含你和其他任务的未提交改动'
    : '仅显示所选任务轮次范围内的改动';

  return (
    <div id="panel-changes" className={`panel${expanded ? ' is-expanded' : ''}`}>
      <div className="changes-bar">
        <div className="changes-meta">
          <select
            className="changes-scope-select"
            aria-label="审阅范围"
            aria-description="工作区范围包含你和其他任务的未提交改动"
            title={scopeHint}
            value={scope}
            onChange={(event) => {
              setPreferredScope(event.target.value);
              setConfirm(null);
              useStore.getState().setUi({ changeView: null, reviewRunId: null });
            }}
          >
            <option value="workspace" disabled={!isGit}>工作区改动</option>
            <option value="run" disabled={isGit && !lastRunId}>最近一轮</option>
            {scope === 'selected' && <option value="selected">所选轮次</option>}
          </select>
          {empty ? (
            <span id="changes-totals" className="changes-totals">
              <span className="changes-count" role={loading ? 'status' : undefined}>{totalSummary}</span>
            </span>
          ) : (
            <span id="changes-totals" className="changes-totals">
              <StatusPill size="sm" mono className="changes-count">
                {counts.tracked > 0 ? `${counts.display} 个文件` : `未跟踪 ${counts.display}`}
              </StatusPill>
              {counts.tracked > 0 && counts.untracked > 0 && (
                <StatusPill size="sm" mono className="changes-untracked-count" title="未纳入 Git 版本管理的新增文件，可展开下方列表查看">
                  未跟踪 {counts.untracked}
                </StatusPill>
              )}
              {reviewedCount > 0 && (
                <StatusPill size="sm" mono tone="ok" className="changes-reviewed-progress" title="当前会话已标记审阅的改动文件">
                  已审阅 {reviewedCount}/{counts.display}
                </StatusPill>
              )}
              {tracked.length > 0 && (totals.known ? (
                <span className="changes-line-counts" title="已跟踪文件的增删行数">
                  <span className="add">+{totals.added}</span>
                  <span className="del">−{totals.removed}</span>
                </span>
              ) : (
                <span className="changes-line-counts" title={totals.note || '部分文件没算出逐行差异'}>
                  <span className="changes-unknown">行数未知</span>
                </span>
              ))}
            </span>
          )}
        </div>
        <div className="changes-bar-right">
          {!empty && (
            <div className="diff-mode-switch" role="group" aria-label="差异展示模式">
              <ActionButton size="xs" variant="ghost" label="统一" active={diffMode === 'unified'} onClick={() => toggleDiffMode('unified')} />
              <ActionButton size="xs" variant="ghost" label="分栏" active={diffMode === 'split'} onClick={() => toggleDiffMode('split')} />
              <ActionButton size="xs" variant="ghost" label="全部统一" active={diffMode === 'all'} onClick={() => toggleDiffMode('all')} />
            </div>
          )}
          <ActionButton
            size="xs"
            variant={expanded ? 'secondary' : 'ghost'}
            className="changes-expand-btn"
            aria-pressed={expanded}
            label={expanded ? '退出全屏审阅' : '全屏审阅'}
            title={expanded ? '退出全屏审阅' : '全屏审阅'}
            onClick={() => useStore.getState().setUi({ reviewExpanded: !expanded })}
          >
            {expanded ? '退出' : '全屏'}
          </ActionButton>
          <ReviewActions
            key={`${sessionId}:${sessionEpoch}:${workspace}:${scope}`}
            files={files} scoped={scoped} selectedPaths={selectedPaths} isGit={isGit} canUndo={canUndo}
            loading={loading} restoring={restoring}
            onRefresh={() => {
              useStore.getState().loadChanges();
              setRefresh((value) => value + 1);
              void loadGitTools();
            }}
          />
        </div>
      </div>
      {scoped && runReport && !runReport.snapshot && files.length > 0 && (
        <p className="review-scope-note" role="status">
          {runReport.gitRepository ? '这轮没有保存逐行快照，差异仍相对 HEAD，可能包含本轮之外的修改。' : '这轮只有文件记录，无法查看逐行差异。'}
        </p>
      )}
      {scoped && runError && <p className="changes-progress changes-alert" role="alert">{runError}</p>}
      {scoped && runReport?.truncated && <p className="changes-progress" role="status">本轮改动超过展示上限，部分文件或补丁已截断。</p>}
      {gitError && <p role="alert" className="changes-progress git-tools-error">{gitError}</p>}
      {!gitError && gitFeedback && <p role="status" className="changes-progress">{gitFeedback}</p>}
      {restoring && <p className="changes-progress">撤销中…</p>}
      {state === 'error' && scope === 'workspace' && (
        <p className="changes-progress changes-alert" role="alert">读取失败，请刷新重试。{!empty && '当前显示上次读取的改动。'}</p>
      )}
      {canCommit && (
        <GitCommitBar
          sessionId={sessionId} fileCount={files.length} selectedPaths={selectedPaths} allPaths={allPaths}
          onSelectAll={handleSelectAll} onClearSelection={handleClearSelection} onCommitted={handleCommitted} onBusyChange={setCommitting}
        />
      )}
      {diffMode === 'all' ? (
        <MultiFileDiffView
          report={report}
          files={files}
          scoped={scoped}
          reviewedPaths={reviewedPaths}
          onToggleReviewed={toggleReviewed}
          onSelectSingleFile={(targetPath) => {
            toggleDiffMode('unified');
            useStore.getState().setUi({ changeView: targetPath });
          }}
        />
      ) : (
        <ChangeFilesSection
          sessionId={sessionId} tracked={tracked} untracked={untracked} empty={empty} loading={loading}
          hasError={Boolean(scoped ? runError : state === 'error')} scoped={scoped} runActive={runActive}
          changesState={state} emptyMessage={emptyMessage} view={view} reviewedPaths={reviewedPaths}
          canCommit={canCommit} selectedSet={selectedSet} onToggleSelect={toggleSelected}
          confirmPath={confirm?.type === 'one' ? confirm.path : null} canUndo={canUndo}
          busy={restoring || committing || gitBusy} showUntracked={showUntracked} onToggleUntracked={toggleUntracked}
          onAskUndo={handleAskUndo} onCancelUndo={handleCancelUndo} onUndo={handleUndoFile}
        >
          {view ? (
            <DiffView
              key={`${sessionId}:${scope}:${runId}:${view}`}
              report={report} scoped={scoped} path={view} change={activeChange}
              preParsedFile={preParsed} preParsedTruncated={preParsedTruncated}
              prevPath={viewIndex > 0 ? navPaths[viewIndex - 1] : null}
              nextPath={viewIndex >= 0 && viewIndex < navPaths.length - 1 ? navPaths[viewIndex + 1] : null}
              index={viewIndex >= 0 ? viewIndex + 1 : 0} total={navPaths.length}
              diffMode={diffMode} reviewed={reviewedPaths.has(view)} onToggleReviewed={toggleReviewed}
              canUndo={canUndo} busy={restoring || gitBusy} onUndo={handleUndoFile} onClose={handleCloseView}
            />
          ) : null}
        </ChangeFilesSection>
      )}
      {!scoped && isGit && (
        <div className="git-drawers-footer">
          <GitToolsDrawer
            sessionId={sessionId} workspace={workspace} branches={branches} stashes={stashes}
            gitBusy={gitBusy} running={running} onLoadTools={loadGitTools} onRunGitAction={runGitAction}
          />
          <GitHistoryDrawer sessionId={sessionId} isGit={isGit} refreshRevision={historyRevision} />
        </div>
      )}
    </div>
  );
}
