package com.pilot.core.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ClasspathSelfHealTest {
    @TempDir
    Path workspace;

    @Test
    void snapshotKeepsClassesAndRestorePutsBackOnlyMissingOnes() throws Exception {
        Path core = Files.createDirectories(workspace.resolve("core/com/demo"));
        Path server = Files.createDirectories(workspace.resolve("server/com/demo"));
        Files.writeString(core.resolve("Alpha.class"), "alpha");
        Files.writeString(core.resolve("Beta.class"), "beta");
        Files.writeString(server.resolve("Gamma.class"), "gamma");
        Files.writeString(core.resolve("notes.txt"), "not a class");
        Path base = workspace.resolve("snapshot");

        assertEquals(3, ClasspathSelfHeal.snapshot(List.of(core, server), base), "只快照 class 文件");

        Files.delete(core.resolve("Alpha.class"));
        Files.delete(server.resolve("Gamma.class"));

        assertEquals(2, ClasspathSelfHeal.restore(List.of(core, server), base));
        assertEquals("alpha", Files.readString(core.resolve("Alpha.class")));
        assertEquals("gamma", Files.readString(server.resolve("Gamma.class")));

        // 已存在的文件不覆盖：恢复只补缺口，不回滚构建刚产出的新 class。
        Files.writeString(core.resolve("Beta.class"), "rebuilt");
        assertEquals(0, ClasspathSelfHeal.restore(List.of(core, server), base));
        assertEquals("rebuilt", Files.readString(core.resolve("Beta.class")));
    }

    @Test
    void restoreIgnoresUnknownDirectoriesAndMissingSnapshots() throws Exception {
        Path unknown = Files.createDirectories(workspace.resolve("other/com/demo"));
        Path base = workspace.resolve("empty-snapshot");

        assertEquals(0, ClasspathSelfHeal.restore(List.of(unknown), base));
        assertFalse(Files.exists(base), "没有快照时不能凭空建目录");
    }

    @Test
    void classpathDirectoriesKeepsOnlyExistingDirectories() throws Exception {
        Path dir = Files.createDirectories(workspace.resolve("classes"));
        String previous = System.getProperty("java.class.path");
        try {
            System.setProperty("java.class.path",
                dir.toString() + File.pathSeparator + workspace.resolve("absent").toString());
            List<Path> dirs = ClasspathSelfHeal.classpathDirectories();
            assertTrue(dirs.contains(dir.toAbsolutePath().normalize()));
            assertEquals(1, dirs.size());
        } finally {
            System.setProperty("java.class.path", previous);
        }
    }
}
