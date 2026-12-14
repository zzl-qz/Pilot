import { createRunStateActions } from './store/run-state.js';
import { createRunControlActions } from './store/run-controls.js';
import { createSessionStreams } from './store/streams.js';
import { createStoreRuntime } from './store/runtime.js';
import { createSessionActions, emptyMirror, resetFilePreview } from './store/sessions.js';
import { createHistoryController } from './store/history.js';
import { createModelSettingsActions } from './store/model-settings.js';
import { createPanelActions } from './store/panels.js';
import { createSideChatActions } from './store/side-chats.js';
import { createInputActions } from './store/input.js';
import {
  applyWorkbenchSnapshot,
  isLegacySnapshotFallbackError,
  isValidWorkbenchSnapshot
} from './store/workbench-snapshot.js';
import { dismissDesktopAlert, requireData, setDesktopWindowAttention } from './store/shared.js';
import type { Draft } from 'immer';
import type { StoreState, UiState, AlertPreferences } from './types/store.js';
import type * as S from './types/server.js';
import type { EventEnvelope } from './types/events.js';
import type { PendingQuestion } from './types/thread.js';
import type { BrowserHandoff, GlobalPendingApproval, GlobalPendingQuestion, PendingInteractionsSnapshot, RunAttentionPayload } from './types/api.js';
import { errorInfo } from './lib/errors.js';
import { applyDocumentTheme, resolveTheme } from './lib/theme.js';
import {
  MAX_BACKGROUND_UPLOAD_BYTES,
  applyDocumentBackground,
  normalizeBackgroundConfig,
  readCachedBackground,
  writeCachedBackground
} from './lib/background.js';
import { extractRecommendedAccentFromBlob } from './lib/background-accent.js';
import { create } from 'zustand';
import { immer } from 'zustand/middleware/immer';
import { api, setApiAuthHandlers } from './api.js';
import { initialThread } from './thread-reducer.js';
import { classifyApprovalRisk, faviconHref, isWindowBackgrounded, tabTitleWithCount } from './lib/attention.js';
import { readNextStepSuggestionMode, writeNextStepSuggestionMode, type NextStepSuggestionMode } from './lib/next-step-suggestion.js';
import { readPetEnabled, writePetEnabled } from './lib/pet-companion.js';
import { readAlertPreferences, writeAlertPreferences } from './lib/sound.js';
import { buildApprovalFloatingAlert, buildQuestionFloatingAlert, buildRunFloatingAlert, dispatchAttentionAlert } from './lib/alert-dispatcher.js';
import { parseAsk } from './lib/tool-meta.js';
import { mergeCommands, toSkillCommands } from './lib/skills.js';
import { QUICK_COMMANDS } from './lib/commands.js';
import { readSideChats } from './lib/side-chat.js';
import { createWorkbenchRefresher, saveWorkbenchView, takeWorkbenchView } from './lib/workbench-sync.js';
import { safeLocalStorage, safeSessionStorage } from './lib/safe-storage.js';

const localStore = safeLocalStorage();
const sessionStore = safeSessionStorage();

/**
 * 全局状态：zustand + immer。
 *
 * <p>字段与旧版 state 对象一一对应；动作函数替代旧版的直接 DOM 操纵。
 * 会话、历史、事件流等各自拥有异步请求和清理逻辑，这里负责组合。
 */

/** 集中管理非状态运行时句柄（SSE、提示定时器、请求序号、待处理提醒初始化态），支持一次性复位。 */
const storeRuntime = createStoreRuntime();
/** 桌面通知开关（与旧版同名键）。 */
const NOTIFY_KEY = 'pilot.notify';

export const initialUi = (): UiState => ({
  notice: null,
  noticeTimer: null,
  refreshing: false,
  syncError: '',
  unauthorized: '',
  lastSyncedAt: 0,
  filesRevision: 0,
  themeMode: localStore.getItem('pilot.theme') || 'light',
  accent: localStore.getItem('pilot.accent') || 'sky',
  background: readCachedBackground(localStore),
  sidebarOpen: typeof window !== 'undefined' && typeof window.matchMedia === 'function' ? !window.matchMedia('(max-width: 960px)').matches : true,
  inspectorOpen: false,
  inspectorTab: 'changes',
  executionMode: 'act',
  showTurnStats: localStore.getItem('pilot.showTurnStats') === '1',
  showChecksSummary: localStore.getItem('pilot.showChecksSummary') === '1',
  showPet: readPetEnabled(localStore),
  showHypotheses: localStore.getItem('pilot.showHypotheses') === '1',
  threadDensity: (() => {
    const saved = localStore.getItem('pilot.threadDensity');
    return saved === 'thinking' || saved === 'verbose' ? saved : 'normal';
  })(),
  nextStepSuggestionMode: readNextStepSuggestionMode(localStore),
  rewindMenuOpen: false,
  workbenchFileId: null,
  ideMode: false,
  agentManagerOpen: false,
  splitCompareSessionId: null,
  scratchModalOpen: false,
  workbenchLayout: localStore.getItem('pilot.workbench.layout') === 'knowledge' ? 'knowledge' : 'coding',
  shortcutsOpen: false,
  reviewExpanded: false,
  filters: 'all',
  settingsSection: 'appearance',
  settingsOpen: false,
  paletteOpen: false,
  picker: null,
  projectEditor: null,
  skillsInstall: null,
  checkpointDialog: null,
  /** 通用二次确认：{ title, message, confirmText, danger, onConfirm }。 */
  confirm: null,
  sandboxModal: null,
  agentsDockOpen: false,
  queueCollapsed: false,
  queueEdit: null,
  draftFiles: [],
  connection: { status: 'ok', text: '已连接' },
  /** 自增信号：Thread 监听到变化就把视口拉到底（发送消息 / 切换会话）。 */
  bottomSignal: 0,
  attentionKind: 'idle',
  browserDot: false,
  mirror: emptyMirror(),
  changeView: null,
  reviewRunId: null,
  previewPath: '',
  /** 浏览器状态：{ enabled, capable, available, reason, paused }；没有它就是还没查过。 */
  browserStatus: null,
  usageDays: 7
});

export const useStore = create<StoreState>()(immer((set, get) => {
  const history = createHistoryController({ set, get }, id => streams.rebuildHistory(id));
  const streams = createSessionStreams(
    { set, get },
    history.reset,
    (kind, title, applied, beforeQuestions) => applyAttention(kind, title, applied, beforeQuestions),
    (payload) => handleRunAttention(payload)
  );
  storeRuntime.bindStreams(streams);
  async function runBrowserAction<T extends { ok: boolean; error?: string }>(
    request: (sessionId: string) => Promise<T | null>,
    fallbackError: string,
    onSuccess: (draft: Draft<StoreState>, result: T) => void
  ) {
    const { sessionId } = get();
    if (!sessionId) return false;
    try {
      const result = await request(sessionId);
      if (!result || !result.ok) {
        get().showNotice(result?.error || fallbackError);
        return false;
      }
      set((draft) => { onSuccess(draft, result); });
      return true;
    } catch (error) {
      get().showNotice(errorInfo(error).message || fallbackError);
      return false;
    }
  }

  function resolveBrowserHandoff(
    request: (sessionId: string) => Promise<{ ok: boolean; handoffs?: BrowserHandoff[]; error?: string } | null>,
    fallbackError: string
  ) {
    return runBrowserAction(request, fallbackError, (draft, result) => {
      if (Array.isArray(result.handoffs)) draft.ui.mirror.handoffs = result.handoffs;
      if (!draft.ui.mirror.handoffs.length) draft.ui.mirror.paused = false;
    });
  }

  function beginSessionLoad(key: string) {
    const { sessionId, sessionEpoch } = get();
    const seq = storeRuntime.nextLoadSequence(key);
    return {
      sessionId,
      sessionEpoch,
      isCurrent: () => storeRuntime.isLoadSequenceCurrent(key, seq) && get().sessionId === sessionId && get().sessionEpoch === sessionEpoch
    };
  }

  const refreshWorkbench = createWorkbenchRefresher({
    get,
    set,
    api,
    isCircuitOpen: () => storeRuntime.isStreamCircuitOpen(),
    resetCircuit: () => storeRuntime.resetStreamCircuit()
  });

  return {
  /* ---------- 会话 / 项目 ---------- */
  sessionId: null,
  sessionEpoch: 0,
  historyRevision: null,
  ready: false,
  sessionLoading: false,
  refreshWorkbench,
  async reloadWorkbench() {
    const state = get();
    const prepared = state.composerApi?.prepareReload?.() || { ok: true };
    const reason = !prepared.ok ? prepared.reason : state.taskDirty || state.taskBusy
      ? '请先保存正在编辑的任务内容，再重新载入界面。'
      : state.ui.settingsOpen || state.ui.projectEditor ? '请先保存或关闭设置、项目编辑窗口，再重新载入界面。' : '';
    if (reason) {
      if (document.querySelector('.modal')) state.askConfirm({ title: '暂时不能重新载入', message: reason + '刷新数据仍可保留当前内容。', confirmText: '返回编辑' });
      else state.showNotice(reason + '可先使用“刷新工作台数据”。');
      return false;
    }
    let saved = false;
    try { saved = saveWorkbenchView(sessionStore, state); } catch (error) { console.warn('无法访问会话存储，不能保存工作区状态', error); }
    if (!saved) {
      state.showNotice('无法保存当前工作区状态，已保留页面。请先使用“刷新工作台数据”。');
      return false;
    }
    try {
      if (window.pilotDesktop?.reloadWorkbench) {
        const result = await window.pilotDesktop.reloadWorkbench();
        if (!result?.ok) throw new Error(result?.error || '重新载入失败，请重试');
      } else window.location.reload();
    } catch (error) { state.showNotice('重新载入失败：' + errorInfo(error).message); return false; }
    return true;
  },
  /** 草稿态的新对话：{ projectId, workspace }，还没有对应会话记录。 */
  draftSession: null,
  sessionTitle: '',
  /** 本会话发过的输入（↑/↓ 翻），index = -1 表示停在草稿上。 */
  inputHistory: [],
  inputHistoryIndex: -1,
  inputHistoryDraft: '',
  workspace: '',
  sessions: [],
  projects: [],
  currentProjectId: null,
  /** 侧边对话标签页：{ items: [{ id, title, workspace, projectId }], activeId }。 */
  sideChats: readSideChats(),
  /** 选中文本要贴进侧边对话时暂存一句，面板取走后清空。 */
  sideQuote: null,
  runId: null,
  lastRunId: null,
  running: false,
  cancelling: false,
  pausing: false,
  steering: false,
  queueBusy: false,
  queueRevision: null,
  runStartedAt: 0,
  lastEventAt: 0,
  modelRetryUntil: 0,
  modelRetry: null,
  runUsage: null,
  requestReports: [],
  latestContextReport: null,
  liveOutputTokens: 0,
  lastOutcome: '',
  queueHeld: false,
  queueWaitingReason: '',
  queueHolding: false,
  queueTakingBack: false,
  turnRuns: [],
  changedFiles: [],
  contextStatus: null,
  compactingContext: false,
  pendingInputs: [],
  queue: [],
  queueEntries: [],
  pendingApprovals: {},
  pendingQuestions: {},
  pipelineLive: null,
  modelPhase: null,
  hypotheses: {},
  agents: {},
  task: null,
  taskDirty: false,
  taskBusy: false,
  taskDraftRevision: 0,
  planItems: [],
  skills: [],
  /** 技能安装位置与无效项（设置页用来告诉用户「装到哪」以及哪些没通过校验）。 */
  skillsMeta: { projectRoot: '', userRoot: '', invalid: [] },
  agentProfiles: [],
  agentProfilesMeta: { projectRoot: '', userRoot: '', invalid: [] },
  pendingMemoryDrafts: 0,
  /** 内置 / 快捷指令：先用 QUICK_COMMANDS 兜底，loadSkills 成功后合并技能指令。 */
  quickCommands: mergeCommands(QUICK_COMMANDS, []),
  modelOptions: [],
  remoteModels: [],
  settingsData: null,
  modelSave: { busy: false, message: '', error: false },
  /** 桌面通知开关（默认关，用户主动开才打扰）。 */
  notifyEnabled: readNotifyEnabled(),
  alertPrefs: readAlertPreferences(),
  desktopFocused: null,
  globalPendingApprovals: [],
  globalPendingQuestions: [],
  permissionMode: 'default',
  completionChecks: false,
  planApprovalBeforeEdit: false,
  sandboxEnabled: false,
  sandboxMode: 'WORKSPACE_WRITE',
  sessionSandboxMode: 'WORKSPACE_WRITE',
  sessionSandboxSource: 'GLOBAL',
  sessionPermissionMode: 'AUTO_EDIT',
  sessionPermissionSource: 'GLOBAL',
  sessionSettingsLoading: false,
  sessionSettingsSessionId: null,
  sandboxStatus: '',
  usageData: null,
  fileIndex: { items: [], sessionId: null, loading: false },
  commandTasks: [],
  commandTasksError: '',
  commandDetail: null,
  /** 命令日志是 {text, offset, nextOffset, ...} 的增量片段，不是数组。 */
  commandLog: null,
  commandLogError: '',
  commandLogTaskId: null,
  /** 能力清单（工具 / MCP / 模型 / 权限档位），「能力」页签直接读它。 */
  capabilities: null,
  capabilitiesState: '',
  /** 验证结论：输入框上方的结论条读它；null 表示还没加载。 */
  validation: null,
  hasRun: false,
  changeReport: null,
  changesState: '',
  rolledBackRuns: {},
  runChanges: null,
  timeline: [],
  streamCard: null,
  thread: initialThread(),
  ui: initialUi(),

  /* ---------- 通用 UI ---------- */
  showNotice(text, action) {
    const cb = typeof action?.onAction === 'function' ? action.onAction : null;
    set((draft) => {
      draft.ui.notice = {
        text,
        at: Date.now(),
        ...(action?.label ? { actionLabel: action.label } : {})
      };
    });
    const duration = action?.durationMs ?? (action?.label ? 8000 : 3200);
    storeRuntime.scheduleNotice(cb, duration, () => get().hideNotice());
  },
  hideNotice() {
    storeRuntime.clearNotice();
    set((draft) => { draft.ui.notice = null; });
  },
  runNoticeAction() {
    const cb = storeRuntime.takeNoticeCallback();
    set((draft) => { draft.ui.notice = null; });
    if (cb) {
      try { void cb(); } catch { /* 回调异常不阻塞界面 */ }
    }
  },
  setUnauthorized(message) {
    const normalized = (message || '').trim() || '当前访问未授权或令牌已失效（HTTP 401）';
    set((draft) => {
      draft.ui.unauthorized = normalized;
    });
  },
  clearUnauthorized() {
    if (!get().ui.unauthorized) return;
    set((draft) => {
      draft.ui.unauthorized = '';
    });
  },
  setTheme(mode) {
    localStore.setItem('pilot.theme', mode);
    set((draft) => { draft.ui.themeMode = mode; });
    applyTheme(mode, get().ui.accent);
    void globalThis.window?.pilotDesktop?.syncTheme?.(mode)?.catch?.(() => {});
  },
  setAccent(accent) {
    localStore.setItem('pilot.accent', accent);
    set((draft) => { draft.ui.accent = accent; });
    applyTheme(get().ui.themeMode, accent);
  },
  async loadBackground() {
    if (typeof api.appearanceSettings !== 'function') return null;
    const seq = storeRuntime.nextLoadSequence('background');
    try {
      const data = await api.appearanceSettings();
      if (!storeRuntime.isLoadSequenceCurrent('background', seq)) return null;
      const resolved = normalizeBackgroundConfig(data);
      set((draft) => { draft.ui.background = resolved; });
      writeCachedBackground(localStore, resolved);
      applyDocumentBackground(resolved);
      return resolved;
    } catch (loadError) {
      console.debug('[appearance] 读取背景配置失败，保持当前配置', loadError);
      return null;
    }
  },
  async updateBackground(patch, options) {
    const previous = get().ui.background;
    const optimistic = normalizeBackgroundConfig({ ...previous, ...patch });
    set((draft) => { draft.ui.background = optimistic; });
    applyDocumentBackground(optimistic);
    if (options?.persist === false || typeof api.saveAppearanceSettings !== 'function') {
      if (options?.persist === false) writeCachedBackground(localStore, optimistic);
      return true;
    }
    const seq = storeRuntime.nextLoadSequence('background');
    try {
      const saved = await api.saveAppearanceSettings(patch);
      if (!storeRuntime.isLoadSequenceCurrent('background', seq)) return true;
      const resolved = saved && typeof saved === 'object' ? normalizeBackgroundConfig(saved) : optimistic;
      set((draft) => { draft.ui.background = resolved; });
      writeCachedBackground(localStore, resolved);
      applyDocumentBackground(resolved);
      return true;
    } catch (saveError) {
      if (storeRuntime.isLoadSequenceCurrent('background', seq)) {
        set((draft) => { draft.ui.background = previous; });
        applyDocumentBackground(previous);
      }
      get().showNotice(`保存背景设置失败：${errorInfo(saveError).message || '请稍后重试'}`);
      return false;
    }
  },
  async uploadBackground(file) {
    if (!file || file.size <= 0) return { ok: false, error: '请选择有效的图片文件' };
    if (file.size > MAX_BACKGROUND_UPLOAD_BYTES) {
      return { ok: false, error: '图片大小超过 10 MB 上限，请换一张较小的图片' };
    }
    const allowedMimes = new Set(['image/png', 'image/jpeg', 'image/webp', 'image/gif']);
    const normalizedType = (file.type || '').toLowerCase();
    const validType = normalizedType ? allowedMimes.has(normalizedType) : /\.(png|jpe?g|webp|gif)$/i.test(file.name || '');
    if (!validType) return { ok: false, error: '仅支持 PNG、JPEG、WebP 或 GIF 格式的图片' };
    const seq = storeRuntime.nextLoadSequence('background');
    try {
      const recommendedAccent = await extractRecommendedAccentFromBlob(file);
      const saved = await api.uploadAppearanceBackground(file, recommendedAccent || undefined);
      const resolved = normalizeBackgroundConfig(saved);
      if (storeRuntime.isLoadSequenceCurrent('background', seq)) {
        set((draft) => { draft.ui.background = resolved; });
        writeCachedBackground(localStore, resolved);
        applyDocumentBackground(resolved);
      }
      return { ok: true, config: resolved };
    } catch (uploadError) {
      const message = errorInfo(uploadError).message || '上传背景图片失败';
      get().showNotice(`上传背景失败：${message}`);
      return { ok: false, error: message };
    }
  },
  async resetBackground() {
    const previous = get().ui.background;
    const seq = storeRuntime.nextLoadSequence('background');
    try {
      const saved = typeof api.deleteAppearanceBackground === 'function'
        ? await api.deleteAppearanceBackground()
        : null;
      const resolved = normalizeBackgroundConfig(saved);
      if (storeRuntime.isLoadSequenceCurrent('background', seq)) {
        set((draft) => { draft.ui.background = resolved; });
        writeCachedBackground(localStore, resolved);
        applyDocumentBackground(resolved);
      }
      return true;
    } catch (resetError) {
      if (storeRuntime.isLoadSequenceCurrent('background', seq)) {
        set((draft) => { draft.ui.background = previous; });
        applyDocumentBackground(previous);
      }
      get().showNotice(`恢复默认背景失败：${errorInfo(resetError).message || '请稍后重试'}`);
      return false;
    }
  },
  setShowTurnStats(show) {
    localStore.setItem('pilot.showTurnStats', show ? '1' : '0');
    set((draft) => { draft.ui.showTurnStats = show; });
  },
  setShowChecksSummary(show) {
    localStore.setItem('pilot.showChecksSummary', show ? '1' : '0');
    set((draft) => { draft.ui.showChecksSummary = show; });
  },
  setShowPet(show) {
    writePetEnabled(show, localStore);
    set((draft) => { draft.ui.showPet = show; });
  },
  setShowHypotheses(show) {
    localStore.setItem('pilot.showHypotheses', show ? '1' : '0');
    set((draft) => { draft.ui.showHypotheses = show; });
  },
  setThreadDensity(density) {
    const next = density === 'thinking' || density === 'verbose' ? density : 'normal';
    localStore.setItem('pilot.threadDensity', next);
    set((draft) => { draft.ui.threadDensity = next; });
  },
  cycleThreadDensity() {
    const current = get().ui.threadDensity || 'normal';
    const next = current === 'normal' ? 'thinking' : current === 'thinking' ? 'verbose' : 'normal';
    get().setThreadDensity(next);
    return next;
  },
  setNextStepSuggestionMode(mode: NextStepSuggestionMode) {
    const normalized = mode === 'on' || mode === 'off' ? mode : 'auto';
    writeNextStepSuggestionMode(normalized, localStore);
    set((draft) => { draft.ui.nextStepSuggestionMode = normalized; });
  },
  /** 桌面通知开关：打开时顺手申请一次浏览器权限（旧版 toggleNotifications 同语义）。 */
  async toggleNotify() {
    const next = !get().notifyEnabled;
    try {
      if (next) {
        if (typeof Notification === 'undefined') throw new Error('此环境不支持系统通知，请使用收件箱或配置 Webhook。');
        const permission = Notification.permission === 'granted' ? 'granted' : await Notification.requestPermission();
        if (permission !== 'granted') throw new Error('通知权限未获授权，请在浏览器或系统设置中允许。');
      }
      const current = requireData(await api.deliverySettings());
      await api.saveDeliverySettings({ ...current, desktop: next });
      set(draft => { draft.notifyEnabled = next; });
      try { localStore.setItem(NOTIFY_KEY, next ? '1' : '0'); } catch (error) { console.warn('无法保存通知偏好', error); }
      get().showNotice(next ? '已开启可靠桌面通知，可在收件箱查看投递状态。' : '已关闭桌面通知');
    } catch (e) { get().showNotice(errorInfo(e).message || '操作失败'); }
  },
  updateAlertPrefs(patch: Partial<AlertPreferences>) {
    set((draft) => {
      draft.alertPrefs = { ...draft.alertPrefs, ...patch };
    });
    const next = get().alertPrefs;
    writeAlertPreferences(next);
    if (!next.taskbarAttention) {
      setDesktopWindowAttention({ urgentCount: 0, kind: 'idle', bounce: false });
    } else {
      const urgentCount = computeUrgentCount(get());
      setDesktopWindowAttention({
        urgentCount,
        kind: urgentCount > 0 ? 'attention' : get().ui.attentionKind,
        bounce: false
      });
    }
  },
  setDesktopFocused(focused: boolean) {
    set((draft) => {
      draft.desktopFocused = focused;
    });
    if (focused) {
      const state = get();
      const urgentCount = computeUrgentCount(state);
      if (state.alertPrefs.taskbarAttention) {
        setDesktopWindowAttention({
          urgentCount,
          kind: urgentCount > 0 ? 'attention' : 'idle',
          bounce: false
        });
      }
    }
  },
  syncPendingInteractions(snapshot?: PendingInteractionsSnapshot | null) {
    const approvals = Array.isArray(snapshot?.approvals) ? snapshot.approvals : [];
    const questions = Array.isArray(snapshot?.questions) ? snapshot.questions : [];
    const prevState = get();
    const prevApprovalIds = new Set((prevState.globalPendingApprovals || []).map((item) => item.callId));
    const prevQuestionIds = new Set((prevState.globalPendingQuestions || []).map((item) => item.callId));
    const nextApprovalIds = new Set(approvals.map((item) => item.callId));
    const nextQuestionIds = new Set(questions.map((item) => item.callId));

    for (const id of prevApprovalIds) {
      if (!nextApprovalIds.has(id)) dismissDesktopAlert(`approval:${id}`);
    }
    for (const id of prevQuestionIds) {
      if (!nextQuestionIds.has(id)) dismissDesktopAlert(`question:${id}`);
    }

    set((draft) => {
      draft.globalPendingApprovals = approvals;
      draft.globalPendingQuestions = questions;
      if (draft.sessionId && draft.pendingQuestions) {
        for (const q of questions) {
          if (q.sessionId === draft.sessionId && draft.pendingQuestions[q.callId]) {
            const target = draft.pendingQuestions[q.callId];
            if (typeof q.recommendedIndex === 'number') target.recommendedIndex = q.recommendedIndex;
            if (Array.isArray(q.rationales) && q.rationales.length > 0) target.rationales = q.rationales;
            if (typeof q.multiSelect === 'boolean') target.multiSelect = q.multiSelect;
            if (q.stepHint) target.stepHint = q.stepHint;
          }
        }
      }
    });

    const after = get();
    const urgentCount = syncTabSignal(after, after.ui.attentionKind, after.sessionTitle);
    const { prevCount, wasInitialized } = storeRuntime.updateInteractionTracking(urgentCount);

    if (wasInitialized) {
      const { theme, dispatchAlert } = createAlertSender(after, urgentCount);
      for (const item of approvals) {
        if (!prevApprovalIds.has(item.callId)) {
          const risk = classifyApprovalRisk(item.toolName, item.argsSummary, item.structuredArgs);
          dispatchAlert({
            eventKey: `approval:${item.callId}`,
            kind: 'approval',
            sessionId: item.sessionId,
            title: `${item.sessionTitle || '对话'} · 等待批准`,
            body: risk.summary || item.argsSummary || item.toolName,
            floatingAlert: buildApprovalFloatingAlert(item, theme)
          });
        }
      }
      for (const item of questions) {
        if (!prevQuestionIds.has(item.callId)) {
          dispatchAlert({
            eventKey: `question:${item.callId}`,
            kind: 'question',
            sessionId: item.sessionId,
            title: `${item.sessionTitle || '对话'} · 需要选择`,
            body: item.question,
            floatingAlert: buildQuestionFloatingAlert(item, theme)
          });
        }
      }
    }

    if (urgentCount !== prevCount && after.alertPrefs.taskbarAttention) {
      setDesktopWindowAttention({
        urgentCount,
        kind: urgentCount > 0 ? 'attention' : 'idle',
        bounce: false
      });
    }
  },
  setUi(patch) {
    const prevConfirm = get().ui.confirm;
    set((draft) => { Object.assign(draft.ui, typeof patch === 'function' ? patch(draft.ui) : patch); });
    if (prevConfirm && !get().ui.confirm) {
      try { prevConfirm.onCancel?.(); } catch (error) { console.warn('关闭确认框时取消回调执行失败', error); }
    }
  },
  setFilters(value) {
    set((draft) => { draft.ui.filters = value; });
  },

  /* ---------- 启动 ---------- */
  async init() {
    let restore = null;
    try { restore = takeWorkbenchView(sessionStore); } catch (error) { console.warn('无法读取工作区恢复状态', error); }
    applyTheme(get().ui.themeMode, get().ui.accent);
    applyDocumentBackground(get().ui.background);
    void get().loadBackground();
    void globalThis.window?.pilotDesktop?.syncTheme?.(get().ui.themeMode)?.catch?.((themeError) => {
      console.debug('[theme-sync]', themeError);
    });
    get().loadSkills();
    void get().refreshMemoryDraftCount();
    let sessions: StoreState['sessions'] = [];
    let hasHydratedSnapshot = false;
    let shouldFallbackLegacy = typeof api.workbenchBootstrap !== 'function';
    if (!shouldFallbackLegacy) {
      const projectsSeq = storeRuntime.nextLoadSequence('projects');
      const sessionsSeq = storeRuntime.nextLoadSequence('sessions');
      const settingsSeq = storeRuntime.nextLoadSequence('settings');
      try {
        const snapshot = await api.workbenchBootstrap();
        if (isValidWorkbenchSnapshot(snapshot)) {
          set((draft) => {
            applyWorkbenchSnapshot(draft, snapshot, {
              canApplyProjects: storeRuntime.isLoadSequenceCurrent('projects', projectsSeq),
              canApplySessions: storeRuntime.isLoadSequenceCurrent('sessions', sessionsSeq),
              canApplySettings: storeRuntime.isLoadSequenceCurrent('settings', settingsSeq)
            });
          });
          sessions = get().sessions;
          hasHydratedSnapshot = true;
          if (snapshot.health.frontendStale) { get().showNotice('界面资源不是最新构建，请刷新页面或重启应用。'); }
        } else {
          console.warn('[workbench-snapshot] 快照载荷结构不完整，回退到分接口初始化', snapshot);
          shouldFallbackLegacy = true;
        }
      } catch (snapshotError) {
        if (isLegacySnapshotFallbackError(snapshotError)) {
          console.warn('[workbench-snapshot] 旧版服务端未提供聚合接口，回退分接口初始化', snapshotError);
          shouldFallbackLegacy = true;
        } else {
          console.warn('[workbench-snapshot] 首屏快照请求失败', snapshotError);
          const message = errorInfo(snapshotError).message || '无法连接后端';
          set((draft) => {
            draft.ui.syncError = message;
            draft.ui.connection = { status: 'error', text: '无法连接后端' };
          });
        }
      }
    }
    if (!hasHydratedSnapshot && shouldFallbackLegacy) {
      try {
        const response = await api.health();
        if (response && typeof (response as Response).ok === 'boolean' && !(response as Response).ok) {
          throw new Error(`HTTP ${(response as Response).status}`);
        }
        let health: { frontendStale?: boolean } | null = null;
        if (response && typeof (response as Response).json === 'function') {
          try { health = await (response as Response).json() as { frontendStale?: boolean }; } catch (parseError) {
            console.debug('[health-json]', parseError);
          }
        } else {
          health = response as { frontendStale?: boolean } | null;
        }
        set((draft) => { draft.ui.connection = { status: 'ok', text: '已连接' }; });
        if (health?.frontendStale) { get().showNotice('界面资源不是最新构建，请刷新页面或重启应用。'); }
      } catch (healthError) {
        console.warn('[health]', healthError);
        set((draft) => { draft.ui.connection = { status: 'error', text: '无法连接后端' }; });
      }
      await Promise.all([get().loadProjects(), get().loadSettings()]);
      sessions = await get().loadSessions();
    }
    if (get().ui.syncError) {
      get().showNotice(`无法读取工作区数据：${get().ui.syncError}。`, {
        label: '重试',
        onAction: () => { void get().refreshWorkbench({ full: true, reconnect: true }); }
      });
    }
    get().connectGlobalInteractions();
    const shortcut = get().alertPrefs.globalShortcut;
    if (shortcut && globalThis.window?.pilotDesktop?.setGlobalShortcut) {
      void globalThis.window.pilotDesktop.setGlobalShortcut(shortcut).then((res) => {
        if (res && !res.ok && res.error) get().showNotice(res.error);
      }).catch((shortcutError) => {
        console.debug('[global-shortcut]', shortcutError);
      });
    }
    try {
      api.pendingInteractions?.().then((snap) => {
        if (snap) get().syncPendingInteractions(snap);
      }).catch((interactionError) => {
        console.debug('[pending-interactions]', interactionError);
      });
    } catch (interactionInitError) {
      console.debug('[pending-interactions-init]', interactionInitError);
    }
    const urlParams = typeof window !== 'undefined' && window.location?.search
      ? new URLSearchParams(window.location.search)
      : null;
    const requestedSession = urlParams?.get('session')?.trim() || '';
    const requestedWorkspace = urlParams?.get('workspace')?.trim() || '';
    if (requestedSession || requestedWorkspace) {
      try {
        const cleaned = new URL(window.location.href);
        cleaned.searchParams.delete('session');
        cleaned.searchParams.delete('workspace');
        window.history?.replaceState?.(null, '', cleaned.pathname + cleaned.search + cleaned.hash);
      } catch (error) {
        console.debug('忽略清理启动查询参数失败（如测试环境不支持 replaceState）', error);
      }
      if (requestedSession) {
        await get().activate(requestedSession);
        set(state => { state.ready = true; });
        return;
      }
      const matchedProject = (get().projects || []).find((item) =>
        item.folders?.some((folder) => folder === requestedWorkspace)
      );
      get().startNewSession({
        workspace: requestedWorkspace,
        ...(matchedProject ? { projectId: matchedProject.id } : {})
      });
      set(state => { state.ready = true; });
      return;
    }
    if (restore?.sessionId) {
      await get().activate(restore.sessionId);
      set(state => { state.ready = true; });
      return;
    }
    if (restore?.draftSession) {
      get().startNewSession({ projectId: restore.draftSession.projectId, workspace: restore.workspace });
      set(state => { state.ready = true; });
      return;
    }
    // 空白对话是旧版「先建后聊」留下的空壳，启动时不该停在它上面
    const first = (sessions || []).find((session) => !session.isBlank && !session.archived)
      || (sessions || []).find((session) => !session.isBlank)
      || null;
    if (first) {
      await get().activate(first.id);
    } else {
      // 还没有任何对话但已经有项目：直接落在第一个项目的目录上，省得用户再手动选工作区
      const projects = get().projects || [];
      const project = projects.find((item) => item.folders?.length);
      get().startNewSession(project ? { projectId: project.id, workspace: project.folders?.[0] } : undefined);
    }
    set(state => { state.ready = true; });
  },

  refreshCommandPolling() { streams.refreshCommandPolling(); },

  ...createSessionActions({ set, get }, {
    closeStreams: streams.close,
    connectMirror: streams.connectMirror,
    connectCommandTasks: streams.connectCommandTasks,
    nextLoadSequence: storeRuntime.nextLoadSequence,
    isLoadSequenceCurrent: storeRuntime.isLoadSequenceCurrent
  }),

  ...history.actions,

  ...streams.actions,

  ...createInputActions({ set, get }),
  ...createRunControlActions({ set, get }),

  ...createRunStateActions({ set, get }),

  async compactContext(focus?: string) {
    const { sessionId, sessionEpoch } = get();
    const current = () => get().sessionId === sessionId && get().sessionEpoch === sessionEpoch;
    if (!sessionId || get().compactingContext) return false;
    set((draft) => { draft.compactingContext = true; });
    try {
      await api.compactContext(sessionId, focus);
      if (current()) {
        await get().refreshContext();
        return true;
      }
      return false;
    } catch (error) {
      if (current()) get().showNotice('压缩失败：' + errorInfo(error).message);
      return false;
    } finally {
      if (current()) set((draft) => { draft.compactingContext = false; });
    }
  },

  /* ---------- 检查点 ---------- */
  async openCheckpoint(sequence) {
    const { sessionId } = get();
    if (!sessionId) return;
    set((draft) => { draft.ui.checkpointDialog = { sequence, loading: true }; });
    const pending = get().ui.checkpointDialog;
    try {
      const info = await api.checkpoints(sessionId, sequence);
      if (get().ui.checkpointDialog !== pending || get().sessionId !== sessionId) return;
      set((draft) => { draft.ui.checkpointDialog = { sequence, loading: false, info }; });
    } catch (error) {
      if (get().ui.checkpointDialog !== pending || get().sessionId !== sessionId) return;
      set((draft) => { draft.ui.checkpointDialog = null; });
      get().showNotice('读取检查点失败：' + errorInfo(error).message);
    }
  },
  async restoreCheckpoint(sequence, mode, revision, force = false) {
    const { sessionId, sessionEpoch } = get();
    const current = () => get().sessionId === sessionId && get().sessionEpoch === sessionEpoch;
    if (!sessionId) return;
    if (!['code', 'conversation', 'both'].includes(mode)) {
      get().showNotice('请选择回退范围');
      return;
    }
    set((draft) => {
      draft.ui.checkpointDialog = { ...(draft.ui.checkpointDialog || {}), sequence, applying: true, error: '' };
    });
    const pending = get().ui.checkpointDialog;
    const ownsDialog = () => current() && get().ui.checkpointDialog === pending;
    try {
      const operationId = typeof globalThis.crypto?.getRandomValues === 'function'
        ? Array.from(crypto.getRandomValues(new Uint8Array(16)), byte => byte.toString(16).padStart(2, '0')).join('') : undefined;
      const result = await api.restoreCheckpoint(sessionId, { sequence, mode, revision, operationId, force });
      if (!ownsDialog()) return;
      if (!result?.applied) {
        const code: Partial<S.RunSnapshotServiceRollbackReport> & { unavailable?: string[] } = result?.code || {};
        const reason = [
          code.conflicts?.length ? `检测到后续修改：${code.conflicts.join('、')}` : '',
          code.failed?.length ? `写入失败：${code.failed.join('、')}` : '',
          code.unavailable?.length ? code.unavailable.join('；') : ''
        ].filter(Boolean).join('；') || '回退未完成，请刷新后重试';
        set((draft) => {
          draft.ui.checkpointDialog = { ...(draft.ui.checkpointDialog || {}), applying: false, error: reason };
        });
        return;
      }
      set((draft) => { draft.ui.checkpointDialog = null; });
      const noticeText = mode === 'code'
        ? (force ? '代码已强制回退（已自动保存撤销点），对话保留' : '代码已回退，对话保留')
        : mode === 'conversation' ? '对话已回退，原消息已回填'
          : (force ? '代码与对话已回退（已自动保存撤销点），原消息已回填' : '代码与对话都已回退，原消息已回填');
      const undoToken = result.undoToken || undefined;
      get().showNotice(noticeText, undoToken ? {
        label: '撤销本次回退',
        durationMs: 12000,
        onAction: () => void get().undoRestoreCheckpoint(undoToken)
      } : undefined);
      if (!await get().activate(sessionId)) return;
      // 回退后把这条消息放回输入框，用户改一改就能重发（只撤代码时不动草稿）
      if (mode !== 'code' && result.input) {
        const composer = get().composerApi;
        if (composer) {
          // 草稿里可能已经有内容（含附件芯片），追加而不是覆盖
          if (composer.getText().trim()) {
            composer.appendText(`\n\n${result.input}`);
          } else {
            composer.setText(result.input);
          }
          composer.focus();
        }
      }
    } catch (error) {
      if (!ownsDialog()) return;
      set((draft) => {
        draft.ui.checkpointDialog = { ...(draft.ui.checkpointDialog || {}), applying: false, error: errorInfo(error).message };
      });
    }
  },
  async undoRestoreCheckpoint(token) {
    const { sessionId } = get();
    if (!sessionId) return;
    try {
      const operationId = typeof globalThis.crypto?.getRandomValues === 'function'
        ? Array.from(crypto.getRandomValues(new Uint8Array(16)), byte => byte.toString(16).padStart(2, '0')).join('') : undefined;
      const result = await api.undoRestoreCheckpoint(sessionId, { token, operationId });
      get().showNotice(result?.message || '已撤销上次代码回退');
      void get().loadChanges();
    } catch (error) {
      get().showNotice('撤销回退失败：' + errorInfo(error).message);
    }
  },
  async forkCheckpoint(sequence, revision) {
    const { sessionId, sessionEpoch } = get();
    const current = () => get().sessionId === sessionId && get().sessionEpoch === sessionEpoch;
    if (!sessionId) return;
    set((draft) => {
      draft.ui.checkpointDialog = { ...(draft.ui.checkpointDialog || {}), sequence, applying: true, error: '' };
    });
    const pending = get().ui.checkpointDialog;
    const ownsDialog = () => current() && get().ui.checkpointDialog === pending;
    try {
      const session = requireData(await api.forkCheckpoint(sessionId, { sequence, revision }));
      await get().loadSessions();
      if (!ownsDialog()) return;
      set((draft) => { draft.ui.checkpointDialog = null; });
      if (!await get().activate(session.sessionId)) return;
      if (session.input) {
        get().composerApi?.setText?.(session.input);
        get().composerApi?.focus?.();
      }
      get().showNotice(
        session.worktreeBranch
          ? `已创建独立分支 ${session.worktreeBranch}，原聊天与原目录均不受影响`
          : '已创建对话分支，原聊天保留',
        {
          label: '并排对照原对话',
          onAction: () => get().setUi({ splitCompareSessionId: sessionId, ideMode: false })
        }
      );
    } catch (error) {
      if (!ownsDialog()) return;
      set((draft) => {
        draft.ui.checkpointDialog = { ...(draft.ui.checkpointDialog || {}), applying: false, error: errorInfo(error).message };
      });
    }
  },
  async summarizeFromCheckpoint(sequence, revision, focus) {
    const { sessionId, sessionEpoch } = get();
    if (!sessionId) return false;
    const current = () => get().sessionId === sessionId && get().sessionEpoch === sessionEpoch;
    set((draft) => {
      if (draft.ui.checkpointDialog) {
        draft.ui.checkpointDialog = { ...draft.ui.checkpointDialog, applying: true, error: '' };
      }
    });
    const pendingDialog = get().ui.checkpointDialog;
    try {
      const result = requireData(await api.summarizeCheckpoint(sessionId, {
        sequence,
        revision,
        ...(focus?.trim() ? { focus: focus.trim() } : {})
      }));
      if (!current()) return false;
      set((draft) => {
        draft.ui.checkpointDialog = null;
        draft.ui.rewindMenuOpen = false;
      });
      await get().loadHistory();
      void get().refreshContext();
      if (!current()) return false;
      const summaryMsg = result?.message?.trim()
        || (result?.compacted
          ? `已从该消息起生成摘要，覆盖 ${result.coveredMessages} 条消息（${result.tokensBefore} -> ${result.tokensAfter} tokens）`
          : '该位置之后暂无可摘要的对话内容');
      get().showNotice(summaryMsg);
      return Boolean(result?.compacted);
    } catch (error) {
      if (current() && pendingDialog && get().ui.checkpointDialog === pendingDialog) {
        set((draft) => {
          draft.ui.checkpointDialog = { ...(draft.ui.checkpointDialog || {}), applying: false, error: errorInfo(error).message };
        });
      } else {
        get().showNotice('生成摘要失败：' + errorInfo(error).message);
      }
      return false;
    }
  },

  ...createSideChatActions({ set, get }),

  /* ---------- 工作区 / worktree ---------- */
  async switchWorkspace(workspace, { throwOnError = false } = {}) {
    const { sessionId, sessionEpoch } = get();
    const current = () => get().sessionId === sessionId && get().sessionEpoch === sessionEpoch;
    if (!sessionId) {
      set((draft) => {
        draft.workspace = workspace;
        draft.draftSession = { projectId: draft.draftSession?.projectId || null, ...draft.draftSession, workspace };
        draft.fileIndex = { items: [], sessionId: null, loading: false };
        resetFilePreview(draft);
      });
      void get().refreshMemoryDraftCount(workspace);
      return;
    }
    try {
      await api.switchWorkspace(sessionId, workspace);
      if (current()) await get().activate(sessionId);
    } catch (error) {
      if (current()) get().showNotice('切换文件夹失败：' + errorInfo(error).message);
      if (throwOnError) throw error;
    }
  },

  /**
   * 在独立 worktree 里开新对话（旧版 openWorktree）。
   *
   * @param branch 从哪条分支检出；留空用当前分支。分支名由菜单里的输入框给出，
   *               不再用 window.prompt——内嵌 webview 里它会被直接吞掉
   */
  async openWorktree(branch = '', includeUncommitted = true) {
    const state = get();
    if (!state.workspace) {
      state.showNotice('先选定一个 git 仓库目录');
      return;
    }
    const current = () => get().sessionId === state.sessionId && get().sessionEpoch === state.sessionEpoch && get().workspace === state.workspace;
    try {
      const opened = await api.worktrees({ workspace: state.workspace, branch, projectId: state.currentProjectId, includeUncommitted });
      await get().loadSessions();
      if (!current()) return;
      if (opened?.sessionId) {
        if (!await get().activate(opened.sessionId)) return;
      }
      const label = opened?.worktreeBranch || opened?.branch || branch || '当前分支';
      get().showNotice(`已建立独立分支 ${label}${opened?.carriedUncommitted ? '（已带入当前未提交改动）' : ''}`);
    } catch (error) {
      if (current()) get().showNotice('建立 worktree 失败：' + errorInfo(error).message);
    }
  },

  /** 把 worktree 里的改动交回本地：默认三方合并，遇到同行冲突时让用户确认是否写入冲突标记以便解决。 */
  async handoffWorktree(options) {
    const { sessionId, sessionEpoch } = get();
    const current = () => get().sessionId === sessionId && get().sessionEpoch === sessionEpoch;
    if (!sessionId) { return; }
    const opts = { threeWay: true, allowConflicts: false, cleanup: true, deleteBranch: true, verifyAfterHandoff: false, ...options };
    const applyResult = async (handed: Awaited<ReturnType<typeof api.worktreeHandoff>>) => {
      if (!current()) { await get().loadSessions(); return; }
      set((draft) => {
        draft.workspace = handed?.workspace || draft.workspace;
        const listed = draft.sessions.find((item) => item.id === sessionId);
        if (listed) { listed.workspace = draft.workspace; }
      });
      await get().loadSessions();
      if (current()) {
        get().showNotice(handed?.note || 'worktree 改动已交回本地');
        void get().loadChanges();
      }
    };
    try {
      const handed = await api.worktreeHandoff(sessionId, opts);
      await applyResult(handed);
      if (current() && opts.verifyAfterHandoff && handed && !(handed.conflictedFiles?.length)) {
        void get().submitInput('请核对刚刚从独立 Worktree 三方合入主工作区的全部改动，运行对应的编译与联调测试确认无回归。');
      }
    } catch (error) {
      const message = errorInfo(error).message || '未知错误';
      if (current() && opts.threeWay && !opts.allowConflicts && message.includes('三方合并存在冲突')) {
        const allow = await get().askConfirm({
          title: '存在合并冲突',
          message: `${message}\n\n是否改用三方合并并保留冲突标记（<<<<<<<），随后在对话中直接让 AI 帮你解决冲突并重跑测试？`,
          confirmText: '写入冲突标记并交回'
        });
        if (!allow || !current()) return;
        try {
          const merged = await api.worktreeHandoff(sessionId, { ...opts, allowConflicts: true, cleanup: false, deleteBranch: false });
          await applyResult(merged);
          const conflicted = merged?.conflictedFiles || [];
          // 上一步用户已经同意“写入冲突标记并交回 AI”，这里直接交给 AI，不再重复确认
          if (current() && conflicted.length > 0) {
            void get().submitInput(`请逐一读取包含 Git 三方冲突标记的文件（${conflicted.join('、')}），结合双边意图正确消解全部冲突标记并运行相关测试验证。`);
          }
        } catch (retryError) {
          if (current()) get().showNotice('交回失败：' + errorInfo(retryError).message);
        }
        return;
      }
      if (current()) get().showNotice('交回失败：' + message);
    }
  },

  ...createPanelActions({ set, get }),

  /** 通用二次确认：危险操作统一走这里，避免各处 window.confirm 风格不一。 */
  askConfirm(options) {
    return new Promise<boolean>((resolve) => {
      let settled = false;
      const finish = (accepted: boolean) => {
        if (settled) return false;
        settled = true;
        resolve(accepted);
        return true;
      };
      try { get().ui.confirm?.onCancel?.(); } catch (error) { console.warn('替换确认框时旧取消回调执行失败', error); }
      set((draft) => {
        draft.ui.confirm = {
          ...options,
          onConfirm: async () => {
            if (!finish(true)) return;
            await options.onConfirm?.();
          },
          onCancel: () => {
            if (!finish(false)) return;
            options.onCancel?.();
          }
        };
      });
    });
  },

  ...createModelSettingsActions({ set, get }, storeRuntime),

  /**
   * 技能清单。
   *
   * <p>后端返回的是 {@code available}（外加 invalid 与两个安装根目录），早先这里读的是
   * {@code data.skills}，于是技能列表永远是空的、斜杠菜单里也一个技能都没有。
   */
  async loadSkills() {
    const guard = beginSessionLoad('skills');
    try {
      const data = await api.skills(guard.sessionId || undefined);
      if (!guard.isCurrent()) return;
      const list = Array.isArray(data?.available) ? data.available : [];
      set((draft) => {
        draft.skills = list;
        draft.skillsMeta = {
          projectRoot: data?.projectRoot || '',
          userRoot: data?.userRoot || '',
          invalid: Array.isArray(data?.invalid) ? data.invalid : []
        };
        draft.quickCommands = mergeCommands(QUICK_COMMANDS, toSkillCommands(list));
      });
    } catch {
      if (!guard.isCurrent()) return;
      // 技能读取失败不能让斜杠菜单跟着空掉：内置指令始终可用
      set((draft) => {
        draft.quickCommands = mergeCommands(QUICK_COMMANDS, toSkillCommands(draft.skills || []));
      });
    }
  },

  async refreshMemoryDraftCount(targetWorkspace) {
    const workspace = (targetWorkspace ?? get().workspace ?? '').trim();
    const { sessionId, sessionEpoch } = get();
    const sequence = storeRuntime.nextLoadSequence('memoryDraftCount');
    const current = () =>
      storeRuntime.isLoadSequenceCurrent('memoryDraftCount', sequence)
      && (targetWorkspace !== undefined || (get().sessionId === sessionId && get().sessionEpoch === sessionEpoch))
      && ((get().workspace || '').trim() === workspace);
    try {
      const data = await api.memoryDraftCount(workspace || undefined);
      if (!current()) return;
      const count = typeof data?.count === 'number' && data.count >= 0 ? data.count : 0;
      set((draft) => { draft.pendingMemoryDrafts = count; });
    } catch {
      // 计数刷新失败时不打断正常会话操作
    }
  },
  /** 能力清单：工具、MCP 服务器、模型与权限档位，全部来自后端注册表而不是写死的文案。 */
  async loadCapabilities() {
    const guard = beginSessionLoad('capabilities');
    if (!guard.sessionId) return null;
    set((draft) => { draft.capabilitiesState = 'loading'; });
    try {
      const data = await api.capabilities(guard.sessionId);
      if (!guard.isCurrent()) return null;
      set((draft) => {
        draft.capabilities = data;
        draft.capabilitiesState = '';
      });
      return data;
    } catch (failure) {
      if (get().sessionId === guard.sessionId && get().sessionEpoch === guard.sessionEpoch) {
        set((draft) => { draft.capabilitiesState = 'error'; });
        get().showNotice('读取能力清单失败：' + errorInfo(failure).message);
      }
      return null;
    }
  },
  async loadAgentProfiles() {
    const guard = beginSessionLoad('agentProfiles');
    try {
      const data = await api.agentProfiles(guard.sessionId || undefined);
      if (!guard.isCurrent()) return;
      set((draft) => {
        draft.agentProfiles = Array.isArray(data?.available) ? data.available : [];
        draft.agentProfilesMeta = {
          projectRoot: data?.projectRoot || '',
          userRoot: data?.userRoot || '',
          invalid: Array.isArray(data?.invalid) ? data.invalid : []
        };
      });
    } catch (error) {
      if (guard.isCurrent()) {
        get().showNotice('读取子代理角色失败：' + errorInfo(error).message);
        set((draft) => {
          draft.agentProfiles = [];
          draft.agentProfilesMeta = { projectRoot: '', userRoot: '', invalid: [] };
        });
      }
    }
  },
  /**
   * 拉取当前会话的验证结论。
   *
   * <p>不抛错、不弹通知：这条带子只是常驻提示，网络抖动时保持上一次结论比刷一条错误更有用。
   */
  async loadValidation() {
    const guard = beginSessionLoad('validation');
    if (!guard.sessionId) {
      set((draft) => { draft.validation = null; draft.hasRun = false; });
      return;
    }
    try {
      const data = await api.validation(guard.sessionId);
      // 请求期间可能已经切了会话：晚到的结果不能写到别的会话上。
      if (!guard.isCurrent()) return;
      set((draft) => {
        draft.validation = data ?? null;
        draft.hasRun = draft.hasRun || Boolean(draft.runId || draft.lastRunId || draft.lastOutcome);
      });
    } catch {
      // 保留上一次结论
    }
  },
  /** 浏览器运行时状态：只有 capable 时镜像和置前按钮才有意义。 */
  async loadBrowserStatus() {
    const guard = beginSessionLoad('browserStatus');
    if (!guard.sessionId) return null;
    try {
      const status = await api.browserStatus(guard.sessionId);
      if (!guard.isCurrent() || !status) return null;
      set((draft) => {
        draft.ui.browserStatus = status;
        draft.ui.mirror.paused = Boolean(status.paused);
        draft.ui.mirror.agentControlled = Boolean(status.agentControlled);
        draft.ui.mirror.controlStatus = typeof status.controlStatus === 'string' ? status.controlStatus : '';
        draft.ui.mirror.headless = status.headless ?? true;
        if (typeof status.backendMode === 'string') draft.ui.mirror.backendMode = status.backendMode;
        if (status.activeLane) draft.ui.mirror.activeLane = status.activeLane;
        if (Array.isArray(status.lanes)) draft.ui.mirror.lanes = status.lanes;
        if (Array.isArray(status.handoffs)) draft.ui.mirror.handoffs = status.handoffs;
        if (typeof status.evidenceCount === 'number') draft.ui.mirror.evidenceCount = status.evidenceCount;
      });
      return status;
    } catch {
      // 浏览器运行时不在线时接口也会报错，界面按「不可用」展示即可
      return null;
    }
  },
  selectBrowserLane(browserSessionId) {
    return runBrowserAction(
      (sid) => api.selectBrowserLane(sid, browserSessionId),
      '切换浏览器泳道失败',
      (draft, result) => { if (result.activeLane) draft.ui.mirror.activeLane = result.activeLane; }
    );
  },
  resumeBrowserHandoff(browserSessionId, note) {
    return resolveBrowserHandoff(
      (sid) => api.resumeBrowserHandoff(sid, { browserSessionId, note }),
      '交回浏览器控制权失败'
    );
  },
  cancelBrowserHandoff(browserSessionId, reason) {
    return resolveBrowserHandoff(
      (sid) => api.cancelBrowserHandoff(sid, { browserSessionId, reason }),
      '取消浏览器接管失败'
    );
  },
  async stopBrowserControl(browserSessionId) {
    const ok = await runBrowserAction(
      (sid) => api.stopBrowserControl(sid, browserSessionId),
      '停止浏览器控制失败',
      (draft) => {
        draft.ui.mirror.agentControlled = false;
        draft.ui.mirror.controlStatus = '';
        draft.ui.mirror.paused = true;
      }
    );
    if (ok) void get().loadBrowserStatus();
    return ok;
  },

  };
}));

if (typeof document !== 'undefined') {
  let previousTitle: string | undefined;
  useStore.subscribe((state) => {
    if (state.sessionTitle !== previousTitle) {
      previousTitle = state.sessionTitle;
      syncTabSignal(state, state.ui.attentionKind, state.sessionTitle);
    }
  });
  const initial = useStore.getState();
  previousTitle = initial.sessionTitle;
  syncTabSignal(initial, initial.ui.attentionKind, initial.sessionTitle);
}

/* ---------- 模块级辅助 ---------- */

function applyTheme(mode: string, accent: string) {
  applyDocumentTheme(mode, accent);
}

/** 桌面通知开关的本地持久化（旧版 NOTIFY_KEY 同名），默认关闭，只在你主动开后打扰你。 */
function readNotifyEnabled() {
  try {
    return localStore.getItem(NOTIFY_KEY) === '1';
  } catch {
    return false;
  }
}

function computeUrgentCount(state: StoreState): number {
  const ids = new Set<string>();
  for (const id of Object.keys(state.pendingApprovals || {})) ids.add(`a:${id}`);
  for (const id of Object.keys(state.pendingQuestions || {})) ids.add(`q:${id}`);
  for (const item of state.globalPendingApprovals || []) ids.add(`a:${item.callId}`);
  for (const item of state.globalPendingQuestions || []) ids.add(`q:${item.callId}`);
  return ids.size;
}

function resolvedThemeFor(state: StoreState): 'light' | 'dark' {
  return resolveTheme(state.ui.themeMode) === 'dark' ? 'dark' : 'light';
}

function syncTabSignal(state: StoreState, kind: string, title: string): number {
  const urgentCount = computeUrgentCount(state);
  const effectiveKind = urgentCount > 0 ? 'attention' : kind;
  document.title = tabTitleWithCount(title || state.sessionTitle || '新任务', effectiveKind, urgentCount);
  const link = document.querySelector<HTMLLinkElement>('link[rel="icon"]');
  if (link) { link.href = faviconHref(effectiveKind); }
  return urgentCount;
}

function alertEnv(state: StoreState) {
  const desktop = globalThis.window?.pilotDesktop;
  const backgrounded = isWindowBackgrounded(globalThis.document, state.desktopFocused);
  const theme = resolvedThemeFor(state);
  const onSelectSession = (targetSessionId: string) => {
    if (targetSessionId && useStore.getState().sessionId !== targetSessionId) {
      void useStore.getState().activate(targetSessionId);
    }
  };
  const focusWindow = () => {
    void desktop?.focusMainWindow?.()?.catch?.(() => {});
    try { globalThis.window?.focus?.(); } catch { /* 浏览器标签聚焦受策略限制 */ }
  };
  return { desktop, backgrounded, theme, onSelectSession, focusWindow };
}

type AlertPayload = Omit<
  Parameters<typeof dispatchAttentionAlert>[0],
  'prefs' | 'backgrounded' | 'notifyEnabled' | 'theme' | 'urgentCount' | 'desktop' | 'onSelectSession' | 'focusWindow'
>;

function createAlertSender(state: StoreState, urgentCount: number) {
  const env = alertEnv(state);
  const dispatchAlert = (payload: AlertPayload) => {
    void dispatchAttentionAlert({
      ...payload,
      prefs: state.alertPrefs,
      backgrounded: env.backgrounded,
      notifyEnabled: state.notifyEnabled,
      theme: env.theme,
      urgentCount,
      desktop: env.desktop,
      onSelectSession: env.onSelectSession,
      focusWindow: env.focusWindow
    });
  };
  return { ...env, dispatchAlert };
}

function handleRunAttention(payload: RunAttentionPayload) {
  const state = useStore.getState();
  let kind: 'error' | 'done' | 'attention' = 'attention';
  if (payload.kind === 'error') kind = 'error';
  else if (payload.kind === 'done') kind = 'done';
  const sid = String(payload.sessionId || '');
  const title = payload.title || (sid === state.sessionId ? state.sessionTitle : '') || '对话';
  const urgentCount = computeUrgentCount(state);
  const { backgrounded, theme, dispatchAlert } = createAlertSender(state, urgentCount);
  const floatingAlert = kind === 'done' || kind === 'error'
    ? buildRunFloatingAlert(kind, sid, title, payload.summary || '', theme)
    : null;
  dispatchAlert({
    eventKey: `run:${payload.runId || sid || 'global'}:${kind}`,
    kind,
    sessionId: sid,
    title,
    body: payload.summary || ({ done: '本轮任务已完成', error: '本轮运行失败', attention: '需要你确认' }[kind]),
    floatingAlert
  });
  if (sid && sid !== state.sessionId) {
    if (kind === 'done' && !backgrounded) {
      state.showNotice(`「${title}」已完成`, {
        label: '查看结果',
        onAction: () => { void useStore.getState().activate(sid); }
      });
    }
    void state.loadSessions();
  }
}

function applyAttention(
  kind: string,
  title: string,
  applied: EventEnvelope[] = [],
  beforeQuestions: Record<string, PendingQuestion> = {}
) {
  const state = useStore.getState();
  const urgentCount = syncTabSignal(state, kind, title);
  const { theme, dispatchAlert } = createAlertSender(state, urgentCount);

  let dispatchedFromEvents = false;
  for (const item of applied) {
    if (item.type === 'approval.resolved' && item.payload?.callId) {
      dismissDesktopAlert(`approval:${item.payload.callId}`);
    } else if (item.type === 'tool.completed' && item.payload?.callId && beforeQuestions[item.payload.callId]) {
      dismissDesktopAlert(`question:${item.payload.callId}`);
    } else if (item.type === 'approval.required' && item.payload?.callId) {
      dispatchedFromEvents = true;
      const callId = item.payload.callId;
      const entry = state.pendingApprovals[callId];
      const toolName = String(item.payload.name || entry?.name || '');
      const argsSummary = String(item.payload.argsSummary || entry?.args || '');
      const structuredArgs = (item.payload.args || entry?.structuredArgs || null) as Record<string, unknown> | null;
      const risk = classifyApprovalRisk(toolName, argsSummary, structuredArgs);
      const floating: GlobalPendingApproval = {
        callId,
        sessionId: item.sessionId || state.sessionId || '',
        sessionTitle: title || state.sessionTitle || '对话',
        toolName,
        argsSummary,
        structuredArgs,
        requestedAt: new Date(entry?.requestedAt || Date.now()).toISOString(),
        expiresAt: entry?.expiresAt ? new Date(entry.expiresAt).toISOString() : null
      };
      dispatchAlert({
        eventKey: `approval:${callId}`,
        kind: 'approval',
        sessionId: floating.sessionId,
        title: `${floating.sessionTitle} · 等待批准`,
        body: risk.summary || argsSummary || toolName,
        floatingAlert: buildApprovalFloatingAlert(floating, theme)
      });
    } else if (item.type === 'tool.started' && item.payload?.name === 'ask_user' && item.payload?.callId) {
      dispatchedFromEvents = true;
      const callId = item.payload.callId;
      const entry = state.pendingQuestions?.[callId];
      const ask = parseAsk(item.payload.summary);
      if (entry || ask) {
        const floating: GlobalPendingQuestion = {
          callId,
          sessionId: item.sessionId || state.sessionId || '',
          sessionTitle: title || state.sessionTitle || '对话',
          question: entry?.question || ask?.question || '请做出选择',
          options: entry?.options || ask?.options || [],
          requestedAt: new Date(entry?.requestedAt || Date.now()).toISOString(),
          expiresAt: entry?.expiresAt ? new Date(entry.expiresAt).toISOString() : null
        };
        dispatchAlert({
          eventKey: `question:${callId}`,
          kind: 'question',
          sessionId: floating.sessionId,
          title: `${floating.sessionTitle} · 需要选择`,
          body: floating.question,
          floatingAlert: buildQuestionFloatingAlert(floating, theme)
        });
      }
    }
  }

  if (kind === 'done' || kind === 'error') {
    const runEnd = applied.find((item) => item.type === 'run.completed' || item.type === 'run.failed' || item.type === 'run.ended');
    const latestResult = [...state.thread.rows].reverse().find((row) => row.type === 'result');
    const sid = runEnd?.sessionId || state.sessionId || '';
    const sessionName = title || state.sessionTitle || '对话';
    const summary = (latestResult?.type === 'result' ? latestResult.detail || latestResult.title : '')
      || (kind === 'done' ? '本轮任务已完成' : '本轮运行失败');
    dispatchAlert({
      eventKey: `run:${runEnd?.runId || sid || 'active'}:${kind}`,
      kind,
      sessionId: sid,
      title: sessionName,
      body: summary,
      floatingAlert: buildRunFloatingAlert(kind, sid, sessionName, summary, theme)
    });
  } else if (kind === 'attention' && !dispatchedFromEvents) {
    const sid = state.sessionId || 'active';
    dispatchAlert({
      eventKey: `attention:${sid}:${title || ''}`,
      kind: 'attention',
      sessionId: state.sessionId || '',
      title: title || '新任务',
      body: '任务需要确认'
    });
  } else if ((kind === 'idle' || kind === 'running') && urgentCount === 0 && state.alertPrefs.taskbarAttention) {
    setDesktopWindowAttention({ urgentCount: 0, kind, bounce: false });
  }
}

setApiAuthHandlers({
  onUnauthorized: (detail) => {
    const suffix = detail && detail !== 'Unauthorized' ? `：${detail}` : '';
    useStore.getState().setUnauthorized(`当前会话认证失效或缺少有效凭证（HTTP 401${suffix}）`);
  },
  onAuthorized: () => {
    if (useStore.getState().ui.unauthorized) {
      useStore.getState().clearUnauthorized();
    }
  }
});

/** 供页面卸载和隔离测试主动关闭当前 store 的连接。 */
export function closeStreams() { storeRuntime.reset(); }
