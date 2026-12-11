package com.pilot.core.tool.runtime;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;

import com.pilot.core.util.ListenerList;
import com.pilot.kit.util.Checks;

/** 点选问题的等待表。工具线程阻塞，界面提交选项或自行填写的文字后唤醒。 */
public final class QuestionBroker {
    private final Clock clock;
    private final ConcurrentMap<String, Entry> waiting = new ConcurrentHashMap<>();
    private final ListenerList<Runnable> listeners = new ListenerList<>();

    public QuestionBroker() {
        this(Clock.systemUTC());
    }

    public QuestionBroker(Clock clock) {
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
    }

    public CompletableFuture<String> register(String callId) {
        return register(callId, "", "", List.of(), null);
    }

    /** 结构化提问展示参数：推荐选项、理由、多选与进度提示。 */
    public record Options(Integer recommendedIndex, List<String> rationales, boolean multiSelect, String stepHint) {
        public static final Options EMPTY = new Options(null, List.of(), false, "");
    }

    public CompletableFuture<String> register(String callId, String sessionId, String question, List<String> options,
        Duration timeout) {
        return register(callId, sessionId, question, options, timeout, Options.EMPTY);
    }

    public CompletableFuture<String> register(String callId, String sessionId, String question, List<String> options,
        Duration timeout, Options extra) {
        Options opts = extra == null ? Options.EMPTY : extra;
        Checks.isNotBlank(callId, () -> new IllegalArgumentException("callId must not be blank"));
        String cleanCallId = callId.strip();
        String cleanSessionId = sessionId == null ? "" : sessionId.strip();
        String cleanQuestion = question == null ? "" : question.strip();
        List<String> cleanOptions = options == null ? List.of()
            : options.stream().filter(Objects::nonNull).map(String::strip).filter(s -> !s.isBlank()).toList();
        Integer cleanRecommended = opts.recommendedIndex() != null && opts.recommendedIndex() >= 0
            && opts.recommendedIndex() < cleanOptions.size() ? opts.recommendedIndex() : null;
        List<String> cleanRationales = opts.rationales() == null ? List.of()
            : opts.rationales().stream().map(value -> value == null ? "" : value.strip()).toList();
        String cleanStepHint = opts.stepHint() == null ? "" : opts.stepHint().strip();
        Instant requestedAt = clock.instant();
        Instant expiresAt =
            timeout != null && !timeout.isNegative() && !timeout.isZero() ? requestedAt.plus(timeout) : null;
        CompletableFuture<String> future = new CompletableFuture<>();
        Entry entry = new Entry(new PendingQuestion(cleanCallId, cleanSessionId, cleanQuestion, cleanOptions,
            requestedAt, expiresAt, cleanRecommended, cleanRationales, opts.multiSelect(), cleanStepHint), future);
        Entry existing = waiting.putIfAbsent(cleanCallId, entry);
        Checks.isTrue(existing == null, () -> new IllegalStateException("问题已经在等待：" + cleanCallId));
        future.whenComplete((ignored, error) -> {
            if (waiting.remove(cleanCallId, entry)) {
                notifyListeners();
            }
        });
        notifyListeners();
        return future;
    }

    public boolean answer(String callId, String choice) {
        return completeAnswer(null, callId, choice, false);
    }

    public boolean answer(String sessionId, String callId, String choice) {
        return completeAnswer(sessionId, callId, choice, true);
    }

    private boolean completeAnswer(String sessionId, String callId, String choice, boolean checkSession) {
        if (callId == null || callId.isBlank() || choice == null || choice.isBlank()) {
            return false;
        }
        String cleanCallId = callId.strip();
        Entry entry = waiting.get(cleanCallId);
        if (entry == null) {
            return false;
        }
        if (checkSession) {
            String owner = entry.question().sessionId();
            String candidate = sessionId == null ? "" : sessionId.strip();
            if (!owner.isEmpty() && !owner.equals(candidate)) {
                return false;
            }
        }
        if (!waiting.remove(cleanCallId, entry)) {
            return false;
        }
        boolean completed = entry.future().complete(choice.strip());
        notifyListeners();
        return completed;
    }

    public boolean cancel(String callId) {
        if (callId == null || callId.isBlank()) {
            return false;
        }
        Entry entry = waiting.remove(callId.strip());
        if (entry == null) {
            return false;
        }
        entry.future().complete(null);
        notifyListeners();
        return true;
    }

    public List<PendingQuestion> pending() {
        return waiting.values().stream().map(Entry::question).sorted(Comparator.comparing(PendingQuestion::requestedAt))
            .toList();
    }

    public void addListener(Runnable listener) {
        listeners.add(listener);
    }

    public void removeListener(Runnable listener) {
        listeners.remove(listener);
    }

    private void notifyListeners() {
        listeners.broadcast(Runnable::run);
    }

    public record PendingQuestion(String callId, String sessionId, String question, List<String> options,
        Instant requestedAt, Instant expiresAt, Integer recommendedIndex, List<String> rationales, boolean multiSelect,
        String stepHint) {
        public PendingQuestion(String callId, String sessionId, String question, List<String> options,
            Instant requestedAt, Instant expiresAt) {
            this(callId, sessionId, question, options, requestedAt, expiresAt, null, List.of(), false, "");
        }
    }

    private record Entry(PendingQuestion question, CompletableFuture<String> future) {
    }
}
