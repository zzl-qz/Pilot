package com.pilot.core.multi.swarm;

import com.pilot.kit.util.Checks;
import com.pilot.kit.util.Copies;
import lombok.EqualsAndHashCode;
import lombok.Getter;
import lombok.extern.slf4j.Slf4j;

import java.time.Instant;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.BiConsumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 蜂群协同共享消息板与原子子任务看板服务（按父会话隔离，线程安全）
 * 主协调者与并行子代理可通过共享消息板发布进展、@mention 对等成员、原子认领并同步子任务状态。
 */
@Slf4j
public class SwarmBoardService {

    public static final String STATUS_OPEN = "open";
    public static final String STATUS_CLAIMED = "claimed";
    public static final String STATUS_DONE = "done";
    public static final String STATUS_BLOCKED = "blocked";

    private static final int MAX_CONTENT_CHARS = 2_000;
    private static final Pattern MENTION_PATTERN = Pattern.compile("@([A-Za-z0-9_:-]{1,40})");
    private static final Set<String> VALID_TOPICS = Set.of("update", "question", "blocker", "handoff", "decision");

    /**
     * 共享消息板单条消息模型
     */
    @Getter
    @EqualsAndHashCode
    public static class SwarmMessage {
        private final long seq; // 会话内递增消息序号
        private final String sender; // 发送方成员标识
        private final String topic; // 消息主题（update/question/blocker/handoff/decision）
        private final String content; // 消息正文
        private final List<String> mentions; // 正文中解析出的 @mention 成员列表
        private final Instant createdAt; // 消息创建时间

        public SwarmMessage(long seq, String sender, String topic, String content, List<String> mentions,
                            Instant createdAt) {
            this.seq = seq;
            this.sender = Copies.trimmed(sender);
            this.topic = (topic == null || topic.isBlank()) ? "update" : topic.strip().toLowerCase(Locale.ROOT);
            this.content = Copies.trimmed(content);
            this.mentions = Copies.list(mentions);
            this.createdAt = createdAt == null ? Instant.now() : createdAt;
        }

        public long seq() {
            return seq;
        }

        public String sender() {
            return sender;
        }

        public String topic() {
            return topic;
        }

        public String content() {
            return content;
        }

        public List<String> mentions() {
            return mentions;
        }

        public Instant createdAt() {
            return createdAt;
        }
    }

    /**
     * 共享任务板单个子任务模型
     */
    @Getter
    @EqualsAndHashCode
    public static class SwarmTask {
        private final String id; // 子任务唯一编号（如 task_1）
        private final String title; // 子任务标题
        private final String owner; // 当前认领成员（open 时为空串）
        private final String status; // 任务状态（open/claimed/done/blocked）
        private final String summary; // 完成、阻塞或释放时的摘要说明
        private final List<String> ownedPaths; // 声明负责的文件路径范围
        private final Instant updatedAt; // 最近状态更新时间

        public SwarmTask(String id, String title, String owner, String status, String summary,
                         List<String> ownedPaths, Instant updatedAt) {
            this.id = Copies.trimmed(id);
            this.title = Copies.trimmed(title);
            this.owner = Copies.trimmed(owner);
            this.status = (status == null || status.isBlank())
                    ? STATUS_OPEN
                    : status.strip().toLowerCase(Locale.ROOT);
            this.summary = Copies.trimmed(summary);
            this.ownedPaths = Copies.list(ownedPaths);
            this.updatedAt = updatedAt == null ? Instant.now() : updatedAt;
        }

        public String id() {
            return id;
        }

        public String title() {
            return title;
        }

        public String owner() {
            return owner;
        }

        public String status() {
            return status;
        }

        public String summary() {
            return summary;
        }

        public List<String> ownedPaths() {
            return ownedPaths;
        }

        public Instant updatedAt() {
            return updatedAt;
        }
    }

    /**
     * 单个会话的共享看板只读快照
     */
    @Getter
    @EqualsAndHashCode
    public static class BoardSnapshot {
        private final String sessionId; // 父会话标识
        private final List<SwarmTask> tasks; // 当前全部子任务快照
        private final List<SwarmMessage> messages; // 当前全部消息快照

        public BoardSnapshot(String sessionId, List<SwarmTask> tasks, List<SwarmMessage> messages) {
            this.sessionId = sessionId;
            this.tasks = Copies.list(tasks);
            this.messages = Copies.list(messages);
        }

        public String sessionId() {
            return sessionId;
        }

        public List<SwarmTask> tasks() {
            return tasks;
        }

        public List<SwarmMessage> messages() {
            return messages;
        }
    }

    /**
     * 子任务原子认领结果
     */
    @Getter
    @EqualsAndHashCode
    public static class ClaimOutcome {
        private final boolean claimed; // 是否认领成功
        private final SwarmTask task; // 关联子任务（找不到时为 null）
        private final String reason; // 认领失败原因（成功时为空串）

        public ClaimOutcome(boolean claimed, SwarmTask task, String reason) {
            this.claimed = claimed;
            this.task = task;
            this.reason = reason;
        }

        public boolean claimed() {
            return claimed;
        }

        public SwarmTask task() {
            return task;
        }

        public String reason() {
            return reason;
        }
    }

    private final ConcurrentMap<String, SwarmSessionBoard> boards = new ConcurrentHashMap<>(); // 按父会话隔离的看板表
    private final List<BiConsumer<String, SwarmMessage>> postListeners = new CopyOnWriteArrayList<>(); // 消息发布监听列表

    /**
     * 注册消息发布监听，供运行时将 @mention 实时投递给同父会话下的活跃成员
     */
    public void addPostListener(BiConsumer<String, SwarmMessage> listener) {
        if (listener != null) {
            postListeners.add(listener);
        }
    }

    /**
     * 向指定会话共享消息板发布一条消息并触发订阅者回调
     */
    public SwarmMessage post(String sessionId, String sender, String rawTopic, String rawContent) {
        String key = requireSession(sessionId);
        String cleanSender = Checks.isNotBlank(sender, "sender 不能为空");
        String content = truncate(Checks.isNotBlank(rawContent, "消息内容不能为空"));
        String topic = normalizeTopic(rawTopic);
        List<String> mentions = extractMentions(content);

        SwarmSessionBoard board = boards.computeIfAbsent(key, ignored -> new SwarmSessionBoard());
        SwarmMessage created = board.appendMessage(cleanSender, topic, content, mentions);
        notifyListeners(key, created);
        return created;
    }

    /**
     * 读取指定序号之后的新消息，可按 @mention 过滤并限制返回条数
     */
    public List<SwarmMessage> read(String sessionId, long sinceSeq, String mentionFilter, int limit) {
        String key = Copies.trimmed(sessionId);
        SwarmSessionBoard board = key.isEmpty() ? null : boards.get(key);
        if (board == null) {
            return List.of();
        }

        int max = limit <= 0 ? 30 : Math.min(limit, 100);
        String needle = normalizeMentionFilter(mentionFilter);
        return board.readMessages(sinceSeq, needle, max);
    }

    /**
     * 在指定会话看板中新建一条 open 子任务
     */
    public SwarmTask createTask(String sessionId, String rawTitle, List<String> ownedPaths) {
        String key = requireSession(sessionId);
        String title = Checks.isNotBlank(rawTitle, "子任务标题不能为空");
        List<String> cleanPaths = ownedPaths == null
                ? List.of()
                : ownedPaths.stream().filter(p -> p != null && !p.isBlank()).map(String::strip).distinct().toList();

        SwarmSessionBoard board = boards.computeIfAbsent(key, ignored -> new SwarmSessionBoard());
        return board.createTask(title, cleanPaths);
    }

    /**
     * 原子认领共享任务；若已被其他并行成员认领或已完成则拒绝
     */
    public ClaimOutcome claimTask(String sessionId, String rawTaskId, String rawWorker) {
        String key = requireSession(sessionId);
        String worker = Checks.isNotBlank(rawWorker, "worker 不能为空");
        String taskId = Copies.trimmed(rawTaskId);

        SwarmSessionBoard board = boards.get(key);
        if (board == null) {
            return new ClaimOutcome(false, null, "当前会话尚无共享任务板");
        }
        return board.claimTask(taskId, worker);
    }

    /**
     * 释放子任务回 open 便于他人接手，并向消息板广播交接说明
     */
    public SwarmTask releaseTask(String sessionId, String rawTaskId, String rawActor, String rawReason) {
        String key = requireSession(sessionId);
        String taskId = Checks.isNotBlank(rawTaskId, "task_id 不能为空");
        String actor = Checks.isNotBlank(rawActor, "actor 不能为空");
        String reason = truncate(Copies.trimmed(rawReason));

        SwarmSessionBoard board = Checks.isNotNull(boards.get(key), "当前会话尚无共享任务板");
        SwarmTask released = board.releaseTask(taskId, actor, reason);

        String note = "[" + taskId + " released->open] " + released.getTitle()
                + (reason.isEmpty() ? "" : " — " + reason) + " @coordinator";
        post(key, actor, "handoff", note);
        return released;
    }

    /**
     * 子代理异常退出时自动释放其持有的所有 claimed 子任务回 open，防止僵尸任务
     */
    public List<SwarmTask> releaseOwnedTasks(String sessionId, String rawWorker, String rawReason) {
        String key = Copies.trimmed(sessionId);
        String worker = Copies.trimmed(rawWorker);
        if (key.isEmpty() || worker.isEmpty()) {
            return List.of();
        }

        SwarmSessionBoard board = boards.get(key);
        if (board == null) {
            return List.of();
        }

        // 先原子把该成员名下任务批量退回 open，再在锁外逐条发 blocker 消息提醒协调者重新派发
        String reason = rawReason == null ? "成员已退出，任务已自动释放待重新认领" : rawReason.strip();
        List<SwarmTask> released = board.releaseOwnedTasks(worker, reason);
        for (SwarmTask task : released) {
            post(key, worker, "blocker",
                    "[" + task.getId() + " auto-released->open] " + task.getTitle() + " — " + reason + " @coordinator");
        }
        return released;
    }

    /**
     * 标记子任务完成或阻塞，并向共享消息板广播精炼结论摘要
     */
    public SwarmTask completeTask(String sessionId, String rawTaskId, String rawWorker, String rawStatus,
                                  String rawSummary) {
        String key = requireSession(sessionId);
        String taskId = Checks.isNotBlank(rawTaskId, "task_id 不能为空");
        String worker = Checks.isNotBlank(rawWorker, "worker 不能为空");
        String status = STATUS_BLOCKED.equalsIgnoreCase(Copies.trimmed(rawStatus)) ? STATUS_BLOCKED : STATUS_DONE;
        String summary = truncate(Copies.trimmed(rawSummary));

        // 状态落盘后再发广播，确保 @coordinator 收到通知去查看板时一定能看到最新状态
        SwarmSessionBoard board = Checks.isNotNull(boards.get(key), "当前会话尚无共享任务板");
        SwarmTask updated = board.completeTask(taskId, worker, status, summary);

        String note = "[" + taskId + " " + status + "] " + updated.getTitle()
                + (summary.isEmpty() ? "" : " — " + summary) + " @coordinator";
        post(key, worker, STATUS_BLOCKED.equals(status) ? "blocker" : "update", note);
        return updated;
    }

    /**
     * 返回单行任务板状态汇总，无任务时返回空串
     */
    public String summaryLine(String sessionId) {
        String key = Copies.trimmed(sessionId);
        SwarmSessionBoard board = key.isEmpty() ? null : boards.get(key);
        return board == null ? "" : board.summaryLine();
    }

    public boolean hasActivity(String sessionId) {
        String key = Copies.trimmed(sessionId);
        SwarmSessionBoard board = key.isEmpty() ? null : boards.get(key);
        return board != null && board.hasActivity();
    }

    public BoardSnapshot snapshot(String sessionId) {
        String key = Copies.trimmed(sessionId);
        SwarmSessionBoard board = key.isEmpty() ? null : boards.get(key);
        return board == null ? new BoardSnapshot(key, List.of(), List.of()) : board.snapshot(key);
    }

    public void clearSession(String sessionId) {
        String key = Copies.trimmed(sessionId);
        if (!key.isEmpty()) {
            boards.remove(key);
        }
    }

    // 通知所有消息监听者，单个订阅者异常不影响其他监听者或发帖主流程
    private void notifyListeners(String sessionId, SwarmMessage message) {
        for (BiConsumer<String, SwarmMessage> listener : postListeners) {
            try {
                listener.accept(sessionId, message);
            } catch (RuntimeException failure) {
                log.debug("蜂群消息订阅者回调失败，已跳过", failure);
            }
        }
    }

    private static String truncate(String text) {
        if (text.length() > MAX_CONTENT_CHARS) {
            return text.substring(0, MAX_CONTENT_CHARS) + "…（已截断）";
        }
        return text;
    }

    // 从正文中提取去重后的 @mention 成员名列表
    private static List<String> extractMentions(String text) {
        Set<String> found = new LinkedHashSet<>();
        Matcher matcher = MENTION_PATTERN.matcher(text);
        while (matcher.find()) {
            found.add(matcher.group(1));
        }
        return List.copyOf(found);
    }

    private static String normalizeTopic(String raw) {
        String lower = Copies.trimmed(raw).toLowerCase(Locale.ROOT);
        return VALID_TOPICS.contains(lower) ? lower : "update";
    }

    // 清洗 @mention 过滤词：剥掉前导 @ 并统一转小写
    private static String normalizeMentionFilter(String mentionFilter) {
        String cleaned = Copies.trimmed(mentionFilter);
        if (cleaned.startsWith("@")) {
            cleaned = cleaned.substring(1);
        }
        return cleaned.toLowerCase(Locale.ROOT);
    }

    private static String requireSession(String sessionId) {
        String key = Copies.trimmed(sessionId);
        Checks.isTrue(!key.isEmpty(), "sessionId 不能为空");
        return key;
    }
}
