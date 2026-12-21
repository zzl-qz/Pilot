package com.pilot.core.tool.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class EditOscillationTrackerTest {
    @TempDir
    Path workspace;

    @Test
    void normalProgressionAndSingleUndoDoNotWarn() throws Exception {
        Path file = Files.writeString(workspace.resolve("App.java"), "v1\n");
        EditOscillationTracker tracker = new EditOscillationTracker();

        // 正常前进 A -> B -> C -> D 不应告警
        assertFalse(tracker.recordEdit(file, "v1\n", "v2\n"));
        assertFalse(tracker.recordEdit(file, "v2\n", "v3\n"));
        assertFalse(tracker.recordEdit(file, "v3\n", "v4\n"));

        // 偶发单次回退后再继续前进（两次独立 undo）也不应误报
        Path other = Files.writeString(workspace.resolve("Other.java"), "A\n");
        assertFalse(tracker.recordEdit(other, "A\n", "B\n"));
        assertFalse(tracker.recordEdit(other, "B\n", "A\n"));
        assertFalse(tracker.recordEdit(other, "A\n", "C\n"));
        assertFalse(tracker.recordEdit(other, "C\n", "D\n"));
        assertFalse(tracker.recordEdit(other, "D\n", "C\n"));
    }

    @Test
    void detectsPingPongCycleAndRecoversWhenBreakingOut() throws Exception {
        Path file = Files.writeString(workspace.resolve("Toggle.java"), "A\n");
        EditOscillationTracker tracker = new EditOscillationTracker();

        assertFalse(tracker.recordEdit(file, "A\n", "B\n"));
        assertFalse(tracker.recordEdit(file, "B\n", "A\n"));
        assertTrue(tracker.recordEdit(file, "A\n", "B\n"), "A->B->A->B 第 2 次回退历史版本应触发振荡提醒");
        assertTrue(tracker.recordEdit(file, "B\n", "A\n"), "持续在 A/B 间来回切换应继续提醒");
        assertFalse(tracker.recordEdit(file, "A\n", "C\n"), "引入全新内容跳出循环后应解除提醒");
    }

    @Test
    void detectsThreeStateCycleExternalRevertAndClearReset() throws Exception {
        Path file = Files.writeString(workspace.resolve("Cycle.java"), "A\n");
        EditOscillationTracker tracker = new EditOscillationTracker();

        // 三态循环 A -> B -> C -> A -> B
        assertFalse(tracker.recordEdit(file, "A\n", "B\n"));
        assertFalse(tracker.recordEdit(file, "B\n", "C\n"));
        assertFalse(tracker.recordEdit(file, "C\n", "A\n"));
        assertTrue(tracker.recordEdit(file, "A\n", "B\n"));

        // clear 后重新计数
        tracker.clear(file);
        assertFalse(tracker.recordEdit(file, "A\n", "B\n"));
        assertFalse(tracker.recordEdit(file, "B\n", "A\n"));

        // 外部进程回滚后再提交相同改动也能识别
        Path ext = Files.writeString(workspace.resolve("External.java"), "A\n");
        assertFalse(tracker.recordEdit(ext, "A\n", "B\n"));
        assertTrue(tracker.recordEdit(ext, "A\n", "B\n"), "外部回退到 A 后再改回 B 构成 A->B->A->B");
    }

    @Test
    void ignoresNullAndNoOpAndFormatsExactWarning() throws Exception {
        Path file = Files.writeString(workspace.resolve("Same.java"), "same\n");
        EditOscillationTracker tracker = new EditOscillationTracker();

        assertFalse(tracker.recordEdit(null, "a", "b"));
        assertFalse(tracker.recordEdit(file, null, "b"));
        assertFalse(tracker.recordEdit(file, "a", null));
        assertFalse(tracker.recordEdit(file, "same\n", "same\n"));
        tracker.clear(null);

        assertEquals(
            "[编辑振荡提示] 文件 src/Foo.java 的内容在最近几次编辑中反复在相同版本间来回切换（A→B→A→B）。请先用 git_diff 或 read_file 查看完整上下文与报错根因，切勿继续来回改写同一片段。",
            EditOscillationTracker.formatWarning("src/Foo.java"));
    }

    @Test
    void tracksPerFileConsecutivePatchFailuresAndResetsOnEditOrClear() throws Exception {
        Path app = Files.writeString(workspace.resolve("app.js"), "v1\n");
        Path other = Files.writeString(workspace.resolve("other.js"), "v1\n");
        EditOscillationTracker tracker = new EditOscillationTracker();

        assertEquals(0, tracker.recordPatchFailure(null));
        assertEquals(1, tracker.recordPatchFailure(app));
        assertEquals(2, tracker.recordPatchFailure(app));
        assertEquals(1, tracker.recordPatchFailure(other));

        // 成功编辑后连续失败计数归零
        assertFalse(tracker.recordEdit(app, "v1\n", "v2\n"));
        assertEquals(1, tracker.recordPatchFailure(app));

        // clear 后计数同样归零
        tracker.clear(other);
        assertEquals(1, tracker.recordPatchFailure(other));

        String withLine = EditOscillationTracker.formatPatchFailureWarning("public/app.js", 2, 94);
        assertTrue(withLine.startsWith(EditOscillationTracker.PATCH_FAILURE_MARKER), withLine);
        assertTrue(withLine.contains("public/app.js") && withLine.contains("连续 2 次") && withLine.contains("@@ -94 @@")
            && withLine.contains("read_file"), withLine);

        String withoutLine = EditOscillationTracker.formatPatchFailureWarning("public/app.js", 3, null);
        assertTrue(withoutLine.contains("连续 3 次") && withoutLine.contains("@@ -<line> @@"), withoutLine);
    }

    @Test
    void forGuardSharesPerReadTrackerAndIsolatesAllowAll() {
        ReadTracker sessionOne = new ReadTracker();
        ReadTracker sessionTwo = new ReadTracker();

        EditOscillationTracker first = EditOscillationTracker.forGuard(sessionOne);
        EditOscillationTracker second = EditOscillationTracker.forGuard(sessionOne);
        EditOscillationTracker otherSession = EditOscillationTracker.forGuard(sessionTwo);

        assertSame(first, second);
        assertNotSame(first, otherSession);
        assertNotSame(EditOscillationTracker.forGuard(ReadGuard.allowAll()),
            EditOscillationTracker.forGuard(ReadGuard.allowAll()));
        assertNotSame(EditOscillationTracker.forGuard(null), EditOscillationTracker.forGuard(null));
    }

    @Test
    void remainsThreadSafeUnderConcurrentUpdates() throws Exception {
        EditOscillationTracker tracker = new EditOscillationTracker();
        List<Path> files = new ArrayList<>();
        for (int i = 0; i < 6; i++) {
            files.add(Files.writeString(workspace.resolve("Worker" + i + ".java"), "v0\n"));
        }
        try (ExecutorService pool = Executors.newFixedThreadPool(4)) {
            List<Callable<Boolean>> tasks = new ArrayList<>();
            for (int i = 0; i < 40; i++) {
                int idx = i;
                tasks.add(() -> tracker.recordEdit(files.get(idx % files.size()), "v" + idx, "v" + (idx + 1)));
            }
            List<Future<Boolean>> futures = pool.invokeAll(tasks);
            for (Future<Boolean> future : futures) {
                assertFalse(future.get());
            }
        }
    }
}
