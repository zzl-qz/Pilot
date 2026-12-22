import { createRunStateActions } from './store/run-state.js';
import { createRunControlActions } from './store/run-controls.js';
import { createSessionStreams } from './store/streams.js';
import { createStoreRuntime } from './store/runtime.js';
import { createSessionActions, emptyMirror } from './store/sessions.js';
import { createHistoryController } from './store/history.js';
import { createModelSettingsActions } from './store/model-settings.js';
import { createPanelActions } from './store/panels.js';
import { createSideChatActions } from './store/side-chats.js';
import { createInputActions } from './store/input.js';
import { applyTheme, createAppearanceActions } from './store/appearance.js';
import { createCheckpointWorktreeActions } from './store/checkpoints-worktree.js';
import { computeUrgentCount, createAttentionHandlers, syncTabSignal } from './store/attention.js';
import {
  applyWorkbenchSnapshot,
  isLegacySnapshotFallbackError,
  isValidWorkbenchSnapshot
} from './store/workbench-snapshot.js';
import { dismissDesktopAlert, requireData, setDesktopWindowAttention } from './store/shared.js';
import type { Draft } from 'immer';
import type { StoreState, UiState, AlertPreferences } from './types/store.js';
import type { NoticeTone } from './types/thread.js';
import type { BrowserHandoff, PendingInteractionsSnapshot } from './types/api.js';
import { errorInfo } from './lib/errors.js';
import { applyDocumentBackground, readCachedBackground } from './lib/background.js';
import { create } from 'zustand';
import { immer } from 'zustand/middleware/immer';
import { api, setApiAuthHandlers } from './api.js';
import { initialThread } from './thread-reducer.js';
import { classifyApprovalRisk } from './lib/attention.js';
import { readNextStepSuggestionMode } from './lib/next-step-suggestion.js';
import { readPetEnabled } from './lib/pet-companion.js';
import { readAlertPreferences, writeAlertPreferences } from './lib/sound.js';
import { buildApprovalFloatingAlert, buildQuestionFloatingAlert } from './lib/alert-dispatcher.js';
import { mergeCommands, toSkillCommands } from './lib/skills.js';
import { QUICK_COMMANDS } from './lib/commands.js';
import { readSideChats } from './lib/side-chat.js';
import { createWorkbenchRefresher, saveWorkbenchView, takeWorkbenchView } from './lib/workbench-sync.js';
import { safeLocalStorage, safeSessionStorage } from './lib/safe-storage.js';

const localStore = safeLocalStorage();
const sessionStore = safeSessionStorage();

const NOTICE_ERROR_PATTERN = /(失败|无法|错误|异常|不能为空|未获授权|不可用|中断|拒绝|超时|无效|未找到)/;
const NOTICE_WARN_PATTERN = /(未完整|已暂停|受限|预算|请先|尚有|冲突|不是最新|没有保存|仍保留|重新加载|稍后重试|接管)/;
const NOTICE_SUCCESS_PATTERN = /(已保存|已复制|已归档|已删除|已切换|已批准|已完成|已创建|已建立|已开启|已收藏|已撤销|已交回|已加入|已更新|已清空|已恢复|已提交|已插入)/;

/** 按提示文案自动推断语义级别，让 80+ 处现有 showNotice 调用零改动即具备一致的状态视觉反馈。 */
export function inferNoticeTone(text: string): NoticeTone {
  const normalized = String(text || '').trim();
  if (!normalized) return 'info';
  if (NOTICE_ERROR_PATTERN.test(normalized)) return 'error';
  if (NOTICE_WARN_PATTERN.test(normalized)) return 'warn';
  if (NOTICE_SUCCESS_PATTERN.test(normalized)) return 'success';
  return 'info';
}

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
  showHypotheses: localStore.getItem('pilot.showHypotheses') !== '0',
  threadDensity: (() => {
    const saved = localStore.getItem('pilot.threadDensity');
    return saved === 'thinking' || saved === 'verbose' ? saved : 'normal';
  })(),
  nextStepSuggestionMode: readNextStepSuggestionMode(localStore),
  rewindMenuOpen: false,
  workbenchFileId: null,
  ideMode: false,
  ideAgentOpen: true,
  ideAgentHistoryOpen: false,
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
    const tone = action?.tone ?? inferNoticeTone(text);
    set((draft) => {
      draft.ui.notice = {
        text,
        at: Date.now(),
        tone,
        ...(action?.label ? { actionLabel: action.label } : {})
      };
    });
    const defaultDuration = action?.label ? 8000 : (tone === 'error' ? 5200 : 3200);
    const duration = action?.durationMs ?? defaultDuration;
    storeRuntime.scheduleNotice(cb, duration, () => get().hideNotice());
  },
  hideNotice() {
    storeRuntime.clearNotice();
    set((draft) => { draft.ui.notice = null; });
  },
  pauseNotice() {
    storeRuntime.pauseNotice();
  },
  resumeNotice() {
    storeRuntime.resumeNotice();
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
  ...createAppearanceActions({ set, get }, { localStore, storeRuntime }),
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

  ...createCheckpointWorktreeActions({ set, get }),

  ...createSideChatActions({ set, get }),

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

const { createAlertSender, handleRunAttention, applyAttention } = createAttentionHandlers(() => useStore.getState());

/** 桌面通知开关的本地持久化（旧版 NOTIFY_KEY 同名），默认关闭，只在你主动开后打扰你。 */
function readNotifyEnabled() {
  try {
    return localStore.getItem(NOTIFY_KEY) === '1';
  } catch {
    return false;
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
