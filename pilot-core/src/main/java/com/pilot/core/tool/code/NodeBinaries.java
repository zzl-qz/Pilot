package com.pilot.core.tool.code;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import com.pilot.core.util.HostOs;

/**
 * 解析工作区 {@code node_modules/.bin} 下的本机可执行文件。
 *
 * <p>本地诊断器与 LSP 管理器都要启动 TypeScript 工具；Windows 需要补 {@code .cmd}/{@code .exe}/{@code .bat}
 * 后缀，两个入口必须用同一套规则，否则一边找得到、另一边报“未安装”。
 */
final class NodeBinaries {
    private static final List<String> WINDOWS_SUFFIXES = List.of(".cmd", ".exe", ".bat");

    private NodeBinaries() {
    }

    /** 从 {@code startDir} 向上找到 {@code workspace}（含）为止，返回第一个可执行文件；找不到返回 {@code null}。 */
    static Path find(Path startDir, Path workspace, String binary) {
        Path cursor = startDir != null && startDir.startsWith(workspace) ? startDir : workspace;
        while (cursor != null && cursor.startsWith(workspace)) {
            Path found = inDirectory(cursor, binary);
            if (found != null) {
                return found;
            }
            if (cursor.equals(workspace)) {
                break;
            }
            cursor = cursor.getParent();
        }
        return null;
    }

    /** 只查给定目录的 {@code node_modules/.bin}，不向上。 */
    static Path inDirectory(Path directory, String binary) {
        Path binDir = directory.resolve("node_modules").resolve(".bin");
        if (!Files.isDirectory(binDir)) {
            return null;
        }
        if (HostOs.isWindows()) {
            for (String suffix : WINDOWS_SUFFIXES) {
                Path candidate = binDir.resolve(binary + suffix);
                if (Files.isRegularFile(candidate)) {
                    return candidate;
                }
            }
            return null;
        }
        Path direct = binDir.resolve(binary);
        return Files.isRegularFile(direct) ? direct : null;
    }
}
