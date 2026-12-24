package com.pilot.core.multi.swarm;

import com.pilot.core.multi.swarm.SwarmBoardService.BoardSnapshot;
import com.pilot.core.multi.swarm.SwarmBoardService.ClaimOutcome;
import com.pilot.core.multi.swarm.SwarmBoardService.SwarmMessage;
import com.pilot.core.multi.swarm.SwarmBoardService.SwarmTask;
import com.pilot.kit.util.Checks;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 单父会话维度的蜂群消息板与子任务状态机（内部方法均加锁保证原子性，不持锁触发外部回调）
 */
class SwarmSessionBoard {

    private static final int MAX_MESSAGES_PER_BOARD = 200;
    private static final int MAX_TASKS_PER_BOARD = 100;

    private long nextSeq; // 下一条消息自增序号
    private int nextTaskId; // 下一个子任务自增编号
    private final List<SwarmMessage> messages = new ArrayList<>(); // 环形淘汰的消息列表
    private final Map<String, SwarmTask> tasks = new LinkedHashMap<>(); // 按创建顺序维护的子任务表

    /**
     * 追加一条蜂群消息并在超出容量时淘汰最旧消息
     */
    synchronized SwarmMessage appendMessage(String sender, String topic, String content, List<String> mentions) {
        SwarmMessage created = new SwarmMessage(++nextSeq, sender, topic, content, mentions, Instant.now());
        messages.add(created);
        if (messages.size() > MAX_MESSAGES_PER_BOARD) {
            messages.removeFirst();
        }
        return created;
    }

    /**
     * 按序号游标与 @mention 过滤条件读取最新若干条消息
     */
    synchronized List<SwarmMessage> readMessages(long sinceSeq, String mentionNeedle, int max) {
        List<SwarmMessage> filtered = new ArrayList<>();
        for (SwarmMessage msg : messages) {
            if (msg.getSeq() <= sinceSeq) {
                continue;
            }
            if (!mentionNeedle.isEmpty() && !matchesMention(msg, mentionNeedle)) {
                continue;
            }
            filtered.add(msg);
        }
        int from = Math.max(0, filtered.size() - max);
        return List.copyOf(filtered.subList(from, filtered.size()));
    }

    /**
     * 创建新的 open 状态子任务
     */
    synchronized SwarmTask createTask(String title, List<String> ownedPaths) {
        Checks.isTrue(tasks.size() < MAX_TASKS_PER_BOARD,
                () -> new IllegalStateException("共享任务板条目已达上限（" + MAX_TASKS_PER_BOARD + "）"));
        String id = "task_" + (++nextTaskId);
        SwarmTask created = new SwarmTask(id, title, "", SwarmBoardService.STATUS_OPEN, "", ownedPaths, Instant.now());
        tasks.put(id, created);
        return created;
    }

    /**
     * 原子认领指定子任务（taskId 为空时自动认领首个 open 子任务）
     */
    synchronized ClaimOutcome claimTask(String taskId, String worker) {
        // 1. 没指定 taskId 时自动捞第一条 open 任务；指定了就直接按 ID 查
        String targetId = taskId;
        SwarmTask existing;
        if (targetId.isEmpty()) {
            existing = tasks.values().stream()
                    .filter(task -> SwarmBoardService.STATUS_OPEN.equals(task.getStatus()))
                    .findFirst()
                    .orElse(null);
            if (existing == null) {
                return new ClaimOutcome(false, null, "当前任务板没有可认领的 open 子任务");
            }
            targetId = existing.getId();
        } else {
            existing = tasks.get(targetId);
            if (existing == null) {
                return new ClaimOutcome(false, null, "未找到子任务：" + targetId);
            }
        }

        // 2. 已完成或已被别人占用的任务拒绝认领；本人重复认领幂等放行
        if (SwarmBoardService.STATUS_DONE.equals(existing.getStatus())) {
            return new ClaimOutcome(false, existing, "子任务 " + targetId + " 已由 " + existing.getOwner() + " 完成");
        }
        if (SwarmBoardService.STATUS_CLAIMED.equals(existing.getStatus())
                && !worker.equalsIgnoreCase(existing.getOwner())) {
            return new ClaimOutcome(false, existing, "子任务 " + targetId + " 已被 " + existing.getOwner() + " 认领");
        }

        SwarmTask claimed = new SwarmTask(existing.getId(), existing.getTitle(), worker,
                SwarmBoardService.STATUS_CLAIMED, existing.getSummary(), existing.getOwnedPaths(), Instant.now());
        tasks.put(targetId, claimed);
        return new ClaimOutcome(true, claimed, "");
    }

    /**
     * 将指定子任务释放回 open 状态（仅当前认领者或 coordinator 允许操作）
     */
    synchronized SwarmTask releaseTask(String taskId, String actor, String reason) {
        SwarmTask existing = Checks.isNotNull(tasks.get(taskId), "未找到子任务：" + taskId);
        Checks.isTrue(!SwarmBoardService.STATUS_DONE.equals(existing.getStatus()),
                () -> new IllegalStateException("子任务 " + taskId + " 已完成，不能释放"));

        // 只允许原认领者本人、coordinator 或无人认领的任务执行释放，防并发互抢
        boolean allowed = "coordinator".equalsIgnoreCase(actor)
                || existing.getOwner().isEmpty()
                || existing.getOwner().equalsIgnoreCase(actor);
        Checks.isTrue(allowed, () -> new IllegalStateException(
                "子任务 " + taskId + " 当前由 " + existing.getOwner() + " 持有，仅当前认领者或 coordinator 可释放"));

        SwarmTask released = new SwarmTask(existing.getId(), existing.getTitle(), "",
                SwarmBoardService.STATUS_OPEN, reason, existing.getOwnedPaths(), Instant.now());
        tasks.put(taskId, released);
        return released;
    }

    /**
     * 将指定成员持有的所有 claimed 子任务批量释放回 open 状态
     */
    synchronized List<SwarmTask> releaseOwnedTasks(String worker, String reason) {
        List<SwarmTask> released = new ArrayList<>();

        // 扫一遍任务表，仅把该 worker 名下未完成的 claimed 任务退回 open 并清空 owner
        for (Map.Entry<String, SwarmTask> entry : tasks.entrySet()) {
            SwarmTask task = entry.getValue();
            if (!SwarmBoardService.STATUS_CLAIMED.equals(task.getStatus())
                    || !worker.equalsIgnoreCase(task.getOwner())) {
                continue;
            }
            SwarmTask reopened = new SwarmTask(task.getId(), task.getTitle(), "",
                    SwarmBoardService.STATUS_OPEN, reason, task.getOwnedPaths(), Instant.now());
            entry.setValue(reopened);
            released.add(reopened);
        }
        return List.copyOf(released);
    }

    /**
     * 更新子任务为 done 或 blocked 状态（校验持有权防止误覆盖他人进行中的任务）
     */
    synchronized SwarmTask completeTask(String taskId, String worker, String status, String summary) {
        SwarmTask existing = Checks.isNotNull(tasks.get(taskId), "未找到子任务：" + taskId);
        boolean ownedByOther = SwarmBoardService.STATUS_CLAIMED.equals(existing.getStatus())
                && !existing.getOwner().isEmpty()
                && !existing.getOwner().equalsIgnoreCase(worker)
                && !"coordinator".equalsIgnoreCase(worker);
        Checks.isTrue(!ownedByOther, () -> new IllegalStateException(
                "子任务 " + taskId + " 当前由 " + existing.getOwner() + " 认领，无法由 " + worker + " 标记为 " + status));

        SwarmTask updated = new SwarmTask(existing.getId(), existing.getTitle(), worker, status, summary,
                existing.getOwnedPaths(), Instant.now());
        tasks.put(taskId, updated);
        return updated;
    }

    /**
     * 生成单行子任务汇总文案，无子任务时返回空串
     */
    synchronized String summaryLine() {
        if (tasks.isEmpty()) {
            return "";
        }

        // 按四种状态分桶计数，拼成一行状态摘要供系统提示词注入
        int open = 0;
        int claimed = 0;
        int done = 0;
        int blocked = 0;
        for (SwarmTask task : tasks.values()) {
            switch (task.getStatus()) {
                case SwarmBoardService.STATUS_OPEN -> open++;
                case SwarmBoardService.STATUS_CLAIMED -> claimed++;
                case SwarmBoardService.STATUS_DONE -> done++;
                case SwarmBoardService.STATUS_BLOCKED -> blocked++;
                default -> {
                }
            }
        }
        return "蜂群任务板汇总：共 " + tasks.size() + " 项（open=" + open + ", claimed=" + claimed
                + ", done=" + done + ", blocked=" + blocked + "）";
    }

    synchronized boolean hasActivity() {
        return !tasks.isEmpty() || !messages.isEmpty();
    }

    synchronized BoardSnapshot snapshot(String sessionId) {
        return new BoardSnapshot(sessionId, List.copyOf(tasks.values()), List.copyOf(messages));
    }

    // 判断消息是否命中目标成员（@all 匹配所有成员）
    private static boolean matchesMention(SwarmMessage msg, String needle) {
        for (String mention : msg.getMentions()) {
            String lower = mention.toLowerCase(Locale.ROOT);
            if ("all".equals(lower) || lower.equals(needle)) {
                return true;
            }
        }
        return false;
    }
}
