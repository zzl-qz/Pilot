package com.pilot.core.tool.git;

import com.pilot.core.message.ToolNames;
import com.pilot.core.tool.ToolSupport;
import com.pilot.core.util.Texts;
import com.pilot.core.workspace.PathValidator;
import com.pilot.kit.schema.Param;
import com.pilot.kit.tool.ToolMeta;
import com.pilot.kit.util.Checks;
import com.pilot.kit.util.Copies;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Git 分支管理工具：支持列举（只读）、创建切换、切换分支及受保护分支护栏约束的本地删除
 */
@ToolMeta(name = ToolNames.GIT_BRANCH,
        description = "管理本地 Git 分支：list（只读列举）、create（创建并切换）、switch（切换）或 delete（需人工确认，禁止删除保护分支）。")
public class GitBranchTool extends GitActionTool<GitBranchTool.Args> {

    public static final String NAME = ToolNames.GIT_BRANCH; // 工具注册名称

    private static final String PROTECTED_BRANCHES_DESC = "main / master / release/*"; // 保护分支说明文本

    public record Args(
            @Param(desc = "操作类型：list、create、switch 或 delete",
                    enumValues = {"list", "create", "switch", "delete"}) String action,
            @Param(required = false, desc = "目标分支名称（create/switch/delete 必填）") String name,
            @Param(required = false, name = "base_ref", desc = "可选：create 时的起点分支或提交") String baseRef,
            @Param(required = false, desc = "可选：delete 时为 true 使用 -D 强制删除未合并分支（保护分支始终禁止删除）") Boolean force) {
        public Args(String action, String name, String baseRef) {
            this(action, name, baseRef, null);
        }
    }

    public GitBranchTool(PathValidator pathValidator) {
        super(Args.class, pathValidator, new ActionSpec("branch", "delete", "Git 分支操作已完成。"));
    }

    // 判断是否为受保护分支（main / master / release/*），兼容 refs/heads/ 前缀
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

    // 查询当前 HEAD 所在短分支名，游离 HEAD 或非 Git 仓库返回空串
    static String currentBranch(Path repoRoot) {
        if (repoRoot == null || !GitReadSupport.isInsideGitRepo(repoRoot)) {
            return "";
        }
        GitReadSupport.RunResult result = GitReadSupport.run(repoRoot, List.of("symbolic-ref", "--short", "HEAD"));
        return result.ok() && result.getOutput() != null ? result.getOutput().strip() : "";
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
        return switch (action) {
            case "delete" -> deleteApprovalDescription(target, args);
            case "switch" -> switchApprovalDescription(target);
            case "create" -> isProtectedBranch(target)
                    ? "创建受保护命名分支 " + target + "（" + PROTECTED_BRANCHES_DESC + "）"
                    : "";
            default -> "";
        };
    }

    // 拼出删除分支时的确认文案，区分保护分支拦截、强制 -D 与普通 -d
    private static String deleteApprovalDescription(String target, Map<String, Object> args) {
        if (isProtectedBranch(target)) {
            return "高风险：尝试删除保护分支 " + target + "（" + PROTECTED_BRANCHES_DESC + " 受保护，执行时将被拦截）";
        }
        boolean forceDelete = isTruthyForce(args == null ? null : args.get("force"));
        return forceDelete
                ? "高风险：强制删除本地分支 " + target + "（git branch -D 会丢弃未合并提交）"
                : "删除本地分支 " + target + "（git branch -d）";
    }

    // 拼出切分支时的确认文案，提醒保护分支或脏工作区带来的冲突风险
    private String switchApprovalDescription(String target) {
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
            // 强制使用 git switch 而非 git checkout，防止同名文件被静默覆盖丢弃未提交修改
            case "switch" -> List.of("switch", GitWriteSupport.validateRefName("name", args.name()));
            case "delete" -> buildDeleteCommand(args);
            default -> throw new IllegalArgumentException(
                    "不支持的 action：" + args.action() + "（仅支持 list、create、switch、delete）");
        };
    }

    // 检查当前工作区是否存在未提交改动（包含未跟踪文件）
    private boolean hasUncommittedChanges() {
        Path root = pathValidator().root();
        if (!GitReadSupport.isInsideGitRepo(root)) {
            return false;
        }
        GitReadSupport.RunResult status = GitReadSupport.run(root, List.of("status", "--porcelain"));
        return status.ok() && status.getOutput() != null && !status.getOutput().isBlank();
    }

    // 组装 git switch -c <branch> [base_ref] 命令，校验引用名防选项注入
    private static List<String> buildCreateCommand(Args args) {
        String branchName = GitWriteSupport.validateRefName("name", args.name());
        List<String> command = new ArrayList<>(List.of("switch", "-c", branchName));
        if (!Texts.isBlank(args.baseRef())) {
            command.add(GitWriteSupport.validateRefName("base_ref", args.baseRef()));
        }
        return command;
    }

    // 组装删除分支命令，并在执行层硬拦保护分支（哪怕确认弹窗被放行也不允许删）
    private static List<String> buildDeleteCommand(Args args) {
        String branchName = GitWriteSupport.validateRefName("name", args.name());
        Checks.isTrue(!isProtectedBranch(branchName),
                "拒绝删除保护分支 " + branchName + "（" + PROTECTED_BRANCHES_DESC + " 受保护，不允许通过 git_branch 删除）");
        return List.of("branch", Boolean.TRUE.equals(args.force()) ? "-D" : "-d", branchName);
    }

    // 宽松判断未绑定前的原始参数里 force 是否为真值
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
