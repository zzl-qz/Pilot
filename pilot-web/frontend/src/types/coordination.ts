/** 会话间协调与工作区事件的线上结构；对照 pilot-core coordination 包与 SessionCoordinationController。 */
import type * as S from './server.js';

export type CoordinationClaimKind = 'FILE' | 'DIRECTORY';
export type CoordinationRequestStatus = 'PENDING' | 'ACCEPTED' | 'DECLINED' | 'WITHDRAWN' | 'EXPIRED';
export type CoordinationHandoffStatus = 'PENDING' | 'ACCEPTED' | 'DECLINED' | 'EXPIRED';

/** CoordinationSessionView.java：协调范围内的一条会话状态；online 只反映当前进程的运行时登记。 */
export interface CoordinationSessionView {
  sessionId: string;
  title: string;
  status: string;
  workspace: string;
  online: boolean;
  archived: boolean;
  lastActivityAt?: string | null;
  stalled?: boolean;
}

/** CoordinationClaim.java：文件或目录占用，路径已规范化，父子目录同样算冲突。 */
export interface CoordinationClaim {
  id: string;
  projectId?: string | null;
  sessionId: string;
  path: string;
  kind: CoordinationClaimKind;
  claimedAt: string;
  expiresAt: string;
}

/** CoordinationRequest.java：协作请求由发起会话创建，只有目标会话能接受或拒绝。 */
export interface CoordinationRequest {
  id: string;
  projectId?: string | null;
  fromSessionId: string;
  toSessionId: string;
  reason: string;
  taskId?: string | null;
  status: CoordinationRequestStatus;
  createdAt: string;
  updatedAt: string;
  expiresAt?: string | null;
}

/** CoordinationHandoff.java：任务交接，目标会话可以接受或拒绝，过期后自动关闭。 */
export interface CoordinationHandoff {
  id: string;
  projectId?: string | null;
  fromSessionId: string;
  toSessionId: string;
  taskId: string;
  summary: string;
  status: CoordinationHandoffStatus;
  createdAt: string;
  updatedAt: string;
  expiresAt: string;
}

/** CoordinationAlert.java：看门狗巡检发现的跨会话异常（互等死锁、目标会话停滞或异常中断）。 */
export interface CoordinationAlert {
  kind: 'DEADLOCK' | 'STALLED_DEPENDENCY' | string;
  sessionIds: string[];
  summary: string;
}

/** CoordinationSnapshot.java：协调状态的整体快照，不含沙箱接受、仲裁与事件正文。 */
export interface CoordinationSnapshot {
  projectId?: string | null;
  sessions: CoordinationSessionView[];
  claims: CoordinationClaim[];
  requests: CoordinationRequest[];
  handoffs: CoordinationHandoff[];
  alerts?: CoordinationAlert[];
}

/** SessionCoordinationController.CoordinationBoard：协调快照 + 现有工作区概览（可能为空）。 */
export interface CoordinationBoard {
  snapshot: CoordinationSnapshot;
  overview: S.WorkspaceOverviewServiceOverview | null;
}

/** 会话委派状态：与服务端二阶段 REST 契约保持一致。 */
export type SessionDelegationStatus =
  | 'PENDING'
  | 'DISPATCHED'
  | 'RUNNING'
  | 'WAITING_APPROVAL'
  | 'STALLED'
  | 'COMPLETED'
  | 'FAILED'
  | 'INTERRUPTED'
  | 'CANCELLED';

/** 主会话与执行会话之间的委派任务视图。 */
export interface SessionDelegationView {
  id: string;
  masterSessionId: string;
  masterTitle: string | null;
  workerSessionId: string;
  workerTitle: string | null;
  title: string;
  objective: string;
  acceptanceCriteria: string | null;
  workspace: string;
  worktreeIsolated: boolean;
  worktreeMerged?: boolean;
  mergedAt?: string | null;
  status: SessionDelegationStatus;
  autoRetry: boolean;
  retryCount: number;
  maxRetries: number;
  nudgeCount: number;
  maxNudges: number;
  resultSummary: string | null;
  errorDetail: string | null;
  lastActivityAt: string | null;
  createdAt: string;
  updatedAt: string;
  completedAt: string | null;
}

/** GET /api/sessions/{sessionId}/delegations 响应结构。 */
export interface SessionDelegationsPayload {
  masterDelegations: SessionDelegationView[];
  workerDelegations: SessionDelegationView[];
}

/** POST /api/sessions/{sessionId}/delegations 请求体。 */
export interface DispatchSessionDelegationInput {
  workerSessionId?: string;
  title: string;
  objective: string;
  acceptanceCriteria?: string;
  isolatedWorktree?: boolean;
  autoRetry?: boolean;
  skill?: string;
  modelProfileId?: string;
}

/** POST /api/sessions/{sessionId}/delegations/{delegationId}/steer 响应结构。 */
export interface SteerSessionDelegationResult {
  delivered: boolean;
  delegation: SessionDelegationView;
}

/** POST /api/sessions/{sessionId}/delegations/{delegationId}/merge 响应结构。 */
export interface MergeSessionDelegationResult {
  merged: boolean;
  branch: string;
  targetBranch: string;
  summary: string;
  conflictFiles: string[];
  delegation: SessionDelegationView;
}

/** GET /api/sessions/{sessionId}/e2e-report 响应结构。 */
export interface E2eReportPayload {
  available: boolean;
  sessionId: string;
  passed: boolean;
  passedCount: number;
  failedCount: number;
  totalCount: number;
  updatedAt: string | null;
  markdown: string;
}

/** GET & PUT /api/settings/autonomy 请求与响应结构。 */
export interface AutonomySettingsPayload {
  autoResumeGoals: boolean;
  autoWakeMaster: boolean;
  watchdogEnabled: boolean;
  watchdogIntervalMs: number;
  stallTimeoutSeconds: number;
}

/** 单次看门狗巡检记录。 */
export interface WatchdogPatrolRecord {
  timestamp: string;
  durationMs: number;
  sweptClaimsAndRequests: number;
  deadlocksDetected: number;
  stalledSessionsDetected: number;
  delegationsChecked: number;
  nudgesSent: number;
  autoRetriesTriggered: number;
  masterWakeupsTriggered: number;
  summary: string;
}

/** GET /api/coordination/watchdog/status 响应结构。 */
export interface WatchdogStatusPayload {
  enabled: boolean;
  intervalMs: number;
  stallTimeoutSeconds: number;
  lastPatrolAt: string | null;
  totalPatrols: number;
  activeDelegations: number;
  stalledDelegations: number;
  totalNudges: number;
  totalAutoRetries: number;
  totalMasterWakeups: number;
  recentPatrols: WatchdogPatrolRecord[];
}

/** WorkspaceEventType.java 的线上类型：事件名与单会话 SSE 保持点分风格。 */
export const WORKSPACE_EVENT_TYPES = [
  'session.started', 'session.stopped', 'run.started', 'run.finished',
  'file.claimed', 'file.released',
  'coordination.requested', 'coordination.updated', 'handoff.created', 'handoff.resolved',
  'coordination.alert',
  'delegation.created', 'delegation.updated', 'watchdog.patrol'
] as const;

export type WorkspaceEventType = typeof WORKSPACE_EVENT_TYPES[number];

/** WorkspaceCoordinationStreamController.WorkspaceEventFrame：只带定位信息与短摘要，不含文件内容。 */
export interface CoordinationEventFrame {
  type: string;
  sequence: number;
  timestamp: string;
  projectId?: string | null;
  sessionId?: string | null;
  directory?: string | null;
  subject?: string | null;
  details?: Record<string, string>;
}
