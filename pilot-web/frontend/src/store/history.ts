import type { StoreContext, StoreSlice } from './context.js';
import type { EventEnvelope } from '../types/events.js';
import type { HistoryPage } from '../types/api.js';
import type { ResultRow } from '../types/thread.js';
import type { Draft } from 'immer';
import type { StoreState } from '../types/store.js';
import { api } from '../api.js';
import { sortChangeFiles } from '../lib/changes.js';
import { humanizeError } from '../lib/errors.js';
import { canLoadEarlier, isValidEarlierHistoryPage } from '../lib/history.js';
import { applyEvent, initialThread, prependHistoryPage, appendHistoryPage, settleStoppedWork, advanceHistoryCursor, liveRunState, keepLiveRunState, type LiveRunState } from '../thread-reducer.js';
import { requireData } from './shared.js';

/** 历史窗口拥有预取缓存和请求代次；关闭会话时统一作废，版本变化交给事件流重建。 */
export function createHistoryController({ set, get }: StoreContext, rebuildStreamHistory: (sessionId: string) => Promise<void>) {
  let historyGeneration = 0;
  /*
   * 更早历史的「一页缓冲」。
   *
   * 只把预取距离调大不管用：用户快速上滑时两个视口一秒就滑完了，请求还在路上，
   * 贴到顶部仍旧要空等一趟网络。这里改成进入预取区就先把更早一页拉进内存，
   * 真正越过边界时只是把已有数据插进 DOM，省掉整趟往返。
   *
   * 不放进 zustand state：预取不该触发任何重渲染；插入时机由组件按「滚动是否停稳」决定，
   * 因为滚动过程中前插内容——浏览器的 scroll anchoring 在滚动时会被抑制——视口会被推走一截。
   */
  let earlierPage: { sessionId: string; before: number; events: EventEnvelope[]; hasMore: boolean; runChanges?: HistoryPage['runChanges'] } | null = null;
  let earlierInflight: { sessionId: string; before: number; promise: Promise<boolean> } | null = null;
  let earlierRequest: Promise<boolean> | null = null;   // 同一次边界触发的并发去重
  let laterInflight: { sessionId: string; after: number; promise: Promise<boolean> } | null = null;
  // 已经问过差异的结果卡。空快照也记在这里，避免上翻时反复打同一轮。
  let attachedDiffs = new Set<string>();

  /** 将随 /history 批量返回的 runChanges 摘要同步落回结果卡，消除加载后的 N+1 请求与二次撑高跳动。 */
  function hydrateEmbeddedRunDiffs(draft: Draft<StoreState>, runChanges: HistoryPage['runChanges'], sessionEpoch: number) {
    if (!runChanges || typeof runChanges !== 'object') return;
    for (const row of draft.thread.rows) {
      if (row.type !== 'result') continue;
      const runId = row.key.startsWith('result:run_') ? row.key.slice('result:'.length) : row.runIds?.at(-1) || '';
      if (!runId) continue;
      const report = runChanges[runId];
      if (!report) continue;
      attachedDiffs.add(`${sessionEpoch}:${row.key}`);
      const files = sortChangeFiles(report.files || []);
      if (files.length) {
        row.changedFiles = files;
        row.changedSummary = (report as { summary?: string | null }).summary || null;
      }
    }
  }

  /**
   * 把每一轮结束时存下的文件差异挂回对应的结果卡。
   * 实时跑完会拉一次；刷新、重连、上翻历史是回放，不走那条路，卡片会空着。
   */
  function attachRunDiffs() {
    const { sessionId, sessionEpoch } = get();
    if (!sessionId) return;
    const jobs: { key: string; runId: string; token: string }[] = [];
    for (const row of get().thread.rows) {
      if (row.type !== 'result') continue;
      const runId = row.key.startsWith('result:run_') ? row.key.slice('result:'.length) : '';
      if (!runId) continue;
      const token = `${sessionEpoch}:${row.key}`;
      if (attachedDiffs.has(token)) continue;
      attachedDiffs.add(token);
      jobs.push({ key: row.key, runId, token });
    }
    for (const job of jobs) {
      void api.runChanges(job.runId, true).then((report) => {
        if (get().sessionId !== sessionId || get().sessionEpoch !== sessionEpoch) return;
        const files = sortChangeFiles(report?.files || []);
        if (!files.length) return;
        set((draft) => {
          const row = draft.thread.rows.find((item): item is ResultRow => item.type === 'result' && item.key === job.key);
          if (!row) return;
          row.changedFiles = files;
          row.changedSummary = report?.summary || null;
        });
      }).catch(() => {
        attachedDiffs.delete(job.token);
      });
    }
  }

  function currentHistoryPage(sessionId: string, generation: number, revision?: number) {
    const state = get();
    if (state.sessionId !== sessionId || historyGeneration !== generation) return false;
    if (state.historyRevision != null && (revision ?? 0) !== state.historyRevision) {
      void rebuildStreamHistory(sessionId);
      return false;
    }
    return true;
  }

  function resetWindow() {
    const generation = ++historyGeneration;
    attachedDiffs = new Set();
    earlierPage = null;
    earlierInflight = null;
    earlierRequest = null;
    laterInflight = null;
    return generation;
  }

  function replayEvents(
    draft: Draft<StoreState>,
    events: EventEnvelope[],
    options: { hasMore: boolean; hasNewer: boolean; runChanges?: HistoryPage['runChanges']; epoch: number; live?: LiveRunState }
  ) {
    draft.thread = initialThread();
    draft.thread.replaying = true;
    for (const event of events) applyEvent(draft, event, { live: false });
    if (!draft.running) settleStoppedWork(draft);
    draft.thread.replaying = false;
    // 历史事件只决定行；这轮是否还在跑、有哪些待审批与子代理，按实时状态钉回去。
    if (options.live) keepLiveRunState(draft, options.live);
    draft.thread.cursor = advanceHistoryCursor(draft.thread, events);
    draft.thread.history.hasMore = options.hasMore;
    draft.thread.history.hasNewer = options.hasNewer;
    draft.thread.history.error = false;
    draft.thread.history.forwardError = false;
    hydrateEmbeddedRunDiffs(draft, options.runChanges, options.epoch);
  }

  const actions: StoreSlice<'loadHistory' | 'loadHistoryAround' | 'returnToLatest' | 'prefetchEarlier' | 'applyEarlierPage' | 'loadEarlier' | 'requestEarlierHistory' | 'loadLater' | 'requestLaterHistory'> = {
    /* ---------- 历史 ---------- */
    async loadHistory() {
      const { sessionId, thread } = get();
      if (!sessionId) return false;
      // 换会话 / 重建窗口：旧的预取页对不上新窗口的游标，直接丢弃
      const generation = resetWindow();
      try {
        const data = requireData(await api.history(sessionId, {
          limit: thread.history.pageSize, compactTools: true, alignTurns: true, minTurns: 3, includeRunChanges: true
        }));
        if (get().sessionId !== sessionId || historyGeneration !== generation) return false;
        const epoch = get().sessionEpoch;
        set((draft) => {
          draft.historyRevision = data.historyRevision ?? 0;
          draft.running = false;
          draft.runId = null;
          draft.lastRunId = null;
          draft.pendingApprovals = {};
          draft.pendingQuestions = {};
          draft.agents = {};
          draft.timeline = [];
          replayEvents(draft, data.events || [], {
            hasMore: Boolean(data.hasMore === true && (data.events?.length || 0) > 0),
            hasNewer: false,
            runChanges: data.runChanges,
            epoch
          });
          if (draft.thread.rows.some((row) => row.type === 'turn' || row.type === 'result')) {
            draft.hasRun = true;
          }
          // 窗口整体重建（切会话 / 重连）后落在最新一条，而不是停在上次的滚动位置。
          draft.ui.bottomSignal += 1;
        });
        // 回到最新后，把锚点历史期间停泊的实时事件补上。
        if (!get().thread.history.hasNewer) get().flushParkedEvents();
        attachRunDiffs();
        return true;
      } catch (error) {
        if (get().sessionId === sessionId && historyGeneration === generation) get().showNotice('读取历史失败：' + humanizeError(error).message);
        return false;
      }
    },

    /** 锚点直达：一次请求载入目标消息序号前后上下文窗口（支持搜索与远距书签 1 跳直达）。 */
    async loadHistoryAround(sequence) {
      const { sessionId, thread } = get();
      if (!sessionId || !Number.isSafeInteger(sequence) || sequence < 1) return false;
      const generation = resetWindow();
      try {
        const data = requireData(await api.history(sessionId, {
          limit: thread.history.pageSize, around: sequence, compactTools: true, alignTurns: true, includeRunChanges: true
        }));
        if (get().sessionId !== sessionId || historyGeneration !== generation) return false;
        const events = Array.isArray(data.events) ? data.events : [];
        if (!events.length) return false;
        const epoch = get().sessionEpoch;
        // 锚点页里的旧事件不能把当前这轮推成「已结束」、也不能清掉待审批队列。
        const live = liveRunState(get());
        set((draft) => {
          draft.historyRevision = data.historyRevision ?? draft.historyRevision ?? 0;
          replayEvents(draft, events, {
            hasMore: Boolean(data.hasMore === true),
            hasNewer: Boolean(data.hasNewer === true),
            runChanges: data.runChanges,
            epoch,
            live
          });
        });
        attachRunDiffs();
        // 中间还有没加载的历史时不能清空停泊区：翻回最新前这些实时事件是唯一副本。
        if (!get().thread.history.hasNewer) get().flushParkedEvents();
        return true;
      } catch {
        return false;
      }
    },

    /** 从锚点历史片段一键回到最新尾部并续接实时 SSE。 */
    async returnToLatest() {
      const sessionId = get().sessionId;
      if (!sessionId) return false;
      const loaded = await get().loadHistory();
      if (loaded && get().sessionId === sessionId) {
        get().flushParkedEvents();
        get().connectSse(sessionId, get().thread.cursor);
      }
      return loaded;
    },

    /**
     * 预取更早一页到内存。不插 DOM、不动 loading，滚动过程中调用也不会有副作用；
     * 同一游标只发一次请求，连续进入预取区不会重复打后端。
     */
    prefetchEarlier() {
      const { sessionId, thread } = get();
      const generation = historyGeneration;
      if (!sessionId || !thread.history.hasMore || thread.history.error) {
        return Promise.resolve(false);
      }
      const before = thread.windowEvents[0]?.sequence;
      if (!Number.isFinite(before)) {
        return Promise.resolve(false);
      }
      if (earlierPage && earlierPage.sessionId === sessionId && earlierPage.before === before) {
        return Promise.resolve(true);
      }
      if (earlierInflight && earlierInflight.sessionId === sessionId && earlierInflight.before === before) {
        return earlierInflight.promise;
      }
      const promise = api.history(sessionId, {
        limit: thread.history.pageSize, before, compactTools: true, alignTurns: true, minTurns: 3, includeRunChanges: true
      })
        .then((result) => {
          const data = requireData(result);
          if (!currentHistoryPage(sessionId, generation, data.historyRevision)) {
            return false;
          }
          const events = Array.isArray(data.events) ? data.events : [];
          if (!isValidEarlierHistoryPage(events, before)) {
            if (!events.length) {
              set((draft) => { draft.thread.history.hasMore = false; });
            }
            return false;
          }
          earlierPage = { sessionId, before, events, hasMore: data.hasMore === true, runChanges: data.runChanges };
          return true;
        })
        .catch(() => false)
        .finally(() => {
          if (earlierInflight && earlierInflight.promise === promise) {
            earlierInflight = null;
          }
        });
      earlierInflight = { sessionId, before, promise };
      return promise;
    },

    /** 缓冲里有对得上当前窗口的一页就直接插到最前面（同步，无网络往返）。 */
    applyEarlierPage() {
      const { sessionId, thread } = get();
      const before = thread.windowEvents[0]?.sequence;
      const page = earlierPage;
      if (!page || page.sessionId !== sessionId || page.before !== before) {
        return false;
      }
      earlierPage = null;
      const epoch = get().sessionEpoch;
      set((draft) => {
        const known = new Set(draft.thread.windowEvents.map((event) => event.sequence));
        const fresh = page.events.filter((event) => !known.has(event.sequence));
        if (fresh.length) {
          prependHistoryPage(draft, fresh);
        }
        draft.thread.history.hasMore = page.hasMore;
        draft.thread.history.error = false;
        hydrateEmbeddedRunDiffs(draft, page.runChanges, epoch);
      });
      // 用掉一页就顺手补下一页：连续上滑时第二屏开始也不必等网络。
      get().prefetchEarlier();
      attachRunDiffs();
      return true;
    },

    async loadEarlier() {
      const { sessionId, thread } = get();
      const generation = historyGeneration;
      if (!sessionId || !thread.windowEvents.length) {
        return false;
      }
      const before = thread.windowEvents[0].sequence;
      if (!Number.isFinite(before)) {
        return false;
      }
      const loadId = thread.history.loadId + 1;
      set((draft) => {
        draft.thread.history.loadId = loadId;
        draft.thread.history.loading = true;
        draft.thread.history.error = false;
      });
      try {
        const data = requireData(await api.history(sessionId, {
          limit: thread.history.pageSize, before, compactTools: true, alignTurns: true, minTurns: 3, includeRunChanges: true
        }));
        if (!currentHistoryPage(sessionId, generation, data.historyRevision)) {
          return false;
        }
        const older = Array.isArray(data.events) ? data.events : [];
        const epoch = get().sessionEpoch;
        set((draft) => {
          draft.thread.history.loading = false;
          if (!older.length) {
            draft.thread.history.hasMore = false;
            return;
          }
          const known = new Set(draft.thread.windowEvents.map((event) => event.sequence));
          const fresh = older.filter((event) => !known.has(event.sequence));
          if (!fresh.length) {
            draft.thread.history.hasMore = Boolean(data.hasMore === true && (data.events?.length || 0) > 0);
            return;
          }
          prependHistoryPage(draft, fresh);
          draft.thread.history.hasMore = Boolean(data.hasMore === true && (data.events?.length || 0) > 0);
          hydrateEmbeddedRunDiffs(draft, data.runChanges, epoch);
        });
        attachRunDiffs();
        return true;
      } catch (error) {
        if (historyGeneration !== generation || get().sessionId !== sessionId) return false;
        set((draft) => {
          draft.thread.history.loading = false;
          draft.thread.history.error = true;
        });
        get().showNotice('加载更早的消息失败：' + humanizeError(error).message);
        return false;
      }
    },

    /**
     * 用户在边界上要更早的消息了：缓冲命中就立刻插（用户感觉不到加载），
     * 预取在路上就等它（只等剩下的网络时间，不额外加一轮），都没有才退回整趟请求。
     */
    async requestEarlierHistory({ force = false } = {}) {
      if (earlierRequest) {
        return earlierRequest;
      }
      const { sessionId, thread } = get();
      const generation = historyGeneration;
      if (!canLoadEarlier({
        hasMore: thread.history.hasMore,
        loading: thread.history.loading,
        eventCount: thread.windowEvents.length
      })) {
        return false;
      }
      if (!force && thread.history.error) {
        return false;
      }
      if (get().applyEarlierPage()) {
        return true;
      }
      const request = (async () => {
        if (earlierInflight) {
          const ready = await earlierInflight.promise;
          if (historyGeneration !== generation || get().sessionId !== sessionId) return false;
          if (ready && get().applyEarlierPage()) {
            return true;
          }
        }
        return get().loadEarlier();
      })();
      earlierRequest = request;
      try {
        return await request;
      } finally {
        if (earlierRequest === request) earlierRequest = null;
      }
    },

    async loadLater() {
      const { sessionId, thread } = get();
      const generation = historyGeneration;
      if (!sessionId || !thread.windowEvents.length) {
        return false;
      }
      const after = thread.windowEvents[thread.windowEvents.length - 1].sequence;
      if (!Number.isFinite(after)) {
        return false;
      }
      if (laterInflight?.sessionId === sessionId && laterInflight.after === after) return laterInflight.promise;
      const promise = (async () => {
        try {
        const data = requireData(await api.history(sessionId, {
          limit: thread.history.pageSize, after, compactTools: true, includeRunChanges: true
        }));
        if (!currentHistoryPage(sessionId, generation, data.historyRevision)) {
          return false;
        }
        const newer = Array.isArray(data.events) ? data.events : [];
        const epoch = get().sessionEpoch;
        set((draft) => {
          draft.thread.history.forwardError = false;
          if (!newer.length) {
            draft.thread.history.hasNewer = false;
            return;
          }
          const known = new Set(draft.thread.windowEvents.map(event => event.sequence));
          const fresh = newer.filter(event => !known.has(event.sequence));
          if (!fresh.length) {
            // 空页同样要按这一页的边界推进游标，否则重连会从旧位置再拉一遍。
            draft.thread.cursor = advanceHistoryCursor(draft.thread, newer);
            draft.thread.history.hasNewer = data.hasMore === true;
            return;
          }
          appendHistoryPage(draft, fresh);
          draft.thread.history.hasNewer = data.hasMore === true;
          hydrateEmbeddedRunDiffs(draft, data.runChanges, epoch);
        });
        // 翻回最新后，把锚点/翻页期间停泊的实时事件补回窗口。
        if (!get().thread.history.hasNewer) get().flushParkedEvents();
        attachRunDiffs();
        return true;
      } catch (error) {
        if (historyGeneration !== generation || get().sessionId !== sessionId) return false;
        set((draft) => { draft.thread.history.forwardError = true; });
        get().showNotice('加载更新的消息失败：' + humanizeError(error).message);
        return false;
      }
      })();
      laterInflight = { sessionId, after, promise };
      try { return await promise; }
      finally { if (laterInflight?.promise === promise) laterInflight = null; }
    },

    async requestLaterHistory({ force = false } = {}) {
      const { thread } = get();
      if (!canLoadEarlier({
        hasMore: thread.history.hasNewer,
        loading: thread.history.loading,
        eventCount: thread.windowEvents.length
      })) {
        return false;
      }
      if (!force && thread.history.forwardError) {
        return false;
      }
      return get().loadLater();
    },

  };
  return {
    actions,
    reset() {
      resetWindow();
    }
  };
}
