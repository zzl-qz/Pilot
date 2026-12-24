package com.pilot.server.workspace;

import java.nio.file.Path;
import java.util.List;

import org.springframework.stereotype.Component;

/**
 * 变更审阅服务门面：协同差异巡检、Hunk/文件撤销与提交/分支/Stash 执行器，对外暴露稳定的工作区变更契约。
 */
@Component
public class ChangeService {

    static final int MAX_TEXT_PREVIEW_BYTES = 512 * 1024; // 文本预览与未跟踪行数统计的字节上限
    static final int MAX_FILES = 500; // 单次变更清单最多返回的文件数量

    /** 工作区里的一个改动文件。 */
    public record FileChange(String status, String path, int added, int removed) {
    }

    /** 工作区整体变更审阅报告。 */
    public record ChangeReport(String workspace, boolean gitRepository, List<FileChange> files, String diff,
        boolean truncated, String error) {
    }

    /** 单个文件在本轮运行里的改动。 */
    public record RunFileChange(String path, String status, int added, int removed, String diff, String note,
        boolean countsKnown) {
        public RunFileChange(String path, String status, int added, int removed, String diff, String note) {
            this(path, status, added, removed, diff, note, true);
        }

        public RunFileChange(String path, String status, int added, int removed, String diff) {
            this(path, status, added, removed, diff, null, true);
        }
    }

    /** 按运行汇总的改动清单，供对话区列出本轮改动文件。 */
    public record RunChangeReport(String runId, String workspace, boolean gitRepository, List<RunFileChange> files,
        int added, int removed, boolean truncated, String error, boolean snapshot) {
        public RunChangeReport(String runId, String workspace, boolean gitRepository, List<RunFileChange> files,
            int added, int removed, boolean truncated) {
            this(runId, workspace, gitRepository, files, added, removed, truncated, null, false);
        }
    }

    /** 撤销单个文件失败的原因。 */
    public record RestoreFailure(String path, String reason) {
    }

    /** 撤销结果报告。 */
    public record RestoreReport(List<String> restored, List<String> deleted, List<RestoreFailure> failed,
        String error) {
    }

    /** 单文件补丁。 */
    public record FilePatch(String path, String status, int added, int removed, String diff, boolean truncated) {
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

    /** 扫描工作区相对 HEAD 的全部改动。 */
    public ChangeReport inspect(Path workspace) {
        return ChangeServiceDiffInspector.inspect(workspace);
    }

    /** 复查本轮运行写过的路径相对当前 HEAD 的改动。 */
    public RunChangeReport inspectRun(String runId, Path workspace, List<String> paths) {
        return ChangeServiceDiffInspector.inspectRun(runId, workspace, paths);
    }

    /** 按需读取单个文件的文本差异（越界路径直接拒绝）。 */
    public FilePatch fileDiff(Path workspace, String path) {
        return ChangeServiceDiffInspector.fileDiff(workspace, path);
    }

    /** 撤销改动：已跟踪文件回退到 HEAD，未跟踪/新增文件直接删除。 */
    public RestoreReport restore(Path workspace, List<String> paths, boolean all) {
        return ChangeServiceHunkOps.restore(workspace, paths, all);
    }

    /** 丢弃单个已跟踪文件的未暂存改动，不触碰暂存区。 */
    public GitOperationResult discardUnstaged(Path workspace, String rawPath) {
        return ChangeServiceHunkOps.discardUnstaged(workspace, rawPath);
    }

    /** 仅将单个已跟踪文件中的指定 Hunk 块加入暂存区。 */
    public GitOperationResult stageHunk(Path workspace, String rawPath, String rawHunkPatch) {
        return ChangeServiceHunkOps.stageHunk(workspace, rawPath, rawHunkPatch);
    }

    /** 仅将单个已跟踪文件中的指定 Hunk 块从暂存区移回未暂存区，保留工作区内容。 */
    public GitOperationResult unstageHunk(Path workspace, String rawPath, String rawHunkPatch) {
        return ChangeServiceHunkOps.unstageHunk(workspace, rawPath, rawHunkPatch);
    }

    /** 仅反向撤销单个已跟踪文件中的指定 Hunk 块，保留同文件其他改动。 */
    public GitOperationResult discardHunk(Path workspace, String rawPath, String rawHunkPatch) {
        return ChangeServiceHunkOps.discardHunk(workspace, rawPath, rawHunkPatch);
    }

    /** 读取本地分支列表。 */
    public GitBranchReport branches(Path workspace) {
        return ChangeServiceCommitOps.branches(workspace);
    }

    /** 切换至现有本地分支。 */
    public GitOperationResult switchBranch(Path workspace, String branch) {
        return ChangeServiceCommitOps.switchBranch(workspace, branch);
    }

    /** 列出工作区 stash。 */
    public GitStashReport stashes(Path workspace) {
        return ChangeServiceCommitOps.stashes(workspace);
    }

    /** 压入工作区 stash。 */
    public GitOperationResult stashPush(Path workspace, String message) {
        return ChangeServiceCommitOps.stashPush(workspace, message);
    }

    /** 弹出指定编号的 stash。 */
    public GitOperationResult stashPop(Path workspace, String reference) {
        return ChangeServiceCommitOps.stashPop(workspace, reference);
    }

    /** 读取近期提交历史与当前分支名。 */
    public CommitLogReport log(Path workspace, int limit) {
        return ChangeServiceCommitOps.log(workspace, limit);
    }

    /** 根据选中改动在本地草拟简洁中文提交说明。 */
    public DraftMessageResult draftCommitMessage(Path workspace, List<String> rawPaths, boolean all) {
        return ChangeServiceCommitOps.draftCommitMessage(workspace, rawPaths, all);
    }

    /** 暂存并提交选中文件或全部改动。 */
    public CommitResult commit(Path workspace, List<String> rawPaths, boolean all, String message) {
        return ChangeServiceCommitOps.commit(workspace, rawPaths, all, message);
    }

    /** Git worktree 和分离的 Git 目录使用 .git 文件。 */
    static boolean hasGitMetadata(Path workspace) {
        return ChangeServiceGitSupport.hasGitMetadata(workspace);
    }

    /** 运行级多文件补丁总预算裁剪器（供本包与快照差异计算共用）。 */
    static class RunDiffBudget {
        private int remaining = ChangeServiceGitSupport.MAX_DIFF_CHARS; // 剩余可用字符预算
        private boolean truncated; // 是否已发生截断

        // 多份文件共用一份可展示的总长度。
        String limit(String text) {
            String bounded = text;
            // 先限制单个大文件，防止它独占整页的展示空间。
            if (bounded.length() > ChangeServiceGitSupport.MAX_FILE_DIFF_CHARS) {
                bounded = ChangeServiceGitSupport.completeDiffLines(bounded, ChangeServiceGitSupport.MAX_FILE_DIFF_CHARS)
                    + ChangeServiceGitSupport.FILE_DIFF_TRUNCATED;
                truncated = true;
            }
            // 再按剩余空间截一次，标明截断的是整份差异。
            if (bounded.length() > remaining) {
                String diff = ChangeServiceGitSupport.completeDiffLines(bounded, remaining)
                    + ChangeServiceGitSupport.DIFF_TRUNCATED;
                remaining = 0;
                truncated = true;
                return diff;
            }
            remaining -= bounded.length();
            return bounded;
        }

        boolean truncated() {
            return truncated;
        }
    }
}
