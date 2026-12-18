package com.pilot.core.loop;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import com.pilot.core.tool.file.FastSyntaxDiagnostics;

/**
 * 追踪当前代码版本尚未消除的快速语法诊断错误，防止携带语法错误的文件被静默交付。
 *
 * <p>当工作区路径可用时，复核前会通过 {@link FastSyntaxDiagnostics#checkFile} 对已记录的报错文件做磁盘复检，
 * 既能识别外部命令/二次编辑已修复的情况，也能避免“二次编辑同一破损文件其他行时增量差集为 0”导致的误清除。
 */
final class DeliverySyntaxGuard {
    private static final int MAX_DIAGNOSTIC_EXCERPT_CHARS = 900;
    private final Map<String, String> unresolvedByPath = new LinkedHashMap<>();

    synchronized void recordFromToolResult(Collection<String> changedPaths, String toolOutput, Path workspaceRoot) {
        if (changedPaths == null || changedPaths.isEmpty()) {
            return;
        }
        String diagBlock = extractSyntaxDiagnosticBlock(toolOutput);
        if (!diagBlock.isEmpty()) {
            List<String> matchedPaths = matchDiagnosticPaths(changedPaths, diagBlock);
            List<String> targets = matchedPaths.isEmpty() ? List.copyOf(changedPaths) : matchedPaths;
            for (String path : targets) {
                unresolvedByPath.put(normalizePath(path), diagBlock);
            }
            return;
        }
        for (String path : changedPaths) {
            String key = normalizePath(path);
            if (!unresolvedByPath.containsKey(key)) {
                continue;
            }
            if (workspaceRoot == null) {
                unresolvedByPath.remove(key);
                continue;
            }
            reverifySinglePath(key, workspaceRoot);
        }
    }

    synchronized void refresh(Path workspaceRoot) {
        if (workspaceRoot == null || unresolvedByPath.isEmpty()) {
            return;
        }
        Iterator<Map.Entry<String, String>> it = unresolvedByPath.entrySet().iterator();
        while (it.hasNext()) {
            Map.Entry<String, String> entry = it.next();
            String path = entry.getKey();
            Path resolved = resolveInWorkspace(workspaceRoot, path);
            if (resolved == null || !Files.isRegularFile(resolved)) {
                it.remove();
                continue;
            }
            List<FastSyntaxDiagnostics.SyntaxError> errors = FastSyntaxDiagnostics.checkFile(resolved, path);
            if (errors.isEmpty()) {
                it.remove();
            } else {
                entry.setValue(formatErrors(errors));
            }
        }
    }

    synchronized boolean hasUnresolved(Path workspaceRoot) {
        refresh(workspaceRoot);
        return !unresolvedByPath.isEmpty();
    }

    synchronized boolean hasTrackedErrors() {
        return !unresolvedByPath.isEmpty();
    }

    synchronized List<String> unresolvedPaths() {
        return List.copyOf(unresolvedByPath.keySet());
    }

    synchronized String formatSummary() {
        if (unresolvedByPath.isEmpty()) {
            return "";
        }
        List<String> blocks = new ArrayList<>();
        for (Map.Entry<String, String> entry : unresolvedByPath.entrySet()) {
            blocks.add("- " + entry.getKey() + "：\n" + entry.getValue());
        }
        return String.join("\n", blocks);
    }

    static String extractSyntaxDiagnosticBlock(String toolOutput) {
        if (toolOutput == null || toolOutput.isBlank()) {
            return "";
        }
        int idx = toolOutput.indexOf(FastSyntaxDiagnostics.SYNTAX_DIAG_MARKER);
        if (idx < 0) {
            return "";
        }
        String block = toolOutput.substring(idx).strip();
        return block.length() <= MAX_DIAGNOSTIC_EXCERPT_CHARS ? block
            : block.substring(0, MAX_DIAGNOSTIC_EXCERPT_CHARS) + "\n…（已截断）";
    }

    private void reverifySinglePath(String normalizedPath, Path workspaceRoot) {
        Path resolved = resolveInWorkspace(workspaceRoot, normalizedPath);
        if (resolved == null || !Files.isRegularFile(resolved)) {
            unresolvedByPath.remove(normalizedPath);
            return;
        }
        List<FastSyntaxDiagnostics.SyntaxError> errors = FastSyntaxDiagnostics.checkFile(resolved, normalizedPath);
        if (errors.isEmpty()) {
            unresolvedByPath.remove(normalizedPath);
        } else {
            unresolvedByPath.put(normalizedPath, formatErrors(errors));
        }
    }

    private static Path resolveInWorkspace(Path workspaceRoot, String path) {
        if (workspaceRoot == null || path == null || path.isBlank()) {
            return null;
        }
        Path root = workspaceRoot.toAbsolutePath().normalize();
        Path resolved = root.resolve(path).normalize();
        return resolved.startsWith(root) ? resolved : null;
    }

    private static List<String> matchDiagnosticPaths(Collection<String> changedPaths, String diagBlock) {
        List<String> matched = new ArrayList<>();
        for (String raw : changedPaths) {
            String norm = normalizePath(raw);
            if (!norm.isEmpty() && diagBlock.contains(norm + ":")) {
                matched.add(norm);
            }
        }
        return matched;
    }

    private static String formatErrors(List<FastSyntaxDiagnostics.SyntaxError> errors) {
        StringBuilder out = new StringBuilder(FastSyntaxDiagnostics.SYNTAX_DIAG_MARKER);
        out.append(" 仍存在 ").append(errors.size()).append(" 处未修复语法错误：");
        int limit = Math.min(errors.size(), 5);
        for (int i = 0; i < limit; i++) {
            out.append('\n').append(errors.get(i).format());
        }
        return out.toString();
    }

    private static String normalizePath(String raw) {
        if (raw == null) {
            return "";
        }
        String norm = raw.strip().replace('\\', '/');
        while (norm.startsWith("./")) {
            norm = norm.substring(2);
        }
        return norm;
    }
}
