package com.pilot.core.session;

import com.pilot.core.block.AssistantBlock;
import com.pilot.core.block.AssistantBlockKind;
import com.pilot.core.block.AssistantBlockPhase;
import com.pilot.core.block.AssistantBlockToolCall;
import com.pilot.core.event.AssistantBlockPreview;
import com.pilot.core.event.EventEnvelope;
import com.pilot.kit.util.Checks;

import java.time.Instant;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * 把还没写完的回答暂存在内存里，页面重连时也能看到正在输出的部分。调用方负责锁住当前会话。
 */
class LiveOutputCache {

    private static final int MAX_SETTLED_BLOCK_IDS = 4096; // 单次运行最多登记的终态块 ID 数
    private static final long BLOCK_OVERHEAD_BYTES = 64L; // 单块元数据固定开销估算
    private static final long MAX_BYTES_PER_CHAR = 6L; // JSON 转义最坏情况单字符字节估算

    private final PreviewLimits limits; // 单会话与全局实时快照预算
    private final Map<String, State> states = new HashMap<>(); // sessionId -> 活跃运行快照状态
    private long blockBytes; // 全局所有会话已占用的实时块字节估算

    LiveOutputCache(PreviewLimits limits) {
        this.limits = Checks.isNotNull(limits, "previewLimits 不能为空");
    }

    // 这份草稿占的空间还算在所有会话的总数里，清掉时也要扣回来
    synchronized void clear(String sessionId) {
        State old = states.remove(sessionId);
        if (old != null) {
            blockBytes -= old.blockBytes;
        }
    }

    // 开新一轮先清掉上一轮的草稿，能同时缓存的会话数有限
    synchronized void begin(String sessionId, String runId) {
        clear(sessionId);
        if (states.size() < limits.sessions()) {
            states.put(sessionId, new State(runId));
        }
    }

    /**
     * 持久化块定稿或作废后移出实时未定稿快照，并登记终态防止迟到预览复活
     */
    synchronized void settleBlock(String sessionId, String runId, String blockId, AssistantBlockKind kind,
                                  Instant timestamp) {
        State state = states.get(sessionId);
        if (state == null || !state.runId.equals(runId)) {
            return;
        }

        // 记住已经结束的块，免得迟到的文字又把它显示成“正在输入”
        if (state.settledBlocks.size() < MAX_SETTLED_BLOCK_IDS) {
            state.settledBlocks.add(blockId);
        }

        // 如果最后一段草稿也已经结束，就没有缺失的内容需要补了
        if (releaseBlock(state, blockId) && state.blocks.isEmpty()) {
            state.blocksComplete = true;
        }

        // 正文都出来了，页面上的思考计时就该停了
        if (kind == AssistantBlockKind.TEXT && state.reasoningStartedAt != null && state.reasoningFinishedAt == null) {
            state.reasoningFinishedAt = timestamp;
        }
    }

    /**
     * 吸收一条临时预览事件并打上快照流 previewId / previewOffset 标记
     */
    synchronized EventEnvelope update(EventEnvelope event) {
        State state = states.get(event.sessionId());
        if (state == null || !state.runId.equals(event.runId())) {
            // 未保留开头时不从中间建立完整快照；依然投递实时增量
            return event;
        }
        if (event.payload() instanceof AssistantBlockPreview preview) {
            return updateBlockPreview(state, event, preview);
        }
        return event;
    }

    // 给刚重连的页面补上还查不到的草稿，已保存的部分由历史记录提供
    synchronized LiveOutput snapshot(String sessionId, String runId, long sequence, long revision, boolean active) {
        State state = states.get(sessionId);
        if (state == null) {
            // 查不到草稿有两种可能，已经结束的会话本来就没有，仍在输出的会话却可能少了一段
            return new LiveOutput(runId, "", 0, sequence, revision, !active, null, null, List.of());
        }

        // 按原来的块顺序还原，序号一样时再看块 ID，避免刷新后顺序来回变
        List<AssistantBlock> blocks = state.blocks.values().stream()
                .filter(buffer -> buffer.kind == AssistantBlockKind.TOOL
                        ? buffer.toolCall != null
                        : !buffer.text.isEmpty())
                .sorted(Comparator.comparingInt((BlockBuffer b) -> b.ordinal).thenComparing(b -> b.blockId))
                .map(BlockBuffer::toBlock)
                .toList();
        return new LiveOutput(state.runId, state.id, state.offset, sequence, revision, state.blocksComplete,
                state.reasoningStartedAt, state.reasoningFinishedAt, blocks);
    }

    synchronized long blockBytes() {
        return blockBytes;
    }

    synchronized int size() {
        return states.size();
    }

    // 尽量把新内容续在原来的草稿后面，放不下时明确告诉前端内容有缺失
    private EventEnvelope updateBlockPreview(State state, EventEnvelope event, AssistantBlockPreview preview) {
        // 已经定稿的部分不能再改，但前端还得知道这条更新已经处理过了
        if (state.settledBlocks.contains(preview.blockId())) {
            return stamp(event, state);
        }

        // 重置只清这一块。没有别的草稿时，下一段就可以从头开始记
        if (preview.isReset()) {
            releaseBlock(state, preview.blockId());
            if (state.blocks.isEmpty()) {
                state.blocksComplete = true;
            }
            return stamp(event, state);
        }

        // 可能是第一次收到这一块的文字，先记时间再找存放的位置
        boolean hasText =
                preview.kind() != AssistantBlockKind.TOOL && preview.delta() != null && !preview.delta().isEmpty();
        if (preview.kind() == AssistantBlockKind.REASONING || preview.kind() == AssistantBlockKind.TEXT) {
            updateReasoningClock(state, preview.kind() == AssistantBlockKind.REASONING, hasText, event.timestamp());
        }

        BlockBuffer buffer = resolveOrCreateBuffer(state, preview);
        if (buffer == null || preview.revision() <= buffer.revision) {
            return stamp(event, state);
        }

        // 工具状态要更新整块，正文和思考只需往后接。空间不够就标记为不完整
        buffer.revision = preview.revision();
        if (preview.phase() != null) {
            buffer.phase = preview.phase();
        }
        if (preview.kind() == AssistantBlockKind.TOOL) {
            long nextSize = buffer.baseBytes + toolSize(preview.toolCall());
            long deltaBytes = nextSize - buffer.bytes;
            if (deltaBytes <= availableBytes(state)) {
                buffer.toolCall = preview.toolCall();
                buffer.bytes = nextSize;
                state.blockBytes += deltaBytes;
                blockBytes += deltaBytes;
            } else {
                state.blocksComplete = false;
            }
        } else if (state.blocksComplete && hasText) {
            int length = boundedCopyLength(preview.delta(), availableBytes(state));
            buffer.text.append(preview.delta(), 0, length);
            long added = length * MAX_BYTES_PER_CHAR;
            buffer.bytes += added;
            state.blockBytes += added;
            blockBytes += added;
            if (length < preview.delta().length()) {
                state.blocksComplete = false;
            }
        }
        return stamp(event, state);
    }

    // 前面已经漏了一段时，不再从中间拼出一份看似完整的草稿
    private BlockBuffer resolveOrCreateBuffer(State state, AssistantBlockPreview preview) {
        BlockBuffer existing = state.blocks.get(preview.blockId());
        if (existing != null) return existing;

        // 即使还没有正文，很多小块的编号和类型加起来也要占空间
        long overhead = BLOCK_OVERHEAD_BYTES + MAX_BYTES_PER_CHAR * preview.blockId().length();
        if (!state.blocksComplete || overhead > availableBytes(state)) {
            state.blocksComplete = false;
            return null;
        }

        // 把新块本身的开销分别记到本次会话和全局
        BlockBuffer created = new BlockBuffer(
                preview.blockId(), preview.ordinal(), preview.kind(), preview.phase(), overhead);
        state.blocks.put(preview.blockId(), created);
        state.blockBytes += overhead;
        blockBytes += overhead;
        return created;
    }

    private long availableBytes(State state) {
        return Math.min(limits.snapshotBytes() - state.blockBytes, limits.totalSnapshotBytes() - blockBytes);
    }

    // 移除草稿时，记得把给这个块预留的空间也还回去
    private boolean releaseBlock(State state, String blockId) {
        BlockBuffer removed = state.blocks.remove(blockId);
        if (removed == null) {
            return false;
        }
        state.blockBytes -= removed.bytes;
        blockBytes -= removed.bytes;
        return true;
    }

    // 从出现思考内容开始计时，切到正文后就不再累加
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

    // 按剩下的字节数决定能留几个字符，别把一个表情截成一半
    private static int boundedCopyLength(String part, long available) {
        int length = (int) Math.min(part.length(), Math.max(0, available / MAX_BYTES_PER_CHAR));
        if (length > 0 && length < part.length() && Character.isHighSurrogate(part.charAt(length - 1))) {
            length--;
        }
        return length;
    }

    // 估算工具调用块所有文本字段占用的保守字节数
    private static long toolSize(AssistantBlockToolCall call) {
        if (call == null) {
            return 0;
        }
        int chars = call.callId().length() + call.name().length() + call.args().length() + call.status().length()
                + (call.body() == null ? 0 : call.body().length())
                + (call.meta() == null ? 0 : call.meta().length())
                + (call.agentId() == null ? 0 : call.agentId().length());
        return MAX_BYTES_PER_CHAR * chars;
    }

    // 给每次更新标上它属于哪份草稿、排在第几条，前端重连后就知道哪些已经看过了
    private static EventEnvelope stamp(EventEnvelope event, State state) {
        return new EventEnvelope(event.sequence(), event.timestamp(), event.type(), event.sessionId(), event.runId(),
                event.payload(), event.version(), state.id, ++state.offset);
    }

    /**
     * 单个未定稿助手块的实时内存缓冲
     */
    private static class BlockBuffer {

        private final String blockId; // 块唯一标识
        private final int ordinal; // 块在输出中的顺序号
        private final AssistantBlockKind kind; // 块类型
        private final StringBuilder text = new StringBuilder(); // 累积的文本/推理正文
        private final long baseBytes; // 块元数据基础字节估算
        private int revision = Integer.MIN_VALUE; // 最新已合入版本号
        private AssistantBlockPhase phase; // 最新阶段标记
        private AssistantBlockToolCall toolCall; // 工具块最新快照
        private long bytes; // 当前总字节估算

        private BlockBuffer(String blockId, int ordinal, AssistantBlockKind kind, AssistantBlockPhase phase,
                            long baseBytes) {
            this.blockId = blockId;
            this.ordinal = ordinal;
            this.kind = kind;
            this.phase = phase;
            this.baseBytes = baseBytes;
            this.bytes = baseBytes;
        }

        // 交给前端的是这一刻的内容，后续追加文字不会再改动它
        private AssistantBlock toBlock() {
            return new AssistantBlock(blockId, ordinal, kind, revision, false, null, phase,
                    kind == AssistantBlockKind.TOOL ? null : text.toString(), toolCall,
                    AssistantBlock.PROVENANCE_STREAMED);
        }
    }

    /**
     * 单会话当前活跃运行的实时输出状态
     */
    private static class State {

        private final String runId; // 所属运行 ID
        private final String id = UUID.randomUUID().toString(); // 快照流唯一标识 previewId
        private final Map<String, BlockBuffer> blocks = new LinkedHashMap<>(); // blockId -> 实时块缓冲
        private final Set<String> settledBlocks = new HashSet<>(); // 已定稿或作废的块 ID 集合
        private long offset; // 单调递增的预览事件偏移量
        private long blockBytes; // 当前会话实时块已占用字节估算
        private boolean blocksComplete = true; // 快照是否完整未因预算截断
        private Instant reasoningStartedAt; // 首次出现非空推理的时间戳
        private Instant reasoningFinishedAt; // 进入正文阶段后结束推理的时间戳

        private State(String runId) {
            this.runId = runId;
        }
    }
}
