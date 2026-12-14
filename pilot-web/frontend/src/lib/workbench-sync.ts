import type { WorkbenchRefresherOptions, RefreshOptions, WorkbenchView } from '../types/sync.js';
import type { ReducerState } from '../types/thread.js';
import { refreshLocalControlGuardCookie } from '../api.js';
import { errorInfo } from './errors.js';
import { safeSetItem } from './safe-storage.js';
import { settleStoppedWork } from '../thread-reducer.js';
/** 不重建编辑器和历史窗口的数据同步；Web 与桌面共用，后台窗口暂停轮询。 */
export function watchWorkbench({ refresh, window: win = window, document: doc = document, interval = 15000 }: { refresh: (options: RefreshOptions) => unknown; window?: Pick<Window, 'addEventListener' | 'removeEventListener' | 'setInterval' | 'clearInterval'>; document?: Pick<Document, 'hidden' | 'addEventListener' | 'removeEventListener'>; interval?: number }) {
  let lastWake = 0;
  const wake = () => {
    if (doc.hidden || Date.now() - lastWake < 1000) return;
    lastWake = Date.now();
    refresh({ silent: true, full: true });
  };
  const online = () => { if (!doc.hidden) refresh({ silent: true, full: true, reconnect: true }); };
  const timer = win.setInterval(() => { if (!doc.hidden) refresh({ silent: true }); }, interval);
  win.addEventListener('focus', wake);
  win.addEventListener('online', online);
  doc.addEventListener('visibilitychange', wake);
  return () => {
    win.clearInterval(timer);
    win.removeEventListener('focus', wake);
    win.removeEventListener('online', online);
    doc.removeEventListener('visibilitychange', wake);
  };
}

/** 同步只读数据，不重发指令、不切换任务；同一窗口、同一会话与代次的并发刷新才合并。 */
export function createWorkbenchRefresher({
  get, set, api, isCircuitOpen = () => false, resetCircuit
}: WorkbenchRefresherOptions) {
  type Wanted = { reconnect: boolean; notify: boolean; full: boolean };
  const wanted = new Map<string, Wanted>();
  let flight: { key: string; wanted: Wanted; promise: Promise<boolean> } | null = null;
  const scopeKey = () => `${get().sessionId || 'draft'}#${get().sessionEpoch}`;
  return function refreshWorkbench({ silent = false, full = !silent, reconnect = !silent }: RefreshOptions = {}) {
    const key = scopeKey();
    const flags = wanted.get(key) ?? { reconnect: false, notify: false, full: false };
    flags.reconnect ||= reconnect;
    flags.notify ||= !silent;
    flags.full ||= full;
    wanted.set(key, flags);
    // 旧会话的请求不能阻塞新会话：只有同一会话与代次的刷新才复用同一个 Promise
    if (flight && flight.key === key) return flight.promise;
    set(state => { state.ui.refreshing = true; });
    const run = async (): Promise<boolean> => {
      let ok = true;
      let superseded = false;
      // 记录发起时的会话与代次：等待基础数据期间切换了会话，这次刷新就已失效，不能顺手刷新新会话
      const startedSession = get().sessionId;
      const startedEpoch = get().sessionEpoch;
      const stillStarted = () => get().sessionId === startedSession && get().sessionEpoch === startedEpoch;
      try {
        const base = await Promise.allSettled([get().loadProjects({ strict: true }), get().loadSessions({ strict: true })]);
        const rejected = base.find(result => result.status === 'rejected');
        if (rejected) throw rejected.reason;
        get().flushEvents();
        if (!stillStarted()) { superseded = true; return false; }
        const { sessionId, sessionTitle, workspace, currentProjectId, runId, thread } = get();
        const cursor = thread.cursor;
        const current = stillStarted;
        if (sessionId) {
          const [detail, active] = await Promise.all([api.session(sessionId), api.activeRun(sessionId)]);
          if (!current()) { superseded = true; return false; }
          get().flushEvents();
          set(state => {
            const detailId = detail ? (detail.id ?? (detail as { sessionId?: string }).sessionId) : undefined;
            if (detail && detailId === sessionId) {
              if (state.sessionTitle === sessionTitle) state.sessionTitle = detail.title || state.sessionTitle;
              if (state.workspace === workspace && typeof detail.workspace === 'string' && state.workspace !== detail.workspace) {
                state.workspace = detail.workspace; state.fileIndex = { items: [], sessionId: null, loading: false };
              }
              if (state.currentProjectId === currentProjectId) state.currentProjectId = detail.projectId || null;
            }
            if (state.thread.cursor !== cursor || state.runId !== runId) return;
            if (active?.runId) { state.runId = active.runId; state.running = true; }
            else {
              state.runId = null;
              state.running = false;
              state.cancelling = false;
              state.pausing = false;
              settleStoppedWork(state as unknown as ReducerState);
            }
          });
          await get().loadQueue({ strict: true });
          if (!current()) { superseded = true; return false; }
          if (flags.full) {
            const work = [get().refreshContext({ strict: true }), get().loadPlan({ strict: true })];
            if (!get().taskDirty && !get().taskBusy) work.push(get().loadTask({ strict: true }));
            if (get().ui.inspectorOpen && ['changes', 'preview'].includes(get().ui.inspectorTab)) work.push(get().loadChanges({ strict: true }));
            if (get().loadSessionSandboxMode) work.push(get().loadSessionSandboxMode!());
            if (get().loadSessionPermissionMode) work.push(get().loadSessionPermissionMode!());
            const results = await Promise.allSettled(work);
            const failure = results.find(result => result.status === 'rejected');
            if (failure) throw failure.reason;
          }
          if (!current()) { superseded = true; return false; }
          // 显式重连（手动刷新/回到前台）允许解除熔断；后台定时同步须遵守熔断上限，避免无限重连坏流。
          if (flags.reconnect || (get().ui.connection.status === 'error' && !isCircuitOpen())) {
            if (flags.reconnect) {
              resetCircuit?.();
              void refreshLocalControlGuardCookie();
            }
            get().flushEvents();
            get().connectSse(sessionId, get().thread.cursor);
          }
        }
        set(state => {
          state.ui.syncError = ''; state.ui.lastSyncedAt = Date.now();
          if (flags.full) {
            state.ui.filesRevision = (state.ui.filesRevision || 0) + 1;
            state.fileIndex = { items: [], sessionId: null, loading: false };
          }
        });
      } catch (error) {
        ok = false;
        set(state => { state.ui.syncError = errorInfo(error).message || '无法读取最新数据'; });
      } finally {
        if (flags.notify && !superseded) get().showNotice(ok ? '已同步最新数据，草稿与附件已保留' : `刷新失败：${get().ui.syncError}，当前内容已保留`);
        // 只清理本次请求自己的状态；后来提交的新会话刷新不能被旧请求的 finally 抹掉
        if (wanted.get(key) === flags) wanted.delete(key);
        if (flight?.key === key && flight.wanted === flags) flight = null;
        set(state => { state.ui.refreshing = false; });
      }
      return ok;
    };
    const promise = run();
    flight = { key, wanted: flags, promise };
    return promise;
  };
}

const RESTORE_KEY = 'pilot.workbench.restore.v1';
export function saveWorkbenchView(storage: Pick<Storage, 'setItem'>, state: Partial<WorkbenchView>) {
  return safeSetItem(storage, RESTORE_KEY, JSON.stringify({
    sessionId: state.sessionId, draftSession: state.draftSession,
    workspace: state.workspace, currentProjectId: state.currentProjectId
  }));
}
export function takeWorkbenchView(storage: Pick<Storage, 'getItem' | 'removeItem'>): Partial<WorkbenchView> | null {
  try {
    const raw = storage.getItem(RESTORE_KEY);
    storage.removeItem(RESTORE_KEY);
    const view: Partial<WorkbenchView> | null = raw ? JSON.parse(raw) : null;
    return view && typeof view === 'object' && (typeof view.sessionId === 'string' || view.draftSession) ? view : null;
  } catch { return null; }
}
