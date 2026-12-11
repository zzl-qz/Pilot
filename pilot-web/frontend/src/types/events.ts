import type * as S from './server.js';
import type { MessageAttachment } from './runtime.js';

/** 与 EventType 的线上名称、SessionEvent 的 record 载荷一一对应；额外字段兼容旧记录。 */
export interface EventPayloads {
  'approval.required': S.ApprovalRequired & { agentId?: string | null; safetyTier?: string | null; reversibilityNote?: string | null };
  'approval.resolved': S.ApprovalResolved & { reason?: string | null };
  'assistant.block': S.AssistantBlockEvent;
  'assistant.block.preview': S.AssistantBlockPreview;
  'context.compacted': S.ContextCompacted;
  'execution.updated': S.ExecutionUpdated;
  'hypothesis.updated': S.HypothesisUpdated;
  'model.phase': S.ModelPhaseChanged;
  'model.request': S.ModelRequestCompleted;
  'pipeline.updated': S.PipelineUpdated;
  'plan.updated': S.PlanUpdated;
  'run.cancelled': S.RunCancelled;
  'run.completed': S.RunCompleted;
  'run.continued': S.RunContinued;
  'run.ended': S.RunEnded;
  'run.failed': S.RunFailed & { error?: string; reason?: string };
  'run.retrying': S.RunRetrying & { until?: number };
  'run.started': S.RunStarted;
  'run.steered': S.RunSteered & { message?: string };
  'run.usage': S.RunUsageUpdated;
  'subagent.finished': S.SubagentFinished & { id?: string; result?: string };
  'subagent.started': S.SubagentStarted & { id?: string };
  'tool.completed': S.ToolCompleted;
  'tool.started': S.ToolStarted;
  'user.message': { input?: string; text?: string; attachments?: MessageAttachment[]; imagePositions?: number[] };
}
export interface LiveOutput { runId: string; previewId: string; previewOffset: number; baseSequence: number; historyRevision: number; complete: boolean; reasoningStartedAt?: string | null; reasoningFinishedAt?: string | null; blocks: S.AssistantBlockSnapshot[] }
export interface EventMetadata { previewId?: string | null; previewOffset?: number | null; detailAvailable?: boolean; sequence: number; timestamp?: string | number; sessionId?: string; runId?: string | null }
export type EventEnvelope = { [K in keyof EventPayloads]: EventMetadata & { type: K; payload: EventPayloads[K] } }[keyof EventPayloads];
