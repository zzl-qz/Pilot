import { useStore } from '../store.js';
import { normalizePath } from './diff.js';
import { useIdeStore } from './ide/ide-store.js';
import type { UiState } from '../types/store.js';

export type NavigationTarget =
  | 'files'
  | 'terminal'
  | 'commands'
  | 'changes'
  | 'browser'
  | 'agents'
  | 'products'
  | 'chat'
  | 'instructions'
  | 'activity'
  | 'workbench-files';

let sidebarOpenBeforeIde: boolean | null = null;

/** 审阅抽屉仅在非 IDE 模式下实际可见，避免 IDE 模式读取陈旧的 inspectorOpen 误隐藏 Dock。 */
export function isInspectorVisible(ui: Pick<UiState, 'inspectorOpen' | 'ideMode'>): boolean {
  return Boolean(ui.inspectorOpen && !ui.ideMode);
}

/** 判定指定审阅抽屉页签当前是否实际可见。 */
export function isInspectorTabVisible(
  ui: Pick<UiState, 'inspectorOpen' | 'ideMode' | 'inspectorTab'>,
  tab: string
): boolean {
  return Boolean(ui.inspectorOpen && !ui.ideMode && ui.inspectorTab === tab);
}

/** 获取当前有效工作区路径（兼容草稿会话）。 */
export function getEffectiveWorkspace(
  state: Pick<ReturnType<typeof useStore.getState>, 'workspace' | 'draftSession'> = useStore.getState()
): string {
  return state.workspace || state.draftSession?.workspace || '';
}

/** 在「对话视角」与「AI-Native IDE 视角」之间切换：进入 IDE 时自动隐藏旧对话侧栏，退出时按桌面视口恢复。 */
export function setWorkbenchIdeMode(next?: boolean): void {
  useStore.getState().setUi((ui) => {
    const target = next === undefined ? !ui.ideMode : next;
    if (Boolean(ui.ideMode) === target) return {};
    if (target) {
      sidebarOpenBeforeIde = ui.sidebarOpen;
      return { ideMode: true, sidebarOpen: false };
    }
    const narrow = typeof window !== 'undefined'
      && typeof window.matchMedia === 'function'
      && window.matchMedia('(max-width: 960px)').matches;
    const restoreSidebar = narrow ? false : (sidebarOpenBeforeIde ?? ui.sidebarOpen);
    sidebarOpenBeforeIde = null;
    return { ideMode: false, sidebarOpen: restoreSidebar, ideAgentHistoryOpen: false };
  });
}

function ensureChangesLoaded(): void {
  const state = useStore.getState();
  if (state.sessionId && state.changesState !== 'loading' && state.changesState !== 'restoring') {
    void state.loadChanges();
  }
}

/** 模式感知打开文件：IDE 模式下留在 IDE 编辑器内打开，工作台模式下打开 Inspector 预览。 */
export async function navigateToFile(
  path: string,
  opts?: { line?: number; column?: number; diffMode?: 'code' | 'split' }
): Promise<void> {
  const target = String(path || '').trim();
  if (!target) return;
  const state = useStore.getState();
  if (state.ui.ideMode) {
    const effectiveWorkspace = getEffectiveWorkspace(state);
    if (opts?.diffMode === 'split') ensureChangesLoaded();
    await useIdeStore.getState().openFile(state.sessionId, effectiveWorkspace, target, {
      line: opts?.line,
      column: opts?.column,
      diffMode: opts?.diffMode
    });
    return;
  }
  await state.openPreview(target, opts?.line);
}

/** 模式感知查看变更 Diff：IDE 模式下留在 IDE 展开变更栏并切 split 对比，历史轮次缺失文件自动回退审阅面板。 */
export async function navigateToDiff(
  path?: string,
  opts?: { runId?: string; narrow?: boolean }
): Promise<void> {
  const target = String(path || '').trim();
  const state = useStore.getState();
  if (state.ui.ideMode) {
    const ide = useIdeStore.getState();
    if (target && opts?.runId) {
      if (!state.changeReport && state.sessionId && state.changesState !== 'loading' && state.changesState !== 'restoring') {
        await state.loadChanges();
      }
      const latest = useStore.getState();
      const normTarget = normalizePath(target);
      const liveEntry = (latest.changeReport?.files || []).find((f) => normalizePath(f.path) === normTarget);
      const isLiveDeleted = Boolean(liveEntry && String(liveEntry.status || '').toUpperCase().startsWith('D'));
      const latestRunId = latest.running ? (latest.runId || latest.lastRunId) : (latest.lastRunId || latest.runId);
      const isHistoricalRun = Boolean(latestRunId && opts.runId !== latestRunId);
      if (latest.changeReport && (!liveEntry || isLiveDeleted)) {
        setWorkbenchIdeMode(false);
        useStore.getState().setUi({
          inspectorOpen: true,
          inspectorTab: 'changes',
          reviewExpanded: false,
          changeView: target,
          reviewRunId: opts.runId,
          ...(opts?.narrow ? { sidebarOpen: false } : {})
        });
        useStore.getState().showNotice('该历史轮次改动已不在当前工作树，已切换至审阅面板查看该轮次 Diff');
        return;
      }
      ide.setLeftSidebarCollapsed(false);
      ide.setLeftSidebarTab('changes');
      ensureChangesLoaded();
      await ide.openFile(latest.sessionId, getEffectiveWorkspace(latest), target, { diffMode: 'split' });
      if (isHistoricalRun) {
        ide.setNotice({ tone: 'info', text: '当前展示实时工作树 Diff（如需查看历史轮次快照，可在对话视图审阅面板查看）' });
      }
      return;
    }
    ide.setLeftSidebarCollapsed(false);
    ide.setLeftSidebarTab('changes');
    ensureChangesLoaded();
    if (target) {
      await ide.openFile(state.sessionId, getEffectiveWorkspace(state), target, { diffMode: 'split' });
    }
    return;
  }
  const fallbackPath = !target && !opts?.runId
    ? (state.changeReport?.files?.find((f) => f && f.status !== '??')?.path ?? state.changeReport?.files?.[0]?.path ?? null)
    : null;
  state.setUi({
    inspectorOpen: true,
    inspectorTab: 'changes',
    reviewExpanded: false,
    changeView: target || fallbackPath,
    reviewRunId: opts?.runId ?? null,
    ...(opts?.narrow ? { sidebarOpen: false } : {})
  });
}

/** 顶栏「审阅」按钮与 Alt+R：IDE 模式下切换左侧 changes 面板，工作台模式下切换右侧审阅抽屉。 */
export function toggleReviewSurface(opts?: { narrow?: boolean; changeCount?: number }): void {
  const state = useStore.getState();
  if (state.ui.ideMode) {
    const ide = useIdeStore.getState();
    const changesActive = !ide.leftSidebarCollapsed && ide.leftSidebarTab === 'changes';
    if (changesActive) {
      ide.setLeftSidebarTab('files');
      return;
    }
    ide.setLeftSidebarCollapsed(false);
    ide.setLeftSidebarTab('changes');
    ensureChangesLoaded();
    return;
  }
  state.setUi((ui) => {
    if (ui.inspectorOpen) return { inspectorOpen: false, reviewExpanded: false };
    const inspectorTab = (opts?.changeCount ?? 0) > 0 ? 'changes' : (ui.inspectorTab || 'changes');
    return opts?.narrow
      ? { inspectorOpen: true, inspectorTab, sidebarOpen: false }
      : { inspectorOpen: true, inspectorTab };
  });
}

function mapInspectorTab(target: NavigationTarget): string {
  if (target === 'files') return 'preview';
  if (target === 'workbench-files') return 'files';
  return target;
}

/** 模式感知面板路由：IDE 内建能力留在 IDE，工作台独有面板通过 setWorkbenchIdeMode(false) 规范切出。 */
export function navigateToIdeOrInspector(
  target: NavigationTarget,
  opts?: { narrow?: boolean; uiPatch?: Partial<UiState> }
): void {
  const state = useStore.getState();
  if (state.ui.ideMode) {
    const ide = useIdeStore.getState();
    if (target === 'files') {
      ide.setLeftSidebarCollapsed(false);
      ide.setLeftSidebarTab('files');
      return;
    }
    if (target === 'changes') {
      ide.setLeftSidebarCollapsed(false);
      ide.setLeftSidebarTab('changes');
      ensureChangesLoaded();
      return;
    }
    if (target === 'terminal') {
      ide.setBottomDock(true, 'terminal');
      return;
    }
    if (target === 'commands') {
      const hasRunTasks = ide.activeRuns.length > 0 || state.commandTasks.length > 0;
      ide.setBottomDock(true, hasRunTasks ? 'run' : 'terminal');
      return;
    }
    setWorkbenchIdeMode(false);
  }
  const inspectorTab = mapInspectorTab(target);
  useStore.getState().setUi({
    inspectorOpen: true,
    inspectorTab,
    reviewExpanded: false,
    ...(opts?.narrow ? { sidebarOpen: false } : {}),
    ...(inspectorTab === 'changes' ? { reviewRunId: null, changeView: null } : {}),
    ...(opts?.uiPatch || {})
  });
}
