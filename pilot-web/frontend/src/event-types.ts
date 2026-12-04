/** SSE 事件类型清单（与旧版 EVENT_TYPES 一致，另含回放专用的 user.message）。 */
export const EVENT_TYPES = [
  'run.started',
  'run.usage',
  'model.request',
  'execution.updated',
  'assistant.delta',
  'assistant.preview',
  'assistant.reasoning',
  'assistant.block',
  'assistant.block.preview',
  'context.compacted',
  'plan.updated',
  'run.steered',
  'run.continued',
  'run.retrying',
  'subagent.started',
  'subagent.finished',
  'tool.started',
  'approval.required',
  'approval.resolved',
  'tool.completed',
  'run.failed',
  'run.ended',
  'run.cancelled',
  'run.completed'
] as const;
export type EventType = typeof EVENT_TYPES[number] | 'user.message';
