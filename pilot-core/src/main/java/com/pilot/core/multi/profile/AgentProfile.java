package com.pilot.core.multi.profile;

import com.pilot.core.workspace.AgentScope;
import com.pilot.kit.util.Copies;

import java.util.List;
import java.util.Locale;

/**
 * 自定义子代理的角色定义（.pilot/agents/<name>.md）
 * <p>
 * frontmatter 声明权限视图底座（工具名单、文件白名单/黑名单、命令白名单/黑名单、是否可写）及可选的模型、
 * 隔离方式与步数上限，正文为子代理的角色提示词。与技能（Skill）刻意分层，两者解析器与语义互不依赖。
 */
public record AgentProfile(
        String name,
        String description,
        List<String> tools,
        List<String> files,
        List<String> denyFiles,
        List<String> commands,
        List<String> denyCommands,
        boolean writable,
        String prompt,
        String model,
        String isolation,
        int maxSteps) {

    public AgentProfile(String name, String description, List<String> tools, List<String> files, List<String> denyFiles,
                        List<String> commands, List<String> denyCommands, boolean writable, String prompt) {
        this(name, description, tools, files, denyFiles, commands, denyCommands, writable, prompt, "", "", 0);
    }

    public AgentProfile {
        name = Copies.trimmed(name);
        description = Copies.trimmed(description);
        tools = Copies.list(tools);
        files = Copies.list(files);
        denyFiles = Copies.list(denyFiles);
        commands = Copies.list(commands);
        denyCommands = Copies.list(denyCommands);
        prompt = Copies.trimmed(prompt);
        model = Copies.trimmed(model);
        String normIsolation = isolation == null ? "" : isolation.strip().toLowerCase(Locale.ROOT);
        isolation = "worktree".equals(normIsolation) || "none".equals(normIsolation) ? normIsolation : "";
        maxSteps = maxSteps <= 0 ? 0 : Math.clamp(maxSteps, 2, 60);
    }

    public boolean wantsWorktree() {
        return "worktree".equals(isolation);
    }

    /**
     * 该角色的权限视图底座；任务里的显式字段应在 server 层覆盖后重建
     */
    public AgentScope scope() {
        return (writable ? AgentScope.readWrite(files, denyFiles) : AgentScope.readOnly(files, denyFiles))
                .withTools(tools, List.of())
                .withCommands(commands, denyCommands);
    }

    /**
     * 将角色默认边界与任务显式字段合并：任务显式给的优先，缺省的用角色补齐
     * <p>
     * 安全语义：writable 完全由任务决定（false 即显式只读），角色的 writable 声明不能放大任务写权限；
     * 工具、文件与命令名单仅在任务未声明时回退到角色配置，不取并集。
     */
    public AgentScope mergeScope(boolean taskWritable, List<String> taskFiles, List<String> taskDenyFiles,
                                 List<String> taskTools, List<String> taskCommands, List<String> taskDenyCommands) {
        List<String> mergedFiles = taskFiles.isEmpty() ? this.files : taskFiles;
        List<String> mergedDenyFiles = taskDenyFiles.isEmpty() ? this.denyFiles : taskDenyFiles;
        List<String> mergedTools = taskTools.isEmpty() ? this.tools : taskTools;
        List<String> mergedCommands = taskCommands.isEmpty() ? this.commands : taskCommands;
        List<String> mergedDenyCommands = taskDenyCommands.isEmpty() ? this.denyCommands : taskDenyCommands;
        return (taskWritable
                ? AgentScope.readWrite(mergedFiles, mergedDenyFiles)
                : AgentScope.readOnly(mergedFiles, mergedDenyFiles))
                .withTools(mergedTools, List.of())
                .withCommands(mergedCommands, mergedDenyCommands);
    }

    /**
     * 在子任务目标前拼接角色设定段；无角色提示词时原样返回
     */
    public String prefixGoal(String goal) {
        if (prompt.isEmpty()) {
            return goal;
        }
        return "【角色设定】\n" + prompt + "\n\n【任务目标】\n" + goal;
    }
}
