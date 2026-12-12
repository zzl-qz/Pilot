import { useCallback, useEffect, useMemo, useRef, useState } from 'react';
import type { ChangeFile, ChangeReport, DiffFile } from '../../../types/core.js';
import { api } from '../../../api.js';
import { countChangeFiles, sortChangeFiles, sumChangeLines } from '../../../lib/changes.js';
import { hasDiffTruncation, normalizePath, parseDiff } from '../../../lib/diff.js';
import { errorInfo } from '../../../lib/errors.js';
import { safeLocalStorage, safeSessionStorage } from '../../../lib/safe-storage.js';
import { useStore } from '../../../store.js';
import { deriveChangesSummary } from './ChangesStatusParts.jsx';
import { useBranchReview } from './GitActionsBar.jsx';
import { useGitTools } from './GitPanels.jsx';
import { submitQueuedDiffComments, type QueuedDiffComment } from './MultiFileDiffView.jsx';

export type GitDrawerKind = 'commit' | 'amend' | 'push' | 'pr' | 'tools' | 'history';

export interface GitFeedbackBanner {
  text: string;
  error?: boolean;
  linkUrl?: string;
  linkLabel?: string;
}

/** 共享按块接受/拒绝补丁动作，统一 toast 与列表刷新逻辑。 */
export async function executeHunkAction(options: {
  action: 'accept' | 'discard';
  sessionId: string;
  path: string;
  hunkPatch: string;
}): Promise<boolean> {
  const { action, sessionId, path, hunkPatch } = options;
  const isAccept = action === 'accept';
  try {
    const result = isAccept
      ? await api.stageHunk(sessionId, path, hunkPatch)
      : await api.discardHunk(sessionId, path, hunkPatch);
    if (result?.ok) {
      useStore.getState().showNotice(isAccept ? '已接受并暂存该改动块' : '已拒绝并还原该改动块');
      await useStore.getState().loadChanges();
      return true;
    }
    useStore.getState().showNotice(result?.error || (isAccept ? '接受此改动块失败' : '拒绝此改动块失败'));
    return false;
  } catch (error) {
    const prefix = isAccept ? '接受此改动块失败：' : '拒绝此改动块失败：';
    useStore.getState().showNotice(prefix + errorInfo(error).message);
    return false;
  }
}

export interface ReviewReport extends ChangeReport {
  diff?: string;
  snapshot?: boolean;
}

/** 未跟踪文件一次最多列这么多：几百个临时文件全铺出来既卡又没法看。 */
export const UNTRACKED_LIMIT = 80;

/** 单文件差异最多渲染这么多行：再多滚动会明显掉帧。 */
export const DIFF_LINE_LIMIT = 4000;

export function readReviewedSet(sessionId: string | null): Set<string> {
  if (!sessionId) return new Set();
  try {
    const raw = safeSessionStorage().getItem(`pilot.reviewed:${sessionId}`);
    const parsed = raw ? JSON.parse(raw) : [];
    return Array.isArray(parsed) ? new Set(parsed.filter((item): item is string => typeof item === 'string')) : new Set();
  } catch {
    return new Set();
  }
}

export function writeReviewedSet(sessionId: string | null, set: Set<string>) {
  if (!sessionId) return;
  try {
    safeSessionStorage().setItem(`pilot.reviewed:${sessionId}`, JSON.stringify([...set]));
  } catch { /* 存储受限时忽略 */ }
}

/**
 * 单文件的增删行。
 *
 * <p>后端算不出逐行差异时给 {@code countsKnown: false}（文件太大、二进制、副本被清掉），
 * 界面标注行数未知，悬停时显示原因。
 */
export function lineStat(file: Pick<ChangeFile, 'countsKnown' | 'note' | 'added' | 'removed'>, className: string) {
  if (file.countsKnown === false) {
    return (
      <span className={className} title={file.note || '没算出这个文件的逐行差异'}>
        <span className="change-unknown">行数未知</span>
      </span>
    );
  }
  return (
    <span className={className}>
      <span className="add">+{Number(file.added || 0)}</span>
      <span className="del">−{Number(file.removed || 0)}</span>
    </span>
  );
}

/** 审阅面板键盘导航：焦点在 #panel-changes 内时上下键切换文件、Esc 依次收起撤销确认/行批注/差异视图，不抢输入框按键。 */
export function useChangesKeyboard(
  view: string | null | undefined,
  viewIndex: number,
  trackedPaths: string[],
  hasConfirm: boolean,
  onClearConfirm: () => void,
  onCloseView?: () => void
) {
  useEffect(() => {
    const onKey = (event: KeyboardEvent) => {
      if (event.isComposing || event.keyCode === 229) return;
      if (event.altKey || event.ctrlKey || event.metaKey || document.querySelector('.modal, [data-workbench-menu-open]')) return;
      const panel = document.getElementById('panel-changes');
      const active = document.activeElement instanceof HTMLElement ? document.activeElement : null;
      if (!panel || !active || !panel.contains(active) || active.closest('[role="menu"], [role="dialog"]') || active.closest('.changes-actions')?.querySelector('[aria-expanded="true"]')) return;
      if (active.tagName === 'INPUT' || active.tagName === 'TEXTAREA' || active.isContentEditable) return;
      if (event.key === 'Escape') {
        if (hasConfirm) {
          event.preventDefault();
          event.stopImmediatePropagation();
          onClearConfirm();
          return;
        }
        // 有行批注浮层时交给 DiffView 自身先取消选行，不直接关掉整份差异
        if (panel.querySelector('.review-feedback')) return;
        if (!view) return;
        event.preventDefault();
        event.stopImmediatePropagation();
        if (onCloseView) onCloseView();
        else useStore.getState().setUi({ changeView: '' });
        return;
      }
      if (!view || !trackedPaths.length || (event.key !== 'ArrowDown' && event.key !== 'ArrowUp')) return;
      event.preventDefault();
      const current = viewIndex < 0 ? 0 : viewIndex;
      const next = event.key === 'ArrowDown'
        ? Math.min(trackedPaths.length - 1, current + 1)
        : Math.max(0, current - 1);
      useStore.getState().setUi({ changeView: trackedPaths[next] });
    };
    window.addEventListener('keydown', onKey, true);
    return () => window.removeEventListener('keydown', onKey, true);
  }, [view, viewIndex, trackedPaths, hasConfirm, onClearConfirm, onCloseView]);
}

/** 审阅面板状态与动作集合：将范围切换、批注队列、选中文件与 Git 工具状态收敛到可复用 Hook。 */
export function useChangesPanelState() {
  const workspaceReport = useStore((state) => state.changeReport);
  const expanded = useStore((state) => state.ui.reviewExpanded);
  const lastRunId = useStore((state) =>
    state.running ? state.runId || state.lastRunId : state.lastRunId || state.runId,
  );
  const reviewRunId = useStore((state) => state.ui.reviewRunId);
  const activeRunId = useStore((state) => (state.running ? state.runId || state.lastRunId : null));
  const [preferredScope, setPreferredScope] = useState('workspace');
  const isGit = workspaceReport?.gitRepository !== false;
  const runId = reviewRunId || lastRunId;
  const scope =
    reviewRunId && reviewRunId !== lastRunId
      ? 'selected'
      : reviewRunId || !isGit
        ? 'run'
        : preferredScope;
  const isBranchScope = scope === 'branch';
  const scoped = scope !== 'workspace';
  const runScoped = scoped && !isBranchScope;
  const runActive = Boolean(!isBranchScope && runId && activeRunId === runId);
  const [runReview, setRunReview] = useState<{
    runId: string;
    epoch: number;
    report?: ReviewReport;
    error?: string;
  } | null>(null);
  const [refresh, setRefresh] = useState(0);
  const state = useStore((state) => state.changesState);
  const running = useStore((state) => state.running);
  const sessionId = useStore((state) => state.sessionId);
  const view = useStore((state) => state.ui.changeView);
  const sessionEpoch = useStore((state) => state.sessionEpoch);
  const workspace = useStore((state) => state.workspace);
  const { branchMeta, branchReport, branchLoading, branchError } = useBranchReview(
    sessionId,
    isBranchScope,
    refresh,
  );
  const currentReview =
    runReview?.runId === runId && runReview?.epoch === sessionEpoch && !runActive
      ? runReview
      : null;
  const runReport = isBranchScope ? (branchReport ?? undefined) : currentReview?.report;
  const runError = isBranchScope ? branchError || undefined : currentReview?.error;
  let report: typeof branchReport | typeof workspaceReport = workspaceReport;
  if (isBranchScope) report = branchReport;
  else if (scoped) report = runReport ?? null;
  let loading = state === 'loading';
  if (isBranchScope) loading = branchLoading;
  else if (scoped) loading = Boolean(runId && !runActive && !currentReview);
  const [showUntracked, setShowUntracked] = useState(() => {
    const initial = countChangeFiles(report);
    return initial.tracked === 0 && initial.untracked > 0;
  });
  const [confirm, setConfirm] = useState<{ type: 'one'; path: string } | null>(null);
  const [selectedPaths, setSelectedPaths] = useState<string[]>([]);
  const [selectionTouched, setSelectionTouched] = useState(false);
  const [committing, setCommitting] = useState(false);
  const [queuedComments, setQueuedComments] = useState<QueuedDiffComment[]>([]);
  const [submittingComments, setSubmittingComments] = useState(false);
  const [activeGitDrawer, setActiveGitDrawer] = useState<GitDrawerKind | null>(null);
  const [dockFeedback, setDockFeedback] = useState<GitFeedbackBanner | null>(null);
  const [filesCollapsed, setFilesCollapsed] = useState(false);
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
    bumpHistory,
  } = useGitTools(sessionId, workspace);
  const [reviewedPaths, setReviewedPaths] = useState<Set<string>>(() => readReviewedSet(sessionId));

  useEffect(() => {
    setReviewedPaths(readReviewedSet(sessionId));
  }, [sessionId]);

  const toggleReviewed = useCallback(
    (filePath: string) => {
      setReviewedPaths((prev) => {
        const next = new Set(prev);
        if (next.has(filePath)) next.delete(filePath);
        else next.add(filePath);
        writeReviewedSet(sessionId, next);
        return next;
      });
    },
    [sessionId],
  );
  const toggleDiffMode = useCallback((next: 'unified' | 'split' | 'all') => {
    setDiffMode(next);
    safeLocalStorage().setItem('pilot.diffMode', next);
  }, []);
  const handleAddQueuedComment = useCallback((comment: QueuedDiffComment) => {
    setQueuedComments((prev) => [...prev, comment]);
  }, []);
  const handleClearQueuedComments = useCallback(() => setQueuedComments([]), []);
  const handleSubmitQueuedComments = useCallback(
    async (extra?: QueuedDiffComment) => {
      const items = extra ? [...queuedComments, extra] : queuedComments;
      if (!items.length || submittingComments) return false;
      setSubmittingComments(true);
      try {
        const ok = await submitQueuedDiffComments(items);
        if (ok) {
          setQueuedComments([]);
          useStore.getState().setUi({ reviewExpanded: false });
          useStore.getState().showNotice(`已按 ${items.length} 条批注发送修改请求`);
        }
        return ok;
      } finally {
        setSubmittingComments(false);
      }
    },
    [queuedComments, submittingComments],
  );

  /* 后端 /diff 的 files 是数组：增删行逐文件累加，未跟踪文件（??）单列不混入总计。 */
  const files = useMemo(
    () => sortChangeFiles<ChangeFile>(Array.isArray(report?.files) ? report.files : []),
    [report],
  );
  const counts = useMemo(() => countChangeFiles(files), [files]);
  const tracked = useMemo(() => files.filter((file) => file.status !== '??'), [files]);
  const untracked = useMemo(() => files.filter((file) => file.status === '??'), [files]);
  const totals = useMemo(() => sumChangeLines(tracked), [tracked]);
  const empty = counts.total === 0;
  const restoring = state === 'restoring';
  const canUndo = !scoped && isGit && !empty && state !== 'error';
  const derivedSummary = deriveChangesSummary({
    scoped,
    runReport,
    runId: isBranchScope ? 'branch' : runId,
    runActive,
    loading,
    runError,
    changesState: state,
  });
  const emptyMessage =
    isBranchScope && !loading && !branchError
      ? '当前分支相对基线暂无已提交改动'
      : derivedSummary.emptyMessage;
  const totalSummary =
    isBranchScope && !loading && !branchError ? '0 个文件' : derivedSummary.totalSummary;
  const trackedPaths = useMemo(() => tracked.map((file) => file.path), [tracked]);
  const untrackedPaths = useMemo(() => untracked.map((file) => file.path), [untracked]);
  const allPaths = useMemo(() => files.map((file) => file.path), [files]);
  const navPaths = useMemo(
    () =>
      showUntracked || trackedPaths.length === 0
        ? [...trackedPaths, ...untrackedPaths]
        : trackedPaths,
    [showUntracked, trackedPaths, untrackedPaths],
  );
  const selectedSet = useMemo(() => new Set(selectedPaths), [selectedPaths]);
  const workspaceDiffIndex = useMemo(() => {
    const raw = scoped ? undefined : report?.diff;
    if (!raw) {
      return {
        byPath: new Map<string, DiffFile>(),
        lastFile: undefined as DiffFile | undefined,
        truncated: false,
      };
    }
    const parsed = parseDiff(raw);
    const byPath = new Map<string, DiffFile>();
    for (const item of parsed) byPath.set(normalizePath(item.path), item);
    return {
      byPath,
      lastFile: parsed.at(-1),
      truncated: hasDiffTruncation(raw),
    };
  }, [scoped, report?.diff]);
  const viewIndex = navPaths.indexOf(view || '');
  const canCommit = !scoped && isGit && !empty && state !== 'error';
  const autoExpandedUntrackedRef = useRef<string | null>(showUntracked ? contextKey : null);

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
    setQueuedComments([]);
    setActiveGitDrawer(null);
    setDockFeedback(null);
    setFilesCollapsed(false);
    autoExpandedUntrackedRef.current = null;
  }, [sessionId]);

  useEffect(() => {
    if (!canCommit && activeGitDrawer === 'commit') {
      setActiveGitDrawer(null);
    }
  }, [canCommit, activeGitDrawer]);

  useEffect(() => {
    if (scoped && activeGitDrawer) {
      setActiveGitDrawer(null);
    }
  }, [scoped, activeGitDrawer]);

  useEffect(() => {
    if (sessionId && isGit && !scoped && activeGitDrawer === 'tools') {
      void loadGitTools();
    }
  }, [sessionId, isGit, scoped, activeGitDrawer, loadGitTools]);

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
    if (!runScoped || !runId || runActive) return;
    let alive = true;
    setRunReview(null);
    api
      .runChanges(runId)
      .then((data) => {
        if (!data) throw new Error('任务改动返回空响应');
        if (alive) {
          setRunReview({
            runId,
            epoch: sessionEpoch,
            report: data,
            error: data.error || undefined,
          });
        }
      })
      .catch(() => {
        if (alive) {
          setRunReview({ runId, epoch: sessionEpoch, error: '读取本轮改动失败，请刷新重试。' });
        }
      });
    return () => {
      alive = false;
    };
  }, [runScoped, runId, runActive, sessionEpoch, refresh]);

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

  useEffect(() => {
    setConfirm((current) => (current?.type === 'one' && current.path !== view ? null : current));
  }, [view]);

  const handleCloseView = useCallback(() => {
    setDismissedContext(contextKey);
    useStore.getState().setUi({ changeView: '' });
  }, [contextKey]);
  const handleCancelUndo = useCallback(() => setConfirm(null), []);
  useChangesKeyboard(
    view,
    viewIndex,
    navPaths,
    Boolean(confirm),
    handleCancelUndo,
    handleCloseView,
  );
  const handleUndoFile = useCallback(
    async (path: string, isUntracked: boolean) => {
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
        false,
      );
      if (ok) setConfirm(null);
      return ok;
    },
    [canUndo, restoring, sessionId, clearGitFeedback, runGitAction],
  );
  const toggleSelected = useCallback((filePath: string) => {
    setSelectionTouched(true);
    setSelectedPaths((prev) =>
      prev.includes(filePath) ? prev.filter((item) => item !== filePath) : [...prev, filePath],
    );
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
  const toggleFilesCollapsed = useCallback(() => setFilesCollapsed((prev) => !prev), []);
  const toggleGitDrawer = useCallback((drawer: GitDrawerKind) => {
    setActiveGitDrawer((prev) => (prev === drawer ? null : drawer));
  }, []);
  const handleScopeChange = useCallback((nextScope: string) => {
    setPreferredScope(nextScope);
    setConfirm(null);
    if (nextScope !== 'workspace') setActiveGitDrawer(null);
    useStore.getState().setUi({ changeView: null, reviewRunId: null });
  }, []);
  const handleToggleBranchScope = useCallback(() => {
    setPreferredScope((prev) => (prev === 'branch' ? 'workspace' : 'branch'));
    setConfirm(null);
    useStore.getState().setUi({ changeView: null, reviewRunId: null });
  }, []);
  const handleGitMutated = useCallback(() => {
    useStore.getState().loadChanges();
    setRefresh((value) => value + 1);
    bumpHistory();
    void loadGitTools();
  }, [bumpHistory, loadGitTools]);

  const branchSummary = branchMeta?.branch
    ? `${branchMeta.branch} → ${branchMeta.baseRef || 'HEAD'} · ${branchMeta.commitCount} 提交`
    : '';
  const primaryFiles = counts.tracked > 0 ? tracked : untracked;
  const reviewedCount = useMemo(
    () => primaryFiles.filter((file) => reviewedPaths.has(file.path)).length,
    [primaryFiles, reviewedPaths],
  );
  const activeChange = useMemo(
    () => (view ? files.find((file) => file.path === view) : undefined),
    [files, view],
  );
  const preParsed =
    view && !scoped ? workspaceDiffIndex.byPath.get(normalizePath(view)) : undefined;
  const preParsedTruncated = Boolean(
    view &&
      !scoped &&
      workspaceDiffIndex.truncated &&
      preParsed !== undefined &&
      preParsed === workspaceDiffIndex.lastFile,
  );

  return {
    expanded,
    lastRunId,
    runId,
    scope,
    isGit,
    isBranchScope,
    scoped,
    runActive,
    report,
    runReport,
    runError,
    loading,
    setRefresh,
    state,
    running,
    sessionId,
    view,
    sessionEpoch,
    workspace,
    showUntracked,
    confirm,
    selectedPaths,
    committing,
    setCommitting,
    queuedComments,
    submittingComments,
    activeGitDrawer,
    setActiveGitDrawer,
    toggleGitDrawer,
    dockFeedback,
    setDockFeedback,
    filesCollapsed,
    toggleFilesCollapsed,
    diffMode,
    toggleDiffMode,
    branches,
    stashes,
    gitBusy,
    gitError,
    gitFeedback,
    historyRevision,
    loadGitTools,
    runGitAction,
    reviewedPaths,
    toggleReviewed,
    handleAddQueuedComment,
    handleClearQueuedComments,
    handleSubmitQueuedComments,
    files,
    counts,
    tracked,
    untracked,
    totals,
    empty,
    restoring,
    canUndo,
    emptyMessage,
    totalSummary,
    allPaths,
    navPaths,
    selectedSet,
    viewIndex,
    canCommit,
    handleCloseView,
    handleCancelUndo,
    handleUndoFile,
    toggleSelected,
    handleSelectAll,
    handleClearSelection,
    handleCommitted,
    handleAskUndo,
    toggleUntracked,
    handleScopeChange,
    handleToggleBranchScope,
    handleGitMutated,
    branchSummary,
    reviewedCount,
    activeChange,
    preParsed,
    preParsedTruncated,
  };
}
