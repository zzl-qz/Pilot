package com.pilot.core.session.repository.memory;

import com.pilot.core.event.EventEnvelope;
import com.pilot.core.event.RunCancelled;
import com.pilot.core.event.RunCompleted;
import com.pilot.core.event.RunStarted;
import com.pilot.core.message.Message;
import com.pilot.core.plan.PlanItem;
import com.pilot.core.session.model.NoSuchSessionException;
import com.pilot.core.session.model.RunCheckpoint;
import com.pilot.core.session.model.Session;
import com.pilot.core.session.model.SessionStatus;
import com.pilot.core.session.repository.ConversationRepository;
import com.pilot.core.session.repository.PlanRepository;
import com.pilot.core.session.repository.RunRepository;
import com.pilot.core.session.repository.SessionRepository;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class InMemoryRepositoriesTest {

    private static final Instant T0 = Instant.parse("2026-10-31T08:00:00Z");

    @Test
    void sessionRepositoryHandlesCrudEventsReplayRollbackAndNullSafety() {
        InMemorySessionRepository repo = new InMemorySessionRepository();

        // 非法创建不得污染内存表
        assertThrows(IllegalArgumentException.class, () -> repo.create(" ", "标题", "/ws", T0));
        assertThrows(IllegalArgumentException.class, () -> repo.create("ses_bad", " ", "/ws", T0));
        assertTrue(repo.list().isEmpty());

        Session s1 = repo.create("ses_1", "会话一", "/ws", T0, "prj_1", true);
        assertTrue(s1.isBlank());
        assertTrue(repo.findBlank("prj_1").isPresent());
        assertTrue(repo.markNotBlank("ses_1"));
        assertFalse(repo.markNotBlank("ses_1"));
        assertTrue(repo.findBlank("prj_1").isEmpty());

        assertTrue(repo.setArchived("ses_1", true));
        assertTrue(repo.updateWorkspace("ses_1", "/ws2"));
        assertTrue(repo.updateForkOrigin("ses_1", "ses_0", 3L, "源标题"));
        assertTrue(repo.updateScratch("ses_1", true));
        assertTrue(repo.updateStatus("ses_1", SessionStatus.RUNNING));
        assertTrue(repo.autoRename("ses_1", "自动标题"));
        assertTrue(repo.rename("ses_1", "手动标题"));
        assertFalse(repo.autoRename("ses_1", "不应覆盖"));

        Session updated = repo.find("ses_1").orElseThrow();
        assertTrue(updated.archived());
        assertEquals("/ws2", updated.workspace());
        assertEquals("ses_0", updated.forkedFromSessionId());
        assertEquals(3L, updated.forkedAtSequence());
        assertEquals("源标题", updated.forkedFromTitle());
        assertTrue(updated.scratch());
        assertEquals(SessionStatus.RUNNING, updated.status());
        assertEquals("手动标题", updated.title());

        // 追加事件、二分筛选与分页回放
        EventEnvelope e1 = repo.append("ses_1", "run_1", T0.plusSeconds(1), new RunStarted("hi"), SessionStatus.RUNNING);
        EventEnvelope e2 = repo.append("ses_1", "run_1", T0.plusSeconds(2), new RunCompleted("ok", List.of(), List.of()),
                SessionStatus.COMPLETED);
        EventEnvelope e3 = repo.append("ses_1", "run_2", T0.plusSeconds(3), new RunCancelled("stop"),
                SessionStatus.CANCELLED);
        assertEquals(List.of(1L, 2L, 3L), List.of(e1.sequence(), e2.sequence(), e3.sequence()));
        assertEquals(List.of(2L, 3L), repo.eventsAfter("ses_1", 1).stream().map(EventEnvelope::sequence).toList());
        assertTrue(repo.eventsAfter("ses_1", 3).isEmpty());
        assertEquals(List.of(2L), repo.replayPage("ses_1", 1, 2, 10).stream().map(EventEnvelope::sequence).toList());
        assertEquals(new SessionRepository.EventPosition(3L, "run_2"), repo.latestEvent("ses_1").orElseThrow());

        // 非法追加不推进序号
        assertThrows(IllegalArgumentException.class, () -> repo.append("ses_1", "run_2", T0, null, SessionStatus.RUNNING));
        assertEquals(3L, repo.latestSequence("ses_1"));

        // 事务回滚恢复事件、状态与修订号
        assertThrows(IllegalStateException.class, () -> repo.transaction("ses_1", () -> {
            repo.dropEventsFrom("ses_1", 2);
            repo.updateStatus("ses_1", SessionStatus.CREATED);
            repo.advanceHistoryRevision("ses_1");
            throw new IllegalStateException("回滚");
        }));
        assertEquals(3, repo.events("ses_1").size());
        assertEquals(SessionStatus.CANCELLED, repo.find("ses_1").orElseThrow().status());
        assertEquals(0L, repo.historyRevision("ses_1"));

        // 删除尾部事件后序号仍单调递增
        assertEquals(2, repo.dropEventsFrom("ses_1", 2));
        EventEnvelope e4 = repo.append("ses_1", "run_3", T0.plusSeconds(4), new RunStarted("next"),
                SessionStatus.RUNNING);
        assertEquals(4L, e4.sequence());

        // 空值与不存在会话的防御行为
        assertFalse(repo.markNotBlank(null));
        assertFalse(repo.setArchived(null, true));
        assertFalse(repo.updateWorkspace(null, "/x"));
        assertFalse(repo.updateStatus(null, SessionStatus.CREATED));
        assertFalse(repo.rename(null, "t"));
        assertFalse(repo.delete(null));
        assertTrue(repo.find(null).isEmpty());
        assertTrue(repo.latestEvent(null).isEmpty());
        assertThrows(NoSuchSessionException.class, () -> repo.events("ses_missing"));
        assertThrows(IllegalArgumentException.class, () -> repo.touch("ses_1", null));
        assertThrows(IllegalArgumentException.class, () -> repo.transaction("ses_1", null));
    }

    @Test
    void checkpointRepositoryHandlesLeaseClaimRenewReleaseRetireAndDelete() {
        InMemoryRunCheckpointRepository repo = new InMemoryRunCheckpointRepository();
        RunCheckpoint cpA = RunCheckpoint.start("run_1", "ses_1", "/ws", "inst-a", T0, Duration.ofSeconds(30));
        RunCheckpoint cpB = RunCheckpoint.start("run_1", "ses_1", "/ws", "inst-b", T0.plusSeconds(1),
                Duration.ofSeconds(30));

        assertTrue(repo.claimStart(cpA, T0, Duration.ofSeconds(30)));
        assertFalse(repo.claimStart(cpB, T0.plusSeconds(5), Duration.ofSeconds(30)));
        assertEquals("inst-a", repo.find("run_1").orElseThrow().owner());

        assertFalse(repo.renewLease("run_1", "inst-b", T0.plusSeconds(10), Duration.ofSeconds(30)));
        assertTrue(repo.renewLease("run_1", "inst-a", T0.plusSeconds(10), Duration.ofSeconds(30)));

        // 非持有者与 null owner 释放无效，持有者释放后保留记录并清 owner
        repo.releaseLease("run_1", null, RunCheckpoint.STATUS_INTERRUPTED, T0.plusSeconds(15));
        repo.releaseLease("run_1", "inst-b", RunCheckpoint.STATUS_INTERRUPTED, T0.plusSeconds(15));
        assertEquals("inst-a", repo.find("run_1").orElseThrow().owner());

        repo.releaseLease("run_1", "inst-a", RunCheckpoint.STATUS_INTERRUPTED, T0.plusSeconds(15));
        assertEquals(RunCheckpoint.STATUS_INTERRUPTED, repo.find("run_1").orElseThrow().status());
        assertTrue(repo.activeForSession("ses_1").isPresent());
        assertEquals(1, repo.resumable().size());

        // 启动新 run 时收敛同会话旧中断检查点
        RunCheckpoint cp2 = RunCheckpoint.start("run_2", "ses_1", "/ws", "inst-a", T0.plusSeconds(20),
                Duration.ofSeconds(30));
        assertTrue(repo.claimStart(cp2, T0.plusSeconds(20), Duration.ofSeconds(30)));
        assertEquals(1, repo.retirePriorForSession("ses_1", "run_2"));
        assertEquals(RunCheckpoint.STATUS_SUPERSEDED, repo.find("run_1").orElseThrow().status());
        assertEquals("run_2", repo.latestForSession("ses_1").orElseThrow().runId());

        assertEquals(0, repo.deleteBySession(null));
        assertEquals(2, repo.deleteBySession("ses_1"));
        assertTrue(repo.resumable().isEmpty());
        assertThrows(IllegalArgumentException.class, () -> repo.save(null));
        assertThrows(IllegalArgumentException.class, () -> repo.claimStart(null, T0, Duration.ofSeconds(10)));
    }

    @Test
    void conversationPlanAndNoopRepositoriesHandleNormalAndBoundaryInputs() {
        InMemoryConversationRepository conversations = new InMemoryConversationRepository();
        assertTrue(conversations.load(null).isEmpty());
        assertTrue(conversations.load("ses_1").isEmpty());
        conversations.save("ses_1", List.of(Message.user("hello")));
        assertEquals(1, conversations.load("ses_1").size());
        assertEquals(1, conversations.snapshot().size());
        conversations.save("ses_1", null);
        assertTrue(conversations.load("ses_1").isEmpty());
        conversations.delete(null);
        conversations.delete("ses_1");
        assertThrows(IllegalArgumentException.class, () -> conversations.save(null, List.of()));

        InMemoryPlanRepository plans = new InMemoryPlanRepository();
        assertTrue(plans.load(null).isEmpty());
        plans.save("ses_1", List.of(new PlanItem("步骤一", "pending")));
        assertEquals(1, plans.load("ses_1").size());
        plans.save("ses_1", null);
        assertTrue(plans.load("ses_1").isEmpty());
        plans.delete(null);
        plans.delete("ses_1");
        assertThrows(IllegalArgumentException.class, () -> plans.save(null, List.of()));

        ConversationRepository noopConv = ConversationRepository.noop();
        noopConv.save("ses_1", List.of(Message.user("x")));
        assertTrue(noopConv.load("ses_1").isEmpty());
        noopConv.delete("ses_1");

        PlanRepository noopPlan = PlanRepository.noop();
        noopPlan.save("ses_1", List.of(new PlanItem("x", "pending")));
        assertTrue(noopPlan.load("ses_1").isEmpty());
        noopPlan.delete("ses_1");

        RunRepository noopRun = RunRepository.noop();
        noopRun.started("r1", "s1", T0);
        noopRun.finished("r1", "COMPLETED", T0);
        assertTrue(noopRun.markInterrupted(T0).isEmpty());
        assertTrue(noopRun.runIdsBySession("s1").isEmpty());
        assertEquals(0, noopRun.deleteBySession("s1"));
    }
}
