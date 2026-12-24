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
 * 配合 CompletionGate 给出最多一次有界纠偏提醒，防止靠删/放宽断言换取测试通过。
 */
class DeliveryDiffGuard {
    private static final long GIT_DIFF_TIMEOUT_SECONDS = 5L; // git diff 超时上限，避免卡住交付判定
    private static final int MAX_GIT_DIFF_BYTES = 512 * 1024; // 单次 diff 最多读 512KB，防超大改动撑爆内存
    private static final Pattern ASSERTION_CALL = Pattern.compile( // 常见多语言断言/校验调用模式
        "(?:\\b(?:assert[A-Z][A-Za-z0-9_]*|assertThat|expect|verify|verifyNoMoreInteractions)\\s*\\(|\\bassert\\s*\\.|\\bassert\\s+[^=\\s])");
    private static final Pattern RELAXED_ASSERTION = // 容易把严格断言放水的宽松匹配器
        Pattern.compile("\\b(?:isNull|isTrue|any|anyString|anyLong|anyInt|toBeTruthy|toBeDefined)\\s*\\(\\s*\\)");

    /** 单个测试文件的断言弱化检出项 */
    record Finding(String path, int removedAssertions, int addedAssertions, int relaxedAdded, int relaxedRemoved) {
        /** 把检出项格式化成给模型看的中文提醒行 */
        String describe() {
            if (addedAssertions < removedAssertions) {
                return "- " + path + "：断言净减少（删 " + removedAssertions + " 行，增 " + addedAssertions + " 行）";
            }
            return "- " + path + "：疑似放宽既有断言（宽松断言/匹配器由 " + relaxedRemoved + " 处增至 " + relaxedAdded + " 处）";
        }
    }

    /** 筛出本次改动中的测试文件并跑 git diff，找出断言变少或变松的可疑改动 */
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

    /** 按目录约定和常见多语言测试文件名判断路径是不是测试文件 */
    static boolean isTestFile(String rawPath) {
        if (rawPath == null || rawPath.isBlank()) {
            return false;
        }

        // 先规范成正斜杠相对路径，消除 ./ 前缀和平台差异
        String norm = rawPath.strip().replace('\\', '/');
        while (norm.startsWith("./")) {
            norm = norm.substring(2);
        }
        String lower = norm.toLowerCase(Locale.ROOT);

        // 1. 落在 test/tests/__tests__ 目录下的直接算测试文件
        if (lower.startsWith("test/") || lower.startsWith("tests/") || lower.contains("/test/")
            || lower.contains("/tests/") || lower.contains("/__tests__/")) {
            return true;
        }

        // 2. 不在测试目录里的，再看文件名是不是 Java/Python/Go/JS 等常见测试命名
        int slash = lower.lastIndexOf('/');
        String name = slash >= 0 ? lower.substring(slash + 1) : lower;
        if (name.startsWith("test_") || name.startsWith("check-") && lower.contains("/scripts/")) {
            return true;
        }
        return name.endsWith("test.java") || name.endsWith("tests.java") || name.endsWith("it.java")
            || name.endsWith("_test.py") || name.endsWith("_test.go") || name.contains(".test.")
            || name.contains(".spec.");
    }

    /** 逐行解析 unified diff，按文件汇总删掉和新增的断言数量，筛出弱化既有测试的文件 */
    static List<Finding> inspectUnifiedDiff(String unifiedDiff) {
        if (unifiedDiff == null || unifiedDiff.isBlank()) {
            return List.of();
        }

        // 维护当前正在扫描的文件块统计状态
        List<Finding> findings = new ArrayList<>();
        String currentPath = null;
        boolean newFile = false;
        int removedAssertions = 0;
        int addedAssertions = 0;
        int relaxedRemoved = 0;
        int relaxedAdded = 0;

        // 逐行扫 diff：遇到新文件头先结算上一个文件，再统计 +/- 断言行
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
            // 新建测试文件不可能是“弱化既有测试”，打标跳过
            if (line.equals("--- /dev/null")) {
                newFile = true;
                continue;
            }
            if (line.startsWith("+++ ") || line.startsWith("--- ") || line.startsWith("@@")) {
                continue;
            }
            if (!line.startsWith("-") && !line.startsWith("+")) continue;
            String body = line.substring(1);
            if (!isAssertionLine(body)) continue;
            if (line.startsWith("-")) {
                removedAssertions++;
                relaxedRemoved += countRelaxed(body);
            } else {
                addedAssertions++;
                relaxedAdded += countRelaxed(body);
            }
        }

        // 循环结束后结算最后一个文件块
        collectFinding(findings, currentPath, newFile, removedAssertions, addedAssertions, relaxedAdded,
            relaxedRemoved);
        return List.copyOf(findings);
    }

    /** 对单个已扫完的测试文件做收口判定：只有删了旧断言且净减少或宽松断言增多才报 */
    private static void collectFinding(List<Finding> findings, String path, boolean newFile, int removedAssertions,
        int addedAssertions, int relaxedAdded, int relaxedRemoved) {
        if (path == null || newFile || !isTestFile(path) || removedAssertions <= 0) {
            return;
        }
        if (addedAssertions < removedAssertions || relaxedAdded > relaxedRemoved) {
            findings.add(new Finding(path, removedAssertions, addedAssertions, relaxedAdded, relaxedRemoved));
        }
    }

    /** 排除注释行后，判断这行代码里有没有断言调用 */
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

    /** 数一下这行代码里出现了几处宽松匹配器/宽泛断言 */
    private static int countRelaxed(String line) {
        int count = 0;
        var matcher = RELAXED_ASSERTION.matcher(line);
        while (matcher.find()) {
            count++;
        }
        return count;
    }

    /** 从 "diff --git a/foo b/foo" 头里截出新路径 foo */
    private static String parseDiffPath(String header) {
        int marker = header.indexOf(" b/");
        if (marker < 0 || marker + 3 >= header.length()) {
            return null;
        }
        return header.substring(marker + 3).strip();
    }

    /** 向上找 .git 标记，确认目录确实在 Git 仓库里再跑 git diff */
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

    /** 对改动过的测试文件跑无上下文 git diff，严格限时限流，任何异常静默降级返回空串 */
    private static String runGitDiff(Path workspaceRoot, List<String> testPaths) {
        if (!Files.isDirectory(workspaceRoot) || !insideGitRepository(workspaceRoot)) {
            return "";
        }

        // 只需要测试文件里真正增删的行。文件名放到 -- 后面，避免被 Git 当成选项
        List<String> command = new ArrayList<>();
        command.add("git");
        command.add("diff");
        command.add("--no-color");
        command.add("--unified=0");
        command.add("--");
        command.addAll(testPaths);
        ProcessBuilder pb = new ProcessBuilder(command);
        pb.directory(workspaceRoot.toFile());
        // 不读取错误输出，也不等用户在终端输入凭据
        pb.redirectError(ProcessBuilder.Redirect.DISCARD);
        pb.environment().put("GIT_TERMINAL_PROMPT", "0");
        Process process = null;
        try {
            process = pb.start();
            process.getOutputStream().close();
            final Process started = process;

            // 边等进程结束边读结果，否则差异太大时 Git 可能卡在写输出这一步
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

            // 命令失败时即使读到部分文字也不能拿它判断测试有没有改过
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
