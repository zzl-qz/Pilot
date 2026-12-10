package com.pilot.server.workspace;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import tools.jackson.databind.json.JsonMapper;

/** 运行前基线改为后台捕获：bind 不再同步等待，但任何改动工作区的入口之前必须已经落盘。 */
class RunSnapshotBaselineTest {
    private static final String TREE = "0123456789abcdef0123456789abcdef01234567";

    @TempDir
    Path workspace;

    @TempDir
    Path storage;

    private final CountDownLatch capture = new CountDownLatch(1);
    private RunSnapshotService snapshots;

    @BeforeEach
    void setUp() {
        ShadowGitSnapshotStore shadow = mock(ShadowGitSnapshotStore.class);
        when(shadow.isAvailable()).thenReturn(true);
        when(shadow.captureTree(any())).thenAnswer(invocation -> {
            capture.await(10, TimeUnit.SECONDS);
            return Optional.of(TREE);
        });
        snapshots = new RunSnapshotService(JsonMapper.builder().build(), storage, shadow);
    }

    @Test
    void bindDoesNotWaitForBaselineCapture() {
        assertTimeoutPreemptively(Duration.ofSeconds(2), () -> snapshots.bind("run_async", workspace));
        capture.countDown();
        snapshots.finish();
        snapshots.clear();
    }

    @Test
    void firstWriteWaitsForBaselineAndPersistsItBeforeTheFileChanges() throws Exception {
        Path file = workspace.resolve("a.txt");
        Files.writeString(file, "old");
        snapshots.bind("run_write", workspace);

        CompletableFuture<Void> write = CompletableFuture.runAsync(() -> {
            snapshots.bind("run_write", workspace);
            snapshots.beforeWrite(file);
        });
        Thread.sleep(300);
        assertFalse(write.isDone(), "基线还没捕获完，beforeWrite 不能放行改动");
        assertEquals("old", Files.readString(file));

        capture.countDown();
        write.get(5, TimeUnit.SECONDS);

        RunSnapshotService.SnapshotMeta meta = snapshots.meta("run_write");
        assertNotNull(meta);
        assertEquals(TREE, meta.beforeTree(), "第一次写入之前基线必须已经落盘，崩溃恢复才有依据");
        assertTrue(meta.files().stream().anyMatch(entry -> entry.path().equals("a.txt")));
        snapshots.finish();
        snapshots.clear();
    }

    @Test
    void finishSettlesBaselineEvenWhenNothingWasWritten() throws IOException {
        snapshots.bind("run_readonly", workspace);
        capture.countDown();
        snapshots.finish();
        snapshots.clear();

        assertEquals(TREE, snapshots.meta("run_readonly").beforeTree());
    }
}
