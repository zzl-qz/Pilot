// 已遵守 Clean Code 规范版本：v1.0
package com.pilot.core.tool.git;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import com.pilot.core.message.ToolNames;
import com.pilot.core.tool.ToolSupport;
import com.pilot.core.util.Texts;
import com.pilot.core.workspace.PathValidator;
import com.pilot.kit.schema.Param;
import com.pilot.kit.tool.ToolMeta;
import com.pilot.kit.util.Checks;
import com.pilot.kit.util.Copies;

/**
 * 一等公民 Git 分支工具：支持列出（只读）、创建切换、切换分支以及受确认与保护分支护栏约束的本地删除。
 */
@ToolMeta(name = ToolNames.GIT_BRANCH,
    description = "管理本地 Git 分支：list（只读列举）、create（创建并切换）、switch（切换）或 delete（需人工确认，禁止删除保护分支）。")
public final class GitBranchTool extends GitActionTool<GitBranchTool.Args> {
    public static final String NAME = ToolNames.GIT_BRANCH;
    private static final String PROTECTED_BRANCHES_DESC = "main / master / release/*";

    private final PathValidator pathValidator;

    /** {@code git_branch} 工具参数。 */
    public record Args(@Param(desc = "操作类型：list、create、switch 或 delete", enumValues = {
        "list", "create", "switch", "delete"}) String action,
        @Param(required = false, desc = "目标分支名称（create/switch/delete 必填）") String name,
        @Param(required = false, name = "base_ref", desc = "可选：create 时的起点分支或提交") String baseRef,
        @Param(required = false, desc = "可选：delete 时为 true 使用 -D 强制删除未合并分支（保护分支始终禁止删除）") Boolean force){
        public Args(String action, String name, String baseRef) {
            this(action, name, baseRef, null);
        }
    }

    /**
     * 构造与指定工作区绑定的 Git 分支工具。
     *
     * <p>示例：{@code GitBranchTool tool = new GitBranchTool(pathValidator);}
     */
    public GitBranchTool(PathValidator pathValidator) {
        super(Args.class, pathValidator, new ActionSpec("branch", "delete", "Git 分支操作已完成。"));
        this.pathValidator = pathValidator;
    }

    static boolean isProtectedBranch(String branchName) {
        if (Texts.isBlank(branchName)) {
            return false;
        }
        String normalized = branchName.strip();
        if (normalized.startsWith("refs/heads/")) {
            normalized = normalized.substring("refs/heads/".length());
        }
        String lower = normalized.toLowerCase(Locale.ROOT);
        return "main".equals(lower) || "master".equals(lower)
            || (lower.startsWith("release/") && lower.length() > "release/".length());
    }

    static String currentBranch(Path repoRoot) {
        if (repoRoot == null || !GitReadSupport.isInsideGitRepo(repoRoot)) {
            return "";
        }
        GitReadSupport.RunResult result = GitReadSupport.run(repoRoot, List.of("symbolic-ref", "--short", "HEAD"));
        return result.ok() && result.output() != null ? result.output().strip() : "";
    }

    private boolean hasUncommittedChanges() {
        if (!GitReadSupport.isInsideGitRepo(pathValidator.root())) {
            return false;
        }
        GitReadSupport.RunResult status = GitReadSupport.run(pathValidator.root(), List.of("status", "--porcelain"));
        return status.ok() && status.output() != null && !status.output().isBlank();
    }

    @Override
    public boolean confirm(Map<String, Object> args) {
        if (super.confirm(args)) {
            return true;
        }
        String action = normalizedAction(args);
        String target = ToolSupport.stringArg(args, "name");
        if ("switch".equals(action)) {
            return isProtectedBranch(target) || hasUncommittedChanges();
        }
        return "create".equals(action) && isProtectedBranch(target);
    }

    @Override
    public String approvalDescription(Map<String, Object> args) {
        String action = normalizedAction(args);
        String target = ToolSupport.stringArg(args, "name");
        if ("delete".equals(action)) {
            if (isProtectedBranch(target)) {
                return "高风险：尝试删除保护分支 " + target + "（" + PROTECTED_BRANCHES_DESC + " 受保护，执行时将被拦截）";
            }
            boolean forceDelete = isTruthyForce(args == null ? null : args.get("force"));
            return forceDelete ? "高风险：强制删除本地分支 " + target + "（git branch -D 会丢弃未合并提交）"
                : "删除本地分支 " + target + "（git branch -d）";
        }
        if ("switch".equals(action)) {
            boolean dirty = hasUncommittedChanges();
            if (isProtectedBranch(target) && dirty) {
                return "工作区存在未提交改动，且正在切换到保护分支 " + target + "（存在冲突/误提交主线风险，建议先 git_stash）";
            }
            if (isProtectedBranch(target)) {
                return "切换到保护分支 " + target + "（" + PROTECTED_BRANCHES_DESC + "；如需改动请新建特性分支）";
            }
            if (dirty) {
                return "工作区存在未提交改动，切换分支到 " + target + " 可能引发冲突或带入脏改动，建议先 git_stash";
            }
        }
        if ("create".equals(action) && isProtectedBranch(target)) {
            return "创建受保护命名分支 " + target + "（" + PROTECTED_BRANCHES_DESC + "）";
        }
        return "";
    }

    @Override
    public String execute(Args args) {
        String output = super.execute(args);
        if (output.startsWith("ERROR:")) {
            return output;
        }
        String action = Copies.trimmed(args.action()).toLowerCase(Locale.ROOT);
        if ("switch".equals(action) && isProtectedBranch(args.name())) {
            return output + "\n[保护分支提醒] 当前已切换到保护分支 " + args.name().strip() + "，如需修改代码请先创建特性分支。";
        }
        return output;
    }

    @Override
    protected List<String> buildGitCommand(Args args) {
        String action = Copies.trimmed(args.action()).toLowerCase(Locale.ROOT);
        return switch (action) {
            case "list" -> List.of("branch", "--list", "--verbose");
            case "create" -> buildCreateCommand(args);
            // 强制使用 git switch 而非 git checkout，防止同名文件被静默覆盖丢弃未提交修改。
            case "switch" -> List.of("switch", GitWriteSupport.validateRefName("name", args.name()));
            case "delete" -> buildDeleteCommand(args);
            default -> throw new IllegalArgumentException(
                "Action \"" + args.action() + "\" is invalid: expected one of list, create, switch, delete");
        };
    }

    private static List<String> buildCreateCommand(Args args) {
        String branchName = GitWriteSupport.validateRefName("name", args.name());
        List<String> command = new ArrayList<>(List.of("switch", "-c", branchName));
        if (!Texts.isBlank(args.baseRef())) {
            command.add(GitWriteSupport.validateRefName("base_ref", args.baseRef()));
        }
        return command;
    }

    private static List<String> buildDeleteCommand(Args args) {
        String branchName = GitWriteSupport.validateRefName("name", args.name());
        Checks.isTrue(!isProtectedBranch(branchName), () -> new IllegalArgumentException(
            "拒绝删除保护分支 " + branchName + "（" + PROTECTED_BRANCHES_DESC + " 受保护，不允许通过 git_branch 删除）"));
        return List.of("branch", Boolean.TRUE.equals(args.force()) ? "-D" : "-d", branchName);
    }

    private static String normalizedAction(Map<String, Object> args) {
        String raw = ToolSupport.stringArg(args, "action");
        return raw == null ? "" : raw.toLowerCase(Locale.ROOT);
    }

    private static boolean isTruthyForce(Object raw) {
        if (Boolean.TRUE.equals(raw)) {
            return true;
        }
        if (raw instanceof String text) {
            String trimmed = text.strip();
            return "true".equalsIgnoreCase(trimmed) || "1".equals(trimmed);
        }
        return false;
    }
}
