import type { ApiClient, BrowserTabItem } from '../api.js';
import type {
  ApiResults,
  BrowserActionEvent,
  BrowserHandoff,
  BrowserLane,
  BrowserStatus,
  ConflictPolicy,
  CostBudgetUpdateRequest,
  ExecutionMode,
  GlobalPendingApproval,
  GlobalPendingQuestion,
  PendingInteractionsSnapshot,
  SettingsWithBudget,
  UniversalFileResponse,
  WorkspaceConflictInfo,
} from './api.js';
import type * as S from './server.js';
import type { ProjectSummary, SessionSummary, ChangeFile } from './core.js';
import type { ReducerState, PlanItem, RunUsage, Notice, NoticeTone } from './thread.js';
export type SoundVolumeLevel = 'gentle' | 'standard' | 'crisp';
export type FloatingAlertMode = 'background' | 'always' | 'off';
export type ComposerSendKey = 'enter' | 'mod-enter';
export interface AlertPreferences {
  soundEnabled: boolean;
  soundVolume: SoundVolumeLevel;
  soundBackgroundOnly: boolean;
  soundOnDone: boolean;
  soundOnApproval: boolean;
  soundOnQuestion: boolean;
  soundOnError: boolean;
  floatingMode: FloatingAlertMode;
  taskbarAttention: boolean;
  desktopNotifyOnBackground: boolean;
  dndUntil: number | null;
  keepAwake: boolean;
  minimizeToTray: boolean;
  globalShortcut: string;
  sendKey: ComposerSendKey;
}
import type { CommandLog, QueueEntry, RequestReport, ContextStatus } from './runtime.js';
import type { DraftAttachment, BuiltinCommand, SkillCommand } from './input.js';
import type { SideChatTab, SideChatsState } from './content.js';
import type { DraftSession, RefreshOptions } from './sync.js';
import type { BackgroundConfig } from '../lib/background.js';
import type { EventEnvelope } from './events.js';
export interface MirrorState {
  mode: 'idle' | 'live' | 'closed';
  url: string;
  headless: boolean;
  paused: boolean;
  agentControlled: boolean;
  controlStatus: string;
  pageOverlay?: boolean;
  backendMode?: string;
  activeLane: string;
  lanes: BrowserLane[];
  handoffs: BrowserHandoff[];
  lastAction: BrowserActionEvent | null;
  tabs?: BrowserTabItem[];
  activeTabId?: string;
  evidenceCount: number;
  evidenceVersion: number;
  canGoBack?: boolean;
  canGoForward?: boolean;
  loading?: boolean;
  title?: string;
}
/** 正在编辑的排队消息：用内容指纹而不是下标定位，刷新/重排后不会改到别的消息。 */ export interface QueueEditTarget {
  index: number;
  key: string;
}
export interface ComposerDraftRollback {
  html?: string;
  text: string;
  attachments?: DraftAttachment[];
}
export interface HydrateMessageDraftOptions { text: string; attachments?: DraftAttachment[]; merge?: boolean; preserveAttachments?: boolean; executionMode?: ExecutionMode }
export interface ComposerBridge {
  setText(text: string): void;
  replaceText?(text: string): void;
  getText(): string;
  getDraft?(): {
    text: string;
    imagePositions: number[];
  };
  attachmentIds?(): string[];
  insertAttachments?: ReturnType<
    typeof import('../lib/composer-input.js').createComposerInput
  >['insertAttachments'];
  appendText(text: string): void;
  focus(): void;
  clearIfMatching?(expectedText?: string): boolean;
  restoreDraftSnapshot?(snapshot: ComposerDraftRollback): void;
  hydrateMessageDraft?(options: HydrateMessageDraftOptions): void;
  prepareReload?(): {
    ok: boolean;
    reason?: string;
  };
  insertMention?(path: string): void;
  openContext?(): void;
  submit?(): Promise<void> | void;
  editMessage?(sequence: number, text: string): void;
  cancelEdit?(): void;
}
export interface ConfirmDialog {
  title: string;
  message: string;
  confirmText?: string;
  danger?: boolean;
  onConfirm?: () => unknown;
  onCancel?: () => unknown;
}
export interface CheckpointDialog {
  sequence?: number;
  loading?: boolean;
  applying?: boolean;
  error?: string;
  info?: S.CheckpointControllerPreview | null;
}
export interface SandboxModalState {
  source: string;
  title: string;
  fileName?: string;
  centerSvg?: boolean;
}
export interface WorkspaceConflictDialog {
  conflict: WorkspaceConflictInfo;
  text: string;
  attachments?: DraftAttachment[];
  imagePositions?: number[];
  rollback?: ComposerDraftRollback;
}
export type ThreadDensity = 'normal' | 'thinking' | 'verbose';
export type NextStepSuggestionMode = 'auto' | 'on' | 'off';
export interface UiState {
  exportCopy?: string | null;
  notice: Notice | null;
  noticeTimer: number | null;
  refreshing: boolean;
  syncError: string;
  unauthorized: string;
  lastSyncedAt: number;
  filesRevision: number;
  themeMode: string;
  accent: string;
  background: BackgroundConfig;
  sidebarOpen: boolean;
  inspectorOpen: boolean;
  inspectorTab: string;
  ideasOpen?: boolean;
  ideaSeed?: { text: string } | null;
  reviewExpanded: boolean;
  filters: string;
  settingsSection: string;
  settingsOpen: boolean;
  paletteOpen: boolean;
  picker: {
    title?: string;
    onPick?: (path: string) => unknown;
  } | null;
  projectEditor: {
    id: string | null;
    name?: string;
    folders?: string[];
  } | null;
  skillsInstall: object | null;
  checkpointDialog: CheckpointDialog | null;
  confirm: ConfirmDialog | null;
  workspaceConflict?: WorkspaceConflictDialog | null;
  sandboxModal?: SandboxModalState | null;
  agentsDockOpen: boolean;
  queueCollapsed: boolean;
  queueEdit: QueueEditTarget | null;
  draftFiles: DraftAttachment[];
  connection: {
    status: string;
    text: string;
  };
  bottomSignal: number;
  attentionKind: string;
  browserDot: boolean;
  mirror: MirrorState;
  changeView: string | null;
  reviewRunId: string | null;
  previewPath: string;
  previewEdit?: boolean;
  browserStatus: BrowserStatus | null;
  usageDays: number;
  mobileConnectionOpen?: boolean;
  notificationsOpen?: boolean;
  recurringOpen?: boolean;
  resultsOpen?: boolean;
  schedulesOpen?: boolean;
  searchOpen?: boolean;
  shortcutsOpen?: boolean;
  composerEnabled?: boolean;
  resultUnread?: number;
  resultTarget?: string | null;
  scheduleTarget?: string | null;
  scheduleDraft?: string | null;
  scheduleRepeat?: boolean;
  navigationTarget?: {
    sessionId: string;
    sequence: number;
    blockId?: string | null;
    around?: boolean;
  } | null;
  changeCount?: number;
  /** 执行模式：act 允许修改文件与运行命令，plan 为只读分析/规划模式。 */ executionMode: ExecutionMode;
  /** 按轮覆盖的模型推理力度（'' 表示跟随默认，可选 low/medium/high/max/off）。 */ reasoningEffort?: string;
  /** 是否始终高亮显示每轮用量与缓存条；默认关闭，悬停或展开时仍可查看。 */ showTurnStats?: boolean;
  /** 是否显示结果下方的「检查记录」折叠卡；默认隐藏，可在设置的外观里打开。 */ showChecksSummary?: boolean;
  /** 是否显示右下角桌面伙伴（Doro）；新用户默认关闭，可在设置的外观里按需开启。 */ showPet?: boolean;
  /** 是否在输入区上方显示假设账本调试条；默认关闭。 */ showHypotheses?: boolean;
  /** 文件工作台要聚焦的工作区文件 id；不改文件本身，只影响面板选中项。 */ workbenchFileId?:
    | string
    | null;
  /** 是否处于 Antigravity + JetBrains 风格 AI-Native IDE 双视角工作台模式。 */ ideMode?: boolean;
  /** IDE 模式右侧 Agent 面板是否展开（默认 true）。 */ ideAgentOpen?: boolean;
  /** IDE 模式右侧 Agent 顶栏历史会话浮层是否展开（默认 false）。 */ ideAgentHistoryOpen?: boolean;
  /** 跨工作区多代理编排总览（Agent Manager）弹窗开关。 */ agentManagerOpen?: boolean;
  /** 双会话分屏对照时的右侧会话 ID（null 表示未分屏）。 */ splitCompareSessionId?: string | null;
  /** 项目外随手会话（Scratch Session）结束整理/导出/转项目弹窗开关。 */ scratchModalOpen?: boolean;
  /** 工作台布局：coding（默认编码工作台）或 knowledge（隐藏 Git/IDE/命令，聚焦对话、文档与产物）。 */ workbenchLayout?:
    | 'coding'
    | 'knowledge';
  /** 对话过程信息疏密档位：normal（收起步骤与思考）、thinking（展开思考笔记）、verbose（展开思考与每一步工具）。 */ threadDensity?: ThreadDensity;
  /** 空输入框下一步灰色建议模式：auto（官方模型开启，通用/本机模型关闭）、on（始终开启）、off（关闭）。 */ nextStepSuggestionMode?: NextStepSuggestionMode;
  /** 双击 Esc 打开的消息回退菜单开关。 */ rewindMenuOpen?: boolean;
  /** 从变更审阅跳转开侧栏文件预览时记住来源页签（如 'changes'），方便一键返回。 */ returnInspectorTab?:
    | string
    | null;
  /** 侧栏子代理控制台当前选中的子代理 ID。 */ selectedSubagentId?:
    | string
    | null;
}
/** 命令面板也接受历史版本的 id 字段。 */ export type CommandTask =
  Partial<S.CommandTaskManagerTask> & { id?: string };
export interface StoreData extends Omit<ReducerState, 'ui'> {
  sessionId: string | null;
  sessionEpoch: number;
  ready: boolean;
  sessionLoading: boolean;
  /** 会话级沙箱/权限模式是否已按当前会话拉回（异步竞态防线，未就绪时不得据此自动放行）。 */
  sessionSettingsLoading: boolean;
  sessionSettingsSessionId: string | null;
  draftSession: DraftSession | null;
  historyRevision: number | null;
  sessionTitle: string;
  workspace: string;
  sessions: SessionSummary[];
  projects: ProjectSummary[];
  currentProjectId: string | null;
  inputHistory: string[];
  inputHistoryIndex: number;
  inputHistoryDraft: string;
  sideChats: SideChatsState;
  sideQuote: {
    id: string;
    text: string;
    nonce: number;
    quote?: boolean;
  } | null;
  sideDrafts?: Record<string, string>;
  runId: string | null;
  lastRunId: string | null;
  running: boolean;
  cancelling: boolean;
  pausing: boolean;
  steering: boolean;
  queueBusy: boolean;
  queueRevision: string | null;
  runStartedAt: number;
  lastEventAt: number;
  modelRetryUntil: number;
  modelRetry: import('./thread.js').ModelRetryInfo | null;
  runUsage: RunUsage | null;
  requestReports: RequestReport[];
  latestContextReport: RequestReport | null;
  liveOutputTokens: number;
  lastOutcome: string;
  queueHeld: boolean;
  queueWaitingReason: string;
  queueHolding: boolean;
  queueTakingBack: boolean;
  turnRuns: string[];
  changedFiles: ChangeFile[];
  contextStatus: ContextStatus | null;
  compactingContext: boolean;
  queueEntries: QueueEntry[];
  taskDirty: boolean;
  taskBusy: boolean;
  taskDraftRevision: number;
  planItems: PlanItem[];
  skills: (S.SkillsControllerSkillPayload & { id?: string })[];
  skillsMeta: {
    projectRoot: string;
    userRoot: string;
    invalid: S.SkillProblem[];
  };
  agentProfiles: S.AgentProfilesControllerProfilePayload[];
  agentProfilesMeta: {
    projectRoot: string;
    userRoot: string;
    invalid: S.AgentProfilesControllerProblemPayload[];
  };
  pendingMemoryDrafts: number;
  quickCommands: (BuiltinCommand | SkillCommand)[];
  modelOptions: string[];
  remoteModels: string[];
  settingsData: SettingsWithBudget | null;
  modelSave: {
    busy: boolean;
    message: string;
    error: boolean;
  };
  notifyEnabled: boolean;
  alertPrefs: AlertPreferences;
  desktopFocused: boolean | null;
  globalPendingApprovals: GlobalPendingApproval[];
  globalPendingQuestions: GlobalPendingQuestion[];
  permissionMode: string;
  completionChecks: boolean;
  planApprovalBeforeEdit: boolean;
  sandboxEnabled: boolean;
  sandboxMode: string;
  // 会话级覆盖：null 表示「跟随全局」，也代表切会话后尚未拉回（界面按全局档位展示）。
  sessionSandboxMode: string | null;
  sessionSandboxSource: string | null;
  sessionPermissionMode: string | null;
  sessionPermissionSource: string | null;
  sandboxStatus: string;
  usageData: S.UsageServiceUsageReport | null;
  fileIndex: {
    key?: string;
    items: string[];
    sessionId: string | null;
    loading: boolean;
  };
  commandTasks: CommandTask[];
  commandTasksError: string;
  commandDetail: CommandTask | null;
  commandLog: CommandLog | null;
  commandLogError: string;
  commandLogTaskId: string | null;
  capabilities: S.CapabilitiesControllerCapabilitiesResponse | null;
  capabilitiesState: string;
  /** 当前会话的验证结论；输入框上方的结论条读它。null 表示还没加载。 */ validation: S.DiagnosticsControllerValidationView | null;
  /** 本会话是否已经跑过至少一轮：没跑过时不显示「未验证」，避免把空状态说成没有证据。 */ hasRun: boolean;
  changeReport: S.ChangeServiceChangeReport | null;
  changesState: string;
  rolledBackRuns: Record<string, boolean>;
  runChanges: S.ChangeServiceRunChangeReport | null;
  composerApi: ComposerBridge | null;
  ui: UiState;
  _previewRequest?: number;
  _previewData?: UniversalFileResponse | null;
  _previewLoading?: boolean;
  _previewLine?: number | null;
  _changesRequest?: number;
  _reconnectAttempt?: number;
  _editTarget?: number | null;
}
type StrictOptions = { strict?: boolean };
type ForceOptions = { force?: boolean };
export interface StoreActions {
  refreshWorkbench(options?: RefreshOptions): Promise<boolean>;
  reloadWorkbench(): Promise<boolean>;
  showNotice(
    text: string,
    action?: {
      label?: string;
      onAction?: () => unknown;
      durationMs?: number;
      tone?: NoticeTone;
    },
  ): void;
  hideNotice(): void;
  pauseNotice(): void;
  resumeNotice(): void;
  runNoticeAction(): void;
  setTheme(mode: string): void;
  setAccent(accent: string): void;
  loadBackground(): Promise<BackgroundConfig | null>;
  updateBackground(
    patch: Partial<
      Pick<
        BackgroundConfig,
        'mode' | 'presetId' | 'scope' | 'opacity' | 'blur' | 'recommendedAccent'
      >
    >,
    options?: { persist?: boolean },
  ): Promise<boolean>;
  uploadBackground(
    file: File,
  ): Promise<{ ok: boolean; error?: string; config?: BackgroundConfig }>;
  resetBackground(): Promise<boolean>;
  setShowTurnStats(show: boolean): void;
  setShowChecksSummary(show: boolean): void;
  setShowPet(show: boolean): void;
  setShowHypotheses(show: boolean): void;
  setThreadDensity(density: ThreadDensity): void;
  cycleThreadDensity(): ThreadDensity;
  setNextStepSuggestionMode(mode: NextStepSuggestionMode): void;
  toggleNotify(): Promise<void>;
  setUi(patch: Partial<UiState> | ((ui: UiState) => Partial<UiState>)): void;
  setFilters(value: string): void;
  init(): Promise<void>;
  loadProjects(options?: StrictOptions): Promise<void>;
  loadSessions(options?: StrictOptions): Promise<SessionSummary[]>;
  startNewSession(options?: Partial<DraftSession>): null;
  ensureSession(): Promise<string | null>;
  activate(id: string, options?: { compareWith?: string | null }): Promise<boolean>;
  loadHistory(): Promise<boolean>;
  loadHistoryAround(sequence: number): Promise<boolean>;
  returnToLatest(): Promise<boolean>;
  prefetchEarlier(): Promise<boolean>;
  applyEarlierPage(): boolean;
  loadEarlier(): Promise<boolean>;
  requestEarlierHistory(options?: ForceOptions): Promise<boolean>;
  loadLater(): Promise<boolean>;
  requestLaterHistory(options?: ForceOptions): Promise<boolean>;
  /** 补回锚点历史期间停泊的实时事件（回到最新后调用）。 */
  flushParkedEvents(): void;
  connectSse(id: string, cursor: number): void;
  scheduleReconnect(id: string): void;
  handleEvent(event: EventEnvelope): void;
  flushEvents(): void;
  settleEvent(event: EventEnvelope, after: StoreState): void;
  registerComposer(bridge: ComposerBridge | null): void;
  modelReady(): boolean;
  submitInput(
    text: string,
    attachments?: DraftAttachment[],
    imagePositions?: number[],
    options?: {
      conflictPolicy?: ConflictPolicy;
      mode?: ExecutionMode;
      rollback?: ComposerDraftRollback;
    },
  ): Promise<boolean>;
  steer(text: string, attachments?: DraftAttachment[]): Promise<boolean>;
  pauseRun(): Promise<void>;
  cancelRun(): Promise<void>;
  continueRun(): Promise<boolean>;
  resendMessage(sequence: number, text: string, attachments?: DraftAttachment[], imagePositions?: number[]): Promise<boolean>;
  resolveApproval(
    id: string,
    approved: boolean,
    sessionId?: string,
    reason?: string,
    trustScope?: 'once' | 'session_domain' | 'always_domain' | 'always_hook',
  ): Promise<boolean>;
  resolveApprovalWithTrust(
    id: string,
    approved: boolean,
    trust: {
      action: string;
      server: string;
      tool?: string;
      configHash?: string;
      toolHash?: string;
    },
  ): Promise<void>;
  resolveApprovalWithRule(callId: string, rule: string): Promise<void>;
  answerQuestion(callId: string, choice: string, sessionId?: string): Promise<boolean>;
  updateAlertPrefs(patch: Partial<AlertPreferences>): void;
  setDesktopFocused(focused: boolean): void;
  syncPendingInteractions(snapshot?: PendingInteractionsSnapshot | null): void;
  connectGlobalInteractions(): void;
  refreshCommandPolling(): void;
  loadPlan(options?: StrictOptions): Promise<void>;
  loadQueue(options?: StrictOptions): Promise<void>;
  mutateQueue(
    operation: (id: string, revision: string | null) => Promise<unknown>,
    failure: string,
  ): Promise<boolean>;
  steerQueueItem(index: number): Promise<boolean>;
  saveQueueItem(
    target: QueueEditTarget,
    text: string,
    requirements?: {
      constraints: string[];
      acceptance: string[];
    },
  ): Promise<boolean>;
  removeQueueItem(index: number): Promise<boolean>;
  moveQueueItem(from: number, to: number): Promise<boolean>;
  setQueueHeld(held: boolean): Promise<boolean>;
  takeBackQueueItem(index: number): Promise<boolean>;
  loadTask(options?: StrictOptions): Promise<void>;
  saveTask(constraints: string[], acceptance: S.TaskControlServiceAcceptance[]): Promise<void>;
  refreshContext(options?: StrictOptions): Promise<void>;
  ensureMirror(): void;
  handleMirrorEvent(kind: string, rawData: string): void;
  setMirrorStreamActive(active: boolean): void;
  compactContext(focus?: string): Promise<boolean>;
  openCheckpoint(sequence: number): Promise<void>;
  restoreCheckpoint(
    sequence: number,
    mode: string,
    revision: number,
    force?: boolean,
  ): Promise<void>;
  undoRestoreCheckpoint(token?: string): Promise<void>;
  forkCheckpoint(sequence: number, revision: number): Promise<void>;
  summarizeFromCheckpoint(sequence: number, revision?: number, focus?: string): Promise<boolean>;
  currentProject(): ProjectSummary | null;
  createSideChat(options?: ForceOptions): Promise<SideChatTab | null>;
  selectSideChat(id: string): void;
  closeSideChat(id: string): Promise<boolean>;
  setSideDraft(id: string, value: string | ((text: string) => string)): void;
  toggleSideChatPane(): void;
  askSideChat(text: string, quote?: boolean): Promise<void>;
  takeSideQuote(id: string): string | null;
  switchWorkspace(workspace: string, options?: { throwOnError?: boolean }): Promise<void>;
  openWorktree(branch?: string, includeUncommitted?: boolean): Promise<void>;
  handoffWorktree(options?: {
    threeWay?: boolean;
    allowConflicts?: boolean;
    cleanup?: boolean;
    deleteBranch?: boolean;
    verifyAfterHandoff?: boolean;
  }): Promise<void>;
  loadChanges(options?: StrictOptions): Promise<void>;
  restoreChanges(
    paths: string[] | null,
    all?: boolean,
  ): Promise<ApiResults['restoreChanges'] | null>;
  rollbackRun(id: string): Promise<void>;
  createBranch(name: string): Promise<{
    ok: boolean;
    error?: string;
  }>;
  openPreview(path: string, line?: number | null): Promise<void>;
  openVirtualPreview(options: {
    source: string;
    title?: string;
    fileName?: string;
    centerSvg?: boolean;
  }): void;
  loadCommandTasks(): Promise<void>;
  loadCommandLog(task: CommandTask): Promise<void>;
  stopCommand(task: CommandTask): Promise<void>;
  renameSession(title: string, id?: string | null): Promise<boolean>;
  updateSessionPreferences(
    id: string,
    values: {
      pinned?: boolean;
      unread?: boolean;
    },
  ): Promise<boolean>;
  archiveSession(id: string, archived?: boolean): Promise<boolean>;
  deleteSession(id: string): Promise<boolean>;
  regenerate(): Promise<void>;
  askConfirm(options: ConfirmDialog): Promise<boolean>;
  loadSettings(): Promise<void>;
  savePermissionMode(mode: string): Promise<void>;
  saveCompletionChecks(enabled: boolean): Promise<boolean>;
  savePlanApproval(enabled: boolean): Promise<boolean>;
  saveSandboxEnabled(enabled: boolean): Promise<boolean>;
  saveSandboxMode(mode: string): Promise<boolean>;
  loadSessionSandboxMode(): Promise<void>;
  /** 标记会话级沙箱/权限模式开始拉取（切会话后到拉回前禁止据此自动放行）。 */
  beginSessionModeLoad(sessionId: string): void;
  finishSessionModeLoad(sessionId: string): void;
  saveSessionSandboxMode(mode: string | null): Promise<boolean>;
  loadSessionPermissionMode(): Promise<void>;
  saveSessionPermissionMode(mode: string | null): Promise<boolean>;
  saveBudgetSettings(body: CostBudgetUpdateRequest): Promise<boolean>;
  clearModelKey(): Promise<boolean>;
  resetModelFeedback(): void;
  saveModel(
    body: Parameters<ApiClient['saveModel']>[0],
    options?: { clearKey?: boolean },
  ): Promise<boolean>;
  probeModels(body: Parameters<ApiClient['probeModels']>[0]): ReturnType<ApiClient['probeModels']>;
  loadSkills(): Promise<void>;
  refreshMemoryDraftCount(workspace?: string): Promise<void>;
  loadCapabilities(): Promise<ApiResults['capabilities'] | null>;
  loadAgentProfiles(): Promise<void>;
  loadValidation(): Promise<void>;
  loadBrowserStatus(): Promise<BrowserStatus | null>;
  selectBrowserLane(browserSessionId: string): Promise<boolean>;
  resumeBrowserHandoff(browserSessionId?: string, note?: string): Promise<boolean>;
  cancelBrowserHandoff(browserSessionId?: string, reason?: string): Promise<boolean>;
  stopBrowserControl(browserSessionId?: string): Promise<boolean>;
  refreshActiveRun(): Promise<void>;
  setUnauthorized(message: string): void;
  clearUnauthorized(): void;
}
export type StoreState = StoreData & StoreActions;
