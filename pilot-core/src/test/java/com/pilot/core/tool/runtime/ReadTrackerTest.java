package com.pilot.core.tool.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ReadTrackerTest {
    @TempDir
    Path directory;

    @Test
    void sameSizeReplacementIsStale() throws Exception {
        Path file = directory.resolve("note.txt");
        Files.writeString(file, "aaaa");
        ReadTracker tracker = new ReadTracker();
        tracker.observed(file);
        FileTime modified = Files.getLastModifiedTime(file);

        Files.writeString(file, "bbbb");
        Files.setLastModifiedTime(file, modified);

        assertFalse(tracker.isFresh(file));
        tracker.observed(file);
        assertTrue(tracker.isFresh(file));
    }

    @Test
    void mergesAdjacentRangesAndComputesOverlapAccurately() throws Exception {
        Path file = directory.resolve("Large.java");
        Files.writeString(file, "line\n".repeat(1000));
        ReadTracker tracker = new ReadTracker();
        String stamp = tracker.observationStamp(file);

        tracker.recordDelivered(file, stamp, 1, 200, 1000);
        tracker.recordDelivered(file, stamp, 201, 400, 1000);
        tracker.recordDelivered(file, stamp, 601, 800, 1000);

        List<ReadGuard.LineRange> ranges = tracker.deliveredRanges(file, stamp);
        assertEquals(List.of(new ReadGuard.LineRange(1, 400), new ReadGuard.LineRange(601, 800)), ranges);
        assertFalse(tracker.isFullyDelivered(file, stamp));

        ReadGuard.ReadCoverage fullOverlap = tracker.checkDelivered(file, stamp, 10, 350);
        assertEquals(1.0, fullOverlap.overlapRatio(), 0.001);

        ReadGuard.ReadCoverage slightOverlap = tracker.checkDelivered(file, stamp, 381, 200);
        assertEquals(0.10, slightOverlap.overlapRatio(), 0.001);

        ReadGuard.ReadCoverage uncovered = tracker.checkDelivered(file, stamp, 801, 200);
        assertEquals(0.0, uncovered.overlapRatio(), 0.001);

        tracker.recordDelivered(file, stamp, 401, 600, 1000);
        tracker.recordDelivered(file, stamp, 801, 1000, 1000);
        assertTrue(tracker.isFullyDelivered(file, stamp));
        assertEquals(1.0, tracker.checkDelivered(file, stamp, -100, 100).overlapRatio(), 0.001);
    }

    @Test
    void invalidateDeliveredViewsClearsSlicesWhilePreservingEditSafety() throws Exception {
        Path file = directory.resolve("App.java");
        Files.writeString(file, "class App {}\n");
        ReadTracker tracker = new ReadTracker();
        tracker.observed(file);
        String stamp = tracker.observationStamp(file);
        tracker.recordDelivered(file, stamp, 1, 1, 1);

        assertEquals(1.0, tracker.checkDelivered(file, stamp, 1, 400).overlapRatio(), 0.001);
        assertTrue(tracker.isFullyDelivered(file, stamp));

        int beforeEpoch = tracker.viewEpoch();
        tracker.invalidateDeliveredViews();

        assertEquals(beforeEpoch + 1, tracker.viewEpoch());
        assertEquals(0.0, tracker.checkDelivered(file, stamp, 1, 400).overlapRatio(), 0.001);
        assertFalse(tracker.isFullyDelivered(file, stamp));
        assertTrue(tracker.isObserved(file), "压缩清视图后必须保留已读登记，不破坏先读后改");
        assertTrue(tracker.isFresh(file), "文件本身未变时 isFresh 仍应为 true");
    }

    @Test
    void invalidateDeliveredViewClearsSingleFileWithoutAffectingOthers() throws Exception {
        Path a = directory.resolve("A.java");
        Path b = directory.resolve("B.java");
        Files.writeString(a, "class A {}\n");
        Files.writeString(b, "class B {}\n");
        ReadTracker tracker = new ReadTracker();
        tracker.observed(a);
        tracker.observed(b);
        String stampA = tracker.observationStamp(a);
        String stampB = tracker.observationStamp(b);
        tracker.recordDelivered(a, stampA, 1, 1, 1);
        tracker.recordDelivered(b, stampB, 1, 1, 1);

        tracker.invalidateDeliveredView(a);

        assertEquals(0.0, tracker.checkDelivered(a, stampA, 1, 10).overlapRatio(), 0.001);
        assertEquals(1.0, tracker.checkDelivered(b, stampB, 1, 10).overlapRatio(), 0.001);
        assertTrue(tracker.isObserved(a), "单文件清视图后仍应保留已读安全记录");
    }

    @Test
    void lineRangeHelpersMergeCoverAndComputeOverlapRatio() {
        List<ReadGuard.LineRange> ranges = ReadGuard.LineRange.merge(List.of(), new ReadGuard.LineRange(10, 20));
        ranges = ReadGuard.LineRange.merge(ranges, new ReadGuard.LineRange(21, 30));
        ranges = ReadGuard.LineRange.merge(ranges, new ReadGuard.LineRange(50, 60));
        ranges = ReadGuard.LineRange.merge(ranges, new ReadGuard.LineRange(25, 55));
        assertEquals(List.of(new ReadGuard.LineRange(10, 60)), ranges);
        assertEquals(11, ReadGuard.LineRange.coveredLines(ranges, 5, 20));
        assertEquals(0.5, ReadGuard.LineRange.overlapRatio(ranges, 51, 70), 0.001);
        assertEquals(0.0, ReadGuard.LineRange.overlapRatio(ranges, 10, 5), 0.001);
    }

    @Test
    void tracksTinyReadCountOnlyForSubThresholdNonEofSlices() throws Exception {
        Path file = directory.resolve("Chunked.java");
        Files.writeString(file, "line\n".repeat(400));
        ReadTracker tracker = new ReadTracker();
        String stamp = tracker.observationStamp(file);

        // 80 行且未到 EOF 计为微读
        tracker.recordDelivered(file, stamp, 1, 80, 400);
        assertEquals(1, tracker.checkDelivered(file, stamp, 81, 80).tinyReadCount());

        // 超过阈值（150 行）不增加微读计数
        tracker.recordDelivered(file, stamp, 81, 230, 400);
        assertEquals(1, tracker.checkDelivered(file, stamp, 231, 80).tinyReadCount());

        // 再次 80 行微读达到提示阈值
        tracker.recordDelivered(file, stamp, 231, 310, 400);
        assertEquals(2, tracker.checkDelivered(file, stamp, 311, 90).tinyReadCount());

        // 触达文件末尾（311..400，90 行但到达 EOF）不增加微读计数
        tracker.recordDelivered(file, stamp, 311, 400, 400);
        assertEquals(2, tracker.checkDelivered(file, stamp, 1, 10).tinyReadCount());
    }

    @Test
    void checkEditMergesNearbyMissingSpansAndListsDistantOnesWithoutTinyCounts() throws Exception {
        Path file = directory.resolve("LargeService.java");
        Files.writeString(file, "line\n".repeat(1200));
        ReadTracker tracker = new ReadTracker();
        String stamp = tracker.observationStamp(file);
        // 只读了前 100 行，后面的 830 / 878 / 1150 都未读
        tracker.recordDelivered(file, stamp, 1, 100, 1200);

        // 相近的两处未读（830 与 878，间距 48 行）应合并为单次宽窗口建议，不反向诱导 line_count=1
        String nearby = tracker.checkEdit(file,
            List.of(new ReadGuard.LineChange(830, 830, 1), new ReadGuard.LineChange(878, 878, 1)));
        assertTrue(nearby.contains("read_file(start_line=830, line_count=80)"), nearby);
        assertFalse(nearby.contains("line_count=1"), nearby);

        // 较远的两处未读（300 与 1150）应在一条报错里全部列出，支持同轮并行补读
        String distant = tracker.checkEdit(file,
            List.of(new ReadGuard.LineChange(300, 302, 0), new ReadGuard.LineChange(1150, 1155, 2)));
        assertTrue(distant.contains("2 处未读区间"), distant);
        assertTrue(distant.contains("start_line=300, line_count=80"), distant);
        assertTrue(distant.contains("start_line=1150, line_count=80"), distant);
    }

    @Test
    void dedupExpiresAfterRecentActivityWindowOrAnyWriteAndRecognizesTargetedNarrowSlices() throws Exception {
        Path target = directory.resolve("json.rs");
        Path other1 = directory.resolve("a.rs");
        Path other2 = directory.resolve("b.rs");
        Path other3 = directory.resolve("c.rs");
        Files.writeString(target, "line\n".repeat(900));
        Files.writeString(other1, "a\n");
        Files.writeString(other2, "b\n");
        Files.writeString(other3, "c\n");

        ReadTracker tracker = new ReadTracker();
        String stamp = tracker.observationStamp(target);
        tracker.recordDelivered(target, stamp, 401, 800, 900);

        // 刚读完 401..800：同范围命中去重，但编辑前聚焦重读 720..799（80 行 <= 400/2）识别为 targeted narrow slice
        assertEquals(1.0, tracker.checkDelivered(target, stamp, 401, 400).overlapRatio(), 0.001);
        assertFalse(tracker.isTargetedNarrowSlice(target, stamp, 401, 800));
        assertTrue(tracker.isTargetedNarrowSlice(target, stamp, 720, 799));

        // 经过 3 次其他文件读取（达到 DEDUP_RECENT_ACTIVITY_WINDOW）后，旧区间去重自然过期
        tracker.recordDelivered(other1, tracker.observationStamp(other1), 1, 1, 1);
        tracker.recordDelivered(other2, tracker.observationStamp(other2), 1, 1, 1);
        assertEquals(1.0, tracker.checkDelivered(target, stamp, 720, 80).overlapRatio(), 0.001);
        tracker.recordDelivered(other3, tracker.observationStamp(other3), 1, 1, 1);
        assertEquals(0.0, tracker.checkDelivered(target, stamp, 720, 80).overlapRatio(), 0.001);

        // 重新交付后发生任意一次写操作（noteWrite）立即令未变文件的旧去重视图失效，但保留编辑观察安全态
        tracker.observed(target);
        tracker.recordDelivered(target, stamp, 720, 799, 900);
        assertEquals(1.0, tracker.checkDelivered(target, stamp, 720, 80).overlapRatio(), 0.001);
        tracker.noteWrite();
        assertEquals(0.0, tracker.checkDelivered(target, stamp, 720, 80).overlapRatio(), 0.001);
        assertTrue(tracker.isObserved(target));
        assertTrue(tracker.isFresh(target));
    }

    @Test
    void softensAdjacentThreeLineBoundaryWhileBlockingUnreadFilesFarEditsInteriorGapsAndDriftedHashes()
        throws Exception {
        Path file = directory.resolve("Controller.java");
        Files.writeString(file, "line\n".repeat(120));
        ReadTracker tracker = new ReadTracker();

        // 1. 完全未读文件必须继续硬拦截
        String completelyUnread = tracker.checkEdit(file, List.of(new ReadGuard.LineChange(1, 3, 0)));
        assertTrue(completelyUnread.contains("尚未读取"), completelyUnread);

        // 2. 读取 [20, 40]：紧邻后边界 +1..+3 行（41..43）与前边界 -1..-3 行（17..19）均直接放行
        String stamp = tracker.observationStamp(file);
        assertTrue(tracker.observedRead(file, stamp, 20, 40, 120));
        assertEquals("", tracker.checkEdit(file, List.of(new ReadGuard.LineChange(41, 41, 0))));
        assertEquals("", tracker.checkEdit(file, List.of(new ReadGuard.LineChange(38, 43, 1))));
        assertEquals("", tracker.checkEdit(file, List.of(new ReadGuard.LineChange(17, 22, 0))));

        // 3. 超出 ±3 行边界（44 或 16）以及远距离跨大段盲改（90..95）必须继续拦截
        String beyondTrailing = tracker.checkEdit(file, List.of(new ReadGuard.LineChange(39, 44, 0)));
        assertTrue(beyondTrailing.contains("尚未读取"), beyondTrailing);
        String beyondLeading = tracker.checkEdit(file, List.of(new ReadGuard.LineChange(16, 21, 0)));
        assertTrue(beyondLeading.contains("尚未读取"), beyondLeading);
        String farBlind = tracker.checkEdit(file, List.of(new ReadGuard.LineChange(90, 95, 0)));
        assertTrue(farBlind.contains("start_line=90"), farBlind);

        // 4. 跨越两段已读区间之间的未读中段（例如读了 20..40 与 42..60，却试图整体替换 40..42 覆盖未读第 41 行）仍严格拦截
        assertTrue(tracker.observedRead(file, stamp, 42, 60, 120));
        String interiorGap = tracker.checkEdit(file, List.of(new ReadGuard.LineChange(40, 42, 0)));
        assertTrue(interiorGap.contains("start_line=41"), interiorGap);

        // 5. 文件在磁盘上被外部改写（哈希漂移）后，边界柔化失效，即使仅差 1 行也不再放行
        Files.writeString(file, "modified\n".repeat(120));
        String afterExternalDrift = tracker.checkEdit(file, List.of(new ReadGuard.LineChange(61, 61, 0)));
        assertTrue(afterExternalDrift.contains("尚未读取"), afterExternalDrift);
    }

    @Test
    void observedEditShiftsObservedLineRangesAndSnippetActivityAgesOutDedupWindow() throws Exception {
        Path file = directory.resolve("Shift.java");
        Path probe = directory.resolve("Probe.java");
        Files.writeString(file, "line\n".repeat(100));
        Files.writeString(probe, "probe\n");
        ReadTracker tracker = new ReadTracker();
        String stamp = tracker.observationStamp(file);
        assertTrue(tracker.observedRead(file, stamp, 10, 30, 100));

        // 在第 5..6 行净增 4 行后，原已读区间 [10, 30] 应平移为 [14, 34]，且未读区域仍受拦截
        Files.writeString(file, "line\n".repeat(104));
        tracker.observedEdit(file, List.of(new ReadGuard.LineChange(5, 6, 4)));
        assertEquals("", tracker.checkEdit(file, List.of(new ReadGuard.LineChange(14, 34, 0))));
        assertTrue(tracker.checkEdit(file, List.of(new ReadGuard.LineChange(1, 5, 0))).contains("尚未读取"));

        // 连续片段观察（observedSnippet）同样推进去重活动窗口
        String nextStamp = tracker.observationStamp(file);
        tracker.recordDelivered(file, nextStamp, 1, 50, 104);
        assertEquals(1.0, tracker.checkDelivered(file, nextStamp, 1, 50).overlapRatio(), 0.001);
        for (int i = 0; i < ReadTracker.DEDUP_RECENT_ACTIVITY_WINDOW; i++) {
            tracker.observedSnippet(probe);
        }
        assertEquals(0.0, tracker.checkDelivered(file, nextStamp, 1, 50).overlapRatio(), 0.001);
        assertTrue(tracker.isObservedForTargetedEdit(probe));
    }
}
