package com.pilot.core.tool.code;

import java.io.IOException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Predicate;

import com.pilot.core.tool.code.LocalCodeChecker.CheckPlan;
import com.pilot.core.tool.code.LocalCodeChecker.Kind;

import tools.jackson.databind.JsonNode;

/**
 * TypeScript 检查计划与内联熔断器：解析 solution tsconfig 引用、匹配目标子配置并拦截必然超时的内联 tsc
 */
class LocalCodeCheckerTypeScript {

    private static final int INLINE_TS_MAX_SOURCE_FILES = 60; // 内联 3s 路径允许的最大 TS 源码文件数
    private static final int INLINE_TS_MAX_SCAN_DEPTH = 10; // 统计 TS 源码文件数时的最大目录遍历深度

    private final Path workspace; // 工作区根目录
    private final Predicate<String> installed; // 全局可执行文件存在性探测函数
    private final boolean customRunner; // 是否注入了自定义测试执行器
    private final Set<Path> timedOutInlineProjects = ConcurrentHashMap.newKeySet(); // 已发生内联超时的 TS 工程目录集合

    LocalCodeCheckerTypeScript(Path workspace, Predicate<String> installed, boolean customRunner) {
        this.workspace = workspace;
        this.installed = installed;
        this.customRunner = customRunner;
    }

    CheckPlan buildPlan(Path projectDir, Path target) {
        List<String> args = typeScriptArgs(projectDir, target);
        Path localBin = NodeBinaries.find(projectDir, workspace, "tsc");
        if (localBin != null) {
            List<String> cmd = LocalCodeCheckerProcess.buildExecutableCommand(localBin, args);
            return new CheckPlan(Kind.TYPESCRIPT, "tsc", projectDir, cmd, LocalCodeCheckerProcess.FAST_TIMEOUT_SECONDS);
        }
        if (installed.test("tsc")) {
            List<String> cmd = LocalCodeCheckerProcess.buildPathCommand("tsc", args, customRunner);
            return new CheckPlan(Kind.TYPESCRIPT, "tsc", projectDir, cmd, LocalCodeCheckerProcess.FAST_TIMEOUT_SECONDS);
        }
        return null;
    }

    boolean isTooHeavyForInline(Path tsDir) {
        Path key = tsDir.toAbsolutePath().normalize();
        if (timedOutInlineProjects.contains(key)) {
            return true;
        }
        // 带 references 的 solution tsconfig 或源码文件数较大的 TS 工程冷启动必然超过内联预算，交由热 LSP 或显式诊断处理
        return hasProjectReferences(tsDir) || exceedsInlineFileLimit(tsDir);
    }

    void markInlineTimedOut(Path projectDir) {
        if (projectDir != null) {
            timedOutInlineProjects.add(projectDir.toAbsolutePath().normalize());
        }
    }

    static boolean isTypeScriptFile(Path file) {
        if (file == null || file.getFileName() == null) {
            return false;
        }
        String lower = file.getFileName().toString().toLowerCase(Locale.ROOT);
        return lower.endsWith(".ts") || lower.endsWith(".tsx") || lower.endsWith(".mts") || lower.endsWith(".cts");
    }

    static boolean hasProjectReferences(Path projectDir) {
        Path tsconfig = projectDir.resolve("tsconfig.json");
        if (!Files.isRegularFile(tsconfig)) {
            return false;
        }
        try {
            if (Files.size(tsconfig) > LocalCodeCheckerSyntax.MAX_JSON_CHECK_BYTES) {
                return false;
            }
            JsonNode root = LocalCodeCheckerSyntax.lenientJsonc().readTree(Files.readString(tsconfig));
            JsonNode references = root == null ? null : root.path("references");
            return references != null && references.isArray() && !references.isEmpty();
        } catch (IOException | RuntimeException ignored) {
            return false;
        }
    }

    /**
     * 含非空 references 的 solution tsconfig 优先定位覆盖目标文件的子配置走 -p；未命中具体子配置时回退 -b --noEmit
     */
    private static List<String> typeScriptArgs(Path projectDir, Path target) {
        List<Path> refs = resolveExistingTsReferences(projectDir);
        if (!refs.isEmpty()) {
            Path matched = selectReferencedTsConfig(projectDir, refs, target);
            if (matched != null) {
                String refArg = projectDir.relativize(matched).toString().replace('\\', '/');
                return List.of("-p", refArg, "--noEmit", "--pretty", "false");
            }
            return List.of("-b", "--noEmit", "--pretty", "false");
        }
        if (hasProjectReferences(projectDir)) {
            return List.of("-b", "--noEmit", "--pretty", "false");
        }
        return List.of("--noEmit", "--pretty", "false");
    }

    private static List<Path> resolveExistingTsReferences(Path projectDir) {
        Path tsconfig = projectDir.resolve("tsconfig.json");
        if (!Files.isRegularFile(tsconfig)) {
            return List.of();
        }
        try {
            if (Files.size(tsconfig) > LocalCodeCheckerSyntax.MAX_JSON_CHECK_BYTES) {
                return List.of();
            }
            JsonNode root = LocalCodeCheckerSyntax.lenientJsonc().readTree(Files.readString(tsconfig));
            JsonNode references = root == null ? null : root.path("references");
            if (references == null || !references.isArray() || references.isEmpty()) {
                return List.of();
            }
            List<Path> existing = new ArrayList<>();
            for (JsonNode ref : references) {
                String rawPath = ref.path("path").asString("").strip();
                if (rawPath.isEmpty()) {
                    continue;
                }
                Path candidate = projectDir.resolve(rawPath).normalize();
                if (Files.isDirectory(candidate)) {
                    candidate = candidate.resolve("tsconfig.json");
                }
                if (Files.isRegularFile(candidate) && candidate.startsWith(projectDir)) {
                    existing.add(candidate);
                }
            }
            return existing;
        } catch (IOException | RuntimeException ignored) {
            return List.of();
        }
    }

    private static Path selectReferencedTsConfig(Path projectDir, List<Path> refs, Path target) {
        if (refs.size() == 1) {
            return refs.getFirst();
        }
        if (target == null || !target.startsWith(projectDir)) {
            return null;
        }
        String relTarget = projectDir.relativize(target).toString().replace('\\', '/');
        for (Path refConfig : refs) {
            if (tsConfigIncludesTarget(projectDir, refConfig, relTarget)) {
                return refConfig;
            }
        }
        for (Path refConfig : refs) {
            String name = refConfig.getFileName().toString().toLowerCase(Locale.ROOT);
            if (name.contains("app")) {
                return refConfig;
            }
        }
        return null;
    }

    private static boolean tsConfigIncludesTarget(Path projectDir, Path refConfig, String relTarget) {
        try {
            if (Files.size(refConfig) > LocalCodeCheckerSyntax.MAX_JSON_CHECK_BYTES) {
                return false;
            }
            JsonNode root = LocalCodeCheckerSyntax.lenientJsonc().readTree(Files.readString(refConfig));
            if (root == null || !root.isObject()) {
                return false;
            }
            Path baseDir = refConfig.getParent() == null ? projectDir : refConfig.getParent();
            String relFromConfig = baseDir.relativize(projectDir.resolve(relTarget)).toString().replace('\\', '/');
            if (matchesTsPatternList(root.path("exclude"), relFromConfig)) {
                return false;
            }
            JsonNode files = root.path("files");
            if (files.isArray() && !files.isEmpty() && matchesTsPatternList(files, relFromConfig)) {
                return true;
            }
            JsonNode include = root.path("include");
            if (include.isArray() && !include.isEmpty()) {
                return matchesTsPatternList(include, relFromConfig);
            }
            return false;
        } catch (IOException | RuntimeException ignored) {
            return false;
        }
    }

    private static boolean matchesTsPatternList(JsonNode array, String relTarget) {
        if (array == null || !array.isArray()) {
            return false;
        }
        String cleanTarget = relTarget.startsWith("./") ? relTarget.substring(2) : relTarget;
        for (JsonNode item : array) {
            String raw = item.asString("").strip().replace('\\', '/');
            if (raw.startsWith("./")) {
                raw = raw.substring(2);
            }
            if (raw.isEmpty()) {
                continue;
            }
            if (cleanTarget.equals(raw) || cleanTarget.startsWith(raw + "/")) {
                return true;
            }
            int globIdx = raw.indexOf('*');
            if (globIdx >= 0) {
                String prefix = raw.substring(0, globIdx);
                if (prefix.isEmpty() || cleanTarget.startsWith(prefix)) {
                    return true;
                }
            }
        }
        return false;
    }

    private static boolean exceedsInlineFileLimit(Path projectDir) {
        int[] count = {0};
        try {
            Files.walkFileTree(projectDir, Set.of(), INLINE_TS_MAX_SCAN_DEPTH, new SimpleFileVisitor<Path>() {
                @Override
                public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) {
                    if (!dir.equals(projectDir) && dir.getFileName() != null) {
                        String name = dir.getFileName().toString();
                        if (LocalCodeCheckerPlanResolver.SKIPPED_DIRS.contains(name) || name.startsWith(".")) {
                            return FileVisitResult.SKIP_SUBTREE;
                        }
                    }
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) {
                    if (isTypeScriptFile(file) && ++count[0] > INLINE_TS_MAX_SOURCE_FILES) {
                        return FileVisitResult.TERMINATE;
                    }
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult visitFileFailed(Path file, IOException exc) {
                    return FileVisitResult.CONTINUE;
                }
            });
        } catch (IOException ignored) {
            return false;
        }
        return count[0] > INLINE_TS_MAX_SOURCE_FILES;
    }
}
