package com.pilot.core.lint;

import com.pilot.kit.util.Copies;

import java.nio.file.Path;
import java.util.List;

/**
 * 仓库 lint 配置描述与发现门面：只读根目录固定清单而不遍历子目录，
 * 工作区 {@code .pilot/settings.json} 的 quality.command 优先于自动发现
 */
public record ProjectLint(Status status, String command, String source, int timeoutSeconds) {

    /** 仓库 lint 配置发现状态（就绪 / 未配置 / 显式禁用） */
    public enum Status {
        READY, UNCONFIGURED, DISABLED
    }

    /** 规整命令与来源文本，并把超时秒数钳位到 [默认, 上限] 区间内 */
    public ProjectLint {
        command = Copies.trimmed(command);
        source = Copies.text(source);
        timeoutSeconds = timeoutSeconds < 1
                ? ProjectLintDiscovery.DEFAULT_TIMEOUT_SECONDS
                : Math.min(timeoutSeconds, ProjectLintDiscovery.MAX_TIMEOUT_SECONDS);
    }

    /** 处于 READY 状态且命令非空时才算真正可执行 */
    public boolean ready() {
        return status == Status.READY && !command.isBlank();
    }

    /**
     * 命令是否含自动改写/格式化参数（如 --write / --fix / --apply）；自动门禁不得静默改写源码
     */
    public boolean isMutating() {
        return ProjectLintCommand.isMutatingCommand(command);
    }

    /**
     * 判断路径是否属于受保护的 lint 规则或配置文件，模型改动这类文件不得按普通编辑放行
     */
    public static boolean isProtectedConfig(String path) {
        return ProjectLintDiscovery.isProtectedConfig(path);
    }

    /**
     * 从仓库根目录发现并冻结项目 lint 命令
     */
    public static ProjectLint discover(Path root) {
        return ProjectLintDiscovery.discover(root);
    }

    /**
     * 展开 package.json 脚本正文并冻结命令，防止运行中途篡改脚本
     */
    static ProjectLint freeze(Path root, ProjectLint found) {
        return ProjectLintDiscovery.freeze(root, found);
    }

    /**
     * 判断脚本是否可安全追加 {@code {files}} 占位符
     */
    static boolean canAppendFilesPlaceholder(String script) {
        return ProjectLintCommand.canAppendFilesPlaceholder(script);
    }

    /**
     * 判断命令（含复合段）是否会主动改写源码文件
     */
    public static boolean isMutatingCommand(String command) {
        return ProjectLintCommand.isMutatingCommand(command);
    }

    /**
     * 计算规则文件和脚本正文的防篡改快照摘要
     */
    public static String digest(Path root, ProjectLint lint) {
        return ProjectLintDiscovery.digest(root, lint);
    }

    /**
     * 命令包含 {@code {files}} 时替换成本次改动的安全相对路径，否则原样执行并靠输出过滤裁剪范围
     */
    public String render(List<String> relativeFiles) {
        return ProjectLintCommand.render(command, relativeFiles);
    }
}
