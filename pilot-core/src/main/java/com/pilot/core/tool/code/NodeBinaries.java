package com.pilot.core.tool.code;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import com.pilot.core.util.HostOs;

/**
 * 工作区 node_modules/.bin 跨平台可执行文件查找工具：统一本地诊断器与 LSP 管理器的 Windows 后缀解析规则
 */
final class NodeBinaries {

    private static final List<String> WINDOWS_SUFFIXES = List.of(".cmd", ".exe", ".bat"); // Windows Node 包装脚本后缀顺序

    private NodeBinaries() {
    }

    /**
     * 从 startDir 向上查找到 workspace（含）为止，返回首个命中的可执行文件；找不到返回 null
     */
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

    /**
     * 仅检查给定目录下的 node_modules/.bin，不向上回溯
     */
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
