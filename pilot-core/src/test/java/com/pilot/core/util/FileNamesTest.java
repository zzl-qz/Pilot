package com.pilot.core.util;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import java.nio.file.Path;

import org.junit.jupiter.api.Test;

class FileNamesTest {

    @Test
    void scratchTokenRecognizesHiddenTempAndScratchDirectories() {
        assertEquals(".pilot-tmp", FileNames.scratchToken(".pilot-tmp/scan-style.py"));
        assertEquals(".pilot-tmp", FileNames.scratchToken(".pilot-tmp\\scan-style.py"));
        assertEquals(".pilot-tmp", FileNames.scratchToken("sub/.PILOT-TMP/Scan.py"));
        assertEquals(".codex-tmp", FileNames.scratchToken(".codex-tmp/a.js"));
        assertEquals(".agent_tmp", FileNames.scratchToken(".agent_tmp/probe.py"));
        assertEquals(".tmp", FileNames.scratchToken(".tmp/a.java"));
        assertEquals(".tmp-verify", FileNames.scratchToken(".tmp-verify/a.java"));
        assertEquals(".tmp_run", FileNames.scratchToken(".tmp_run/a.java"));
        assertEquals(".scratch", FileNames.scratchToken(".scratch/test.py"));
        assertEquals(".scratch-work", FileNames.scratchToken(".scratch-work/check.mjs"));
        assertEquals(".scratch_1", FileNames.scratchToken(".scratch_1/a.ts"));
    }

    @Test
    void scratchTokenPreservesBackupSuffixesAndIgnoresLegitimatePaths() {
        assertEquals(".tmp", FileNames.scratchToken("report.tmp"));
        assertEquals(".bak", FileNames.scratchToken("src\\main\\App.java.bak"));
        assertEquals(".orig", FileNames.scratchToken("patch.orig"));
        assertEquals(".rej", FileNames.scratchToken("merge.rej"));

        assertNull(FileNames.scratchToken("src/main/java/TmpHelper.java"));
        assertNull(FileNames.scratchToken("src/main/java/tmp/Helper.java"));
        assertNull(FileNames.scratchToken("pilot-core/src/Foo.java"));
        assertNull(FileNames.scratchToken("pilot-tmp/script.py"));
        assertNull(FileNames.scratchToken("scratch/notes.py"));
        assertNull(FileNames.scratchToken(".pilot/settings.json"));
        assertNull(FileNames.scratchToken(".gitignore"));
        assertNull(FileNames.scratchToken("/"));
        assertNull(FileNames.scratchToken("   "));
        assertNull(FileNames.scratchToken(null));
    }

    @Test
    void extensionIsLowerCaseWithoutDot() {
        assertEquals("pdf", FileNames.extension("report.PDF"));
        assertEquals("gz", FileNames.extension("archive.tar.gz"));
        assertEquals("", FileNames.extension("Makefile"));
        assertEquals("", FileNames.extension("trailing."));
        assertEquals("gitignore", FileNames.extension(".gitignore"));
    }

    @Test
    void dotExtensionKeepsTheDot() {
        assertEquals(".xlsx", FileNames.dotExtension("报表.XLSX"));
        assertEquals(".gz", FileNames.dotExtension("archive.tar.gz"));
        assertEquals("", FileNames.dotExtension("Makefile"));
        assertEquals(".", FileNames.dotExtension("trailing."));
    }

    @Test
    void pathAndStemIgnoreDotsInDirectories() {
        assertEquals("", FileNames.extension("dir.v1/Makefile"));
        assertEquals("", FileNames.extension("dir.v1\\Makefile"));
        assertEquals("pdf", FileNames.extension(Path.of("dir.v1", "report.PDF")));
        assertEquals(".pdf", FileNames.dotExtension(Path.of("dir.v1", "report.PDF")));
        assertEquals("report", FileNames.stem("dir.v1/report.PDF"));
        assertEquals("Makefile", FileNames.stem("dir.v1\\Makefile"));
        assertEquals("archive.tar", FileNames.stem("archive.tar.gz"));
        assertEquals("", FileNames.extension(Path.of("/")));
        assertEquals("", FileNames.dotExtension(Path.of("/")));
        assertEquals("", FileNames.extension((Path)null));
        assertEquals("", FileNames.dotExtension((Path)null));
    }
}
