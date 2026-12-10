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
 * 一等公民 Git 暂存栈工具：支持查看、压栈、弹出、应用以及受人工确认保护的丢弃操作。
 */
@ToolMeta(name = ToolNames.GIT_STASH, description = "管理 Git stash：list（只读）、push（暂存）、pop/apply（恢复）或 drop（需人工确认）。")
public final class GitStashTool extends GitActionTool<GitStashTool.Args> {
    public static final String NAME = ToolNames.GIT_STASH;

    /** {@code git_stash} 工具参数。 */
    public record Args(@Param(desc = "操作类型：list、push、pop、apply 或 drop", enumValues = {
        "list", "push", "pop", "apply", "drop"}) String action,
        @Param(required = false, desc = "可选：push 时附加的暂存说明") String message,
        @Param(required = false, name = "stash_ref", desc = "可选：pop/apply/drop 目标引用，如 stash@{0}") String stashRef){
    }

    /**
     * 构造与指定工作区绑定的 Git 暂存栈工具。
     *
     * <p>示例：{@code GitStashTool tool = new GitStashTool(pathValidator);}
     */
    public GitStashTool(PathValidator pathValidator) {
        super(Args.class, pathValidator, new ActionSpec("stash", "drop", "当前没有 stash 记录。"));
    }

    @Override
    protected List<String> buildGitCommand(Args args) {
        String action = Copies.trimmed(args.action()).toLowerCase(Locale.ROOT);
        return switch (action) {
            case "list" -> List.of("stash", "list");
            case "push" -> buildPushCommand(args.message());
            case "pop", "apply", "drop" -> buildRefCommand(action, args.stashRef());
            default -> throw new IllegalArgumentException(
                "Action \"" + args.action() + "\" is invalid: expected one of list, push, pop, apply, drop");
        };
    }

    private static List<String> buildPushCommand(String message) {
        List<String> command = new ArrayList<>(List.of("stash", "push"));
        if (!Texts.isBlank(message)) {
            command.add("-m");
            command.add(message.strip());
        }
        return command;
    }

    private static List<String> buildRefCommand(String action, String rawStashRef) {
        List<String> command = new ArrayList<>(List.of("stash", action));
        String validatedRef = GitWriteSupport.validateOptionalStashRef(rawStashRef);
        if (validatedRef != null) {
            command.add(validatedRef);
        }
        return command;
    }
}
