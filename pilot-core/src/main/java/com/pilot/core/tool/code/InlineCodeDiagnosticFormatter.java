package com.pilot.core.tool.code;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import com.pilot.core.tool.code.InlineCodeDiagnostics.BlockingError;
import com.pilot.core.tool.code.InlineCodeDiagnostics.SharedState;
import com.pilot.core.tool.code.InlineCodeDiagnostics.TargetFile;
import com.pilot.core.util.HostOs;

import tools.jackson.databind.JsonNode;

/**
 * 内联代码诊断增量对比与格式化工具：负责抗行号平移的多重集差集、Top-N 有界裁剪与进程内语法错误映射
 */
final class InlineCodeDiagnosticFormatter {

    private static final int MAX_REPORTED_ERRORS = 5; // 单次内联诊断最多展示的阻塞错误条数
    private static final int MAX_OUTPUT_CHARS = 900; // 单次内联诊断输出最大字符预算
    private static final boolean WINDOWS = HostOs.isWindows(); // 当前宿主是否为 Windows

    private InlineCodeDiagnosticFormatter() {
    }

    static List<BlockingError> checkJsonBlockingErrors(Path file, String displayPath) {
        return LocalCodeChecker.checkJsonSyntax(file, displayPath).stream()
                .map(entry -> new BlockingError(displayPath, entry.line(), entry.column(), entry.message())).toList();
    }

    static List<BlockingError> checkJavaSyntaxBlockingErrors(Path file, String displayPath) {
        return LocalCodeChecker.checkJavaSyntax(file, displayPath).stream()
                .map(entry -> new BlockingError(displayPath, entry.line(), entry.column(), entry.message())).toList();
    }

    static List<BlockingError> extractLspErrors(String displayPath, List<JsonNode> nodes) {
        return InlineSemanticImpact.extractLspErrors(displayPath, nodes);
    }

    static String canonicalPathKey(Path path) {
        return InlineSemanticImpact.canonicalPathKey(path, WINDOWS);
    }

    /**
     * 抗行号平移的多重集增量对比：先消去 (行号, 规范消息) 完全一致的存量错误，
     * 再按规范消息频次消去因上方插删行导致行号平移的存量错误，余下即本次净新增错误
     */
    static List<BlockingError> computeDelta(List<BlockingError> before, List<BlockingError> after) {
        if (after == null || after.isEmpty()) {
            return List.of();
        }
        if (before == null || before.isEmpty()) {
            return after;
        }
        Map<String, Integer> exactBefore = new HashMap<>();
        Map<String, Integer> messageBefore = new HashMap<>();
        for (BlockingError err : before) {
            String normMsg = normalizeMessage(err.message());
            exactBefore.merge(err.line() + "|" + normMsg, 1, Integer::sum);
            messageBefore.merge(normMsg, 1, Integer::sum);
        }

        // 1. 优先消去行号与消息完全一致的存量错误
        List<BlockingError> unmatched = new ArrayList<>();
        for (BlockingError err : after) {
            String normMsg = normalizeMessage(err.message());
            String exactKey = err.line() + "|" + normMsg;
            Integer exactCount = exactBefore.get(exactKey);
            if (exactCount != null && exactCount > 0) {
                exactBefore.put(exactKey, exactCount - 1);
                decrement(messageBefore, normMsg);
                continue;
            }
            unmatched.add(err);
        }

        // 2. 再按规范消息频次消去因行号平移产生的存量错误
        List<BlockingError> added = new ArrayList<>();
        for (BlockingError err : unmatched) {
            String normMsg = normalizeMessage(err.message());
            Integer msgCount = messageBefore.get(normMsg);
            if (msgCount != null && msgCount > 0) {
                messageBefore.put(normMsg, msgCount - 1);
                continue;
            }
            added.add(err);
        }
        return added;
    }

    /** 对阻塞错误按文本去重并按条数（Top 5）和总字符预算（900 字符）双保险截断 */
    static String formatReport(List<BlockingError> rawErrors, boolean allFromDelta) {
        // 先按格式化后的完整文案去重，保序取前 MAX_REPORTED_ERRORS 条
        Map<String, BlockingError> unique = new LinkedHashMap<>();
        for (BlockingError error : rawErrors) {
            unique.putIfAbsent(error.format(), error);
        }
        List<BlockingError> deduped = new ArrayList<>(unique.values());
        int total = deduped.size();
        int limit = Math.min(total, MAX_REPORTED_ERRORS);
        String prefix = allFromDelta ? "[内联诊断] 本次新增 " : "[内联诊断] 本文件存在 ";
        int reservedHeaderLen = (prefix + total + " 处错误（显示前 " + limit + " 条）：").length();

        // 逐条拼接正文，至少保留第 1 条，之后超出字符上限立即截断，防止刷爆工具返回
        StringBuilder body = new StringBuilder();
        int shown = 0;
        for (int i = 0; i < limit; i++) {
            String line = "\n" + deduped.get(i).format();
            if (shown > 0 && reservedHeaderLen + body.length() + line.length() > MAX_OUTPUT_CHARS) {
                break;
            }
            body.append(line);
            shown++;
        }
        String header = total > shown ? prefix + total + " 处错误（显示前 " + shown + " 条）："
                : prefix + total + " 处错误：";
        return header + body;
    }

    /** 把多重集计数减 1，防负值 */
    private static void decrement(Map<String, Integer> counts, String key) {
        Integer current = counts.get(key);
        if (current != null && current > 0) {
            counts.put(key, current - 1);
        }
    }

    private static String normalizeMessage(String message) {
        return message == null ? "" : message.replaceAll("\\s+", " ").strip();
    }

    /**
     * 单次写盘诊断结果的错误累加器
     */
    static class ErrorAccumulator {

        private final List<BlockingError> reported = new ArrayList<>(); // 汇总后的待上报错误列表
        private boolean allFromDelta = true; // 上报错误是否全部来自有基线的净新增对比
        private boolean hasAnyError; // 是否存在至少一条待上报错误

        /** 更新最新错误基线，并与写前基线做差集；没有写前基线时全量上报并把标题降级为“本文件存在” */
        void record(TargetFile target, List<BlockingError> errors, Map<String, List<BlockingError>> baselines,
                SharedState state) {
            state.putBaseline(target.fileKey(), errors);
            List<BlockingError> before = baselines.get(target.fileKey());
            List<BlockingError> selected = before != null ? computeDelta(before, errors) : errors;
            if (!selected.isEmpty()) {
                hasAnyError = true;
                if (before == null) {
                    allFromDelta = false;
                }
                reported.addAll(selected);
            }
        }

        String formatReport() {
            if (!hasAnyError || reported.isEmpty()) {
                return "";
            }
            return InlineCodeDiagnosticFormatter.formatReport(reported, allFromDelta);
        }
    }
}
