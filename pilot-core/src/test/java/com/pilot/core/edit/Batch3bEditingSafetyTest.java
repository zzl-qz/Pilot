package com.pilot.core.edit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.util.List;
import java.util.Set;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.DisabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

import com.pilot.core.util.FileTrees;

class Batch3bEditingSafetyTest {
    @TempDir
    Path tempDir;

    @Test
    @DisabledOnOs(OS.WINDOWS)
    void writeAtomicPreservesExecutablePosixPermissions() throws Exception {
        Path script = tempDir.resolve("run.sh");
        Files.writeString(script, "#!/bin/sh\necho one\n", StandardCharsets.UTF_8);
        Files.setPosixFilePermissions(script,
            Set.of(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE, PosixFilePermission.OWNER_EXECUTE));

        FileTrees.writeAtomic(script, "#!/bin/sh\necho two\n".getBytes(StandardCharsets.UTF_8));

        assertTrue(Files.isExecutable(script), "原子覆写必须保留原脚本可执行权限");
    }

    @Test
    void anchoredPatchPreservesUtf8BomAndMajorityLfOverStrayCrlf() {
        String original = "\uFEFFline1\nline2\r\nline3\nline4\n";
        LineAnchor first = LineFingerprint.anchorForLine(1, "line1");
        String patched = AnchoredPatch.applyToContent("note.txt", original,
            List.of(new AnchoredEditOperation(EditAction.REPLACE_RANGE, first, first, "firstUpdated")));

        assertTrue(patched.startsWith("\uFEFFfirstUpdated\n"), "替换首行时仍应保留 UTF-8 BOM 与主流 LF");
        assertTrue(patched.endsWith("line3\nline4\n"));
    }

    @Test
    void editTransactionRejectsConcurrentDiskModificationOnCommit() throws Exception {
        Path file = tempDir.resolve("Target.java");
        Files.writeString(file, "int a = 1;\nint b = 2;\n", StandardCharsets.UTF_8);
        LineAnchor anchor = LineFingerprint.anchorForLine(1, "int a = 1;");

        EditTransaction tx = new EditTransaction();
        tx.stageAnchoredPatch(file,
            List.of(new AnchoredEditOperation(EditAction.REPLACE_RANGE, anchor, anchor, "int a = 99;")));

        Files.writeString(file, "int a = 42;\nint b = 2;\n", StandardCharsets.UTF_8);
        IllegalStateException conflict = assertThrows(IllegalStateException.class, tx::commit);
        assertTrue(conflict.getMessage().contains("changed on disk"), conflict.getMessage());
        assertEquals("int a = 42;\nint b = 2;\n", Files.readString(file, StandardCharsets.UTF_8));
    }
}
