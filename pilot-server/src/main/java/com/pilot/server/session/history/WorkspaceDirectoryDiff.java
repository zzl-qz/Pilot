package com.pilot.server.session.history;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.concurrent.TimeoutException;

import com.pilot.core.exec.ProcessSupport;
import com.pilot.core.multi.UnifiedDiff;
import com.pilot.core.nativebridge.PilotNativeLibrary;
import com.pilot.core.util.Texts;

import lombok.extern.slf4j.Slf4j;

/**
 * 跨目录工作区文件差异计算工具：扫描双方目录并结合原生 Diff / git diff --no-index 生成受预算保护的补丁清单。
 */
@Slf4j
final class WorkspaceDirectoryDiff {

    private static final Set<String> IGNORED_DIRS = Set.of(".git", "node_modules", "target", "dist", "build", ".gradle",
        ".idea", ".vscode", ".next", "__pycache__", ".venv"); // 扫描时跳过的构建与版本控制目录
    private static final int MAX_SCANNED_FILES = 4_000; // 单侧工作区最多扫描的文件数量
    private static final int MAX_DIFF_FILES = 100; // 单次对比最多返回的差异文件数量
    private static final int MAX_FILE_BYTES = 512 * 1024; // 单文件计算文本差异的大小上限
    private static final int MAX_FILE_PATCH_CHARS = 32_000; // 单文件补丁文本字符数上限
    private static final int MAX_TOTAL_PATCH_CHARS = 160_000; // 全部文件补丁文本总字符数上限
    private static final int MAX_GIT_DIFF_CALLS = 16; // 无原生库时允许调用外部 git diff 的次数预算
    private static final int MAX_GIT_OUTPUT_BYTES = 256 * 1024; // 单次 git diff 输出捕获字节上限
    private static final Duration GIT_DIFF_TIMEOUT = Duration.ofSeconds(10L); // 单次 git diff 超时时间
    private static final String PATCH_TRUNCATED_SUFFIX = "\n… 差异过长已截断 …"; // 补丁截断提示后缀

    private WorkspaceDirectoryDiff() {
    }

    /** 计算两个工作区目录的文件级差异并写入 out，返回是否触发数量或字符截断。 */
    static boolean compute(Path leftDir, Path rightDir, List<SessionCompareController.FileDiff> out) {
        Map<String, Path> leftFiles = new TreeMap<>();
        Map<String, Path> rightFiles = new TreeMap<>();
        boolean truncated = scanFiles(leftDir, leftFiles) || scanFiles(rightDir, rightFiles);
        TreeSet<String> allPaths = new TreeSet<>(leftFiles.keySet());
        allPaths.addAll(rightFiles.keySet());

        int remainingChars = MAX_TOTAL_PATCH_CHARS;
        int[] gitBudget = new int[] {MAX_GIT_DIFF_CALLS};
        for (String relPath : allPaths) {
            Path leftFile = leftFiles.get(relPath);
            Path rightFile = rightFiles.get(relPath);
            if (leftFile != null && rightFile != null && sameFileContent(leftFile, rightFile)) {
                continue;
            }
            if (out.size() >= MAX_DIFF_FILES) {
                return true;
            }
            SessionCompareController.FileDiff raw = buildFileDiff(relPath, leftFile, rightFile, gitBudget);
            int limit = Math.min(MAX_FILE_PATCH_CHARS, remainingChars);
            String bounded = trimPatch(raw.patch(), limit);
            if (raw.patch().length() > limit) {
                truncated = true;
            }
            remainingChars = Math.max(0, remainingChars - bounded.length());
            out.add(new SessionCompareController.FileDiff(raw.path(), raw.status(), raw.additions(), raw.deletions(),
                bounded));
        }
        return truncated;
    }

    private static SessionCompareController.FileDiff buildFileDiff(String relPath, Path leftFile, Path rightFile,
        int[] gitBudget) {
        String status = "M";
        String patch;
        if (leftFile == null) {
            status = "A";
            String text = readTextIfSmall(rightFile);
            patch = text == null ? "" : UnifiedDiff.create(relPath, null, text);
        } else if (rightFile == null) {
            status = "D";
            String text = readTextIfSmall(leftFile);
            patch = text == null ? "" : UnifiedDiff.deleteFile(relPath, text);
        } else {
            String leftText = readTextIfSmall(leftFile);
            String rightText = readTextIfSmall(rightFile);
            if (leftText == null || rightText == null) {
                return new SessionCompareController.FileDiff(relPath, "M", 0, 0, "");
            }
            patch = computeModifiedPatch(relPath, leftFile, rightFile, leftText, rightText, gitBudget);
        }
        int[] counts = UnifiedDiff.countChanges(patch);
        return new SessionCompareController.FileDiff(relPath, status, counts[0], counts[1], patch);
    }

    private static String computeModifiedPatch(String relPath, Path leftFile, Path rightFile, String leftText,
        String rightText, int[] gitBudget) {
        if (PilotNativeLibrary.isAvailable()) {
            return UnifiedDiff.create(relPath, leftText, rightText);
        }
        String patch = gitBudget[0] > 0 ? runGitNoIndexDiff(leftFile, rightFile, relPath) : null;
        gitBudget[0] = patch != null ? Math.max(0, gitBudget[0] - 1) : 0;
        return patch != null ? patch : UnifiedDiff.create(relPath, leftText, rightText);
    }

    // 跨平台执行 git diff --no-index；退出码 1 表示文件存在差异（正常），其他异常回退内置 diff
    private static String runGitNoIndexDiff(Path leftFile, Path rightFile, String relPath) {
        ProcessBuilder builder = new ProcessBuilder(List.of("git", "-c", "core.quotePath=false", "diff", "--no-index",
            "--no-color", "--no-ext-diff", "--unified=3", "--", leftFile.toString(), rightFile.toString()));
        try {
            ProcessSupport.CapturedOutput output = ProcessSupport.captureUtf8(builder, GIT_DIFF_TIMEOUT,
                MAX_GIT_OUTPUT_BYTES);
            return output.exitCode() == 0 || output.exitCode() == 1 ? normalizeGitDiffHeaders(output.output(), relPath)
                : null;
        } catch (IOException | TimeoutException e) {
            log.debug("git diff --no-index 不可用或超时，回退内置 diff: {}", e.getMessage());
            return null;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            log.debug("git diff --no-index 被中断，回退内置 diff");
            return null;
        }
    }

    static String normalizeGitDiffHeaders(String raw, String relPath) {
        if (raw == null || raw.isBlank()) {
            return "";
        }
        StringBuilder out = new StringBuilder(raw.length());
        boolean inHunk = false;
        for (String line : raw.replace("\r\n", "\n").split("\n", -1)) {
            if (!inHunk && line.startsWith("warning: ")) {
                continue;
            }
            if (!inHunk && line.startsWith("diff --git ")) {
                out.append("diff --git a/").append(relPath).append(" b/").append(relPath).append('\n');
            } else if (!inHunk && (line.startsWith("--- ") || line.startsWith("+++ "))) {
                out.append(line.startsWith("--- ") ? "--- a/" : "+++ b/").append(relPath).append('\n');
            } else {
                if (!inHunk && line.startsWith("@@")) {
                    inHunk = true;
                }
                out.append(line).append('\n');
            }
        }
        return out.toString().stripTrailing();
    }

    private static boolean scanFiles(Path root, Map<String, Path> files) {
        boolean[] truncated = new boolean[] {false};
        try {
            Files.walkFileTree(root, new SimpleFileVisitor<>() {
                @Override
                public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) {
                    Path name = dir.getFileName();
                    if (!dir.equals(root)
                        && (Files.isSymbolicLink(dir) || (name != null && IGNORED_DIRS.contains(name.toString())))) {
                        return FileVisitResult.SKIP_SUBTREE;
                    }
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) {
                    Path name = file.getFileName();
                    if (Files.isSymbolicLink(file) || !Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)
                        || (name != null && ".git".equals(name.toString()))) {
                        return FileVisitResult.CONTINUE;
                    }
                    if (files.size() >= MAX_SCANNED_FILES) {
                        truncated[0] = true;
                        return FileVisitResult.TERMINATE;
                    }
                    files.put(root.relativize(file).toString().replace('\\', '/'), file);
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult visitFileFailed(Path file, IOException exc) {
                    log.debug("跳过不可读取文件 {}: {}", file, exc.getMessage());
                    return FileVisitResult.CONTINUE;
                }
            });
        } catch (IOException e) {
            log.debug("扫描工作区 {} 失败: {}", root, e.getMessage());
        }
        return truncated[0];
    }

    private static boolean sameFileContent(Path left, Path right) {
        try {
            return Files.size(left) == Files.size(right) && Files.mismatch(left, right) == -1L;
        } catch (IOException e) {
            log.debug("比较文件内容失败 {} / {}: {}", left, right, e.getMessage());
            return false;
        }
    }

    private static String readTextIfSmall(Path file) {
        try {
            if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS) || Files.size(file) > MAX_FILE_BYTES) {
                return null;
            }
            byte[] bytes = Files.readAllBytes(file);
            return Texts.isBinary(bytes) ? null : new String(bytes, StandardCharsets.UTF_8);
        } catch (IOException e) {
            log.debug("读取文本文件失败 {}: {}", file, e.getMessage());
            return null;
        }
    }

    static String trimPatch(String patch, int limit) {
        if (patch == null || patch.isEmpty()) {
            return "";
        }
        if (limit <= 0) {
            return PATCH_TRUNCATED_SUFFIX.stripLeading();
        }
        if (patch.length() <= limit) {
            return patch;
        }
        int cut = patch.lastIndexOf('\n', limit - 1);
        return (cut > 0 ? patch.substring(0, cut) : patch.substring(0, limit)) + PATCH_TRUNCATED_SUFFIX;
    }
}
