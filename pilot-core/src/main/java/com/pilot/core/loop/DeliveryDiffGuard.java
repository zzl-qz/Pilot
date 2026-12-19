package com.pilot.core.loop;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.regex.Pattern;

/**
 * 交付前轻量测试 diff 守卫：检测既有测试文件中删除或明显放宽断言的改动，
 * 配合 {@link CompletionGate} 给出最多一次有界纠偏提醒，防止靠删/放宽断言换取测试通过。
 */
final class DeliveryDiffGuard {
    private static final long GIT_DIFF_TIMEOUT_SECONDS = 5L;
    private static final int MAX_GIT_DIFF_BYTES = 512 * 1024;
    private static final Pattern ASSERTION_CALL = Pattern.compile(
        "(?:\\b(?:assert[A-Z][A-Za-z0-9_]*|assertThat|expect|verify|verifyNoMoreInteractions)\\s*\\(|\\bassert\\s*\\.|\\bassert\\s+[^=\\s])");
    private static final Pattern RELAXED_ASSERTION =
        Pattern.compile("\\b(?:isNull|isTrue|any|anyString|anyLong|anyInt|toBeTruthy|toBeDefined)\\s*\\(\\s*\\)");

    record Finding(String path, int removedAssertions, int addedAssertions, int relaxedAdded, int relaxedRemoved) {
        String describe() {
            if (addedAssertions < removedAssertions) {
                return "- " + path + "：断言净减少（删 " + removedAssertions + " 行，增 " + addedAssertions + " 行）";
            }
            return "- " + path + "：疑似放宽既有断言（宽松断言/匹配器由 " + relaxedRemoved + " 处增至 " + relaxedAdded + " 处）";
        }
    }

    List<Finding> inspectWorkspace(Path workspaceRoot, Collection<String> changedFiles) {
        if (workspaceRoot == null || changedFiles == null || changedFiles.isEmpty()) {
            return List.of();
        }
        List<String> testPaths = changedFiles.stream().filter(DeliveryDiffGuard::isTestFile).distinct().toList();
        if (testPaths.isEmpty()) {
            return List.of();
        }
        String diff = runGitDiff(workspaceRoot, testPaths);
        return diff.isEmpty() ? List.of() : inspectUnifiedDiff(diff);
    }

    static boolean isTestFile(String rawPath) {
        if (rawPath == null || rawPath.isBlank()) {
            return false;
        }
        String norm = rawPath.strip().replace('\\', '/');
        while (norm.startsWith("./")) {
            norm = norm.substring(2);
        }
        String lower = norm.toLowerCase(Locale.ROOT);
        if (lower.startsWith("test/") || lower.startsWith("tests/") || lower.contains("/test/")
            || lower.contains("/tests/") || lower.contains("/__tests__/")) {
            return true;
        }
        int slash = lower.lastIndexOf('/');
        String name = slash >= 0 ? lower.substring(slash + 1) : lower;
        if (name.startsWith("test_") || name.startsWith("check-") && lower.contains("/scripts/")) {
            return true;
        }
        return name.endsWith("test.java") || name.endsWith("tests.java") || name.endsWith("it.java")
            || name.endsWith("_test.py") || name.endsWith("_test.go") || name.contains(".test.")
            || name.contains(".spec.");
    }

    static List<Finding> inspectUnifiedDiff(String unifiedDiff) {
        if (unifiedDiff == null || unifiedDiff.isBlank()) {
            return List.of();
        }
        List<Finding> findings = new ArrayList<>();
        String currentPath = null;
        boolean newFile = false;
        int removedAssertions = 0;
        int addedAssertions = 0;
        int relaxedRemoved = 0;
        int relaxedAdded = 0;

        for (String line : unifiedDiff.split("\\R")) {
            if (line.startsWith("diff --git ")) {
                collectFinding(findings, currentPath, newFile, removedAssertions, addedAssertions, relaxedAdded,
                    relaxedRemoved);
                currentPath = parseDiffPath(line);
                newFile = false;
                removedAssertions = 0;
                addedAssertions = 0;
                relaxedRemoved = 0;
                relaxedAdded = 0;
                continue;
            }
            if (currentPath == null) {
                continue;
            }
            if (line.equals("--- /dev/null")) {
                newFile = true;
                continue;
            }
            if (line.startsWith("+++ ") || line.startsWith("--- ") || line.startsWith("@@")) {
                continue;
            }
            if (line.startsWith("-")) {
                String body = line.substring(1);
                if (isAssertionLine(body)) {
                    removedAssertions++;
                    relaxedRemoved += countRelaxed(body);
                }
            } else if (line.startsWith("+")) {
                String body = line.substring(1);
                if (isAssertionLine(body)) {
                    addedAssertions++;
                    relaxedAdded += countRelaxed(body);
                }
            }
        }
        collectFinding(findings, currentPath, newFile, removedAssertions, addedAssertions, relaxedAdded,
            relaxedRemoved);
        return List.copyOf(findings);
    }

    private static void collectFinding(List<Finding> findings, String path, boolean newFile, int removedAssertions,
        int addedAssertions, int relaxedAdded, int relaxedRemoved) {
        if (path == null || newFile || !isTestFile(path) || removedAssertions <= 0) {
            return;
        }
        if (addedAssertions < removedAssertions || relaxedAdded > relaxedRemoved) {
            findings.add(new Finding(path, removedAssertions, addedAssertions, relaxedAdded, relaxedRemoved));
        }
    }

    private static boolean isAssertionLine(String line) {
        if (line == null) {
            return false;
        }
        String trimmed = line.strip();
        if (trimmed.isEmpty() || trimmed.startsWith("//") || trimmed.startsWith("#") || trimmed.startsWith("*")
            || trimmed.startsWith("/*")) {
            return false;
        }
        return ASSERTION_CALL.matcher(trimmed).find();
    }

    private static int countRelaxed(String line) {
        int count = 0;
        var matcher = RELAXED_ASSERTION.matcher(line);
        while (matcher.find()) {
            count++;
        }
        return count;
    }

    private static String parseDiffPath(String header) {
        int marker = header.indexOf(" b/");
        if (marker < 0 || marker + 3 >= header.length()) {
            return null;
        }
        return header.substring(marker + 3).strip();
    }

    private static boolean insideGitRepository(Path dir) {
        Path current = dir.toAbsolutePath().normalize();
        while (current != null) {
            if (Files.exists(current.resolve(".git"))) {
                return true;
            }
            current = current.getParent();
        }
        return false;
    }

    private static String runGitDiff(Path workspaceRoot, List<String> testPaths) {
        if (!Files.isDirectory(workspaceRoot) || !insideGitRepository(workspaceRoot)) {
            return "";
        }
        List<String> command = new ArrayList<>();
        command.add("git");
        command.add("diff");
        command.add("--no-color");
        command.add("--unified=0");
        command.add("--");
        command.addAll(testPaths);
        ProcessBuilder pb = new ProcessBuilder(command);
        pb.directory(workspaceRoot.toFile());
        // 丢弃 stderr 并禁用交互式凭据提示，防止 Windows/macOS/Linux 管道缓冲写满或挂起阻塞整个 Agent 线程。
        pb.redirectError(ProcessBuilder.Redirect.DISCARD);
        pb.environment().put("GIT_TERMINAL_PROMPT", "0");
        Process process = null;
        try {
            process = pb.start();
            process.getOutputStream().close();
            final Process started = process;
            CompletableFuture<byte[]> reader = CompletableFuture.supplyAsync(() -> {
                try (var in = started.getInputStream()) {
                    return in.readNBytes(MAX_GIT_DIFF_BYTES);
                } catch (IOException ignored) {
                    return new byte[0];
                }
            });
            boolean finished = process.waitFor(GIT_DIFF_TIMEOUT_SECONDS, TimeUnit.SECONDS);
            if (!finished) {
                process.destroyForcibly();
                return "";
            }
            byte[] stdout = reader.get(1, TimeUnit.SECONDS);
            if (process.exitValue() != 0) {
                return "";
            }
            return new String(stdout, StandardCharsets.UTF_8);
        } catch (IOException | InterruptedException | ExecutionException | TimeoutException e) {
            if (e instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
            return "";
        } finally {
            if (process != null && process.isAlive()) {
                process.destroyForcibly();
            }
        }
    }
}
