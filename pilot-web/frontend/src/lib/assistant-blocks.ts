import type { AssistantBlock, ToolRow, TurnRow } from '../types/thread.js';
import type { AssistantBlockEvent, AssistantBlockKind, AssistantBlockPreview, AssistantBlockSnapshot } from '../types/server.js';
import { containsInlineThoughtTag, formatReasoningMarkdown, splitInlineThoughts } from './inline-thoughts.js';

function isValidKind(kind: unknown): kind is AssistantBlockKind {
  return kind === 'text' || kind === 'reasoning' || kind === 'tool';
}

function ownTool(index: Record<string, ToolRow> | undefined, callId: string): ToolRow | undefined {
  return index && Object.prototype.hasOwnProperty.call(index, callId) ? index[callId] : undefined;
}

export interface BlockApplyMeta {
  runId?: string | null;
  sequence?: number;
  timestamp?: number;
  detailAvailable?: boolean;
}

export type ProcessTimelineStep =
  | { kind: 'thinking'; key: string; blockIds: string[]; text: string; startedAt?: number; finishedAt?: number | null }
  | { kind: 'tool'; key: string; tool: ToolRow };

export type TurnDisplaySegment =
  | { kind: 'thinking'; key: string; blockIds: string[]; text: string; live: boolean; startedAt?: number; finishedAt?: number | null; action: string; sequence?: number }
  | { kind: 'commentary'; key: string; blocks: AssistantBlock[] }
  | { kind: 'tools'; key: string; blockIds: string[]; tools: ToolRow[]; steps?: ProcessTimelineStep[]; startedAt?: number; finishedAt?: number | null }
  | { kind: 'final'; key: string; blocks: AssistantBlock[]; text: string; live: boolean; primaryBlockId: string; primarySequence?: number };

export interface ParsedCheckEntry {
  command: string;
  exitCode: number | null;
  status: 'passed' | 'failed' | 'skipped' | 'stale' | 'incomplete';
  label?: string;
  raw: string;
}

export interface LegacyHaltCheckSplit {
  bodyText: string;
  checks: ParsedCheckEntry[];
}

function compareBlocks(left: AssistantBlock, right: AssistantBlock): number {
  if (left.ordinal !== right.ordinal) return left.ordinal - right.ordinal;
  return left.blockId.localeCompare(right.blockId);
}

function isAborted(turn: TurnRow, blockId: string): boolean {
  return Boolean(turn.abortedBlockIds?.includes(blockId));
}

function markAborted(turn: TurnRow, blockId: string) {
  turn.abortedBlockIds ??= [];
  if (!turn.abortedBlockIds.includes(blockId)) {
    turn.abortedBlockIds.push(blockId);
  }
}

function runOrderIndex(turn: TurnRow, runId: string | null | undefined): number {
  if (!runId || !turn.runIds?.length) return 0;
  const idx = turn.runIds.indexOf(runId);
  return idx >= 0 ? idx : turn.runIds.length;
}

function compareTurnBlocks(turn: TurnRow, left: AssistantBlock, right: AssistantBlock): number {
  const leftRun = runOrderIndex(turn, left.runId);
  const rightRun = runOrderIndex(turn, right.runId);
  if (leftRun !== rightRun) return leftRun - rightRun;
  return compareBlocks(left, right);
}

/** 活跃且未作废的块列表：同一 run 内按 ordinal 升序，跨 run 合并时保持 run 出现顺序。 */
export function activeNativeBlocks(turn: TurnRow): AssistantBlock[] {
  const source = turn.blocks || [];
  const abortedSet = turn.abortedBlockIds?.length ? new Set(turn.abortedBlockIds) : null;
  const list: AssistantBlock[] = [];
  let sorted = true;
  for (let i = 0; i < source.length; i += 1) {
    const block = source[i];
    if (block.aborted || (abortedSet && abortedSet.has(block.blockId))) continue;
    if (block.kind === 'tool' ? !block.toolCall : !block.settled && !block.text) continue;
    if (sorted && list.length > 0 && compareTurnBlocks(turn, list[list.length - 1], block) > 0) {
      sorted = false;
    }
    list.push(block);
  }
  return sorted ? list : list.sort((left, right) => compareTurnBlocks(turn, left, right));
}

function findBlockIndex(blocks: AssistantBlock[], blockId: string): number {
  for (let i = blocks.length - 1; i >= 0; i -= 1) {
    if (blocks[i].blockId === blockId) return i;
  }
  return -1;
}

function upsertBlock(turn: TurnRow, next: AssistantBlock): { existingIndex: number; appendedAtTail: boolean } {
  turn.blocks ??= [];
  const blocks = turn.blocks;
  const idx = findBlockIndex(blocks, next.blockId);
  if (idx >= 0) {
    blocks[idx] = next;
    const isTailInOrder = idx === blocks.length - 1
      && (idx === 0 || compareTurnBlocks(turn, blocks[idx - 1], next) <= 0);
    if (!isTailInOrder) {
      blocks.sort((left, right) => compareTurnBlocks(turn, left, right));
    }
    return { existingIndex: idx, appendedAtTail: isTailInOrder };
  }
  const prev = blocks.length > 0 ? blocks[blocks.length - 1] : null;
  const inOrder = !prev || compareTurnBlocks(turn, prev, next) <= 0;
  blocks.push(next);
  if (!inOrder) {
    // 乱序到达极少发生；立即重排维持 blocks 升序不变量，确保后续尾部增量判断恒为 O(1)。
    blocks.sort((left, right) => compareTurnBlocks(turn, left, right));
  }
  return { existingIndex: -1, appendedAtTail: inOrder };
}

interface PreparedBlockUpdate {
  ordinal: number;
  revision: number;
  existing: AssistantBlock | undefined;
}

/** 校验并归一化块事件/预览头字段，同时定位现有块快照，消除两类归约入口的前置样板。 */
function prepareBlockUpdate(
  turn: TurnRow,
  payload: { blockId?: string; ordinal?: number; kind?: AssistantBlockKind; revision?: number } | null | undefined
): PreparedBlockUpdate | null {
  if (!payload || typeof payload.blockId !== 'string' || !payload.blockId.trim() || !isValidKind(payload.kind)) return null;
  if (isAborted(turn, payload.blockId)) return null;
  const ordinal = Number.isFinite(payload.ordinal) ? payload.ordinal! : 0;
  const revision = Number.isFinite(payload.revision) ? payload.revision! : 1;
  turn.blocks ??= [];
  const existingIndex = findBlockIndex(turn.blocks, payload.blockId);
  const existing = existingIndex >= 0 ? turn.blocks[existingIndex] : undefined;
  return { ordinal, revision, existing };
}

/** 持久化块事件归约：按 (blockId, revision) 幂等，定稿后不可回退，作废块终态不可复活。 */
export function applyBlockEvent(turn: TurnRow, payload: AssistantBlockEvent, meta: BlockApplyMeta = {}) {
  const prep = prepareBlockUpdate(turn, payload);
  if (!prep) return;
  const { ordinal, revision, existing } = prep;
  if (existing && existing.revision >= revision) return;
  if (existing && existing.settled && !payload.settled && !payload.aborted) return;

  if (payload.aborted) {
    markAborted(turn, payload.blockId);
    const abortedBlock: AssistantBlock = {
      blockId: payload.blockId,
      ordinal,
      kind: payload.kind,
      revision,
      settled: false,
      aborted: true,
      phase: payload.phase ?? existing?.phase ?? null,
      text: existing?.text,
      toolCall: existing?.toolCall ?? null,
      provenance: 'streamed',
      runId: meta.runId ?? existing?.runId ?? null,
      sequence: meta.sequence ?? existing?.sequence
    };
    upsertBlock(turn, abortedBlock);
    syncDerivedTurnFields(turn, meta.timestamp);
    return;
  }

  let nextText = existing?.text || '';
  if (payload.kind !== 'tool') {
    if (payload.settled || payload.text != null) {
      nextText = payload.text ?? '';
    } else if (payload.delta) {
      nextText += payload.delta;
    }
  }

  const nextBlock: AssistantBlock = {
    blockId: payload.blockId,
    ordinal,
    kind: payload.kind,
    revision,
    settled: Boolean(payload.settled),
    phase: payload.phase ?? existing?.phase ?? null,
    text: payload.kind === 'tool' ? undefined : nextText,
    toolCall: payload.kind === 'tool' ? (payload.toolCall ?? existing?.toolCall ?? null) : null,
    provenance: 'streamed',
    runId: meta.runId ?? existing?.runId ?? null,
    sequence: meta.sequence ?? existing?.sequence,
    detailSequence: meta.detailAvailable && meta.sequence != null ? meta.sequence : existing?.detailSequence,
    startedAt: existing?.startedAt ?? meta.timestamp,
    finishedAt: payload.settled ? (meta.timestamp ?? existing?.finishedAt) : existing?.finishedAt
  };
  const { appendedAtTail } = upsertBlock(turn, nextBlock);
  syncIncrementalBlock(turn, existing, nextBlock, appendedAtTail, meta.timestamp);
}

/** 临时块预览事件归约：忽略已作废或已定稿块，按 revision 幂等追加。 */
export function applyBlockPreview(turn: TurnRow, payload: AssistantBlockPreview, meta: BlockApplyMeta = {}) {
  const prep = prepareBlockUpdate(turn, payload);
  if (!prep) return;
  const { ordinal, revision, existing } = prep;
  if (existing && (existing.settled || existing.revision >= revision)) return;

  if (payload.reset) {
    if (existing) {
      upsertBlock(turn, {
        ...existing,
        revision,
        text: existing.kind === 'tool' ? undefined : '',
        toolCall: existing.kind === 'tool' ? null : existing.toolCall
      });
      syncDerivedTurnFields(turn, meta.timestamp);
    }
    return;
  }

  const baseText = existing?.text || '';
  const nextText = payload.kind === 'tool' ? undefined : baseText + (payload.delta || '');
  const nextBlock: AssistantBlock = {
    blockId: payload.blockId,
    ordinal,
    kind: payload.kind,
    revision,
    settled: false,
    phase: payload.phase ?? existing?.phase ?? null,
    text: nextText,
    toolCall: payload.kind === 'tool' ? (payload.toolCall ?? existing?.toolCall ?? null) : null,
    provenance: 'streamed',
    runId: meta.runId ?? existing?.runId ?? null,
    sequence: existing?.sequence,
    startedAt: existing?.startedAt ?? meta.timestamp,
    finishedAt: existing?.finishedAt
  };
  const { appendedAtTail } = upsertBlock(turn, nextBlock);
  syncIncrementalBlock(turn, existing, nextBlock, appendedAtTail, meta.timestamp);
}

/** 断线重连 stream.preview 里的未定稿块快照恢复。 */
export function applyLiveBlockSnapshot(turn: TurnRow, blocks: readonly AssistantBlockSnapshot[] | null | undefined, meta: BlockApplyMeta = {}) {
  if (!Array.isArray(blocks) || !blocks.length) return;
  turn.blocks ??= [];
  for (const snapshot of blocks) {
    if (!snapshot || typeof snapshot.blockId !== 'string' || !snapshot.blockId.trim() || !isValidKind(snapshot.kind)) continue;
    if (snapshot.aborted || isAborted(turn, snapshot.blockId)) continue;
    const ordinal = Number.isFinite(snapshot.ordinal) ? snapshot.ordinal : 0;
    const revision = Number.isFinite(snapshot.revision) ? snapshot.revision : 1;
    const existingIndex = findBlockIndex(turn.blocks, snapshot.blockId);
    const existing = existingIndex >= 0 ? turn.blocks[existingIndex] : undefined;
    if (existing && (existing.settled || existing.revision >= revision)) continue;
    upsertBlock(turn, {
      ...snapshot,
      ordinal,
      revision,
      provenance: snapshot.provenance || 'streamed',
      runId: meta.runId ?? existing?.runId ?? null,
      sequence: existing?.sequence,
      detailSequence: existing?.detailSequence,
      startedAt: existing?.startedAt ?? meta.timestamp,
      finishedAt: snapshot.settled ? (meta.timestamp ?? existing?.finishedAt) : existing?.finishedAt
    });
  }
  syncDerivedTurnFields(turn, meta.timestamp);
}

/** 运行结束/取消时收尾残留未定稿块，避免转圈或游标停在半截态。 */
export function settleTurnBlocks(turn: TurnRow, finishedAt: number, cancelled = false) {
  if (!turn.blocks?.length) return;
  let changed = false;
  for (let i = 0; i < turn.blocks.length; i += 1) {
    const block = turn.blocks[i];
    if (block.aborted || block.settled) continue;
    if (block.kind === 'tool' && block.toolCall && (block.toolCall.status === 'run' || block.toolCall.status === 'wait')) {
      turn.blocks[i] = {
        ...block,
        settled: true,
        finishedAt,
        toolCall: { ...block.toolCall, status: 'interrupted' }
      };
      changed = true;
    } else if (block.kind === 'text' || block.kind === 'reasoning') {
      if (cancelled) {
        markAborted(turn, block.blockId);
        turn.blocks[i] = { ...block, settled: false, aborted: true };
      } else {
        turn.blocks[i] = { ...block, settled: true, finishedAt };
      }
      changed = true;
    }
  }
  if (changed) syncDerivedTurnFields(turn, finishedAt);
}

/** 顺序追加/更新单个块时的 O(1) 增量同步，避免千块会话下每块重扫整段数组造成 O(N²) 退化。 */
function syncIncrementalBlock(
  turn: TurnRow,
  previous: AssistantBlock | undefined,
  next: AssistantBlock,
  appendedAtTail: boolean,
  timestamp?: number
) {
  if (next.kind === 'tool') {
    syncToolBlockIntoTurn(turn, next);
    return;
  }
  if (!appendedAtTail) {
    syncDerivedTurnFields(turn, timestamp);
    return;
  }
  if (next.kind === 'text' && next.phase === 'commentary') {
    const trimmed = (next.text || '').trim();
    if (!previous && next.settled) {
      if (trimmed) {
        turn.commentaries ??= [];
        turn.commentaries.push(trimmed);
      }
      return;
    }
    if (!next.settled && previous && previous.kind === 'text' && !previous.settled && previous.phase === 'commentary') {
      const prevTrimmed = (previous.text || '').trim();
      if (!next.text) {
        syncDerivedTurnFields(turn, timestamp);
        return;
      }
      turn.reply.live = true;
      if (prevTrimmed && trimmed && turn.commentaries?.length) {
        turn.commentaries[turn.commentaries.length - 1] = trimmed;
        return;
      }
      if (!prevTrimmed && trimmed) {
        turn.commentaries ??= [];
        turn.commentaries.push(trimmed);
        return;
      }
      if (!prevTrimmed && !trimmed) return;
    }
    syncDerivedTurnFields(turn, timestamp);
    return;
  }
  if (next.kind === 'reasoning' && !next.settled) {
    const prevText = previous?.text || '';
    const nextText = next.text || '';
    // activeNativeBlocks 会过滤空未定稿块，空文本回退全量同步以保持 live/finishedAt 一致。
    if (!nextText) {
      syncDerivedTurnFields(turn, timestamp);
      return;
    }
    const startedAt = turn.thinking?.startedAt == null
      ? next.startedAt
      : next.startedAt == null ? turn.thinking.startedAt : Math.min(turn.thinking.startedAt, next.startedAt);
    if (previous && previous.kind === 'reasoning' && !previous.settled && turn.thinking && nextText.startsWith(prevText)) {
      const added = nextText.slice(prevText.length);
      if (added) {
        const merged = !prevText && turn.thinking.text ? `${turn.thinking.text}\n\n${added}` : `${turn.thinking.text}${added}`;
        turn.thinking.text = merged;
        turn.thinking.preview = merged;
      }
      turn.thinking.live = true;
      turn.thinking.startedAt = startedAt;
      turn.thinking.finishedAt = null;
      return;
    }
    if (!previous) {
      const existingText = turn.thinking?.text || '';
      const merged = existingText ? `${existingText}\n\n${nextText}` : nextText;
      turn.thinking = {
        text: merged,
        preview: merged,
        live: true,
        action: turn.thinking?.action || '',
        startedAt,
        finishedAt: null
      };
      return;
    }
    syncDerivedTurnFields(turn, timestamp);
    return;
  }
  if (next.kind === 'text' && next.phase !== 'commentary') {
    const prevText = previous?.text || '';
    const nextText = next.text || '';
    if (!next.settled && !nextText) {
      syncDerivedTurnFields(turn, timestamp);
      return;
    }
    if (!previous && !next.settled && !turn.reply.preview) {
      turn.reply.preview = nextText;
      turn.reply.live = true;
      return;
    }
    if (previous && previous.kind === 'text' && !previous.settled && !next.settled
      && previous.phase !== 'commentary' && nextText.startsWith(prevText)) {
      const added = nextText.slice(prevText.length);
      turn.reply.preview = (turn.reply.preview || '') + added;
      turn.reply.live = true;
      return;
    }
    if (!previous && next.settled) {
      turn.reply.text += nextText;
      if (next.sequence != null) turn.replySequence = next.sequence;
      return;
    }
    syncDerivedTurnFields(turn, timestamp);
    return;
  }
  syncDerivedTurnFields(turn, timestamp);
}

/** 同步派生字段：保证读取 reply/commentaries/thinking/tools 的消费者与 blocks 完全一致。 */
export function syncDerivedTurnFields(turn: TurnRow, timestamp?: number) {
  if (!turn.blocks?.length) return;
  const active = activeNativeBlocks(turn);

  const commentaries: string[] = [];
  let settledFinal = '';
  let liveFinal = '';
  let anyLiveText = false;
  let latestFinalSeq: number | undefined;
  const reasoningParts: string[] = [];
  let reasoningLive = false;
  let reasoningStart = turn.thinking?.startedAt;
  let reasoningFinish = turn.thinking?.finishedAt ?? null;

  for (const block of active) {
    if (block.kind === 'text') {
      const content = block.text || '';
      if (block.phase === 'commentary') {
        if (content.trim()) commentaries.push(content.trim());
      } else if (block.settled) {
        settledFinal += content;
        if (block.sequence != null) latestFinalSeq = block.sequence;
      } else {
        liveFinal += content;
      }
      if (!block.settled) anyLiveText = true;
    } else if (block.kind === 'reasoning') {
      if (block.text) reasoningParts.push(block.text);
      if (!block.settled) reasoningLive = true;
      if (block.startedAt != null) {
        reasoningStart = reasoningStart == null ? block.startedAt : Math.min(reasoningStart, block.startedAt);
      }
      if (block.settled && block.finishedAt != null) {
        reasoningFinish = reasoningFinish == null ? block.finishedAt : Math.max(reasoningFinish, block.finishedAt);
      }
    } else if (block.kind === 'tool' && block.toolCall) {
      syncToolBlockIntoTurn(turn, block);
    }
  }

  turn.commentaries = commentaries;
  turn.reply.text = settledFinal;
  turn.reply.preview = liveFinal;
  turn.reply.live = anyLiveText;
  if (latestFinalSeq != null) {
    turn.replySequence = latestFinalSeq;
  }

  const reasoningText = reasoningParts.join('\n\n');
  if (reasoningText || reasoningLive || turn.thinking) {
    const prevAction = turn.thinking?.action || '';
    const settledFinish = !reasoningLive ? (reasoningFinish ?? timestamp ?? null) : null;
    if (reasoningText || reasoningLive) {
      turn.thinking = {
        text: reasoningText,
        preview: reasoningLive ? reasoningText : '',
        live: reasoningLive,
        action: reasoningLive ? prevAction : '',
        startedAt: reasoningStart,
        finishedAt: settledFinish
      };
    } else if (turn.thinking) {
      turn.thinking = {
        text: '',
        preview: '',
        live: false,
        action: '',
        startedAt: reasoningStart,
        finishedAt: settledFinish
      };
    }
  }
}

function syncToolBlockIntoTurn(turn: TurnRow, block: AssistantBlock) {
  const call = block.toolCall;
  if (!call) return;
  const existing = ownTool(turn.toolIndex, call.callId);
  const nextArgs = call.args || existing?.args || '';
  const nextMeta = call.meta ?? existing?.meta ?? '';
  const nextBody = call.body ?? existing?.body ?? '';
  const nextDetailSeq = block.detailSequence ?? existing?.detailSequence;
  const nextStarted = existing?.startedAt ?? block.startedAt;
  const nextFinished = block.finishedAt ?? existing?.finishedAt;
  const nextAgentId = call.agentId ?? existing?.agentId ?? null;
  const nextRunId = block.runId ?? existing?.runId ?? null;

  if (existing
    && existing.name === call.name
    && existing.args === nextArgs
    && existing.status === call.status
    && existing.meta === nextMeta
    && existing.body === nextBody
    && existing.detailSequence === nextDetailSeq
    && existing.startedAt === nextStarted
    && existing.finishedAt === nextFinished
    && existing.agentId === nextAgentId
    && existing.runId === nextRunId) {
    return;
  }

  const merged: ToolRow = {
    callId: call.callId,
    name: call.name,
    args: nextArgs,
    status: call.status,
    meta: nextMeta,
    body: nextBody,
    detailSequence: nextDetailSeq,
    startedAt: nextStarted,
    finishedAt: nextFinished,
    agentId: nextAgentId,
    runId: nextRunId
  };
  if (existing) {
    for (let i = turn.tools.length - 1; i >= 0; i -= 1) {
      if (turn.tools[i].callId === call.callId) {
        turn.tools[i] = merged;
        break;
      }
    }
  } else {
    turn.tools.push(merged);
  }
  if (call.callId !== '__proto__' && call.callId !== 'constructor' && call.callId !== 'prototype') {
    turn.toolIndex[call.callId] = merged;
  }
}

/** 统一块读取入口：直接返回未作废的活跃块序列。 */
export function resolveTurnBlocks(turn: TurnRow): AssistantBlock[] {
  return activeNativeBlocks(turn);
}

/** 按块判定回合是否已有可见最终回复（零数组分配，避免 buildThreadDisplay 高频扫描时反复克隆）。 */
export function hasVisibleReplyBlock(turn: TurnRow): boolean {
  const blocks = turn.blocks;
  if (!blocks?.length) return false;
  const aborted = turn.abortedBlockIds?.length ? new Set(turn.abortedBlockIds) : null;
  for (let i = 0; i < blocks.length; i += 1) {
    const block = blocks[i];
    if (block.aborted || (aborted && aborted.has(block.blockId))) continue;
    if (block.kind !== 'text' || block.phase === 'commentary') continue;
    if (!block.settled && !block.text) continue;
    if (!block.settled || (block.text || '').trim()) return true;
  }
  return false;
}

/** 合并被翻页拆分或连续合并的两个回合块列表，按 blockId 幂等取更高 revision，跨 run 保持先后顺序。 */
export function mergeTurnBlocks(older: TurnRow, newer: TurnRow): { blocks?: AssistantBlock[]; abortedBlockIds?: string[] } {
  const olderBlocks = older.blocks || [];
  const newerBlocks = newer.blocks || [];
  if (!olderBlocks.length && !newerBlocks.length && !older.abortedBlockIds?.length && !newer.abortedBlockIds?.length) {
    return {};
  }
  const abortedSet = new Set<string>([...(older.abortedBlockIds || []), ...(newer.abortedBlockIds || [])]);
  const map = new Map<string, AssistantBlock>();

  for (const block of olderBlocks) {
    if (block.aborted) abortedSet.add(block.blockId);
    map.set(block.blockId, { ...block });
  }
  for (const block of newerBlocks) {
    if (block.aborted) abortedSet.add(block.blockId);
    const existing = map.get(block.blockId);
    if (!existing) {
      map.set(block.blockId, { ...block });
      continue;
    }
    const pickNewer = block.revision > existing.revision || (block.settled && !existing.settled);
    const chosen = pickNewer ? block : existing;
    const other = pickNewer ? existing : block;
    map.set(block.blockId, {
      ...chosen,
      sequence: chosen.sequence ?? other.sequence,
      detailSequence: chosen.detailSequence ?? other.detailSequence,
      startedAt: existing.startedAt ?? block.startedAt,
      finishedAt: block.finishedAt ?? existing.finishedAt
    });
  }

  return {
    blocks: [...map.values()],
    abortedBlockIds: abortedSet.size ? [...abortedSet] : undefined
  };
}

function resolveToolRow(turn: TurnRow, item: AssistantBlock): ToolRow | null {
  if (!item.toolCall || item.toolCall.agentId) return null;
  const known = ownTool(turn.toolIndex, item.toolCall.callId);
  if (known) {
    const nextBody = item.toolCall.body ?? known.body;
    const nextMeta = item.toolCall.meta ?? known.meta;
    // 关键字段未变化时直接复用原引用，让正文流式输出期间 ToolGroup 稳定命中 React.memo。
    return known.status === item.toolCall.status && known.body === nextBody && known.meta === nextMeta
      ? known
      : { ...known, status: item.toolCall.status, body: nextBody, meta: nextMeta };
  }
  return {
    callId: item.toolCall.callId,
    name: item.toolCall.name,
    args: item.toolCall.args,
    status: item.toolCall.status,
    meta: item.toolCall.meta || '',
    body: item.toolCall.body || '',
    detailSequence: item.detailSequence,
    startedAt: item.startedAt,
    finishedAt: item.finishedAt,
    agentId: item.toolCall.agentId ?? null,
    runId: item.runId ?? null
  };
}

function buildThinkingSegment(grouped: AssistantBlock[], turn: TurnRow, live: boolean): TurnDisplaySegment {
  const text = grouped.map(item => formatReasoningMarkdown(item.text || '')).filter(Boolean).join('\n\n');
  const turnStartedAt = turn.thinking?.startedAt;
  const turnFinishedAt = turn.thinking?.finishedAt ?? null;
  const blockStart = grouped.find(item => item.startedAt != null)?.startedAt;
  const blockFinish = [...grouped].reverse().find(item => item.finishedAt != null)?.finishedAt ?? null;
  // 快照恢复时已定稿思考块可能落成 start === finish 的 0ms 占位，此时沿用 turn.thinking 的真实时长。
  const zeroSpanBlock = blockStart != null && blockFinish != null && blockFinish <= blockStart;
  const startedAt = live && turnStartedAt != null
    ? (blockStart != null ? Math.min(blockStart, turnStartedAt) : turnStartedAt)
    : (zeroSpanBlock && turnStartedAt != null ? turnStartedAt : (blockStart ?? turnStartedAt));
  const finishedAt = live
    ? null
    : (zeroSpanBlock && turnFinishedAt != null && turnFinishedAt > (startedAt ?? 0)
        ? turnFinishedAt
        : (blockFinish ?? turnFinishedAt));
  return {
    kind: 'thinking',
    key: grouped[0].blockId,
    blockIds: grouped.map(item => item.blockId),
    text,
    live,
    startedAt,
    finishedAt,
    action: live ? (turn.thinking?.action || '') : '',
    sequence: grouped[0].sequence
  };
}

function pickTimeRange(blocks: readonly AssistantBlock[], tools: readonly ToolRow[]): { startedAt?: number; finishedAt: number | null } {
  let startedAt: number | undefined;
  let finishedAt: number | null = null;
  const recordStart = (value?: number | null) => {
    if (typeof value === 'number' && Number.isFinite(value)) startedAt = startedAt == null ? value : Math.min(startedAt, value);
  };
  const recordFinish = (value?: number | null) => {
    if (typeof value === 'number' && Number.isFinite(value)) finishedAt = finishedAt == null ? value : Math.max(finishedAt, value);
  };
  for (const item of blocks) {
    recordStart(item.startedAt);
    recordFinish(item.finishedAt);
  }
  for (const tool of tools) {
    recordStart(tool.startedAt);
    recordFinish(tool.finishedAt);
  }
  const hasRunning = tools.some(tool => tool.status === 'run');
  return { startedAt, finishedAt: hasRunning ? null : finishedAt };
}

const CHECK_RESULTS: Record<string, [ParsedCheckEntry['status'], string]> = {
  NO_TESTS: ['skipped', '未执行有效用例'],
  SKIPPED: ['skipped', '已跳过'],
  TEST_REPORT_FAILED: ['failed', '测试报告未通过'],
  STALE: ['stale', '证据已过期'],
  TIMED_OUT: ['failed', '运行超时'],
  OUTPUT_LIMIT: ['incomplete', '输出超限'],
  CHANGE_TRACKING_INCOMPLETE: ['incomplete', '改动记录不完整'],
  RUNNING: ['incomplete', '运行中'],
  STOPPING: ['incomplete', '正在停止'],
  CANCELLED: ['incomplete', '已取消'],
  INTERRUPTED: ['incomplete', '已中断']
};

/** 进程退出码和验证结论分别保留，测试报告可否决零退出码。 */
export function parseCheckEntry(raw: string): ParsedCheckEntry {
  const cleaned = String(raw || '').trim();
  const exit = cleaned.match(/^(.+?)\s*(?:(?:→|->)\s*exit\s+(-?\d+)|\(exit\s+(-?\d+)\))(?:\s*\/\s*[\d.]+\s*m?s)?$/is);
  if (exit) {
    const exitCode = Number(exit[2] ?? exit[3]);
    return { command: exit[1].trim(), exitCode, status: exitCode === 0 ? 'passed' : 'failed', raw: cleaned };
  }
  const arrow = cleaned.match(/^(.+)(?:→|->)\s*(.+)$/s);
  const command = arrow?.[1].trim() || cleaned;
  const result = arrow?.[2].trim() || cleaned;
  const marker = result.match(/^([A-Z_]+)(?:[（(].*[）)])?$/)?.[1];
  const known = marker && CHECK_RESULTS[marker];
  if (known) {
    const code = result.match(/进程退出码\s+(-?\d+)/)?.[1];
    return { command, exitCode: code == null ? null : Number(code), status: known[0], label: known[1], raw: cleaned };
  }
  let status: ParsedCheckEntry['status'] = 'incomplete';
  if (/fail|error|失败|异常|未通过|不通过|超时/i.test(result)) status = 'failed';
  else if (/skip|跳过|未执行/i.test(result)) status = 'skipped';
  else if (/^(?:pass(?:ed)?|ok|success|通过|成功|已通过)$/i.test(result)) status = 'passed';
  return { command, exitCode: null, status, raw: cleaned };
}

/** 从历史已落盘的 `已有检查记录：...` 文本中温和剥离并结构化拆出检查记录列表。 */
export function extractLegacyHaltChecks(text: string): LegacyHaltCheckSplit {
  const source = String(text || '');
  const marker = /(?:^|\n|[；;])\s*已有检查记录[：:]\s*([^\n]+)/;
  const match = source.match(marker);
  if (!match) return { bodyText: source, checks: [] };
  const rawList = match[1].trim();
  const hasResultSyntax = /(?:→|->)/.test(rawList);
  const parts = (hasResultSyntax
    ? rawList.split(/(?<=(?:→|->)\s*(?:exit\s+-?\d+|[A-Z_]+(?:（[^）]*）)?|通过|失败|跳过))\s*[;；]\s*/i)
    : rawList.split(/\s*[;；]\s*/)
  ).map(part => part.trim()).filter(Boolean);
  const checks = parts.map(parseCheckEntry);
  const bodyText = source.replace(marker, '').replace(/\n{3,}/g, '\n\n').trim();
  return { bodyText, checks };
}

/** 将正文中混入的 `<think>`/`<thinking>`/`<thought>` 块拆成规范的 `reasoning` 块，避免历史或中转脏数据打碎过程折叠组。 */
function normalizeInlineThoughtBlocks(blocks: readonly AssistantBlock[]): AssistantBlock[] {
  let hasInlineTags = false;
  for (let i = 0; i < blocks.length; i += 1) {
    if (blocks[i].kind === 'text' && containsInlineThoughtTag(blocks[i].text)) {
      hasInlineTags = true;
      break;
    }
  }
  if (!hasInlineTags) return blocks as AssistantBlock[];
  const normalized: AssistantBlock[] = [];
  for (const block of blocks) {
    if (block.kind !== 'text' || !containsInlineThoughtTag(block.text)) {
      normalized.push(block);
      continue;
    }
    const parts = splitInlineThoughts(block.text);
    let subIndex = 0;
    for (const part of parts) {
      if (!part.text.trim()) continue;
      normalized.push({
        ...block,
        blockId: subIndex === 0 ? block.blockId : `${block.blockId}:thought:${subIndex}`,
        kind: part.kind,
        phase: part.kind === 'reasoning' ? null : block.phase,
        text: part.text
      });
      subIndex += 1;
    }
  }
  return normalized;
}

/** 把有序块聚合成渲染段：保持严格出现顺序，同时把未被可见正文打断的过程段合并为单组。 */
export function groupBlocksForDisplay(rawBlocks: readonly AssistantBlock[], turn: TurnRow): TurnDisplaySegment[] {
  const blocks = normalizeInlineThoughtBlocks(rawBlocks);
  const segments: TurnDisplaySegment[] = [];
  let index = 0;

  while (index < blocks.length) {
    const block = blocks[index];

    if (block.kind === 'reasoning' || block.kind === 'tool') {
      const span: AssistantBlock[] = [block];
      while (index + 1 < blocks.length && (blocks[index + 1].kind === 'reasoning' || blocks[index + 1].kind === 'tool')) {
        index += 1;
        span.push(blocks[index]);
      }

      // 将尾部仍在流式输出的连续思考保留为实时节点，其余已定稿思考与工具统一折叠进一组。
      let tailStart = span.length;
      while (tailStart > 0 && span[tailStart - 1].kind === 'reasoning') tailStart -= 1;
      const tailBlocks = span.slice(tailStart);
      const hasLiveTail = tailBlocks.some(item => !item.settled);
      const processBlocks = hasLiveTail ? span.slice(0, tailStart) : span;
      const liveTail = hasLiveTail ? tailBlocks : [];

      if (processBlocks.length > 0) {
        const tools: ToolRow[] = [];
        const steps: ProcessTimelineStep[] = [];
        let cursor = 0;
        while (cursor < processBlocks.length) {
          const item = processBlocks[cursor];
          if (item.kind === 'reasoning') {
            const noteGroup: AssistantBlock[] = [item];
            while (cursor + 1 < processBlocks.length && processBlocks[cursor + 1].kind === 'reasoning') {
              cursor += 1;
              noteGroup.push(processBlocks[cursor]);
            }
            const noteText = noteGroup.map(note => formatReasoningMarkdown(note.text || '')).filter(Boolean).join('\n\n');
            if (noteText.trim()) {
              steps.push({
                kind: 'thinking',
                key: noteGroup[0].blockId,
                blockIds: noteGroup.map(note => note.blockId),
                text: noteText,
                startedAt: noteGroup[0].startedAt,
                finishedAt: noteGroup[noteGroup.length - 1].finishedAt ?? null
              });
            }
            cursor += 1;
            continue;
          }
          const resolved = resolveToolRow(turn, item);
          if (resolved) {
            tools.push(resolved);
            steps.push({ kind: 'tool', key: resolved.callId, tool: resolved });
          }
          cursor += 1;
        }

        if (tools.length > 0) {
          const { startedAt, finishedAt } = pickTimeRange(processBlocks, tools);
          segments.push({
            kind: 'tools',
            key: processBlocks[0].blockId,
            blockIds: processBlocks.map(item => item.blockId),
            tools,
            steps,
            startedAt,
            finishedAt
          });
        } else {
          const reasoningOnly = processBlocks.filter(item => item.kind === 'reasoning');
          if (reasoningOnly.length > 0) {
            const live = reasoningOnly.some(item => !item.settled);
            const seg = buildThinkingSegment(reasoningOnly, turn, live);
            if (seg.kind === 'thinking' && (seg.live || seg.text.trim())) segments.push(seg);
          }
        }
      }

      if (liveTail.length > 0) segments.push(buildThinkingSegment(liveTail, turn, true));
      index += 1;
      continue;
    }

    if (block.kind === 'text' && block.phase === 'commentary') {
      const grouped: AssistantBlock[] = [block];
      while (index + 1 < blocks.length && blocks[index + 1].kind === 'text' && blocks[index + 1].phase === 'commentary') {
        index += 1;
        grouped.push(blocks[index]);
      }
      segments.push({
        kind: 'commentary',
        key: grouped[0].blockId,
        blocks: grouped
      });
      index += 1;
      continue;
    }

    const grouped: AssistantBlock[] = [block];
    while (index + 1 < blocks.length && blocks[index + 1].kind === 'text' && blocks[index + 1].phase !== 'commentary') {
      index += 1;
      grouped.push(blocks[index]);
    }
    const text = grouped.map(item => item.text || '').join('');
    const live = grouped.some(item => !item.settled);
    const primarySeq = [...grouped].reverse().find(item => item.sequence != null)?.sequence ?? turn.replySequence;
    if (text || live) {
      segments.push({
        kind: 'final',
        key: grouped[0].blockId,
        blocks: grouped,
        text,
        live,
        primaryBlockId: grouped[grouped.length - 1].blockId,
        primarySequence: primarySeq
      });
    }
    index += 1;
  }

  return segments;
}

const FAILURE_FALLBACK_PREFIX = /^\s*本轮未能完整结束（[^）]+）：/;

/** 识别 AgentLoop 失败时自动生成的兜底正文，避免紧接着下方的错误卡重复刷出同一段原始 JSON 报错。 */
export function isRedundantFailureFallback(text: string | null | undefined): boolean {
  return Boolean(text && FAILURE_FALLBACK_PREFIX.test(text));
}
