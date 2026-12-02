import type { StoreContext, StoreSlice } from './context.js';
import type { StoreState, MirrorState } from '../types/store.js';
import type { ThreadState, PlanItem, RunUsage } from '../types/thread.js';
import type * as S from '../types/server.js';
import { api } from '../api.js';
import { initialThread } from '../thread-reducer.js';
import { errorInfo } from '../lib/errors.js';
import { loadInputHistory } from '../lib/input-history.js';
import { DRAFT_STORAGE as localStore, readDraft, writeDraft, dropDraft, dropDraftSnapshot } from '../lib/drafts.js';
import { normalizePermission } from '../lib/permission.js';
import { sortSessions } from '../lib/project/sessions.js';
import { NOTE_COUNT_LIMIT, createDraftNote, noteContentError, readDraftNotes, uploadDraftNotes, writeDraftNotes } from '../lib/notes.js';
import { sideChatsFor, writeSideChats } from '../lib/side-chat.js';

const MAX_SESSION_SNAPSHOTS = 12;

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
  planItems: PlanItem[];
  validation: S.DiagnosticsControllerValidationView | null;
}

function saveDraftNotes(notes: Parameters<typeof writeDraftNotes>[1]) { writeDraftNotes(localStore, notes); }
interface SessionConnections {
  closeStreams: () => void;
  connectMirror: () => void;
  connectCommandTasks: () => void;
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
  draft.pendingArbitrations = {};
  draft.agents = {};
  draft.running = false;
  draft.cancelling = false;
  draft.runStartedAt = 0;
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
  if (typeof window.matchMedia === 'function' && window.matchMedia('(max-width: 960px)').matches) draft.ui.sidebarOpen = false;
  draft.ui.draftFiles = [];
  draft.ui.checkpointDialog = null;
  draft.ui.changeView = null;
  draft.ui.reviewRunId = null;
  draft.changeReport = null;
  draft.changesState = '';
  draft.runChanges = null;
  draft.commandTasks = [];
  draft.commandDetail = null;
  draft.commandLog = null;
  draft.commandLogTaskId = null;
  // 想法属于具体会话：切走时先清空，等目标会话加载回来，避免串台
  draft.notes = [];
  draft.notesState = 'idle';
  draft.noteSeed = null;
  draft.noteFocus = null;
  draft.notesError = '';
  draft.notesSaving = '';
  // 能力清单按会话/工作区解析：切走后不能拿上一会话的 MCP 运行状态展示审批按钮
  draft.capabilities = null;
  draft.capabilitiesState = '';
}

/** 会话生命周期拥有列表请求和创建请求；连接由调用方提供，避免反向依赖全局 store。 */
export function createSessionActions({ set, get }: StoreContext, { closeStreams, connectMirror, connectCommandTasks }: SessionConnections): StoreSlice<'loadProjects' | 'loadSessions' | 'loadNotes' | 'addNote' | 'openNoteFromSelection' | 'focusNote' | 'editNote' | 'removeNote' | 'setNoteStatus' | 'promoteNote' | 'startNewSession' | 'ensureSession' | 'activate' | 'renameSession' | 'updateSessionPreferences' | 'archiveSession' | 'deleteSession'> {
  let activationSequence = 0;
  let sessionCreation: { epoch: number; promise: Promise<string> } | null = null;
  let projectLoadSequence = 0;
  let sessionLoadSequence = 0;
  let notesLoadSequence = 0;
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
      planItems: structuredClone(state.planItems || []),
      validation: state.validation ? structuredClone(state.validation) : null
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
      const request = ++projectLoadSequence;
      try {
        const projects = await api.projects();
        if (!Array.isArray(projects)) throw new Error('项目数据格式无效');
        if (request === projectLoadSequence) set((draft) => { draft.projects = projects; });
      } catch (error) {
        const message = errorInfo(error).message || '读取项目列表失败';
        if (request === projectLoadSequence) {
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
      const request = ++sessionLoadSequence;
      try {
        // 后端 SessionResponse 的字段是 sessionId，而界面（侧栏、启动恢复等）统一按 id 读取，
        // 这里归一化补上 id 别名，避免到处取到 undefined 后把 "undefined" 当会话 ID 发给后端。
        //
        // 侧边对话由后端过滤，不进主列表；旧版本建的侧边会话没有父会话标记，
        // 这里按本地标签再兜一道，免得升级后侧栏里多出一条「未分组」的重复项。
        const sideIds = new Set((get().sideChats?.items || []).map((item) => item.id));
        const raw = await api.sessions();
        if (!Array.isArray(raw)) throw new Error('任务数据格式无效');
        const sessions = sortSessions(raw
          .map((session) => ({ ...session, id: session.sessionId || session.id }))
          .filter((session) => !sideIds.has(session.id)));
        if (request === sessionLoadSequence) set((draft) => {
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
        const message = errorInfo(error).message || '读取会话列表失败';
        if (request === sessionLoadSequence) {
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
     * 读取当前会话的想法。还没有会话记录时读本机草稿，失败只停在面板里，不影响对话。
     */
    async loadNotes() {
      const sessionId = get().sessionId;
      const sessionEpoch = get().sessionEpoch;
      const request = ++notesLoadSequence;
      if (!sessionId) {
        set((draft) => {
        draft.notes = readDraftNotes(localStore);
          draft.notesState = 'ready';
          draft.notesError = '';
        });
        return;
      }
      set((draft) => { draft.notesState = 'loading'; });
      try {
        const notes = await api.notes(sessionId);
        if (request !== notesLoadSequence || get().sessionId !== sessionId || get().sessionEpoch !== sessionEpoch) return;
        set((draft) => {
          draft.notes = Array.isArray(notes) ? notes : [];
          draft.notesState = 'ready';
          draft.notesError = '';
        });
      } catch (error) {
        if (request !== notesLoadSequence || get().sessionId !== sessionId || get().sessionEpoch !== sessionEpoch) return;
        set((draft) => {
          draft.notesState = 'error';
          draft.notesError = errorInfo(error).message || '读取想法失败，请重试。';
        });
      }
    },

    /** 保存想法：只写想法列表，不发消息、不进队列；还没建会话时先存在本机。 */
    /** 选中文字「保存为想法」：预填内容与来源，打开当前会话的想法面板，不直接落库。 */
    openNoteFromSelection(selection) {
      set((draft) => {
        draft.noteSeed = selection && selection.text ? selection : null;
        draft.notesError = '';
      });
    },

    /** 搜索结果点击后定位到某条想法：切换会话由调用方负责，这里只记目标。 */
    focusNote(noteId) {
      set((draft) => { draft.noteFocus = noteId; });
    },

    async addNote(content, source) {
      const sessionId = get().sessionId;
      if (!sessionId) {
        const invalid = noteContentError(content);
        if (invalid) {
          set((draft) => { draft.notesError = invalid; });
          return false;
        }
        if (get().notes.length >= NOTE_COUNT_LIMIT) {
          set((draft) => { draft.notesError = `每个对话最多 ${NOTE_COUNT_LIMIT} 条想法，请先删除一些`; });
          return false;
        }
        const note = createDraftNote(content);
        if (!note) {
          set((draft) => { draft.notesError = '想法内容无法保存，请重试。'; });
          return false;
        }
        const next = [note, ...get().notes];
        saveDraftNotes(next);
        set((draft) => {
          draft.notes = next;
          draft.notesState = 'ready';
          draft.notesError = '';
        });
        return true;
      }
      set((draft) => { draft.notesSaving = 'create'; draft.notesError = ''; });
      try {
        const note = await api.createNote(sessionId, content, source);
        if (!note || typeof note.id !== 'string') throw new Error('服务端没有返回想法内容，请重试。');
        if (get().sessionId === sessionId) {
          set((draft) => {
            draft.notes = [note, ...draft.notes];
            draft.notesState = 'ready';
          });
        }
        return true;
      } catch (error) {
        if (get().sessionId === sessionId) {
          set((draft) => { draft.notesError = errorInfo(error).message || '保存想法失败，请重试。'; });
        }
        return false;
      } finally {
        if (get().sessionId === sessionId) set((draft) => { draft.notesSaving = ''; });
      }
    },

    /** 修改想法：原想法保留在服务端，只是内容更新；不会把它带进输入框。没建会话时改本机草稿。 */
    async editNote(id, content) {
      const sessionId = get().sessionId;
      if (!sessionId) {
        const invalid = noteContentError(content);
        if (invalid) {
          set((draft) => { draft.notesError = invalid; });
          return false;
        }
        if (!get().notes.some((note) => note.id === id)) {
          set((draft) => { draft.notesError = '想法不存在或已删除'; });
          return false;
        }
        const next = get().notes.map((note) => note.id === id
          ? { ...note, content, updatedAt: new Date().toISOString() }
          : note);
        saveDraftNotes(next);
        set((draft) => { draft.notes = next; draft.notesError = ''; });
        return true;
      }
      set((draft) => { draft.notesSaving = id; draft.notesError = ''; });
      try {
        const note = await api.updateNote(sessionId, id, content);
        if (!note || typeof note.id !== 'string') throw new Error('服务端没有返回想法内容，请重试。');
        if (get().sessionId === sessionId) {
          set((draft) => {
            draft.notes = draft.notes.map((item) => item.id === id ? note : item);
          });
        }
        return true;
      } catch (error) {
        if (get().sessionId === sessionId) {
          set((draft) => { draft.notesError = errorInfo(error).message || '修改想法失败，请重试。'; });
        }
        return false;
      } finally {
        if (get().sessionId === sessionId) set((draft) => { draft.notesSaving = ''; });
      }
    },

    /** 删除想法：服务端删除成功后才从列表移除，刷新不会让它回来；草稿直接删本机记录。 */
    async removeNote(id) {
      const sessionId = get().sessionId;
      if (!sessionId) {
        const next = get().notes.filter((note) => note.id !== id);
        saveDraftNotes(next);
        set((draft) => { draft.notes = next; draft.notesError = ''; });
        return true;
      }
      set((draft) => { draft.notesSaving = id; draft.notesError = ''; });
      try {
        await api.deleteNote(sessionId, id);
        if (get().sessionId === sessionId) {
          set((draft) => { draft.notes = draft.notes.filter((item) => item.id !== id); });
        }
        return true;
      } catch (error) {
        if (get().sessionId === sessionId) {
          set((draft) => { draft.notesError = errorInfo(error).message || '删除想法失败，请重试。'; });
        }
        return false;
      } finally {
        if (get().sessionId === sessionId) set((draft) => { draft.notesSaving = ''; });
      }
    },

    /**
     * 改想法状态：收件箱 / 已安排 / 已完成 / 已放弃。
     *
     * <p>状态是用户自己的安排，不会因此发送任何消息；还没建会话时只改本机草稿。
     */
    async setNoteStatus(id, status) {
      const sessionId = get().sessionId;
      if (!sessionId) {
        const next = get().notes.map((note) => note.id === id ? { ...note, status } : note);
        saveDraftNotes(next);
        set((draft) => { draft.notes = next; draft.notesError = ''; });
        return true;
      }
      set((draft) => { draft.notesSaving = id; draft.notesError = ''; });
      try {
        const note = await api.noteStatus(sessionId, id, { status });
        if (!note || typeof note.id !== 'string') throw new Error('服务端没有返回想法内容，请重试。');
        if (get().sessionId === sessionId) {
          set((draft) => { draft.notes = draft.notes.map((item) => item.id === id ? note : item); });
        }
        return true;
      } catch (error) {
        if (get().sessionId === sessionId) {
          set((draft) => { draft.notesError = errorInfo(error).message || '修改想法状态失败，请重试。'; });
        }
        return false;
      } finally {
        if (get().sessionId === sessionId) set((draft) => { draft.notesSaving = ''; });
      }
    },

    /**
     * 把想法转成一段可直接提交的任务正文。
     *
     * <p>只取回文本、把状态标为已安排，**不代发消息**：提交仍然走正常输入路径，
     * 运行中就排队、空闲就开新任务，和用户自己打字完全一致。
     */
    async promoteNote(id) {
      const sessionId = get().sessionId;
      if (!sessionId) {
        set((draft) => { draft.notesError = '这个想法还没有归属的对话，发出第一条消息后可以转为任务。'; });
        return null;
      }
      set((draft) => { draft.notesSaving = id; draft.notesError = ''; });
      try {
        const promotion = await api.promoteNote(sessionId, id, get().running ? 'queue' : 'session');
        if (!promotion || !promotion.text) throw new Error('服务端没有返回任务正文，请重试。');
        if (get().sessionId === sessionId && promotion.note) {
          const updated = promotion.note;
          set((draft) => {
            draft.notes = draft.notes.map((item) => item.id === id ? updated : item);
          });
        }
        return promotion.text;
      } catch (error) {
        if (get().sessionId === sessionId) {
          set((draft) => { draft.notesError = errorInfo(error).message || '转为任务失败，请重试。'; });
        }
        return null;
      } finally {
        if (get().sessionId === sessionId) set((draft) => { draft.notesSaving = ''; });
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
        draft.ui.reviewExpanded = false;
        // 新任务还没有会话，也就没有可归属的侧边对话；面板留着空态等第一条消息
        draft.sideChats.activeId = null;
      });
      // 还没开始任务时也可以先记想法：这里读回本机草稿，建成会话时再自动并入
      void get().loadNotes();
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
        const id = created?.sessionId || created?.id;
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
        writeDraft(localStore, id, readDraft(localStore, null));
        dropDraft(localStore, null);
        // 先把草稿里的想法并入这条新会话，再让列表读取服务端结果；失败时保留本地副本并提示
        const draftNotes = readDraftNotes(localStore);
        if (draftNotes.length) {
          const { remaining } = await uploadDraftNotes(draftNotes, (content) => api.createNote(id, content));
        writeDraftNotes(localStore, remaining);
          if (remaining.length) {
            get().showNotice(`有 ${remaining.length} 条想法没能并入会话，仍保存在本地草稿`);
          }
        }
        get().loadSessions();
        get().connectSse(id, 0);
        connectMirror();
        connectCommandTasks();
        get().loadPlan();
        get().loadQueue();
        get().loadTask();
        get().loadNotes();
        get().refreshContext();
        get().refreshActiveRun();
        return id;
      })();
      sessionCreation = { epoch: sessionEpoch, promise };
      try { return await promise; }
      finally { if (sessionCreation?.promise === promise) sessionCreation = null; }
    },

    async activate(sessionId) {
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
          draft.planItems = structuredClone(cached.planItems);
          draft.validation = cached.validation ? structuredClone(cached.validation) : null;
          draft.sideChats.activeId = sideChatsFor(draft.sideChats, {
            sessionId, workspace: draft.workspace
          }).activeId;
          draft.ui.bottomSignal += 1;
        } else {
          // 冷切：标为加载态，防止闪出「从一个任务开始」空态页
          draft.sessionLoading = true;
        }
      });

      const detailPromise = api.session(sessionId);
      const historyPromise = cached ? Promise.resolve(true) : get().loadHistory();
      let detail = null;
      try {
        detail = await detailPromise;
      } catch (error) {
        if (current()) {
          closeStreams();
          set((draft) => { draft.sessionLoading = false; });
          get().showNotice('读取会话失败：' + errorInfo(error).message);
        }
        return false;
      }
      if (!current()) return false;
      const unreadClear = detail?.unread
        ? get().updateSessionPreferences(sessionId, { unread: false })
        : Promise.resolve(true);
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
      const historyLoaded = await historyPromise;
      await unreadClear;
      if (!current()) return false;
      set((draft) => { draft.sessionLoading = false; });
      if (!historyLoaded) return false;
      // 历史窗口就绪后再按当前游标续订，避免事件落在重建窗口之前被覆盖；
      // 若命中缓存但远端历史版本已变，SSE stream.reset 会无缝触发重建。
      get().connectSse(sessionId, get().thread.cursor);
      await Promise.all([
        get().loadPlan(), get().loadQueue(), get().loadTask(), get().loadNotes(), get().refreshContext(),
        // 技能按工作区解析（项目级技能随仓库走），换会话后 / 菜单必须跟着换
        get().loadSkills(),
        get().refreshMemoryDraftCount(),
        // 切会话就要看到这个会话自己的结论，不能沿用上一个会话的
        get().loadValidation()
      ]);
      if (!current()) return false;
      set((draft) => {
        draft.inputHistory = loadInputHistory(localStore, sessionId);
        draft.inputHistoryIndex = -1;
        draft.inputHistoryDraft = '';
      });
      connectMirror();
      connectCommandTasks();
      get().refreshActiveRun();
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
        sessionLoadSequence++;
        set(draft => {
          const row = draft.sessions.find(session => session.id === id);
          if (row) Object.assign(row, response, {id, title: response?.title || normalized});
          if (draft.sessionId === id) draft.sessionTitle = response?.title || normalized;
        });
        return true;
      } catch (error) {
        get().showNotice('重命名失败：' + errorInfo(error).message);
        return false;
      }
    },
    async updateSessionPreferences(id, values) {
      try {
        const response = await api.sessionPreferences(id, values);
        sessionLoadSequence++;
        set(draft => {
          const row = draft.sessions.find(session => session.id === id);
          if (row) Object.assign(row, values, response, {id});
          draft.sessions = sortSessions(draft.sessions);
        });
        return true;
      } catch (error) {
        get().showNotice('会话设置保存失败：' + errorInfo(error).message);
        return false;
      }
    },
    async archiveSession(id, archived = true) {
      try {
        await api.archiveSession(id, archived);
        if (archived) snapshots.delete(id);
        await get().loadSessions();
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
        get().showNotice('归档失败：' + errorInfo(error).message);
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
        const list = await get().loadSessions();
        if (get().sessionId !== id) {
          return true;
        }
        const next = list.find(session => session.id !== id && !session.archived && !session.isBlank)
          || list.find(session => session.id !== id && !session.archived);
        if (next) {
          await get().activate(next.id);
        } else {
          // 删的是最后一个对话：回到「新任务」，别继续对着不存在的会话轮询
          get().startNewSession();
        }
        return true;
      } catch (error) {
        get().showNotice('删除失败：' + errorInfo(error).message);
        return false;
      }
    },
  };
}
