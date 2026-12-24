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
 * 追踪当前代码版本尚未消除的快速语法诊断错误，防止携带语法错误的文件被静默交付；
 * 工作区路径可用时复核前通过 FastSyntaxDiagnostics.checkFile 做磁盘复检。
 */
class DeliverySyntaxGuard {
    private static final int MAX_DIAGNOSTIC_EXCERPT_CHARS = 900; // 单文件诊断摘录上限，防报错文本撑爆提示词
    private final Map<String, String> unresolvedByPath = new LinkedHashMap<>(); // 仍带语法错的文件路径 -> 诊断摘录

    /** 每次改文件后同步语法错误表：输出里带报错就登记，不带报错就顺手复检之前留案的文件 */
    synchronized void recordFromToolResult(Collection<String> changedPaths, String toolOutput, Path workspaceRoot) {
        if (changedPaths == null || changedPaths.isEmpty()) {
            return;
        }

        // 1. 工具输出里直接带了快速语法诊断块：挂到对应路径（匹配不到具体路径就挂到本批所有改动文件）
        String diagBlock = extractSyntaxDiagnosticBlock(toolOutput);
        if (!diagBlock.isEmpty()) {
            List<String> matchedPaths = matchDiagnosticPaths(changedPaths, diagBlock);
            List<String> targets = matchedPaths.isEmpty() ? List.copyOf(changedPaths) : matchedPaths;
            for (String path : targets) {
                unresolvedByPath.put(normalizePath(path), diagBlock);
            }
            return;
        }

        // 2. 本次输出没报错：对之前有案底的改动文件做一次磁盘复检，真修好了再销案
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

    /** 交付前按磁盘最新内容批量复检所有挂账文件，已删或已修好的当场消掉，还在错的刷新摘录 */
    synchronized void refresh(Path workspaceRoot) {
        if (workspaceRoot == null || unresolvedByPath.isEmpty()) {
            return;
        }

        // 用迭代器原地清理或刷新，避免文件被外部命令修好/删除后一直误拦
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

    /** 刷新磁盘状态后判断是否还有未解决的语法错误 */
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

    /** 把所有未修复文件的语法报错拼成可读清单，供完成门喂回给模型 */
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

    /** 从工具输出里截取 FastSyntaxDiagnostics 标记之后的诊断块，并限制最大长度 */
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

    /** 对单个挂账文件重新跑一次快速语法检查，通过就销案，失败就更新报错摘要 */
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

    /** 把相对路径解析到工作区内并防路径穿越，越界直接返回 null */
    private static Path resolveInWorkspace(Path workspaceRoot, String path) {
        if (workspaceRoot == null || path == null || path.isBlank()) {
            return null;
        }
        Path root = workspaceRoot.toAbsolutePath().normalize();
        Path resolved = root.resolve(path).normalize();
        return resolved.startsWith(root) ? resolved : null;
    }

    /** 从诊断正文里反查到底哪些改动文件被点名了（按 "path:" 格式匹配） */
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

    /** 把结构化语法错误压成最多 5 条的简短文本块，保持与快速诊断输出一致的格式 */
    private static String formatErrors(List<FastSyntaxDiagnostics.SyntaxError> errors) {
        StringBuilder out = new StringBuilder(FastSyntaxDiagnostics.SYNTAX_DIAG_MARKER);
        out.append(" 仍存在 ").append(errors.size()).append(" 处未修复语法错误：");
        int limit = Math.min(errors.size(), 5);
        for (int i = 0; i < limit; i++) {
            out.append('\n').append(errors.get(i).format());
        }
        return out.toString();
    }

    /** 统一为正斜杠且去掉开头 ./ 的相对路径，避免同一文件挂出两条记录 */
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
