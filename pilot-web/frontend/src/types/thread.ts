import type { EventEnvelope } from './events.js';
import type { MessageAttachment, ContextStatus, RequestReport, AgentSummary } from './runtime.js';
import type { ChangeFile } from './core.js';
import type * as S from './server.js';

export interface PlanItem extends S.PlanItem { text?: string }
export interface ToolRow { callId: string; name: string; args: string; status: string; meta: string; body: string; detailSequence?: number; startedAt?: number; finishedAt?: number; agentId: string | null; runId?: string | null }
export interface AgentView extends AgentSummary {
  name: string;
  task: string;
  status: string;
  startedAt: number;
  finishedAt?: number;
  tools: ToolRow[];
  result: string;
  childSessionId?: string;
  role?: string;
  mode?: string;
  isolation?: string;
  worktreePath?: string;
  worktreeBranch?: string;
  background?: boolean;
  changedFiles?: string[];
  ownedPaths?: string[];
}
export interface RunUsage {
  runId?: string | null;
  startedAt?: number;
  finishedAt?: number | null;
  modelRequests?: number;
  inputTokens?: number;
  outputTokens?: number;
  cachedInputTokens?: number;
  contextTokens?: number;
  contextLimit?: number;
  exact?: boolean;
  reported?: boolean;
  details?: S.RequestTotalsSummary | null;
}
export interface Reply { text: string; preview?: string; live: boolean }
export interface Thinking { preview?: string; text: string; live: boolean; action: string; startedAt?: number; finishedAt?: number | null }
export interface AssistantBlock extends S.AssistantBlockSnapshot {
  runId?: string | null;
  sequence?: number;
  detailSequence?: number;
  startedAt?: number;
  finishedAt?: number;
}
interface RowBase { key: string; start: number; end: number; text?: string; detail?: string | null }
export interface UserRow extends RowBase { type: 'user'; sequence: number | null; text: string; attachments: MessageAttachment[]; imagePositions: number[]; steered?: boolean; at?: number }
export interface TurnRow extends RowBase {
  type: 'turn';
  runIds: string[];
  tools: ToolRow[];
  toolIndex: Record<string, ToolRow>;
  thinking: Thinking | null;
  commentaries?: string[];
  reply: Reply;
  replySequence?: number;
  blocks?: AssistantBlock[];
  abortedBlockIds?: string[];
  stats: RunUsage | null;
  agents: Record<string, AgentView>;
  requests?: RequestReport[];
}
export interface ResultRow extends RowBase {
  type: 'result';
  tone: string;
  title: string;
  detail: string | null;
  changedFiles: ChangeFile[];
  changedSummary?: string | null;
  runIds: string[];
  outcome?: string;
  resumable?: boolean;
  errorCode?: string | null;
  continued?: boolean;
  checks?: string[];
  planDone?: number;
  planTotal?: number;
  openSteps?: string[];
  blockedSteps?: string[];
  nextActions?: string[];
}
export interface CompactionRow extends RowBase { type: 'compaction'; coveredMessages: number; charactersBefore: number; charactersAfter: number; summary: string }
export interface PlanRow extends RowBase { type: 'plan'; items: PlanItem[] }
export type ThreadRow = UserRow | TurnRow | ResultRow | CompactionRow | PlanRow;
export interface ThreadHistory { hasMore: boolean; hasNewer: boolean; loading: boolean; forwardError: boolean; error: boolean; pageSize: number; loadId: number }
export interface ThreadState { previewId?: string; previewOffset?: number; rows: ThreadRow[]; windowEvents: EventEnvelope[]; cursor: number; replaying: boolean; history: ThreadHistory; activityCount: number }
export interface TimelineInput { kind: string; tone: string; status: string; title?: string | null; detail?: string | null; foot?: string | null; actions?: boolean; callId?: string | null; dispatchId?: string | null }
export interface TimelineItem extends TimelineInput { key: string; sequence: number; type: string; timestamp?: string | number; _stream?: string }
export interface PendingApproval {
  callId: string;
  agent: string | null;
  name: string;
  args: string;
  busy?: boolean;
  error?: string;
  requestedAt?: string | number | null;
  expiresAt?: string | number | null;
  structuredArgs?: Record<string, unknown> | null;
  safetyTier?: string | null;
  reversibilityNote?: string | null;
}
export interface PendingQuestion {
  callId: string;
  question: string;
  options: string[];
  busy?: boolean;
  error?: string;
  answered?: string;
  requestedAt?: string | number | null;
  expiresAt?: string | number | null;
  recommendedIndex?: number | null;
  rationales?: string[];
  multiSelect?: boolean;
  stepHint?: string;
}
interface PipelineLiveStep {
  stepIndex: number;
  stepName: string;
  stepType: string;
  stepStatus: string;
  attempt: number;
  durationMs: number;
  summary: string;
  waitingApprovalCallId?: string;
}
interface PipelineLiveState {
  pipelineId: string;
  pipelineName: string;
  status: string;
  totalSteps: number;
  steps: Record<number, PipelineLiveStep>;
  updatedAt: number;
}
export interface HypothesisEntry extends S.HypothesisUpdated { sequence?: number }
interface ModelPhaseState {
  fromPhase: string;
  toPhase: string;
  model: string;
  reason: string;
  at: number;
}
export type NoticeTone = 'info' | 'success' | 'warn' | 'error';
export interface Notice { text: string; at: number; actionLabel?: string; tone?: NoticeTone }
export interface ModelRetryInfo {
  attempt?: number;
  maxAttempts?: number;
  delayMs?: number;
  reason?: string;
  until: number;
}
export type TaskView = Partial<S.TaskControlServiceTaskContract> & { goal?: string };
/** reducer 在历史重放时也使用这组最小状态，不能依赖 Store 的 UI 或网络动作。 */
export interface ReducerState {
  thread: ThreadState;
  ui: { attentionKind?: string; notice: Notice | null; browserDot?: boolean };
  running?: boolean;
  cancelling?: boolean;
  pausing?: boolean;
  runStartedAt?: number;
  runId?: string | null;
  lastRunId?: string | null;
  turnRuns?: string[];
  runUsage?: RunUsage | null;
  requestReports?: RequestReport[];
  latestContextReport?: RequestReport | null;
  liveOutputTokens?: number;
  modelRetryUntil?: number;
  modelRetry?: ModelRetryInfo | null;
  lastOutcome?: string;
  queueHeld?: boolean;
  pendingInputs: string[];
  queue: string[];
  pendingApprovals: Record<string, PendingApproval>;
  pendingQuestions?: Record<string, PendingQuestion>;
  agents: Record<string, AgentView>;
  task?: TaskView | null;
  planItems?: PlanItem[];
  contextStatus?: ContextStatus | null;
  streamCard?: string | null;
  timeline: TimelineItem[];
  runChangesFetch?: string | null;
  pipelineLive?: PipelineLiveState | null;
  modelPhase?: ModelPhaseState | null;
  hypotheses?: Record<string, HypothesisEntry>;
}
