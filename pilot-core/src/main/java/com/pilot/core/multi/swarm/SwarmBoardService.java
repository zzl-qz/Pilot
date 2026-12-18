package com.pilot.core.multi.swarm;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.BiConsumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import com.pilot.kit.util.Checks;

/**
 * 蜂群协同共享消息板与原子子任务看板（按父会话隔离，线程安全）。
 *
 * <p>对齐 Antigravity `/swarm` 协同机制：主协调者与多个并行工作子代理（即使运行在隔离 Git Worktree 中）
 * 均可通过共享消息板发布进展、{@code @mention} 对等成员、原子认领子任务并汇报阻塞与结论，
 * 既实现去中心化协同，又避免把冗长原始日志灌入主对话。
 */
public final class SwarmBoardService {
    public static final String STATUS_OPEN = "open";
    public static final String STATUS_CLAIMED = "claimed";
    public static final String STATUS_DONE = "done";
    public static final String STATUS_BLOCKED = "blocked";

    private static final System.Logger LOG = System.getLogger(SwarmBoardService.class.getName());
    private static final int MAX_MESSAGES_PER_BOARD = 200;
    private static final int MAX_TASKS_PER_BOARD = 100;
    private static final int MAX_CONTENT_CHARS = 2_000;
    private static final Pattern MENTION_PATTERN = Pattern.compile("@([A-Za-z0-9_:-]{1,40})");
    private static final Set<String> VALID_TOPICS = Set.of("update", "question", "blocker", "handoff", "decision");

    public record SwarmMessage(long seq, String sender, String topic, String content, List<String> mentions,
        Instant createdAt) {
        public SwarmMessage {
            sender = sender == null ? "" : sender.strip();
            topic = topic == null || topic.isBlank() ? "update" : topic.strip().toLowerCase(Locale.ROOT);
            content = content == null ? "" : content.strip();
            mentions = mentions == null ? List.of() : List.copyOf(mentions);
            createdAt = createdAt == null ? Instant.now() : createdAt;
        }
    }

    public record SwarmTask(String id, String title, String owner, String status, String summary,
        List<String> ownedPaths, Instant updatedAt) {
        public SwarmTask {
            id = id == null ? "" : id.strip();
            title = title == null ? "" : title.strip();
            owner = owner == null ? "" : owner.strip();
            status = status == null || status.isBlank() ? STATUS_OPEN : status.strip().toLowerCase(Locale.ROOT);
            summary = summary == null ? "" : summary.strip();
            ownedPaths = ownedPaths == null ? List.of() : List.copyOf(ownedPaths);
            updatedAt = updatedAt == null ? Instant.now() : updatedAt;
        }
    }

    public record BoardSnapshot(String sessionId, List<SwarmTask> tasks, List<SwarmMessage> messages) {
    }

    public record ClaimOutcome(boolean claimed, SwarmTask task, String reason) {
    }

    private static final class SessionBoard {
        long nextSeq;
        int nextTaskId;
        final List<SwarmMessage> messages = new ArrayList<>();
        final Map<String, SwarmTask> tasks = new LinkedHashMap<>();
    }

    private final ConcurrentMap<String, SessionBoard> boards = new ConcurrentHashMap<>();
    private final List<BiConsumer<String, SwarmMessage>> postListeners = new CopyOnWriteArrayList<>();

    /** 注册消息发布监听，供子代理运行时把 @mention 实时投递给同根会话下的活跃成员。 */
    public void addPostListener(BiConsumer<String, SwarmMessage> listener) {
        if (listener != null) {
            postListeners.add(listener);
        }
    }

    public SwarmMessage post(String sessionId, String sender, String rawTopic, String rawContent) {
        String key = requireSession(sessionId);
        String cleanSender = Checks.isNotBlank(sender, () -> new IllegalArgumentException("sender 不能为空")).strip();
        String content = Checks.isNotBlank(rawContent, () -> new IllegalArgumentException("消息内容不能为空")).strip();
        if (content.length() > MAX_CONTENT_CHARS) {
            content = content.substring(0, MAX_CONTENT_CHARS) + "…（已截断）";
        }
        String topic = normalizeTopic(rawTopic);
        List<String> mentions = extractMentions(content);
        SessionBoard board = boards.computeIfAbsent(key, ignored -> new SessionBoard());
        SwarmMessage created;
        synchronized (board) {
            created = new SwarmMessage(++board.nextSeq, cleanSender, topic, content, mentions, Instant.now());
            board.messages.add(created);
            if (board.messages.size() > MAX_MESSAGES_PER_BOARD) {
                board.messages.removeFirst();
            }
        }
        for (BiConsumer<String, SwarmMessage> listener : postListeners) {
            try {
                listener.accept(key, created);
            } catch (RuntimeException failure) {
                LOG.log(System.Logger.Level.DEBUG, "蜂群消息订阅者回调失败，已跳过", failure);
            }
        }
        return created;
    }

    public List<SwarmMessage> read(String sessionId, long sinceSeq, String mentionFilter, int limit) {
        String key = normalizeSession(sessionId);
        if (key.isEmpty()) {
            return List.of();
        }
        SessionBoard board = boards.get(key);
        if (board == null) {
            return List.of();
        }
        int max = limit <= 0 ? 30 : Math.min(limit, 100);
        String needle =
            mentionFilter == null ? "" : mentionFilter.strip().replaceFirst("^@", "").toLowerCase(Locale.ROOT);
        synchronized (board) {
            List<SwarmMessage> filtered = new ArrayList<>();
            for (SwarmMessage msg : board.messages) {
                if (msg.seq() <= sinceSeq) {
                    continue;
                }
                if (!needle.isEmpty() && !matchesMention(msg, needle)) {
                    continue;
                }
                filtered.add(msg);
            }
            int from = Math.max(0, filtered.size() - max);
            return List.copyOf(filtered.subList(from, filtered.size()));
        }
    }

    public SwarmTask createTask(String sessionId, String rawTitle, List<String> ownedPaths) {
        String key = requireSession(sessionId);
        String title = Checks.isNotBlank(rawTitle, () -> new IllegalArgumentException("子任务标题不能为空")).strip();
        List<String> cleanPaths = ownedPaths == null ? List.of()
            : ownedPaths.stream().filter(p -> p != null && !p.isBlank()).map(String::strip).distinct().toList();
        SessionBoard board = boards.computeIfAbsent(key, ignored -> new SessionBoard());
        synchronized (board) {
            Checks.isTrue(board.tasks.size() < MAX_TASKS_PER_BOARD,
                () -> new IllegalStateException("共享任务板条目已达上限（" + MAX_TASKS_PER_BOARD + "）"));
            String id = "task_" + (++board.nextTaskId);
            SwarmTask created = new SwarmTask(id, title, "", STATUS_OPEN, "", cleanPaths, Instant.now());
            board.tasks.put(id, created);
            return created;
        }
    }

    /** 原子认领共享任务：若已被其他并行子代理认领或已完成则立即拒绝，避免重复劳动。 */
    public ClaimOutcome claimTask(String sessionId, String rawTaskId, String rawWorker) {
        String key = requireSession(sessionId);
        String worker = Checks.isNotBlank(rawWorker, () -> new IllegalArgumentException("worker 不能为空")).strip();
        String taskId = rawTaskId == null ? "" : rawTaskId.strip();
        SessionBoard board = boards.get(key);
        if (board == null) {
            return new ClaimOutcome(false, null, "当前会话尚无共享任务板");
        }
        synchronized (board) {
            SwarmTask existing;
            if (taskId.isEmpty()) {
                existing =
                    board.tasks.values().stream().filter(t -> STATUS_OPEN.equals(t.status())).findFirst().orElse(null);
                if (existing == null) {
                    return new ClaimOutcome(false, null, "当前任务板没有可认领的 open 子任务");
                }
                taskId = existing.id();
            } else {
                existing = board.tasks.get(taskId);
                if (existing == null) {
                    return new ClaimOutcome(false, null, "未找到子任务：" + taskId);
                }
            }
            if (STATUS_DONE.equals(existing.status())) {
                return new ClaimOutcome(false, existing, "子任务 " + taskId + " 已由 " + existing.owner() + " 完成");
            }
            if (STATUS_CLAIMED.equals(existing.status()) && !worker.equalsIgnoreCase(existing.owner())) {
                return new ClaimOutcome(false, existing, "子任务 " + taskId + " 已被 " + existing.owner() + " 认领");
            }
            SwarmTask claimed = new SwarmTask(existing.id(), existing.title(), worker, STATUS_CLAIMED,
                existing.summary(), existing.ownedPaths(), Instant.now());
            board.tasks.put(taskId, claimed);
            return new ClaimOutcome(true, claimed, "");
        }
    }

    /** 释放子任务回 open，便于其他并行成员接手（仅当前 owner 或 coordinator 可操作）。 */
    public SwarmTask releaseTask(String sessionId, String rawTaskId, String rawActor, String rawReason) {
        String key = requireSession(sessionId);
        String taskId = Checks.isNotBlank(rawTaskId, () -> new IllegalArgumentException("task_id 不能为空")).strip();
        String actor = Checks.isNotBlank(rawActor, () -> new IllegalArgumentException("actor 不能为空")).strip();
        String reason = rawReason == null ? "" : rawReason.strip();
        if (reason.length() > MAX_CONTENT_CHARS) {
            reason = reason.substring(0, MAX_CONTENT_CHARS) + "…（已截断）";
        }
        SessionBoard board = boards.get(key);
        Checks.isNotNull(board, () -> new IllegalArgumentException("当前会话尚无共享任务板"));
        SwarmTask released;
        synchronized (board) {
            SwarmTask existing =
                Checks.isNotNull(board.tasks.get(taskId), () -> new IllegalArgumentException("未找到子任务：" + taskId));
            Checks.isTrue(!STATUS_DONE.equals(existing.status()),
                () -> new IllegalStateException("子任务 " + taskId + " 已完成，不能释放"));
            boolean allowed = "coordinator".equalsIgnoreCase(actor) || existing.owner().isEmpty()
                || existing.owner().equalsIgnoreCase(actor);
            Checks.isTrue(allowed, () -> new IllegalStateException(
                "子任务 " + taskId + " 当前由 " + existing.owner() + " 持有，仅当前认领者或 coordinator 可释放"));
            released = new SwarmTask(existing.id(), existing.title(), "", STATUS_OPEN, reason, existing.ownedPaths(),
                Instant.now());
            board.tasks.put(taskId, released);
        }
        String note = "[" + taskId + " released->open] " + released.title() + (reason.isEmpty() ? "" : " — " + reason)
            + " @coordinator";
        post(key, actor, "handoff", note);
        return released;
    }

    /** 子代理异常终止/中止时自动释放其仍持有的 claimed 子任务回 open，防止看板出现永久僵尸任务。 */
    public List<SwarmTask> releaseOwnedTasks(String sessionId, String rawWorker, String rawReason) {
        String key = normalizeSession(sessionId);
        String worker = rawWorker == null ? "" : rawWorker.strip();
        if (key.isEmpty() || worker.isEmpty()) {
            return List.of();
        }
        SessionBoard board = boards.get(key);
        if (board == null) {
            return List.of();
        }
        String reason = rawReason == null ? "成员已退出，任务已自动释放待重新认领" : rawReason.strip();
        List<SwarmTask> released = new ArrayList<>();
        synchronized (board) {
            for (Map.Entry<String, SwarmTask> entry : board.tasks.entrySet()) {
                SwarmTask task = entry.getValue();
                if (STATUS_CLAIMED.equals(task.status()) && worker.equalsIgnoreCase(task.owner())) {
                    SwarmTask reopened = new SwarmTask(task.id(), task.title(), "", STATUS_OPEN, reason,
                        task.ownedPaths(), Instant.now());
                    entry.setValue(reopened);
                    released.add(reopened);
                }
            }
        }
        for (SwarmTask task : released) {
            post(key, worker, "blocker",
                "[" + task.id() + " auto-released->open] " + task.title() + " — " + reason + " @coordinator");
        }
        return List.copyOf(released);
    }

    /** 标记子任务完成或阻塞，并自动向共享消息板广播精炼结果摘要。 */
    public SwarmTask completeTask(String sessionId, String rawTaskId, String rawWorker, String rawStatus,
        String rawSummary) {
        String key = requireSession(sessionId);
        String taskId = Checks.isNotBlank(rawTaskId, () -> new IllegalArgumentException("task_id 不能为空")).strip();
        String worker = Checks.isNotBlank(rawWorker, () -> new IllegalArgumentException("worker 不能为空")).strip();
        String status =
            STATUS_BLOCKED.equalsIgnoreCase(rawStatus == null ? "" : rawStatus.strip()) ? STATUS_BLOCKED : STATUS_DONE;
        String summary = rawSummary == null ? "" : rawSummary.strip();
        if (summary.length() > MAX_CONTENT_CHARS) {
            summary = summary.substring(0, MAX_CONTENT_CHARS) + "…（已截断）";
        }
        SessionBoard board = boards.get(key);
        Checks.isNotNull(board, () -> new IllegalArgumentException("当前会话尚无共享任务板"));
        SwarmTask updated;
        synchronized (board) {
            SwarmTask existing =
                Checks.isNotNull(board.tasks.get(taskId), () -> new IllegalArgumentException("未找到子任务：" + taskId));
            boolean ownedByOther = STATUS_CLAIMED.equals(existing.status()) && !existing.owner().isEmpty()
                && !existing.owner().equalsIgnoreCase(worker) && !"coordinator".equalsIgnoreCase(worker);
            Checks.isTrue(!ownedByOther, () -> new IllegalStateException(
                "子任务 " + taskId + " 当前由 " + existing.owner() + " 认领，无法由 " + worker + " 标记为 " + status));
            updated = new SwarmTask(existing.id(), existing.title(), worker, status, summary, existing.ownedPaths(),
                Instant.now());
            board.tasks.put(taskId, updated);
        }
        String note = "[" + taskId + " " + status + "] " + updated.title() + (summary.isEmpty() ? "" : " — " + summary)
            + " @coordinator";
        post(key, worker, STATUS_BLOCKED.equals(status) ? "blocker" : "update", note);
        return updated;
    }

    /** 返回精炼的一行任务板状态摘要，供 wait_agents 汇总时顺带提示协调者，无任务时返回空串。 */
    public String summaryLine(String sessionId) {
        String key = normalizeSession(sessionId);
        SessionBoard board = key.isEmpty() ? null : boards.get(key);
        if (board == null) {
            return "";
        }
        synchronized (board) {
            if (board.tasks.isEmpty()) {
                return "";
            }
            int open = 0;
            int claimed = 0;
            int done = 0;
            int blocked = 0;
            for (SwarmTask task : board.tasks.values()) {
                switch (task.status()) {
                    case STATUS_OPEN -> open++;
                    case STATUS_CLAIMED -> claimed++;
                    case STATUS_DONE -> done++;
                    case STATUS_BLOCKED -> blocked++;
                    default -> {
                    }
                }
            }
            return "蜂群任务板汇总：共 " + board.tasks.size() + " 项（open=" + open + ", claimed=" + claimed + ", done=" + done
                + ", blocked=" + blocked + "）";
        }
    }

    public boolean hasActivity(String sessionId) {
        String key = normalizeSession(sessionId);
        SessionBoard board = key.isEmpty() ? null : boards.get(key);
        if (board == null) {
            return false;
        }
        synchronized (board) {
            return !board.tasks.isEmpty() || !board.messages.isEmpty();
        }
    }

    public BoardSnapshot snapshot(String sessionId) {
        String key = normalizeSession(sessionId);
        SessionBoard board = key.isEmpty() ? null : boards.get(key);
        if (board == null) {
            return new BoardSnapshot(key, List.of(), List.of());
        }
        synchronized (board) {
            return new BoardSnapshot(key, List.copyOf(board.tasks.values()), List.copyOf(board.messages));
        }
    }

    public void clearSession(String sessionId) {
        String key = normalizeSession(sessionId);
        if (!key.isEmpty()) {
            boards.remove(key);
        }
    }

    private static boolean matchesMention(SwarmMessage msg, String needle) {
        for (String mention : msg.mentions()) {
            String lower = mention.toLowerCase(Locale.ROOT);
            if ("all".equals(lower) || lower.equals(needle)) {
                return true;
            }
        }
        return false;
    }

    private static List<String> extractMentions(String text) {
        Set<String> found = new LinkedHashSet<>();
        Matcher matcher = MENTION_PATTERN.matcher(text);
        while (matcher.find()) {
            found.add(matcher.group(1));
        }
        return List.copyOf(found);
    }

    private static String normalizeTopic(String raw) {
        String lower = raw == null ? "" : raw.strip().toLowerCase(Locale.ROOT);
        return VALID_TOPICS.contains(lower) ? lower : "update";
    }

    private static String requireSession(String sessionId) {
        String key = normalizeSession(sessionId);
        Checks.isTrue(!key.isEmpty(), () -> new IllegalArgumentException("sessionId 不能为空"));
        return key;
    }

    private static String normalizeSession(String sessionId) {
        return sessionId == null ? "" : sessionId.strip();
    }
}
