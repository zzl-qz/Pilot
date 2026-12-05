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
    void validatesThePathShape() {
        assertTrue(ToolPaths.valid("src/A.java"));
        assertFalse(ToolPaths.valid(null));
        assertFalse(ToolPaths.valid(" "));
        assertFalse(ToolPaths.valid("a\nb"));
        assertFalse(ToolPaths.valid("<x>"));
        assertFalse(ToolPaths.valid("a".repeat(301)));
    }
}
