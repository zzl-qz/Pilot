package com.pilot.core.tool.command;

import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * 包管理与发布命令策略规则：识别发布包、全局安装及需要临时脱离 OS 沙箱的系统包管理器变更动作
 */
final class CommandPolicyPackageRules {

    private static final Set<String> NPM_LIKE_TOOLS = Set.of("npm", "pnpm", "yarn", "bun");
    private static final Set<String> PUBLISH_TOOLS = Set.of(
            "npm", "pnpm", "yarn", "bun", "cargo", "composer", "uv", "pip", "pip3");
    private static final Set<String> BREW_MUTATING = Set.of(
            "install", "reinstall", "upgrade", "uninstall", "remove", "rm", "tap", "untap", "update",
            "link", "unlink", "cleanup", "services", "cask", "pin", "unpin");
    private static final Set<String> WINDOWS_PKG_TOOLS = Set.of("winget", "choco", "scoop");
    private static final Set<String> WINDOWS_PKG_MUTATING = Set.of(
            "install", "upgrade", "uninstall", "remove", "update", "reinstall", "bucket", "source",
            "pin", "unpin", "cleanup", "import");
    private static final Set<String> LINUX_PKG_TOOLS = Set.of(
            "apt", "apt-get", "dnf", "yum", "zypper", "apk", "snap", "flatpak");
    private static final Set<String> LINUX_PKG_MUTATING = Set.of(
            "install", "reinstall", "upgrade", "dist-upgrade", "full-upgrade", "update", "remove",
            "purge", "autoremove", "add", "del", "refresh", "dup", "in", "rm");
    private static final Set<String> PIPX_MUTATING = Set.of(
            "install", "reinstall", "reinstall-all", "upgrade", "upgrade-all", "uninstall",
            "uninstall-all", "inject", "uninject");
    private static final Set<String> TOOL_MUTATING_ACTIONS = Set.of("install", "upgrade", "uninstall");
    private static final Set<String> DOTNET_TOOL_MUTATING_ACTIONS = Set.of("install", "update", "uninstall");

    private CommandPolicyPackageRules() {
    }

    /**
     * 隔离容器子任务中禁止的动作：发布包、全局安装；允许时返回 null
     */
    static String forbidden(List<String> tokens) {
        String publish = publishReason(tokens);
        if (publish != null) {
            return publish;
        }
        String executable = CommandPolicy.leaf(tokens.getFirst());
        List<String> args = tokens.subList(1, tokens.size());
        if (NPM_LIKE_TOOLS.contains(executable) && hasGlobalFlag(args)) {
            return "禁止全局安装或修改全局配置；依赖请安装到工作区内";
        }
        return null;
    }

    /**
     * 识别向远程仓库发布包的命令，触发不可绕过的二次确认
     */
    static String publishReason(List<String> tokens) {
        String executable = CommandPolicy.leaf(tokens.getFirst());
        List<String> args = tokens.subList(1, tokens.size());
        if (PUBLISH_TOOLS.contains(executable) && args.stream().anyMatch("publish"::equals)) {
            return "发布包到远程仓库（publish）需要用户明确确认后才执行";
        }
        return null;
    }

    /**
     * 识别需要写入宿主机或全局工具目录的包管理与全局安装命令（三平台通用）；
     * 这类命令走单条命令临时脱离 OS 沙箱的逐次弹窗确认，用户同意后仅本条命令在宿主机执行
     */
    static String hostInstallEscalationReason(List<String> tokens) {
        if (tokens == null || tokens.isEmpty()) {
            return null;
        }
        String executable = CommandPolicy.leaf(tokens.getFirst());
        List<String> args = tokens.subList(1, tokens.size());
        if (args.isEmpty()) {
            return null;
        }

        String firstSub = firstNonFlag(args);

        // Node / JS 生态全局包安装
        if (NPM_LIKE_TOOLS.contains(executable) && hasGlobalFlag(args)) {
            return "全局包安装或全局配置修改（" + executable + " -g），需要临时脱离 OS 沙箱在宿主机执行";
        }

        // macOS / Windows / Linux 系统级包管理器变更
        if (("brew".equals(executable) || "port".equals(executable)) && BREW_MUTATING.contains(firstSub)) {
            return "系统包管理器安装或变更（" + executable + " " + firstSub + "），需要临时脱离 OS 沙箱在宿主机执行";
        }
        if (WINDOWS_PKG_TOOLS.contains(executable) && WINDOWS_PKG_MUTATING.contains(firstSub)) {
            return "Windows 包管理器安装或变更（" + executable + " " + firstSub + "），需要临时脱离 OS 沙箱在宿主机执行";
        }
        if (LINUX_PKG_TOOLS.contains(executable) && LINUX_PKG_MUTATING.contains(firstSub)) {
            return "Linux 包管理器安装或变更（" + executable + " " + firstSub + "），需要临时脱离 OS 沙箱在宿主机执行";
        }
        if ("pacman".equals(executable) && isPacmanMutating(args)) {
            return "Linux 包管理器安装或变更（pacman），需要临时脱离 OS 沙箱在宿主机执行";
        }

        // 各语言全局工具链安装或卸载
        if ("pipx".equals(executable) && PIPX_MUTATING.contains(firstSub)) {
            return "Python 全局工具安装或变更（pipx " + firstSub + "），需要临时脱离 OS 沙箱在宿主机执行";
        }
        if (("pip".equals(executable) || "pip3".equals(executable))
                && ("install".equals(firstSub) || "uninstall".equals(firstSub))
                && args.stream().anyMatch(arg -> "--user".equals(arg) || "--break-system-packages".equals(arg))) {
            return "Python 用户/系统级包安装（" + executable + " " + firstSub + "），需要临时脱离 OS 沙箱在宿主机执行";
        }
        if ("uv".equals(executable) && "tool".equals(firstSub)
                && args.stream().anyMatch(arg -> TOOL_MUTATING_ACTIONS.contains(arg.toLowerCase(Locale.ROOT)))) {
            return "uv 全局工具安装或变更（uv tool），需要临时脱离 OS 沙箱在宿主机执行";
        }
        if ("cargo".equals(executable) && ("install".equals(firstSub) || "uninstall".equals(firstSub))) {
            return "Rust 全局工具安装或卸载（cargo " + firstSub + "），需要临时脱离 OS 沙箱在宿主机执行";
        }
        if ("go".equals(executable) && "install".equals(firstSub)) {
            return "Go 全局工具安装（go install），需要临时脱离 OS 沙箱在宿主机执行";
        }
        if ("gem".equals(executable) && DOTNET_TOOL_MUTATING_ACTIONS.contains(firstSub)) {
            return "Ruby 全局包安装或变更（gem " + firstSub + "），需要临时脱离 OS 沙箱在宿主机执行";
        }
        if ("composer".equals(executable) && "global".equals(firstSub)) {
            return "Composer 全局包安装或变更（composer global），需要临时脱离 OS 沙箱在宿主机执行";
        }
        if ("dotnet".equals(executable) && "tool".equals(firstSub)
                && args.stream().anyMatch(arg -> "-g".equals(arg) || "--global".equals(arg))
                && args.stream().anyMatch(arg -> DOTNET_TOOL_MUTATING_ACTIONS.contains(arg.toLowerCase(Locale.ROOT)))) {
            return ".NET 全局工具安装或变更（dotnet tool -g），需要临时脱离 OS 沙箱在宿主机执行";
        }
        return null;
    }

    private static boolean hasGlobalFlag(List<String> args) {
        return args.stream().anyMatch(arg -> "-g".equals(arg) || "--global".equals(arg) || "global".equals(arg));
    }

    // 提取第一个非选项参数作为包管理器的子命令（转小写）
    private static String firstNonFlag(List<String> args) {
        for (String arg : args) {
            if (!arg.startsWith("-")) {
                return arg.toLowerCase(Locale.ROOT);
            }
        }
        return "";
    }

    // 判断 pacman 是否执行安装/卸载/本地包更新（排除 -Ss/-Si/-Sg/-Sl 这类纯查询标志）
    private static boolean isPacmanMutating(List<String> args) {
        for (String arg : args) {
            if (!arg.startsWith("-") || arg.startsWith("--")) {
                continue;
            }
            // -S 同步安装若不含 s(搜索)/i(信息)/g(分组)/l(列表) 才算会改动宿主机包
            if (arg.startsWith("-S") && !arg.contains("s") && !arg.contains("i") && !arg.contains("g")
                    && !arg.contains("l")) {
                return true;
            }
            if (arg.startsWith("-R") || arg.startsWith("-U")) {
                return true;
            }
        }
        return false;
    }
}
