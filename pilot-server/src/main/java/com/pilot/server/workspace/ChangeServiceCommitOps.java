package com.pilot.server.workspace;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

import com.pilot.core.nativebridge.PilotNativeGit;

/**
 * 工作区 Git 分支切换、Stash 存取、近期提交日志、本地提交说明草拟与提交执行器。
 */
final class ChangeServiceCommitOps {

    private static final int MAX_COMMIT_MESSAGE_CHARS = 4_000; // 提交说明字符上限
    private static final int DEFAULT_LOG_LIMIT = 15; // 默认拉取近期提交条数
    private static final int MAX_LOG_LIMIT = 50; // 最大拉取近期提交条数
    private static final Pattern STASH_REF = Pattern.compile("stash@\\{[0-9]+\\}"); // 合法 stash 引用格式

    private ChangeServiceCommitOps() {
    }

    /** 读取本地分支列表与当前分支名。 */
    static ChangeService.GitBranchReport branches(Path workspace) {
        Path root = workspace.toAbsolutePath().normalize();
        if (!ChangeServiceGitSupport.hasGitMetadata(root)) {
            return new ChangeService.GitBranchReport(false, "", List.of(), null);
        }
        ChangeServiceGitSupport.CommandResult currentResult =
            ChangeServiceGitSupport.run(root, List.of("git", "branch", "--show-current"));
        ChangeServiceGitSupport.CommandResult branchResult =
            ChangeServiceGitSupport.run(root, List.of("git", "for-each-ref", "--format=%(refname:short)", "refs/heads"));
        if (currentResult.getExitCode() != 0 || branchResult.getExitCode() != 0) {
            return new ChangeService.GitBranchReport(true, "", List.of(),
                ChangeServiceGitSupport.firstUsefulError(branchResult.getOutput(), currentResult.getOutput()));
        }
        String current = currentResult.getOutput().strip();
        List<String> names = branchResult.getOutput().lines().filter(line -> !line.isBlank()).toList();
        return new ChangeService.GitBranchReport(true, current, names, null);
    }

    /** 切换至现有本地分支，分支名经白名单校验并作为独立参数传递。 */
    static ChangeService.GitOperationResult switchBranch(Path workspace, String branch) {
        if (branch == null) {
            return new ChangeService.GitOperationResult(false, "分支名无效");
        }
        String target = branch.strip();
        if (target.isEmpty() || target.startsWith("-") || target.indexOf('\n') >= 0 || target.indexOf('\r') >= 0
            || target.indexOf('\0') >= 0) {
            return new ChangeService.GitOperationResult(false, "分支名无效");
        }
        ChangeService.GitBranchReport report = branches(workspace);
        if (!report.gitRepository()) {
            return new ChangeService.GitOperationResult(false, "当前工作区不是 Git 仓库");
        }
        if (report.error() != null) {
            return new ChangeService.GitOperationResult(false, report.error());
        }
        if (!report.branches().contains(target)) {
            return new ChangeService.GitOperationResult(false, "本地分支不存在：" + target);
        }
        return gitOperation(workspace, List.of("git", "switch", "--", target));
    }

    /** 列出工作区 stash。 */
    static ChangeService.GitStashReport stashes(Path workspace) {
        Path root = workspace.toAbsolutePath().normalize();
        if (!ChangeServiceGitSupport.hasGitMetadata(root)) {
            return new ChangeService.GitStashReport(false, List.of(), null);
        }
        ChangeServiceGitSupport.CommandResult result =
            ChangeServiceGitSupport.run(root, List.of("git", "stash", "list", "--format=%gd%x09%gs"));
        if (result.getExitCode() != 0) {
            return new ChangeService.GitStashReport(true, List.of(),
                ChangeServiceGitSupport.firstUsefulError(result.getOutput(), "读取 stash 失败"));
        }
        List<ChangeService.GitStashEntry> entries = result.getOutput().lines().filter(line -> !line.isBlank())
            .map(line -> {
                String[] parts = line.split("\t", 2);
                return new ChangeService.GitStashEntry(parts[0], parts.length > 1 ? parts[1] : "");
            }).toList();
        return new ChangeService.GitStashReport(true, entries, null);
    }

    /** 将本地未提交改动压入 stash。 */
    static ChangeService.GitOperationResult stashPush(Path workspace, String message) {
        Path root = workspace.toAbsolutePath().normalize();
        if (!ChangeServiceGitSupport.hasGitMetadata(root)) {
            return new ChangeService.GitOperationResult(false, "当前工作区不是 Git 仓库");
        }
        List<String> command = new ArrayList<>(List.of("git", "stash", "push"));
        String cleaned = message == null ? "" : message.replace('\r', ' ').replace('\n', ' ').strip();
        if (!cleaned.isEmpty()) command.addAll(List.of("-m", cleaned));
        ChangeServiceGitSupport.CommandResult result = ChangeServiceGitSupport.run(root, command);
        if (result.getExitCode() != 0) {
            return new ChangeService.GitOperationResult(false, ChangeServiceGitSupport.firstUsefulError(
                result.getOutput(), "保存 stash 失败（退出码 " + result.getExitCode() + "）"));
        }
        if (result.getOutput() != null
            && result.getOutput().toLowerCase(Locale.ROOT).contains("no local changes to save")) {
            return new ChangeService.GitOperationResult(false, "当前没有可暂存的本地改动");
        }
        return new ChangeService.GitOperationResult(true, null);
    }

    /** 弹出指定编号的 stash。 */
    static ChangeService.GitOperationResult stashPop(Path workspace, String reference) {
        if (reference == null || !STASH_REF.matcher(reference).matches()) {
            return new ChangeService.GitOperationResult(false, "stash 引用无效");
        }
        return gitOperation(workspace, List.of("git", "stash", "pop", reference));
    }

    /** 读取近期提交历史与当前分支名。 */
    static ChangeService.CommitLogReport log(Path workspace, int limit) {
        Path root = workspace.toAbsolutePath().normalize();
        if (!ChangeServiceGitSupport.hasGitMetadata(root)) {
            return new ChangeService.CommitLogReport(false, "", List.of(), null);
        }
        int clamped = Math.max(1, Math.min(MAX_LOG_LIMIT, limit <= 0 ? DEFAULT_LOG_LIMIT : limit));
        var nativeLog = PilotNativeGit.logRecent(root, clamped).filter(PilotNativeGit.LogResult::gitRepo);
        if (nativeLog.isPresent()) {
            PilotNativeGit.LogResult res = nativeLog.get();
            String branchLabel = res.branch().isBlank() && !res.headSha().isBlank() ? "HEAD" : res.branch();
            List<ChangeService.CommitEntry> entries = res.commits().stream()
                .map(c -> new ChangeService.CommitEntry(c.sha(), c.shortSha(), c.subject(), c.author(), c.isoDate()))
                .toList();
            return new ChangeService.CommitLogReport(true, branchLabel, entries, null);
        }

        String branch = resolveBranchLabel(root);
        if (!ChangeServiceGitSupport.hasHead(root)) {
            return new ChangeService.CommitLogReport(true, branch, List.of(), null);
        }
        ChangeServiceGitSupport.CommandResult logRes = ChangeServiceGitSupport.run(root,
            List.of("git", "-c", "core.quotePath=false", "log", "-n", Integer.toString(clamped),
                "--pretty=format:%H%x1f%h%x1f%s%x1f%an%x1f%aI"));
        if (logRes.getExitCode() != 0) {
            return new ChangeService.CommitLogReport(true, branch, List.of(),
                logRes.getOutput().isBlank() ? "读取提交历史失败" : logRes.getOutput().strip());
        }
        List<ChangeService.CommitEntry> entries = new ArrayList<>();
        for (String line : logRes.getOutput().lines().toList()) {
            if (line.isBlank()) {
                continue;
            }
            String[] parts = line.split("\u001f", -1);
            if (parts.length >= 5) {
                entries.add(new ChangeService.CommitEntry(parts[0], parts[1], parts[2], parts[3], parts[4]));
            }
        }
        return new ChangeService.CommitLogReport(true, branch, List.copyOf(entries), null);
    }

    /** 根据选中改动在本地确定性草拟简洁中文提交说明（无需模型 API Key）。 */
    static ChangeService.DraftMessageResult draftCommitMessage(Path workspace, List<String> rawPaths, boolean all) {
        ChangeService.ChangeReport report = ChangeServiceDiffInspector.inspect(workspace);
        if (!report.gitRepository() || report.files().isEmpty()) {
            return new ChangeService.DraftMessageResult("", 0);
        }
        Set<String> filter = safeFilterPaths(rawPaths, all);
        List<ChangeService.FileChange> selected = all || filter.isEmpty() ? report.files()
            : report.files().stream().filter(file -> filter.contains(file.path())).toList();
        if (selected.isEmpty()) {
            return new ChangeService.DraftMessageResult("", 0);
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
        appendSelectedFileList(body, selected);
        return new ChangeService.DraftMessageResult(body.toString(), selected.size());
    }

    /** 暂存并提交选中文件或全部改动；提交信息通过 stdin 传入，不跳过钩子也不覆盖历史提交。 */
    static ChangeService.CommitResult commit(Path workspace, List<String> rawPaths, boolean all, String message) {
        Path root = workspace.toAbsolutePath().normalize();
        if (!ChangeServiceGitSupport.hasGitMetadata(root)) {
            return new ChangeService.CommitResult(false, "", "", "", List.of(), "当前工作区不是 Git 仓库");
        }
        String cleanMessage = message == null ? "" : message.strip();
        if (cleanMessage.isEmpty()) {
            return new ChangeService.CommitResult(false, "", "", "", List.of(), "提交说明不能为空");
        }
        if (cleanMessage.length() > MAX_COMMIT_MESSAGE_CHARS) {
            return new ChangeService.CommitResult(false, "", "", "", List.of(), "提交说明不能超过 4000 个字符");
        }

        List<String> targetPaths = new ArrayList<>();
        String pathError = all ? null : collectCommitPaths(rawPaths, targetPaths);
        if (pathError != null) return new ChangeService.CommitResult(false, "", "", "", List.of(), pathError);

        List<String> addCmd = all ? List.of("git", "add", "-A")
            : ChangeServiceGitSupport.withPathspec(List.of("git", "add", "-A"), targetPaths);
        ChangeServiceGitSupport.CommandResult addRes = ChangeServiceGitSupport.run(root, addCmd);
        if (addRes.getExitCode() != 0) {
            return new ChangeService.CommitResult(false, "", "", "", List.of(), "暂存文件失败："
                + ChangeServiceGitSupport.firstUsefulError(addRes.getOutput(), "git add 退出码 " + addRes.getExitCode()));
        }
        List<String> commitCmd = all ? List.of("git", "commit", "-F", "-")
            : ChangeServiceGitSupport.withPathspec(List.of("git", "commit", "--only", "-F", "-"), targetPaths);
        ChangeServiceGitSupport.CommandResult commitRes =
            ChangeServiceGitSupport.runWithStdin(root, commitCmd, cleanMessage + "\n");
        if (commitRes.getExitCode() != 0) {
            String reason = ChangeServiceGitSupport.firstUsefulError(commitRes.getOutput(),
                "git commit 退出码 " + commitRes.getExitCode());
            return new ChangeService.CommitResult(false, "", "", "", List.of(), "提交失败：" + reason);
        }
        String hash = ChangeServiceGitSupport.exec(root, List.of("git", "rev-parse", "HEAD")).strip();
        String shortHash = ChangeServiceGitSupport.exec(root, List.of("git", "rev-parse", "--short", "HEAD")).strip();
        String subject = cleanMessage.lines().findFirst().orElse(cleanMessage);
        return new ChangeService.CommitResult(true, hash, shortHash, subject, List.copyOf(targetPaths), null);
    }

    private static Set<String> safeFilterPaths(List<String> rawPaths, boolean all) {
        if (all || rawPaths == null) return Set.of();
        Set<String> filter = new LinkedHashSet<>();
        for (String raw : rawPaths) {
            String safe = ChangeServiceGitSupport.safeRelative(raw);
            if (safe == null) continue;
            filter.add(safe);
        }
        return filter;
    }

    private static void appendSelectedFileList(StringBuilder body, List<ChangeService.FileChange> selected) {
        if (selected.size() <= 1) return;
        body.append("\n");
        int shown = Math.min(6, selected.size());
        for (int i = 0; i < shown; i++) {
            body.append("\n- ").append(selected.get(i).path());
        }
        if (selected.size() > shown) body.append("\n- 其余 ").append(selected.size() - shown).append(" 个文件");
    }

    private static String collectCommitPaths(List<String> rawPaths, List<String> targetPaths) {
        Set<String> seen = new LinkedHashSet<>();
        for (String raw : rawPaths == null ? List.<String>of() : rawPaths) {
            String safe = ChangeServiceGitSupport.safeRelative(raw);
            if (safe == null) return "路径不在工作区内：" + raw;
            if (seen.add(safe)) targetPaths.add(safe);
        }
        return targetPaths.isEmpty() ? "请先选择至少一个要提交的文件" : null;
    }

    private static ChangeService.GitOperationResult gitOperation(Path workspace, List<String> command) {
        Path root = workspace.toAbsolutePath().normalize();
        if (!ChangeServiceGitSupport.hasGitMetadata(root)) {
            return new ChangeService.GitOperationResult(false, "当前工作区不是 Git 仓库");
        }
        ChangeServiceGitSupport.CommandResult result = ChangeServiceGitSupport.run(root, command);
        return result.getExitCode() == 0 ? new ChangeService.GitOperationResult(true, null)
            : new ChangeService.GitOperationResult(false, ChangeServiceGitSupport.firstUsefulError(result.getOutput(),
                "Git 操作失败（退出码 " + result.getExitCode() + "）"));
    }

    private static String resolveBranchLabel(Path root) {
        ChangeServiceGitSupport.CommandResult branchRes =
            ChangeServiceGitSupport.run(root, List.of("git", "symbolic-ref", "--short", "HEAD"));
        if (branchRes.getExitCode() == 0 && !branchRes.getOutput().isBlank()) {
            return branchRes.getOutput().strip();
        }
        ChangeServiceGitSupport.CommandResult headRef =
            ChangeServiceGitSupport.run(root, List.of("git", "rev-parse", "--abbrev-ref", "HEAD"));
        return headRef.getExitCode() == 0 && !headRef.getOutput().isBlank() ? headRef.getOutput().strip() : "";
    }

    private static String fileNameOf(String path) {
        int slash = Math.max(path.lastIndexOf('/'), path.lastIndexOf('\\'));
        return slash >= 0 ? path.substring(slash + 1) : path;
    }

    private static String commonArea(List<ChangeService.FileChange> files) {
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
}
