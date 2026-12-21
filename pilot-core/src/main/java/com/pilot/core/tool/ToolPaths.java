package com.pilot.core.tool;

import java.util.LinkedHashSet;
import java.util.List;

import com.pilot.core.tool.file.UnifiedDiffAdapter;

/**
 * 工具参数里的路径文本校验与补丁路径提取。
 *
 * <p>是上下文压缩与工具自身声明资源的公共入口；这里只做文本判断，不解析真实文件系统。
 */
public final class ToolPaths {
    private static final List<String> PATCH_PREFIXES =
        List.of("*** Update File: ", "*** Add File: ", "*** Delete File: ", "*** Move to: ");

    private ToolPaths() {
    }

    /** 可作为相对路径展示与跟踪的文本：非空、长度受限、不含换行与尖括号。 */
    public static boolean valid(String path) {
        return path != null && !path.isBlank() && path.length() <= 300 && path.indexOf('\n') < 0
            && path.indexOf('\r') < 0 && path.indexOf('<') < 0 && path.indexOf('>') < 0;
    }

    /** 从 V4A 或标准 Unified/Git Diff 补丁提取涉及的文件路径，按出现顺序去重。 */
    public static List<String> fromPatch(String patch) {
        if (patch == null || patch.isBlank()) {
            return List.of();
        }
        String normalized = UnifiedDiffAdapter.normalize(patch);
        LinkedHashSet<String> paths = new LinkedHashSet<>();
        for (String line : normalized.lines().toList()) {
            for (String prefix : PATCH_PREFIXES) {
                if (line.startsWith(prefix)) {
                    String candidate = line.substring(prefix.length()).strip();
                    if (valid(candidate)) {
                        paths.add(candidate);
                    }
                    break;
                }
            }
        }
        return List.copyOf(paths);
    }
}
