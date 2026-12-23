package com.pilot.server.run;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.context.support.GenericApplicationContext;

import com.pilot.core.session.SessionService;
import com.pilot.server.store.PilotDataDir;

import tools.jackson.databind.json.JsonMapper;

class TaskControlRecoveryTest {
    @TempDir
    Path directory;

    @Test
    void restartOnlyInterruptsActiveTasksAndPreservesPausedRequirements() {
        SessionService sessions = new SessionService();
        JsonMapper mapper = JsonMapper.builder().build();
        PilotDataDir data = new PilotDataDir(directory.toString());
        TaskControlService original = new TaskControlService(mapper, data);
        Map<String, String> ids = new LinkedHashMap<>();
        for (String status : List.of("ACTIVE", "PAUSED", "AWAITING_REVIEW", "COMPLETED", "FAILED")) {
            String id = sessions.createSession(status).id();
            ids.put(status, id);
            original.start(id, "恢复后仍需满足的原目标", List.of("不能改数据库"),
                List.of(new TaskControlService.Acceptance("重连测试通过", false, "已有观察记录")));
            original.correct(id, "优先覆盖断线再连接");
            original.status(id, status);
        }
        String blank = sessions.createSession("没有任务记录").id();
        TaskControlService restarted = new TaskControlService(mapper, data);
        TaskControlRecovery recovery = new TaskControlRecovery(sessions, restarted);
        try (var context = new GenericApplicationContext()) {
            context.registerBean(TaskControlRecovery.class, () -> recovery);
            context.refresh();
        }
        for (Map.Entry<String, String> entry : ids.entrySet()) {
            TaskControlService.TaskContract task = restarted.load(entry.getValue());
            assertEquals(entry.getKey().equals("ACTIVE") ? "INTERRUPTED" : entry.getKey(), task.status());
            assertEquals("恢复后仍需满足的原目标", task.originalGoal());
            assertEquals(List.of("不能改数据库"), task.constraints());
            assertEquals(List.of("优先覆盖断线再连接"), task.corrections());
            assertEquals("重连测试通过", task.acceptance().getFirst().text());
            assertEquals("已有观察记录", task.acceptance().getFirst().evidence());
        }
        assertNull(restarted.load(blank));
        recovery.afterSingletonsInstantiated();
        assertEquals("PAUSED", restarted.load(ids.get("PAUSED")).status());
        assertEquals("INTERRUPTED", restarted.load(ids.get("ACTIVE")).status());
        assertThrows(IllegalArgumentException.class, () -> new TaskControlRecovery(null, restarted));
        assertThrows(IllegalArgumentException.class, () -> new TaskControlRecovery(sessions, null));
    }
}
