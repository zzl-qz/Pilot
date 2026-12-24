package com.pilot.server.session.history;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.util.ArrayList;
import java.util.Set;
import java.util.stream.Collectors;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.pilot.core.session.SessionService;
import com.pilot.server.config.AgentProperties;
import com.pilot.server.session.history.SessionCompareController.FileDiff;

class WorkspaceDirectoryDiffTest {

    @Test
    void identicalWorkspacesReportAPartialResultOnlyAboveTheScanLimit(@TempDir Path temp) throws IOException {
        Path left = Files.createDirectory(temp.resolve("left"));
        Path right = Files.createDirectory(temp.resolve("right"));
        writeMatchingFiles(left, right, 4_000);
        var sessions = new SessionService(Clock.systemUTC());
        String leftId = sessions.createSession("主会话", left.toString()).id();
        String rightId = sessions.createSession("对照会话", right.toString()).id();
        var controller = new SessionCompareController(sessions, mock(AgentProperties.class));

        var complete = controller.compare(leftId, rightId);
        assertTrue(complete.files().isEmpty());
        assertTrue(complete.diffNote().contains("完全一致"), complete.diffNote());

        Files.createFile(left.resolve("extra.txt"));
        // 左边多两个文件，最多漏扫其中一个。右边已有的文件不能因为左边超限而被报成新增。
        Files.delete(right.resolve("0.txt"));
        var oneSided = controller.compare(leftId, rightId);
        assertFalse(oneSided.files().isEmpty());
        for (FileDiff diff : oneSided.files()) {
            assertTrue(Set.of("0.txt", "extra.txt").contains(diff.path()), diff::toString);
            assertEquals("D", diff.status());
        }

        Files.createFile(right.resolve("0.txt"));
        Files.createFile(right.resolve("extra.txt"));
        var partial = controller.compare(leftId, rightId);
        assertTrue(partial.diffAvailable());
        assertTrue(partial.files().isEmpty(), () -> "相同目录被误报了 " + partial.files().size() + " 个差异");
        assertFalse(partial.diffNote().contains("完全一致"), partial.diffNote());
        assertTrue(partial.diffNote().contains("未扫描完"), partial.diffNote());
    }

    @Test
    void disappearingWorkspaceIsNotAnEmptyDirectory(@TempDir Path temp) throws IOException {
        Path present = Files.createDirectory(temp.resolve("present"));
        Files.createFile(present.resolve("still-here.txt"));
        Path missing = temp.resolve("gone");
        var diffs = new ArrayList<FileDiff>();

        // 入口检查通过以后工作树也可能被清理。无论哪边消失，都不能把整边当成空目录。
        assertTrue(WorkspaceDirectoryDiff.compute(present, missing, diffs));
        assertTrue(diffs.isEmpty());
        assertTrue(WorkspaceDirectoryDiff.compute(missing, present, diffs));
        assertTrue(diffs.isEmpty());
    }

    @Test
    void partialScansStillReportConfirmedAddsDeletesAndEdits(@TempDir Path temp) throws IOException {
        Path left = Files.createDirectory(temp.resolve("left"));
        Path right = Files.createDirectory(temp.resolve("right"));
        writeMatchingFiles(left, right, 4_001);

        // 每边最多漏扫一个文件。安排两对增删和三处修改，任意遍历顺序都能看到三种差异。
        Files.move(right.resolve("0.txt"), right.resolve("added-0.txt"));
        Files.move(right.resolve("1.txt"), right.resolve("added-1.txt"));
        for (int i = 2; i <= 4; i++) Files.writeString(right.resolve(i + ".txt"), "changed\n");

        var diffs = new ArrayList<FileDiff>();
        assertTrue(WorkspaceDirectoryDiff.compute(left, right, diffs));
        assertEquals(Set.of("A", "D", "M"), diffs.stream().map(FileDiff::status).collect(Collectors.toSet()));
        Set<String> expected = Set.of("D 0.txt", "D 1.txt", "A added-0.txt", "A added-1.txt",
            "M 2.txt", "M 3.txt", "M 4.txt");
        for (FileDiff diff : diffs) {
            assertTrue(expected.contains(diff.status() + " " + diff.path()), diff::toString);
        }
    }

    private static void writeMatchingFiles(Path left, Path right, int count) throws IOException {
        // 两边按相反顺序创建，比较时不能假定文件系统给出的顺序相同。
        for (int i = 0; i < count; i++) {
            Files.createFile(left.resolve(i + ".txt"));
            Files.createFile(right.resolve((count - 1 - i) + ".txt"));
        }
    }
}
