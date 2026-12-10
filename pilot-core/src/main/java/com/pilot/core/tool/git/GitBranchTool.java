// 已遵守 Clean Code 规范版本：v1.0
package com.pilot.core.tool.git;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

import com.pilot.core.message.ToolNames;
import com.pilot.core.util.Texts;
import com.pilot.core.workspace.PathValidator;
import com.pilot.kit.schema.Param;
import com.pilot.kit.tool.ToolMeta;
import com.pilot.kit.util.Copies;

/**
 * 一等公民 Git 分支工具：支持列出（只读）、创建切换、切换分支以及受确认保护的本地删除。
 */
@ToolMeta(name = ToolNames.GIT_BRANCH, description = "管理本地 Git 分支：list（只读列举）、create（创建并切换）、switch（切换）或 delete（需人工确认）。")
public final class GitBranchTool extends GitActionTool<GitBranchTool.Args> {
    public static final String NAME = ToolNames.GIT_BRANCH;

    /** {@code git_branch} 工具参数。 */
    public record Args(@Param(desc = "操作类型：list、create、switch 或 delete", enumValues = {
        "list", "create", "switch", "delete"}) String action,
        @Param(required = false, desc = "目标分支名称（create/switch/delete 必填）") String name,
        @Param(required = false, name = "base_ref", desc = "可选：create 时的起点分支或提交") String baseRef){
    }

    /**
     * 构造与指定工作区绑定的 Git 分支工具。
     *
     * <p>示例：{@code GitBranchTool tool = new GitBranchTool(pathValidator);}
     */
    public GitBranchTool(PathValidator pathValidator) {
        super(Args.class, pathValidator, new ActionSpec("branch", "delete", "Git 分支操作已完成。"));
    }

    @Override
    protected List<String> buildGitCommand(Args args) {
        String action = Copies.trimmed(args.action()).toLowerCase(Locale.ROOT);
        return switch (action) {
            case "list" -> List.of("branch", "--list", "--verbose");
            case "create" -> buildCreateCommand(args);
            // 强制使用 git switch 而非 git checkout，防止同名文件被静默覆盖丢弃未提交修改。
            case "switch" -> List.of("switch", GitWriteSupport.validateRefName("name", args.name()));
            case "delete" -> List.of("branch", "-d", GitWriteSupport.validateRefName("name", args.name()));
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
}
