package com.pilot.core.tool.git;

import com.pilot.core.util.Texts;
import com.pilot.core.workspace.PathValidator;
import com.pilot.kit.util.Checks;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

/**
 * 写操作 Git 工具的公共安全校验与结果格式化辅助（防选项注入、越界路径与仓库外路径暂存）
 */
final class GitWriteSupport {

    private static final Pattern SAFE_REF_PATTERN = Pattern.compile("^[A-Za-z0-9][A-Za-z0-9._/-]*$"); // 允许的安全分支或 ref 名称字符集
    private static final Pattern SAFE_STASH_PATTERN = Pattern.compile("^stash@\\{\\d+\\}$"); // 允许的 stash 引用格式

    private GitWriteSupport() {
    }

    static String validateRefName(String fieldLabel, String rawRef) {
        String trimmed = Checks.isNotBlank(rawRef, fieldLabel + " 不能为空");
        boolean unsafe = !SAFE_REF_PATTERN.matcher(trimmed).matches() || trimmed.contains("..")
                || trimmed.contains("@{") || trimmed.endsWith("/") || trimmed.endsWith(".lock");
        Checks.isTrue(!unsafe, fieldLabel + " \"" + rawRef + "\" 不是合法的安全 Git 引用名（仅允许字母数字及 . _ / - 且不能含 ..）");
        return trimmed;
    }

    static String validateOptionalStashRef(String rawRef) {
        if (Texts.isBlank(rawRef)) {
            return null;
        }
        String trimmed = rawRef.strip();
        Checks.isTrue(SAFE_STASH_PATTERN.matcher(trimmed).matches(),
                "stash_ref \"" + rawRef + "\" 格式不合法（应为 stash@{0}）");
        return trimmed;
    }

    static List<String> resolveWritableRelativePaths(PathValidator paths, List<String> rawPaths) {
        Path repoRoot = paths.root();
        List<String> resolvedPaths = new ArrayList<>(rawPaths.size());
        for (String rawPath : rawPaths) {
            Path validated = paths.resolveWritable(rawPath);
            Checks.isTrue(validated.startsWith(repoRoot), "路径 \"" + rawPath + "\" 超出仓库根目录：" + repoRoot);
            String relative = repoRoot.relativize(validated).toString().replace('\\', '/');
            Checks.isTrue(!relative.isEmpty() && !".".equals(relative), "路径 \"" + rawPath + "\" 必须是具体的工作区文件路径");
            resolvedPaths.add(relative);
        }
        return List.copyOf(resolvedPaths);
    }

    static String formatResult(String commandLabel, GitReadSupport.RunResult result, String emptyFallback) {
        if (!result.ok()) {
            String detail = result.getError() != null ? result.getError() : result.getOutput().strip();
            return "ERROR: git " + commandLabel + " 失败：" + detail;
        }
        String cleaned = result.getOutput().strip();
        return cleaned.isEmpty() ? emptyFallback : cleaned;
    }
}
