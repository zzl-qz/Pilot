package com.pilot.core.session;

import java.time.Instant;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import java.util.function.LongSupplier;

import com.pilot.core.block.AssistantBlockKind;
import com.pilot.core.block.AssistantBlockPhase;
import com.pilot.core.event.AssistantBlockPreview;

/** 合并同块的临时流式文本/推理预览，保留首片序号与到达时间以及最新 revision。 */
final class BlockPreviewAggregator {
    record Input(String sessionId, String runId, AssistantBlockPreview preview, Instant timestamp) {
    }

    record Output(String sessionId, String runId, long sequence, Instant timestamp, AssistantBlockPreview preview) {
    }

    private static final class Pending {
        final String runId;
        final String blockId;
        final int ordinal;
        final AssistantBlockKind kind;
        final long sequence;
        final Instant timestamp;
        final StringBuilder delta = new StringBuilder();
        int revision;
        AssistantBlockPhase phase;
        int bytes;
        ScheduledFuture<?> timer;

        Pending(Input input, long sequence) {
            AssistantBlockPreview preview = input.preview();
            this.runId = input.runId();
            this.blockId = preview.blockId();
            this.ordinal = preview.ordinal();
            this.kind = preview.kind();
            this.sequence = sequence;
            this.timestamp = input.timestamp();
            this.revision = preview.revision();
            this.phase = preview.phase();
        }
    }

    private final PreviewLimits limits;
    private final ScheduledExecutorService scheduler;
    private final Map<String, Pending> pending = new ConcurrentHashMap<>();
    private final AtomicInteger pendingSessions = new AtomicInteger();

    BlockPreviewAggregator(PreviewLimits limits, ScheduledExecutorService scheduler) {
        this.limits = Objects.requireNonNull(limits);
        this.scheduler = Objects.requireNonNull(scheduler);
    }

    boolean accept(Input input, LongSupplier sequenceWithoutPending, Consumer<Output> output,
        Consumer<Runnable> timerDispatch) {
        AssistantBlockPreview preview = input.preview();
        Pending current = pending.get(input.sessionId());
        if (current != null && !current.runId.equals(input.runId())) {
            return false;
        }
        boolean immediate = preview.isReset() || preview.kind() == AssistantBlockKind.TOOL;
        if (current != null
            && (immediate || !current.blockId.equals(preview.blockId()) || current.kind != preview.kind())) {
            finish(input.sessionId(), output, false);
            current = null;
        }
        long sequence = current == null ? sequenceWithoutPending.getAsLong() : current.sequence;
        if (sequence < 1) {
            return false;
        }
        if (immediate) {
            output.accept(new Output(input.sessionId(), input.runId(), sequence, input.timestamp(), preview));
            return true;
        }
        return appendText(input, sequence, current, output, timerDispatch);
    }

    private boolean appendText(Input input, long sequence, Pending current, Consumer<Output> output,
        Consumer<Runnable> timerDispatch) {
        AssistantBlockPreview preview = input.preview();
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
            finish(input.sessionId(), output, false);
            target = null;
        }
        // 单帧超过合并上限时整帧透传，严禁拆成多个同 revision 碎片（接收端按 revision 幂等会丢弃后续碎片）。
        if (target == null && incomingBytes >= limits.mergeBytes()) {
            output.accept(new Output(input.sessionId(), input.runId(), sequence, input.timestamp(), preview));
            return true;
        }
        if (target == null) {
            if (pendingSessions.incrementAndGet() > limits.sessions()) {
                pendingSessions.decrementAndGet();
                output.accept(new Output(input.sessionId(), input.runId(), sequence, input.timestamp(), preview));
                return true;
            }
            target = new Pending(input, sequence);
            pending.put(input.sessionId(), target);
            Pending expected = target;
            target.timer = scheduler.schedule(
                () -> timerDispatch.accept(() -> finishIfCurrent(input.sessionId(), expected, output)),
                limits.mergeMillis(), TimeUnit.MILLISECONDS);
        }
        target.revision = Math.max(target.revision, preview.revision());
        if (preview.phase() != null) {
            target.phase = preview.phase();
        }
        target.delta.append(text);
        target.bytes += incomingBytes;
        return true;
    }

    private static int utf8Length(String text) {
        int total = 0;
        for (int i = 0; i < text.length();) {
            int point = text.codePointAt(i);
            total += point <= 0x7f ? 1 : point <= 0x7ff ? 2 : point <= 0xffff ? 3 : 4;
            i += Character.charCount(point);
        }
        return total;
    }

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

    int pendingSessions() {
        return pendingSessions.get();
    }
}
