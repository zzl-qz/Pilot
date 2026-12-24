package com.pilot.core.session;

import com.pilot.core.block.AssistantBlockKind;
import com.pilot.core.block.AssistantBlockPhase;
import com.pilot.core.event.AssistantBlockPreview;
import com.pilot.kit.util.Checks;
import lombok.Getter;

import java.time.Instant;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import java.util.function.LongSupplier;

/**
 * 合并同一块内的临时流式文本/推理预览，保留首片序号、首片到达时间及最新 revision
 */
class BlockPreviewAggregator {

    private final PreviewLimits limits; // 合并窗口、单帧字节上限与并发会话预算
    private final ScheduledExecutorService scheduler; // 窗口到期定时刷出调度器
    private final Map<String, Pending> pending = new ConcurrentHashMap<>(); // sessionId -> 正在聚合的块缓存
    private final AtomicInteger pendingSessions = new AtomicInteger(); // 当前处于聚合窗口中的会话数

    BlockPreviewAggregator(PreviewLimits limits, ScheduledExecutorService scheduler) {
        this.limits = Checks.isNotNull(limits, "previewLimits 不能为空");
        this.scheduler = Checks.isNotNull(scheduler, "scheduler 不能为空");
    }

    /**
     * 接收单条块预览增量；若属于过期运行或无合法游标序号则返回 false
     */
    boolean accept(Input input, LongSupplier sequenceWithoutPending, Consumer<Output> output,
                   Consumer<Runnable> timerDispatch) {
        AssistantBlockPreview preview = input.getPreview();
        Pending current = pending.get(input.getSessionId());
        if (current != null && !current.runId.equals(input.getRunId())) {
            return false;
        }

        // 1. 重置帧、工具块或切换块/类型前，先把当前待刷出聚合块顺序发出
        boolean immediate = preview.isReset() || preview.kind() == AssistantBlockKind.TOOL;
        if (current != null
                && (immediate || !current.blockId.equals(preview.blockId()) || current.kind != preview.kind())) {
            finish(input.getSessionId(), output, false);
            current = null;
        }

        // 2. 确认基准游标序号；无已落库基线时丢弃迟到预览
        long sequence = current == null ? sequenceWithoutPending.getAsLong() : current.sequence;
        if (sequence < 1) {
            return false;
        }
        if (immediate) {
            output.accept(new Output(input.getSessionId(), input.getRunId(), sequence, input.getTimestamp(), preview));
            return true;
        }

        // 3. 文本/推理增量按窗口和字节上限聚合
        return appendText(input, sequence, current, output, timerDispatch);
    }

    /**
     * 结束指定会话的待刷出聚合窗口；discard 为 true 时直接丢弃，否则立即发出
     */
    void finish(String sessionId, Consumer<Output> output, boolean discard) {
        Pending value = pending.remove(sessionId);
        if (value == null) {
            return;
        }
        pendingSessions.decrementAndGet();
        if (value.timer != null) {
            value.timer.cancel(false);
        }
        if (!discard) {
            emit(sessionId, value, output);
        }
    }

    int pendingSessions() {
        return pendingSessions.get();
    }

    private boolean appendText(Input input, long sequence, Pending current, Consumer<Output> output,
                               Consumer<Runnable> timerDispatch) {
        AssistantBlockPreview preview = input.getPreview();
        String text = preview.delta() == null ? "" : preview.delta();
        if (text.isEmpty()) {
            return true;
        }
        if (current != null && preview.revision() <= current.revision) {
            return true;
        }

        int incomingBytes = utf8Length(text);
        Pending target = current;
        if (target != null && target.bytes + incomingBytes > limits.mergeBytes()) {
            finish(input.getSessionId(), output, false);
            target = null;
        }

        // 单帧超过合并上限时整帧透传，严禁拆成多个同 revision 碎片（接收端按 revision 幂等会丢弃后续碎片）
        if (target == null && incomingBytes >= limits.mergeBytes()) {
            output.accept(new Output(input.getSessionId(), input.getRunId(), sequence, input.getTimestamp(), preview));
            return true;
        }

        target = target != null ? target : openPending(input, sequence, output, timerDispatch);
        if (target == null) return true;

        target.revision = Math.max(target.revision, preview.revision());
        if (preview.phase() != null) {
            target.phase = preview.phase();
        }
        target.delta.append(text);
        target.bytes += incomingBytes;
        return true;
    }

    private Pending openPending(Input input, long sequence, Consumer<Output> output,
                                Consumer<Runnable> timerDispatch) {
        if (pendingSessions.incrementAndGet() > limits.sessions()) {
            pendingSessions.decrementAndGet();
            output.accept(new Output(
                    input.getSessionId(), input.getRunId(), sequence, input.getTimestamp(), input.getPreview()));
            return null;
        }
        Pending created = new Pending(input, sequence);
        pending.put(input.getSessionId(), created);
        created.timer = scheduler.schedule(
                () -> timerDispatch.accept(() -> finishIfCurrent(input.getSessionId(), created, output)),
                limits.mergeMillis(), TimeUnit.MILLISECONDS);
        return created;
    }

    private void finishIfCurrent(String sessionId, Pending expected, Consumer<Output> output) {
        if (pending.remove(sessionId, expected)) {
            pendingSessions.decrementAndGet();
            emit(sessionId, expected, output);
        }
    }

    private static void emit(String sessionId, Pending value, Consumer<Output> output) {
        AssistantBlockPreview merged = new AssistantBlockPreview(value.blockId, value.ordinal, value.kind,
                value.revision, value.delta.toString(), null, null, value.phase);
        output.accept(new Output(sessionId, value.runId, value.sequence, value.timestamp, merged));
    }

    private static int utf8Length(String text) {
        int total = 0;
        for (int i = 0; i < text.length(); ) {
            int point = text.codePointAt(i);
            total += point <= 0x7f ? 1 : point <= 0x7ff ? 2 : point <= 0xffff ? 3 : 4;
            i += Character.charCount(point);
        }
        return total;
    }

    /**
     * 送入聚合器的单条预览输入
     */
    @Getter
    static class Input {

        private final String sessionId; // 会话 ID
        private final String runId; // 运行 ID
        private final AssistantBlockPreview preview; // 原始块预览增量
        private final Instant timestamp; // 预览到达时间戳

        Input(String sessionId, String runId, AssistantBlockPreview preview, Instant timestamp) {
            this.sessionId = sessionId;
            this.runId = runId;
            this.preview = preview;
            this.timestamp = timestamp;
        }
    }

    /**
     * 聚合窗口刷出或透传后的输出帧
     */
    @Getter
    static class Output {

        private final String sessionId; // 会话 ID
        private final String runId; // 运行 ID
        private final long sequence; // 沿用的已落库基准序号
        private final Instant timestamp; // 首片到达时间戳
        private final AssistantBlockPreview preview; // 合并或透传后的块预览

        Output(String sessionId, String runId, long sequence, Instant timestamp, AssistantBlockPreview preview) {
            this.sessionId = sessionId;
            this.runId = runId;
            this.sequence = sequence;
            this.timestamp = timestamp;
            this.preview = preview;
        }
    }

    /**
     * 单会话当前正在累积的文本/推理块状态
     */
    private static class Pending {

        private final String runId; // 所属运行 ID
        private final String blockId; // 正在聚合的块 ID
        private final int ordinal; // 块顺序号
        private final AssistantBlockKind kind; // 块类型
        private final long sequence; // 首片捕获的已落库序号
        private final Instant timestamp; // 首片到达时间
        private final StringBuilder delta = new StringBuilder(); // 合并后的增量文本
        private int revision; // 最新已合入版本号
        private AssistantBlockPhase phase; // 最新阶段标记
        private int bytes; // 已累积 UTF-8 字节数
        private ScheduledFuture<?> timer; // 合并窗口刷出定时器

        private Pending(Input input, long sequence) {
            AssistantBlockPreview preview = input.getPreview();
            this.runId = input.getRunId();
            this.blockId = preview.blockId();
            this.ordinal = preview.ordinal();
            this.kind = preview.kind();
            this.sequence = sequence;
            this.timestamp = input.getTimestamp();
            this.revision = preview.revision();
            this.phase = preview.phase();
        }
    }
}
