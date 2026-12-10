package com.pilot.core.multi.swarm;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.IntStream;

import org.junit.jupiter.api.Test;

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
}
