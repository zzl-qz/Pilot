package com.pilot.core.tool;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;

import org.junit.jupiter.api.Test;

class ToolPathsTest {
    @Test
    void extractsEveryPatchTargetInOrder() {
        String patch = "*** Update File: src/A.java\n*** Add File: src/B.java\n*** Delete File: src/C.java\n";

        assertEquals(List.of("src/A.java", "src/B.java", "src/C.java"), ToolPaths.fromPatch(patch));
    }

    @Test
    void ignoresUnsafeOrBlankPatchTargets() {
        String patch = "*** Update File: \n*** Add File: <script>\n*** Move to: src/D.java\n";

        assertEquals(List.of("src/D.java"), ToolPaths.fromPatch(patch));
        assertEquals(List.of(), ToolPaths.fromPatch(null));
        assertEquals(List.of(), ToolPaths.fromPatch(" "));
    }

    @Test
    void extractsPathsFromStandardUnifiedAndGitDiffsIncludingFencedAndRenames() {
        String unified = """
            ```diff
            diff --git a/.env b/.env
            --- a/.env
            +++ b/.env
            @@ -1 +1 @@
            -KEY=old
            +KEY=new
            diff --git a/src/Old.java b/src/New.java
            rename from src/Old.java
            rename to src/New.java
            --- a/src/Old.java
            +++ b/src/New.java
            @@ -1 +1 @@
            -class Old {}
            +class New {}
            --- /dev/null
            +++ b/src/Added.ts
            @@ -0,0 +1 @@
            +export const ok = true;
            --- a/src/Deleted.py
            +++ /dev/null
            @@ -1 +0,0 @@
            -x = 1
            ```
            """;

        assertEquals(List.of(".env", "src/Old.java", "src/New.java", "src/Added.ts", "src/Deleted.py"),
            ToolPaths.fromPatch(unified));
    }

    @Test
    void validatesThePathShape() {
        assertTrue(ToolPaths.valid("src/A.java"));
        assertFalse(ToolPaths.valid(null));
        assertFalse(ToolPaths.valid(" "));
        assertFalse(ToolPaths.valid("a\nb"));
        assertFalse(ToolPaths.valid("<x>"));
        assertFalse(ToolPaths.valid("a".repeat(301)));
    }
}
