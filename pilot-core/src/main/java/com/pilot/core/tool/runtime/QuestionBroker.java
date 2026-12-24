package com.pilot.core.tool.runtime;

import com.pilot.core.util.ListenerList;
import com.pilot.kit.util.Checks;
import com.pilot.kit.util.Copies;
import lombok.Getter;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;

/**
 * 点选问题的等待表：工具线程阻塞等待，界面提交选项或自定义文本后唤醒
 */
public class QuestionBroker {

    private final Clock clock; // 时间源，用于计算提问时间与过期时刻
    private final ConcurrentMap<String, Entry> waiting = new ConcurrentHashMap<>(); // callId -> 等待回答的提问条目
    private final ListenerList<Runnable> listeners = new ListenerList<>(); // 等待列表变更监听器

    /**
     * 结构化提问展示参数：推荐选项、理由、多选与进度提示
     */
    public record Options(
            Integer recommendedIndex,
            List<String> rationales,
            boolean multiSelect,
            String stepHint) {
        public static final Options EMPTY = new Options(null, List.of(), false, "");
    }

    /**
     * 等待用户回答的提问快照
     */
    public record PendingQuestion(
            String callId,
            String sessionId,
            String question,
            List<String> options,
            Instant requestedAt,
            Instant expiresAt,
            Integer recommendedIndex,
            List<String> rationales,
            boolean multiSelect,
            String stepHint) {

        public PendingQuestion(String callId, String sessionId, String question, List<String> options,
                               Instant requestedAt, Instant expiresAt) {
            this(callId, sessionId, question, options, requestedAt, expiresAt, null, List.of(), false, "");
        }
    }

    @Getter
    private static class Entry {
        private final PendingQuestion question; // 待回答问题快照
        private final CompletableFuture<String> future; // 阻塞工具线程的结果 Future

        Entry(PendingQuestion question, CompletableFuture<String> future) {
            this.question = question;
            this.future = future;
        }
    }

    public QuestionBroker() {
        this(Clock.systemUTC());
    }

    public QuestionBroker(Clock clock) {
        this.clock = Checks.isNotNull(clock, "clock 不能为空");
    }

    public CompletableFuture<String> register(String callId) {
        return register(callId, "", "", List.of(), null);
    }

    public CompletableFuture<String> register(String callId, String sessionId, String question, List<String> options,
                                              Duration timeout) {
        return register(callId, sessionId, question, options, timeout, Options.EMPTY);
    }

    // 登记一条待回答提问并返回阻塞 Future，结束时自动清表并通知 UI 监听方
    public CompletableFuture<String> register(String callId, String sessionId, String question, List<String> options,
                                              Duration timeout, Options extra) {
        // 清洗并归一化提问参数与可选展示配置
        Options opts = extra == null ? Options.EMPTY : extra;
        String cleanCallId = Checks.isNotBlank(callId, "callId 不能为空");
        String cleanSessionId = Copies.trimmed(sessionId);
        String cleanQuestion = Copies.trimmed(question);
        List<String> cleanOptions = options == null ? List.of()
                : options.stream().filter(Objects::nonNull).map(String::strip).filter(s -> !s.isBlank()).toList();
        Integer cleanRecommended = opts.recommendedIndex() != null
                && opts.recommendedIndex() >= 0
                && opts.recommendedIndex() < cleanOptions.size()
                ? opts.recommendedIndex() : null;
        List<String> cleanRationales = opts.rationales() == null ? List.of()
                : opts.rationales().stream().map(Copies::trimmed).toList();
        String cleanStepHint = Copies.trimmed(opts.stepHint());

        Instant requestedAt = clock.instant();
        Instant expiresAt = timeout != null && !timeout.isNegative() && !timeout.isZero()
                ? requestedAt.plus(timeout) : null;

        // 登记等待条目，并在 Future 结束时自动清理残留记录
        CompletableFuture<String> future = new CompletableFuture<>();
        PendingQuestion pending = new PendingQuestion(cleanCallId, cleanSessionId, cleanQuestion, cleanOptions,
                requestedAt, expiresAt, cleanRecommended, cleanRationales, opts.multiSelect(), cleanStepHint);
        Entry entry = new Entry(pending, future);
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

    // 取消指定提问并用 null 唤醒阻塞中的工具线程
    public boolean cancel(String callId) {
        if (callId == null || callId.isBlank()) {
            return false;
        }
        Entry entry = waiting.remove(callId.strip());
        if (entry == null) {
            return false;
        }
        entry.getFuture().complete(null);
        notifyListeners();
        return true;
    }

    // 返回当前所有待回答问题，按发起时间升序排列
    public List<PendingQuestion> pending() {
        return waiting.values().stream()
                .map(Entry::getQuestion)
                .sorted(Comparator.comparing(PendingQuestion::requestedAt))
                .toList();
    }

    public void addListener(Runnable listener) {
        listeners.add(listener);
    }

    public void removeListener(Runnable listener) {
        listeners.remove(listener);
    }

    // 提交用户回答并唤醒工具线程；带会话校验时防止跨会话误答别人的提问
    private boolean completeAnswer(String sessionId, String callId, String choice, boolean checkSession) {
        if (callId == null || callId.isBlank() || choice == null || choice.isBlank()) {
            return false;
        }

        // 先按会话归属核验，再用原子 remove(key, entry) 防止并发重复提交
        String cleanCallId = callId.strip();
        Entry entry = waiting.get(cleanCallId);
        if (entry == null) {
            return false;
        }
        if (checkSession && !matchesSession(entry, sessionId)) return false;
        if (!waiting.remove(cleanCallId, entry)) return false;
        boolean completed = entry.getFuture().complete(choice.strip());
        notifyListeners();
        return completed;
    }

    // 校验提问是否归属目标会话（未绑定 sessionId 的提问允许任意端作答）
    private static boolean matchesSession(Entry entry, String sessionId) {
        String owner = entry.getQuestion().sessionId();
        return owner.isEmpty() || owner.equals(Copies.trimmed(sessionId));
    }

    private void notifyListeners() {
        listeners.broadcast(Runnable::run);
    }
}
