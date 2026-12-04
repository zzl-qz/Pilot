import type { ReducerState, ThreadState, ThreadRow, TurnRow, PlanRow, UserRow, ToolRow, TimelineInput, TimelineItem, ArbitrationRow, ResultRow, RunUsage } from './types/thread.js';
import type { EventEnvelope, EventMetadata, LiveOutput } from './types/events.js';
import type { MessageAttachment } from './types/runtime.js';
/**
 * SSE 事件 → 线程行模型的纯 reducer。
 *
 * <p>语义与旧版 handleEvent/各 handler 一一对应，只是把「直接改 DOM」换成
 * 「改行模型」。每行带 start/end 序号，供历史窗口裁剪用（与旧版
 * data-history-start/end 相同的边界规则，走 lib/history.js 的纯函数）。
 *
 * <p>作用域约定：这里的 draft 是 store 的<b>根</b> draft——
 * 线程字段一律走 draft.thread（rows/cursor/windowEvents/
 * replaying/history/activityCount），界面字段走 draft.ui（attentionKind 等），
 * 其余为根级运行状态（running/runId/pendingApprovals/...）。
 */
import {
  HISTORY_WINDOW_LIMIT,
  mergeHistoryEvents,
  trimHistoryWindowAtRows
} from './lib/history.js';
import { classifyRunFailure, isEphemeral, isRunEnd, planProgressLabel, type RUN_END_EVENTS } from './lib/events.js';
import {
  applyBlockEvent,
  applyBlockPreview,
  applyLiveBlockSnapshot,
  mergeTurnBlocks,
  settleTurnBlocks,
  syncDerivedTurnFields
} from './lib/assistant-blocks.js';
import { eventTimestamp, parseAsk, parseTimestamp, toolArgsText, toolLabel } from './lib/tool-meta.js';
import { shortAgentId } from './lib/agents.js';
import { preview, estimateTokens, sameUserInput } from './thread-utils.js';
import { splitAttachmentMarkers } from './lib/attachments/attachments.js';

/** 活动流保留上限，与旧版 MAX_TIMELINE_EVENTS 一致。 */
const MAX_TIMELINE_EVENTS = 300;
const DEFAULT_APPROVAL_TIMEOUT_MS = 5 * 60 * 1000;
const DEFAULT_QUESTION_TIMEOUT_MS = 10 * 60 * 1000;

export function activeAttentionKind(draft: {
  pendingApprovals?: Record<string, unknown>;
  pendingQuestions?: Record<string, unknown>;
  pendingArbitrations?: Record<string, unknown>;
  running?: boolean;
}): string {
  if (Object.keys(draft.pendingApprovals || {}).length > 0
    || Object.keys(draft.pendingQuestions || {}).length > 0
    || Object.keys(draft.pendingArbitrations || {}).length > 0) {
    return 'attention';
  }
  return draft.running ? 'running' : 'idle';
}

export const initialThread = (): ThreadState => ({
  /** 行注册表：[{ key, type, start, end, ... }]，显示顺序 = 数组顺序（旧→新）。 */
  rows: [],
  /** 当前渲染的事件窗口（升序），翻页游标与裁剪都用它。 */
  windowEvents: [],
  cursor: 0,
  replaying: false,
  history: { hasMore: false, hasNewer: false, loading: false, forwardError: false, error: false, pageSize: 80, loadId: 0 },
  activityCount: 0
});

/** 计划跟着当前这段用户消息走。上一问的计划卡片留在原处，不再被后来的更新改掉。 */
export function planInOpenSegment(rows: readonly ThreadRow[]): PlanRow | null {
  for (let i = rows.length - 1; i >= 0; i -= 1) {
    const row = rows[i];
    if (row.type === 'user') {
      return null;
    }
    if (row.type === 'plan') {
      return row;
    }
  }
  return null;
}

/** 子智能体可能挂在更早的回合上，完成事件不能只看最后一轮。 */
function turnWithAgent(draft: ReducerState, id: string | null | undefined): TurnRow | null {
  return draft.thread.rows.findLast((row): row is TurnRow => row.type === 'turn' && !!id && !!row.agents?.[id]) ?? null;
}

function openTurn(draft: ReducerState): TurnRow | null {
  const rows = draft.thread.rows;
  for (let i = rows.length - 1; i >= 0; i -= 1) {
    const row = rows[i];
    if (row.type === 'user') {
      return null;
    }
    if (row.type === 'turn') {
      return row;
    }
  }
  return null;
}

/** 按 runId 找回那一次运行的回合。对不上就留空，不拿「最后一轮」凑。 */
function turnForRun(draft: ReducerState, runId: string | null | undefined): TurnRow | null {
  return draft.thread.rows.findLast((row): row is TurnRow => row.type === 'turn' && !!runId && row.runIds?.includes(runId)) ?? null;
}

/** 工具结果要回到发起它的那一轮。新一轮已经开了之后，不能写到更靠后的空回合上。 */
function turnOwning(draft: ReducerState, callId: string | null | undefined): TurnRow | null {
  const rows = draft.thread.rows;
  return rows.findLast((row): row is TurnRow => row.type === 'turn' && !!callId && !!row.toolIndex?.[callId])
    ?? rows.findLast(row => row.type === 'turn') ?? null;
}

function ensureTurn(draft: ReducerState, eventRunId?: string | null): TurnRow {
  const thread = draft.thread;
  const runId = eventRunId || draft.runId;
  let turn = openTurn(draft);
  if (!turn) {
    turn = {
      key: `turn:${runId || 'live'}:${thread.cursor}`,
      type: 'turn',
      runIds: runId ? [runId] : [],
      start: thread.cursor,
      end: thread.cursor,
      tools: [],
      toolIndex: {},
      thinking: null,
      commentaries: [],
      reply: { text: '', preview: '', live: false, needsBreak: false, breakReason: '', committed: '' },
      stats: null,
      agents: {}
    };
    thread.rows.push(turn);
  } else if (runId && !turn.runIds.includes(runId)) {
    turn.runIds.push(runId);
  }
  return turn;
}

/**
 * 运行已经结束，却还挂在「运行中」的工具行：不可能再等到 tool.completed 了
 * （事件丢失、进程被中断、或整轮被取消）。留着转圈会让人以为卡死，统一收成中断态。
 */
function settleTurn(turn: TurnRow, finishedAt: number) {
  for (let index = 0; index < (turn.tools || []).length; index += 1) {
    const tool = turn.tools[index];
    if (tool.status !== 'run' && tool.status !== 'wait') {
      continue;
    }
    // 整段替换，避免数组项和 toolIndex 各留一份还在转的旧对象。
    const stopped = {
      ...tool,
      status: 'interrupted' as const,
      meta: tool.meta || '未返回结果',
      finishedAt
    };
    turn.tools[index] = stopped;
    turn.toolIndex[tool.callId] = stopped;
  }
  for (const agent of Object.values(turn.agents || {})) {
    if (agent.status === 'running') {
      agent.status = 'stopped';
      agent.finishedAt = agent.finishedAt || finishedAt;
    }
    for (const tool of agent.tools || []) {
      if (tool.status === 'run' || tool.status === 'wait') {
        tool.status = 'interrupted';
      }
    }
  }
  if (turn.stats?.startedAt && !turn.stats.finishedAt) {
    turn.stats = { ...turn.stats, finishedAt };
  }
  if (turn.thinking?.live) {
    turn.thinking.live = false;
    turn.thinking.finishedAt = turn.thinking.finishedAt || finishedAt;
  }
  settleTurnBlocks(turn, finishedAt, false);
}

/** 会话已经不在跑：每一段里还转着的工具、思考和用量都停在结束时刻，不再用「现在」继续加秒。 */
export function settleStoppedWork(draft: ReducerState, finishedAt = Date.now()) {
  if (draft.running) {
    return;
  }
  // 刷新中途的草稿状态可能还没有 rows；不能在这里抛错把整次同步打成失败。
  const rows = draft.thread?.rows;
  if (!Array.isArray(rows)) {
    return;
  }
  for (const row of rows) {
    if (row.type === 'turn') {
      settleTurn(row, finishedAt);
      row.reply.live = false;
      row.reply.preview = '';
      for (const agent of Object.values(row.agents || {})) {
        if (draft.agents?.[agent.id]) draft.agents[agent.id] = { ...agent };
      }
    }
  }
  if (draft.runUsage && !draft.runUsage.finishedAt) {
    draft.runUsage.finishedAt = finishedAt;
  }
  draft.pendingApprovals = {};
  draft.pendingQuestions = {};
  draft.pendingArbitrations = {};
  for (const [id, agent] of Object.entries(draft.agents || {})) {
    if (agent.status === 'running') draft.agents[id] = { ...agent, status: 'stopped', finishedAt: agent.finishedAt || finishedAt };
  }
}

/** Immer 会分离数组与索引里的对象引用，更新工具后显式同步两个视图。 */
function syncToolRow(turn: TurnRow, tool: ToolRow) {
  for (let index = 0; index < turn.tools.length; index++) {
    if (turn.tools[index]?.callId === tool.callId) {
      turn.tools[index] = { ...turn.tools[index], ...tool };
    }
  }
  turn.toolIndex[tool.callId] = { ...tool };
}

function settleRun(draft: ReducerState, event: EventMetadata) {
  // runId 对不上时，才落到当前这段还开着的回合。
  const turn = turnForRun(draft, event.runId) || openTurn(draft);
  const finishedAt = eventTimestamp(event);
  draft.lastRunId = event.runId || draft.lastRunId;
  draft.running = false;
  draft.cancelling = false;
  draft.runStartedAt = 0;
  if (draft.runUsage) draft.runUsage.finishedAt = finishedAt;
  if (turn) {
    if (turn.stats || draft.runUsage) turn.stats = { ...(turn.stats || draft.runUsage), finishedAt };
    if (turn.thinking?.live) {
      turn.thinking.live = false;
      turn.thinking.finishedAt = finishedAt;
    }
    if ((event as { type?: string }).type === 'run.cancelled') {
      settleTurnBlocks(turn, finishedAt, true);
    }
    turn.end = event.sequence;
  }
  settleStoppedWork(draft, finishedAt);
  return turn;
}

const OUTCOME_LABELS: Record<string, string> = {
  WAITING: '等待外部事件', NEED_INPUT: '需要输入', UNVERIFIED: '结果未验证',
  NO_PROGRESS: '暂无有效进展', REVIEW_UNAVAILABLE: '核验暂不可用'
};

const ENDED_OUTCOME_TITLES: Record<string, string> = {
  BLOCKED: '任务遇到阻塞',
  NEED_INPUT: '等待补充信息',
  WAITING: '等待外部事件',
  BUDGET_LIMITED: '本轮已达预算',
  NO_PROGRESS: '暂无有效进展',
  REVIEW_UNAVAILABLE: '核验暂不可用',
  VERIFICATION_FAILED: '验证未通过',
  PARTIAL: '本轮部分交付'
};

function describeRunFailure(failure: ReturnType<typeof classifyRunFailure>, code: string): { title: string; status: string } {
  const label = OUTCOME_LABELS[failure.outcome];
  if (label) return { title: `本轮结束 · ${label}`, status: label };
  if (failure.incomplete) return { title: '还有步骤没做完', status: '可继续' };
  if (failure.blocked) return { title: '任务遇到阻塞', status: '遇到阻塞' };
  if (failure.budgetLimited) return { title: '本轮已达预算', status: '已达预算' };
  if (failure.paused) return { title: '本轮已暂停', status: '可继续' };
  if (failure.interrupted) return { title: '运行已中断', status: '已中断' };
  if (failure.cancelled) return { title: '本轮已取消', status: '已取消' };
  return { title: `运行失败 · ${code || 'ERROR'}`, status: '失败' };
}

function subagentOutcome(isOk: boolean, isPartial: boolean) {
  if (isOk) return { agentStatus: 'done', tone: 'ok', status: '完成' };
  if (isPartial) return { agentStatus: 'partial', tone: 'warn', status: '阶段交付' };
  return { agentStatus: 'failed', tone: 'err', status: '失败' };
}

const BUDGET_STATUS: Record<string, { status: string; tone: string }> = {
  stopped: { status: '软停止', tone: 'warn' },
  completed: { status: '完成', tone: 'ok' }
};

function appendRunResult(draft: ReducerState, event: Extract<EventEnvelope, { type: typeof RUN_END_EVENTS[number] }>, live: boolean) {
  const turn = settleRun(draft, event);
  const result: ResultRow = {
    key: `result:${event.runId || event.sequence}`,
    type: 'result',
    tone: 'text',
    title: '执行结束',
    detail: null,
    changedFiles: [],
    runIds: event.runId ? [event.runId] : [],
    start: event.sequence,
    end: event.sequence
  };
  let attention = 'idle';
  let status: string;
  if (event.type === 'run.completed') {
    draft.lastOutcome = 'completed';
    result.outcome = 'COMPLETED';
    result.detail = event.payload?.summary || null;
    if (turn?.runIds?.length) result.runIds = turn.runIds;
    status = '结束';
    attention = 'done';
  } else if (event.type === 'run.cancelled') {
    Object.assign(result, { tone: 'warn', title: '运行已取消', detail: event.payload?.reason || null, outcome: 'CANCELLED', resumable: true });
    status = '取消';
  } else if (event.type === 'run.ended') {
    // 部分交付/阻塞/等用户：不是失败，卡片必须带改动与下一步。
    const ended = event.payload;
    const outcome = String(ended.outcome || 'PARTIAL');
    result.outcome = outcome;
    Object.assign(result, {
      tone: 'warn',
      title: ENDED_OUTCOME_TITLES[outcome] || '本轮结束',
      detail: ended.summary || null,
      changedFiles: (ended.changedFiles || []).map(path => ({ path, countsKnown: false })),
      resumable: ended.resumable !== false
    });
    status = result.resumable ? '可继续' : '结束';
    draft.lastOutcome = outcome;
    if (outcome === 'COMPLETED') attention = 'done';
    else if (result.resumable) attention = 'attention';
    else attention = 'error';
  } else {
    const code = String(event.payload?.code || '');
    const failure = classifyRunFailure(code);
    result.outcome = failure.outcome || code;
    const summary = describeRunFailure(failure, code);
    result.title = summary.title;
    status = summary.status;
    result.tone = failure.resumable || failure.cancelled ? 'warn' : 'error';
    result.detail = event.payload?.message || event.payload?.error || null;
    // NEED_INPUT 需要补充信息，隐藏原样继续的按钮。
    result.resumable = failure.resumable && code !== 'NEED_INPUT';
    result.errorCode = code || null;
    draft.lastOutcome = failure.outcome || code;
    if (failure.cancelled || failure.paused) attention = 'idle';
    else if (failure.resumable || code === 'NEED_INPUT') attention = 'attention';
    else attention = 'error';
  }
  pushRow(draft, result);
  if (live) {
    draft.ui.attentionKind = attention;
    draft.runChangesFetch = event.runId;
  }
  record(draft, event, {
    kind: 'run', tone: result.tone, status,
    title: event.type === 'run.completed' ? '运行结束' : result.title,
    detail: result.detail
  });
}

/** 正文或工具出来了，思考块就该收起（旧版 settleReasoning），秒数保留。 */
function settleThinking(turn: TurnRow, event: EventMetadata) {
  if (turn.thinking && turn.thinking.live) {
    turn.thinking.live = false;
    turn.thinking.finishedAt = eventTimestamp(event);
  }
}

function pushRow(draft: ReducerState, row: ThreadRow) {
  row.start = row.start ?? draft.thread.cursor;
  row.end = row.end ?? draft.thread.cursor;
  draft.thread.rows.push(row);
}

function formatBudgetCount(value: unknown) {
  const count = Number(value);
  return Number.isFinite(count) ? Math.max(0, count).toLocaleString() : '0';
}

function record(draft: ReducerState, event: EventEnvelope, entry: TimelineInput) {
  if (event.type !== 'assistant.delta' && event.type !== 'assistant.preview') {
    draft.streamCard = null;
  }
  // 活动流是 append-only 的，长任务不裁剪就会一屏几百条 <li> 陪着每帧重渲染
  while (draft.timeline.length >= MAX_TIMELINE_EVENTS) {
    draft.timeline.shift();
  }
  draft.thread.activityCount += 1;
  const item: TimelineItem = {
    key: `${event.type}:${event.sequence}:${draft.thread.activityCount}`,
    dispatchId: entry.dispatchId || null,
    kind: entry.kind,
    tone: entry.tone,
    status: entry.status,
    title: entry.title ?? null,
    detail: entry.detail ?? null,
    foot: entry.foot ?? null,
    sequence: event.sequence,
    type: event.type,
    timestamp: event.timestamp,
    actions: entry.actions || false,
    callId: entry.callId || null
  };
  if ((event.type === 'assistant.delta' || event.type === 'assistant.preview') && draft.streamCard) {
    const last = draft.timeline[draft.timeline.length - 1];
    if (last) {
      last.detail = preview((last._stream || '') + (entry.detail || ''), 160);
      last._stream = (last._stream || '') + (entry.detail || '');
      return;
    }
  }
  if (event.type === 'assistant.delta' || event.type === 'assistant.preview') {
    draft.streamCard = item.key;
    item._stream = entry.detail || '';
  }
  draft.timeline.push(item);
}

/** 用户消息行（run.started 的 input / user.message 回放 / 乐观发送共用）。 */
export function appendUserRow(draft: ReducerState, text: string, sequence: number | null | undefined, { attachments = [], imagePositions = [], pendingKey = null }: { attachments?: MessageAttachment[]; imagePositions?: number[]; pendingKey?: string | null } = {}): UserRow {
  const thread = draft.thread;
  const row: UserRow = {
    key: pendingKey || (Number.isFinite(sequence) ? `message:${sequence}` : `message:p${thread.activityCount}`),
    type: 'user',
    sequence: Number.isFinite(sequence) ? sequence! : null,
    text,
    attachments,
    imagePositions,
    start: sequence ?? thread.cursor,
    end: sequence ?? thread.cursor
  };
  thread.rows.push(row);
  return row;
}

function stampLastUserRow(draft: ReducerState, sequence: number, text: string, attachments: MessageAttachment[], imagePositions: number[]) {
  const rows = draft.thread.rows;
  for (let i = rows.length - 1; i >= 0; i -= 1) {
    const row = rows[i];
    if (row.type === 'user' && row.sequence == null && Number.isFinite(sequence)) {
        row.sequence = sequence;
        row.key = `message:${sequence}`;
        row.start = sequence;
        row.end = sequence;
        row.text = text;
        row.attachments = attachments;
        row.imagePositions = imagePositions;
        return;
    }
  }
}

function replaceReasoning(turn: TurnRow, text: string) {
  if (!turn.thinking && text) turn.thinking = { text: '', live: true, action: '' };
  if (!turn.thinking) return;
  const previous = turn.thinking.preview || '';
  if (previous && turn.thinking.text.endsWith(previous)) turn.thinking.text = turn.thinking.text.slice(0, -previous.length);
  turn.thinking.text += text;
  turn.thinking.preview = text;
}

export function restoreLiveOutput(draft: ReducerState, snapshot: LiveOutput) {
  if (snapshot.baseSequence !== draft.thread.cursor) throw new Error('临时输出与正式历史不匹配');
  if (snapshot.runId && draft.runId && snapshot.runId !== draft.runId) throw new Error('临时输出运行不匹配');
  const startedAt = parseTimestamp(snapshot.reasoningStartedAt);
  const finishedAt = parseTimestamp(snapshot.reasoningFinishedAt);
  const hasBlocks = Array.isArray(snapshot.blocks) && snapshot.blocks.length > 0;
  const turn = openTurn(draft) || (snapshot.text || snapshot.reasoning || hasBlocks || startedAt != null ? ensureTurn(draft, snapshot.runId) : null);
  if (turn) {
    if (hasBlocks) {
      applyLiveBlockSnapshot(turn, snapshot.blocks, { runId: snapshot.runId, timestamp: startedAt ?? Date.now() });
    } else if (!turn.hasNativeBlocks) {
      turn.reply.preview = snapshot.text;
      if (snapshot.text) turn.reply.live = true;
      replaceReasoning(turn, snapshot.reasoning);
    }
    if (startedAt != null) {
      turn.thinking ??= { text: '', live: true, action: '' };
      turn.thinking.startedAt = turn.thinking.startedAt == null ? startedAt : Math.min(turn.thinking.startedAt, startedAt);
      turn.thinking.finishedAt = finishedAt ?? null;
      turn.thinking.live = finishedAt == null;
      turn.thinking.action = '';
    } else if (turn.thinking && (snapshot.text || turn.reply.preview)) {
      // 旧服务端没有计时元数据：仍能判断正文已经开始，但不伪造思考时长。
      turn.thinking.live = false;
    }
    draft.liveOutputTokens = estimateTokens((turn.reply.text || '') + (turn.reply.preview || ''));
  }
  draft.thread.previewId = snapshot.previewId;
  draft.thread.previewOffset = snapshot.previewOffset;
}

export function applyEvent(draft: ReducerState, event: EventEnvelope, { live }: { live: boolean }) {
  const thread = draft.thread;
  const ephemeral = isEphemeral(event.type);
  if (ephemeral && event.previewId && event.previewOffset != null) {
    if (thread.previewId === event.previewId && event.previewOffset <= (thread.previewOffset || 0)) return;
    thread.previewId = event.previewId; thread.previewOffset = event.previewOffset;
  }
  // 流式增量只用于界面，不推进游标（否则重连后正式事件会被判成重复而丢掉）
  if (!ephemeral) {
    thread.cursor = Math.max(thread.cursor, Number(event.sequence) || thread.cursor);
  }

  switch (event.type) {
    case 'user.message': {
      const payload = event.payload || {};
      appendUserRow(draft, payload.input || payload.text || '', event.sequence, {
        attachments: payload.attachments || [],
        imagePositions: payload.imagePositions || []
      });
      record(draft, event, { kind: 'run', tone: 'text', status: '提问', title: null, detail: preview(payload.input || payload.text || '', 160) });
      break;
    }

    case 'run.started': {
      draft.lastOutcome = '';
      draft.queueHeld = false;
      draft.running = true;
      const startedAt = eventTimestamp(event);
      draft.runStartedAt = startedAt;
      draft.requestReports = [];
      draft.cancelling = false;
      draft.runId = event.runId || draft.runId;
      draft.turnRuns = event.runId ? [event.runId] : [];
      draft.runUsage = {
        runId: draft.runId,
        startedAt,
        finishedAt: null,
        modelRequests: 0,
        inputTokens: 0,
        outputTokens: 0,
        contextTokens: 0,
        contextLimit: Number(draft.contextStatus?.limitTokens || 1),
        exact: false,
        reported: false
      };
      draft.liveOutputTokens = 0;
      draft.modelRetryUntil = 0;
      if (live) {
        draft.ui.notice = null;
        draft.ui.attentionKind = 'running';
      }
      const payload = event.payload || {};
      const input = payload.input || '';
      const parsedInput = splitAttachmentMarkers(input);
      const pendingRow = draft.thread.rows.findLast((row): row is UserRow => row.type === 'user' && row.sequence == null);
      const receivedNames = [...parsedInput.files, ...(payload.attachments || [])].map(item => item.name).filter(Boolean).sort();
      const pendingNames = (pendingRow?.attachments || []).map(item => item.name).filter(Boolean).sort();
      const sameAttachments = receivedNames.length > 0 && receivedNames.length === pendingNames.length
        && receivedNames.every((name, index) => name === pendingNames[index]);
      const inputForMatch = parsedInput.files.length ? parsedInput.body : input;
      if (draft.pendingInputs.length && (sameUserInput(draft.pendingInputs[0], inputForMatch) || sameAttachments)) {
        draft.pendingInputs.shift();
        stampLastUserRow(draft, event.sequence, input, payload.attachments || [], payload.imagePositions || []);
      } else {
        const queued = draft.queue.length > 0 && sameUserInput(draft.queue[0], input);
        if (queued) draft.queue.shift();
        if (queued || input) appendUserRow(draft, input, event.sequence, {
          attachments: payload.attachments || [],
          imagePositions: payload.imagePositions || []
        });
      }
      ensureTurn(draft, event.runId);
      record(draft, event, { kind: 'run', tone: 'run', status: '开始', title: '运行开始', detail: input || null });
      if (live) {
        draft.promoteBlank = { input };
      }
      break;
    }

    case 'model.request': {
      const report = event.payload?.report;
      if (!report?.id) break;
      const current = !draft.runId || !event.runId || event.runId === draft.runId;
      const compaction = String(event.runId || '').startsWith('compact_');
      if (current || compaction) {
        const reports = draft.requestReports || [];
        if (!reports.some(item => item.id === report.id)) draft.requestReports = [...reports, report].slice(-200);
        if (report.purpose === 'main' && (!draft.latestContextReport || report.startedAt >= draft.latestContextReport.startedAt!))
          draft.latestContextReport = report;
      }
      if (!compaction) {
        const turn = draft.thread.rows.findLast((row): row is TurnRow => row.type === 'turn' && row.runIds.includes(event.runId!)) || (current ? ensureTurn(draft, event.runId) : null);
        if (turn && !(turn.requests || []).some(item => item.id === report.id)) turn.requests = [...(turn.requests || []), report].slice(-200);
      }
      break;
    }

    case 'run.usage': {
      const payload = event.payload || {};
      if (String(event.runId || '').startsWith('compact_')) {
        draft.runUsage = { ...payload, runId: event.runId, reported: true };
        break;
      }
      if (!draft.runUsage || (event.runId && draft.runUsage.runId && event.runId !== draft.runUsage.runId)) {
        draft.runUsage = {
          runId: event.runId || draft.runId,
          startedAt: draft.running && draft.runStartedAt ? draft.runStartedAt : eventTimestamp(event),
          finishedAt: null
        };
      }
      if (draft.running) {
        draft.runUsage.finishedAt = null;
        if (draft.runStartedAt && (!draft.runUsage.startedAt || draft.runUsage.startedAt > draft.runStartedAt)) {
          draft.runUsage.startedAt = draft.runStartedAt;
        }
      }
      Object.assign(draft.runUsage, {
        modelRequests: Number(payload.modelRequests || 0),
        inputTokens: Number(payload.inputTokens || 0),
        outputTokens: Number(payload.outputTokens || 0),
        // 命中缓存的输入 token，与 inputTokens 同口径；端点不返回时为 0
        cachedInputTokens: Number(payload.cachedInputTokens || 0),
        contextTokens: Number(payload.contextTokens || 0),
        contextLimit: Math.max(1, Number(payload.contextLimit || 1)),
        exact: Boolean(payload.exact),
        details: payload.details || null,
        reported: true
      });
      draft.liveOutputTokens = 0;
      const turn = ensureTurn(draft, event.runId);
      turn.stats = { ...draft.runUsage };
      draft.contextStatus = {
        ...(draft.contextStatus || {}),
        usedTokens: draft.runUsage.contextTokens,
        limitTokens: draft.runUsage.contextLimit,
        percent: Math.min(100, Math.round(draft.runUsage.contextTokens! / draft.runUsage.contextLimit! * 100)),
        estimated: true,
        canCompact: false
      };
      record(draft, event, { kind: 'run', tone: 'ok', status: '用量', title: null, detail: null });
      break;
    }

    case 'assistant.block.preview': {
      const turn = ensureTurn(draft, event.runId);
      applyBlockPreview(turn, event.payload, {
        runId: event.runId,
        sequence: event.sequence,
        timestamp: eventTimestamp(event)
      });
      draft.liveOutputTokens = estimateTokens((turn.reply.text || '') + (turn.reply.preview || ''));
      if (event.payload?.kind === 'text' && event.payload?.delta) settleThinking(turn, event);
      break;
    }

    case 'assistant.block': {
      const turn = ensureTurn(draft, event.runId);
      applyBlockEvent(turn, event.payload, {
        runId: event.runId,
        sequence: event.sequence,
        timestamp: eventTimestamp(event),
        detailAvailable: event.detailAvailable
      });
      draft.liveOutputTokens = estimateTokens((turn.reply.text || '') + (turn.reply.preview || ''));
      if (event.payload?.kind === 'text' && !event.payload?.aborted) {
        settleThinking(turn, event);
        record(draft, event, { kind: 'run', tone: 'text', status: '增量', title: null, detail: preview(event.payload?.text || event.payload?.delta || '', 160) });
      }
      break;
    }

    case 'assistant.preview': {
      // 请求重试或输出被判为逐行复读：上一次尝试的片段作废，既不进正文也不进活动流。
      if (event.payload?.reset) {
        const previous = openTurn(draft);
        if (previous && !previous.hasNativeBlocks) {
          previous.reply.preview = '';
          draft.liveOutputTokens = estimateTokens(previous.reply.text || '');
        }
        break;
      }
      // 预览只是「模型还在吐字」，落库的 assistant.delta 才是正文：两段不能都往正文里接。
      const turn = ensureTurn(draft, event.runId);
      if (turn.hasNativeBlocks) break;
      turn.reply.preview = (turn.reply.preview || '') + (event.payload?.text || '');
      turn.reply.live = true;
      draft.liveOutputTokens = estimateTokens((turn.reply.text || '') + (turn.reply.preview || ''));
      if (event.payload?.text) settleThinking(turn, event);
      record(draft, event, { kind: 'run', tone: 'text', status: '增量', title: null, detail: preview(event.payload?.text || '', 160) });
      break;
    }

    case 'assistant.delta': {
      const turn = ensureTurn(draft, event.runId);
      if (turn.hasNativeBlocks) {
        if (turn.thinking) turn.thinking.preview = '';
        thread.previewId = ''; thread.previewOffset = 0;
        settleThinking(turn, event);
        break;
      }
      turn.reply.text += event.payload?.text || '';
      turn.replySequence = event.sequence;
      if (turn.thinking) turn.thinking.preview = '';
      thread.previewId = ''; thread.previewOffset = 0;
      turn.reply.preview = '';
      turn.reply.live = true;
      draft.liveOutputTokens = estimateTokens(turn.reply.text);
      settleThinking(turn, event);
      record(draft, event, { kind: 'run', tone: 'text', status: '增量', title: null, detail: preview(event.payload?.text || '', 160) });
      break;
    }

    case 'assistant.reasoning': {
      const turn = openTurn(draft);
      if (turn?.hasNativeBlocks) break;
      if (event.payload?.reset) {
        if (turn) replaceReasoning(turn, '');
        break;
      }
      const activeTurn = turn || ensureTurn(draft, event.runId);
      if (activeTurn.hasNativeBlocks) break;
      const text = event.payload?.text || '';
      if (!text) break;
      if (!activeTurn.thinking) {
        activeTurn.thinking = { text: '', live: true, action: '', startedAt: eventTimestamp(event), finishedAt: null };
      }
      activeTurn.thinking.live = true;
      activeTurn.thinking.finishedAt = null;
      activeTurn.thinking.action = '';
      activeTurn.thinking.text += text;
      activeTurn.thinking.preview = (activeTurn.thinking.preview || '') + text;
      break;
    }

    case 'tool.started': {
      const turn = ensureTurn(draft, event.runId);
      // 调工具前那句还在往外吐的「我先去看…」保留为只增不删的过程说明（append-only），
      // 不再清空后塞进折叠思考块，避免气泡凭空消失引发整页高度塌陷。
      if (!turn.hasNativeBlocks) {
        const commentary = `${turn.reply.text || ''}${turn.reply.preview || ''}`.trim();
        if (turn.reply.live && commentary) {
          turn.commentaries ??= [];
          if (turn.commentaries[turn.commentaries.length - 1] !== commentary) {
            turn.commentaries.push(commentary);
          }
          turn.reply = { text: '', preview: '', live: false, needsBreak: true, breakReason: '', committed: turn.reply.committed };
        }
      }
      // 思考块的摘要行显示「思考中 12 秒 · 执行命令」这种当前动作
      if (turn.thinking && turn.thinking.live) {
        turn.thinking.action = toolLabel(event.payload?.name);
      }
      if (event.payload?.name === 'browser') {
        draft.ui.browserDot = true;
      }
      if (event.payload?.name === 'ask_user') {
        const parsedAsk = parseAsk(event.payload?.summary || '');
        if (parsedAsk && event.payload?.callId) {
          const requestedAt = eventTimestamp(event);
          (draft.pendingQuestions ??= {})[event.payload.callId] = {
            callId: event.payload.callId,
            question: parsedAsk.question,
            options: parsedAsk.options,
            requestedAt,
            expiresAt: requestedAt + DEFAULT_QUESTION_TIMEOUT_MS
          };
          if (live) {
            draft.ui.attentionKind = 'attention';
          }
        }
      }
      const owner = event.payload?.agentId ? draft.agents[event.payload.agentId] : null;
      const row = {
        callId: event.payload.callId,
        name: event.payload.name,
        args: event.payload.summary || '',
        status: 'run',
        meta: '',
        body: '',
        // 记录开始时间：慢工具（大目录 grep、npm test）要能显示「已跑 N 秒」，
        // 否则一个不动的转圈看起来就是卡死
        startedAt: eventTimestamp(event),
        agentId: event.payload.agentId || null,
        runId: event.runId || null
      };
      turn.tools.push(row);
      turn.toolIndex[row.callId] = row;
      if (owner) {
        const shownArgs = toolArgsText(event.payload.name, row.args);
        owner.latest = `${toolLabel(event.payload.name)} ${shownArgs}`.trim().slice(0, 64);
      }
      record(draft, event, {
        kind: 'tool', tone: 'tool', status: '运行中',
        title: `${owner ? `@${owner.id?.slice(0, 8)} ` : ''}${toolLabel(event.payload.name)} · ${toolArgsText(event.payload.name, event.payload.summary)}`,
        detail: null
      });
      break;
    }

    case 'tool.completed': {
      const turn = turnOwning(draft, event.payload?.callId);
      const failed = String(event.payload?.resultSummary || '').startsWith('ERROR');
      const row = turn?.toolIndex?.[event.payload?.callId];
      if (row) {
        row.status = failed ? 'error' : 'ok';
        row.meta = `${event.payload.latencyMs} ms`;
        row.body = event.payload.resultSummary || '';
        row.detailSequence = event.detailAvailable ? event.sequence : undefined;
        syncToolRow(turn!, row);
      }
      if (event.payload?.callId && draft.pendingQuestions?.[event.payload.callId]) {
        delete draft.pendingQuestions[event.payload.callId];
        if (!live || draft.running) {
          draft.ui.attentionKind = activeAttentionKind(draft);
        }
      }
      record(draft, event, {
        kind: 'tool', tone: failed ? 'error' : 'ok', status: failed ? '失败' : '完成',
        title: event.payload?.callId, detail: event.payload?.resultSummary, foot: `${event.payload?.latencyMs} ms`
      });
      break;
    }

    case 'approval.required': {
      const turn = ensureTurn(draft, event.runId);
      draft.ui.attentionKind = 'attention';
      const requestedAt = eventTimestamp(event);
      const row = {
        callId: event.payload.callId,
        name: event.payload.name,
        args: event.payload.argsSummary || '',
        status: 'wait',
        meta: '',
        body: '',
        agentId: event.payload.agentId || null
      };
      if (turn.toolIndex[row.callId]) {
        syncToolRow(turn, row);
      } else {
        turn.tools.push(row);
        turn.toolIndex[row.callId] = { ...row };
      }
      draft.pendingApprovals[event.payload.callId] = {
        callId: event.payload.callId,
        agent: event.payload.agentId || null,
        name: event.payload.name,
        args: event.payload.argsSummary,
        requestedAt,
        expiresAt: requestedAt + DEFAULT_APPROVAL_TIMEOUT_MS,
        structuredArgs: event.payload.args || null
      };
      record(draft, event, {
        kind: 'approval', tone: 'warn', status: '待审批',
        title: `${toolLabel(event.payload.name)} · ${toolArgsText(event.payload.name, event.payload.argsSummary)}`,
        detail: '需要你批准后才能执行', actions: true, callId: event.payload.callId
      });
      break;
    }

    case 'approval.resolved': {
      const approved = event.payload?.decision === 'APPROVED';
      const pending = draft.pendingApprovals[event.payload?.callId];
      if (pending) {
        delete draft.pendingApprovals[event.payload.callId];
        if (!live || Object.keys(draft.pendingApprovals).length === 0) {
          draft.ui.attentionKind = activeAttentionKind(draft);
        }
      }
      const turn = turnOwning(draft, event.payload?.callId);
      const row = turn?.toolIndex?.[event.payload?.callId];
      if (row) {
        row.status = approved ? 'run' : 'error';
        row.meta = approved ? '已批准' : '已拒绝';
        syncToolRow(turn!, row);
      }
      const reason = typeof event.payload?.reason === 'string' ? event.payload.reason.trim() : '';
      record(draft, event, {
        kind: 'approval', tone: approved ? 'ok' : 'error',
        status: approved ? '已批准' : '已拒绝', title: event.payload?.callId, detail: reason || null
      });
      break;
    }

    case 'run.completed':
    case 'run.failed':
    case 'run.ended':
    case 'run.cancelled':
      appendRunResult(draft, event, live);
      break;

    case 'run.steered': {
      const previous = openTurn(draft);
      if (previous) {
        // 引导会在用户消息后新开一段。旧段里还在转的工具必须先停住，否则会一直加秒。
        settleTurn(previous, eventTimestamp(event));
        previous.reply.live = false;
        previous.reply.preview = '';
      }
      appendUserRow(draft, event.payload?.input || '', event.sequence, { attachments: event.payload?.attachments || [], imagePositions: event.payload?.imagePositions || [] }).steered = true;
      draft.queueHeld = false;
      // 旧的「继续执行」按钮作废
      for (const row of draft.thread.rows) {
        if (row.type === 'result') {
          row.continued = true;
        }
      }
      record(draft, event, { kind: 'run', tone: 'ok', status: '引导', title: '引导已生效', detail: event.payload?.message || null });
      break;
    }

    case 'run.retrying': {
      draft.modelRetryUntil = Number(event.payload?.until || 0) || eventTimestamp(event) + 15000;
      record(draft, event, { kind: 'run', tone: 'warn', status: '重试', title: '模型暂时不可用，自动重试中', detail: null });
      break;
    }

    case 'run.continued': {
      for (let i = draft.thread.rows.length - 1; i >= 0; i -= 1) {
        const row = draft.thread.rows[i];
        if (row.type === 'result') {
          row.continued = true;
          break;
        }
      }
      if (event.runId) draft.runId = event.runId;
      ensureTurn(draft, event.runId);
      draft.running = true;
      draft.runStartedAt = eventTimestamp(event);
      record(draft, event, { kind: 'run', tone: 'run', status: '继续', title: '继续执行', detail: null });
      break;
    }

    case 'context.compacted': {
      draft.latestContextReport = null;
      const payload = event.payload || {};
      pushRow(draft, {
        key: `compaction:${event.sequence}`,
        type: 'compaction',
        coveredMessages: payload.coveredMessages || 0,
        charactersBefore: payload.charactersBefore || 0,
        charactersAfter: payload.charactersAfter || 0,
        summary: payload.summary || '（摘要为空）',
        start: event.sequence, end: event.sequence
      });
      record(draft, event, { kind: 'run', tone: 'ok', status: '压缩', title: '上下文已压缩', detail: null });
      break;
    }

    case 'plan.updated': {
      const items = Array.isArray(event.payload?.plan) ? event.payload.plan : [];
      const existing = planInOpenSegment(draft.thread.rows);
      if (existing) {
        existing.items = items;
        existing.end = event.sequence;
      } else {
        pushRow(draft, { key: `plan:${event.sequence}`, type: 'plan', items, start: event.sequence, end: event.sequence });
      }
      draft.planItems = items;
      const done = items.filter((item) => (item.status || '') === 'completed' || item.status === 'done').length;
      record(draft, event, {
        kind: 'run', tone: 'ok', status: '计划',
        title: `计划更新${planProgressLabel(done, items.length)}`, detail: null
      });
      break;
    }

    case 'subagent.started': {
      const turn = ensureTurn(draft, event.runId);
      const payload = event.payload || {};
      const id = payload.agentId || payload.id;
      if (id) {
        const existing = turn.agents[id];
        const next = {
          ...(existing || { tools: [], result: '' }),
          id,
          name: payload.name || existing?.name || '',
          task: payload.task || existing?.task || '',
          status: 'running',
          startedAt: existing?.startedAt || eventTimestamp(event),
          childSessionId: payload.childSessionId || existing?.childSessionId,
          role: payload.role || existing?.role,
          mode: payload.mode || existing?.mode,
          isolation: payload.isolation || existing?.isolation,
          worktreeBranch: payload.worktreeBranch || existing?.worktreeBranch,
          background: payload.background ?? existing?.background,
          ownedPaths: Array.isArray(payload.ownedPaths) ? payload.ownedPaths : existing?.ownedPaths
        };
        turn.agents[id] = next;
        draft.agents[id] = next;
      }
      record(draft, event, { kind: 'run', tone: 'run', status: '启动', title: `子智能体启动 · ${payload.name || shortAgentId(payload.agentId) || '子任务'}`, detail: payload.task || null });
      break;
    }

    case 'subagent.finished': {
      const payload = event.payload || {};
      const id = payload.agentId || payload.id;
      const turn = turnWithAgent(draft, id);
      const agent = id ? turn?.agents?.[id] || draft.agents[id] : undefined;
      const outcome = subagentOutcome(payload.ok !== false, Boolean(payload.partial));
      if (agent && id) {
        agent.status = outcome.agentStatus;
        agent.stopReason = payload.stopReason || '';
        agent.result = payload.result || payload.summary || agent.result || '';
        agent.finishedAt = eventTimestamp(event);
        if (payload.childSessionId) agent.childSessionId = payload.childSessionId;
        if (payload.worktreePath !== undefined) agent.worktreePath = payload.worktreePath || '';
        if (payload.worktreeBranch !== undefined) agent.worktreeBranch = payload.worktreeBranch || '';
        if (Array.isArray(payload.changedFiles)) agent.changedFiles = payload.changedFiles;
        if (draft.agents[id]) draft.agents[id] = { ...agent };
      }
      record(draft, event, { kind: 'run', tone: outcome.tone, status: outcome.status, title: `子智能体${outcome.status} · ${id}`, detail: preview(payload.result || payload.summary || '', 160) });
      break;
    }

    case 'multi.budget': {
      const payload = event.payload || {};
      const tokenLimit = Number(payload.maxTotalTokens || 0) > 0
        ? `${formatBudgetCount(payload.maxTotalTokens)} token` : '不限';
      const detail = [
        `墙钟上限 ${formatBudgetCount(payload.maxDispatchSeconds)} 秒 · token 上限 ${tokenLimit}`,
        `已结算 ${formatBudgetCount(payload.usedTokens)} token（估算 ${formatBudgetCount(payload.estimatedTokens)}）`,
        `在途输入预留 ${formatBudgetCount(payload.reservedTokens)} token · ${formatBudgetCount(payload.inFlightRequests)} 个请求未结算`,
        payload.stopReason ? `停止原因：${payload.stopReason}` : null,
        payload.cancellationRequested ? '已请求中断在途子任务；这不保证供应商撤销请求或停止计费。' : null,
        '本地软预算；在途输出用量可能造成超额。'
      ].filter(Boolean).join('\n');
      const existing = draft.timeline.find((item) => item.type === event.type
        && item.dispatchId === payload.dispatchId);
      const { status, tone } = BUDGET_STATUS[String(payload.status || '')] || { status: '运行中', tone: 'run' };
      if (existing) {
        Object.assign(existing, { tone, status, title: '多智能体派发预算', detail, sequence: event.sequence, timestamp: event.timestamp });
      } else {
        record(draft, event, { kind: 'run', tone, status, title: '多智能体派发预算', detail, dispatchId: payload.dispatchId });
      }
      break;
    }

    case 'task.updated': {
      const payload = (event.payload || {}) as unknown as Record<string, unknown>;
      if (typeof payload.taskId === 'string' && payload.taskId) {
        const label = String(payload.title || payload.taskId);
        const statusText = String(payload.status || '更新');
        const detail = typeof payload.detail === 'string' && payload.detail ? payload.detail : null;
        record(draft, event, { kind: 'run', tone: statusText === 'failed' || statusText === 'conflict' ? 'warn' : 'ok', status: statusText, title: `子任务 · ${label}`, detail });
      } else {
        draft.task = { ...(draft.task || {}), ...payload };
        record(draft, event, { kind: 'run', tone: 'ok', status: '契约', title: '任务契约更新', detail: null });
      }
      break;
    }

    case 'sandbox.diff': {
      const payload = event.payload || {};
      pushRow(draft, {
        key: `sandbox:${payload.sandboxId || event.sequence}`,
        type: 'sandbox', sandboxId: payload.sandboxId, title: payload.title || '沙箱差异',
        detail: payload.summary || payload.diff || '', start: event.sequence, end: event.sequence
      });
      record(draft, event, { kind: 'run', tone: 'warn', status: '沙箱', title: payload.title || '沙箱差异', detail: null });
      break;
    }

    case 'arbitration.required': {
      const payload = event.payload || {};
      draft.pendingArbitrations[payload.arbitrationId || event.sequence] = payload;
      if (live) {
        draft.ui.attentionKind = 'attention';
      }
      pushRow(draft, {
        key: `arb:${payload.arbitrationId || event.sequence}`,
        type: 'arb', arbitrationId: payload.arbitrationId,
        title: payload.title || '多智能体仲裁', detail: payload.summary || payload.report || '',
        options: payload.options || [], resolved: false,
        start: event.sequence, end: event.sequence
      });
      record(draft, event, { kind: 'approval', tone: 'warn', status: '仲裁', title: payload.title || '多智能体仲裁', detail: payload.summary || payload.report || null });
      break;
    }

    case 'arbitration.resolved': {
      const id = event.payload?.arbitrationId;
      delete draft.pendingArbitrations[id];
      draft.ui.attentionKind = activeAttentionKind(draft);
      const row = draft.thread.rows.find((item): item is ArbitrationRow => item.type === 'arb' && item.arbitrationId === id);
      if (row) {
        row.resolved = true;
        row.resolution = event.payload?.decision || event.payload?.choice || null;
      }
      record(draft, event, { kind: 'approval', tone: 'ok', status: '已裁决', title: id, detail: null });
      break;
    }

    case 'execution.updated':
    default: {
      // execution.updated 只触发任务刷新调度；未知事件不渲染。
      break;
    }
  }

  // 历史窗口只保留持久事件，临时增量已折入当前输出，避免长时间生成时重复保存。
  if (!ephemeral) thread.windowEvents.push(event);
  if (!thread.replaying && thread.windowEvents.length > HISTORY_WINDOW_LIMIT + thread.history.pageSize
    && !draft.running && (isRunEnd(event.type) || event.type === 'user.message')) {
    trimThreadWindow(draft);
  }
}

/** 窗口裁剪：与旧版 trimHistoryDom 相同的边界规则，只丢最前面的行。 */
function trimThreadWindow(draft: ReducerState) {
  const thread = draft.thread;
  const trim = trimHistoryWindowAtRows(
    thread.windowEvents,
    thread.rows.map((row) => ({ start: row.start, end: row.end })),
    'newer',
    HISTORY_WINDOW_LIMIT
  );
  if (!trim.evictedBefore) {
    return;
  }
  // 事件数是软上限：一轮流式回复可能就超过整个窗口。最新提问和回答必须一起保留，
  // 否则 turn.end 与结束卡片共用序号时，会删光事件游标，只剩一张无法向上翻页的结束卡。
  const latestUser = thread.rows.findLastIndex((row) => row.type === 'user');
  const protectedStart = latestUser >= 0 ? latestUser : thread.rows.findLastIndex((row) => row.type === 'turn');
  let removeCount = Math.min(trim.removeStartCount, Math.max(0, protectedStart));
  if (!removeCount) {
    return;
  }
  // 从下一条完整提问开始，避免把上一轮的孤立结束卡留在窗口头。
  if (latestUser >= 0) {
    while (removeCount < latestUser && thread.rows[removeCount].type !== 'user') removeCount += 1;
  }
  const boundary = thread.rows[removeCount].start;
  thread.windowEvents = thread.windowEvents.filter((event) => event.sequence >= boundary);
  thread.history.hasMore = true;
  thread.rows = thread.rows.slice(removeCount);
}

/**
 * 一页事件共用的运行态。隔离重放要按事件顺序延续 running / runId / runUsage，
 * 否则每个事件都从「根状态 + 本事件时间」重新开始，耗时和用量会被算成本页首个事件的时刻。
 */
interface ReplayScope {
  running?: boolean;
  cancelling?: boolean;
  runId?: string | null;
  runStartedAt?: number;
  runUsage?: RunUsage | null;
}

function openReplayScope(root: ReducerState): ReplayScope {
  return {
    running: false,
    cancelling: false,
    runId: null,
    runStartedAt: undefined,
    // 用量要隔一份副本：直接改根用量会把本页的中间值写回去。
    runUsage: root.runUsage ? { ...root.runUsage } : null
  };
}

function sharesRunId(left: TurnRow, right: TurnRow): boolean {
  if (!left.runIds?.length || !right.runIds?.length) return false;
  return left.runIds.some(id => right.runIds.includes(id));
}

/** 跨页被拆成两半的同一轮 Turn 合回一体：保留已挂载行的 key 以维持浏览器滚动锚定。 */
function mergeSplitTurn(older: TurnRow, newer: TurnRow, keepKey: string): TurnRow {
  const toolIndex: Record<string, ToolRow> = {};
  const tools: ToolRow[] = [];
  for (const item of older.tools || []) {
    const copy = { ...item };
    tools.push(copy);
    if (copy.callId) toolIndex[copy.callId] = copy;
  }
  for (const item of newer.tools || []) {
    const existing = item.callId ? toolIndex[item.callId] : undefined;
    if (existing) {
      const merged: ToolRow = { ...existing, ...item, startedAt: existing.startedAt ?? item.startedAt };
      const idx = tools.findIndex(entry => entry.callId === item.callId);
      if (idx >= 0) tools[idx] = merged;
      toolIndex[item.callId] = merged;
    } else {
      const copy = { ...item };
      tools.push(copy);
      if (copy.callId) toolIndex[copy.callId] = copy;
    }
  }
  const runIds = [...(older.runIds || [])];
  for (const id of newer.runIds || []) if (id && !runIds.includes(id)) runIds.push(id);
  const commentaries = [...(older.commentaries || [])];
  for (const note of newer.commentaries || []) {
    if (note && commentaries[commentaries.length - 1] !== note) commentaries.push(note);
  }
  const requests = [...(older.requests || [])];
  const seenReq = new Set(requests.map(r => r.id));
  for (const req of newer.requests || []) if (!seenReq.has(req.id)) { seenReq.add(req.id); requests.push(req); }
  const thinking = older.thinking && newer.thinking
    ? {
        ...newer.thinking,
        text: newer.thinking.text.startsWith(older.thinking.text)
          ? newer.thinking.text
          : `${older.thinking.text}${older.thinking.text && newer.thinking.text ? '\n\n' : ''}${newer.thinking.text}`,
        startedAt: older.thinking.startedAt ?? newer.thinking.startedAt
      }
    : (newer.thinking || older.thinking);
  const replyText = older.reply?.text && newer.reply?.text
    ? (newer.reply.text.startsWith(older.reply.text) ? newer.reply.text : `${older.reply.text}${newer.reply.text}`)
    : (newer.reply?.text || older.reply?.text || '');
  const startedAt = older.stats?.startedAt && newer.stats?.startedAt
    ? Math.min(older.stats.startedAt, newer.stats.startedAt)
    : (older.stats?.startedAt ?? newer.stats?.startedAt);
  const finishedAt = newer.stats?.finishedAt ?? older.stats?.finishedAt ?? null;
  const stats = newer.stats || older.stats ? { ...(older.stats || {}), ...(newer.stats || {}), startedAt, finishedAt } : null;
  const mergedBlocks = mergeTurnBlocks(older, newer);
  const merged: TurnRow = {
    ...newer,
    key: keepKey,
    start: Math.min(older.start, newer.start),
    end: Math.max(older.end, newer.end),
    runIds,
    tools,
    toolIndex,
    thinking,
    commentaries,
    reply: { ...newer.reply, text: replyText },
    replySequence: newer.replySequence ?? older.replySequence,
    ...mergedBlocks,
    stats,
    agents: { ...(older.agents || {}), ...(newer.agents || {}) },
    requests: requests.length ? requests : undefined
  };
  if (merged.hasNativeBlocks) syncDerivedTurnFields(merged);
  return merged;
}

function replayHistoryEvents(draft: ReducerState, events: EventEnvelope[]): ThreadRow[] {
  const bucket: ThreadRow[] = [];
  const scope = openReplayScope(draft);
  for (const event of events) applyEventInto(draft, event, bucket, scope);
  return bucket;
}

function joinRowSegments(older: ThreadRow[], newer: ThreadRow[], keep: 'older' | 'newer'): ThreadRow[] {
  const tail = older[older.length - 1];
  const head = newer[0];
  if (tail?.type === 'turn' && head?.type === 'turn' && sharesRunId(tail, head)) {
    return [...older.slice(0, -1), mergeSplitTurn(tail, head, keep === 'older' ? tail.key : head.key), ...newer.slice(1)];
  }
  return [...older, ...newer];
}

/** 历史页（更早）前插：合并事件窗口 + 行注册表，位置由浏览器 scroll anchoring 保持。 */
export function prependHistoryPage(draft: ReducerState, events: EventEnvelope[]) {
  const thread = draft.thread;
  thread.windowEvents = mergeHistoryEvents(events, thread.windowEvents);
  thread.rows = joinRowSegments(replayHistoryEvents(draft, events), thread.rows, 'newer');
}

/**
 * 在隔离区里重放一页事件，产出的行收集进 bucket，不污染现有行，
 * 也不会误写根级状态（running/pendingApprovals 等）——历史重放只负责产出行。
 */
/**
 * 翻历史时不能借用当前这次运行的 runId，否则旧回合会被盖上新运行的编号。
 * 页内先用前一事件留下的 runId，跨页才退回根状态。
 */
function replayRunId(bucket: ThreadRow[], event: EventEnvelope, fallback: string | null | undefined): string | null | undefined {
  if (event.runId) {
    return event.runId;
  }
  for (let i = bucket.length - 1; i >= 0; i -= 1) {
    const row = bucket[i];
    if (row.type === 'user') {
      break;
    }
    if (row.type === 'turn' && row.runIds?.length) {
      return row.runIds[row.runIds.length - 1];
    }
  }
  return fallback;
}

function applyEventInto(root: ReducerState, event: EventEnvelope, bucket: ThreadRow[], scope: ReplayScope) {
  const thread = root.thread;
  const isolated: ReducerState = {
    thread: {
      rows: bucket,
      cursor: 0,
      windowEvents: [],
      replaying: true,
      history: thread.history,
      activityCount: thread.activityCount
    },
    running: scope.running,
    cancelling: scope.cancelling,
    runId: replayRunId(bucket, event, scope.runId),
    turnRuns: root.turnRuns,
    runStartedAt: scope.runStartedAt,
    runUsage: scope.runUsage,
    requestReports: [...(root.requestReports || [])],
    latestContextReport: root.latestContextReport,
    liveOutputTokens: root.liveOutputTokens,
    modelRetryUntil: root.modelRetryUntil,
    lastOutcome: root.lastOutcome,
    queueHeld: root.queueHeld,
    pendingInputs: [...(root.pendingInputs || [])],
    queue: [...(root.queue || [])],
    pendingApprovals: { ...(root.pendingApprovals || {}) },
    pendingQuestions: { ...(root.pendingQuestions || {}) },
    pendingArbitrations: { ...(root.pendingArbitrations || {}) },
    agents: { ...(root.agents || {}) },
    task: root.task,
    planItems: root.planItems,
    contextStatus: root.contextStatus,
    streamCard: root.streamCard,
    timeline: [],
    promoteBlank: null,
    runChangesFetch: null,
    ui: { attentionKind: root.ui?.attentionKind, notice: null, browserDot: root.ui?.browserDot }
  };
  applyEvent(isolated, event, { live: false });
  // 本页内延续运行态，跨页时由根状态重新播种。
  scope.running = isolated.running;
  scope.cancelling = isolated.cancelling;
  scope.runId = isolated.runId;
  scope.runStartedAt = isolated.runStartedAt;
  scope.runUsage = isolated.runUsage;
  // activityCount 单调递增，回传避免 key 冲突
  thread.activityCount = isolated.thread.activityCount;
  // 预算卡片只写根级 timeline 而不产生 row；真实历史回放需要把它合并回根状态，否则翻页后卡片消失
  if (event.type === 'multi.budget') {
    const timeline = root.timeline || (root.timeline = []);
    for (const item of isolated.timeline) {
      const index = timeline.findIndex(existing => existing.type === item.type
        && (existing.dispatchId || null) === (item.dispatchId || null));
      if (index >= 0) {
        timeline[index] = item;
      } else {
        timeline.push(item);
      }
    }
  }
}

/** 历史页（更新）追加：行加到尾部。 */
export function appendHistoryPage(draft: ReducerState, events: EventEnvelope[]) {
  const thread = draft.thread;
  thread.windowEvents = mergeHistoryEvents(thread.windowEvents, events);
  thread.rows = joinRowSegments(thread.rows, replayHistoryEvents(draft, events), 'older');
}
