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

    /** 把已确认的差异写入 out。目录没扫完或补丁被截断时，返回 true 提醒调用方。 */
    static boolean compute(Path leftDir, Path rightDir, List<SessionCompareController.FileDiff> out) {
        Map<String, Path> leftFiles = new TreeMap<>();
        Map<String, Path> rightFiles = new TreeMap<>();
        // 两边各有自己的扫描上限。左边超限后，右边仍要照常扫描。
        boolean leftIncomplete = scanFiles(leftDir, leftFiles);
        boolean rightIncomplete = scanFiles(rightDir, rightFiles);
        boolean truncated = leftIncomplete || rightIncomplete;
        // 按相对路径合并两边的文件名，只在一边出现的也要列出。
        TreeSet<String> allPaths = new TreeSet<>(leftFiles.keySet());
        allPaths.addAll(rightFiles.keySet());

        int remainingChars = MAX_TOTAL_PATCH_CHARS;
        int[] gitBudget = new int[] {MAX_GIT_DIFF_CALLS};
        for (String relPath : allPaths) {
            Path leftFile = leftFiles.get(relPath);
            Path rightFile = rightFiles.get(relPath);
            // 文件系统的遍历顺序可能不同。没扫到的路径要去另一边核实，才能报新增或删除。
            if (leftFile == null && leftIncomplete && !confirmedMissing(leftDir, rightDir.relativize(rightFile))) {
                continue;
            }
            if (rightFile == null && rightIncomplete && !confirmedMissing(rightDir, leftDir.relativize(leftFile))) {
                continue;
            }
            // 同名文件先比较实际内容，完全一样的不用生成差异。
            if (leftFile != null && rightFile != null && sameFileContent(leftFile, rightFile)) {
                continue;
            }
            if (out.size() >= MAX_DIFF_FILES) {
                return true;
            }
            SessionCompareController.FileDiff raw = buildFileDiff(relPath, leftFile, rightFile, gitBudget);
            // 一个文件再大也不能用超过整次比较剩下的展示空间。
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

    /** 只核对同一相对路径是否缺失，不继续遍历目录，也不跟着符号链接走出工作区。 */
    private static boolean confirmedMissing(Path root, Path relative) {
        Path current = root;
        for (Path part : relative) {
            if (!Files.isDirectory(current, LinkOption.NOFOLLOW_LINKS)) return false;
            current = current.resolve(part);
            // 父目录已不存在时，下面的文件也一定不存在。权限不足等无法判断的情况不算缺失。
            if (Files.notExists(current, LinkOption.NOFOLLOW_LINKS)) return true;
        }
        return false;
    }

    /** 以左边为原版，右边多出的算新增，少了的算删除。 */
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
            // 遇到二进制或过大的文件，保留修改标记，不猜测增删行数。
            if (leftText == null || rightText == null) {
                return new SessionCompareController.FileDiff(relPath, "M", 0, 0, "");
            }
            patch = computeModifiedPatch(relPath, leftFile, rightFile, leftText, rightText, gitBudget);
        }
        int[] counts = UnifiedDiff.countChanges(patch);
        return new SessionCompareController.FileDiff(relPath, status, counts[0], counts[1], patch);
    }

    /** 有原生库就直接生成差异，Git 不可用或调用次数用完后改用内置实现。 */
    private static String computeModifiedPatch(String relPath, Path leftFile, Path rightFile, String leftText,
        String rightText, int[] gitBudget) {
        if (PilotNativeLibrary.isAvailable()) {
            return UnifiedDiff.create(relPath, leftText, rightText);
        }
        String patch = gitBudget[0] > 0 ? runGitNoIndexDiff(leftFile, rightFile, relPath) : null;
        gitBudget[0] = patch != null ? Math.max(0, gitBudget[0] - 1) : 0;
        return patch != null ? patch : UnifiedDiff.create(relPath, leftText, rightText);
    }

    // 两个目录不必属于同一个 Git 仓库，拿两份文件就能比较。
    private static String runGitNoIndexDiff(Path leftFile, Path rightFile, String relPath) {
        ProcessBuilder builder = new ProcessBuilder(List.of("git", "-c", "core.quotePath=false", "diff", "--no-index",
            "--no-color", "--no-ext-diff", "--unified=3", "--", leftFile.toString(), rightFile.toString()));
        try {
            ProcessSupport.CapturedOutput output = ProcessSupport.captureUtf8(builder, GIT_DIFF_TIMEOUT,
                MAX_GIT_OUTPUT_BYTES);
            // git diff 返回 1 只是说明文件有差异，仍然可以读取输出。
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

    /** 把 Git 输出的两条本机路径统一换成工作区里的相对路径。 */
    static String normalizeGitDiffHeaders(String raw, String relPath) {
        if (raw == null || raw.isBlank()) {
            return "";
        }
        StringBuilder out = new StringBuilder(raw.length());
        boolean inHunk = false;
        for (String line : raw.replace("\r\n", "\n").split("\n", -1)) {
            // 只改第一段差异正文之前的文件头，代码里的相似内容要原样保留。
            if (!inHunk && line.startsWith("warning: ")) continue;
            if (!inHunk && line.startsWith("diff --git ")) {
                out.append("diff --git a/").append(relPath).append(" b/").append(relPath).append('\n');
                continue;
            }
            if (!inHunk && (line.startsWith("--- ") || line.startsWith("+++ "))) {
                out.append(line.startsWith("--- ") ? "--- a/" : "+++ b/").append(relPath).append('\n');
                continue;
            }
            if (!inHunk && line.startsWith("@@")) inHunk = true;
            out.append(line).append('\n');
        }
        return out.toString().stripTrailing();
    }

    /** 按相对路径收集普通文件，达到扫描上限时通知页面结果可能不全。 */
    private static boolean scanFiles(Path root, Map<String, Path> files) {
        boolean[] truncated = new boolean[] {false};
        try {
            Files.walkFileTree(root, new SimpleFileVisitor<>() {
                @Override
                public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) {
                    Path name = dir.getFileName();
                    // 跳过链接和不参与比较的目录，避免读到工作区外的内容。
                    if (!dir.equals(root)
                        && (Files.isSymbolicLink(dir) || (name != null && IGNORED_DIRS.contains(name.toString())))) {
                        return FileVisitResult.SKIP_SUBTREE;
                    }
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) {
                    Path name = file.getFileName();
                    // 工作树里的 .git 也可能是指向仓库的普通文件，要单独排除。
                    if (Files.isSymbolicLink(file) || !Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)
                        || (name != null && ".git".equals(name.toString()))) {
                        return FileVisitResult.CONTINUE;
                    }
                    if (files.size() >= MAX_SCANNED_FILES) {
                        truncated[0] = true;
                        return FileVisitResult.TERMINATE;
                    }
                    // 用统一的斜杠当键，便于匹配两边的同名文件。
                    files.put(root.relativize(file).toString().replace('\\', '/'), file);
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult visitFileFailed(Path file, IOException exc) {
                    truncated[0] = true;
                    log.debug("跳过不可读取文件 {}: {}", file, exc.getMessage());
                    return FileVisitResult.CONTINUE;
                }
            });
        } catch (IOException e) {
            log.debug("扫描工作区 {} 失败: {}", root, e.getMessage());
            return true;
        }
        return truncated[0];
    }

    /** 大小相同还得逐字节比，读取失败也不能直接判成相同。 */
    private static boolean sameFileContent(Path left, Path right) {
        try {
            return Files.size(left) == Files.size(right) && Files.mismatch(left, right) == -1L;
        } catch (IOException e) {
            log.debug("比较文件内容失败 {} / {}: {}", left, right, e.getMessage());
            return false;
        }
    }

    /** 只有小文本文件才展开逐行差异，大文件和二进制文件只显示状态。 */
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

    /** 优先在一行结束处截断，让用户看得出后面还有内容。 */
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
