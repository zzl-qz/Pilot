package com.pilot.core.tool.file;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.pilot.core.workspace.PathValidator;

class SearchToolTest {
    @TempDir
    Path workspace;

    private SearchTool tool;

    @BeforeEach
    void setUp() throws IOException {
        tool = new SearchTool(new PathValidator(workspace));
        Files.writeString(workspace.resolve("a.txt"), "alpha\nbeta alpha\n");
        Files.createDirectories(workspace.resolve("src"));
        Files.writeString(workspace.resolve("src/App.java"), "class App {\n  String name = \"alpha\";\n}\n");
        Files.createDirectories(workspace.resolve("target"));
        Files.writeString(workspace.resolve("target/Generated.java"), "alpha\n");
    }

    @Test
    void returnsMatchesWithPathAndLineNumber() {
        String result = tool.execute(Map.of("pattern", "alpha"));

        assertTrue(result.contains("a.txt:1: alpha"), result);
        assertTrue(result.contains("a.txt:2: beta alpha"), result);
        assertTrue(result.contains("src/App.java:2:"), result);
    }

    @Test
    void skipsBuildDirectories() {
        String result = tool.execute(Map.of("pattern", "alpha"));

        assertFalse(result.contains("target/"), result);
    }

    @Test
    void scopesSearchToPath() {
        String result = tool.execute(Map.of("pattern", "alpha", "path", "src"));

        assertTrue(result.contains("src/App.java:2:"), result);
        assertFalse(result.contains("a.txt"), result);
    }

    @Test
    void globRestrictsSearchToMatchingFiles() throws IOException {
        Files.writeString(workspace.resolve("src/Other.txt"), "alpha in text file\\n");

        String result = tool.execute(Map.of("pattern", "alpha", "glob", "*.java"));

        assertTrue(result.contains("src/App.java:2:"), result);
        assertFalse(result.contains("a.txt"), result);
        assertFalse(result.contains("Other.txt"), result);
    }

    @Test
    void searchesLargeFilesWithRipgrepAndSkipsThemInTheFallback() throws IOException {
        StringBuilder body = new StringBuilder();
        body.append("x".repeat(1024 * 1024 + 5)).append('\n').append("large-marker\n");
        Files.writeString(workspace.resolve("large.txt"), body.toString());

        String result = tool.execute(Map.of("pattern", "large-marker"));

        if (ripgrepAvailable()) {
            assertTrue(result.contains("large.txt:2: large-marker"), result);
        } else {
            assertTrue(result.startsWith("未找到匹配项"), result);
        }
    }

    @Test
    void patternStartingWithDashIsStillAPattern() throws IOException {
        Files.writeString(workspace.resolve("flags.txt"), "keep\n-flag\n");

        String result = tool.execute(Map.of("pattern", "-flag"));

        assertTrue(result.contains("flags.txt:2: -flag"), result);
    }

    private static boolean ripgrepAvailable() {
        try {
            Process process = new ProcessBuilder("rg", "--version").redirectErrorStream(true).start();
            return process.waitFor() == 0;
        } catch (IOException | InterruptedException e) {
            if (e instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
            return false;
        }
    }

    @Test
    void reportsNoMatch() {
        String result = tool.execute(Map.of("pattern", "not-there-anywhere"));

        assertTrue(result.startsWith("未找到匹配项"), result);
    }

    @Test
    void fallsBackToLiteralSearchOnInvalidRegexAndSupportsFixedStrings() throws IOException {
        Files.writeString(workspace.resolve("code.txt"), "val x = [unclosed;\nMap<String, Object> m = foo({bar});\n");
        SearchTool fallback = new SearchTool(new PathValidator(workspace), false);

        for (SearchTool candidate : List.of(tool, fallback)) {
            String autoLiteral = candidate.execute(Map.of("pattern", "[unclosed"));
            assertTrue(autoLiteral.startsWith("[提示：正则语法无效（"), autoLiteral);
            assertTrue(autoLiteral.contains("已自动降级为字面量搜索]"), autoLiteral);
            assertTrue(autoLiteral.contains("code.txt:1: val x = [unclosed;"), autoLiteral);

            String braceAuto = candidate.execute(Map.of("pattern", "foo({bar})"));
            assertTrue(braceAuto.contains("code.txt:2:"), braceAuto);

            String explicitFixed = candidate.execute(Map.of("pattern", "foo({bar})", "fixed_strings", true));
            assertFalse(explicitFixed.contains("已自动降级为字面量搜索"), explicitFixed);
            assertTrue(explicitFixed.contains("code.txt:2:"), explicitFixed);
        }
    }

    @Test
    void degradesSpringRouteAndUnclosedGroupRegexToLiteralWithReasonOnFirstLine() throws IOException {
        Files.writeString(workspace.resolve("Routes.java"),
            "@GetMapping(\"/{id}/messages\")\nString fetch(String id) {\n  return call(foo(bar);\n}\n");
        SearchTool fallback = new SearchTool(new PathValidator(workspace), false);

        for (SearchTool candidate : List.of(tool, fallback)) {
            String springRoute = candidate.execute(Map.of("pattern", "/{id}/messages"));
            String firstLine = springRoute.lines().findFirst().orElse("");
            assertFalse(springRoute.startsWith("ERROR:"), springRoute);
            assertTrue(firstLine.startsWith("[提示：正则语法无效（") && firstLine.contains("Illegal repetition")
                && firstLine.endsWith("），已自动降级为字面量搜索]"), firstLine);
            assertTrue(springRoute.contains("Routes.java:1:"), springRoute);

            String unclosedGroup = candidate.execute(Map.of("pattern", "call(foo(bar)"));
            String groupHeader = unclosedGroup.lines().findFirst().orElse("");
            assertFalse(unclosedGroup.startsWith("ERROR:"), unclosedGroup);
            assertTrue(groupHeader.startsWith("[提示：正则语法无效（") && groupHeader.contains("Unclosed group")
                && groupHeader.endsWith("），已自动降级为字面量搜索]"), groupHeader);
            assertTrue(unclosedGroup.contains("Routes.java:3:"), unclosedGroup);

            String filesOnlyRoute = candidate.execute(Map.of("pattern", "/{id}/messages", "files_only", true));
            assertTrue(filesOnlyRoute.startsWith("[提示：正则语法无效（") && filesOnlyRoute.contains("Routes.java (1 处匹配)"),
                filesOnlyRoute);

            String caseInsensitiveRoute =
                candidate.execute(Map.of("pattern", "/{ID}/MESSAGES", "case_insensitive", true));
            assertTrue(
                caseInsensitiveRoute.startsWith("[提示：正则语法无效（") && caseInsensitiveRoute.contains("Routes.java:1:"),
                caseInsensitiveRoute);

            String missingRoute = candidate.execute(Map.of("pattern", "/{missing}/endpoint"));
            assertFalse(missingRoute.startsWith("ERROR:"), missingRoute);
            assertTrue(missingRoute.startsWith("[提示：正则语法无效（") && missingRoute.contains("未找到匹配项"), missingRoute);
        }
    }

    @Test
    void suggestsSimilarWorkspacePathWhenSearchPathIsMissing() throws IOException {
        Path configDir = Files.createDirectories(workspace.resolve("mod-a/src/main/java/config"));
        Files.writeString(configDir.resolve("GatewayOptions.java"), "class GatewayOptions {}\n");
        String result = tool
            .execute(Map.of("pattern", "GatewayOptions", "path", "mod-a/src/main/java/runtime/GatewayOptions.java"));
        assertTrue(result.startsWith("ERROR: 路径不存在"), result);
        assertTrue(result.contains("候选相似路径:"), result);
        assertTrue(result.contains("mod-a/src/main/java/config/GatewayOptions.java"), result);
    }

    @Test
    void rejectsPathOutsideWorkspace() {
        String result = tool.execute(Map.of("pattern", "alpha", "path", "../.."));

        assertTrue(result.startsWith("ERROR: 路径超出工作区"), result);
    }

    @Test
    void filesOnlyReturnsFileCountsInBothRipgrepAndFallback() throws IOException {
        Files.writeString(workspace.resolve("many.txt"), "alpha 1\nalpha 2\nalpha 3\n");
        SearchTool fallback = new SearchTool(new PathValidator(workspace), false);

        for (SearchTool candidate : List.of(tool, fallback)) {
            String result = candidate.execute(Map.of("pattern", "alpha", "files_only", true));
            assertTrue(result.contains("many.txt (3 处匹配)"), result);
            assertTrue(result.contains("a.txt (2 处匹配)"), result);
            assertTrue(result.contains("src/App.java (1 处匹配)"), result);
            assertFalse(result.contains("beta alpha"), "files_only 不应倾倒正文行: " + result);
            assertTrue(result.indexOf("many.txt") < result.indexOf("a.txt"), "应按匹配数降序排列: " + result);
        }
    }

    @Test
    void contextLinesIncludesSurroundingLinesAndHandlesDashedFilenames() throws IOException {
        Files.writeString(workspace.resolve("2026-11-20-log.txt"),
            "line1\nline2\ntarget-alpha\nline4\nline5\nline6\nline7\ntarget-alpha-2\nline9\n");
        SearchTool fallback = new SearchTool(new PathValidator(workspace), false);

        for (SearchTool candidate : List.of(tool, fallback)) {
            String result =
                candidate.execute(Map.of("pattern", "target-alpha", "path", "2026-11-20-log.txt", "context_lines", 1));
            assertTrue(result.contains("2026-11-20-log.txt-2- line2"), result);
            assertTrue(result.contains("2026-11-20-log.txt:3: target-alpha"), result);
            assertTrue(result.contains("2026-11-20-log.txt-4- line4"), result);
            assertTrue(result.contains("--"), "非连续块之间应有分隔符: " + result);
            assertTrue(result.contains("2026-11-20-log.txt:8: target-alpha-2"), result);
            assertTrue(result.contains("2026-11-20-log.txt-9- line9"), result);
        }
    }

    @Test
    void fallbackSupportsDoubleStarGlobAndGitignore() throws IOException {
        Files.createDirectories(workspace.resolve("src/sub"));
        Files.writeString(workspace.resolve("src/sub/Deep.java"), "needle-token\n");
        Files.createDirectories(workspace.resolve("generated"));
        Files.writeString(workspace.resolve("generated/Skip.java"), "needle-token\n");
        Files.writeString(workspace.resolve(".gitignore"), "generated/\n");

        SearchTool fallback = new SearchTool(new PathValidator(workspace), false);
        String result = fallback.execute(Map.of("pattern", "needle-token", "glob", "src/**/*.java"));
        assertTrue(result.contains("src/sub/Deep.java:1: needle-token"), result);
        assertFalse(result.contains("generated/Skip.java"), result);
        assertTrue(SearchTool.matchesGlob("src/App.java", "src/**/*.java"));
        assertTrue(SearchTool.matchesGlob("src/a/b/App.ts", "src/**/*.{ts,tsx}"));
    }

    @Test
    void rejectsInvalidOptionalParameters() {
        assertTrue(tool.execute(Map.of("pattern", "alpha", "files_only", "maybe")).startsWith("ERROR:"));
        assertTrue(tool.execute(Map.of("pattern", "alpha", "context_lines", -1)).startsWith("ERROR:"));
        assertTrue(tool.execute(Map.of("pattern", "alpha", "context_lines", "abc")).startsWith("ERROR:"));
    }

    @Test
    void skipsSensitiveEnvAndKeyFilesInBothRipgrepAndFallback() throws IOException {
        Files.writeString(workspace.resolve(".env"), "TOP_SECRET_CREDENTIAL=sk-test-99999\n");
        Files.writeString(workspace.resolve("visible.txt"), "TOP_SECRET_CREDENTIAL=docs-only\n");
        SearchTool fallback = new SearchTool(new PathValidator(workspace), false);

        for (SearchTool candidate : List.of(tool, fallback)) {
            String result = candidate.execute(Map.of("pattern", "TOP_SECRET_CREDENTIAL"));
            assertTrue(result.contains("visible.txt"), result);
            assertFalse(result.contains(".env"), "敏感凭据文件不得通过 search_grep 泄漏内容: " + result);
            assertFalse(result.contains("sk-test-99999"), result);
        }
    }

    @Test
    void skipsPilotCursorAndAiexcludeFilesInRipgrepFallbackAndFilesOnly() throws IOException {
        Files.createDirectories(workspace.resolve("vault"));
        Files.writeString(workspace.resolve("vault/secret-plan.txt"), "NEEDLE_SECRET_999\n");
        Files.writeString(workspace.resolve("cursor-secret.txt"), "NEEDLE_SECRET_999\n");
        Files.writeString(workspace.resolve("ai-excluded.txt"), "NEEDLE_SECRET_999\n");
        Files.writeString(workspace.resolve(".env"), "NEEDLE_SECRET_999=env-leak\n");
        Files.writeString(workspace.resolve("public.txt"), "NEEDLE_SECRET_999=ok\n");
        Files.writeString(workspace.resolve(".pilotignore"), "vault/\n!.env\n");
        Files.writeString(workspace.resolve(".cursorignore"), "cursor-secret.txt\n");
        Files.writeString(workspace.resolve(".aiexclude"), "ai-excluded.txt\n");

        SearchTool fallback = new SearchTool(new PathValidator(workspace), false);
        for (SearchTool candidate : List.of(tool, fallback)) {
            String content = candidate.execute(Map.of("pattern", "NEEDLE_SECRET_999"));
            assertTrue(content.contains("public.txt"), content);
            assertFalse(content.contains("vault/"), content);
            assertFalse(content.contains("cursor-secret.txt"), content);
            assertFalse(content.contains("ai-excluded.txt"), content);
            assertFalse(content.contains(".env"), content);

            String filesOnly = candidate.execute(Map.of("pattern", "NEEDLE_SECRET_999", "files_only", true));
            assertTrue(filesOnly.contains("public.txt (1 处匹配)"), filesOnly);
            assertFalse(filesOnly.contains("vault/"), filesOnly);
            assertFalse(filesOnly.contains(".env"), filesOnly);

            String direct = candidate.execute(Map.of("pattern", "NEEDLE_SECRET_999", "path", "vault/secret-plan.txt"));
            assertTrue(direct.startsWith("未找到匹配项"), direct);
        }
    }

    @Test
    void capsOversizedContentOutputAndReportsOmittedFileDistribution() throws IOException {
        String longPayload = "MATCH_TOKEN " + "x".repeat(220) + "\n";
        Files.writeString(workspace.resolve("Alpha.java"), longPayload.repeat(40));
        Files.writeString(workspace.resolve("Beta.java"), longPayload.repeat(40));

        SearchTool fallback = new SearchTool(new PathValidator(workspace), false);
        for (SearchTool candidate : List.of(tool, fallback)) {
            String result = candidate.execute(Map.of("pattern", "MATCH_TOKEN"));
            assertTrue(result.length() < SearchTool.MAX_CONTENT_CHARS + 600, "输出应严格受字符护栏约束，实际长度=" + result.length());
            assertTrue(result.contains("字符上限截断"), result);
            assertTrue(result.contains("其余主要分布："), result);
            assertTrue(result.contains("files_only=true"), result);
        }
    }

    @Test
    void includeIgnoredSearchesBuildDirsAndGitignoredFilesWhileStillBlockingGitAndSecrets() throws IOException {
        Files.createDirectories(workspace.resolve("dist"));
        Files.writeString(workspace.resolve("dist/types.d.ts"), "export interface IgnoredMarker { id: string; }\n");
        Files.createDirectories(workspace.resolve("generated"));
        Files.writeString(workspace.resolve("generated/schema.ts"), "export const IgnoredMarker = 1;\n");
        Files.createDirectories(workspace.resolve(".git"));
        Files.writeString(workspace.resolve(".git/config"), "# IgnoredMarker inside git internals\n");
        Files.writeString(workspace.resolve(".gitignore"), "generated/\ndist/\n");
        Files.writeString(workspace.resolve(".env"), "SECRET=IgnoredMarker-secret\n");
        Files.createDirectories(workspace.resolve("vault"));
        Files.writeString(workspace.resolve("vault/hidden.txt"), "IgnoredMarker-pilotignore\n");
        Files.writeString(workspace.resolve(".pilotignore"), "vault/\n");

        SearchTool fallback = new SearchTool(new PathValidator(workspace), false);
        for (SearchTool candidate : List.of(tool, fallback)) {
            // 默认 include_ignored=false：跳过 dist/target/.gitignore
            String defaultSearch = candidate.execute(Map.of("pattern", "IgnoredMarker"));
            assertTrue(defaultSearch.startsWith("未找到匹配项"), defaultSearch);

            // 开启 include_ignored=true：命中 dist 与 .gitignore 目录，但绝不泄露 .git、.env 或 .pilotignore
            String included = candidate.execute(Map.of("pattern", "IgnoredMarker", "include_ignored", true));
            assertTrue(included.contains("dist/types.d.ts:1:"), included);
            assertTrue(included.contains("generated/schema.ts:1:"), included);
            assertFalse(included.contains(".git"), "include_ignored=true 仍必须跳过 .git 内部文件: " + included);
            assertFalse(included.contains(".env"), "include_ignored=true 仍必须执行 SensitiveFileGuard: " + included);
            assertFalse(included.contains("vault/"), "include_ignored=true 仍必须遵守 .pilotignore: " + included);

            // files_only=true + include_ignored=true 同样生效并保持安全边界
            String filesOnly =
                candidate.execute(Map.of("pattern", "IgnoredMarker", "files_only", true, "include_ignored", true));
            assertTrue(filesOnly.contains("dist/types.d.ts (1 处匹配)"), filesOnly);
            assertTrue(filesOnly.contains("generated/schema.ts (1 处匹配)"), filesOnly);
            assertFalse(filesOnly.contains(".git") || filesOnly.contains(".env") || filesOnly.contains("vault/"),
                filesOnly);

            // 显式传 path=".git" 或 ".git/config" 同样不得泄露 .git 内部内容
            String directGit =
                candidate.execute(Map.of("pattern", "IgnoredMarker", "path", ".git", "include_ignored", true));
            assertTrue(directGit.startsWith("未找到匹配项"), directGit);
            String directGitFile =
                candidate.execute(Map.of("pattern", "IgnoredMarker", "path", ".git/config", "include_ignored", true));
            assertTrue(directGitFile.startsWith("未找到匹配项"), directGitFile);
        }

        // 非法布尔值返回清晰错误
        assertTrue(tool.execute(Map.of("pattern", "alpha", "include_ignored", "yes")).startsWith("ERROR:"));
    }

    @Test
    void parsesWindowsDriveLetterRipgrepLinesWithoutSplittingOnDriveColon() {
        SearchTool.ParsedRgLine plain =
            SearchTool.parseRipgrepLine(null, true, "C:\\foo:12:bar", false, new HashMap<>());
        assertNotNull(plain);
        assertEquals("C:\\foo", plain.getFile());
        assertEquals("12", plain.getLineNumber());
        assertEquals("bar", plain.getContent());
        assertFalse(plain.isContext());

        SearchTool.ParsedRgLine nested =
            SearchTool.parseRipgrepLine(null, true, "D:\\repo\\src\\App.java:45:key: value", false, new HashMap<>());
        assertNotNull(nested);
        assertEquals("D:\\repo\\src\\App.java", nested.getFile());
        assertEquals("45", nested.getLineNumber());
        assertEquals("key: value", nested.getContent());

        SearchTool.ParsedRgLine ctx = SearchTool.parseRipgrepLine(Path.of("2026-11-20.md"), false,
            "C:\\repo\\2026-11-20.md-18-context line", true, new HashMap<>());
        assertNotNull(ctx);
        assertEquals("C:\\repo\\2026-11-20.md", ctx.getFile());
        assertEquals("18", ctx.getLineNumber());
        assertEquals("context line", ctx.getContent());
        assertTrue(ctx.isContext());
    }

    @Test
    void respectsNestedMonorepoSubdirectoryGitignoreAndCaseInsensitiveFlag() throws IOException {
        Files.createDirectories(workspace.resolve("apps/web/generated"));
        Files.createDirectories(workspace.resolve("apps/web/src"));
        Files.writeString(workspace.resolve("apps/web/.gitignore"), "generated/\n*.gen.ts\n");
        Files.writeString(workspace.resolve("apps/web/generated/Bundle.ts"), "export const TokenMarker = 1;\n");
        Files.writeString(workspace.resolve("apps/web/src/schema.gen.ts"), "export const TokenMarker = 2;\n");
        Files.writeString(workspace.resolve("apps/web/src/App.ts"), "export const TokenMarker = 3;\n");
        Files.writeString(workspace.resolve("apps/web/src/CaseCheck.ts"), "const val = FooBar({baz});\n");

        // Monorepo 子目录 .gitignore（即便根目录没有任何 .gitignore）在 Java 兜底路径与正常路径均生效
        SearchTool fallback = new SearchTool(new PathValidator(workspace), false);
        for (SearchTool candidate : List.of(tool, fallback)) {
            String res = candidate.execute(Map.of("pattern", "TokenMarker"));
            assertTrue(res.contains("apps/web/src/App.ts:1:"), res);
            assertFalse(res.contains("generated/Bundle.ts"), "子目录 .gitignore 应忽略 generated/: " + res);
            assertFalse(res.contains("schema.gen.ts"), "子目录 .gitignore 应忽略 *.gen.ts: " + res);

            // case_insensitive=true 同时支持正则与 fixed_strings=true
            String sensitiveMiss = candidate.execute(Map.of("pattern", "foobar({baz})", "fixed_strings", true));
            assertTrue(sensitiveMiss.startsWith("未找到匹配项"), sensitiveMiss);

            String insensitiveFixed =
                candidate.execute(Map.of("pattern", "foobar({baz})", "fixed_strings", true, "case_insensitive", true));
            assertTrue(insensitiveFixed.contains("apps/web/src/CaseCheck.ts:1:"), insensitiveFixed);

            String insensitiveFilesOnly =
                candidate.execute(Map.of("pattern", "tokenmarker", "files_only", true, "case_insensitive", true));
            assertTrue(insensitiveFilesOnly.contains("apps/web/src/App.ts (1 处匹配)"), insensitiveFilesOnly);
        }
    }
}
