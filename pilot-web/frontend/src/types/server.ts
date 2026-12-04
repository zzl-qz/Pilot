/** 对照项目 Java record 核实的 HTTP 数据结构；运行时 JSON 和旧记录仍在各入口处理。 */

/** ApprovalRequired.java / ApprovalRequired */
export interface ApprovalRequired {
  callId: string;
  name: string;
  argsSummary: string;
  args?: Record<string, unknown> | null;
}

/** ApprovalResolved.java / ApprovalResolved */
export interface ApprovalResolved {
  callId: string;
  decision: string;
}

/** ArbitrationRequired.java / ArbitrationRequired */
export interface ArbitrationRequired {
  arbitrationId: string;
  kind: string;
  taskId: string;
  options: (string)[];
  report: string;
}

/** ArbitrationResolved.java / ArbitrationResolved */
export interface ArbitrationResolved {
  arbitrationId: string;
  choice: string;
}

/** ArtifactDiff.java / ArtifactDiff */
export interface ArtifactDiff {
  previousCandidate: string;
  currentCandidate: string;
  added: (string)[];
  removed: (string)[];
  modified: (string)[];
  unchanged: (string)[];
}

/** ArtifactFile.java / ArtifactFile */
export interface ArtifactFile {
  path: string;
  baselineHash: string;
  contentHash: string;
  size: number;
}

/** ArtifactManifest.java / ArtifactManifest */
export interface ArtifactManifest {
  manifestId: string;
  sessionId: string;
  sandboxId: string;
  taskId: string;
  baseCommit: string;
  environmentFingerprint: string;
  files: (ArtifactFile)[];
  dependencyManifests: (string)[];
  dependencyHashes: (string)[];
  revision: number;
  candidateHash: string;
  createdAt: string;
}

/** AssistantBlockKind / AssistantBlockPhase / AssistantBlockToolCall / AssistantBlock */
export type AssistantBlockKind = 'text' | 'reasoning' | 'tool';
export type AssistantBlockPhase = 'commentary' | 'final';

export interface AssistantBlockToolCall {
  callId: string;
  name: string;
  args: string;
  status: string;
  body?: string;
  meta?: string;
  agentId?: string | null;
}

export interface AssistantBlockSnapshot {
  blockId: string;
  ordinal: number;
  kind: AssistantBlockKind;
  revision: number;
  settled: boolean;
  aborted?: boolean;
  phase?: AssistantBlockPhase | null;
  text?: string;
  toolCall?: AssistantBlockToolCall | null;
  provenance?: 'streamed' | 'reconstructed';
}

export interface AssistantBlockEvent {
  blockId: string;
  ordinal: number;
  kind: AssistantBlockKind;
  revision: number;
  delta?: string;
  text?: string;
  toolCall?: AssistantBlockToolCall | null;
  settled: boolean;
  aborted?: boolean;
  phase?: AssistantBlockPhase | null;
}

export interface AssistantBlockPreview {
  blockId: string;
  ordinal: number;
  kind: AssistantBlockKind;
  revision: number;
  delta?: string;
  toolCall?: AssistantBlockToolCall | null;
  reset?: boolean;
  phase?: AssistantBlockPhase | null;
}

/** AssistantDelta.java / AssistantDelta */
export interface AssistantDelta {
  text: string;
}

/** AssistantPreview.java / AssistantPreview */
export interface AssistantPreview {
  text: string;
  /** 丢弃此前的预览内容：请求重试或被判定为复读时，旧片段作废，从空白重新开始。 */
  reset?: boolean;
}

/** AssistantReasoning.java / AssistantReasoning */
export interface AssistantReasoning {
  text: string;
  /** 丢弃此前的推理片段：本次模型尝试被判定为复读。 */
  reset?: boolean;
}

/** Attachment.java / Attachment */
export interface Attachment {
  name: string;
  mimeType: string;
  path: string;
}

/** BackupService.java / BackupReport */
export interface BackupServiceBackupReport {
  ok: boolean;
  directory: string;
  files: number;
  bytes: number;
  message: string;
  createdAt: string;
  workspaces?: BackupServiceWorkspaceStatus[];
}

/** BackupService.java / VerificationReport */
export interface BackupServiceVerificationReport {
  valid: boolean;
  directory: string;
  checkedFiles: number;
  failures: (string)[];
  message: string;
}

/** BackupService.java / Status */
export interface BackupServiceStatus {
  dataDir: string;
  databaseBytes: number;
  backups: number;
  lastBackupAt: string;
  storage: StorageHealthSnapshot;
  includedDirectories: (string)[];
  workspaces?: BackupServiceWorkspaceStatus[];
}

export interface BackupServiceWorkspaceStatus {
  path: string;
  kind: string;
  included: boolean;
}

/** BranchController.java / BranchResponse */
export interface BranchControllerBranchResponse {
  name: string;
  workspace: string;
}

/** CapabilitiesController.java / CapabilitiesResponse */
export interface CapabilitiesControllerCapabilitiesResponse {
  workspace: string;
  model: string;
  permissionMode: string;
  tools: (CapabilitiesControllerToolPayload)[];
  mcpServers: (CapabilitiesControllerMcpServerPayload)[];
  localCapabilities: (LocalCapabilityServiceLocalCapability)[];
  plugins: (PluginCompatServiceItem)[];
  pluginCounts: PluginCompatServiceCounts;
  pluginReport: string;
}

/** AgentProfilesController.java / ProfilesResponse */
export interface AgentProfilesControllerProblemPayload {
  name: string;
  file: string;
  reason: string;
}

export interface AgentProfilesControllerProfilesResponse {
  available: AgentProfilesControllerProfilePayload[];
  invalid?: AgentProfilesControllerProblemPayload[];
  projectRoot: string;
  userRoot: string;
}

export interface AgentProfilesControllerProfilePayload {
  name: string;
  description: string;
  tools: string[];
  files: string[];
  denyFiles: string[];
  commands: string[];
  denyCommands: string[];
  writable: boolean;
  model?: string;
  isolation?: string;
  maxSteps?: number;
  source: 'project' | 'user' | 'builtin';
  content: string;
  hasUserOverride?: boolean;
}

/** CapabilitiesController.java / McpServerPayload */
export interface CapabilitiesControllerMcpServerPayload {
  name: string;
  command: string;
  usable: boolean;
  running: boolean;
  failure: string;
  unsupported: string;
  tools: (string)[];
  source: string;
  trustState: string;
}

/** McpConfigController.java / ServerPayload */
export interface McpConfigControllerServerPayload {
  name: string;
  source: string;
  command: string;
  commandOnly: string;
  usable: boolean;
  running: boolean;
  failure: string;
  unsupported: string;
  toolCount: number;
  tools: (string)[];
  trustState: string;
  trustNote: string;
  configHash: string;
  transport?: 'stdio' | 'http' | 'sse' | string;
  args?: string[];
  url?: string;
  envKeys?: string[];
  headerKeys?: string[];
}

/** McpConfigController.java / AddRequest */
export interface McpConfigControllerAddRequest {
  name: string;
  command?: string;
  args?: string;
  env?: Record<string, string>;
  transport?: 'stdio' | 'http' | 'sse' | string;
  url?: string;
  headers?: Record<string, string>;
  preserveExistingSecrets?: boolean;
}

/** McpConfigController.java / ImportRequest */
export interface McpConfigControllerImportRequest {
  config: string;
  /** 已知会覆盖同名用户级条目时为 true；服务端首次返回 409 让界面确认 */
  confirmOverwrite?: boolean;
}

/** McpConfigController.java / ImportResponse */
export interface McpConfigControllerImportResponse {
  imported: (string)[];
  overwritten: (string)[];
}

/** McpConfigController.java / ProbeResponse */
export interface McpConfigControllerProbeResponse {
  ok: boolean;
  error: string;
  running: boolean;
  tools: (McpConfigControllerProbeTool)[];
}

/** McpConfigController.java / ProbeTool */
export interface McpConfigControllerProbeTool {
  name: string;
  description: string;
  readOnly: boolean;
}

/** McpTrustController.java / TrustRequest */
export interface McpTrustControllerTrustRequest {
  action: string;
  server: string;
  tool?: string;
  /** 审批卡展示的配置哈希；trust/allow-tool 必填，服务端据此拒绝展示后已变化的配置 */
  configHash?: string;
  /** allow-tool 必填：审批卡展示的工具定义哈希 */
  toolHash?: string;
}

/** McpTrustController.java / TrustResponse */
export interface McpTrustControllerTrustResponse {
  action: string;
  server: string;
  state: string;
}


/** CapabilitiesController.java / ToolPayload */
export interface CapabilitiesControllerToolPayload {
  name: string;
  description: string;
  readOnly: boolean;
  available: boolean;
  reason: string;
}

/** ChangeService.java / ChangeReport */
export interface ChangeServiceChangeReport {
  workspace: string;
  gitRepository: boolean;
  files: (ChangeServiceFileChange)[];
  diff: string;
  truncated: boolean;
  error: string;
}

/** ChangeService.java / FileChange */
export interface ChangeServiceFileChange {
  status: string;
  path: string;
  added: number;
  removed: number;
}

/** ChangeService.java / FilePatch */
export interface ChangeServiceFilePatch {
  path: string;
  status: string;
  added: number;
  removed: number;
  diff: string;
  truncated: boolean;
}

/** ChangeService.java / RestoreFailure */
export interface ChangeServiceRestoreFailure {
  path: string;
  reason: string;
}

/** ChangeService.java / RestoreReport */
export interface ChangeServiceRestoreReport {
  restored: (string)[];
  deleted: (string)[];
  failed: (ChangeServiceRestoreFailure)[];
  error: string;
}

/** ChangeService.java / RunChangeReport */
export interface ChangeServiceRunChangeReport {
  runId: string;
  workspace: string;
  gitRepository: boolean;
  files: (ChangeServiceRunFileChange)[];
  added: number;
  removed: number;
  truncated: boolean;
  error: string;
  snapshot?: boolean;
}

/** ChangeService.java / RunFileChange */
export interface ChangeServiceRunFileChange {
  path: string;
  status: string;
  added: number;
  removed: number;
  diff: string;
  note?: string | null;
  countsKnown?: boolean;
}

/** CheckpointController.java / ForkResponse */
export interface CheckpointControllerForkResponse {
  sessionId: string;
  title: string;
  workspace: string;
  input: string;
  worktreeBranch?: string;
}

/** CheckpointController.java / Preview */
export interface CheckpointControllerPreview {
  sequence: number;
  revision: number;
  input: string;
  runs: number;
  conversationAvailable: boolean;
  code: RunSnapshotServiceRestorePreview;
}

/** CheckpointController.java / RestoreResponse */
export interface CheckpointControllerRestoreResponse {
  applied: boolean;
  input: string;
  code: RunSnapshotServiceRollbackReport;
  undoToken?: string | null;
}

/** CheckpointController.java / UndoRestoreResponse */
export interface CheckpointControllerUndoRestoreResponse {
  applied: boolean;
  restored: (string)[];
  deleted: (string)[];
  message: string;
}

/** CommandChangeTracker.java / Handle */
export interface CommandChangeTrackerHandle {
  runId: string;
  id: string;
}

/** CommandTaskManager.java / LogChunk */
export interface CommandTaskManagerLogChunk {
  taskId: string;
  offset: number;
  nextOffset: number;
  text: string;
  eof: boolean;
  truncated: boolean;
}

/** CommandTaskManager.java / Task */
export interface CommandTaskManagerTask {
  taskId: string;
  sessionId: string;
  command: string;
  workdir: string;
  status: string;
  pid: number;
  exitCode: number;
  startedAt: string;
  finishedAt: string;
  background: boolean;
  timeoutSeconds: number;
  reason: string;
  changeTracking: CommandChangeTrackerHandle;
}

/** ContextCompacted.java / ContextCompacted */
export interface ContextCompacted {
  coveredMessages: number;
  charactersBefore: number;
  charactersAfter: number;
  summary: string;
}

/** ContextComposition.java / ContextComposition */
export interface ContextComposition {
  totalTokens: number;
  estimated: boolean;
  attachments: number;
  parts: (ContextCompositionPart)[];
}

/** ContextComposition.java / Part */
export interface ContextCompositionPart {
  category: string;
  label: string;
  tokens: number;
}

/** DeliveryService.java / Delivery */
export interface DeliveryServiceDelivery {
  id: string;
  version: number;
  resultId: string;
  revision: string;
  channel: string;
  target: string;
  title: string;
  summary: string;
  state: string;
  attempts: number;
  nextAt: string;
  lease: string;
  error: string;
  createdAt: string;
  outcome: string;
}

/** DeliveryService.java / Settings */
export interface DeliveryServiceSettings {
  version: number;
  desktop: boolean;
  webhookUrl: string;
  desktopSince: string;
  webhookSince: string;
}

/** DiagnosticsController.java / ValidationView */
export interface DiagnosticsControllerValidationView {
  report: ValidationLedgerReport;
  recent: (ValidationEvidence)[];
}

/** ExecutionUpdated.java / ExecutionUpdated */
export interface ExecutionUpdated {
  mode: string;
  phase: string;
  requests: number;
  reason: string;
  gap: string;
}

/** GitWorktrees.java / Preview */
export interface GitWorktreesPreview {
  base: string;
  path: string;
  commit: string;
  files: (string)[];
  diff: string;
  truncated: boolean;
  revision: string;
  conflict: string;
}

/** LocalCapabilityService.java / LocalCapability */
export interface LocalCapabilityServiceLocalCapability {
  id: string;
  name: string;
  available: boolean;
  executable: string;
  reason: string;
  purpose: string;
  preparationAdvice: string;
}

/** MaintenanceController.java / Status */
export interface MaintenanceControllerStatus {
  backup: BackupServiceStatus;
  retentionDays: number;
  storage: StorageHealthSnapshot;
  executionIsolation: string;
  isolated: boolean;
  degraded: boolean;
  degradedReason: string;
}

/** MessageLibrary.java / Bookmark */
export interface MessageLibraryBookmark {
  sequence: number;
  title: string;
  preview: string;
  key: string;
  blockId?: string | null;
}

/** MessageLibrary.java / Hit */
export interface MessageLibraryHit {
  sessionId: string;
  title: string;
  sequence: number;
  anchor: number;
  role: string;
  text: string;
  bookmarked: boolean;
  blockId?: string | null;
}

/** MessageLibrary.java / ImportResult */
export interface MessageLibraryImportResult {
  bookmarks: (MessageLibraryBookmark)[];
  skipped: (number)[];
}

/** MessageLibrary.java / Page */
export interface MessageLibraryPage {
  items: (MessageLibraryHit)[];
  hasMore: boolean;
  nextOffset: number;
}

/** MetricsController.java / MetricsResponse */
export interface MetricsControllerMetricsResponse {
  metrics: RunMetricsSnapshot;
  retentionDays: number;
}

/** ModelCapabilityDiscovery.java / Report */
export interface ModelCapabilityDiscoveryReport {
  state: string;
  protocol: string;
  capabilities: (string)[];
  checkedAt: number;
  expiresAt: number;
  message: string;
  probeRequests: number;
  inputTokens: number;
  outputTokens: number;
}

/** ModelPricing.java / Cost */
export interface ModelPricingCost {
  currency: string;
  total: number;
  input: number;
  cachedInput: number;
  cacheWrite: number;
  output: number;
  source: string;
  note: string;
}

/** ModelPricing.java / ModelPricing */
export interface ModelPricing {
  currency: string;
  input: number | null;
  cachedInput: number | null;
  cacheWrite: number | null;
  output: number | null;
  source: string;
}

/** ModelProfile.java / ModelProfile */
export interface ModelProfile {
  provider: string;
  model: string;
  cacheMode: string;
  cacheTtl: string;
  instructionMessages: boolean;
  streamUsage: boolean;
  cacheKey: boolean;
  compactionMode: string;
  pricing: ModelPricing;
}

/** ModelRequestCompleted.java / ModelRequestCompleted */
export interface ModelRequestCompleted {
  report: ServerRequestReport;
}

/** ModelRuntimeController.java / Update */
export interface ModelRuntimeControllerUpdate {
  model: string;
  endpoint: string;
  options: ModelRuntimeSettingsOptions;
}

/** ModelRuntimeSettings.java / Options */
export interface ModelRuntimeSettingsOptions {
  provider: string;
  cacheMode: string;
  cacheTtl: string;
  instructionMessages: boolean | null;
  streamUsage: boolean | null;
  compactionMode: string;
  webSearchMode: string;
  pricing: ModelPricing;
  timeoutSeconds?: number | null;
  idleTimeoutSeconds?: number | null;
}

/** ModelRuntimeSettings.java / View */
export interface ModelRuntimeSettingsView {
  model: string;
  endpoint: string;
  options: ModelRuntimeSettingsOptions;
  effective: ModelProfile;
  nativeCapabilities: (string)[];
  webSearchSource: string;
  capabilityDiscovery: ModelCapabilityDiscoveryReport;
  timeoutDefaults?: { totalSeconds: number; idleSeconds: number };
  timeouts?: { totalSeconds: number; idleSeconds: number };
}

/** ModelUsage.java / ModelUsage */
export interface ModelUsage {
  inputTokens: number;
  outputTokens: number;
  reasoningTokens: number;
  cachedInputTokens: number;
  cacheWriteTokens: number;
  exact: boolean;
  cacheReadObserved: boolean;
  cacheWriteObserved: boolean;
}

/** MultiAgentBudgetUpdated.java / MultiAgentBudgetUpdated */
export interface MultiAgentBudgetUpdated {
  dispatchId: string;
  status: string;
  maxDispatchSeconds: number;
  maxTotalTokens: number;
  usedTokens: number;
  estimatedTokens: number;
  reservedTokens: number;
  inFlightRequests: number;
  stopReason: string;
  cancellationRequested: boolean;
}

/** MultiAgentController.java / SandboxManifestReport */
export interface MultiAgentControllerSandboxManifestReport {
  manifest: ArtifactManifest;
  diff: ArtifactDiff;
  verification: SandboxStoreVerificationState;
  dependencies: (string)[];
  reviewHash: string;
  disposition: string;
  recovery: WorkspaceApplyJournalState;
}

/** PlanItem.java / PlanItem */
export interface PlanItem {
  step: string;
  status: string;
  note?: string;
}

/** PlanUpdated.java / PlanItemPayload */
export type PlanUpdatedPlanItemPayload = PlanItem;

/** PlanUpdated.java / PlanUpdated */
export interface PlanUpdated {
  plan: (PlanUpdatedPlanItemPayload)[];
  explanation: string;
}

/** ProjectController.java / ProjectResponse */
export interface ProjectControllerProjectResponse {
  id: string;
  name: string;
  folders: (string)[];
  baseCommit: string;
  sessionCount: number;
  blankSessionId: string;
  blankCount: number;
  createdAt: string;
  updatedAt: string;
  lastActiveAt: string;
  constraints?: string;
}

/** ProjectController.java / AgentsFile */
export interface ProjectControllerAgentsFile {
  folder: string;
  text: string;
  truncated: boolean;
  maxChars: number;
}

/** RecoveryReportService.java / Snapshot */
export interface RecoveryReportServiceSnapshot {
  recoveredAt: string;
  instanceId: string;
  entries: (RunStateTrackerRecoveryEntry)[];
  note: string;
  completed: boolean;
}

/** RecurringScheduleService.java / Series */
export interface RecurringScheduleServiceSeries {
  id: string;
  name: string;
  task: ScheduleServiceCreate;
  cron: string;
  timezone: string;
  misfire: string;
  state: string;
  nextAt: string;
  activeId: string;
  occurrences: number;
  message: string;
  version: number;
  sourceWorkspace: string;
}

/** RecurringScheduleService.java / Template */
export interface RecurringScheduleServiceTemplate {
  id: string;
  name: string;
  version: number;
  task: ScheduleServiceCreate;
  updatedAt: string;
}

/** RecurringScheduleService.java / Times */
export interface RecurringScheduleServiceTimes {
  runAt: string;
  next: (string)[];
  timezone: string;
}

/** RequestReport.java / Prefix */
export interface RequestReportPrefix {
  strategy: string;
  fingerprint: string;
  unchangedMessages: number;
  change: string;
}

/** RequestReport.java / RequestReport */
export interface ServerRequestReport {
  id: string;
  purpose: string;
  model: string;
  provider: string;
  startedAt: number;
  durationMs: number;
  firstTokenMs: number;
  status: string;
  usage: ModelUsage;
  context: ContextComposition;
  cost: ModelPricingCost;
  prefix: RequestReportPrefix;
}

/** RequestTotals.java / Summary */
export interface RequestTotalsSummary {
  requests: number;
  observedCacheRequests: number;
  observedCacheInputTokens: number;
  cacheReadTokens: number;
  cacheWriteTokens: number;
  pricedRequests: number;
  costs: Record<string, number>;
  exact: boolean;
}

/** ResultInboxService.java / Detail */
export interface ResultInboxServiceDetail {
  item: ResultInboxServiceItem;
  research: (ResultInboxServiceResearch)[];
  verification: string;
  acceptance: (TaskControlServiceAcceptance)[];
  verificationDetail: string;
}

/** ResultInboxService.java / Item */
export interface ResultInboxServiceItem {
  id: string;
  revision: string;
  sessionId: string;
  title: string;
  source: string;
  state: string;
  summary: string;
  at: string;
  runId: string;
  scheduleId: string;
  read: boolean;
  handled: boolean;
  changedFiles: (string)[];
  checks: (string)[];
  openSteps: (string)[];
  workspace: ScheduledTaskWorkspace;
}

/** ResultInboxService.java / Page */
export interface ResultInboxServicePage {
  items: (ResultInboxServiceItem)[];
  truncated: boolean;
}

/** ResultInboxService.java / Research */
export interface ResultInboxServiceResearch {
  id: string;
  sources: (string)[];
  decision: string;
  license: string;
  sourceEvidence: (string)[];
  observedAt: number;
  structured: boolean;
  raw: string;
}

/** RetentionService.java / PurgeReport */
export interface RetentionServicePurgeReport {
  events: number;
  snapshotRuns: number;
  traces: number;
  retentionDays: number;
  backups: number;
  validationFiles: number;
  backupDays: number;
  validationDays: number;
}

/** RunCancelled.java / RunCancelled */
export interface RunCancelled {
  reason: string;
}

/** RunCompleted.java / RunCompleted */
export interface RunCompleted {
  summary: string;
  changedFiles: (string)[];
  checks: (string)[];
  planDone: number;
  planTotal: number;
  openSteps: (string)[];
}

/** RunContinued.java / RunContinued */
export interface RunContinued {
  attempt: number;
  maxAttempts: number;
  reason: string;
}

/** RunFailed.java / RunFailed */
export interface RunFailed {
  code: string;
  message: string;
  retryable: boolean;
}

/** RunEnded.java / 非失败终态：部分交付、阻塞、等待用户等。 */
export interface RunEnded {
  outcome: string;
  code: string;
  summary: string;
  changedFiles: string[];
  checks: string[];
  planDone: number;
  planTotal: number;
  openSteps: string[];
  blockedSteps: string[];
  nextActions: string[];
  resumable: boolean;
}

/** RunMetrics.java / Snapshot */
export interface RunMetricsSnapshot {
  counters: Record<string, number>;
  runs: number;
  totalRunMs: number;
  averageRunMs: number;
}

/** RunRetrying.java / RunRetrying */
export interface RunRetrying {
  attempt: number;
  delayMs: number;
  reason: string;
  elapsedMs: number;
  remainingMs: number;
  maxAttempts: number;
}

/** RunSnapshotService.java / FileDiff */
export interface RunSnapshotServiceFileDiff {
  path: string;
  status: string;
  added: number;
  removed: number;
  diff: string;
  note?: string | null;
}

/** RunSnapshotService.java / RestorePreview */
export interface RunSnapshotServiceRestorePreview {
  files: (string)[];
  conflicts: (string)[];
  unavailable: (string)[];
  ready: boolean;
  canForce?: boolean;
  diffs?: (RunSnapshotServiceFileDiff)[];
}

/** RunSnapshotService.java / RollbackReport */
export interface RunSnapshotServiceRollbackReport {
  runId: string;
  workspace: string;
  restored: (string)[];
  deleted: (string)[];
  failed: (string)[];
  conflicts: (string)[];
}

/** RunStarted.java / RunStarted */
export interface RunStarted {
  input: string;
  attachments: (Attachment)[];
  imagePositions: (number)[];
}

/** RunStateTracker.java / RecoveryEntry */
export interface RunStateTrackerRecoveryEntry {
  runId: string;
  sessionId: string;
  step: string;
  lastSuccessfulStep: string;
  nextAction: string;
  workspace: string;
  leaseState: string;
  updatedAt: string;
}

/** RunSteered.java / RunSteered */
export interface RunSteered {
  input: string;
  attachments: (Attachment)[];
  imagePositions: (number)[];
}

/** RunUsageUpdated.java / RunUsageUpdated */
export interface RunUsageUpdated {
  modelRequests: number;
  inputTokens: number;
  outputTokens: number;
  cachedInputTokens: number;
  contextTokens: number;
  contextLimit: number;
  exact: boolean;
  details: RequestTotalsSummary;
}

/** SandboxDiffReady.java / SandboxDiffReady */
export interface SandboxDiffReady {
  sandboxId: string;
  agentId: string;
  taskId: string;
  path: string;
  added: number;
  removed: number;
}

/** SandboxStore.java / ApplyReport */
export interface SandboxStoreApplyReport {
  ok: boolean;
  written: (string)[];
  skipped: (string)[];
  failed: (string)[];
  message: string;
}

/** SandboxStore.java / VerificationState */
export interface SandboxStoreVerificationState {
  status: string;
  current: boolean;
  candidateHash: string;
  reason: string;
}

/** ScheduleService.java / Create */
export interface ScheduleServiceCreate {
  name: string;
  sourceSessionId: string;
  content: string;
  runAt: string;
  timezone: string;
  requirements: TaskControlServiceRequirements;
  skill: string;
  fullAccess: boolean;
  isolated: boolean;
  requireResearch: boolean;
}

/** ScheduledTask.java / Invocation */
export interface ScheduledTaskInvocation {
  runId: string;
  startedAt: string;
  status: string;
}

/** ScheduledTask.java / ScheduledTask */
export interface ScheduledTask {
  id: string;
  name: string;
  sessionId: string;
  taskId: string;
  content: string;
  requirements: TaskControlServiceRequirements;
  skill: string;
  runAt: string;
  timezone: string;
  state: string;
  runId: string;
  attempts: number;
  recoveries: number;
  deadline: string;
  message: string;
  history: (ScheduledTaskInvocation)[];
  version: number;
  workspace: ScheduledTaskWorkspace;
  endedAt: string;
}

/** ScheduledTask.java / Workspace */
export interface ScheduledTaskWorkspace {
  mode: string;
  path: string;
  base: string;
  branch: string;
  commit: string;
  handedOffAt: string;
}

/** SessionController.java / ActiveRunResponse */
export interface SessionControllerActiveRunResponse {
  sessionId: string;
  runId: string;
}

/** SessionController.java / MessageResponse */
export interface SessionControllerMessageResponse {
  sessionId: string;
  runId: string | null;
  workspace?: string | null;
  worktreeBranch?: string | null;
}

/** SessionController.java / PlanResponse */
export interface SessionControllerPlanResponse {
  plan: (PlanItem)[];
}

/** SessionController.java / SessionResponse */
export interface SessionControllerSessionResponse {
  historyRevision?: number;
  id: string;
  sessionId: string;
  title: string;
  createdAt: string;
  status: string;
  workspace: string;
  projectId: string;
  isBlank: boolean;
  archived: boolean;
  eventCount: number;
  parentSessionId: string;
  updatedAt: string;
  pinned: boolean;
  unread: boolean;
  titleManual: boolean;
}

/** SessionFilesController.java / Entry */
export interface SessionFilesControllerEntry {
  name: string;
  path: string;
  directory: boolean;
  size: number;
}

/** SessionFilesController.java / FileResponse */
export interface SessionFilesControllerFileResponse {
  path: string;
  size: number;
  binary: boolean;
  truncated: boolean;
  content: string;
}

/** SessionFilesController.java / FlatResponse */
export interface SessionFilesControllerFlatResponse {
  files: (string)[];
  truncated: boolean;
}

/** SessionFilesController.java / TreeResponse */
export interface SessionFilesControllerTreeResponse {
  path: string;
  parent: string;
  entries: (SessionFilesControllerEntry)[];
  truncated: boolean;
}

/** SessionNotes.java / Note */
export interface SessionNotesNote {
  id: string;
  content: string;
  createdAt: string;
  updatedAt: string;
  source?: NoteSource | null;
  status: string;
  link?: SessionNotesLink | null;
}

/** SessionNotes.java / Link：想法安排到了哪（队列或会话）。 */
export interface SessionNotesLink {
  kind: string;
  id: string;
}

/** SessionNotes.java / Promotion：转任务返回的正文与更新后的想法。 */
export interface SessionNotesPromotion {
  text: string;
  note: SessionNotesNote;
}

/** 想法引用的来源消息；历史编辑或清理后 available=false。 */
export interface NoteSource {
  sequence?: number | null;
  excerpt?: string;
  role?: string | null;
  available?: boolean;
}

/** SettingsController.java / ModelRequest */
export interface SettingsControllerModelRequest {
  endpoint: string;
  model: string;
  apiKey: string;
  clearApiKey: boolean;
  contextTokens?: number | null;
  maxOutputTokens?: number | null;
  childModel?: string;
}

/** SettingsController.java / ModelsRequest */
export interface SettingsControllerModelsRequest {
  endpoint: string;
  apiKey: string;
}

/** SettingsController.java / ModelsResponse */
export interface SettingsControllerModelsResponse {
  models: (string)[];
}

/** SettingsController.java / SettingsResponse */
export interface AttachmentLimitsBudget {
  maxFiles: number;
  maxFileBytes: number;
  maxTotalBytes: number;
  maxRequestBytes: number;
}

export interface SettingsControllerSettingsResponse {
  attachmentLimits?: AttachmentLimitsBudget;
  voiceLimits?: VoiceLimitsBudget;
  permissionMode: string;
  permissionModes: (string)[];
  model: string;
  modelEndpoint: string;
  modelApiKeySet: boolean;
  modelApiKeyMasked: string;
  modelOptions: (string)[];
  contextTokens?: number | null;
  maxOutputTokens?: number | null;
  childModel?: string;
}

/**
 * 一组 allow/deny/ask 规则。工作区规则与用户级规则（{@code inherited}）同构，
 * 所以只声明一次，避免两份字段各自漂移。
 */
export interface PermissionRuleSet {
  allow: (string)[];
  deny: (string)[];
  ask: (string)[];
}

/** PermissionRulesController.java / RulesResponse */
export interface PermissionRulesControllerRulesResponse extends PermissionRuleSet {
  workspace: string;
  file: string;
  /** 用户侧受信任的工作区放行规则文件路径（存放 allow） */
  allowFile?: string;
  loadIssues: (string)[];
  /** 用户级 ~/.pilot/settings.json 已生效的规则，只读展示 */
  inherited: PermissionRuleSet;
}

/** SkillDraftService.java / Draft */
export interface SkillDraftServiceDraft {
  id: string;
  sessionId: string;
  runId: string;
  workspace: string;
  name: string;
  description: string;
  body: string;
  evidence: string;
  previousContent: string;
  baseHash: string;
  installedHash: string;
  status: string;
  version: number;
  createdAt: string;
  updatedAt: string;
}

/** SkillProblem.java / SkillProblem */
export interface SkillProblem {
  name: string;
  path: string;
  reason: string;
}

/** SkillsController.java / CandidatePayload */
export interface SkillsControllerCandidatePayload {
  name: string;
  description: string;
  command: string;
  valid: boolean;
  reason: string;
}

/** SkillsController.java / InstallRequest */
export interface SkillsControllerInstallRequest {
  token: string;
  skills: (string)[];
  target: string;
  sessionId: string;
  overwrite: boolean;
}

/** SkillsController.java / InstallResponse */
export interface SkillsControllerInstallResponse {
  results: (SkillsControllerOutcomePayload)[];
}

/** SkillsController.java / OutcomePayload */
export interface SkillsControllerOutcomePayload {
  name: string;
  status: string;
  reason: string;
}

/** SkillsController.java / PreviewRequest */
export interface SkillsControllerPreviewRequest {
  source: string;
  sessionId: string;
  ref?: string;
  path?: string;
}

/** SkillsController.java / PreviewResponse */
export interface SkillsControllerPreviewResponse {
  token: string;
  kind: string;
  message: string;
  candidates: (SkillsControllerCandidatePayload)[];
}

/** SkillsController.java / SkillPayload */
export interface SkillsControllerSkillPayload {
  name: string;
  description: string;
  command: string;
  argumentHint: string;
  allowedTools: (string)[];
  source: string;
  directory: string;
}

/** SkillsController.java / SkillsResponse */
export interface SkillsControllerSkillsResponse {
  available: (SkillsControllerSkillPayload)[];
  invalid: (SkillProblem)[];
  projectRoot: string;
  userRoot: string;
}

/** StorageHealth.java / Issue */
export interface StorageHealthIssue {
  area: string;
  reason: string;
  at: string;
}

/** StorageHealth.java / Snapshot */
export interface StorageHealthSnapshot {
  healthy: boolean;
  issues: (StorageHealthIssue)[];
  checkedAt: string;
}

/** SubagentFinished.java / SubagentFinished */
export interface SubagentFinished {
  agentId: string;
  summary: string;
  ok: boolean;
  stopReason?: string;
  partial?: boolean;
  childSessionId?: string;
  worktreePath?: string;
  worktreeBranch?: string;
  changedFiles?: string[];
}

/** SubagentStarted.java / SubagentStarted */
export interface SubagentStarted {
  agentId: string;
  task: string;
  name?: string;
  childSessionId?: string;
  role?: string;
  mode?: string;
  isolation?: string;
  worktreeBranch?: string;
  background?: boolean;
  ownedPaths?: string[];
}

/** SubagentService.java / SubagentSummary */
export interface SubagentServiceSummary {
  agentId: string;
  parentSessionId: string;
  childSessionId: string;
  name: string;
  role: string;
  mode: string;
  isolation: string;
  workspace: string;
  worktreePath: string;
  worktreeBranch: string;
  task: string;
  status: string;
  stopReason: string;
  summary: string;
  changedFiles: string[];
  checks: string[];
  background: boolean;
  live: boolean;
  hasUnmergedWorktree: boolean;
  createdAt: string;
  updatedAt: string;
  finishedAt?: string | null;
  ownedPaths?: string[];
}

export interface SubagentServiceMessage {
  role: string;
  content: string;
  toolCallId?: string | null;
}

/** SubagentService.java / SubagentDetail */
export interface SubagentServiceDetail {
  agent: SubagentServiceSummary;
  messages: SubagentServiceMessage[];
  worktreePreview?: {
    base: string;
    path: string;
    commit: string;
    files: string[];
    diff: string;
    truncated: boolean;
    revision: string;
    conflict: string;
  } | null;
}

/** SubagentService.java / MergeResult */
export interface SubagentServiceMergeResult {
  agentId: string;
  base: string;
  files: number;
  note: string;
  threeWay: boolean;
  conflictedFiles: string[];
  worktreeBranch: string;
  cleaned: boolean;
  mergedFiles?: string[];
}

/** SubagentController.java / CancelResponse */
export interface SubagentControllerCancelResponse {
  agentId: string;
  message: string;
  agent?: SubagentServiceSummary | null;
}

/** TaskControlService.java / Acceptance */
export interface TaskControlServiceAcceptance {
  text: string;
  checked: boolean;
  evidence: string;
}

/** TaskControlService.java / Automation */
export interface TaskControlServiceAutomation {
  scheduleId: string;
  fullAccess: boolean;
  requireResearch: boolean;
}

/** TaskControlService.java / Criterion */
export interface TaskControlServiceCriterion {
  outcome: string;
  verification: string;
  required: boolean;
}

/** TaskControlService.java / Evidence */
export interface TaskControlServiceEvidence {
  id: string;
  tool: string;
  target: string;
  result: string;
  sourceVersion: string;
  check: string;
  status: string;
  startVersion: string;
  endVersion: string;
  observedAtEpochMillis: number;
  operationKey: string;
}

/** TaskControlService.java / Execution */
export interface TaskControlServiceExecution {
  mode: string;
  reason: string;
  criteria: (TaskControlServiceCriterion)[];
  unknowns: (string)[];
  requests: number;
  activeMillis: number;
  evidence: (TaskControlServiceEvidence)[];
  phase: string;
  gap: string;
  idleReviews: number;
  progress: string;
  requestAllowance: number;
  timeAllowanceMillis: number;
  assessmentVersion: number;
  usage: TaskControlServiceUsage;
  changedPaths: (string)[];
  nextAction: string;
  expectedObservation: string;
  budgetSegments: number;
}

/** TaskControlService.java / Requirements */
export interface TaskControlServiceRequirements {
  constraints: (string)[];
  acceptance: (TaskControlServiceAcceptance)[];
  automation: TaskControlServiceAutomation;
}

/** TaskControlService.java / TaskContract */
export interface TaskControlServiceTaskContract {
  taskId: string;
  originalGoal: string;
  constraints: (string)[];
  acceptance: (TaskControlServiceAcceptance)[];
  corrections: (string)[];
  status: string;
  execution: TaskControlServiceExecution;
  automation: TaskControlServiceAutomation;
}

/** TaskControlService.java / Usage */
export interface TaskControlServiceUsage {
  inputTokens: number;
  outputTokens: number;
  reasoningTokens: number;
  inputAllowance: number;
  outputAllowance: number;
  continuationRounds: number;
}

/** TaskDiagnosticsService.java / CommandView */
export interface TaskDiagnosticsServiceCommandView {
  taskId: string;
  command: string;
  status: string;
  exitCode: number;
  runningSeconds: number;
}

/** TaskDiagnosticsService.java / Diagnostics */
export interface TaskDiagnosticsServiceDiagnostics {
  sessionId: string;
  sessionStatus: string;
  activeRunId: string;
  instanceId: string;
  phase: string;
  step: number;
  lastSuccessfulStep: string;
  nextAction: string;
  leaseState: string;
  retryAttempt: number;
  retryDelayMs: number;
  retryReason: string;
  elapsedSeconds: number;
  modelRequests: number;
  inputTokens: number;
  outputTokens: number;
  cachedInputTokens: number;
  usageExact: boolean;
  lastToolSummary: string;
  commands: (TaskDiagnosticsServiceCommandView)[];
  validation: TaskDiagnosticsServiceValidationView;
  recovery: TaskDiagnosticsServiceRecoveryView;
  storageHealth: string;
  usageDetails: RequestTotalsSummary;
}

/** TaskDiagnosticsService.java / RecoveryView */
export interface TaskDiagnosticsServiceRecoveryView {
  recoveredAt: string;
  note: string;
  count: number;
  thisRunStartupState: string;
}

/** TaskDiagnosticsService.java / ValidationView */
export interface TaskDiagnosticsServiceValidationView {
  covered: boolean;
  reason: string;
  code: string;
  candidateHash: string;
  status: string;
  checks: (string)[];
  recordedAt: string;
  runId: string;
}

/** TaskUpdated.java / TaskUpdated */
export interface TaskUpdated {
  taskId: string;
  agentId: string;
  title: string;
  status: string;
  detail: string;
}

/** ToolCompleted.java / ToolCompleted */
export interface ToolCompleted {
  callId: string;
  resultSummary: string;
  latencyMs: number;
}

/** ToolStarted.java / ToolStarted */
export interface ToolStarted {
  callId: string;
  name: string;
  summary: string;
  agentId: string;
}

/** UsageService.java / DayTotal */
export interface UsageServiceDayTotal {
  date: string;
  requests: number;
  inputTokens: number;
  outputTokens: number;
  cachedInputTokens: number;
}

/** UsageService.java / SessionTotal */
export interface UsageServiceSessionTotal {
  sessionId: string;
  title: string;
  requests: number;
  inputTokens: number;
  outputTokens: number;
  cachedInputTokens: number;
}

/** UsageService.java / UsageReport */
export interface UsageServiceUsageReport {
  days: number;
  daily: (UsageServiceDayTotal)[];
  sessions: (UsageServiceSessionTotal)[];
  totalRequests: number;
  totalInputTokens: number;
  totalOutputTokens: number;
  totalCachedInputTokens: number;
  details: RequestTotalsSummary;
}

/** ValidationEvidence.java / ValidationEvidence */
export interface ValidationEvidence {
  id: string;
  sessionId: string;
  runId: string;
  candidateHash: string;
  files: (string)[];
  checks: (string)[];
  status: string;
  environmentFingerprint: string;
  source: string;
  recordedAt: string;
}

/** PluginCompatService.java / Item */
export interface PluginCompatServiceItem {
  kind: string;
  name: string;
  source: string;
  status: string;
  reason: string;
  details: (string)[];
  contracts: (string)[];
}

/** PluginCompatService.java / Counts */
export interface PluginCompatServiceCounts {
  ok: number;
  changed: number;
  broken: number;
  unknown: number;
}

/** PluginCompatService.java / Report */
export interface PluginCompatServiceReport {
  generatedAt: string;
  workspace: string;
  counts: PluginCompatServiceCounts;
  items: (PluginCompatServiceItem)[];
  markdown: string;
}

/** ValidationLedger.java / Report */
export interface ValidationLedgerReport {
  current: boolean;
  reason: string;
  code: string;
  currentCandidateHash: string;
  latest: ValidationEvidence;
  recent: (ValidationEvidence)[];
}

/** VoiceLimits.java / Budget */
export interface VoiceLimitsBudget {
  maxBytes: number;
  maxSeconds: number;
}

/** VoiceService.java / Settings */
export interface VoiceServiceSettings {
  endpoint: string;
  model: string;
  apiKeySet: boolean;
  effectiveEndpoint: string;
  mode?: 'auto' | 'browser' | 'server' | string;
  localEndpoint?: boolean;
}

/** VoiceService.java / Update */
export interface VoiceServiceUpdate {
  endpoint?: string;
  model?: string;
  apiKey?: string;
  clearApiKey?: boolean;
  mode?: string;
}

/** WorkProductService.java / Preview */
export interface WorkProductServicePreview {
  format: string;
  text: string;
  truncated: boolean;
  notice: string;
}

/** WorkProductService.java / Product */
export interface WorkProductServiceProduct {
  id: string;
  sessionId: string;
  runId: string;
  title: string;
  summary: string;
  filename: string;
  sourcePath: string;
  mediaType: string;
  bytes: number;
  sha256: string;
  sources: (WorkProductServiceSource)[];
  createdAt: string;
  verification: WorkProductServiceValidationSnapshot;
}

/** ValidationSnapshot.java / 成果此刻的验证结论 */
export interface WorkProductServiceValidationSnapshot {
  status: string;
  reason: string;
  code: string;
  candidateHash: string;
  evidenceId: string;
  recordedAt: string;
}

/** WorkProductService.java / Source */
export interface WorkProductServiceSource {
  url: string;
  observedRead: boolean;
  callId: string;
}

/** WorkspaceApplyJournal.java / State */
export interface WorkspaceApplyJournalState {
  operationId: string;
  phase: string;
  sessionId: string;
  sandboxId: string;
  paths: (string)[];
}

/** WorkspaceService.java / BrowseResult */
export interface WorkspaceServiceBrowseResult {
  path: string;
  name: string;
  parent: string;
  gitRepository: boolean;
  directories: (WorkspaceServiceDirectoryEntry)[];
  truncated: boolean;
}

/** WorkspaceService.java / DirectoryEntry */
export interface WorkspaceServiceDirectoryEntry {
  name: string;
  path: string;
}

/** WorkspaceService.java / RootEntry */
export interface WorkspaceServiceRootEntry {
  path: string;
  label: string;
}

/** WorktreeController.java / Handed */
export interface WorktreeControllerHanded {
  sessionId: string;
  workspace: string;
  files: number;
  note: string;
  threeWay?: boolean;
  conflictedFiles?: string[];
  worktreeBranch?: string;
  cleaned?: boolean;
}

/** WorktreeController.java / Info */
export interface WorktreeControllerInfo {
  worktree: boolean;
  id: string;
  path: string;
  base: string;
  branch: string;
  commit: string;
  worktreeBranch?: string;
}

/** WorktreeController.java / Opened */
export interface WorktreeControllerOpened {
  sessionId: string;
  title: string;
  path: string;
  base: string;
  branch: string;
  commit: string;
  worktreeBranch?: string;
  carriedUncommitted?: boolean;
}

/** WorktreeController.java / Listed */
export interface WorktreeControllerListed {
  id: string;
  path: string;
  base: string;
  baseBranch: string;
  worktreeBranch: string;
  commit: string;
  exists: boolean;
  changedFiles: string[];
  sessionId: string;
  sessionTitle: string;
  orphan: boolean;
}

/** GitWorktrees.java / PruneResult */
export interface GitWorktreesPruneResult {
  removed: string[];
  skipped: string[];
}

/** ProjectNotesController.java / NoteHit */
export interface ProjectNotesControllerNoteHit {
  sessionId: string;
  sessionTitle: string;
  noteId: string;
  content: string;
  snippet: string;
  createdAt: string;
  source?: NoteSource | null;
}

/** ProjectNotesController.java / Result */
export interface ProjectNotesControllerResult {
  items: ProjectNotesControllerNoteHit[];
  hasMore: boolean;
}

/** WorkspaceOverviewService.java / Overview */
export interface WorkspaceOverviewServiceOverview {
  workspace: string;
  sessions: WorkspaceOverviewServiceSessionView[];
  fileOwners: WorkspaceOverviewServiceFileOwner[];
  generatedAt: string;
  coordinationDirectories?: string[];
  projectId?: string | null;
  activeLocks?: WorkspaceOverviewServiceWorkspaceLockView[];
  worktrees?: WorkspaceOverviewServiceWorktreeView[];
}

/** WorkspaceOverviewService.java / WorkspaceLockView */
export interface WorkspaceOverviewServiceWorkspaceLockView {
  runId: string;
  sessionId: string;
  sessionTitle: string;
  mode: string;
  workspaces: string[];
}

/** WorkspaceOverviewService.java / WorktreeView */
export interface WorkspaceOverviewServiceWorktreeView {
  id: string;
  path: string;
  base: string;
  baseBranch: string;
  worktreeBranch: string;
  commit: string;
  exists: boolean;
  changedFiles: string[];
  sessionId: string;
  sessionTitle: string;
  orphan: boolean;
}

/** WorkspaceOverviewService.java / SessionView */
export interface WorkspaceOverviewServiceSessionView {
  sessionId: string;
  title: string;
  running: boolean;
  tasks: WorkspaceOverviewServiceTaskView[];
  arbitrations: WorkspaceOverviewServiceArbitrationView[];
  pendingFiles: (string)[];
  runningCommands: WorkspaceOverviewServiceCommandView[];
  runMode?: string;
  workspace?: string;
  worktree?: boolean;
  worktreeBranch?: string;
}

/** WorkspaceOverviewService.java / TaskView */
export interface WorkspaceOverviewServiceTaskView {
  taskId: string;
  title: string;
  status: string;
  detail: string;
}

/** WorkspaceOverviewService.java / ArbitrationView */
export interface WorkspaceOverviewServiceArbitrationView {
  arbitrationId: string;
  kind: string;
  taskId: string;
}

/** WorkspaceOverviewService.java / CommandView */
export interface WorkspaceOverviewServiceCommandView {
  taskId: string;
  command: string;
}

/** WorkspaceOverviewService.java / FileOwner */
export interface WorkspaceOverviewServiceFileOwner {
  path: string;
  sessions: (string)[];
}
