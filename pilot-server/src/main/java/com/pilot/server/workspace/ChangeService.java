package com.pilot.server.workspace;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.TimeoutException;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import org.springframework.stereotype.Component;

import com.pilot.core.exec.ProcessSupport;
import com.pilot.core.multi.UnifiedDiff;
import com.pilot.core.nativebridge.PilotNativeGit;
import com.pilot.core.util.Texts;
import com.pilot.kit.util.Checks;

/**
 * 变更审阅：读取工作区的 git 状态与 diff，供界面展示「这次到底改了什么」。
 * 只读操作，不修改仓库；工作区不是 git 仓库时返回 {@code gitRepository=false}。
 */
@Component
public class ChangeService {
    private static final int MAX_DIFF_CHARS = 200_000;
    private static final int MAX_FILE_DIFF_CHARS = 60_000;
    private static final String DIFF_TRUNCATED = "… diff 已截断 …";
    private static final String FILE_DIFF_TRUNCATED = "… 该文件 diff 已截断 …";
    private static final int MAX_UNTRACKED_LINES = 400;
    static final int MAX_TEXT_PREVIEW_BYTES = 512 * 1024;
    static final int MAX_FILES = 500;
    private static final long TIMEOUT_SECONDS = 15;
    /** 单个 git 命令最多收集这么多字节；超出部分读掉但不保留，避免堆被打爆。 */
    private static final int MAX_OUTPUT_BYTES = 4 * 1024 * 1024;
    private static final Pattern HUNK_HEADER = Pattern.compile("^@@ -\\d+(?:,\\d+)? \\+\\d+(?:,\\d+)? @@.*$");

    /**
     * 工作区里的一个改动文件。
     *
     * @param added   相对 HEAD 新增的行数；未跟踪文件按当前内容整文件计
     * @param removed 相对 HEAD 删除的行数
     */
    public record FileChange(String status, String path, int added, int removed) {
    }

    /**
     * @param diff 未暂存改动的 unified diff；仓库不是 git 仓库时为空字符串
     */
    public record ChangeReport(String workspace, boolean gitRepository, List<FileChange> files, String diff,
        boolean truncated, String error) {
    }

    /**
     * 单个文件在本轮运行里的改动。
     *
     * @param status 单字符状态：{@code M}/{@code A}/{@code D}/{@code R}/{@code U}/{@code ??}
     * @param added  新增行数；不可预览的文件可能为 0
     * @param diff   该文件的 unified diff；无内容可展示时为空字符串
     * @param note   无法显示文本差异时给审阅者的说明
     * @param countsKnown 行数是否可信；为 {@code false} 时 0 不是「没改」，界面应显示为未知
     */
    public record RunFileChange(String path, String status, int added, int removed, String diff, String note,
        boolean countsKnown) {
        public RunFileChange(String path, String status, int added, int removed, String diff, String note) {
            this(path, status, added, removed, diff, note, true);
        }

        public RunFileChange(String path, String status, int added, int removed, String diff) {
            this(path, status, added, removed, diff, null, true);
        }
    }

    /** 按运行汇总的改动清单，供对话区像 Codex 那样列出「本轮改了哪些文件」。 */
    public record RunChangeReport(String runId, String workspace, boolean gitRepository, List<RunFileChange> files,
        int added, int removed, boolean truncated, String error, boolean snapshot) {
        public RunChangeReport(String runId, String workspace, boolean gitRepository, List<RunFileChange> files,
            int added, int removed, boolean truncated) {
            this(runId, workspace, gitRepository, files, added, removed, truncated, null, false);
        }
    }

    /**
     * 撤销单个文件失败的原因。
     *
     * @param reason 直接展示给用户的说明（git 报错原文或界面侧的原因）
     */
    public record RestoreFailure(String path, String reason) {
    }

    /**
     * 撤销结果。
     *
     * @param restored 已回退到 HEAD 的已跟踪文件
     * @param deleted  已删除的未跟踪/新增文件
     * @param failed   没能撤销的文件与原因
     * @param error    整体失败（例如不是 git 仓库）时非空，此时三个列表都是空的
     */
    public record RestoreReport(List<String> restored, List<String> deleted, List<RestoreFailure> failed,
        String error) {
    }

    /** 近期单条 Git 提交摘要。 */
    public record CommitEntry(String hash, String shortHash, String subject, String author, String date) {
    }

    /** 近期提交历史查询结果。 */
    public record CommitLogReport(boolean gitRepository, String branch, List<CommitEntry> commits, String error) {
    }

    public record GitBranchReport(boolean gitRepository, String current, List<String> branches, String error) {
    }

    public record GitStashEntry(String reference, String message) {
    }

    public record GitStashReport(boolean gitRepository, List<GitStashEntry> stashes, String error) {
    }

    public record GitOperationResult(boolean ok, String error) {
    }

    /** 变更提交结果。 */
    public record CommitResult(boolean ok, String hash, String shortHash, String subject, List<String> committedPaths,
        String error) {
    }

    /** 自动草拟的提交说明。 */
    public record DraftMessageResult(String message, int fileCount) {
    }

    public ChangeReport inspect(Path workspace) {
        String root = workspace.toString();
        if (!hasGitMetadata(workspace)) {
            return new ChangeReport(root, false, List.of(), "", false, null);
        }
        StatusScan scan = statuses(workspace);
        // 相对 HEAD 取补丁，已暂存的改动才不会在工作区审阅面板里消失。
        boolean head = hasHead(workspace);
        String diff;
        Map<String, int[]> stats;
        var nativeDiff = head && scan.renameSources().isEmpty()
            ? PilotNativeGit.workingDiff(workspace, null, "head", 3).filter(res -> res.gitRepo() && !res.truncated())
            : Optional.<PilotNativeGit.WorkingDiffResult>empty();
        if (nativeDiff.isPresent()) {
            diff = nativeDiff.get().diff();
            stats = new LinkedHashMap<>();
            for (PilotNativeGit.WorkingFileDiff file : nativeDiff.get().files()) {
                stats.put(file.path(), new int[] {file.added(), file.removed()});
            }
        } else {
            ArrayList<String> diffCommand =
                new ArrayList<>(List.of("git", "-c", "core.quotePath=false", "diff", "--no-color", "--no-ext-diff"));
            if (head) {
                diffCommand.add("HEAD");
            }
            diffCommand.add("--");
            diffCommand.add(".");
            diff = stripNoise(exec(workspace, diffCommand));
            // 行数用 numstat，不从可能被截断的补丁正文里数，否则大改动会显示成 +0 −0
            stats = numstat(workspace, head);
        }
        ArrayList<FileChange> files = new ArrayList<>();
        boolean truncated = false;
        for (Map.Entry<String, String> entry : scan.codes().entrySet()) {
            if (files.size() >= MAX_FILES) {
                truncated = true;
                break;
            }
            String path = entry.getKey();
            String code = entry.getValue();
            int[] stat = stats.get(path);
            if (stat == null && countsAsWholeFile(code)) {
                stat = new int[] {countTextLines(workspace.resolve(path)), 0};
            }
            if (stat == null) {
                stat = new int[] {0, 0};
            }
            files.add(new FileChange(code, path, stat[0], stat[1]));
        }
        boolean diffTruncated = diff.length() > MAX_DIFF_CHARS;
        String body = diffTruncated ? completeDiffLines(diff, MAX_DIFF_CHARS) + DIFF_TRUNCATED : diff;
        return new ChangeReport(root, true, List.copyOf(files), body, truncated || diffTruncated, null);
    }

    /**
     * 旧运行没有保存逐行快照时，复查本轮写过的路径相对当前 HEAD 的改动。
     *
     * <p>路径过滤重新做一遍安全校验：清单来自工具参数，不能直接拼进 git pathspec 或文件系统读取。
     * 工作区不是 git 仓库时仍能列出文件，但拿不到行级统计与 diff。
     */
    public RunChangeReport inspectRun(String runId, Path workspace, List<String> paths) {
        Path root = workspace.toAbsolutePath().normalize();
        boolean gitRepository = hasGitMetadata(root);
        List<String> wanted = new ArrayList<>();
        Set<String> seen = new LinkedHashSet<>();
        for (String raw : paths == null ? List.<String>of() : paths) {
            String path = safeRelative(raw);
            if (path != null && seen.add(path)) {
                wanted.add(path);
            }
        }
        if (wanted.isEmpty()) {
            return new RunChangeReport(runId, root.toString(), gitRepository, List.of(), 0, 0, false);
        }
        if (!gitRepository) {
            ArrayList<RunFileChange> files = new ArrayList<RunFileChange>();
            for (String path : wanted) {
                String status = Files.isRegularFile(root.resolve(path)) ? "M" : "D";
                files.add(new RunFileChange(path, status, 0, 0, ""));
            }
            return new RunChangeReport(runId, root.toString(), false, List.copyOf(files), 0, 0, false);
        }
        boolean head = hasHead(root);
        StatusScan scan = statuses(root);
        Map<String, String> statuses = scan.codes();
        // 重命名要连同旧路径一起交给 git，否则 pathspec 会把旧路径排除，重命名检测失效
        Set<String> diffPaths = new LinkedHashSet<>(wanted);
        diffPaths.addAll(scan.renameSources());
        Map<String, String> chunks = diffChunks(root, List.copyOf(diffPaths), head);
        ArrayList<RunFileChange> files = new ArrayList<RunFileChange>();
        int addedTotal = 0;
        int removedTotal = 0;
        RunDiffBudget budget = new RunDiffBudget();
        boolean truncated = false;
        for (String path : wanted) {
            if (files.size() >= MAX_FILES) {
                truncated = true;
                break;
            }
            String status = statuses.get(path);
            String chunk = chunks.get(path);
            if (chunk == null && status == null) {
                // 写过但内容又回到 HEAD 一致，或文件已被删除，不算本轮可见改动
                continue;
            }
            ResolvedPatch resolved =
                resolveFilePatch(root, path, chunk, "??".equals(status) || (!head && "A".equals(status)));
            truncated = truncated || resolved.truncated();
            addedTotal += resolved.added();
            removedTotal += resolved.removed();
            files.add(new RunFileChange(path, status == null ? "M" : status, resolved.added(), resolved.removed(),
                budget.limit(resolved.diff())));
        }
        return new RunChangeReport(runId, root.toString(), true, List.copyOf(files), addedTotal, removedTotal,
            truncated || budget.truncated());
    }

    /** Git worktree 和分离的 Git 目录使用 .git 文件。 */
    static boolean hasGitMetadata(Path workspace) {
        Path marker = workspace.resolve(".git");
        if (Files.isDirectory(marker)) {
            return true;
        }
        if (!Files.isRegularFile(marker)) {
            return false;
        }
        try (InputStream input = Files.newInputStream(marker)) {
            return "gitdir: ".equals(new String(input.readNBytes(8), StandardCharsets.US_ASCII));
        } catch (IOException e) {
            return false;
        }
    }

    static final class RunDiffBudget {
        private int remaining = MAX_DIFF_CHARS;
        private boolean truncated;

        String limit(String text) {
            if (text.length() > MAX_FILE_DIFF_CHARS) {
                text = completeDiffLines(text, MAX_FILE_DIFF_CHARS) + FILE_DIFF_TRUNCATED;
                truncated = true;
            }
            if (text.length() > remaining) {
                String diff = completeDiffLines(text, remaining) + DIFF_TRUNCATED;
                remaining = 0;
                truncated = true;
                return diff;
            }
            remaining -= text.length();
            return text;
        }

        boolean truncated() {
            return truncated;
        }
    }

    /**
     * 单个文件的文本差异。
     *
     * <p>整份补丁有 200k 字符上限，改动很多时后面的文件会被截掉（只剩文件名和行数）。
     * 界面点开这些文件时按需再取一次，避免把整份文件正文当成 diff 展示。
     *
     * @param path 工作区内的相对路径；越界路径直接拒绝
     */
    public FilePatch fileDiff(Path workspace, String path) {
        Path root = workspace.toAbsolutePath().normalize();
        String relative = safeRelative(path);
        Checks.isNotNull(relative, () -> new IllegalArgumentException("路径不在工作区内：" + path));
        if (!hasGitMetadata(root)) {
            return new FilePatch(relative, "M", 0, 0, "", false);
        }
        boolean head = hasHead(root);
        StatusScan scan = statuses(root);
        String status = scan.codes().get(relative);
        if (head && status != null && status.indexOf('R') < 0 && !"??".equals(status)) {
            var nativeSingle = PilotNativeGit.workingDiff(root, List.of(relative), "head", 3)
                .filter(PilotNativeGit.WorkingDiffResult::gitRepo);
            if (nativeSingle.isPresent()) {
                for (PilotNativeGit.WorkingFileDiff file : nativeSingle.get().files()) {
                    if (relative.equals(file.path())) {
                        String rawDiff = file.binary() ? "" : file.diff();
                        boolean truncated = nativeSingle.get().truncated() || rawDiff.length() > MAX_FILE_DIFF_CHARS;
                        String body = completeDiffLines(rawDiff, MAX_FILE_DIFF_CHARS);
                        return new FilePatch(relative, status, file.added(), file.removed(), body, truncated);
                    }
                }
            }
        }
        // 重命名的补丁头写的是旧路径 → 新路径，只带新路径会被 git 过滤掉
        Set<String> wanted = new LinkedHashSet<>();
        wanted.add(relative);
        if (status != null && status.indexOf('R') >= 0) {
            wanted.addAll(scan.renameSources());
        }
        String chunk = diffChunks(root, List.copyOf(wanted), head).get(relative);
        ResolvedPatch resolved = resolveFilePatch(root, relative, chunk,
            "??".equals(status) || "A".equals(status) || (!head && status == null));
        boolean truncated = resolved.truncated() || resolved.diff().length() > MAX_FILE_DIFF_CHARS;
        String body = completeDiffLines(resolved.diff(), MAX_FILE_DIFF_CHARS);
        return new FilePatch(relative, status == null ? "M" : status, resolved.added(), resolved.removed(), body,
            truncated);
    }

    private record ResolvedPatch(String diff, int added, int removed, boolean truncated) {
    }

    private static ResolvedPatch resolveFilePatch(Path root, String path, String chunk, boolean allowSynthetic) {
        if (chunk != null) {
            // 二进制补丁只有一行「Binary files … differ」，没有可读内容
            String text = isBinaryPatch(chunk) ? "" : chunk;
            int[] stat = UnifiedDiff.countChanges(text);
            return new ResolvedPatch(text, stat[0], stat[1], false);
        }
        if (allowSynthetic) {
            // 未跟踪/新增文件不在 git diff 里，按当前内容合成一份全新增补丁
            SyntheticDiff synthetic = untrackedDiff(root.resolve(path), path);
            return new ResolvedPatch(synthetic.text(), synthetic.added(), 0, synthetic.truncated());
        }
        return new ResolvedPatch("", 0, 0, false);
    }

    /** 截断时只保留完整的补丁行，避免半行源码被当成可引用的改动。 */
    private static String completeDiffLines(String diff, int limit) {
        return diff.length() <= limit ? diff : diff.substring(0, diff.lastIndexOf('\n', limit - 1) + 1);
    }

    /**
     * 单文件补丁。
     *
     * @param status    单字符状态，与列表里的徽标一致
     * @param truncated diff 是否因为过大被截断
     */
    public record FilePatch(String path, String status, int added, int removed, String diff, boolean truncated) {
    }

    /**
     * 撤销改动：已跟踪文件回退到 HEAD，未跟踪/新增文件直接删除。
     *
     * <p>这是审阅面板里唯一会写仓库的操作，因此只接受工作区内的相对路径：
     * 越界路径一律剔除，不做任何 git 之外的文件系统操作。
     *
     * @param paths 要撤销的相对路径；{@code all=true} 时忽略该参数，撤销全部改动
     */
    public RestoreReport restore(Path workspace, List<String> paths, boolean all) {
        Path root = workspace.toAbsolutePath().normalize();
        if (!hasGitMetadata(root)) {
            return new RestoreReport(List.of(), List.of(), List.of(), "工作区不是 git 仓库，无法撤销改动");
        }
        StatusScan scan = statuses(root);
        Map<String, String> codes = scan.codes();
        ArrayList<String> restored = new ArrayList<>();
        ArrayList<String> deleted = new ArrayList<>();
        ArrayList<RestoreFailure> failed = new ArrayList<>();
        List<String> wanted;
        if (all) {
            wanted = List.copyOf(codes.keySet());
        } else {
            ArrayList<String> filtered = new ArrayList<>();
            Set<String> seen = new LinkedHashSet<>();
            for (String raw : paths == null ? List.<String>of() : paths) {
                String path = safeRelative(raw);
                if (path == null) {
                    failed.add(new RestoreFailure(String.valueOf(raw), "路径不在工作区内，已拒绝"));
                } else if (seen.add(path)) {
                    filtered.add(path);
                }
            }
            wanted = List.copyOf(filtered);
        }
        if (wanted.isEmpty()) {
            return new RestoreReport(List.of(), List.of(), List.copyOf(failed), null);
        }
        boolean head = hasHead(root);
        for (String path : wanted) {
            String code = codes.get(path);
            if (code == null) {
                failed.add(new RestoreFailure(path, "没有未提交的改动"));
                continue;
            }
            // 未跟踪文件不在 HEAD 里，撤销就是删掉它；新增（A）同理，先出暂存区再删文件
            if ("U".equals(code)) {
                failed.add(new RestoreFailure(path, "文件处于合并冲突状态，请先手动解决冲突，拒绝自动删除"));
                continue;
            }
            if (code.indexOf('?') >= 0 || code.indexOf('A') >= 0) {
                if (code.indexOf('A') >= 0) {
                    run(root, List.of("git", "rm", "--cached", "--force", "--", ":(literal)" + path));
                }
                try {
                    if (Files.deleteIfExists(root.resolve(path))) {
                        deleted.add(path);
                    } else {
                        failed.add(new RestoreFailure(path, "文件已不存在"));
                    }
                } catch (IOException e) {
                    failed.add(new RestoreFailure(path, "删除失败：" + e.getMessage()));
                }
                continue;
            }
            if (!head) {
                failed.add(new RestoreFailure(path, "仓库还没有提交，没有可回退的版本"));
                continue;
            }
            CommandResult result = run(root,
                List.of("git", "restore", "--source=HEAD", "--staged", "--worktree", "--", ":(literal)" + path));
            if (result.exitCode() != 0) {
                // git 2.23 之前没有 restore；路径不在 HEAD 里时也会失败，退回 checkout 再试一次
                result = run(root, List.of("git", "checkout", "HEAD", "--", ":(literal)" + path));
            }
            if (result.exitCode() == 0) {
                restored.add(path);
            } else {
                failed.add(new RestoreFailure(path, firstUsefulError(result.output(), "git 撤销失败")));
            }
        }
        return new RestoreReport(List.copyOf(restored), List.copyOf(deleted), List.copyOf(failed), null);
    }

    /** 丢弃单个已跟踪文件的未暂存改动，不触碰暂存区。 */
    public GitOperationResult discardUnstaged(Path workspace, String rawPath) {
        Path root = workspace.toAbsolutePath().normalize();
        if (!hasGitMetadata(root)) {
            return new GitOperationResult(false, "当前工作区不是 Git 仓库");
        }
        String path = safeRelative(rawPath);
        if (path == null) {
            return new GitOperationResult(false, "路径不在工作区内，已拒绝");
        }
        String code = statuses(root).codes().get(path);
        if (code == null) {
            return new GitOperationResult(false, "该文件没有未提交改动");
        }
        if ("U".equals(code)) {
            return new GitOperationResult(false, "文件处于合并冲突状态，请先手动解决冲突，拒绝自动删除");
        }
        if ("??".equals(code)) {
            return new GitOperationResult(false, "未跟踪的新文件不支持放弃未暂存改动");
        }
        if (run(root, List.of("git", "diff", "--quiet", "--", ":(literal)" + path)).exitCode() == 0) {
            return new GitOperationResult(false, "该文件没有未暂存改动");
        }
        CommandResult result = run(root, List.of("git", "restore", "--worktree", "--", ":(literal)" + path));
        if (result.exitCode() != 0) {
            // 兼容 git 2.23 之前无 restore 子命令的环境
            result = run(root, List.of("git", "checkout", "--", ":(literal)" + path));
        }
        return result.exitCode() == 0 ? new GitOperationResult(true, null)
            : new GitOperationResult(false, firstUsefulError(result.output(), "放弃文件改动失败"));
    }

    /** 仅将单个已跟踪文件中的指定 Hunk 块加入暂存区（git add -p 等效块级接受）。 */
    public GitOperationResult stageHunk(Path workspace, String rawPath, String rawHunkPatch) {
        HunkContext target = prepareHunk(workspace, rawPath, rawHunkPatch, "未跟踪的新文件不支持按块暂存");
        if (target.error() != null) {
            return target.error();
        }
        if (runWithStdin(target.root(),
            List.of("git", "apply", "--cached", "--reverse", "--check", "--recount", "--whitespace=nowarn", "-"),
            target.patch()).exitCode() == 0) {
            return new GitOperationResult(true, null);
        }
        CommandResult result = runWithStdin(target.root(),
            List.of("git", "apply", "--cached", "--recount", "--whitespace=nowarn", "-"), target.patch());
        return result.exitCode() == 0 ? new GitOperationResult(true, null)
            : new GitOperationResult(false, firstUsefulError(result.output(), "暂存此改动块失败"));
    }

    /** 仅将单个已跟踪文件中的指定 Hunk 块从暂存区移回未暂存区，保留工作区内容。 */
    public GitOperationResult unstageHunk(Path workspace, String rawPath, String rawHunkPatch) {
        HunkContext target = prepareHunk(workspace, rawPath, rawHunkPatch, "未跟踪的新文件不支持按块取消暂存");
        if (target.error() != null) {
            return target.error();
        }
        CommandResult result = runWithStdin(target.root(),
            List.of("git", "apply", "--cached", "--reverse", "--recount", "--whitespace=nowarn", "-"), target.patch());
        return result.exitCode() == 0 ? new GitOperationResult(true, null)
            : new GitOperationResult(false, firstUsefulError(result.output(), "取消暂存此改动块失败"));
    }

    /** 仅反向撤销单个已跟踪文件中的指定 Hunk 块（支持未暂存与已暂存块），保留同文件其他改动。 */
    public GitOperationResult discardHunk(Path workspace, String rawPath, String rawHunkPatch) {
        HunkContext target = prepareHunk(workspace, rawPath, rawHunkPatch, "未跟踪的新文件不支持按块撤销");
        if (target.error() != null) {
            return target.error();
        }
        boolean stagedInIndex = runWithStdin(target.root(),
            List.of("git", "apply", "--cached", "--reverse", "--check", "--recount", "--whitespace=nowarn", "-"),
            target.patch()).exitCode() == 0;
        if (stagedInIndex) {
            CommandResult unstage = runWithStdin(target.root(),
                List.of("git", "apply", "--cached", "--reverse", "--recount", "--whitespace=nowarn", "-"),
                target.patch());
            if (unstage.exitCode() != 0) {
                return new GitOperationResult(false, firstUsefulError(unstage.output(), "撤销此已暂存改动块失败"));
            }
            if (runWithStdin(target.root(),
                List.of("git", "apply", "--reverse", "--check", "--recount", "--whitespace=nowarn", "-"),
                target.patch()).exitCode() == 0) {
                CommandResult worktree = runWithStdin(target.root(),
                    List.of("git", "apply", "--reverse", "--recount", "--whitespace=nowarn", "-"), target.patch());
                if (worktree.exitCode() != 0) {
                    runWithStdin(target.root(),
                        List.of("git", "apply", "--cached", "--recount", "--whitespace=nowarn", "-"), target.patch());
                    return new GitOperationResult(false, firstUsefulError(worktree.output(), "撤销工作区改动块失败"));
                }
            }
            return new GitOperationResult(true, null);
        }
        CommandResult result = runWithStdin(target.root(),
            List.of("git", "apply", "--reverse", "--recount", "--whitespace=nowarn", "-"), target.patch());
        return result.exitCode() == 0 ? new GitOperationResult(true, null)
            : new GitOperationResult(false, firstUsefulError(result.output(), "撤销此改动块失败"));
    }

    private HunkContext prepareHunk(Path workspace, String rawPath, String rawHunkPatch, String untrackedError) {
        Path root = workspace.toAbsolutePath().normalize();
        if (!hasGitMetadata(root)) {
            return HunkContext.fail(new GitOperationResult(false, "当前工作区不是 Git 仓库"));
        }
        String path = safeRelative(rawPath);
        if (path == null || path.indexOf('\n') >= 0 || path.indexOf('\r') >= 0) {
            return HunkContext.fail(new GitOperationResult(false, "路径不在工作区内，已拒绝"));
        }
        if (rawHunkPatch == null || rawHunkPatch.isBlank() || rawHunkPatch.length() > 512 * 1024) {
            return HunkContext.fail(new GitOperationResult(false, "差异块内容无效"));
        }
        String normalizedHunk = rawHunkPatch.replace("\r\n", "\n").replace('\r', '\n');
        String[] hunkLines = normalizedHunk.split("\n", -1);
        int effectiveLen = hunkLines.length;
        while (effectiveLen > 1 && hunkLines[effectiveLen - 1].isEmpty()) {
            effectiveLen--;
        }
        if (effectiveLen < 2 || !HUNK_HEADER.matcher(hunkLines[0]).matches()) {
            return HunkContext.fail(new GitOperationResult(false, "仅支持标准的单个差异块操作"));
        }
        for (int i = 1; i < effectiveLen; i++) {
            String line = hunkLines[i];
            if (line.isEmpty()) {
                continue;
            }
            char prefix = line.charAt(0);
            if (prefix != ' ' && prefix != '+' && prefix != '-' && prefix != '\\') {
                return HunkContext.fail(new GitOperationResult(false, "差异块包含非法文件头或多块内容，已拒绝"));
            }
        }
        StringBuilder cleanHunk = new StringBuilder(normalizedHunk.length() + 1);
        for (int i = 0; i < effectiveLen; i++) {
            cleanHunk.append(hunkLines[i]).append('\n');
        }
        String code = statuses(root).codes().get(path);
        if (code == null) {
            return HunkContext.fail(new GitOperationResult(false, "该文件没有未提交改动"));
        }
        if ("U".equals(code)) {
            return HunkContext.fail(new GitOperationResult(false, "文件处于合并冲突状态，请先手动解决冲突"));
        }
        if ("??".equals(code)) {
            return HunkContext.fail(new GitOperationResult(false, untrackedError));
        }
        boolean needsQuote = path.contains(" ") || path.contains("\t") || path.contains("\"") || path.contains("\\");
        String escaped = path.replace("\\", "\\\\").replace("\"", "\\\"");
        String aPath = needsQuote ? "\"a/" + escaped + "\"" : "a/" + path;
        String bPath = needsQuote ? "\"b/" + escaped + "\"" : "b/" + path;
        String patch = "diff --git " + aPath + " " + bPath + "\n--- " + aPath + "\n+++ " + bPath + "\n" + cleanHunk;
        return new HunkContext(root, path, code, patch, null);
    }

    private record HunkContext(Path root, String path, String code, String patch, GitOperationResult error) {
        private static HunkContext fail(GitOperationResult error) {
            return new HunkContext(null, null, null, null, error);
        }
    }

    /** 把工具给的展示路径收敛成工作区内的相对路径；越界或绝对路径一律拒绝。 */
    private static String safeRelative(String raw) {
        if (raw == null) {
            return null;
        }
        String path = raw.replace('\\', '/').strip();
        while (path.startsWith("./")) {
            path = path.substring(2);
        }
        if (path.isEmpty() || path.startsWith("/") || path.matches("^[A-Za-z]:.*")) {
            return null;
        }
        for (String part : path.split("/")) {
            if ("..".equals(part)) {
                return null;
            }
        }
        return path;
    }

    /** @param renameSources 重命名的旧路径，取 diff 时要一并带上 */
    private record StatusScan(Map<String, String> codes, List<String> renameSources) {
    }

    /**
     * 整个仓库的 porcelain 状态，再按期望路径过滤。
     *
     * <p>不能把 pathspec 传给 {@code git status}：一旦限定路径，git 会关掉重命名检测，
     * 重命名就退化成「删除 + 新增」，状态和 diff 都对不上。
     */
    private static StatusScan statuses(Path root) {
        var nativeStatus = PilotNativeGit.statusPorcelain(root, MAX_FILES * 2, true);
        if (nativeStatus.isPresent()) {
            PilotNativeGit.StatusResult res = nativeStatus.get();
            if (res.gitRepo() && !res.truncated() && !res.possibleRename()) {
                Map<String, String> mapped = new LinkedHashMap<>();
                for (PilotNativeGit.StatusEntry entry : res.entries()) {
                    mapped.put(entry.path(), statusCode(entry.porcelain().strip()));
                }
                return new StatusScan(mapped, List.of());
            }
        }
        String output =
            exec(root, List.of("git", "-c", "core.quotePath=false", "status", "--porcelain=v1", "-z", "-uall"));
        Map<String, String> result = new LinkedHashMap<>();
        List<String> renameSources = new ArrayList<>();
        String[] tokens = output.split("\u0000", -1);
        for (int i = 0; i < tokens.length; i++) {
            String token = tokens[i];
            if (token.length() < 4) {
                continue;
            }
            String raw = token.substring(0, 2).strip();
            result.put(token.substring(3), statusCode(raw));
            if (raw.indexOf('R') >= 0 || raw.indexOf('C') >= 0) {
                // 重命名/复制条目后面还跟着原路径
                if (i + 1 < tokens.length && !tokens[i + 1].isEmpty()) {
                    renameSources.add(tokens[++i]);
                }
            }
        }
        return new StatusScan(result, List.copyOf(renameSources));
    }

    /** 两列状态合并成一个：重命名 &gt; 新增 &gt; 删除 &gt; 冲突 &gt; 修改，便于界面单字符展示。 */
    private static String statusCode(String raw) {
        if (raw.isEmpty()) {
            return "?";
        }
        if (raw.indexOf('U') >= 0 || "AA".equals(raw) || "DD".equals(raw) || "AU".equals(raw) || "UA".equals(raw)
            || "DU".equals(raw) || "UD".equals(raw)) {
            return "U";
        }
        if (raw.indexOf('R') >= 0) {
            return "R";
        }
        if (raw.indexOf('A') >= 0) {
            return "A";
        }
        if (raw.indexOf('D') >= 0) {
            return "D";
        }
        if (raw.indexOf('?') >= 0) {
            return "??";
        }
        return raw.strip();
    }

    /** 一次 git diff 取全部文件的补丁，再按文件头切开；路径用字面量 pathspec，避免被当成通配符。 */
    private static Map<String, String> diffChunks(Path root, List<String> paths, boolean head) {
        ArrayList<String> command = new ArrayList<>(
            List.of("git", "-c", "core.quotePath=false", "diff", "--no-color", "--no-ext-diff", "--unified=3"));
        // 相对 HEAD 比较：已暂存（git add）的改动也要算进来；仓库还没有提交时退回工作区 diff
        if (head) {
            command.add("HEAD");
        }
        String output = exec(root, withPathspec(command, paths));
        Map<String, String> chunks = new LinkedHashMap<>();
        String current = null;
        StringBuilder buffer = new StringBuilder();
        for (String line : output.split("\n", -1)) {
            if (line.startsWith("diff --git ")) {
                if (current != null) {
                    chunks.put(current, buffer.toString());
                }
                current = matchPath(line, paths);
                buffer.setLength(0);
                if (current == null) {
                    continue;
                }
            }
            if (current != null) {
                buffer.append(line).append('\n');
            }
        }
        if (current != null) {
            chunks.put(current, buffer.toString());
        }
        return chunks;
    }

    /**
     * 把 {@code diff --git} 头对回期望路径：同名改动直接比字符串，
     * 重命名/复制则是 {@code a/旧路径 b/新路径}，取 {@code b/} 之后的部分比对。
     */
    private static String matchPath(String header, List<String> paths) {
        for (String path : paths) {
            if (header.equals("diff --git a/" + path + " b/" + path)) {
                return path;
            }
        }
        int marker = header.lastIndexOf(" b/");
        if (marker < 0) {
            return null;
        }
        String target = header.substring(marker + 3);
        for (String path : paths) {
            if (path.equals(target)) {
                return path;
            }
        }
        return null;
    }

    /**
     * 每个改动文件的增删行数。有提交时相对 HEAD（暂存和工作区都算），
     * 还没有提交时只看暂存区。未跟踪文件不在这份输出里，调用方另行数行。
     */
    private static Map<String, int[]> numstat(Path root, boolean head) {
        ArrayList<String> command = new ArrayList<>(
            List.of("git", "-c", "core.quotePath=false", "diff", "--numstat", "--no-color", "--no-ext-diff"));
        if (head) {
            command.add("HEAD");
        } else {
            command.add("--cached");
        }
        command.add("--");
        command.add(".");
        return parseNumstat(exec(root, command));
    }

    private static Map<String, int[]> parseNumstat(String output) {
        Map<String, int[]> result = new LinkedHashMap<>();
        if (output == null || output.isBlank()) {
            return result;
        }
        for (String line : output.lines().toList()) {
            String[] parts = line.split("\t", 3);
            if (parts.length < 3 || parts[2].isBlank()) {
                continue;
            }
            result.put(renameDestination(parts[2].strip()), new int[] {parseStat(parts[0]), parseStat(parts[1])});
        }
        return result;
    }

    /** 二进制文件的 numstat 是 {@code -}，按 0 行计，避免界面把「没法数」显示成异常。 */
    private static int parseStat(String raw) {
        if (raw == null || raw.isBlank() || "-".equals(raw)) {
            return 0;
        }
        try {
            return Math.max(0, Integer.parseInt(raw.trim()));
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    /**
     * numstat 的重命名有两种写法：{@code old => new}，或 {@code dir/{old => new}.java}。
     * 界面列表用的是新路径，这里收成同一个键。
     */
    private static String renameDestination(String path) {
        int arrow = path.indexOf(" => ");
        if (arrow < 0) {
            return path;
        }
        int open = path.indexOf('{');
        int close = path.lastIndexOf('}');
        if (open >= 0 && close > arrow) {
            String inner = path.substring(open + 1, close);
            int innerArrow = inner.indexOf(" => ");
            String dest = innerArrow < 0 ? inner : inner.substring(innerArrow + 4);
            return path.substring(0, open) + dest + path.substring(close + 1);
        }
        return path.substring(arrow + 4);
    }

    /** 未跟踪或新增、且 numstat 里没有这一条时，按当前文件内容整份计为新增。 */
    private static boolean countsAsWholeFile(String code) {
        return code.indexOf('?') >= 0 || code.indexOf('A') >= 0;
    }

    /** 未跟踪文件的行数。过大或二进制不硬读，避免审阅面板被一个大文件拖住。 */
    private static int countTextLines(Path absolute) {
        try {
            if (!Files.isRegularFile(absolute) || Files.size(absolute) > MAX_TEXT_PREVIEW_BYTES || isBinary(absolute)) {
                return 0;
            }
            try (Stream<String> stream = Files.lines(absolute, StandardCharsets.UTF_8)) {
                return (int)Math.min(Integer.MAX_VALUE, stream.count());
            }
        } catch (IOException | UncheckedIOException e) {
            return 0;
        }
    }

    private static boolean hasHead(Path root) {
        var info = PilotNativeGit.repoInfo(root);
        if (info.isPresent() && info.get().gitRepo()) {
            return !info.get().headSha().isBlank();
        }
        return !exec(root, List.of("git", "rev-parse", "--verify", "--quiet", "HEAD")).isBlank();
    }

    private static List<String> withPathspec(List<String> command, List<String> paths) {
        ArrayList<String> full = new ArrayList<>(command);
        full.add("--");
        for (String path : paths) {
            full.add(":(literal)" + path);
        }
        return full;
    }

    /** git 对二进制文件只给一行 {@code Binary files a/x and b/x differ}，没有可展示的文本。 */
    private static boolean isBinaryPatch(String chunk) {
        return chunk.startsWith("Binary files ") || chunk.contains("\nBinary files ");
    }

    /** 文本文件里出现 NUL 一律按二进制处理：不合成 diff，避免把乱码塞进对话区。 */
    private static boolean isBinary(Path path) {
        try (InputStream input = Files.newInputStream(path)) {
            return Texts.isBinary(input.readNBytes(Texts.BINARY_SAMPLE_BYTES));
        } catch (IOException e) {
            return true;
        }
    }

    /** 合成补丁：{@code added} 是文件的真实行数，{@code text} 只保留前 {@value #MAX_UNTRACKED_LINES} 行。 */
    private record SyntheticDiff(String text, int added, boolean truncated) {
    }

    /** 新增文件：git diff 看不到它，按当前内容合成一份全「+」的补丁。 */
    private static SyntheticDiff untrackedDiff(Path absolute, String path) {
        if (!Files.isRegularFile(absolute, LinkOption.NOFOLLOW_LINKS)) {
            return new SyntheticDiff("", 0, false);
        }
        String text;
        try {
            if (Files.size(absolute) > MAX_TEXT_PREVIEW_BYTES) {
                return isBinary(absolute) ? new SyntheticDiff("", 0, false)
                    : new SyntheticDiff(FILE_DIFF_TRUNCATED, 0, true);
            }
            byte[] bytes = Files.readAllBytes(absolute);
            if (Texts.isBinary(bytes)) {
                return new SyntheticDiff("", 0, false);
            }
            text = new String(bytes, StandardCharsets.UTF_8);
        } catch (IOException e) {
            return new SyntheticDiff("", 0, false);
        }
        List<String> lines = text.lines().toList();
        List<String> shown = lines.subList(0, Math.min(lines.size(), MAX_UNTRACKED_LINES));
        StringBuilder out = new StringBuilder();
        out.append("diff --git a/").append(path).append(" b/").append(path).append('\n');
        out.append("new file mode 100644\n");
        out.append("--- /dev/null\n");
        out.append("+++ b/").append(path).append('\n');
        out.append("@@ -0,0 +1,").append(lines.size()).append(" @@\n");
        for (String line : shown) {
            out.append('+').append(line).append('\n');
        }
        boolean truncated = lines.size() > shown.size();
        if (truncated) {
            out.append("… 已省略 ").append(lines.size() - shown.size()).append(" 行 …\n");
        }
        return new SyntheticDiff(out.toString(), lines.size(), truncated);
    }

    /** 去掉 git 输出里与 diff 无关的告警行（例如 Windows 的 LF/CRLF 提示）。 */
    private static String stripNoise(String text) {
        if (text == null || text.isEmpty()) {
            return "";
        }
        StringBuilder out = new StringBuilder(text.length());
        for (String line : text.split("\n", -1)) {
            if (line.startsWith("warning: ")) {
                continue;
            }
            if (!out.isEmpty()) {
                out.append('\n');
            }
            out.append(line);
        }
        return out.toString();
    }

    /** 读取本地分支。 */
    public GitBranchReport branches(Path workspace) {
        Path root = workspace.toAbsolutePath().normalize();
        if (!hasGitMetadata(root)) {
            return new GitBranchReport(false, "", List.of(), null);
        }
        CommandResult currentResult = run(root, List.of("git", "branch", "--show-current"));
        CommandResult branchResult =
            run(root, List.of("git", "for-each-ref", "--format=%(refname:short)", "refs/heads"));
        if (currentResult.exitCode() != 0 || branchResult.exitCode() != 0) {
            return new GitBranchReport(true, "", List.of(),
                firstUsefulError(branchResult.output(), currentResult.output()));
        }
        String current = currentResult.output().strip();
        String output = branchResult.output();
        return new GitBranchReport(true, current, output.lines().filter(line -> !line.isBlank()).toList(), null);
    }

    /** 切换至现有本地分支，分支名经白名单校验并作为独立参数传递，避免参数注入或 shell 解析。 */
    public GitOperationResult switchBranch(Path workspace, String branch) {
        if (branch == null) {
            return new GitOperationResult(false, "分支名无效");
        }
        String target = branch.strip();
        if (target.isEmpty() || target.startsWith("-") || target.indexOf('\n') >= 0 || target.indexOf('\r') >= 0
            || target.indexOf('\0') >= 0) {
            return new GitOperationResult(false, "分支名无效");
        }
        GitBranchReport report = branches(workspace);
        if (!report.gitRepository()) {
            return new GitOperationResult(false, "当前工作区不是 Git 仓库");
        }
        if (report.error() != null) {
            return new GitOperationResult(false, report.error());
        }
        if (!report.branches().contains(target)) {
            return new GitOperationResult(false, "本地分支不存在：" + target);
        }
        return gitOperation(workspace, List.of("git", "switch", "--", target));
    }

    /** 列出工作区 stash。 */
    public GitStashReport stashes(Path workspace) {
        Path root = workspace.toAbsolutePath().normalize();
        if (!hasGitMetadata(root)) {
            return new GitStashReport(false, List.of(), null);
        }
        CommandResult result = run(root, List.of("git", "stash", "list", "--format=%gd%x09%gs"));
        if (result.exitCode() != 0) {
            return new GitStashReport(true, List.of(), firstUsefulError(result.output(), "读取 stash 失败"));
        }
        String output = result.output();
        List<GitStashEntry> entries = output.lines().filter(line -> !line.isBlank()).map(line -> {
            String[] parts = line.split("\t", 2);
            return new GitStashEntry(parts[0], parts.length > 1 ? parts[1] : "");
        }).toList();
        return new GitStashReport(true, entries, null);
    }

    public GitOperationResult stashPush(Path workspace, String message) {
        Path root = workspace.toAbsolutePath().normalize();
        if (!hasGitMetadata(root)) {
            return new GitOperationResult(false, "当前工作区不是 Git 仓库");
        }
        List<String> command = new ArrayList<>(List.of("git", "stash", "push"));
        if (message != null && !message.isBlank()) {
            String cleaned = message.replace('\r', ' ').replace('\n', ' ').strip();
            if (!cleaned.isEmpty()) {
                command.addAll(List.of("-m", cleaned));
            }
        }
        CommandResult result = run(root, command);
        if (result.exitCode() != 0) {
            return new GitOperationResult(false,
                firstUsefulError(result.output(), "保存 stash 失败（退出码 " + result.exitCode() + "）"));
        }
        if (result.output() != null && result.output().toLowerCase(Locale.ROOT).contains("no local changes to save")) {
            return new GitOperationResult(false, "当前没有可暂存的本地改动");
        }
        return new GitOperationResult(true, null);
    }

    public GitOperationResult stashPop(Path workspace, String reference) {
        if (reference == null || !reference.matches("stash@\\{[0-9]+\\}")) {
            return new GitOperationResult(false, "stash 引用无效");
        }
        return gitOperation(workspace, List.of("git", "stash", "pop", reference));
    }

    private GitOperationResult gitOperation(Path workspace, List<String> command) {
        Path root = workspace.toAbsolutePath().normalize();
        if (!hasGitMetadata(root)) {
            return new GitOperationResult(false, "当前工作区不是 Git 仓库");
        }
        CommandResult result = run(root, command);
        return result.exitCode() == 0 ? new GitOperationResult(true, null) : new GitOperationResult(false,
            firstUsefulError(result.output(), "Git 操作失败（退出码 " + result.exitCode() + "）"));
    }

    /** 读取近期提交历史与当前分支名。非 Git 仓库或尚无提交时返回空列表而非报错。 */
    public CommitLogReport log(Path workspace, int limit) {
        Path root = workspace.toAbsolutePath().normalize();
        if (!hasGitMetadata(root)) {
            return new CommitLogReport(false, "", List.of(), null);
        }
        int clamped = Math.max(1, Math.min(50, limit <= 0 ? 15 : limit));
        var nativeLog = PilotNativeGit.logRecent(root, clamped).filter(PilotNativeGit.LogResult::gitRepo);
        if (nativeLog.isPresent()) {
            PilotNativeGit.LogResult res = nativeLog.get();
            String branchLabel = res.branch().isBlank() && !res.headSha().isBlank() ? "HEAD" : res.branch();
            List<CommitEntry> entries = res.commits().stream()
                .map(c -> new CommitEntry(c.sha(), c.shortSha(), c.subject(), c.author(), c.isoDate())).toList();
            return new CommitLogReport(true, branchLabel, entries, null);
        }
        String branch = "";
        CommandResult branchRes = run(root, List.of("git", "symbolic-ref", "--short", "HEAD"));
        if (branchRes.exitCode() == 0 && !branchRes.output().isBlank()) {
            branch = branchRes.output().strip();
        } else {
            CommandResult headRef = run(root, List.of("git", "rev-parse", "--abbrev-ref", "HEAD"));
            if (headRef.exitCode() == 0 && !headRef.output().isBlank()) {
                branch = headRef.output().strip();
            }
        }
        if (!hasHead(root)) {
            return new CommitLogReport(true, branch, List.of(), null);
        }
        CommandResult logRes = run(root, List.of("git", "-c", "core.quotePath=false", "log", "-n",
            Integer.toString(clamped), "--pretty=format:%H%x1f%h%x1f%s%x1f%an%x1f%aI"));
        if (logRes.exitCode() != 0) {
            return new CommitLogReport(true, branch, List.of(),
                logRes.output().isBlank() ? "读取提交历史失败" : logRes.output().strip());
        }
        List<CommitEntry> entries = new ArrayList<>();
        for (String line : logRes.output().lines().toList()) {
            if (line.isBlank()) {
                continue;
            }
            String[] parts = line.split("\u001f", -1);
            if (parts.length >= 5) {
                entries.add(new CommitEntry(parts[0], parts[1], parts[2], parts[3], parts[4]));
            }
        }
        return new CommitLogReport(true, branch, List.copyOf(entries), null);
    }

    /** 根据选中改动在本地确定性草拟简洁中文提交说明（无需模型 API Key）。 */
    public DraftMessageResult draftCommitMessage(Path workspace, List<String> rawPaths, boolean all) {
        ChangeReport report = inspect(workspace);
        if (!report.gitRepository() || report.files().isEmpty()) {
            return new DraftMessageResult("", 0);
        }
        Set<String> filter = new LinkedHashSet<>();
        if (!all && rawPaths != null) {
            for (String raw : rawPaths) {
                String safe = safeRelative(raw);
                if (safe != null) {
                    filter.add(safe);
                }
            }
        }
        List<FileChange> selected = all || filter.isEmpty() ? report.files()
            : report.files().stream().filter(file -> filter.contains(file.path())).toList();
        if (selected.isEmpty()) {
            return new DraftMessageResult("", 0);
        }
        long added = selected.stream().filter(f -> f.status().contains("?") || f.status().contains("A")).count();
        long deleted = selected.stream().filter(f -> f.status().contains("D")).count();
        String verb = added == selected.size() ? "新增" : (deleted == selected.size() ? "移除" : "更新");
        String title;
        if (selected.size() == 1) {
            title = verb + " " + fileNameOf(selected.getFirst().path());
        } else {
            String area = commonArea(selected);
            title = area.isEmpty() ? verb + " " + selected.size() + " 个文件改动"
                : verb + " " + area + " 中的 " + selected.size() + " 个文件";
        }
        StringBuilder body = new StringBuilder(title);
        if (selected.size() > 1) {
            body.append("\n");
            int shown = Math.min(6, selected.size());
            for (int i = 0; i < shown; i++) {
                FileChange file = selected.get(i);
                body.append("\n- ").append(file.path());
            }
            if (selected.size() > shown) {
                body.append("\n- 其余 ").append(selected.size() - shown).append(" 个文件");
            }
        }
        return new DraftMessageResult(body.toString(), selected.size());
    }

    /**
     * 暂存并提交选中文件或全部改动。
     *
     * <p>提交信息通过 stdin 传给 {@code git commit -F -}，避免跨平台命令行转义与注入风险；
     * 绝不跳过钩子（无 {@code --no-verify}），也不覆盖已有提交（无 {@code --amend}）。
     */
    public CommitResult commit(Path workspace, List<String> rawPaths, boolean all, String message) {
        Path root = workspace.toAbsolutePath().normalize();
        if (!hasGitMetadata(root)) {
            return new CommitResult(false, "", "", "", List.of(), "当前工作区不是 Git 仓库");
        }
        String cleanMessage = message == null ? "" : message.strip();
        if (cleanMessage.isEmpty()) {
            return new CommitResult(false, "", "", "", List.of(), "提交说明不能为空");
        }
        if (cleanMessage.length() > 4000) {
            return new CommitResult(false, "", "", "", List.of(), "提交说明不能超过 4000 个字符");
        }
        List<String> targetPaths = new ArrayList<>();
        if (!all) {
            Set<String> seen = new LinkedHashSet<>();
            for (String raw : rawPaths == null ? List.<String>of() : rawPaths) {
                String safe = safeRelative(raw);
                if (safe == null) {
                    return new CommitResult(false, "", "", "", List.of(), "路径不在工作区内：" + raw);
                }
                if (seen.add(safe)) {
                    targetPaths.add(safe);
                }
            }
            if (targetPaths.isEmpty()) {
                return new CommitResult(false, "", "", "", List.of(), "请先选择至少一个要提交的文件");
            }
        }
        List<String> addCmd =
            all ? List.of("git", "add", "-A") : withPathspec(List.of("git", "add", "-A"), targetPaths);
        CommandResult addRes = run(root, addCmd);
        if (addRes.exitCode() != 0) {
            return new CommitResult(false, "", "", "", List.of(),
                "暂存文件失败：" + firstUsefulError(addRes.output(), "git add 退出码 " + addRes.exitCode()));
        }
        List<String> commitCmd = all ? List.of("git", "commit", "-F", "-")
            : withPathspec(List.of("git", "commit", "--only", "-F", "-"), targetPaths);
        CommandResult commitRes = runWithStdin(root, commitCmd, cleanMessage + "\n");
        if (commitRes.exitCode() != 0) {
            String reason = firstUsefulError(commitRes.output(), "git commit 退出码 " + commitRes.exitCode());
            return new CommitResult(false, "", "", "", List.of(), "提交失败：" + reason);
        }
        String hash = exec(root, List.of("git", "rev-parse", "HEAD")).strip();
        String shortHash = exec(root, List.of("git", "rev-parse", "--short", "HEAD")).strip();
        String subject = cleanMessage.lines().findFirst().orElse(cleanMessage);
        return new CommitResult(true, hash, shortHash, subject, List.copyOf(targetPaths), null);
    }

    private static String fileNameOf(String path) {
        int slash = Math.max(path.lastIndexOf('/'), path.lastIndexOf('\\'));
        return slash >= 0 ? path.substring(slash + 1) : path;
    }

    private static String commonArea(List<FileChange> files) {
        String first = topSegment(files.getFirst().path());
        if (first.isEmpty()) {
            return "";
        }
        for (int i = 1; i < files.size(); i++) {
            if (!first.equals(topSegment(files.get(i).path()))) {
                return "";
            }
        }
        return first;
    }

    private static String topSegment(String path) {
        int slash = path.indexOf('/');
        return slash > 0 ? path.substring(0, slash) : "";
    }

    private static String firstUsefulError(String output, String fallback) {
        if (output == null || output.isBlank()) {
            return fallback;
        }
        List<String> lines =
            output.lines().map(String::strip).filter(l -> !l.isEmpty() && !l.startsWith("warning: ")).limit(4).toList();
        return lines.isEmpty() ? fallback : String.join("；", lines);
    }

    private static CommandResult runWithStdin(Path workspace, List<String> command, String stdinText) {
        var builder = new ProcessBuilder(command).directory(workspace.toFile());
        try {
            var result = ProcessSupport.captureUtf8WithStdin(builder, stdinText.getBytes(StandardCharsets.UTF_8),
                Duration.ofSeconds(TIMEOUT_SECONDS), MAX_OUTPUT_BYTES);
            return new CommandResult(result.exitCode(), result.output());
        } catch (TimeoutException e) {
            return new CommandResult(-1, "Git 命令执行超时");
        } catch (IOException e) {
            return new CommandResult(-1, e.getMessage() == null ? "无法启动 git" : e.getMessage());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return new CommandResult(-1, "操作被中断");
        }
    }

    /** @param exitCode 超时或启动失败时为 -1，{@code output} 可能为空 */
    private record CommandResult(int exitCode, String output) {
    }

    private static String exec(Path workspace, List<String> command) {
        return run(workspace, command).output();
    }

    private static CommandResult run(Path workspace, List<String> command) {
        var builder = new ProcessBuilder(command).directory(workspace.toFile());
        try {
            var result = ProcessSupport.captureUtf8(builder, Duration.ofSeconds(TIMEOUT_SECONDS), MAX_OUTPUT_BYTES);
            return new CommandResult(result.exitCode(), result.output());
        } catch (IOException | TimeoutException e) {
            return new CommandResult(-1, "");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return new CommandResult(-1, "");
        }
    }
}
