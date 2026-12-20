package com.pilot.core.verify;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.Locale;
import java.util.Set;
import java.util.function.Predicate;
import java.util.stream.Stream;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 项目测试文件与清单内容扫描辅助：隔离各语言测试文件判定与受限深度目录遍历逻辑。
 */
final class ProjectTestFileScanner {
    private static final Logger LOG = LoggerFactory.getLogger(ProjectTestFileScanner.class);
    private static final int MAX_SCAN_DEPTH = 16;
    static final Set<String> IGNORED_DIRS = Set.of(".git", "node_modules", "target", "build", "dist", "out", ".idea",
        ".gradle", ".venv", "venv", "__pycache__", ".pilot");

    private ProjectTestFileScanner() {
    }

    static boolean hasCargoWorkspaceSection(Path cargoToml) {
        if (!Files.isRegularFile(cargoToml)) {
            return false;
        }
        try {
            for (String line : Files.readString(cargoToml, StandardCharsets.UTF_8).lines().toList()) {
                String stripped = line.strip();
                if (stripped.equals("[workspace]") || stripped.startsWith("[workspace.")
                    || stripped.startsWith("[workspace ")) {
                    return true;
                }
            }
        } catch (IOException e) {
            LOG.debug("读取 Cargo.toml 失败 ({}): {}", cargoToml, e.getMessage());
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
            LOG.debug("扫描 .NET 工程文件失败 ({}): {}", root, e.getMessage());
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
                LOG.debug("扫描 Rust 内联测试失败 ({}): {}", srcDir, e.getMessage());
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
            LOG.debug("扫描测试文件失败 ({}): {}", root, e.getMessage());
        }
        return found[0];
    }

    static boolean fileContains(Path file, String needle) {
        if (!Files.isRegularFile(file)) {
            return false;
        }
        try {
            return Files.readString(file, StandardCharsets.UTF_8).contains(needle);
        } catch (IOException e) {
            LOG.debug("读取文件检测测试标记失败 ({}): {}", file, e.getMessage());
            return false;
        }
    }
}
