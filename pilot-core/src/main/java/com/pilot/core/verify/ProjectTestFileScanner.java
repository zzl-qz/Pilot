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

    static boolean hasCargoWorkspaceSection(Path cargoToml) {
        if (!Files.isRegularFile(cargoToml)) {
            return false;
        }
        try {
            for (String line : Files.readString(cargoToml, StandardCharsets.UTF_8).lines().toList()) {
                String stripped = line.strip();
                if ("[workspace]".equals(stripped) || stripped.startsWith("[workspace.")
                        || stripped.startsWith("[workspace ")) {
                    return true;
                }
            }
        } catch (IOException e) {
            log.debug("读取 Cargo.toml 失败 ({}): {}", cargoToml, e.getMessage());
        }
        return false;
    }

    static boolean hasPythonTestFiles(Path root) {
        return hasMatchingFiles(root, path -> {
            String name = path.getFileName().toString().toLowerCase(Locale.ROOT);
            return name.endsWith(".py") && (name.startsWith("test_") || name.endsWith("_test.py"));
        });
    }

    static boolean isNodeTestFile(Path path) {
        String norm = path.toString().replace('\\', '/').toLowerCase(Locale.ROOT);
        String name = path.getFileName().toString().toLowerCase(Locale.ROOT);
        return name.contains(".test.") || name.contains(".spec.") || norm.contains("/__tests__/");
    }

    static boolean isJvmTestFile(Path path) {
        String norm = path.toString().replace('\\', '/');
        String name = path.getFileName().toString();
        boolean inTestDir = norm.contains("/src/test/");
        return inTestDir && (name.endsWith("Test.java") || name.endsWith("Tests.java") || name.endsWith("IT.java")
                || name.endsWith("Test.kt") || name.endsWith("Tests.kt") || name.endsWith("Spec.groovy"));
    }

    static boolean isRustTestFile(Path path) {
        String norm = path.toString().replace('\\', '/');
        return norm.contains("/tests/") && norm.endsWith(".rs");
    }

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

    static boolean isDotnetTestFile(Path path) {
        String name = path.getFileName().toString();
        return name.endsWith("Tests.cs") || name.endsWith("Test.cs") || name.endsWith("Spec.cs");
    }

    static boolean hasInlineRustTests(Path root, boolean workspace) {
        Path srcDir = root.resolve("src");
        if (Files.isDirectory(srcDir)) {
            try (Stream<Path> walk = Files.walk(srcDir, 4)) {
                if (walk.filter(Files::isRegularFile).filter(p -> p.toString().endsWith(".rs"))
                        .anyMatch(p -> fileContains(p, "#[test]") || fileContains(p, "#[cfg(test)]"))) {
                    return true;
                }
            } catch (IOException e) {
                log.debug("扫描 Rust 内联测试失败 ({}): {}", srcDir, e.getMessage());
            }
        }
        if (!workspace) {
            return false;
        }
        return hasMatchingFiles(root, path -> path.toString().endsWith(".rs")
                && (fileContains(path, "#[test]") || fileContains(path, "#[cfg(test)]")));
    }

    static boolean hasMatchingFiles(Path root, Predicate<Path> matcher) {
        if (root == null || !Files.isDirectory(root)) {
            return false;
        }
        boolean[] found = {false};
        try {
            Files.walkFileTree(root, Set.of(), MAX_SCAN_DEPTH, new SimpleFileVisitor<Path>() {
                @Override
                public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) {
                    if (!dir.equals(root) && IGNORED_DIRS.contains(dir.getFileName().toString())) {
                        return FileVisitResult.SKIP_SUBTREE;
                    }
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) {
                    if (matcher.test(file)) {
                        found[0] = true;
                        return FileVisitResult.TERMINATE;
                    }
                    return FileVisitResult.CONTINUE;
                }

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
    @SuppressWarnings("unchecked")
    static List<String> findTargetedNodeScripts(Path projectDir, Collection<String> changedFiles, boolean windows) {
        if (projectDir == null || changedFiles == null || changedFiles.isEmpty()) {
            return List.of();
        }
        Set<String> keywords = extractDomainKeywords(changedFiles);
        if (keywords.isEmpty()) {
            return List.of();
        }
        Set<String> commands = new LinkedHashSet<>();
        String runner = ProjectTestDetector.detectNodePackageManager(projectDir, windows);

        // 1. 匹配 package.json 中与改动域对应的脚本
        Path manifest = projectDir.resolve("package.json");
        if (Files.isRegularFile(manifest)) {
            try {
                Map<String, Object> root =
                        Jsons.mapper().readValue(Files.readString(manifest, StandardCharsets.UTF_8), Map.class);
                Object scriptsObj = root == null ? null : root.get("scripts");
                if (scriptsObj instanceof Map<?, ?> scripts) {
                    scripts.keySet().stream().map(String::valueOf).sorted().forEach(name -> {
                        if (matchesDomainScript(name, keywords) && VerificationCheck
                                .classifyCommand(runner + " run " + name, projectDir) == VerificationCheck.Kind.TEST) {
                            commands.add(runner + " run " + name);
                        }
                    });
                }
            } catch (IOException | RuntimeException e) {
                log.debug("读取定向脚本配置失败 ({}): {}", manifest, e.getMessage());
            }
        }

        // 2. 扫描 scripts/ 下的 check-* / verify-* 校验脚本
        Path scriptsDir = projectDir.resolve("scripts");
        if (Files.isDirectory(scriptsDir)) {
            try (Stream<Path> files = Files.list(scriptsDir)) {
                files.filter(Files::isRegularFile).sorted().forEach(file -> {
                    String name = file.getFileName().toString();
                    String lower = name.toLowerCase(Locale.ROOT);
                    if ((lower.startsWith("check-") || lower.startsWith("verify-"))
                            && (lower.endsWith(".cjs") || lower.endsWith(".mjs") || lower.endsWith(".js"))
                            && matchesAnyKeyword(lower, keywords) && VerificationCheck
                                    .classifyCommand("node scripts/" + name, projectDir) == VerificationCheck.Kind.TEST) {
                        commands.add("node scripts/" + name);
                    }
                });
            } catch (IOException e) {
                log.debug("扫描 scripts 目录失败 ({}): {}", scriptsDir, e.getMessage());
            }
        }
        return List.copyOf(commands);
    }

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

    private static Set<String> extractDomainKeywords(Collection<String> changedFiles) {
        Set<String> keywords = new LinkedHashSet<>();
        for (String raw : changedFiles) {
            if (raw == null || raw.isBlank()) {
                continue;
            }
            String norm = raw.replace('\\', '/').toLowerCase(Locale.ROOT);
            int dot = norm.lastIndexOf('.');
            String noExt = dot > norm.lastIndexOf('/') ? norm.substring(0, dot) : norm;
            for (String part : noExt.split("[/_.-]+")) {
                if (part.length() >= 3 && !DOMAIN_STOP_WORDS.contains(part)) {
                    keywords.add(part);
                }
            }
        }
        return keywords;
    }

    private static boolean matchesDomainScript(String scriptName, Set<String> keywords) {
        String lower = scriptName.toLowerCase(Locale.ROOT);
        if (!(lower.startsWith("check:") || lower.startsWith("test:") || lower.startsWith("verify:"))) {
            return false;
        }
        String suffix = lower.substring(lower.indexOf(':') + 1);
        return matchesAnyKeyword(suffix, keywords);
    }

    private static boolean matchesAnyKeyword(String text, Set<String> keywords) {
        for (String part : text.split("[:_.-]+")) {
            if (part.length() >= 3 && keywords.contains(part)) {
                return true;
            }
        }
        return false;
    }
}
