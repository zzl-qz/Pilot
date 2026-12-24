package com.pilot.core.tool;

import java.util.LinkedHashSet;
import java.util.List;

/**
 * 工具参数路径文本校验与补丁路径提取（纯文本判断，不访问真实文件系统）
 */
public final class ToolPaths {

    private static final int MAX_PATH_LENGTH = 300; // 允许展示与追踪的最大路径长度
    private static final List<String> PATCH_PREFIXES = List.of(
            "*** Update File: ", "*** Add File: ", "*** Delete File: ", "*** Move to: "); // V4A 补丁文件头前缀

    private ToolPaths() {
    }

    /**
     * 校验文本是否可作为相对路径展示与跟踪：非空、长度受限、不含换行与尖括号
     */
    public static boolean valid(String path) {
        return path != null && !path.isBlank() && path.length() <= MAX_PATH_LENGTH
                && path.indexOf('\n') < 0 && path.indexOf('\r') < 0
                && path.indexOf('<') < 0 && path.indexOf('>') < 0;
    }

    /**
     * 从 V4A 或标准 Unified/Git Diff 补丁提取涉及的文件路径，按出现顺序去重
     */
    public static List<String> fromPatch(String patch) {
        if (patch == null || patch.isBlank()) return List.of();
        String normalized = UnifiedDiffAdapter.normalize(patch);
        LinkedHashSet<String> paths = new LinkedHashSet<>();
        for (String line : normalized.lines().toList()) {
            String candidate = extractPatchPath(line);
            if (candidate != null) paths.add(candidate);
        }
        return List.copyOf(paths);
    }

    private static String extractPatchPath(String line) {
        for (String prefix : PATCH_PREFIXES) {
            if (!line.startsWith(prefix)) continue;
            String candidate = line.substring(prefix.length()).strip();
            return valid(candidate) ? candidate : null;
        }
        return null;
    }
}
