package com.pilot.core.session;

import java.time.Instant;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import com.pilot.core.block.AssistantBlock;
import com.pilot.core.block.AssistantBlockKind;
import com.pilot.core.block.AssistantBlockPhase;
import com.pilot.core.block.AssistantBlockToolCall;
import com.pilot.core.event.AssistantBlockPreview;
import com.pilot.core.event.AssistantPreview;
import com.pilot.core.event.AssistantReasoning;
import com.pilot.core.event.EventEnvelope;

/** 调用方持有会话锁；内部短锁仅保护全局缓存预算，不执行 IO。 */
final class LiveOutputCache {
    private final PreviewLimits limits;
    private final Map<String, State> states = new HashMap<>();
    private long bytes;
    private long blockBytes;

    private static final class BlockBuffer {
        final String blockId;
        final int ordinal;
        final AssistantBlockKind kind;
        int revision;
        AssistantBlockPhase phase;
        final StringBuilder text = new StringBuilder();
        AssistantBlockToolCall toolCall;
        final long baseBytes;
        long bytes;

        BlockBuffer(String blockId, int ordinal, AssistantBlockKind kind, AssistantBlockPhase phase, long baseBytes) {
            this.blockId = blockId;
            this.ordinal = ordinal;
            this.kind = kind;
            this.revision = Integer.MIN_VALUE;
            this.phase = phase;
            this.baseBytes = baseBytes;
            this.bytes = baseBytes;
        }

        AssistantBlock toBlock() {
            return new AssistantBlock(blockId, ordinal, kind, revision, false, null, phase,
                kind == AssistantBlockKind.TOOL ? null : text.toString(), toolCall, AssistantBlock.PROVENANCE_STREAMED);
        }
    }

    private static final class State {
        final String runId;
        final String id = UUID.randomUUID().toString();

        long offset;
        StringBuilder text = new StringBuilder();
        StringBuilder reasoning = new StringBuilder();
        final Map<String, BlockBuffer> blocks = new LinkedHashMap<>();
        final Set<String> settledBlocks = new HashSet<>();
        long blockBytes;

        boolean textComplete = true;
        boolean reasoningComplete = true;
        boolean blocksComplete = true;
        Instant reasoningStartedAt;
        Instant reasoningFinishedAt;

        State(String runId) {
            this.runId = runId;
        }

        long bytes() {
            return 6L * (text.length() + reasoning.length());
        }
    }

    LiveOutputCache(PreviewLimits limits) {
        this.limits = limits;
    }

    synchronized void clear(String sessionId) {
        State old = states.remove(sessionId);
        if (old != null) {
            bytes -= old.bytes();
            blockBytes -= old.blockBytes;
        }
    }

    synchronized void begin(String sessionId, String runId) {
        clear(sessionId);
        if (states.size() < limits.sessions()) {
            states.put(sessionId, new State(runId));
        }
    }

    /** 正文入库只清除临时文字；同一运行的思考起点与未定稿块不能随分段提交丢失。 */
    synchronized void commit(String sessionId, String runId, Instant timestamp) {
        State previous = states.get(sessionId);
        begin(sessionId, runId);
        State next = states.get(sessionId);
        if (previous != null && next != null && previous.runId.equals(runId)) {
            next.reasoningStartedAt = previous.reasoningStartedAt;
            next.reasoningFinishedAt = previous.reasoningFinishedAt != null ? previous.reasoningFinishedAt
                : previous.reasoningStartedAt == null ? null : timestamp;
            next.blocks.putAll(previous.blocks);
            next.settledBlocks.addAll(previous.settledBlocks);
            next.blockBytes = previous.blockBytes;
            next.blocksComplete = previous.blocksComplete;
            blockBytes += next.blockBytes;
        }
    }

    /** 持久化块定稿或作废后移出实时未定稿快照，并登记终态防止迟到预览复活。 */
    synchronized void settleBlock(String sessionId, String runId, String blockId, AssistantBlockKind kind,
        Instant timestamp) {
        State state = states.get(sessionId);
        if (state == null || !state.runId.equals(runId)) {
            return;
        }
        if (state.settledBlocks.size() < 4096) {
            state.settledBlocks.add(blockId);
        }
        BlockBuffer removed = state.blocks.remove(blockId);
        if (removed != null) {
            state.blockBytes -= removed.bytes;
            blockBytes -= removed.bytes;
            if (state.blocks.isEmpty()) {
                state.blocksComplete = true;
            }
        }
        if (kind == AssistantBlockKind.TEXT && state.reasoningStartedAt != null && state.reasoningFinishedAt == null) {
            state.reasoningFinishedAt = timestamp;
        }
    }

    synchronized EventEnvelope update(EventEnvelope event) {
        State state = states.get(event.sessionId());
        if (state == null || !state.runId.equals(event.runId())) {
            // 未保留开头时不从中间建立完整快照；依然投递实时增量。
            return event;
        }
        if (event.payload() instanceof AssistantBlockPreview preview) {
            return updateBlockPreview(state, event, preview);
        }
        return updateLegacyPreview(state, event);
    }

    private EventEnvelope updateLegacyPreview(State state, EventEnvelope event) {
        boolean body = event.payload() instanceof AssistantPreview;
        boolean reset =
            body ? ((AssistantPreview)event.payload()).reset() : ((AssistantReasoning)event.payload()).reset();
        String part = body ? ((AssistantPreview)event.payload()).text() : ((AssistantReasoning)event.payload()).text();
        updateReasoningClock(state, !body, !reset && !part.isEmpty(), event.timestamp());
        StringBuilder target = body ? state.text : state.reasoning;
        if (reset) {
            bytes -= 6L * target.length();
            if (body) {
                state.text = new StringBuilder();
                state.textComplete = true;
            } else {
                state.reasoning = new StringBuilder();
                state.reasoningComplete = true;
            }
        } else if (body ? state.textComplete : state.reasoningComplete) {
            long available = Math.min(limits.snapshotBytes() - state.bytes(), limits.totalSnapshotBytes() - bytes);
            int length = boundedCopyLength(part, available);
            target.append(part, 0, length);
            bytes += length * 6L;
            if (length < part.length()) {
                if (body) {
                    state.textComplete = false;
                } else {
                    state.reasoningComplete = false;
                }
            }
        }
        return stamp(event, state);
    }

    private EventEnvelope updateBlockPreview(State state, EventEnvelope event, AssistantBlockPreview preview) {
        if (state.settledBlocks.contains(preview.blockId())) {
            return stamp(event, state);
        }
        if (preview.isReset()) {
            BlockBuffer removed = state.blocks.remove(preview.blockId());
            if (removed != null) {
                state.blockBytes -= removed.bytes;
                blockBytes -= removed.bytes;
                if (state.blocks.isEmpty()) {
                    state.blocksComplete = true;
                }
            }
            return stamp(event, state);
        }
        boolean hasText =
            preview.kind() != AssistantBlockKind.TOOL && preview.delta() != null && !preview.delta().isEmpty();
        if (preview.kind() == AssistantBlockKind.REASONING || preview.kind() == AssistantBlockKind.TEXT) {
            updateReasoningClock(state, preview.kind() == AssistantBlockKind.REASONING, hasText, event.timestamp());
        }
        BlockBuffer buffer = state.blocks.get(preview.blockId());
        if (buffer == null) {
            long overhead = 64L + 6L * preview.blockId().length();
            long available =
                Math.min(limits.snapshotBytes() - state.blockBytes, limits.totalSnapshotBytes() - blockBytes);
            if (!state.blocksComplete || overhead > available) {
                state.blocksComplete = false;
                return stamp(event, state);
            }
            buffer = new BlockBuffer(preview.blockId(), preview.ordinal(), preview.kind(), preview.phase(), overhead);
            state.blocks.put(preview.blockId(), buffer);
            state.blockBytes += overhead;
            blockBytes += overhead;
        }
        if (preview.revision() <= buffer.revision) {
            return stamp(event, state);
        }
        buffer.revision = preview.revision();
        if (preview.phase() != null) {
            buffer.phase = preview.phase();
        }
        if (preview.kind() == AssistantBlockKind.TOOL) {
            long nextSize = buffer.baseBytes + toolSize(preview.toolCall());
            long deltaBytes = nextSize - buffer.bytes;
            long available =
                Math.min(limits.snapshotBytes() - state.blockBytes, limits.totalSnapshotBytes() - blockBytes);
            if (deltaBytes <= available) {
                buffer.toolCall = preview.toolCall();
                buffer.bytes = nextSize;
                state.blockBytes += deltaBytes;
                blockBytes += deltaBytes;
            } else {
                state.blocksComplete = false;
            }
        } else if (state.blocksComplete && hasText) {
            long available =
                Math.min(limits.snapshotBytes() - state.blockBytes, limits.totalSnapshotBytes() - blockBytes);
            int length = boundedCopyLength(preview.delta(), available);
            buffer.text.append(preview.delta(), 0, length);
            long added = length * 6L;
            buffer.bytes += added;
            state.blockBytes += added;
            blockBytes += added;
            if (length < preview.delta().length()) {
                state.blocksComplete = false;
            }
        }
        return stamp(event, state);
    }

    private static void updateReasoningClock(State state, boolean reasoningChannel, boolean nonEmpty,
        Instant timestamp) {
        if (!nonEmpty) {
            return;
        }
        if (reasoningChannel) {
            if (state.reasoningStartedAt == null) {
                state.reasoningStartedAt = timestamp;
            }
            state.reasoningFinishedAt = null;
        } else if (state.reasoningStartedAt != null && state.reasoningFinishedAt == null) {
            state.reasoningFinishedAt = timestamp;
        }
    }

    private static int boundedCopyLength(String part, long available) {
        int length = (int)Math.min(part.length(), Math.max(0, available / 6));
        if (length > 0 && length < part.length() && Character.isHighSurrogate(part.charAt(length - 1))) {
            length--;
        }
        return length;
    }

    private static long toolSize(AssistantBlockToolCall call) {
        if (call == null) {
            return 0;
        }
        int chars = call.callId().length() + call.name().length() + call.args().length() + call.status().length()
            + (call.body() == null ? 0 : call.body().length()) + (call.meta() == null ? 0 : call.meta().length())
            + (call.agentId() == null ? 0 : call.agentId().length());
        return 6L * chars;
    }

    private static EventEnvelope stamp(EventEnvelope event, State state) {
        return new EventEnvelope(event.sequence(), event.timestamp(), event.type(), event.sessionId(), event.runId(),
            event.payload(), event.version(), state.id, ++state.offset);
    }

    synchronized LiveOutput snapshot(String sessionId, String runId, long sequence, long revision, boolean active) {
        State state = states.get(sessionId);
        if (state == null) {
            return new LiveOutput(runId, "", 0, sequence, revision, "", "", !active, null, null, List.of());
        }
        List<AssistantBlock> blocks = state.blocks.values().stream()
            .filter(buffer -> buffer.kind == AssistantBlockKind.TOOL ? buffer.toolCall != null : !buffer.text.isEmpty())
            .sorted(Comparator.comparingInt((BlockBuffer b) -> b.ordinal).thenComparing(b -> b.blockId))
            .map(BlockBuffer::toBlock).toList();
        return new LiveOutput(state.runId, state.id, state.offset, sequence, revision, state.text.toString(),
            state.reasoning.toString(), state.textComplete && state.reasoningComplete && state.blocksComplete,
            state.reasoningStartedAt, state.reasoningFinishedAt, blocks);
    }

    synchronized long bytes() {
        return bytes;
    }

    synchronized long blockBytes() {
        return blockBytes;
    }

    synchronized int size() {
        return states.size();
    }
}
