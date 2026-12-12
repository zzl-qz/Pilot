// 已遵守 Clean Code 规范版本：v1.0
package com.pilot.core.edit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.pilot.core.edit.TransactionJournal.FileBackup;
import com.pilot.core.message.ToolCall;
import com.pilot.core.tool.SnapshotSink;
import com.pilot.core.tool.ToolResult;
import com.pilot.core.tool.file.AnchoredEditTool;
import com.pilot.core.tool.file.PostEditDiagnostics;
import com.pilot.core.tool.file.ReadFileTool;
import com.pilot.core.tool.runtime.ReadTracker;
import com.pilot.core.workspace.PathValidator;

class AnchoredEditAndTransactionTest {
    @TempDir
    Path workspace;

    @Test
    void appliesAnchoredReplaceInsertAndBlankLinePreservingCrlf() {
        String original = "line one\r\nline two\r\nline three\r\n";
        LineAnchor anchorTwo = LineFingerprint.anchorForLine(2, "line two");
        LineAnchor anchorThree = LineFingerprint.anchorForLine(3, "line three");

        String updated =
            AnchoredPatch.applyToContent("demo.txt", original, List.of(AnchoredEditOperation.replaceLine(anchorTwo, ""),
                AnchoredEditOperation.insertAfter(anchorThree, "line four")));

        assertEquals("line one\r\n\r\nline three\r\nline four\r\n", updated);
        assertThrows(IllegalArgumentException.class,
            () -> new AnchoredEditOperation(EditAction.INSERT_AFTER, anchorTwo, anchorThree, "bad"));
    }

    @Test
    void rejectsStaleAnchorWithFreshFingerprintConflictWindow() {
        String content = "alpha\nbeta\ngamma\n";
        String mismatchHex = LineFingerprint.computeHash("beta").equals("00") ? "ff" : "00";
        LineAnchor stale = new LineAnchor(2, mismatchHex);

        AnchorMismatchException thrown = assertThrows(AnchorMismatchException.class, () -> AnchoredPatch
            .applyToContent("demo.txt", content, List.of(AnchoredEditOperation.replaceLine(stale, "BETA"))));

        assertTrue(thrown.getConflictWindow().contains("2:" + LineFingerprint.computeHash("beta") + "|beta"));
    }

    @Test
    void commitsCrossFileTransactionAndRollsBackEvenWhenOneBackupFails() throws IOException {
        Path first = Files.writeString(workspace.resolve("First.java"), "int alpha = 1;\n", StandardCharsets.UTF_8);
        Path blockingDir = Files.createDirectory(workspace.resolve("BlockedDir"));
        Files.writeString(blockingDir.resolve("keep.txt"), "keep", StandardCharsets.UTF_8);

        Files.writeString(first, "int alpha = 999;\n", StandardCharsets.UTF_8);
        TransactionJournal journal = new TransactionJournal("tx-partial",
            List.of(new FileBackup(first, true, "int alpha = 1;\n".getBytes(StandardCharsets.UTF_8)),
                new FileBackup(blockingDir, false, new byte[0])),
            List.of(first, blockingDir));

        assertThrows(IOException.class, () -> EditTransaction.rollback(journal));
        assertEquals("int alpha = 1;\n", Files.readString(first, StandardCharsets.UTF_8));
    }

    @Test
    void anchoredEditToolChecksFreshnessDuplicatePathsAndApprovalMetadata() throws IOException {
        Path first = Files.writeString(workspace.resolve("A.java"), "int value = 1;\n", StandardCharsets.UTF_8);
        Path second = Files.writeString(workspace.resolve("B.java"), "int other = 2;\n", StandardCharsets.UTF_8);
        PathValidator validator = new PathValidator(workspace);
        ReadTracker reads = new ReadTracker();
        AnchoredEditTool tool = new AnchoredEditTool(validator, SnapshotSink.none(), reads, PostEditDiagnostics.none());
        Map<String, Object> rawArgs = buildTwoFileArgs(LineFingerprint.anchorForLine(1, "int value = 1;").format(),
            LineFingerprint.anchorForLine(1, "int other = 2;").format());

        assertNull(tool.changedPath(new ToolCall("id-1", "anchored_edit", rawArgs)));
        assertTrue(tool.approvalDescription(rawArgs).contains("A.java"));
        assertTrue(tool.execute(rawArgs).contains("not read"));

        reads.observed(validator.resolve("A.java"));
        reads.observed(validator.resolve("B.java"));
        ToolResult result = tool.executeResult(rawArgs);
        assertFalse(result.text().startsWith("ERROR:"));
        assertEquals(List.of("A.java", "B.java"), result.changedPaths());
        assertEquals("int value = 10;\n", Files.readString(first, StandardCharsets.UTF_8));
        assertEquals("int other = 20;\n", Files.readString(second, StandardCharsets.UTF_8));
    }

    @Test
    void concurrentSaveDuringSnapshotsRejectsTheEntireAnchoredTransaction() throws IOException {
        Path first = Files.writeString(workspace.resolve("A.java"), "int value = 1;\n");
        Path second = Files.writeString(workspace.resolve("B.java"), "int other = 2;\n");
        PathValidator validator = new PathValidator(workspace);
        ReadTracker reads = new ReadTracker();
        reads.observed(validator.resolve("A.java"));
        reads.observed(validator.resolve("B.java"));
        AnchoredEditTool tool = new AnchoredEditTool(validator, file -> {
            if (file.endsWith("B.java")) {
                try {
                    Files.writeString(first, "int user = 3;\n");
                } catch (IOException e) {
                    throw new UncheckedIOException(e);
                }
            }
        }, reads, PostEditDiagnostics.none());
        ToolResult result =
            tool.executeResult(buildTwoFileArgs(LineFingerprint.anchorForLine(1, "int value = 1;").format(),
                LineFingerprint.anchorForLine(1, "int other = 2;").format()));
        assertTrue(result.text().startsWith("ERROR") && result.text().contains("A.java"), result.text());
        assertTrue(result.changedPaths().isEmpty());
        assertEquals("int user = 3;\n", Files.readString(first));
        assertEquals("int other = 2;\n", Files.readString(second));
    }

    @Test
    void matchingBoundaryAnchorsCannotReplaceAnUnreadMiddleLine() throws IOException {
        String content = "alpha\r\n保留的原文\r\nomega\r\n";
        Path source = Files.writeString(workspace.resolve("A.java"), content);
        PathValidator validator = new PathValidator(workspace);
        ReadTracker reads = new ReadTracker();
        ReadFileTool reader = new ReadFileTool(validator, reads);
        reader.execute(Map.of("path", "A.java", "start_line", 1, "line_count", 1));
        reader.execute(Map.of("path", "A.java", "start_line", 3, "line_count", 1));
        AnchoredEditTool tool = new AnchoredEditTool(validator, SnapshotSink.none(), reads, PostEditDiagnostics.none());
        Map<String, Object> operation =
            Map.of("action", "replace", "start_anchor", LineFingerprint.anchorForLine(1, "alpha").format(),
                "end_anchor", LineFingerprint.anchorForLine(3, "omega").format(), "content", "changed");
        Map<String, Object> args = Map.of("files", List.of(Map.of("path", "A.java", "operations", List.of(operation))));
        String rejected = tool.execute(args);
        assertTrue(rejected.contains("start_line=2"), rejected);
        assertEquals(content, Files.readString(source));
        reader.execute(Map.of("path", "A.java", "start_line", 2, "line_count", 1));
        assertFalse(tool.execute(args).startsWith("ERROR"));
        assertEquals("changed\r\n", Files.readString(source));
    }

    @Test
    void anchoredEditToolRejectsDuplicateFileTargetsInOneTransaction() throws IOException {
        Files.writeString(workspace.resolve("Dup.java"), "int count = 1;\n", StandardCharsets.UTF_8);
        PathValidator validator = new PathValidator(workspace);
        ReadTracker reads = new ReadTracker();
        reads.observed(validator.resolve("Dup.java"));
        AnchoredEditTool tool = new AnchoredEditTool(validator, SnapshotSink.none(), reads, PostEditDiagnostics.none());
        String anchor = LineFingerprint.anchorForLine(1, "int count = 1;").format();
        Map<String,
            Object> duplicateArgs = Map.of("files",
                List.of(
                    Map.of("path", "Dup.java", "operations",
                        List.of(Map.of("action", "replace", "start_anchor", anchor, "content", "int count = 2;"))),
                    Map.of("path", "./Dup.java", "operations",
                        List.of(Map.of("action", "replace", "start_anchor", anchor, "content", "int count = 3;")))));

        assertTrue(tool.execute(duplicateArgs).contains("Duplicate target file"));
    }

    private static Map<String, Object> buildTwoFileArgs(String anchorFirst, String anchorSecond) {
        return Map.of("files",
            List.of(
                Map.of("path", "A.java", "operations",
                    List.of(Map.of("action", "replace", "start_anchor", anchorFirst, "content", "int value = 10;"))),
                Map.of("path", "B.java", "operations",
                    List.of(Map.of("action", "replace", "start_anchor", anchorSecond, "content", "int other = 20;")))));
    }
}
