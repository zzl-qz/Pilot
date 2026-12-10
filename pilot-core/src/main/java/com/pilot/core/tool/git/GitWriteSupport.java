// 已遵守 Clean Code 规范版本：v1.0
package com.pilot.core.tool.git;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

import com.pilot.core.util.Texts;
import com.pilot.core.workspace.PathValidator;
import com.pilot.kit.util.Checks;

/**
 * 写操作 Git 工具的公共安全校验与结果格式化辅助（防选项注入、越界路径与仓库外路径暂存）。
 */
final class GitWriteSupport {
    private static final Pattern SAFE_REF_PATTERN = Pattern.compile("^[A-Za-z0-9][A-Za-z0-9._/-]*$");
    private static final Pattern SAFE_STASH_PATTERN = Pattern.compile("^stash@\\{\\d+\\}$");

    private GitWriteSupport() {
    }

    static String validateRefName(String fieldLabel, String rawRef) {
        String trimmed = Checks.isNotBlank(rawRef, () -> new IllegalArgumentException(
            fieldLabel + " \"" + rawRef + "\" is invalid: expected non-blank Git ref name"));
        boolean isUnsafe = !SAFE_REF_PATTERN.matcher(trimmed).matches() || trimmed.contains("..")
            || trimmed.contains("@{") || trimmed.endsWith("/") || trimmed.endsWith(".lock");
        Checks.isTrue(!isUnsafe, () -> new IllegalArgumentException(fieldLabel + " \"" + rawRef
            + "\" is invalid: expected safe branch/ref name matching [A-Za-z0-9._/-] without \"..\""));
        return trimmed;
    }

    static String validateOptionalStashRef(String rawRef) {
        if (Texts.isBlank(rawRef)) {
            return null;
        }
        String trimmed = rawRef.strip();
        Checks.isTrue(SAFE_STASH_PATTERN.matcher(trimmed).matches(), () -> new IllegalArgumentException(
            "stash_ref \"" + rawRef + "\" is invalid: expected format \"stash@{0}\""));
        return trimmed;
    }

    static List<String> resolveWritableRelativePaths(PathValidator paths, List<String> rawPaths) {
        Path repoRoot = paths.root();
        List<String> resolvedPaths = new ArrayList<>(rawPaths.size());
        for (String rawPath : rawPaths) {
            Path validated = paths.resolveWritable(rawPath);
            Checks.isTrue(validated.startsWith(repoRoot), () -> new IllegalArgumentException(
                "Path \"" + rawPath + "\" is outside repository root: expected path inside " + repoRoot));
            String relative = repoRoot.relativize(validated).toString().replace('\\', '/');
            Checks.isTrue(!relative.isEmpty() && !".".equals(relative), () -> new IllegalArgumentException(
                "Path \"" + rawPath + "\" is invalid: expected specific workspace file path"));
            resolvedPaths.add(relative);
        }
        return List.copyOf(resolvedPaths);
    }

    static String formatResult(String commandLabel, GitReadSupport.RunResult result, String emptyFallback) {
        if (!result.ok()) {
            String detail = result.error() != null ? result.error() : result.output().strip();
            return "ERROR: git " + commandLabel + " 失败：" + detail;
        }
        String cleaned = result.output().strip();
        return cleaned.isEmpty() ? emptyFallback : cleaned;
    }
}
