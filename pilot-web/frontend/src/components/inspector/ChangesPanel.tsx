import type { ChangeFile, DiffFile } from '../../types/core.js';
import { useCallback, useEffect, useMemo, useState } from 'react';
import { useStore } from '../../store.js';
import { api } from '../../api.js';
import { ReviewActions } from '../ReviewActions.jsx';
import { hasDiffTruncation, normalizePath, parseDiff } from '../../lib/diff.js';
import { sortChangeFiles, sumChangeLines } from '../../lib/changes.js';
import { ActionButton } from '../ui/ActionButton.js';
import { EmptyState } from '../ui/EmptyState.js';
import { StatusPill } from '../ui/StatusPill.js';
import { ChangeFilesSection } from './changes/ChangeRow.jsx';
import { DiffView } from './changes/DiffView.jsx';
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
  const [showUntracked, setShowUntracked] = useState(false);
  /** 单文件撤销的行内确认。 */
  const [confirm, setConfirm] = useState<{ type: 'one'; path: string } | null>(null);
  const [selectedPaths, setSelectedPaths] = useState<string[]>([]);
  const [selectionTouched, setSelectionTouched] = useState(false);
  const [committing, setCommitting] = useState(false);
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

  /*
   * 后端 /diff 的 files 是数组、没有顶层 totals：增删行要从每个文件累加；
   * 未跟踪文件（git status 的 ??）单列，不混入总计。
   */
  const files = useMemo(() => sortChangeFiles<ChangeFile>(Array.isArray(report?.files) ? report.files : []), [report]);
  const tracked = useMemo(() => files.filter((file) => file.status !== '??'), [files]);
  const untracked = useMemo(() => files.filter((file) => file.status === '??'), [files]);
  const totals = useMemo(() => sumChangeLines(tracked), [tracked]);
  const empty = !files.length;
  const restoring = state === 'restoring';
  const canUndo = !scoped && isGit && !empty && state !== 'error';

  let emptyMessage = scoped && runReport?.snapshot ? '本轮没有改动' : '没有改动记录';
  if (scoped && !runId) emptyMessage = '还没有运行记录';
  if (scoped && runActive) emptyMessage = '本轮结束后显示逐行差异';
  if (loading) emptyMessage = '读取中…';
  if (scoped ? runError : state === 'error') emptyMessage = '变更读取失败';

  const trackedPaths = useMemo(() => tracked.map((file) => file.path), [tracked]);
  const allPaths = useMemo(() => files.map((file) => file.path), [files]);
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
  const viewIndex = trackedPaths.indexOf(view || '');
  const canCommit = !scoped && isGit && !empty && state !== 'error';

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
  }, [sessionId]);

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

  // 换了文件就把上一行的「确认撤销」收起来，免得确认框停在一个已经不显示的文件上
  useEffect(() => {
    setConfirm((current) => (current?.type === 'one' && current.path !== view ? null : current));
  }, [view]);

  const handleCancelUndo = useCallback(() => setConfirm(null), []);
  useChangesKeyboard(view, viewIndex, trackedPaths, Boolean(confirm), handleCancelUndo);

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

  const reviewedCount = useMemo(() => files.filter((file) => reviewedPaths.has(file.path)).length, [files, reviewedPaths]);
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

  return (
    <div id="panel-changes" className={`panel${expanded ? ' is-expanded' : ''}`}>
      <div className="review-toolbar">
        <label>
          审阅范围{' '}
          <select
            aria-label="审阅范围"
            value={scope}
            onChange={(event) => {
              setPreferredScope(event.target.value);
              setConfirm(null);
              useStore.getState().setUi({ changeView: null, reviewRunId: null });
            }}
          >
            <option value="workspace" disabled={!isGit}>工作区全部改动</option>
            <option value="run" disabled={isGit && !lastRunId}>最近一轮改动</option>
            {scope === 'selected' && <option value="selected">所选轮次改动</option>}
          </select>
        </label>
        <ActionButton
          size="sm"
          variant={expanded ? 'secondary' : 'ghost'}
          aria-pressed={expanded}
          label={expanded ? '退出全屏审阅' : '全屏审阅'}
          onClick={() => useStore.getState().setUi({ reviewExpanded: !expanded })}
        />
      </div>
      {!scoped && <p className="review-scope-note">包含你和其他任务的未提交改动。</p>}
      {scoped && runReport && !runReport.snapshot && files.length > 0 && (
        <p className="review-scope-note">
          {runReport.gitRepository ? '这轮没有保存逐行快照，差异仍相对 HEAD，可能包含本轮之外的修改。' : '这轮只有文件记录，无法查看逐行差异。'}
        </p>
      )}
      {scoped && runError && <p role="alert">{runError}</p>}
      {scoped && runReport?.truncated && <p className="changes-progress" role="status">本轮改动超过展示上限，部分文件或补丁已截断。</p>}
      <div className="changes-bar">
        <div className="changes-meta">
          {empty ? (
            <span id="changes-totals" className="changes-totals">
              <span className="changes-count" role={loading ? 'status' : undefined}>{emptyMessage}</span>
            </span>
          ) : (
            <>
              <span id="changes-totals" className="changes-totals">
                <span className="changes-count">{files.length} 个文件</span>
                {reviewedCount > 0 && (
                  <StatusPill size="sm" mono tone="ok" className="changes-reviewed-progress" title="当前会话已标记审阅的改动文件">
                    已审阅 {reviewedCount}/{files.length}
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
              {untracked.length > 0 && (
                <ActionButton
                  size="xs"
                  variant={showUntracked ? 'secondary' : 'ghost'}
                  className={`changes-untracked${showUntracked ? ' is-on' : ''}`}
                  title="未纳入 Git 版本管理的文件，不计入增删行"
                  aria-expanded={showUntracked}
                  label={`未跟踪 ${untracked.length}`}
                  onClick={() => setShowUntracked((open) => !open)}
                />
              )}
            </>
          )}
        </div>
        <ReviewActions
          key={`${sessionId}:${sessionEpoch}:${workspace}:${scope}`}
          files={files}
          isGit={isGit}
          canUndo={canUndo}
          loading={loading}
          restoring={restoring}
          onRefresh={() => {
            useStore.getState().loadChanges();
            setRefresh((value) => value + 1);
            void loadGitTools();
          }}
        />
      </div>
      {!scoped && isGit && (
        <GitToolsDrawer
          sessionId={sessionId}
          workspace={workspace}
          branches={branches}
          stashes={stashes}
          gitBusy={gitBusy}
          running={running}
          onLoadTools={loadGitTools}
          onRunGitAction={runGitAction}
        />
      )}
      {gitError && <p role="alert" className="changes-progress git-tools-error">{gitError}</p>}
      {!gitError && gitFeedback && <p role="status" className="changes-progress">{gitFeedback}</p>}
      {restoring && <p className="changes-progress">撤销中…</p>}
      {state === 'error' && scope === 'workspace' && (
        <p className="changes-progress" role="alert">读取失败，请刷新重试。{!empty && '当前显示上次读取的改动。'}</p>
      )}
      {canCommit && (
        <GitCommitBar
          sessionId={sessionId}
          fileCount={files.length}
          selectedPaths={selectedPaths}
          allPaths={allPaths}
          onSelectAll={handleSelectAll}
          onClearSelection={handleClearSelection}
          onCommitted={handleCommitted}
          onBusyChange={setCommitting}
        />
      )}
      <ChangeFilesSection
        sessionId={sessionId}
        tracked={tracked}
        untracked={untracked}
        empty={empty}
        loading={loading}
        hasError={Boolean(scoped ? runError : state === 'error')}
        scoped={scoped}
        runActive={runActive}
        changesState={state}
        emptyMessage={emptyMessage}
        view={view}
        reviewedPaths={reviewedPaths}
        canCommit={canCommit}
        selectedSet={selectedSet}
        onToggleSelect={toggleSelected}
        confirmPath={confirm?.type === 'one' ? confirm.path : null}
        canUndo={canUndo}
        busy={restoring || committing || gitBusy}
        showUntracked={showUntracked}
        onToggleUntracked={toggleUntracked}
        onAskUndo={handleAskUndo}
        onCancelUndo={handleCancelUndo}
        onUndo={handleUndoFile}
      >
        {view
          ? (
            <DiffView
              key={`${sessionId}:${scope}:${runId}:${view}`}
              report={report}
              scoped={scoped}
              path={view}
              change={activeChange}
              preParsedFile={preParsed}
              preParsedTruncated={preParsedTruncated}
              prevPath={viewIndex > 0 ? trackedPaths[viewIndex - 1] : null}
              nextPath={viewIndex >= 0 && viewIndex < trackedPaths.length - 1 ? trackedPaths[viewIndex + 1] : null}
              index={viewIndex >= 0 ? viewIndex + 1 : 0}
              total={trackedPaths.length}
              reviewed={reviewedPaths.has(view)}
              onToggleReviewed={toggleReviewed}
              canUndo={canUndo}
              busy={restoring || gitBusy}
              onUndo={handleUndoFile}
            />
          )
          : (!empty && (
            <div className="panel-empty change-empty">
              <EmptyState borderless title="选择文件查看差异" description="点击左侧改动文件可查看逐行差异与批注。" />
            </div>
          ))}
      </ChangeFilesSection>
      {!scoped && isGit && (
        <GitHistoryDrawer sessionId={sessionId} isGit={isGit} refreshRevision={historyRevision} />
      )}
    </div>
  );
}
