package com.pilot.server.multi;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

import java.nio.file.Path;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.pilot.server.store.SqliteStore;

import tools.jackson.databind.json.JsonMapper;

/** 重启后把遗留 running 子代理收尾，已结束的不能被改写。 */
class SubagentRecoveryTest {
    @TempDir
    Path directory;

    @Test
    void restartStopsRunningSubagentsAndLeavesFinishedOnesAlone() {
        JsonMapper mapper = JsonMapper.builder().build();
        try (SqliteStore store = new SqliteStore(directory.resolve("pilot.db"))) {
            JdbcSubagentStore agents = new JdbcSubagentStore(store, mapper);
            JdbcSubagentStore.SubagentRecord running = record("ag_running", "running");
            JdbcSubagentStore.SubagentRecord completed = record("ag_completed", "completed");
            agents.save(running);
            agents.save(completed);

            agents.recoverInterrupted();

            JdbcSubagentStore.SubagentRecord stopped = agents.find("ag_running").orElseThrow();
            assertEquals("stopped", stopped.status());
            assertEquals("INTERRUPTED", stopped.stopReason());
            assertNotNull(stopped.finishedAt());

            JdbcSubagentStore.SubagentRecord untouched = agents.find("ag_completed").orElseThrow();
            assertEquals("completed", untouched.status());
            assertEquals("", untouched.stopReason());
            assertNull(untouched.finishedAt());
        }
    }

    private static JdbcSubagentStore.SubagentRecord record(String id, String status) {
        return new JdbcSubagentStore.SubagentRecord(id, "prj_1", "ses_child", "run_1", "子代理", "worker", "write",
            "worktree", "/tmp/ws", "/tmp/wt", "pilot/x", "任务", status, "", "", List.of(), List.of(), false,
            "2026-12-13T00:00:00Z", "2026-12-13T00:00:00Z", null);
    }
}
