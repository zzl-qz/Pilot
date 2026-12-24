package com.pilot.server.results;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.time.Instant;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;

import com.pilot.core.event.RunCompleted;
import com.pilot.core.session.SessionService;
import com.pilot.server.run.TaskControlService;
import com.pilot.server.schedule.ScheduleService;
import com.pilot.server.store.EventCodec;
import com.pilot.server.store.SqliteStore;

import tools.jackson.databind.json.JsonMapper;

/**
 * 结果收件箱控制器与内存回退仓储单元测试。
 */
class ResultInboxControllerTest {

    private final JsonMapper mapper = JsonMapper.builder().build();

    @Test
    void constructorsRejectNullRequiredDependencies() {
        SessionService sessions = new SessionService();
        EventCodec codec = new EventCodec(mapper);
        ResultInboxRepository repository = new ResultInboxRepository((SqliteStore)null, codec, sessions);
        ScheduleService schedules = mock(ScheduleService.class);
        TaskControlService tasks = mock(TaskControlService.class);

        assertThrows(IllegalArgumentException.class, () -> new ResultInboxController(null));
        assertThrows(IllegalArgumentException.class,
            () -> new ResultInboxRepository((ObjectProvider<SqliteStore>)null, codec, sessions));
        assertThrows(IllegalArgumentException.class,
            () -> new ResultInboxRepository((SqliteStore)null, null, sessions));
        assertThrows(IllegalArgumentException.class, () -> new ResultInboxRepository((SqliteStore)null, codec, null));
        assertThrows(IllegalArgumentException.class,
            () -> new ResultInboxService(null, sessions, schedules, tasks, mapper));
        assertThrows(IllegalArgumentException.class,
            () -> new ResultInboxService(repository, null, schedules, tasks, mapper));
        assertThrows(IllegalArgumentException.class,
            () -> new ResultInboxService(repository, sessions, null, tasks, mapper));
        assertThrows(IllegalArgumentException.class,
            () -> new ResultInboxService(repository, sessions, schedules, null, mapper));
        assertThrows(IllegalArgumentException.class,
            () -> new ResultInboxService(repository, sessions, schedules, tasks, null));
    }

    @Test
    void controllerDelegatesAllEndpointsAndValidatesMarkBody() {
        ResultInboxService service = mock(ResultInboxService.class);
        ResultInboxController controller = new ResultInboxController(service);
        ResultInboxService.Item item = new ResultInboxService.Item("run_1", "ses_1:1", "ses_1", "标题", "CHAT",
            "COMPLETED", "完成", Instant.EPOCH, "run_1", null, true, false, List.of(), List.of(), List.of(), null);
        ResultInboxService.Page page = new ResultInboxService.Page(List.of(item), false);
        ResultInboxService.Detail detail = new ResultInboxService.Detail(item, List.of(), "UNKNOWN", List.of(), "");
        ResultInboxService.Research research =
            new ResultInboxService.Research("e1", List.of("https://example.com"), "采用", "MIT", List.of(), 1L, true, "");

        when(service.list()).thenReturn(page);
        when(service.detail("run_1")).thenReturn(detail);
        when(service.mark("run_1", "ses_1:1", "read")).thenReturn(item);
        when(service.sessionResearch("ses_1")).thenReturn(List.of(research));

        assertEquals(page, controller.list());
        assertEquals(detail, controller.detail("run_1"));
        assertEquals(item, controller.mark("run_1", new ResultInboxController.Mark("ses_1:1", "read")));
        assertEquals(List.of(research), controller.research("ses_1"));

        assertThrows(IllegalArgumentException.class, () -> controller.mark("run_1", null));
        assertThrows(IllegalArgumentException.class,
            () -> controller.mark("run_1", new ResultInboxController.Mark(null, "read")));
        assertThrows(IllegalArgumentException.class,
            () -> controller.mark("run_1", new ResultInboxController.Mark("ses_1:1", null)));
    }

    @Test
    void memoryFallbackRepositoryTracksReceiptsAndEndings() {
        SessionService sessions = new SessionService();
        String sessionId = sessions.createSession("内存模式任务").id();
        sessions.publish(sessionId, "run_mem", new RunCompleted("内存完成", List.of(), List.of()));
        ResultInboxRepository repository = new ResultInboxRepository((SqliteStore)null, new EventCodec(mapper), sessions);

        assertEquals(1, repository.endings(10).size());
        assertEquals(1, repository.endingsForRuns(List.of("run_mem")).size());
        assertTrue(repository.receipts(List.of()).isEmpty());

        ResultInboxRepository.Receipt read = repository.mark("run_mem", "v1", "read");
        assertEquals("v1", read.getRevision());
        assertTrue(read.isSeen());
        assertFalse(read.isHandled());

        ResultInboxRepository.Receipt handled = repository.mark("run_mem", "v1", "handle");
        assertTrue(handled.isSeen());
        assertTrue(handled.isHandled());
        assertTrue(repository.receipts(List.of("run_mem")).get("run_mem").isHandled());
        assertThrows(IllegalArgumentException.class, () -> repository.mark("run_mem", "v1", "unknown"));
    }
}
