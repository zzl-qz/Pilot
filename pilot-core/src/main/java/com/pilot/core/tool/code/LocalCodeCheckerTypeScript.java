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

    /** 构造 tsc 类型检查计划：优先用项目 node_modules/.bin/tsc，找不到再回退全局 PATH 里的 tsc */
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

    /** 判断这个 TS 工程是否太重不适合在 3 秒写盘内联路径里跑 tsc（曾经超时、带 references 或文件超过 60 个） */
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

    /** 检查工程根 tsconfig.json 是否声明了非空 references 数组（典型 Vite/Monorepo solution 写法） */
    static boolean hasProjectReferences(Path projectDir) {
        Path tsconfig = projectDir.resolve("tsconfig.json");
        if (!Files.isRegularFile(tsconfig)) {
            return false;
        }

        // 用宽松 JSONC 解析 tsconfig，防止注释或尾逗号导致误判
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
        // solution 工程优先挑只包含当前修改文件的子 tsconfig 跑 -p，比整仓 tsc -b 快得多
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

    /** 解析根 tsconfig.json 中实际存在且仍在工程目录内的全部子 tsconfig 路径 */
    private static List<Path> resolveExistingTsReferences(Path projectDir) {
        Path tsconfig = projectDir.resolve("tsconfig.json");
        if (!Files.isRegularFile(tsconfig)) {
            return List.of();
        }

        // 读取 references 数组并逐条解析到磁盘上真实存在的配置文件
        try {
            if (Files.size(tsconfig) > LocalCodeCheckerSyntax.MAX_JSON_CHECK_BYTES) {
                return List.of();
            }
            JsonNode root = LocalCodeCheckerSyntax.lenientJsonc().readTree(Files.readString(tsconfig));
            JsonNode references = root == null ? null : root.path("references");
            if (references == null || !references.isArray() || references.isEmpty()) return List.of();
            return collectExistingReferences(projectDir, references);
        } catch (IOException | RuntimeException ignored) {
            return List.of();
        }
    }

    /** 把 references 里的目录或文件路径转成真实存在的子 tsconfig 文件，拦截跳出 projectDir 的路径 */
    private static List<Path> collectExistingReferences(Path projectDir, JsonNode references) {
        List<Path> existing = new ArrayList<>();
        for (JsonNode ref : references) {
            String rawPath = ref.path("path").asString("").strip();
            if (rawPath.isEmpty()) continue;
            Path candidate = projectDir.resolve(rawPath).normalize();
            if (Files.isDirectory(candidate)) candidate = candidate.resolve("tsconfig.json");
            if (Files.isRegularFile(candidate) && candidate.startsWith(projectDir)) existing.add(candidate);
        }
        return existing;
    }

    /** 从多个子 tsconfig 中选出覆盖目标文件的那个；都没精确命中时优先回退 tsconfig.app.json */
    private static Path selectReferencedTsConfig(Path projectDir, List<Path> refs, Path target) {
        if (refs.size() == 1) {
            return refs.getFirst();
        }
        if (target == null || !target.startsWith(projectDir)) {
            return null;
        }

        // 先按各子配置的 exclude/files/include 精确匹配目标文件
        String relTarget = projectDir.relativize(target).toString().replace('\\', '/');
        for (Path refConfig : refs) {
            if (tsConfigIncludesTarget(projectDir, refConfig, relTarget)) {
                return refConfig;
            }
        }

        // 兜底优先选名字里带 app 的业务代码配置（如 tsconfig.app.json），避开只管配置文件的 tsconfig.node.json
        for (Path refConfig : refs) {
            String name = refConfig.getFileName().toString().toLowerCase(Locale.ROOT);
            if (name.contains("app")) {
                return refConfig;
            }
        }
        return null;
    }

    /** 判断某个子 tsconfig 的 exclude/files/include 规则是否覆盖目标文件 */
    private static boolean tsConfigIncludesTarget(Path projectDir, Path refConfig, String relTarget) {
        try {
            if (Files.size(refConfig) > LocalCodeCheckerSyntax.MAX_JSON_CHECK_BYTES) {
                return false;
            }
            JsonNode root = LocalCodeCheckerSyntax.lenientJsonc().readTree(Files.readString(refConfig));
            if (root == null || !root.isObject()) {
                return false;
            }

            // 规则相对子配置文件所在目录生效：命中 exclude 立即排除，再依次核对 files 和 include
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

    /** 轻量匹配 tsconfig 的 include/exclude/files 路径数组（支持目录前缀与通配符前缀） */
    private static boolean matchesTsPatternList(JsonNode array, String relTarget) {
        if (array == null || !array.isArray()) {
            return false;
        }

        // 统一去掉 ./ 前缀和反斜杠，按精确路径、目录前缀或 '*' 之前的前缀做快速判定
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
            if (globIdx < 0) continue;
            String prefix = raw.substring(0, globIdx);
            if (prefix.isEmpty() || cleanTarget.startsWith(prefix)) return true;
        }
        return false;
    }

    /** 有界统计 TS 源码文件数，一超过 60 个立刻 TERMINATE 提前退出遍历，避免扫描大仓库卡顿 */
    private static boolean exceedsInlineFileLimit(Path projectDir) {
        // 跳过 node_modules/dist/隐藏目录，深度封顶 10 层，凑够 61 个 TS 文件马上停
        int[] count = {0};
        try {
            Files.walkFileTree(projectDir, Set.of(), INLINE_TS_MAX_SCAN_DEPTH, new SimpleFileVisitor<Path>() {
                @Override
                public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) {
                    if (dir.equals(projectDir) || dir.getFileName() == null) return FileVisitResult.CONTINUE;
                    String name = dir.getFileName().toString();
                    if (LocalCodeCheckerPlanResolver.SKIPPED_DIRS.contains(name) || name.startsWith(".")) {
                        return FileVisitResult.SKIP_SUBTREE;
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
