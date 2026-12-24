package com.pilot.server.runtime;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

import com.pilot.core.util.HostOs;
import com.pilot.kit.util.Checks;

/**
 * npm 安装命令构造工具：优先直接通过 Node 执行 npm CLI，避免含空格或中文路径经 shell 解析损坏。
 */
public final class NpmInstall {

    private static final List<String> BASE_INSTALL_ARGS = List.of("install", "--no-audit", "--no-fund"); // 默认关闭审计与赞助提示
    private static final List<String> NPM_CLI_CANDIDATES =
        List.of("node_modules/npm/bin/npm-cli.js", "../lib/node_modules/npm/bin/npm-cli.js"); // Windows 与 Unix 常见 npm-cli.js 相对路径

    private NpmInstall() {
    }

    /** 构造跨平台 npm install 命令行 */
    public static List<String> command(Path npm, List<String> flags) {
        return command(npm, flags, HostOs.isWindows());
    }

    /** 组装 npm 安装命令，优先用同一套 Node 和 npm，缺少文件时再用系统入口。 */
    static List<String> command(Path npm, List<String> flags, boolean windows) {
        Checks.isNotNull(npm, "npm 路径不能为空");
        List<String> arguments = new ArrayList<>(BASE_INSTALL_ARGS);
        if (flags != null && !flags.isEmpty()) {
            arguments.addAll(flags);
        }

        // 优先直接以同目录 node 执行 npm-cli.js，绕开 Windows .cmd 批处理参数转义问题
        List<String> direct = directNodeCommand(npm, arguments, windows);
        if (direct != null) return direct;

        // Windows 下非 .exe（如 npm.cmd）回退由 cmd.exe 托管执行
        if (windows && !npm.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".exe")) {
            return List.of("cmd.exe", "/d", "/c", "\"" + npm + "\" " + String.join(" ", arguments));
        }
        arguments.addFirst(npm.toString());
        return arguments;
    }

    /** 兼容 npm 脚本放在不同子目录的安装布局，找到后逐个传入参数。 */
    private static List<String> directNodeCommand(Path npm, List<String> arguments, boolean windows) {
        Path directory = npm.toAbsolutePath().getParent();
        if (directory == null) return null;
        Path node = directory.resolve(windows ? "node.exe" : "node");
        if (!Files.isRegularFile(node)) return null;
        for (String relativeCli : NPM_CLI_CANDIDATES) {
            Path cli = directory.resolve(relativeCli).normalize();
            if (!Files.isRegularFile(cli)) continue;
            List<String> command = new ArrayList<>(List.of(node.toString(), cli.toString()));
            command.addAll(arguments);
            return command;
        }
        return null;
    }
}
