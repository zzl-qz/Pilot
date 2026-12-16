package com.pilot.server.agent;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;

class GreenCheckpointManagerTest {

    @Test
    void recordsDeduplicatesAndExpandsGreenCheckpointsSafely() {
        AtomicInteger captures = new AtomicInteger();
        Clock clock = Clock.fixed(Instant.parse("2026-12-16T01:00:00Z"), ZoneOffset.UTC);
        GreenCheckpointManager manager = new GreenCheckpointManager((version, checks) -> {
            int n = captures.incrementAndGet();
            return Optional.of("tree-" + n);
        }, cp -> true, GreenCheckpointManager.MAX_ROLLBACKS_PER_GOAL, clock);

        assertTrue(manager.recordGreen("", List.of("mvn test → exit 0")).isEmpty());
        assertTrue(manager.recordGreen("v1", List.of()).isEmpty());

        var first = manager.recordGreen("v1", List.of("mvn test → exit 0")).orElseThrow();
        assertEquals("gcp_1", first.id());
        assertEquals("v1", first.sourceVersion());
        assertEquals("tree-1", first.snapshotHandle());
        assertEquals(List.of("mvn test → exit 0"), first.passedChecks());
        assertEquals(1, captures.get());

        // 同版本且相同通过清单不重复快照
        var duplicate = manager.recordGreen("v1", List.of("mvn test → exit 0")).orElseThrow();
        assertEquals(first.id(), duplicate.id());
        assertEquals(1, captures.get());

        // 同版本新增检查项就地合并，保留原 ID 与快照句柄
        var expanded = manager.recordGreen("v1", List.of("npm run build → exit 0")).orElseThrow();
        assertEquals(first.id(), expanded.id());
        assertEquals("tree-1", expanded.snapshotHandle());
        assertEquals(List.of("mvn test → exit 0", "npm run build → exit 0"), expanded.passedChecks());
        assertEquals(1, captures.get());
    }

    @Test
    void enforcesSingleCheckpointAndGlobalRollbackHardBounds() {
        List<String> rolledBackIds = new ArrayList<>();
        GreenCheckpointManager manager = new GreenCheckpointManager((v, checks) -> Optional.of("snap-" + v), cp -> {
            rolledBackIds.add(cp.id());
            return true;
        });

        manager.recordGreen("v1", List.of("mvn test → exit 0"));
        // 禁止原地自回滚到当前版本
        assertTrue(manager.findEligibleTarget("v1").isEmpty());
        var selfOutcome = manager.tryRollback("v1", "same-ver", "不应回滚到同版本");
        assertFalse(selfOutcome.rolledBack());
        assertEquals(0, manager.totalRollbacks());

        // 第一次回滚：v2 -> v1（消耗 gcp_1 的唯一配额 + 全局第 1/2 次）
        var first = manager.tryRollback("v2", "OrderTest failed", "方案一导致 NPE");
        assertTrue(first.rolledBack());
        assertEquals("v1", first.target().sourceVersion());
        assertEquals(1, manager.totalRollbacks());
        assertEquals(List.of("gcp_1"), rolledBackIds);

        // 同一绿点绝不允许第二次回滚（即使换了一个失败版本 v3，甚至重新记录 v1）
        manager.recordGreen("v1", List.of("mvn test → exit 0", "mvn checkstyle:check → exit 0"));
        var secondSameCp = manager.tryRollback("v3", "OrderTest failed again", "方案二仍失败");
        assertFalse(secondSameCp.rolledBack(), "同一个绿点最多只能回滚一次");
        assertEquals(1, manager.totalRollbacks());

        // 产生新的绿点 v4 后，允许第 2/2 次全局回滚：v5 -> v4
        manager.recordGreen("v4", List.of("mvn test → exit 0"));
        var secondGlobal = manager.tryRollback("v5", "PaymentTest failed", "方案三破坏支付断言");
        assertTrue(secondGlobal.rolledBack());
        assertEquals("v4", secondGlobal.target().sourceVersion());
        assertEquals(2, manager.totalRollbacks());
        assertFalse(manager.hasRollbacksRemaining());

        // 即使再出现新绿点 v6，达到单 Goal 全局硬上限 2 次后也绝不再回滚
        manager.recordGreen("v6", List.of("mvn test → exit 0"));
        var thirdGlobal = manager.tryRollback("v7", "AnyError", "超过全局上限");
        assertFalse(thirdGlobal.rolledBack(), "全局最多回滚 2 次，第 3 次必须拒绝以防回滚环");
        assertTrue(thirdGlobal.reason().contains("2/2"));
        assertEquals(2, manager.totalRollbacks());
        assertEquals(List.of("gcp_1", "gcp_2"), rolledBackIds);
        assertTrue(manager.failedApproaches().size() >= 4, "失败路径应完整保留供换路与停机诊断");
    }

    @Test
    void handlesCallbackFailureGracefullyWithoutConsumingRollbackQuotaOrThrowing() {
        GreenCheckpointManager manager = new GreenCheckpointManager((v, c) -> {
            throw new IllegalStateException("snapshot boom");
        }, cp -> {
            throw new IllegalStateException("rollback boom");
        });

        var cp = manager.recordGreen("v1", List.of("mvn test → exit 0")).orElseThrow();
        assertEquals("", cp.snapshotHandle(), "快照回调异常应优雅降级为空句柄");

        var failedRollback = manager.tryRollback("v2", "compile error", "补丁编译失败");
        assertFalse(failedRollback.rolledBack());
        assertEquals(0, manager.totalRollbacks(), "回滚未实际生效时不应谎报回滚成功");
        assertEquals(1, manager.failedApproaches().size(), "即使回滚失败也要记录已失败路径");

        GreenCheckpointManager noop = new GreenCheckpointManager();
        noop.recordGreen("v1", List.of("mvn test → exit 0"));
        assertFalse(noop.tryRollback("v2", "err", "desc").rolledBack(), "默认空实现不执行虚假回滚");
    }

    @Test
    void buildsPromptNoticeMetadataAndDiagnostics() {
        GreenCheckpointManager manager = new GreenCheckpointManager((v, c) -> Optional.of("tree-abc123"), cp -> true);
        manager.recordGreen("version_green_0001", List.of("mvn test → exit 0"));
        var outcome = manager.tryRollback("version_broken_0002", "NullPointerException@OrderService", "直接改缓存键导致空指针");

        assertTrue(outcome.rolledBack());
        String notice = manager.rollbackPromptNotice(outcome);
        assertTrue(notice.contains("已自动回退到上次全绿检查点"), notice);
        assertTrue(notice.contains("必须换用不同方案，禁止重复旧补丁"), notice);
        assertTrue(notice.contains("NullPointerException@OrderService"), notice);
        assertTrue(notice.contains("tree-abc123"), notice);

        var metadata = manager.continuationMetadata(outcome);
        assertTrue(metadata.containsKey("green_checkpoint_rollback"));
        assertTrue(metadata.containsKey("failed_approaches"));

        String diagnostic = manager.diagnosticSummary();
        assertTrue(diagnostic.contains("已执行回滚 1/2"), diagnostic);
        assertTrue(diagnostic.contains("NullPointerException@OrderService"), diagnostic);
    }
}
