package com.pilot.core.multi.swarm;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.IntStream;

import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

class SwarmBoardServiceTest {

    @Test
    void concurrentClaimsAllowOnlyOneWinner() throws Exception {
        SwarmBoardService board = new SwarmBoardService();
        SwarmBoardService.SwarmTask task = board.createTask("ses_1", "重构权限模块", List.of("pilot-core/permission"));
        assertEquals("task_1", task.id());
        assertEquals(SwarmBoardService.STATUS_OPEN, task.status());

        int workers = 16;
        CountDownLatch ready = new CountDownLatch(workers);
        CountDownLatch start = new CountDownLatch(1);
        CountDownLatch done = new CountDownLatch(workers);
        AtomicInteger wins = new AtomicInteger();

        IntStream.range(0, workers).forEach(i -> Thread.ofVirtual().start(() -> {
            ready.countDown();
            try {
                start.await();
                SwarmBoardService.ClaimOutcome outcome = board.claimTask("ses_1", task.id(), "worker_" + i);
                if (outcome.claimed()) {
                    wins.incrementAndGet();
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } finally {
                done.countDown();
            }
        }));

        ready.await();
        start.countDown();
        done.await();

        assertEquals(1, wins.get(), "同一子任务并发认领只能成功一次");
        SwarmBoardService.SwarmTask claimed = board.snapshot("ses_1").tasks().getFirst();
        assertEquals(SwarmBoardService.STATUS_CLAIMED, claimed.status());
        assertFalse(claimed.owner().isEmpty());
        // 同一认领者重入幂等成功
        assertTrue(board.claimTask("ses_1", task.id(), claimed.owner()).claimed());
    }

    @Test
    void supportsMentionsFilteringCompleteBroadcastAndSessionIsolation() {
        SwarmBoardService board = new SwarmBoardService();
        SwarmBoardService.SwarmTask task = board.createTask("ses_a", "实现后端接口", List.of("pilot-server"));
        board.post("ses_a", "worker_api", "decision", "@worker_ui 接口字段统一使用 camelCase");
        board.post("ses_a", "coordinator", "update", "@all 请先保证单测全绿");
        board.post("ses_b", "other", "update", "@worker_ui 另一个会话的消息不应泄露");

        List<SwarmBoardService.SwarmMessage> forUi = board.read("ses_a", 0L, "@worker_ui", 20);
        assertEquals(2, forUi.size(), "应收到直接 @worker_ui 和 @all 消息");
        assertTrue(forUi.stream().allMatch(msg -> !msg.content().contains("另一个会话")));

        SwarmBoardService.SwarmTask done =
            board.completeTask("ses_a", task.id(), "worker_api", "done", "已完成并跑通 12 项单测");
        assertEquals(SwarmBoardService.STATUS_DONE, done.status());

        List<SwarmBoardService.SwarmMessage> forCoordinator = board.read("ses_a", 0L, "coordinator", 20);
        assertTrue(forCoordinator.stream().anyMatch(msg -> msg.content().contains("已完成并跑通 12 项单测")),
            "completeTask 应自动广播给 @coordinator");

        assertTrue(board.hasActivity("ses_a"));
        board.clearSession("ses_a");
        assertFalse(board.hasActivity("ses_a"));
        assertTrue(board.hasActivity("ses_b"), "清理单个会话不应影响其他会话");
    }

    @Test
    void supportsAutoClaimReleaseOwnerGuardAndFailureAutoReopen() {
        SwarmBoardService board = new SwarmBoardService();
        board.createTask("ses_r", "模块 A 改造", List.of("mod-a"));
        board.createTask("ses_r", "模块 B 改造", List.of("mod-b"));

        // 省略 task_id 时原子认领首个 open 子任务
        SwarmBoardService.ClaimOutcome first = board.claimTask("ses_r", "", "worker_1");
        assertTrue(first.claimed());
        assertEquals("task_1", first.task().id());
        SwarmBoardService.ClaimOutcome second = board.claimTask("ses_r", null, "worker_2");
        assertTrue(second.claimed());
        assertEquals("task_2", second.task().id());
        assertFalse(board.claimTask("ses_r", "", "worker_3").claimed());

        // 非认领者且非 coordinator 不能强行释放或覆盖完成他人认领中的任务
        Assertions.assertThrows(IllegalStateException.class,
            () -> board.releaseTask("ses_r", "task_1", "worker_2", "越权释放"));
        Assertions.assertThrows(IllegalStateException.class,
            () -> board.completeTask("ses_r", "task_1", "worker_2", "done", "越权完成"));

        // 认领者主动释放回 open 后可被他人认领
        SwarmBoardService.SwarmTask released = board.releaseTask("ses_r", "task_1", "worker_1", "需切换依赖");
        assertEquals(SwarmBoardService.STATUS_OPEN, released.status());
        assertEquals("", released.owner());
        assertTrue(board.claimTask("ses_r", "task_1", "worker_3").claimed());

        // 成员异常退出自动释放其名下所有 claimed 任务回 open
        List<SwarmBoardService.SwarmTask> autoReleased = board.releaseOwnedTasks("ses_r", "worker_3", "子代理异常退出");
        assertEquals(1, autoReleased.size());
        assertEquals("task_1", autoReleased.getFirst().id());
        assertEquals(SwarmBoardService.STATUS_OPEN, autoReleased.getFirst().status());
        assertTrue(board.summaryLine("ses_r").contains("open=1, claimed=1, done=0, blocked=0"),
            board.summaryLine("ses_r"));
    }

    @Test
    void snapshotAndEntriesSerializeExactWireJsonFields() {
        SwarmBoardService board = new SwarmBoardService();
        board.createTask("ses_json", "校验接口字段", List.of("pilot-core"));
        board.post("ses_json", "coordinator", "update", "@all 检查 JSON 字段");

        ObjectMapper mapper = new ObjectMapper();
        JsonNode root = mapper.valueToTree(board.snapshot("ses_json"));
        assertEquals(Set.of("sessionId", "tasks", "messages"), root.propertyNames());
        assertEquals(Set.of("id", "title", "owner", "status", "summary", "ownedPaths", "updatedAt"),
            root.get("tasks").get(0).propertyNames());
        assertEquals(Set.of("seq", "sender", "topic", "content", "mentions", "createdAt"),
            root.get("messages").get(0).propertyNames());
    }
}
