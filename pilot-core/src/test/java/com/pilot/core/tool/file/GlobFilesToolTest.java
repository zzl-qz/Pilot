package com.pilot.core.tool.file;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.pilot.core.workspace.AgentScope;
import com.pilot.core.workspace.PathValidator;

class GlobFilesToolTest {
    @TempDir
    Path workspace;

    private void file(String name, long modified) throws IOException {
        Path path = workspace.resolve(name);
        Files.createDirectories(path.getParent());
        Files.writeString(path, "x");
        Files.setLastModifiedTime(path, FileTime.fromMillis(modified));
    }

    @Test
    void findsFilesInTheWholeSubtreeNewestFirst() throws IOException {
        file("Top.java", 1_000);
        file("src/main/A.java", 3_000);
        file("src/test/B.java", 2_000);
        file("src/main/readme.md", 4_000);
        GlobFilesTool tool = new GlobFilesTool(new PathValidator(workspace));

        String result = tool.execute(Map.of("pattern", "**/*.java"));

        assertEquals("src/main/A.java\nsrc/test/B.java\nTop.java\n（共 3 个）", result);
    }

    @Test
    void skipsDependencyAndBuildDirectories() throws IOException {
        file("src/A.js", 1);
        file("node_modules/dep/index.js", 2);
        file("target/classes/B.js", 3);
        GlobFilesTool tool = new GlobFilesTool(new PathValidator(workspace));

        String result = tool.execute(Map.of("pattern", "**/*.js"));

        assertTrue(result.startsWith("src/A.js"), result);
        assertFalse(result.contains("node_modules") || result.contains("target"), result);
    }

    @Test
    void supportsBasePathAndLimit() throws IOException {
        file("a/one.txt", 1);
        file("a/two.txt", 2);
        file("b/three.txt", 3);
        GlobFilesTool tool = new GlobFilesTool(new PathValidator(workspace));

        String result = tool.execute(Map.of("pattern", "*.txt", "path", "a", "limit", 1));

        assertTrue(result.startsWith("a/two.txt"), result);
        assertTrue(result.contains("共 2 个匹配，仅显示最近修改的前 1 个"), result);
        assertFalse(result.contains("three"), result);
    }

    @Test
    void reportsNoMatchAndRejectsBadInput() {
        GlobFilesTool tool = new GlobFilesTool(new PathValidator(workspace));

        assertEquals("没有匹配的文件: **/*.rs", tool.execute(Map.of("pattern", "**/*.rs")));
        assertTrue(tool.execute(Map.of("pattern", "/etc/*")).startsWith("ERROR: pattern 必须是相对"));
        assertTrue(tool.execute(Map.of("pattern", "../*")).startsWith("ERROR: pattern 必须是相对"));
        assertTrue(tool.execute(Map.of("pattern", "*", "path", "../x")).startsWith("ERROR: "));
        assertTrue(tool.execute(Map.of()).startsWith("ERROR: 缺少参数"));
    }

    @Test
    void respectsAgentScopeVisibility() throws IOException {
        file("src/open/A.java", 1);
        file("src/secret/B.java", 2);
        AgentScope scope = AgentScope.readOnly(List.of("src/open/**"), List.of());
        GlobFilesTool tool = new GlobFilesTool(new PathValidator(workspace, scope));

        String result = tool.execute(Map.of("pattern", "**/*.java"));

        assertTrue(result.contains("src/open/A.java"), result);
        assertFalse(result.contains("secret"), result);
    }

    @Test
    void matchesZeroDirectoryDoubleStarAndRespectsGitignore() throws IOException {
        file("src/Top.java", 2_000);
        file("src/nested/Deep.java", 1_000);
        file("ignored.log", 3_000);
        file("keep.log", 4_000);
        file("gen/out.java", 5_000);
        Files.writeString(workspace.resolve(".gitignore"), "*.log\n!keep.log\ngen/\n");

        GlobFilesTool tool = new GlobFilesTool(new PathValidator(workspace));
        String javaHits = tool.execute(Map.of("pattern", "src/**/Top.java"));
        assertTrue(javaHits.contains("src/Top.java"), javaHits);

        String allJava = tool.execute(Map.of("pattern", "**/*.java"));
        assertTrue(allJava.contains("src/Top.java") && allJava.contains("src/nested/Deep.java"), allJava);
        assertFalse(allJava.contains("gen/out.java"), allJava);

        String logs = tool.execute(Map.of("pattern", "**/*.log"));
        assertTrue(logs.contains("keep.log"), logs);
        assertFalse(logs.contains("ignored.log"), logs);
    }

    @Test
    void respectsPilotignoreCursorignoreAndAiexclude() throws IOException {
        file("src/Public.java", 1_000);
        file("private/Hidden.java", 2_000);
        file("cursor/Skip.java", 3_000);
        file("ai/Exclude.java", 4_000);
        file(".env", 5_000);
        Files.writeString(workspace.resolve(".pilotignore"), "private/\n!.env\n");
        Files.writeString(workspace.resolve(".cursorignore"), "cursor/\n");
        Files.writeString(workspace.resolve(".aiexclude"), "ai/\n");

        GlobFilesTool tool = new GlobFilesTool(new PathValidator(workspace));
        String hits = tool.execute(Map.of("pattern", "**/*"));
        assertTrue(hits.contains("src/Public.java"), hits);
        assertFalse(hits.contains("private/Hidden.java"), hits);
        assertFalse(hits.contains("cursor/Skip.java"), hits);
        assertFalse(hits.contains("ai/Exclude.java"), hits);
        assertFalse(hits.contains(".env"), hits);
    }

    @Test
    void explainsSkippedBuildDirectoryWhenExplicitlyQueriedWithNoMatch() throws IOException {
        file("target/app.jar", 1_000);
        GlobFilesTool tool = new GlobFilesTool(new PathValidator(workspace));

        String result = tool.execute(Map.of("pattern", "**/target/*.jar"));

        assertTrue(result.startsWith("没有匹配的文件: **/target/*.jar"), result);
        assertTrue(result.contains("默认跳过 target"), result);
        assertTrue(result.contains("include_ignored=true"), result);
        assertTrue(result.contains("list_dir"), result);
    }

    @Test
    void suggestsSimilarDirectoryWhenBasePathDoesNotExist() throws IOException {
        file("pilot-web/frontend/src/App.tsx", 1_000);
        GlobFilesTool tool = new GlobFilesTool(new PathValidator(workspace));

        String result = tool.execute(Map.of("pattern", "**/*.tsx", "path", "pilot-web/src"));

        assertTrue(result.startsWith("ERROR: 不是目录: pilot-web/src"), result);
        assertTrue(result.contains("候选相似路径:"), result);
        assertTrue(result.contains("pilot-web/frontend/src"), result);
    }

    @Test
    void includeIgnoredFindsBuildArtifactsAndGitignoredFilesWhileStillBlockingGitAndSecrets() throws IOException {
        file("src/index.ts", 1_000);
        file("dist/index.d.ts", 2_000);
        file("generated/types.d.ts", 3_000);
        file("node_modules/pkg/types.d.ts", 4_000);
        file(".git/HEAD", 5_000);
        file(".env", 6_000);
        file("private/secret.d.ts", 7_000);
        Files.writeString(workspace.resolve(".gitignore"), "generated/\ndist/\n");
        Files.writeString(workspace.resolve(".pilotignore"), "private/\n");

        GlobFilesTool accelerated = new GlobFilesTool(new PathValidator(workspace));
        GlobFilesTool fallback = new GlobFilesTool(new PathValidator(workspace), false);

        for (GlobFilesTool candidate : List.of(accelerated, fallback)) {
            // 默认 include_ignored=false：跳过 dist / generated / node_modules
            String defaultHits = candidate.execute(Map.of("pattern", "**/*.d.ts"));
            assertEquals("没有匹配的文件: **/*.d.ts", defaultHits);

            // 开启 include_ignored=true：命中 dist / generated / node_modules，仍跳过 .git / .env / .pilotignore
            String included = candidate.execute(Map.of("pattern", "**/*.d.ts", "include_ignored", true));
            assertTrue(included.contains("dist/index.d.ts"), included);
            assertTrue(included.contains("generated/types.d.ts"), included);
            assertTrue(included.contains("node_modules/pkg/types.d.ts"), included);
            assertFalse(included.contains("private/secret.d.ts"),
                "include_ignored=true 仍必须遵守 .pilotignore: " + included);

            String allFiles = candidate.execute(Map.of("pattern", "**/*", "include_ignored", true));
            assertFalse(allFiles.contains(".git/HEAD"), "include_ignored=true 仍必须跳过 .git 内部文件: " + allFiles);
            assertFalse(allFiles.contains(".env"), "include_ignored=true 仍必须执行 SensitiveFileGuard: " + allFiles);
            assertFalse(allFiles.contains("private/secret.d.ts"), allFiles);

            // 显式指定 path=".git" 时同样跳过
            String gitPath = candidate.execute(Map.of("pattern", "**/*", "path", ".git", "include_ignored", true));
            assertEquals("没有匹配的文件: **/*", gitPath);
        }
    }
}
