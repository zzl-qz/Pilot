package com.pilot.core.tool.file;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.pilot.core.workspace.PathValidator;

class ListDirToolTest {
    @TempDir
    Path workspace;

    @Test
    void listsDirectoryWithTypeMarkers() throws IOException {
        Files.writeString(workspace.resolve("app.js"), "console.log(1)");
        Files.createDirectories(workspace.resolve("src"));
        ListDirTool tool = new ListDirTool(new PathValidator(workspace));

        String result = tool.execute(Map.of());

        assertTrue(result.startsWith("目录: .（2 项）"), result);
        assertTrue(result.contains("app.js  (14 B)"), result);
        assertTrue(result.contains("src/"), result);
    }

    @Test
    void listsNestedDirectory() throws IOException {
        Files.createDirectories(workspace.resolve("src/main"));
        Files.writeString(workspace.resolve("src/main/App.java"), "class App {}");
        ListDirTool tool = new ListDirTool(new PathValidator(workspace));

        String result = tool.execute(Map.of("path", "src/main"));

        assertTrue(result.startsWith("目录: src/main（1 项）"), result);
        assertTrue(result.contains("App.java"), result);
    }

    @Test
    void rejectsPathOutsideWorkspace() {
        ListDirTool tool = new ListDirTool(new PathValidator(workspace));

        String result = tool.execute(Map.of("path", ".."));

        assertTrue(result.startsWith("ERROR: 路径超出工作区"), result);
    }

    @Test
    void reportsMissingDirectory() {
        ListDirTool tool = new ListDirTool(new PathValidator(workspace));

        String result = tool.execute(Map.of("path", "nope"));

        assertTrue(result.startsWith("ERROR: 不是目录"), result);
    }

    @Test
    void hidesSensitiveAndPilotIgnoredEntriesAndRefusesBlockedDirs() throws IOException {
        Files.writeString(workspace.resolve("visible.txt"), "ok");
        Files.writeString(workspace.resolve(".env"), "SECRET=1");
        Files.createDirectories(workspace.resolve(".ssh"));
        Files.writeString(workspace.resolve(".ssh/id_rsa"), "key");
        Files.createDirectories(workspace.resolve("private"));
        Files.writeString(workspace.resolve("private/file.txt"), "hidden");
        Files.writeString(workspace.resolve(".pilotignore"), "private/\n");

        ListDirTool tool = new ListDirTool(new PathValidator(workspace));
        String root = tool.execute(Map.of());
        assertTrue(root.contains("visible.txt"), root);
        assertFalse(root.contains(".env"), root);
        assertFalse(root.contains(".ssh/"), root);
        assertFalse(root.contains("private/"), root);

        String ssh = tool.execute(Map.of("path", ".ssh"));
        assertTrue(ssh.startsWith("ERROR:"), ssh);
        String priv = tool.execute(Map.of("path", "private"));
        assertTrue(priv.startsWith("ERROR:") && priv.contains(".pilotignore"), priv);
    }
}
