package com.pilot.core.tool.command;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class RuntimeServiceRecipeStoreTest {
    @TempDir
    Path temp;
    private Path workspace;
    private String previousDataDir;

    @BeforeEach
    void prepare() throws Exception {
        previousDataDir = System.getProperty("pilot.data.dir");
        System.setProperty("pilot.data.dir", temp.resolve("pilot-data").toString());
        workspace = Files.createDirectories(temp.resolve("项目 with spaces"));
    }

    @AfterEach
    void restore() {
        if (previousDataDir == null) {
            System.clearProperty("pilot.data.dir");
        } else {
            System.setProperty("pilot.data.dir", previousDataDir);
        }
    }

    @Test
    void persistsOutsideProjectAndDetectsAcrossPlatformCommandModes() throws Exception {
        RuntimeServiceRecipeStore.persist(workspace, "api", Map.of("command", "java Api.java"));

        Path file = RuntimeServiceRecipeStore.file(workspace);
        assertTrue(file.startsWith(temp.resolve("pilot-data")));
        assertFalse(file.startsWith(workspace));
        assertFalse(Files.exists(workspace.resolve(".pilot")));
        assertEquals(file, RuntimeServiceRecipeStore.file(workspace.resolve(".")));
        for (boolean windows : new boolean[] {false, true}) {
            var detected = ProjectServiceDetector.detect(workspace, windows);
            assertEquals(1, detected.size());
            assertEquals("java Api.java", detected.getFirst().command());
            assertEquals(RuntimeServiceRecipeStore.SOURCE, detected.getFirst().source());
        }
    }

    @Test
    void isolatesSameNamedProjectsAndRetainsOtherServicesOnUpdate() throws Exception {
        Path other = Files.createDirectories(temp.resolve("other").resolve(workspace.getFileName()));
        RuntimeServiceRecipeStore.persist(workspace, "api", Map.of("command", "java Old.java"));
        RuntimeServiceRecipeStore.persist(workspace, "web", Map.of("command", "npm run dev"));
        RuntimeServiceRecipeStore.persist(workspace, "api", Map.of("command", "java New.java"));
        RuntimeServiceRecipeStore.persist(other, "api", Map.of("command", "java Other.java"));

        assertNotEquals(RuntimeServiceRecipeStore.file(workspace), RuntimeServiceRecipeStore.file(other));
        var detected = ProjectServiceDetector.detect(workspace, false);
        assertEquals(2, detected.size());
        assertTrue(detected.stream().anyMatch(service -> "java New.java".equals(service.command())));
        assertTrue(detected.stream().anyMatch(service -> "npm run dev".equals(service.command())));
        assertEquals("java Other.java", ProjectServiceDetector.detect(other, false).getFirst().command());
    }

    @Test
    void overridesLegacyRecordsButPreservesExplicitConfigurationPrecedence() throws Exception {
        Path pilot = Files.createDirectories(workspace.resolve(".pilot"));
        Path legacy = pilot.resolve("runtime-services.json");
        String old = "{\"services\":{\"api\":{\"command\":\"java Old.java\"}}}";
        Files.writeString(legacy, old);
        assertEquals("java Old.java", ProjectServiceDetector.detect(workspace, false).getFirst().command());

        RuntimeServiceRecipeStore.persist(workspace, "api", Map.of("command", "java New.java"));
        assertEquals("java New.java", ProjectServiceDetector.detect(workspace, false).getFirst().command());
        Files.writeString(pilot.resolve("settings.json"),
            "{\"services\":{\"api\":{\"command\":\"java Shared.java\"}}}");
        assertEquals("java Shared.java", ProjectServiceDetector.detect(workspace, false).getFirst().command());
        Files.writeString(pilot.resolve("settings.local.json"),
            "{\"services\":{\"api\":{\"command\":\"java Local.java\"}}}");
        assertEquals("java Local.java", ProjectServiceDetector.detect(workspace, false).getFirst().command());
        assertEquals(old, Files.readString(legacy), "不能改写或删除项目里的旧文件");
    }

    @Test
    void invalidOrOversizedCacheDoesNotBreakDetectionOrProjectSettings() throws Exception {
        RuntimeServiceRecipeStore.persist(workspace, "api", Map.of("command", "java Api.java"));
        Path file = RuntimeServiceRecipeStore.file(workspace);
        Files.writeString(file, "{invalid");
        assertTrue(ProjectServiceDetector.detect(workspace, false).isEmpty());
        Files.writeString(file, " ".repeat(64 * 1024 + 1));
        assertEquals("", RuntimeServiceRecipeStore.read(workspace));
        Path pilot = Files.createDirectories(workspace.resolve(".pilot"));
        Files.writeString(pilot.resolve("settings.json"),
            "{\"services\":{\"api\":{\"command\":\"java Explicit.java\"}}}");
        assertEquals("java Explicit.java", ProjectServiceDetector.detect(workspace, false).getFirst().command());
    }

    @Test
    void unavailableDataDirectoryNeverFallsBackToWritingProject() throws Exception {
        Path blocked = temp.resolve("blocked");
        Files.writeString(blocked, "not a directory");
        System.setProperty("pilot.data.dir", blocked.toString());

        RuntimeServiceRecipeStore.persist(workspace, "api", Map.of("command", "java Api.java"));

        assertEquals("", RuntimeServiceRecipeStore.read(workspace));
        assertEquals("not a directory", Files.readString(blocked));
        assertFalse(Files.exists(workspace.resolve(".pilot")));
    }
}
