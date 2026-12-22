import type { StoreContext, StoreSlice } from './context.js';
import type { StoreState, MirrorState } from '../types/store.js';
import type { ThreadState, PlanItem, RunUsage, AgentView, TimelineItem } from '../types/thread.js';
import type { RequestReport } from '../types/runtime.js';
import type * as S from '../types/server.js';
import { api, ApiError } from '../api.js';
import { applySessionSnapshot, type SessionSnapshotPayload } from './session-snapshot.js';
import { initialThread } from '../thread-reducer.js';
import { humanizeError } from '../lib/errors.js';
import { loadInputHistory } from '../lib/input-history.js';
import { DRAFT_STORAGE as localStore, dropDraft, dropDraftSnapshot, migrateNewSessionDraft } from '../lib/drafts.js';
import { broadcastSessionsChanged } from '../lib/submission-ux.js';
import { safeSessionStorage } from '../lib/safe-storage.js';
import { normalizePermission } from '../lib/permission.js';
import { sortSessions } from '../lib/project/sessions.js';
import { sideChatsFor, writeSideChats } from '../lib/side-chat.js';

const MAX_SESSION_SNAPSHOTS = 12;
const DEFAULT_SESSION_API = api.session;
const DEFAULT_SESSION_SNAPSHOT_API = api.sessionSnapshot;

interface SessionSnapshot {
  thread: ThreadState;
  historyRevision: number;
  workspace: string;
  sessionTitle: string;
  currentProjectId: string | null;
  permissionMode: string;
  hasRun: boolean;
  lastOutcome: string;
  lastRunId: string | null;
  runUsage: RunUsage | null;
  requestReports: RequestReport[];
  latestContextReport: RequestReport | null;
  planItems: PlanItem[];
  validation: S.DiagnosticsControllerValidationView | null;
  /** 子代理与活动流：缓存切回时若丢字段，AgentDock 会显示空的执行步骤、活动流整段消失。 */
  agents: Record<string, AgentView>;
  timeline: TimelineItem[];
}

interface SessionConnections {
  closeStreams: () => void;
  connectMirror: () => void;
  connectCommandTasks: () => void;
  nextLoadSequence?: (key: string) => number;
  isLoadSequenceCurrent?: (key: string, seq: number) => boolean;
}

/** 会话切换时重置浏览器状态，默认按无窗口模式提供替代操作。 */
export function emptyMirror(): MirrorState {
  return {
    mode: 'idle',
    url: '',
    headless: true,
    paused: false,
    agentControlled: false,
    controlStatus: '',
    activeLane: '',
    lanes: [],
    handoffs: [],
    lastAction: null,
    evidenceCount: 0,
    evidenceVersion: 0
  };
}
/**
 * 清空当前会话的全部界面状态：切换会话与「开新对话」共用同一套重置。
 * 放在模块级是为了让 startNewSession / activate 不会各写一份、漏字段。
 */
export function resetFilePreview(draft: StoreState) {
  draft._previewRequest = (draft._previewRequest || 0) + 1;
  draft._previewData = null;
  draft._previewLine = null;
  draft._previewLoading = false;
  draft.ui.previewPath = '';
  draft.ui.returnInspectorTab = null;
}

function resetSessionState(draft: StoreState) {
  draft.historyRevision = null;
  draft.sessionLoading = false;
  // 结论条属于单个会话：切走时清空，避免把上一个会话的结论显示成这一个的。
  draft.validation = null;
  draft.hasRun = false;
  draft._reconnectAttempt = 0;
  resetFilePreview(draft);
  draft.sessionEpoch = (draft.sessionEpoch || 0) + 1;
  draft._editTarget = null;
  draft.steering = false;
  draft.queueBusy = false;
  draft.queueRevision = null;
  draft.pausing = false;
  draft.sessionId = null;
  draft.thread = initialThread();
  draft.timeline = [];
  draft.pendingInputs = [];
  draft.queue = [];
  draft.queueEntries = [];
  draft.pendingApprovals = {};
  draft.pendingQuestions = {};
  draft.pipelineLive = null;
  draft.modelPhase = null;
  draft.hypotheses = {};
  draft.agents = {};
  draft.running = false;
  draft.cancelling = false;
  draft.runStartedAt = 0;
  draft.modelRetryUntil = 0;
  draft.modelRetry = null;
  draft.runId = null;
  draft.lastRunId = null;
  draft.runUsage = null;
  draft.requestReports = [];
  draft.latestContextReport = null;
  draft.lastOutcome = '';
  draft.queueHeld = false;
  draft.queueWaitingReason = '';
  draft.queueHolding = false;
  draft.queueTakingBack = false;
  draft.liveOutputTokens = 0;
  draft.contextStatus = null;
  draft.compactingContext = false;
  draft.task = null;
  draft.taskDirty = false;
  draft.taskBusy = false;
  draft.taskDraftRevision = 0;
  draft.planItems = [];
  draft.ui.bottomSignal = 0;
  draft.ui.attentionKind = 'idle';
  draft.ui.browserDot = false;
  draft.ui.mirror = emptyMirror();
  draft.ui.agentsDockOpen = false;
  draft.ui.queueEdit = null;
  draft.ui.splitCompareSessionId = null;
  if (draft.ui.ideMode || (typeof window.matchMedia === 'function' && window.matchMedia('(max-width: 960px)').matches)) draft.ui.sidebarOpen = false;
  draft.ui.draftFiles = [];
  draft.ui.checkpointDialog = null;
  draft.ui.changeView = null;
  draft.ui.reviewRunId = null;
  draft.ui.selectedSubagentId = null;
  draft.changeReport = null;
  draft.changesState = '';
  draft.runChanges = null;
  draft.commandTasks = [];
  draft.commandDetail = null;
  draft.commandLog = null;
  draft.commandLogTaskId = null;
  // 能力清单按会话/工作区解析：切走后不能拿上一会话的 MCP 运行状态展示审批按钮
  draft.capabilities = null;
  draft.capabilitiesState = '';
  // 会话级沙箱/权限模式属于单个会话：留下来会让新会话在远端模式返回前先按上一会话的全权档位自动放行。
  draft.sessionSandboxMode = null;
  draft.sessionSandboxSource = null;
  draft.sessionPermissionMode = null;
  draft.sessionPermissionSource = null;
  // 上一个会话的「模式已拉回」不能替新会话作证，否则 loading 会在新请求返回前就为 false。
  draft.sessionSettingsLoading = false;
  draft.sessionSettingsSessionId = null;
}

/** 会话生命周期拥有列表请求和创建请求；连接由调用方提供，避免反向依赖全局 store。 */
export function createSessionActions({ set, get }: StoreContext, { closeStreams, connectMirror, connectCommandTasks, nextLoadSequence, isLoadSequenceCurrent }: SessionConnections): StoreSlice<'loadProjects' | 'loadSessions' | 'startNewSession' | 'ensureSession' | 'activate' | 'renameSession' | 'updateSessionPreferences' | 'archiveSession' | 'deleteSession'> {
  let activationSequence = 0;
  let sessionCreation: { epoch: number; promise: Promise<string> } | null = null;
  let localProjectSeq = 0;
  let localSessionSeq = 0;
  const nextProjectsSeq = () => nextLoadSequence ? nextLoadSequence('projects') : ++localProjectSeq;
  const isProjectsCurrent = (seq: number) => isLoadSequenceCurrent ? isLoadSequenceCurrent('projects', seq) : seq === localProjectSeq;
  const nextSessionsSeq = () => nextLoadSequence ? nextLoadSequence('sessions') : ++localSessionSeq;
  const isSessionsCurrent = (seq: number) => isLoadSequenceCurrent ? isLoadSequenceCurrent('sessions', seq) : seq === localSessionSeq;
  const snapshots = new Map<string, SessionSnapshot>();

  function captureSnapshot(state: StoreState) {
    const id = state.sessionId;
    if (!id || state.sessionLoading || state.running || state.historyRevision == null) return;
    if (!state.thread.rows.length || state.thread.cursor <= 0 || state.thread.history.hasNewer) return;
    snapshots.delete(id);
    snapshots.set(id, {
      thread: structuredClone(state.thread),
      historyRevision: state.historyRevision,
      workspace: state.workspace,
      sessionTitle: state.sessionTitle,
      currentProjectId: state.currentProjectId,
      permissionMode: state.permissionMode,
      hasRun: state.hasRun,
      lastOutcome: state.lastOutcome,
      lastRunId: state.lastRunId,
      runUsage: state.runUsage ? structuredClone(state.runUsage) : null,
      requestReports: structuredClone(state.requestReports),
      latestContextReport: structuredClone(state.latestContextReport),
      planItems: structuredClone(state.planItems || []),
      validation: state.validation ? structuredClone(state.validation) : null,
      agents: structuredClone(state.agents || {}),
      timeline: structuredClone(state.timeline || [])
    });
    while (snapshots.size > MAX_SESSION_SNAPSHOTS) {
      const oldest = snapshots.keys().next().value;
      if (oldest) snapshots.delete(oldest);
      else break;
    }
  }

  function takeSnapshot(id: string): SessionSnapshot | null {
    const hit = snapshots.get(id);
    if (!hit) return null;
    // LRU 刷新热度
    snapshots.delete(id);
    snapshots.set(id, hit);
    return hit;
  }
  return {
    async loadProjects({ strict = false } = {}) {
      const request = nextProjectsSeq();
      try {
        const projects = await api.projects();
        if (!Array.isArray(projects)) throw new Error('项目数据格式无效');
        if (isProjectsCurrent(request)) set((draft) => { draft.projects = projects; });
      } catch (error) {
        const message = humanizeError(error, { fallback: '读取项目列表失败' }).message;
        if (isProjectsCurrent(request)) {
          set((draft) => {
            draft.ui.syncError = message;
            draft.ui.connection = { status: 'error', text: message.length > 16 ? '接口访问失败' : message };
          });
        }
        if (strict) throw error;
        console.warn('[projects]', error);
      }
    },

    async loadSessions({ strict = false } = {}) {
      const request = nextSessionsSeq();
      try {
        const raw = await api.sessions();
        if (!Array.isArray(raw)) throw new Error('任务数据格式无效');
        const sessions = sortSessions(raw);
        if (isSessionsCurrent(request)) set((draft) => {
          draft.sessions = sessions;
          draft.ui.syncError = '';
          if (draft.ui.connection.status === 'error') {
            draft.ui.connection = { status: 'ok', text: '已连接' };
          }
          const current = sessions.find(session => session.id === draft.sessionId);
          if (current) draft.sessionTitle = current.title;
        });
        return sessions;
      } catch (error) {
        const message = humanizeError(error, { fallback: '读取会话列表失败' }).message;
        if (isSessionsCurrent(request)) {
          set((draft) => {
            draft.ui.syncError = message;
            draft.ui.connection = { status: 'error', text: message.length > 16 ? '接口访问失败' : message };
          });
        }
        if (strict) throw error;
        console.warn('[sessions]', error);
        return [];
      }
    },

    /**
     * 开一个新对话：只切界面状态，**不落库**。
     *
     * <p>理由：先建后聊会在侧栏留下一条「新对话」空壳（刷新、切走都还在，未分组还会越积越多），
     * 和 Codex 那种「发第一条消息才产生会话」的手感不一样。现在真正创建放到 {@link ensureSession}，
     * 由第一条消息触发；在此之前它只是一个草稿态（draftSession）。
     */
    startNewSession(options = {}) {
      const current = get();
      captureSnapshot(current);
      const projectId = options.projectId !== undefined ? options.projectId : (current.currentProjectId || current.draftSession?.projectId || null);
      const workspace = options.workspace !== undefined ? options.workspace : (current.workspace || current.draftSession?.workspace || null);
      closeStreams();
      set((draft) => {
        resetSessionState(draft);
        draft.draftSession = { projectId: projectId || null, workspace: workspace || null };
        draft.workspace = workspace || '';
        draft.currentProjectId = projectId;
        draft.sessionTitle = '';
        if (typeof window.matchMedia === 'function' && window.matchMedia('(max-width: 960px)').matches) {
          draft.ui.inspectorOpen = false;
        }
        draft.ui.reviewExpanded = false;
        // 新任务还没有会话，也就没有可归属的侧边对话；面板留着空态等第一条消息
        draft.sideChats.activeId = null;
      });
      // 若从某个独立 worktree 会话点「新任务」，草稿自动回落到基础仓库，不占用别的会话的私有 worktree
      if (options.workspace === undefined && workspace) {
        const draftEpoch = get().sessionEpoch;
        void api.worktreeInfo(workspace).then((info) => {
          if (!info?.worktree || !info.base) return;
          const state = get();
          if (state.sessionId || state.sessionEpoch !== draftEpoch || state.workspace !== workspace) return;
          set((draft) => {
            draft.workspace = info.base;
            if (draft.draftSession) draft.draftSession.workspace = info.base;
          });
        }).catch(() => {});
      }
      return null;
    },

    /**
     * 确保当前有真实会话：草稿态下按需创建，创建后立刻接上事件流与各面板连接。
     *
     * @returns {Promise<string|null>} 会话 ID；拿不到时返回 null（调用方负责提示）
     */
    async ensureSession() {
      const { sessionId, draftSession, sessionEpoch } = get();
      if (sessionId) {
        return sessionId;
      }
      if (!draftSession) {
        return null;
      }
      if (sessionCreation?.epoch === sessionEpoch) return sessionCreation.promise;
      const promise = (async () => {
        const body: Parameters<typeof api.createSession>[0] = { replaceBlank: true };
        if (draftSession.projectId) {
          body.projectId = draftSession.projectId;
        }
        if (draftSession.workspace) {
          body.workspace = draftSession.workspace;
        }
        // 首条消息由服务端统一命名，Web、桌面及 API 调用保持一致。
        const created = await api.createSession(body);
        const id = created?.id;
        if (get().sessionEpoch !== sessionEpoch) throw new Error('会话已切换，原草稿已保留，请回到原会话重试');
        if (!id) {
          throw new Error('后端没有返回会话 ID');
        }
        set((draft) => {
          draft.sessionId = id;
          draft.draftSession = null;
          draft.workspace = created.workspace || draft.workspace;
          draft.sessionTitle = created.title || draft.sessionTitle;
        });
        migrateNewSessionDraft(localStore, id);
        broadcastSessionsChanged();
        get().loadSessions();
        get().connectSse(id, 0);
        // 浏览器状态流改为按需连接（打开浏览器面板或收到浏览器工具事件时建立），节省 HTTP/1.1 并发连接槽。
        if (get().ui.inspectorOpen && get().ui.inspectorTab === 'browser') {
          connectMirror();
        }
        connectCommandTasks();
        get().loadPlan();
        get().loadQueue();
        get().loadTask();
        get().refreshContext();
        get().refreshActiveRun();
        return id;
      })();
      sessionCreation = { epoch: sessionEpoch, promise };
      try { return await promise; }
      finally { if (sessionCreation?.promise === promise) sessionCreation = null; }
    },

    async activate(sessionId, { compareWith } = {}) {
      const activation = ++activationSequence;
      const current = () => activation === activationSequence && get().sessionId === sessionId;
      const previous = get();
      if (previous.sessionId && previous.sessionId !== sessionId) {
        captureSnapshot(previous);
      }
      const cached = takeSnapshot(sessionId);
      closeStreams();
      set((draft) => {
        resetSessionState(draft);
        draft.sessionId = sessionId;
        // 主动选择会话时退出对照，只有显式交换主视图才保留原会话。
        if (compareWith && compareWith !== sessionId) draft.ui.splitCompareSessionId = compareWith;
        draft.draftSession = null;
        if (cached) {
          // 命中内存 LRU 快照：0ms 瞬切渲染，后台静默核验 revision 并按旧游标续接 SSE
          draft.sessionLoading = false;
          draft.historyRevision = cached.historyRevision;
          draft.thread = structuredClone(cached.thread);
          draft.workspace = cached.workspace;
          draft.sessionTitle = cached.sessionTitle;
          draft.currentProjectId = cached.currentProjectId;
          draft.permissionMode = cached.permissionMode;
          draft.hasRun = cached.hasRun;
          draft.lastOutcome = cached.lastOutcome;
          draft.lastRunId = cached.lastRunId;
          draft.runUsage = cached.runUsage ? structuredClone(cached.runUsage) : null;
          draft.requestReports = structuredClone(cached.requestReports);
          draft.latestContextReport = structuredClone(cached.latestContextReport);
          draft.planItems = structuredClone(cached.planItems);
          draft.validation = cached.validation ? structuredClone(cached.validation) : null;
          draft.agents = structuredClone(cached.agents || {});
          draft.timeline = structuredClone(cached.timeline || []);
          draft.sideChats.activeId = sideChatsFor(draft.sideChats, {
            sessionId, workspace: draft.workspace
          }).activeId;
          draft.ui.bottomSignal += 1;
        } else {
          // 冷切：标为加载态，防止闪出「从一个任务开始」空态页
          draft.sessionLoading = true;
        }
      });

      let snapshot: SessionSnapshotPayload | null = null;
      const useSessionOnly = api.session !== DEFAULT_SESSION_API && api.sessionSnapshot === DEFAULT_SESSION_SNAPSHOT_API;
      const detailPromise = useSessionOnly
        ? api.session(sessionId)
        : api.sessionSnapshot(sessionId)
          .then((loaded) => {
            if (loaded && loaded.session) {
              snapshot = loaded;
              return loaded.session;
            }
            return api.session(sessionId);
          })
          .catch((snapshotError: unknown) => {
            // 若服务端尚未提供 /snapshot，回退到 api.session；若两者均失败则由后者上抛真实错误。
            if (snapshotError instanceof ApiError && snapshotError.status !== 404 && snapshotError.status !== 501) {
              throw snapshotError;
            }
            return api.session(sessionId);
          });
      const historyPromise = cached ? Promise.resolve(true) : get().loadHistory();
      let detail = null;
      try {
        detail = await detailPromise;
      } catch (error) {
        if (current()) {
          closeStreams();
          set((draft) => { draft.sessionLoading = false; });
          get().showNotice('读取会话失败：' + humanizeError(error).message);
        }
        return false;
      }
      if (!current()) return false;
      const unreadClear = detail?.unread
        ? get().updateSessionPreferences(sessionId, { unread: false })
        : Promise.resolve(true);
      const prevWorkspace = get().workspace;
      set((draft) => {
        draft.workspace = detail?.workspace || '';
        draft.sessionTitle = detail?.title || '';
        draft.currentProjectId = detail?.projectId || null;
        if (detail && 'permissionMode' in detail && typeof detail.permissionMode === 'string') {
          draft.permissionMode = normalizePermission(detail.permissionMode);
        }
        // 侧边对话跟着主任务走：切到别的任务后，只选中属于它的那一条
        draft.sideChats.activeId = sideChatsFor(draft.sideChats, {
          sessionId, workspace: draft.workspace
        }).activeId;
      });
      const workspaceChanged = prevWorkspace !== (detail?.workspace || '') || !get().skills.length;
      const historyLoaded = await historyPromise;
      await unreadClear;
      if (!current()) return false;
      set((draft) => { draft.sessionLoading = false; });
      if (!historyLoaded) return false;
      // 历史窗口就绪后再按当前游标续订，避免事件落在重建窗口之前被覆盖；
      // 若命中缓存但远端历史版本已变，SSE stream.reset 会无缝触发重建。
      get().connectSse(sessionId, get().thread.cursor);
      const secondaryLoads: Promise<unknown>[] = [
        // 切会话就要看到这个会话自己的结论，不能沿用上一个会话的
        get().loadValidation()
      ];
      if (snapshot) {
        const hydrated = snapshot;
        set((draft) => { applySessionSnapshot(draft, hydrated); });
      } else {
        secondaryLoads.push(get().loadPlan(), get().loadQueue(), get().loadTask(), get().refreshContext());
      }
      if (workspaceChanged) {
        // 仅在切换工作区或首次加载时刷新项目级技能清单，避免同工作区切会话重复拉取。
        secondaryLoads.push(get().loadSkills());
      }
      // 候选记忆计数属于设置角标，不阻塞会话切换主链路。
      void get().refreshMemoryDraftCount();
      await Promise.all(secondaryLoads);
      if (!current()) return false;
      set((draft) => {
        draft.inputHistory = loadInputHistory(localStore, sessionId);
        draft.inputHistoryIndex = -1;
        draft.inputHistoryDraft = '';
      });
      if (get().ui.inspectorOpen && get().ui.inspectorTab === 'browser') {
        connectMirror();
      }
      connectCommandTasks();
      if (!snapshot) get().refreshActiveRun();
      return true;
    },

    /* ---------- 会话操作 ---------- */
    async renameSession(title, id = get().sessionId) {
      const normalized = String(title || '').trim();
      if (!normalized || [...normalized].length > 120) {
        get().showNotice('标题不能为空，且不能超过 120 个字符');
        return false;
      }
      try {
        if (!id) return false;
        const response = await api.renameSession(id, normalized);
        nextSessionsSeq();
        set(draft => {
          const row = draft.sessions.find(session => session.id === id);
          if (row) Object.assign(row, response, {id, title: response?.title || normalized});
          if (draft.sessionId === id) draft.sessionTitle = response?.title || normalized;
        });
        broadcastSessionsChanged();
        return true;
      } catch (error) {
        get().showNotice('重命名失败：' + humanizeError(error).message);
        return false;
      }
    },
    async updateSessionPreferences(id, values) {
      try {
        const response = await api.sessionPreferences(id, values);
        nextSessionsSeq();
        set(draft => {
          const row = draft.sessions.find(session => session.id === id);
          if (row) Object.assign(row, values, response, {id});
          draft.sessions = sortSessions(draft.sessions);
        });
        return true;
      } catch (error) {
        get().showNotice('会话设置保存失败：' + humanizeError(error).message);
        return false;
      }
    },
    async archiveSession(id, archived = true) {
      try {
        await api.archiveSession(id, archived);
        if (archived) {
          snapshots.delete(id);
          if (get().ui.splitCompareSessionId === id) get().setUi({ splitCompareSessionId: null });
        }
        await get().loadSessions();
        broadcastSessionsChanged();
        if (archived && get().sessionId === id) {
          const next = get().sessions.find((session) => !session.archived);
          if (next) await get().activate(next.id);
          else get().startNewSession();
        }
        if (archived) {
          get().showNotice('已归档对话', {
            label: '撤销',
            onAction: () => { void get().archiveSession(id, false); }
          });
        }
        return true;
      } catch (error) {
        get().showNotice('归档失败：' + humanizeError(error).message);
        return false;
      }
    },
    /** 彻底删除会话（事件、检查点、计划一起清）；归档只是藏起来，列表会越积越多。 */
    async deleteSession(id) {
      try {
        await api.deleteSession(id);
        snapshots.delete(id);
        // 会话没了，它的草稿正文与附件副本也不再需要
        dropDraft(localStore, id);
        dropDraft(safeSessionStorage(), 'compare:' + id);
        if (get().ui.splitCompareSessionId === id) get().setUi({ splitCompareSessionId: null });
        dropDraftSnapshot(localStore, id);
        // 先本地摘掉这一行：后端的清理是异步的，紧接着的列表可能还带着它
        set((draft) => { draft.sessions = (draft.sessions || []).filter((session) => session.id !== id); });
        // 主任务没了，挂在它下面的侧边对话也一起清掉（它们不会出现在列表里，留着就成了孤儿）
        const orphans = (get().sideChats.items || []).filter((item) => item.parentId === id);
        if (orphans.length) {
          set((draft) => {
            draft.sideChats.items = draft.sideChats.items.filter((item) => item.parentId !== id);
            draft.sideChats.activeId = sideChatsFor(draft.sideChats, {
              sessionId: draft.sessionId, workspace: draft.workspace
            }).activeId;
          });
          writeSideChats(get().sideChats);
      orphans.forEach((item) => { dropDraft(localStore, item.id); dropDraftSnapshot(localStore, item.id); api.deleteSession(item.id).catch(() => {}); });
        }
        get().showNotice('已删除对话');
        broadcastSessionsChanged();
        const list = await get().loadSessions();
        if (get().sessionId !== id) return true;
        const next = list.find(session => session.id !== id && !session.archived && !session.isBlank)
          || list.find(session => session.id !== id && !session.archived);
        if (next) await get().activate(next.id);
        else get().startNewSession();
        return true;
      } catch (error) {
        get().showNotice('删除失败：' + humanizeError(error).message);
        return false;
      }
    },
  };
}
