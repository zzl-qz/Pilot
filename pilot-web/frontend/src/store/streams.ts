import type { Draft } from 'immer';
import type { StoreContext, StoreSlice } from './context.js';
import type { PendingInteractionsSnapshot, RunAttentionPayload } from '../types/api.js';
import type { EventEnvelope } from '../types/events.js';
import type { PendingQuestion, ResultRow } from '../types/thread.js';
import { api, apiJson, refreshLocalControlGuardCookie } from '../api.js';
import { applyEvent, restoreLiveOutput } from '../thread-reducer.js';
import { EVENT_TYPES } from '../event-types.js';
import { humanizeError } from '../lib/errors.js';
import { isEphemeral, isRunEnd } from '../lib/events.js';
import { browserStateUpdate, hasActiveBrowserOverlay } from '../lib/browser-mirror.js';
import { sortChangeFiles } from '../lib/changes.js';
import { classifyModelError } from '../lib/model-settings.js';
import { isCommandActive } from '../lib/command-tasks.js';
import { useIdeStore } from '../lib/ide/ide-store.js';
import { isInspectorTabVisible, isInspectorVisible, navigateToIdeOrInspector } from '../lib/navigation.js';
import { unrefTimer } from './context.js';
import { requireData } from './shared.js';

const RECONNECT_BASE_MS = 800;
const RECONNECT_MAX_MS = 15000;
const CONNECTION_STABLE_MS = 10000;
export const SSE_HEARTBEAT_TIMEOUT_MS = 45000;
const MAX_STREAM_FAILURES = 3;
const MAX_MIRROR_RETRIES = 6;

/** 统一拥有连接、帧批处理、重连退避和面板轮询，关闭时一起清理。 */
export function createSessionStreams(
  { get, set }: StoreContext,
  resetHistory: () => void,
  applyAttention: (
    kind: string,
    title: string,
    events?: EventEnvelope[],
    beforeQuestions?: Record<string, PendingQuestion>
  ) => void,
  onRunAttention?: (payload: RunAttentionPayload) => void
) {
  let eventSource: EventSource | null = null;
  let eventSourceSessionId: string | null = null;
  let reconnectTimer: ReturnType<typeof setTimeout> | undefined;
  let stableConnectionTimer: ReturnType<typeof setTimeout> | undefined;
  let heartbeatTimer: ReturnType<typeof setTimeout> | undefined;
  let streamPaused = false;
  let circuitOpen = false;
  let streamFailures = 0;
  let streamGeneration = 0;
  let mirrorSource: EventSource | null = null;
  let mirrorReconnectTimer: ReturnType<typeof setTimeout> | undefined;
  let mirrorAttempt = 0;
  let externalMirrorStreamActive = false;
  let browserAutoOpenedRunKey = '';
  let commandTimer: ReturnType<typeof setTimeout> | undefined;
  let commandPollInFlight = false;
  let commandPollSession: string | null = null;
  let globalSource: EventSource | null = null;
  let globalReconnectTimer: ReturnType<typeof setTimeout> | undefined;
  let globalAttempt = 0;
  let globalWanted = false;
  let globalChannel: BroadcastChannel | null = null;
  let globalLeaderAbort: AbortController | null = null;
  let globalLeaderRelease: (() => void) | null = null;
  let globalLeaderActive = false;
  let lastGlobalSnapshot: PendingInteractionsSnapshot | null = null;
  let visibilityBound = false;
  const isDocHidden = () => typeof document !== 'undefined' && Boolean(document.hidden);
  let taskRefreshTimer: ReturnType<typeof setTimeout> | undefined;
  let lastTaskRefreshAt = 0;
  const TASK_REFRESH_THROTTLE_MS = 1500;

  function clearTaskRefreshTimer() {
    clearTimeout(taskRefreshTimer);
    taskRefreshTimer = undefined;
  }

  function scheduleTaskRefresh(immediate: boolean) {
    const sessionId = get().sessionId;
    const sessionEpoch = get().sessionEpoch;
    if (!sessionId) return;
    const now = Date.now();
    if (immediate || now - lastTaskRefreshAt >= TASK_REFRESH_THROTTLE_MS) {
      clearTaskRefreshTimer();
      lastTaskRefreshAt = now;
      get().loadTask();
      return;
    }
    if (taskRefreshTimer != null) return;
    taskRefreshTimer = setTimeout(() => {
      taskRefreshTimer = undefined;
      if (get().sessionId !== sessionId || get().sessionEpoch !== sessionEpoch) return;
      lastTaskRefreshAt = Date.now();
      get().loadTask();
    }, Math.max(100, TASK_REFRESH_THROTTLE_MS - (now - lastTaskRefreshAt)));
    unrefTimer(taskRefreshTimer);
  }

  /*
   * SSE 事件按帧合并。
   *
   * 每个 token 都是一条独立的 SSE 消息，也就是一个独立的宏任务——React 的自动批处理只在
   * 同一任务内生效，逐条 set 的结果是「一个 token 一次完整提交」：整条消息列表重渲染、
   * 当前消息的 markdown 重解析、行高变化、贴底跟随重排，叠起来就是肉眼看到的抽动。
   * 旧实现（app.js）在 paintMarkdown 外面套了 requestAnimationFrame，一帧最多画一次，
   * 这里把同一层保护补回到 store 入口：一帧内到达的事件合并成一次 set。
   *
   * assistant.block.preview 是纯界面增量，不推进游标（否则正式事件会被当成重复丢掉）。
   */
  let eventQueue: Array<{ event: EventEnvelope; sessionId: string; sessionEpoch: number }> = [];
/*
 * 停泊区：用户用锚点跳到了历史窗口（hasNewer），而中间这段历史还没加载。
 *
 * 这时实时事件直接追到旧窗口尾部，等于在窗口里挖掉中间一段：以后再 loadLater
 * 从尾部游标要，中间的永远拿不回来。所以先原样停在这里，只记住最新序号；
 * 用户回到最新（returnToLatest / 重新加载窗口）后整批补上，中间那段由历史重放覆盖。
 */
let parkedEvents: Array<{ event: EventEnvelope; sessionId: string; sessionEpoch: number }> = [];
let parkedLatest: { sessionId: string; sessionEpoch: number; sequence: number } | null = null;
const MAX_PARKED_EVENTS = 2048;

/** 停泊期间见到的最大序号：内存被截断时也不至于把已有历史再回放一遍。 */
function noteParked(queued: { event: EventEnvelope; sessionId: string; sessionEpoch: number }) {
  const sequence = Number(queued.event.sequence);
  if (!Number.isFinite(sequence)) return;
  if (parkedLatest && parkedLatest.sessionId === queued.sessionId && parkedLatest.sessionEpoch === queued.sessionEpoch) {
    parkedLatest.sequence = Math.max(parkedLatest.sequence, sequence);
    return;
  }
  parkedLatest = { sessionId: queued.sessionId, sessionEpoch: queued.sessionEpoch, sequence };
}
  let flushHandle: number | undefined;
  let flushTimer: ReturnType<typeof setTimeout> | undefined;
  let flushGeneration = 0;
  let queuedBytes = 0;
  const MAX_QUEUED_EVENTS = 2048;
  const MAX_QUEUED_BYTES = 8 * 1024 * 1024;
  const wireEncoder = new TextEncoder();

  function cancelFlush() {
    flushGeneration++;
    if (flushHandle != null && typeof cancelAnimationFrame === 'function') cancelAnimationFrame(flushHandle);
    clearTimeout(flushTimer);
    flushHandle = undefined;
    flushTimer = undefined;
  }

  function scheduleFlush() {
    if (flushTimer != null) {
      return;
    }
    const generation = ++flushGeneration;
    const run = () => {
      if (generation !== flushGeneration) return;
      cancelFlush();
      get().flushEvents();
    };
    // 后台标签可能暂停 rAF，必须同时安排定时兜底，而非仅在 API 不存在时使用。
    flushTimer = setTimeout(run, 50);
    if (typeof requestAnimationFrame === 'function') flushHandle = requestAnimationFrame(run);
  }

  function discardQueuedEvents() {
    eventQueue = [];
    parkedEvents = [];
    parkedLatest = null;
    queuedBytes = 0;
    cancelFlush();
  }

  /**
   * 停泊区的实时事件：
   * - 已回到最新（hasNewer 为 false）：逐条补回窗口；
   * - 仍在旧窗口：只把最新序号追上去，供下次续订重新拉，绝不往缺口里拼。
   */
  function replayParkedEvents() {
    const latest = parkedLatest;
    if (get().thread.history.hasNewer) {
      // 旧窗口还缺中间段：只把游标追到最新序号，停泊事件必须留着等翻回最新再补。
      parkedLatest = null;
      if (latest) {
        set((draft) => {
          if (draft.sessionId !== latest.sessionId || draft.sessionEpoch !== latest.sessionEpoch) return;
          if (latest.sequence > draft.thread.cursor) draft.thread.cursor = latest.sequence;
        });
      }
      return;
    }
    parkedLatest = null;
    if (!parkedEvents.length) {
      if (latest) {
        set((draft) => {
          if (draft.sessionId !== latest.sessionId || draft.sessionEpoch !== latest.sessionEpoch) return;
          if (latest.sequence > draft.thread.cursor) draft.thread.cursor = latest.sequence;
        });
      }
      return;
    }
    const batch = parkedEvents;
    parkedEvents = [];
    const applied: EventEnvelope[] = [];
    try {
      set((draft) => {
        if (draft.thread.history.hasNewer) return;
        // 游标可能已被停泊区追到最新，但窗口里未必真有这条：只跳过窗口已有的序号。
        const seen = new Set(draft.thread.windowEvents.map((item) => item.sequence));
        for (const parked of batch) {
          if (draft.sessionId !== parked.sessionId || draft.sessionEpoch !== parked.sessionEpoch) continue;
          const item = parked.event;
          if (!isEphemeral(item.type) && seen.has(item.sequence)) continue;
          if (!isEphemeral(item.type)) seen.add(item.sequence);
          applyEvent(draft, item, { live: true });
          applied.push(item);
        }
      });
    } catch (error) {
      console.warn('[sse] 停泊事件回放失败，交给历史重建', error);
      const sessionId = get().sessionId;
      if (sessionId) recoverEventStream(sessionId, '停泊事件无法恢复');
      return;
    }
    for (const item of applied) {
      try { get().settleEvent(item, get()); }
      catch (error) { console.warn('[sse] 停泊事件的附属刷新失败', error); }
    }
  }

  function clearHeartbeatTimer() {
    clearTimeout(heartbeatTimer);
    heartbeatTimer = undefined;
  }

  function armHeartbeatWatchdog(sessionId: string, source: EventSource) {
    clearHeartbeatTimer();
    if (isDocHidden()) return;
    heartbeatTimer = setTimeout(() => {
      heartbeatTimer = undefined;
      if (eventSource !== source || get().sessionId !== sessionId || isDocHidden()) return;
      console.warn('[sse] 心跳超时，主动断开并尝试重连', { sessionId, timeoutMs: SSE_HEARTBEAT_TIMEOUT_MS });
      disconnectSse();
      set((draft) => {
        draft.ui.connection = { status: 'error', text: '心跳超时，重连中' };
      });
      get().scheduleReconnect(sessionId);
    }, SSE_HEARTBEAT_TIMEOUT_MS);
    unrefTimer(heartbeatTimer);
  }

  function disconnectSse() {
    eventSource?.close();
    eventSource = null;
    eventSourceSessionId = null;
    clearHeartbeatTimer();
    clearTimeout(stableConnectionTimer);
    stableConnectionTimer = undefined;
  }

  /** 确认游标不动，丢弃未确认缓存并重新获取；重复坏事件有限重试后停止。 */
  function recoverEventStream(sessionId: string, reason: string) {
    if (get().sessionId !== sessionId || streamPaused) return;
    streamPaused = true;
    streamGeneration++;
    disconnectSse();
    discardQueuedEvents();
    clearTimeout(reconnectTimer);
    reconnectTimer = undefined;
    const retry = ++streamFailures <= MAX_STREAM_FAILURES;
    circuitOpen = !retry;
    set(draft => {
      draft.ui.connection = { status: 'error', text: retry ? '正在恢复事件' : '事件恢复失败，请刷新' };
    });
    if (retry) get().scheduleReconnect(sessionId);
    else get().showNotice(reason + '，已暂停自动重试。可点击重新连接或检查服务端状态。', {
      label: '重新连接',
      onAction: () => { void get().refreshWorkbench({ full: true, reconnect: true }); }
    });
  }

  /** 历史编辑后重建显示；不重置输入组件或附件草稿。 */
  async function rebuildStreamHistory(sessionId: string) {
    streamGeneration++;
    const epoch = get().sessionEpoch;
    streamPaused = true;
    disconnectSse();
    clearTimeout(reconnectTimer); reconnectTimer = undefined;
    discardQueuedEvents();
    const loaded = await get().loadHistory();
    const state = get();
    if (state.sessionId !== sessionId || state.sessionEpoch !== epoch) return;
    if (loaded) {
      state.connectSse(sessionId, state.thread.cursor);
      replayParkedEvents();
      state.loadPlan(); state.loadTask(); state.refreshContext();
    } else {
      streamPaused = false;
      recoverEventStream(sessionId, '历史版本更新后无法重新加载');
    }
  }

  function clearCommandTimer() {
    clearTimeout(commandTimer);
    commandTimer = undefined;
  }

  function closeStreams() {
    streamGeneration++;
    browserAutoOpenedRunKey = '';
    resetHistory();
    disconnectSse();
    streamPaused = false;
    circuitOpen = false;
    streamFailures = 0;
    discardQueuedEvents();
    clearTimeout(mirrorReconnectTimer);
    mirrorReconnectTimer = undefined;
    mirrorAttempt = 0;
    if (mirrorSource) {
      mirrorSource.close();
      mirrorSource = null;
    }
    clearCommandTimer();
    clearTaskRefreshTimer();
    lastTaskRefreshAt = 0;
    commandPollSession = null;
    clearTimeout(reconnectTimer);
    reconnectTimer = undefined;
  }

  function closeAllStreams() {
    closeStreams();
    globalWanted = false;
    externalMirrorStreamActive = false;
    globalLeaderActive = false;
    globalLeaderAbort?.abort();
    globalLeaderAbort = null;
    globalLeaderRelease?.();
    globalLeaderRelease = null;
    globalChannel?.close();
    globalChannel = null;
    lastGlobalSnapshot = null;
    globalSource?.close();
    globalSource = null;
    globalAttempt = 0;
    clearTimeout(globalReconnectTimer);
    globalReconnectTimer = undefined;
    if (visibilityBound && typeof document !== 'undefined') {
      document.removeEventListener('visibilitychange', onDocumentVisibility);
      visibilityBound = false;
    }
  }

  function onDocumentVisibility() {
    if (isDocHidden()) {
      clearHeartbeatTimer();
      clearTimeout(mirrorReconnectTimer);
      mirrorReconnectTimer = undefined;
      if (mirrorSource) {
        mirrorSource.close();
        mirrorSource = null;
      }
      return;
    }
    if (eventSource && eventSourceSessionId && get().sessionId === eventSourceSessionId) {
      armHeartbeatWatchdog(eventSourceSessionId, eventSource);
    }
    if (!externalMirrorStreamActive && get().sessionId && !mirrorSource) connectMirror();
  }

  function ensureVisibilityHook() {
    if (visibilityBound || typeof document === 'undefined' || typeof document.addEventListener !== 'function') return;
    document.addEventListener('visibilitychange', onDocumentVisibility);
    visibilityBound = true;
  }

  function maybeAutoOpenBrowserInspector() {
    const state = get();
    if (!state.sessionId || hasActiveBrowserOverlay(state.ui)) return;
    if (state.ui.ideMode) return;
    if (isInspectorTabVisible(state.ui, 'browser')) return;
    const runKey = `${state.sessionId}:${state.runId || 'idle'}`;
    if (browserAutoOpenedRunKey === runKey) return;
    browserAutoOpenedRunKey = runKey;
    set(draft => {
      draft.ui.inspectorOpen = true;
      draft.ui.inspectorTab = 'browser';
      draft.ui.browserDot = false;
    });
  }

  function applyMirrorEvent(kind: string, rawData: string) {
    let payload: unknown;
    try { payload = kind === 'closed' ? null : JSON.parse(rawData); }
    catch { return; }
    const prevControlled = Boolean(get().ui.mirror.agentControlled);
    const update = browserStateUpdate(kind, payload, get().ui.mirror);
    set(draft => {
      Object.assign(draft.ui.mirror, update);
      if ((kind === 'state' || kind === 'status') && payload && typeof payload === 'object' && !Array.isArray(payload)) {
        const data = payload as Record<string, unknown>;
        if (typeof data.capable === 'boolean' || typeof data.available === 'boolean') {
          const prev = draft.ui.browserStatus;
          draft.ui.browserStatus = {
            enabled: prev?.enabled ?? true,
            capable: typeof data.capable === 'boolean' ? data.capable : (prev?.capable ?? true),
            available: typeof data.available === 'boolean' ? data.available : (prev?.available ?? true),
            ...(prev || {}),
            ...(typeof data.capable === 'boolean' ? { capable: data.capable } : {}),
            ...(typeof data.available === 'boolean' ? { available: data.available } : {}),
            ...(typeof data.backendMode === 'string' ? { backendMode: data.backendMode } : {}),
            ...(typeof data.externalCdp === 'boolean' ? { externalCdp: data.externalCdp } : {}),
            ...(typeof data.cdpEndpoint === 'string' ? { cdpEndpoint: data.cdpEndpoint } : {})
          };
        }
      }
      if (kind === 'handoff') {
        const data = payload && typeof payload === 'object' ? (payload as Record<string, unknown>) : null;
        if (data?.event === 'requested') {
          draft.ui.browserDot = true;
          draft.ui.attentionKind = 'attention';
        }
      }
    });
    if (kind === 'control-state' && update.agentControlled && !prevControlled) {
      maybeAutoOpenBrowserInspector();
    }
    if (kind === 'control-stopped') {
      get().showNotice('已停止浏览器自动控制，页面控制权已交回给你。');
    }
    if (kind === 'handoff') {
      const data = payload && typeof payload === 'object' ? (payload as Record<string, unknown>) : null;
      if (data?.event === 'requested') {
        maybeAutoOpenBrowserInspector();
        const h = data.handoff && typeof data.handoff === 'object' ? (data.handoff as Record<string, unknown>) : null;
        const reason = typeof h?.reason === 'string' && h.reason ? h.reason : '需要你在浏览器页面亲自完成登录、验证或支付';
        get().showNotice(`浏览器请求接管：${reason}`, {
          label: '查看浏览器',
          onAction: () => navigateToIdeOrInspector('browser')
        });
      }
    }
  }

  function connectMirror() {
    const { sessionId, sessionEpoch } = get();
    if (!sessionId || externalMirrorStreamActive || isDocHidden()) return;
    ensureVisibilityHook();
    mirrorSource?.close();
    const source = new EventSource(`/api/sessions/${encodeURIComponent(sessionId)}/browser/state-stream`);
    mirrorSource = source;
    const current = () => mirrorSource === source && get().sessionId === sessionId && get().sessionEpoch === sessionEpoch;
    for (const kind of ['nav', 'state', 'status', 'action', 'tabs', 'control-state', 'control-stopped', 'handoff', 'evidence', 'closed']) {
      source.addEventListener(kind, (message) => {
        if (!current()) return;
        applyMirrorEvent(kind, message.data);
      });
    }
    source.onopen = () => {
      if (current()) {
        mirrorAttempt = 0;
      }
    };
    source.onerror = () => {
      const isCurrent = current();
      source.close();
      if (mirrorSource === source) {
        mirrorSource = null;
      }
      if (!isCurrent || mirrorReconnectTimer != null || mirrorAttempt >= MAX_MIRROR_RETRIES) {
        return;
      }
      const attempt = ++mirrorAttempt;
      const delay = Math.min(RECONNECT_MAX_MS, RECONNECT_BASE_MS * 2 ** Math.min(attempt - 1, 4));
      mirrorReconnectTimer = setTimeout(() => {
        mirrorReconnectTimer = undefined;
        if (get().sessionId === sessionId && get().sessionEpoch === sessionEpoch && !mirrorSource) {
          connectMirror();
        }
      }, delay);
      unrefTimer(mirrorReconnectTimer);
    };
  }

  function shouldPollCommands() {
    const state = get();
    const hidden = typeof document !== 'undefined' && document.hidden;
    const ideRunVisible = Boolean(
      state.ui.ideMode && useIdeStore.getState().bottomDockOpen && useIdeStore.getState().bottomDockTab === 'run'
    );
    return !hidden && (state.running || state.commandTasks.some(isCommandActive)
      || isInspectorTabVisible(state.ui, 'commands') || ideRunVisible);
  }

  function scheduleCommandPoll(sessionId: string, sessionEpoch: number, immediate: boolean) {
    if (!sessionId || commandPollSession !== sessionId) return;
    const schedule = () => {
      clearCommandTimer();
      if (!shouldPollCommands() || commandPollSession !== sessionId || get().sessionId !== sessionId) return;
      commandTimer = setTimeout(() => { void poll(); }, 5000);
      unrefTimer(commandTimer);
    };
    const poll = async () => {
      commandTimer = undefined;
      if (commandPollSession !== sessionId || get().sessionId !== sessionId || commandPollInFlight) return;
      commandPollInFlight = true;
      try {
        await get().loadCommandTasks();
        if (get().sessionId !== sessionId || get().sessionEpoch !== sessionEpoch) return;
        const tasks = get().commandTasks;
        const detailId = get().commandDetail?.taskId || get().commandDetail?.id;
        const current = detailId ? tasks.find((task) => (task.taskId || task.id) === detailId) : null;
        if (current) get().loadCommandLog(current);
      } finally {
        commandPollInFlight = false;
        schedule();
      }
    };
    if (immediate) {
      clearCommandTimer();
      void poll();
    } else if (!commandTimer && !commandPollInFlight) {
      schedule();
    }
  }

  function connectCommandTasks() {
    const { sessionId, sessionEpoch } = get();
    clearCommandTimer();
    if (!sessionId) {
      commandPollSession = null;
      return;
    }
    commandPollSession = sessionId;
    // 切换会话先拉一次快照（更新后台命令徽标），后续仅在命令运行/Agent 执行中或命令面板打开时轮询。
    scheduleCommandPoll(sessionId, sessionEpoch, true);
  }

  function refreshCommandPolling() {
    const { sessionId, sessionEpoch, ui } = get();
    if (!sessionId || commandPollSession !== sessionId) {
      clearCommandTimer();
      return;
    }
    if (!shouldPollCommands()) {
      clearCommandTimer();
      return;
    }
    if (commandTimer || commandPollInFlight) return;
    const ideRunVisible = Boolean(
      ui.ideMode && useIdeStore.getState().bottomDockOpen && useIdeStore.getState().bottomDockTab === 'run'
    );
    const panelVisible = isInspectorTabVisible(ui, 'commands') || ideRunVisible;
    scheduleCommandPoll(sessionId, sessionEpoch, panelVisible);
  }

  function enqueueEvent(event: EventEnvelope, estimatedBytes?: number) {
    const { sessionId, sessionEpoch } = get();
    if (!sessionId || streamPaused || event?.sessionId !== sessionId) {
      return;
    }
    if (!Number.isSafeInteger(event.sequence) || event.sequence < 0 || typeof event.type !== 'string'
        || !event.payload || typeof event.payload !== 'object' || Array.isArray(event.payload)) {
      recoverEventStream(sessionId, '事件格式无效');
      return;
    }
    const thread = get().thread;
    if (!isEphemeral(event.type) && event.sequence <= thread.cursor) {
      // 重连/重放重复推送：同一序号不再应用一次
      return;
    }
    const bytes = estimatedBytes != null && estimatedBytes < MAX_QUEUED_BYTES
      ? estimatedBytes
      : wireEncoder.encode(JSON.stringify(event)).byteLength;
    if (eventQueue.length >= MAX_QUEUED_EVENTS || queuedBytes + bytes > MAX_QUEUED_BYTES) {
      // 优先应用已有的有效批次，后台节流也不能无限堆积。
      get().flushEvents();
    }
    if (streamPaused) return;
    if (bytes > MAX_QUEUED_BYTES) {
      recoverEventStream(sessionId, '单条事件超过可处理大小');
      return;
    }
    eventQueue.push({ event, sessionId, sessionEpoch });
    queuedBytes += bytes;
    scheduleFlush();
  }

  const actions: StoreSlice<'connectSse' | 'scheduleReconnect' | 'handleEvent' | 'flushEvents' | 'flushParkedEvents' | 'settleEvent' | 'ensureMirror' | 'handleMirrorEvent' | 'setMirrorStreamActive' | 'connectGlobalInteractions'> = {
    /* ---------- SSE ---------- */
    connectSse(sessionId, cursor) {
      if (get().sessionId !== sessionId) return;
      if (circuitOpen && get().ui.connection.status === 'error') return;
      const generation = ++streamGeneration;
      disconnectSse();
      clearTimeout(reconnectTimer);
      reconnectTimer = undefined;
      streamPaused = false;
      const revision = get().historyRevision;
      const source = new EventSource(`/api/sessions/${encodeURIComponent(sessionId)}/events?after=${cursor}${revision == null ? '' : `&revision=${revision}`}`);
      eventSource = source;
      eventSourceSessionId = sessionId;
      ensureVisibilityHook();
      const current = () => eventSource === source && get().sessionId === sessionId;
      const touchHeartbeat = () => {
        if (current()) armHeartbeatWatchdog(sessionId, source);
      };
      const handle = (message: MessageEvent<string>) => {
        if (!current()) return;
        touchHeartbeat();
        try {
          const raw = typeof message.data === 'string' ? message.data : '';
          const event = JSON.parse(raw) as EventEnvelope;
          if (!event || typeof event !== 'object' || event.sessionId !== sessionId) throw new Error('事件会话无效');
          enqueueEvent(event, raw.length * 2);
        } catch (error) {
          console.warn('[sse] 事件解析失败', error);
          recoverEventStream(sessionId, '事件数据无法解析');
        }
      };
      for (const type of EVENT_TYPES) {
        source.addEventListener(type, handle);
      }
      source.addEventListener('user.message', handle);
      for (const pingType of ['heartbeat', 'stream.heartbeat', 'ping']) {
        source.addEventListener(pingType, touchHeartbeat);
      }
      source.addEventListener('stream.error', (message: MessageEvent<string>) => {
        if (!current()) return;
        disconnectSse();
        streamPaused = true;
        discardQueuedEvents();
        let reason = '事件恢复失败，请刷新后重试';
        try { reason = JSON.parse(message.data).payload?.message || reason; } catch { /* 使用明确的默认提示 */ }
        set(draft => { draft.ui.connection = { status: 'error', text: reason }; });
        get().showNotice(reason);
      });
      source.addEventListener('stream.preview', (message: MessageEvent<string>) => {
        if (!current()) return;
        touchHeartbeat();
        try {
          const control = JSON.parse(message.data), snapshot = control.payload;
          if (control.sessionId !== sessionId || !snapshot || snapshot.historyRevision !== get().historyRevision
              || !Number.isSafeInteger(snapshot.baseSequence) || !Number.isSafeInteger(snapshot.previewOffset)
              || snapshot.previewOffset < 0 || typeof snapshot.previewId !== 'string' || typeof snapshot.runId !== 'string'
              || typeof snapshot.complete !== 'boolean' || !Array.isArray(snapshot.blocks)) {
            throw new Error('临时输出状态无效');
          }
          get().flushEvents();
          if (streamPaused) return;
          set(draft => { restoreLiveOutput(draft, snapshot); });
          if (!snapshot.complete) get().showNotice('当前临时输出未完整保留，完整内容将在正式结果到达后更新。');
        } catch { recoverEventStream(sessionId, '临时输出恢复失败'); }
      });
      source.addEventListener('stream.event', async (message: MessageEvent<string>) => {
        if (!current()) return;
        touchHeartbeat();
        const epoch = get().sessionEpoch;
        try {
          const control = JSON.parse(message.data);
          const sequence = control.payload?.sequence, revision = control.payload?.historyRevision;
          if (control.sessionId !== sessionId || !Number.isSafeInteger(sequence) || sequence < 1 || !Number.isSafeInteger(revision)) throw new Error('事件引用无效');
          get().flushEvents();
          if (streamPaused) return;
          disconnectSse();
          streamPaused = true;
          const result = requireData(await apiJson<{ event: EventEnvelope; historyRevision: number }>(
            `/api/sessions/${encodeURIComponent(sessionId)}/events/${sequence}?revision=${revision}`));
          if (get().sessionId !== sessionId || get().sessionEpoch !== epoch || generation !== streamGeneration) return;
          if (result.historyRevision !== revision || result.event.sequence !== sequence || result.event.sessionId !== sessionId) throw new Error('事件引用与响应不匹配');
          streamPaused = false;
          get().handleEvent(result.event); get().flushEvents();
          if (!streamPaused) get().connectSse(sessionId, get().thread.cursor);
        } catch (error) {
          if (get().sessionId !== sessionId || get().sessionEpoch !== epoch || generation !== streamGeneration) return;
          streamPaused = false;
          recoverEventStream(sessionId, '长消息读取失败：' + humanizeError(error).message);
        }
      });
      for (const kind of ['stream.ready', 'stream.reset']) {
        source.addEventListener(kind, (message: MessageEvent<string>) => {
          if (!current()) return;
          touchHeartbeat();
          try {
            const control = JSON.parse(message.data);
            const revision = control.payload?.historyRevision;
            if (control.sessionId !== sessionId || !Number.isSafeInteger(revision) || revision < 0) throw new Error('历史版本无效');
            if (kind === 'stream.reset' || get().historyRevision != null && get().historyRevision !== revision) {
              void rebuildStreamHistory(sessionId);
            } else set(draft => { draft.historyRevision = revision; });
          } catch { recoverEventStream(sessionId, '历史版本信息无效'); }
        });
      }
      source.onopen = () => {
        if (!current()) return;
        armHeartbeatWatchdog(sessionId, source);
        set((draft) => {
          draft.ui.connection = { status: 'ok', text: '已连接' };
          draft.ui.unauthorized = '';
        });
        clearTimeout(stableConnectionTimer);
        stableConnectionTimer = setTimeout(() => {
          stableConnectionTimer = undefined;
          if (current()) {
            circuitOpen = false;
            streamFailures = 0;
            set(draft => { draft._reconnectAttempt = 0; });
          }
        }, CONNECTION_STABLE_MS);
      };
      source.onerror = () => {
        if (!current()) return;
        disconnectSse();
        set((draft) => { draft.ui.connection = { status: 'error', text: '重连中' }; });
        get().scheduleReconnect(sessionId);
      };
    },

    scheduleReconnect(sessionId) {
      if (reconnectTimer != null || get().sessionId !== sessionId) {
        return;
      }
      const attempt = (get()._reconnectAttempt || 0) + 1;
      set((draft) => { draft._reconnectAttempt = attempt; });
      const base = Math.min(RECONNECT_MAX_MS, RECONNECT_BASE_MS * 2 ** Math.min(attempt - 1, 5));
      const delay = base + Math.round(base * 0.2 * Math.random());
      reconnectTimer = setTimeout(async () => {
        reconnectTimer = undefined;
        if (get().sessionId !== sessionId) {
          return;
        }
        if (circuitOpen) return;
        // 续订：带着已渲染的游标，避免从 0 重新回放；重连后同步工作台令牌与会话权限状态
        void refreshLocalControlGuardCookie();
        get().connectSse(sessionId, get().thread.cursor);
        await get().refreshActiveRun();
        void get().loadSessionSandboxMode?.();
        void get().loadSessionPermissionMode?.();
      }, delay);
    },

    /** SSE 事件统一入口：先入队，帧末合并提交（见 eventQueue 注释）。 */
    handleEvent(event) {
      enqueueEvent(event);
    },

    flushParkedEvents() {
      replayParkedEvents();
    },

    /** 把这一帧攒下的事件一次性折进状态，再统一触发联动刷新。 */
    flushEvents() {
      cancelFlush();
      if (!eventQueue.length) {
        return;
      }
      const batch = eventQueue;
      eventQueue = [];
      queuedBytes = 0;
      const applied: EventEnvelope[] = [];
      const parked: Array<{ event: EventEnvelope; sessionId: string; sessionEpoch: number }> = [];
      const beforeKind = get().ui.attentionKind;
      const beforeCursor = get().thread.cursor;
      const beforeQuestions = get().pendingQuestions || {};
      try { set((draft) => {
        for (const queued of batch) {
          if (draft.sessionId !== queued.sessionId || draft.sessionEpoch !== queued.sessionEpoch) continue;
          const item = queued.event;
          if (!isEphemeral(item.type) && item.sequence <= draft.thread.cursor) continue;
          // 中间还有没加载的历史：不往旧窗口尾部拼，先停泊。
          if (draft.thread.history.hasNewer) { parked.push(queued); continue; }
          applyEvent(draft, item, { live: true });
          applied.push(item);
        }
        draft.lastEventAt = Date.now();
      }); } catch (error) {
        console.warn('[sse] 事件应用失败，保留确认游标并重新回放', error);
        const sessionId = get().sessionId;
        if (sessionId) recoverEventStream(sessionId, '事件无法应用');
        return;
      }
      if (parked.length) {
        for (const queued of parked) noteParked(queued);
        parkedEvents = [...parkedEvents, ...parked].slice(-MAX_PARKED_EVENTS);
      }
      // 停泊事件不落地，但同批次已应用的事件仍要跑联动刷新，不能因为存在停泊事件就提前返回。
      const after = get();
      if (after.thread.cursor > beforeCursor) streamFailures = 0;
      const hasInteractiveChange = applied.some((item) =>
        item.type === 'approval.required'
        || item.type === 'approval.resolved'
        || (item.type === 'tool.started' && item.payload?.name === 'ask_user')
        || (item.type === 'tool.completed' && Boolean(item.payload?.callId && beforeQuestions[item.payload.callId]))
        || item.type === 'run.completed'
        || item.type === 'run.failed'
        || item.type === 'run.ended'
      );
      if (after.ui.attentionKind !== beforeKind || hasInteractiveChange) {
        applyAttention(after.ui.attentionKind, after.sessionTitle, applied, beforeQuestions);
      }
      for (const item of applied) {
        try { get().settleEvent(item, after); }
        catch (error) { console.warn('[sse] 已应用事件的附属刷新失败', error); }
      }
    },

    /** 单条事件落地后的联动（标题转正、任务契约、上下文、变更报告）。 */
    settleEvent(event, after) {
      const runEnded = isRunEnd(event.type);
      const runChanged = event.type === 'run.started' || runEnded;
      const sessionChanged = runChanged || event.type === 'run.steered';
      const startedToolName = event.type === 'tool.started' ? String(event.payload?.name || '') : '';
      if (startedToolName === 'browser' || startedToolName.startsWith('browser_')) {
        get().ensureMirror();
        const status = get().ui.browserStatus;
        if (!status || !status.available || status.capable === false) {
          void get().loadBrowserStatus();
        }
        maybeAutoOpenBrowserInspector();
      }
      if (event.type === 'tool.completed' && after.thread.rows.some(row => row.type === 'turn'
          && row.toolIndex[event.payload.callId]?.name === 'install_skill')) {
        void get().loadSkills();
      }
      if (event.type === 'tool.completed' && after.thread.rows.some(row => row.type === 'turn'
          && row.toolIndex[event.payload.callId]?.name === 'remember')) {
        void get().refreshMemoryDraftCount();
      }
      if (sessionChanged) {
        get().loadSessions();
      }
      // 结论条跟着运行走：开跑时清掉上一轮结论，跑完立刻拉新结论。
      if (runChanged) {
        set((draft) => { draft.hasRun = true; if (event.type === 'run.started') draft.validation = null; });
        void get().loadValidation();
      }
      // 任务契约面板刷新：状态边界立即拉取，高频 tool.completed / execution.updated 合并节流避免请求风暴
      if (sessionChanged || event.type === 'run.continued') {
        scheduleTaskRefresh(true);
      } else if (event.type === 'tool.completed' || event.type === 'execution.updated') {
        scheduleTaskRefresh(false);
      }
      if (runChanged) {
        get().loadQueue();
      }
      // 一轮结束后拉取本次 run 的变更
      if (runEnded && after.runChangesFetch && get().runChangesFetch === after.runChangesFetch && event.runId === after.runChangesFetch) {
        const runId = after.runChangesFetch;
        const sessionEpoch = after.sessionEpoch;
        set((draft) => { draft.runChangesFetch = null; });
        api.runChanges(runId).then((report) => {
          if (!report || get().sessionEpoch !== sessionEpoch) return;
          const files = sortChangeFiles(report.files || []);
          set((draft) => {
            const row = draft.thread.rows.find((item): item is Draft<ResultRow> => item.type === 'result' && item.key === `result:${runId}`);
            if (row) {
              row.changedFiles = files;
              row.changedSummary = report.summary || null;
            }
            if ((draft.lastRunId || draft.runId) === runId) draft.changedFiles = files.slice();
          });
          // 审阅面板或 IDE 变更栏开着就别让它停在旧状态：这一轮改过的文件要立刻出现在列表里
          const latestUi = get().ui;
          const ideChangesVisible = Boolean(
            latestUi.ideMode && !useIdeStore.getState().leftSidebarCollapsed && useIdeStore.getState().leftSidebarTab === 'changes'
          );
          if ((isInspectorVisible(latestUi) && ['changes', 'preview'].includes(latestUi.inspectorTab)) || ideChangesVisible) {
            get().loadChanges();
          }
        }).catch(() => {});
      }
      // 模型或上下文失败：正常对话视图下线程内错误卡已自带人话提示与唯一恢复按钮，
      // 仅在全屏审阅遮住对话列时再弹顶部/底部行动通知，避免双份报错并压住顶部任务目标条。
      if (event.type === 'run.failed' && isInspectorVisible(get().ui) && get().ui.reviewExpanded) {
        const failCode = String(event.payload?.code || '');
        if (failCode === 'MODEL_ERROR' || failCode === 'MODEL_NETWORK' || failCode === 'CONTEXT_TOO_LARGE') {
          const modelError = failCode === 'MODEL_NETWORK'
            ? { hint: '模型连接暂时中断，进度已保存；若自动重连未恢复，可直接重试继续执行。', action: 'retry' }
            : classifyModelError(failCode === 'CONTEXT_TOO_LARGE' ? 'CONTEXT_TOO_LARGE' : (event.payload?.message || ''));
          if (modelError?.hint) {
            const action = modelError.action === 'compact'
              ? { label: '压缩上下文', onAction: () => { void get().compactContext(); } }
              : modelError.action === 'model-settings'
                ? { label: '模型设置', onAction: () => get().setUi({ settingsOpen: true, settingsSection: 'model' }) }
                : undefined;
            get().showNotice(modelError.hint, action);
          }
        }
      }
      // 上下文状态跟手刷新
      if (runChanged || event.type === 'context.compacted') {
        get().refreshContext();
      }
    },

    /**
     * 确保镜像流接着。
     *
     * <p>首次订阅时浏览器运行时可能还没握手完（端点回 204），EventSource 会立刻报错并关闭；
     * 之后再没人重连，面板就永远收不到帧。打开浏览器页签、发起导航时都补一次。
     */
    ensureMirror() {
      const { sessionId, ui } = get();
      if (!sessionId || !ui.mirror || externalMirrorStreamActive || isDocHidden()) {
        return;
      }
      if (mirrorSource && mirrorSource.readyState !== 2) {
        return;
      }
      connectMirror();
    },

    handleMirrorEvent(kind, rawData) {
      applyMirrorEvent(kind, rawData);
    },

    setMirrorStreamActive(active) {
      externalMirrorStreamActive = active;
      if (active) {
        clearTimeout(mirrorReconnectTimer);
        mirrorReconnectTimer = undefined;
        if (mirrorSource) {
          mirrorSource.close();
          mirrorSource = null;
        }
        return;
      }
      if (!isDocHidden() && get().sessionId && !mirrorSource) {
        connectMirror();
      }
    },

    connectGlobalInteractions() {
      if (typeof EventSource !== 'function') return;
      globalWanted = true;
      ensureVisibilityHook();

      const openGlobalSse = () => {
        if (!globalWanted) return;
        if (globalSource && globalSource.readyState !== 2) return;
        clearTimeout(globalReconnectTimer);
        globalReconnectTimer = undefined;
        const source = new EventSource('/api/interactions/events');
        globalSource = source;
        const active = () => globalSource === source;
        source.addEventListener('interactions.snapshot', (message: MessageEvent<string>) => {
          if (!active()) return;
          try {
            const snapshot = JSON.parse(message.data) as PendingInteractionsSnapshot;
            if (snapshot && typeof snapshot === 'object') {
              lastGlobalSnapshot = snapshot;
              get().syncPendingInteractions(snapshot);
              globalChannel?.postMessage({ type: 'snapshot', payload: snapshot });
            }
          } catch { /* 忽略格式异常的全局交互快照 */ }
        });
        source.addEventListener('run.attention', (message: MessageEvent<string>) => {
          if (!active()) return;
          try {
            const payload = JSON.parse(message.data) as RunAttentionPayload;
            if (payload && typeof payload === 'object') {
              onRunAttention?.(payload);
              globalChannel?.postMessage({ type: 'attention', payload });
            }
          } catch { /* 忽略格式异常的运行提醒事件 */ }
        });
        source.onopen = () => {
          if (active()) globalAttempt = 0;
        };
        source.onerror = () => {
          if (!active()) return;
          source.close();
          if (globalSource === source) globalSource = null;
          if (!globalWanted || globalReconnectTimer != null) return;
          const attempt = ++globalAttempt;
          const base = Math.min(RECONNECT_MAX_MS, RECONNECT_BASE_MS * 2 ** Math.min(attempt - 1, 5));
          const delay = base + Math.round(base * 0.2 * Math.random());
          globalReconnectTimer = setTimeout(() => {
            globalReconnectTimer = undefined;
            if (globalWanted && (!globalChannel || globalLeaderActive)) openGlobalSse();
          }, delay);
          unrefTimer(globalReconnectTimer);
        };
      };

      // 多标签页共用同一条全局交互 SSE（Web Locks 选主 + BroadcastChannel 广播），避免打满 HTTP/1.1 单源 6 连接上限。
      const supportsLeaderShare = typeof BroadcastChannel === 'function'
        && typeof navigator !== 'undefined'
        && typeof navigator.locks?.request === 'function';
      if (!supportsLeaderShare) {
        openGlobalSse();
        return;
      }
      if (!globalChannel) {
        const channel = new BroadcastChannel('pilot-interactions-sse');
        globalChannel = channel;
        channel.onmessage = (event: MessageEvent<{ type?: string; payload?: unknown }>) => {
          const msg = event.data;
          if (!msg || typeof msg !== 'object') return;
          if (msg.type === 'snapshot' && msg.payload && typeof msg.payload === 'object') {
            lastGlobalSnapshot = msg.payload as PendingInteractionsSnapshot;
            get().syncPendingInteractions(lastGlobalSnapshot);
          } else if (msg.type === 'attention' && msg.payload && typeof msg.payload === 'object') {
            onRunAttention?.(msg.payload as RunAttentionPayload);
          } else if (msg.type === 'request-snapshot' && globalLeaderActive && lastGlobalSnapshot) {
            channel.postMessage({ type: 'snapshot', payload: lastGlobalSnapshot });
          }
        };
        channel.postMessage({ type: 'request-snapshot' });
      }
      if (!globalLeaderAbort) {
        const controller = new AbortController();
        globalLeaderAbort = controller;
        void navigator.locks.request('pilot-interactions-sse-leader', { signal: controller.signal }, () => (
          new Promise<void>((resolve) => {
            if (!globalWanted || controller.signal.aborted) {
              resolve();
              return;
            }
            globalLeaderActive = true;
            globalLeaderRelease = () => {
              globalLeaderActive = false;
              resolve();
            };
            openGlobalSse();
          })
        )).catch(() => {
          // 中止选主或当前上下文不支持锁时静默退出
        });
      }
    },

  };
  return {
    actions, close: closeStreams, closeAll: closeAllStreams, connectMirror, connectCommandTasks, refreshCommandPolling,
    rebuildHistory: rebuildStreamHistory,
    isCircuitOpen: () => circuitOpen,
    resetCircuit() { circuitOpen = false; streamFailures = 0; }
  };
}
