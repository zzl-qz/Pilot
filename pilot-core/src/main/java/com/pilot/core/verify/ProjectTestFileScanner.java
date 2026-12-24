package com.pilot.core.verify;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;
import java.util.stream.Stream;

import com.pilot.core.quality.VerificationCheck;
import com.pilot.kit.wire.Jsons;
import lombok.extern.slf4j.Slf4j;

/**
 * 项目测试文件与清单内容扫描辅助：隔离各语言测试文件判定与受限深度目录遍历逻辑
 */
@Slf4j
final class ProjectTestFileScanner {

    private static final int MAX_SCAN_DEPTH = 16; // 测试文件目录遍历最大深度
    static final Set<String> IGNORED_DIRS = Set.of(
            ".git", "node_modules", "target", "build", "dist", "out", ".idea",
            ".gradle", ".venv", "venv", "__pycache__", ".pilot"); // 目录扫描跳过的构建与缓存目录
    private static final Set<String> DOMAIN_STOP_WORDS = Set.of(
            "src", "main", "test", "tests", "app", "apps", "web", "api", "index", "utils", "util",
            "common", "shared", "components", "pages", "hooks", "types", "lib", "libs", "packages", "services",
            "java", "scripts", "spec", "dist", "build"); // 提取改动域关键词时过滤的通用路径词

    private ProjectTestFileScanner() {
    }

    /** 检查 Cargo.toml 是否声明了 [workspace] 段，用于区分多 crate 工作空间根 */
    static boolean hasCargoWorkspaceSection(Path cargoToml) {
        if (!Files.isRegularFile(cargoToml)) return false;
        try {
            return Files.readString(cargoToml, StandardCharsets.UTF_8).lines()
                    .map(String::strip)
                    .anyMatch(s -> "[workspace]".equals(s) || s.startsWith("[workspace.") || s.startsWith("[workspace "));
        } catch (IOException e) {
            log.debug("读取 Cargo.toml 失败 ({}): {}", cargoToml, e.getMessage());
            return false;
        }
    }

    /** 扫描目录下是否存在 pytest 惯例命名的 Python 测试文件（test_*.py / *_test.py） */
    static boolean hasPythonTestFiles(Path root) {
        return hasMatchingFiles(root, path -> {
            String name = path.getFileName().toString().toLowerCase(Locale.ROOT);
            return name.endsWith(".py") && (name.startsWith("test_") || name.endsWith("_test.py"));
        });
    }

    /** 判断文件是否符合前端/Node 测试命名惯例（.test. / .spec. / __tests__） */
    static boolean isNodeTestFile(Path path) {
        String norm = path.toString().replace('\\', '/').toLowerCase(Locale.ROOT);
        String name = path.getFileName().toString().toLowerCase(Locale.ROOT);
        return name.contains(".test.") || name.contains(".spec.") || norm.contains("/__tests__/");
    }

    /** 判断文件是否位于 /src/test/ 下且后缀符合 Java/Kotlin/Spock 单测惯例 */
    static boolean isJvmTestFile(Path path) {
        String norm = path.toString().replace('\\', '/');
        String name = path.getFileName().toString();
        boolean inTestDir = norm.contains("/src/test/");
        return inTestDir && (name.endsWith("Test.java") || name.endsWith("Tests.java") || name.endsWith("IT.java")
                || name.endsWith("Test.kt") || name.endsWith("Tests.kt") || name.endsWith("Spec.groovy"));
    }

    /** 判断文件是否为 Rust 集成测试目录 tests/ 下的 .rs 文件 */
    static boolean isRustTestFile(Path path) {
        String norm = path.toString().replace('\\', '/');
        return norm.contains("/tests/") && norm.endsWith(".rs");
    }

    /** 检查根目录直属文件里是否包含 .csproj / .sln / .fsproj 工程清单 */
    static boolean hasDotnetProject(Path root) {
        try (Stream<Path> children = Files.list(root)) {
            return children.filter(Files::isRegularFile).anyMatch(path -> {
                String lower = path.getFileName().toString().toLowerCase(Locale.ROOT);
                return lower.endsWith(".csproj") || lower.endsWith(".sln") || lower.endsWith(".fsproj");
            });
        } catch (IOException e) {
            log.debug("扫描 .NET 工程文件失败 ({}): {}", root, e.getMessage());
            return false;
        }
    }

    /** 判断文件是否为常见的 C# 测试类名（*Test.cs / *Tests.cs / *Spec.cs） */
    static boolean isDotnetTestFile(Path path) {
        String name = path.getFileName().toString();
        return name.endsWith("Tests.cs") || name.endsWith("Test.cs") || name.endsWith("Spec.cs");
    }

    /** 检查 Rust 项目源码中是否写有内联单元测试（#[test] 或 #[cfg(test)]） */
    static boolean hasInlineRustTests(Path root, boolean workspace) {
        if (hasInlineRustTestsInSrc(root.resolve("src"))) return true;
        if (!workspace) return false;
        return hasMatchingFiles(root, path -> path.toString().endsWith(".rs")
                && (fileContains(path, "#[test]") || fileContains(path, "#[cfg(test)]")));
    }

    /** 浅层扫描 src/ 下的 .rs 文件，快速定位单 crate 内联单元测试 */
    private static boolean hasInlineRustTestsInSrc(Path srcDir) {
        if (!Files.isDirectory(srcDir)) return false;
        try (Stream<Path> walk = Files.walk(srcDir, 4)) {
            return walk.filter(Files::isRegularFile).filter(p -> p.toString().endsWith(".rs"))
                    .anyMatch(p -> fileContains(p, "#[test]") || fileContains(p, "#[cfg(test)]"));
        } catch (IOException e) {
            log.debug("扫描 Rust 内联测试失败 ({}): {}", srcDir, e.getMessage());
            return false;
        }
    }

    /** 有界深度遍历目录树，跳过构建/依赖缓存目录，命中第一个满足条件的测试文件立即提前终止 */
    static boolean hasMatchingFiles(Path root, Predicate<Path> matcher) {
        if (root == null || !Files.isDirectory(root)) {
            return false;
        }
        boolean[] found = {false};
        try {
            // 显式跳过 node_modules/target/.git 等目录并限制最大深度，防止大仓扫爆
            Files.walkFileTree(root, Set.of(), MAX_SCAN_DEPTH, new SimpleFileVisitor<Path>() {
                /** 进入子目录前跳过构建和缓存目录，保留根目录本身 */
                @Override
                public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) {
                    if (!dir.equals(root) && IGNORED_DIRS.contains(dir.getFileName().toString())) {
                        return FileVisitResult.SKIP_SUBTREE;
                    }
                    return FileVisitResult.CONTINUE;
                }

                /** 只要找到一个匹配文件就立刻 TERMINATE，避免白扫剩余子树 */
                @Override
                public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) {
                    if (matcher.test(file)) {
                        found[0] = true;
                        return FileVisitResult.TERMINATE;
                    }
                    return FileVisitResult.CONTINUE;
                }

                /** 遇到无权限或瞬断文件直接跳过，不拖垮整次探测 */
                @Override
                public FileVisitResult visitFileFailed(Path file, IOException exc) {
                    return FileVisitResult.CONTINUE;
                }
            });
        } catch (IOException e) {
            log.debug("扫描测试文件失败 ({}): {}", root, e.getMessage());
        }
        return found[0];
    }

    /**
     * 按改动文件路径关键词匹配 package.json 中的 check:/test:/verify: 域脚本或 scripts/check-*.cjs
     */
    static List<String> findTargetedNodeScripts(Path projectDir, Collection<String> changedFiles, boolean windows) {
        if (projectDir == null || changedFiles == null || changedFiles.isEmpty()) return List.of();
        Set<String> keywords = extractDomainKeywords(changedFiles);
        if (keywords.isEmpty()) return List.of();
        Set<String> commands = new LinkedHashSet<>();
        String runner = ProjectTestDetector.detectNodePackageManager(projectDir, windows);

        collectPackageDomainScripts(projectDir, runner, keywords, commands);
        collectDirCheckScripts(projectDir, keywords, commands);
        return List.copyOf(commands);
    }

    /** 读取 package.json 的 scripts 表，筛出名字命中改动域关键词且被归类为测试的域脚本 */
    @SuppressWarnings("unchecked")
    private static void collectPackageDomainScripts(Path projectDir, String runner, Set<String> keywords,
            Set<String> commands) {
        Path manifest = projectDir.resolve("package.json");
        if (!Files.isRegularFile(manifest)) return;
        try {
            // 解析 scripts 字段并按名字排序保证推荐命令顺序确定
            Map<String, Object> root =
                    Jsons.mapper().readValue(Files.readString(manifest, StandardCharsets.UTF_8), Map.class);
            if (root == null || !(root.get("scripts") instanceof Map<?, ?> scripts)) return;

            // 只保留命中域关键词且被 VerificationCheck 认可为 TEST 类的脚本，挡掉纯构建/启动命令
            scripts.keySet().stream().map(String::valueOf).sorted()
                    .filter(name -> matchesDomainScript(name, keywords))
                    .map(name -> runner + " run " + name)
                    .filter(cmd -> VerificationCheck.classifyCommand(cmd, projectDir) == VerificationCheck.Kind.TEST)
                    .forEach(commands::add);
        } catch (IOException | RuntimeException e) {
            log.debug("读取定向脚本配置失败 ({}): {}", manifest, e.getMessage());
        }
    }

    /** 扫描 scripts/ 目录下与改动域关键词匹配的 check-* / verify-* 检查脚本 */
    private static void collectDirCheckScripts(Path projectDir, Set<String> keywords, Set<String> commands) {
        Path scriptsDir = projectDir.resolve("scripts");
        if (!Files.isDirectory(scriptsDir)) return;
        try (Stream<Path> files = Files.list(scriptsDir)) {
            files.filter(Files::isRegularFile).sorted()
                    .map(file -> file.getFileName().toString())
                    .filter(name -> isMatchingCheckScript(name, keywords, projectDir))
                    .forEach(name -> commands.add("node scripts/" + name));
        } catch (IOException e) {
            log.debug("扫描 scripts 目录失败 ({}): {}", scriptsDir, e.getMessage());
        }
    }

    /** 判断 scripts/ 下的单个文件名是否为匹配域关键词的可执行检查脚本 */
    private static boolean isMatchingCheckScript(String name, Set<String> keywords, Path projectDir) {
        String lower = name.toLowerCase(Locale.ROOT);
        return (lower.startsWith("check-") || lower.startsWith("verify-"))
                && (lower.endsWith(".cjs") || lower.endsWith(".mjs") || lower.endsWith(".js"))
                && matchesAnyKeyword(lower, keywords)
                && VerificationCheck.classifyCommand("node scripts/" + name, projectDir) == VerificationCheck.Kind.TEST;
    }

    /** 安全读取 UTF-8 文件判断内容是否包含指定标记串，读失败返回 false */
    static boolean fileContains(Path file, String needle) {
        if (!Files.isRegularFile(file)) {
            return false;
        }
        try {
            return Files.readString(file, StandardCharsets.UTF_8).contains(needle);
        } catch (IOException e) {
            log.debug("读取文件检测测试标记失败 ({}): {}", file, e.getMessage());
            return false;
        }
    }

    /** 从改动文件路径中切出去掉后缀和通用目录停用词后的业务域关键词集合 */
    private static Set<String> extractDomainKeywords(Collection<String> changedFiles) {
        Set<String> keywords = new LinkedHashSet<>();
        for (String raw : changedFiles) {
            if (raw == null || raw.isBlank()) continue;
            String norm = raw.replace('\\', '/').toLowerCase(Locale.ROOT);
            int dot = norm.lastIndexOf('.');
            String noExt = dot > norm.lastIndexOf('/') ? norm.substring(0, dot) : norm;
            addDomainTokens(noExt, keywords);
        }
        return keywords;
    }

    /** 按路径与命名分隔符拆词，只收长度 >= 3 且不在停用词表里的有效域词 */
    private static void addDomainTokens(String noExt, Set<String> keywords) {
        for (String part : noExt.split("[/_.-]+")) {
            if (part.length() >= 3 && !DOMAIN_STOP_WORDS.contains(part)) keywords.add(part);
        }
    }

    /** 判断 package.json 脚本名是否以 check:/test:/verify: 开头且后缀命中域关键词 */
    private static boolean matchesDomainScript(String scriptName, Set<String> keywords) {
        String lower = scriptName.toLowerCase(Locale.ROOT);
        if (!(lower.startsWith("check:") || lower.startsWith("test:") || lower.startsWith("verify:"))) {
            return false;
        }
        String suffix = lower.substring(lower.indexOf(':') + 1);
        return matchesAnyKeyword(suffix, keywords);
    }

    /** 按分隔符拆开脚本后缀，只要有一个有效分段落在改动域关键词里就判命中 */
    private static boolean matchesAnyKeyword(String text, Set<String> keywords) {
        for (String part : text.split("[:_.-]+")) {
            if (part.length() >= 3 && keywords.contains(part)) {
                return true;
            }
        }
        return false;
    }
}
