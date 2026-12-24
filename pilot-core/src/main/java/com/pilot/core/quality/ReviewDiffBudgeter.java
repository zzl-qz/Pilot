package com.pilot.core.quality;

import com.pilot.core.lint.SourceFiles;
import com.pilot.core.multi.UnifiedDiff;
import com.pilot.core.util.FileNames;
import com.pilot.core.util.SecretScrubber;
import lombok.Getter;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 独立代码审查的变更门槛判定、脱敏 Diff 采集与多文件水填充公平预算裁剪工具
 */
final class ReviewDiffBudgeter {

    private static final int MAX_DIFF_CHARS = 12_000; // 送审 diff 总字符硬上限
    private static final int DIFF_SUMMARY_RESERVE = 1_000; // 预留给覆盖说明的字符预算
    private static final int MIN_FILE_DIFF_CHARS = 400; // 展开单文件 diff 的最小配额
    private static final int MIN_SNIPPET_CHARS = 80; // 单文件截断片段最小可读长度
    private static final Set<String> INDENT_SENSITIVE_SUFFIXES = Set.of(".py", ".yaml", ".yml"); // 缩进敏感语言后缀

    private ReviewDiffBudgeter() {
    }

    /**
     * 判断本轮代码变更规模是否值得触发独立审查：按规范化路径去重、过滤纯空白改动，并捕获单文件等行数大改
     */
    static boolean shouldReview(Map<String, TextChange> changes) {
        if (changes == null || changes.isEmpty()) {
            return false;
        }

        // 先按规范路径去重并剔除纯空白改动，2 个及以上生产文件直接达门槛
        Map<String, TextChange> deduplicated = deduplicateSubstantiveChanges(changes);
        if (deduplicated.isEmpty()) {
            return false;
        }
        if (deduplicated.size() >= IndependentCodeReviewer.MIN_CODE_FILES) {
            return true;
        }

        // 单文件改动看新增或删除行数的较大值，避免等行数大重写逃过审查
        Map.Entry<String, TextChange> single = deduplicated.entrySet().iterator().next();
        String patch = UnifiedDiff.create(single.getKey(), single.getValue().before(), single.getValue().after());
        if (patch.isBlank()) {
            return false;
        }
        int[] counts = UnifiedDiff.countChanges(patch);
        return Math.max(counts[0], counts[1]) >= IndependentCodeReviewer.MIN_ADDED_CODE_LINES;
    }

    /** 校验已采集的 diff 列表是否达到触发审查的文件数或单文件行数门槛 */
    static boolean meetsThreshold(List<FileDiff> diffs) {
        if (diffs.isEmpty()) {
            return false;
        }
        if (diffs.size() >= IndependentCodeReviewer.MIN_CODE_FILES) {
            return true;
        }
        FileDiff only = diffs.getFirst();
        return Math.max(only.getAdded(), only.getRemoved()) >= IndependentCodeReviewer.MIN_ADDED_CODE_LINES;
    }

    /**
     * 采集并按路径排序所有实质生产源码 diff；先完整脱敏再进入后续预算截断，防止截断边界劈开多行凭据
     */
    static List<FileDiff> collectProductionDiffs(Map<String, TextChange> changes) {
        // 先去重再逐文件生成 unified diff，并趁整块文本完整时立刻脱敏，防截断把密钥拦腰劈开
        Map<String, TextChange> unique = deduplicateSubstantiveChanges(changes);
        List<FileDiff> diffs = new ArrayList<>(unique.size());
        for (Map.Entry<String, TextChange> entry : unique.entrySet()) {
            String path = entry.getKey();
            TextChange change = entry.getValue();
            String rawPatch = UnifiedDiff.create(path, change.before(), change.after()).strip();
            if (rawPatch.isBlank()) {
                continue;
            }
            int[] counts = UnifiedDiff.countChanges(rawPatch);
            diffs.add(new FileDiff(path, SecretScrubber.scrub(rawPatch), counts[0], counts[1]));
        }

        // 按路径字典序稳定排序，保证送审顺序确定
        diffs.sort(Comparator.comparing(FileDiff::getPath));
        return diffs;
    }

    /**
     * 多文件公平预算分配（Max-Min Water-Filling）：先保小/中文件完整呈现，再均分剩余预算给大文件，
     * 并在预留预算内附带覆盖说明，确保总输出恒不超过 {@code MAX_DIFF_CHARS}
     */
    static String formatProductionDiffs(List<FileDiff> diffs) {
        int totalLength = 0;
        for (int i = 0; i < diffs.size(); i++) {
            totalLength += diffs.get(i).getPatch().length() + (i > 0 ? 1 : 0);
        }
        if (totalLength <= MAX_DIFF_CHARS) return joinPatches(diffs, totalLength);

        // 1. 按水填充算法分配每个文件的可用字符配额
        int bodyBudget = Math.max(MIN_FILE_DIFF_CHARS, MAX_DIFF_CHARS - DIFF_SUMMARY_RESERVE);
        int[] allocations = allocateDiffBudgets(diffs, bodyBudget);
        StringBuilder body = new StringBuilder();
        List<String> coverageNotes = new ArrayList<>();

        // 2. 逐文件渲染完整或行边界截断片段，并记录未完整展开的文件统计
        for (int i = 0; i < diffs.size(); i++) {
            FileDiff diff = diffs.get(i);
            int alloc = allocations[i];
            int sep = body.isEmpty() ? 0 : 1;
            int avail = Math.max(0, alloc - sep);
            if (alloc <= 0) {
                coverageNotes.add("- " + diff.getPath() + " [因预算未展开，总变更 +"
                        + diff.getAdded() + " / -" + diff.getRemoved() + " 行]");
                continue;
            }
            if (diff.getPatch().length() <= avail) {
                appendPatchBlock(body, sep, diff.getPatch());
                continue;
            }
            String maxFooter = truncationFooter(diff.getPatch().length(), diff.getPatch().length(), diff);
            int snippetBudget = avail - maxFooter.length();
            if (snippetBudget < MIN_SNIPPET_CHARS) {
                coverageNotes.add("- " + diff.getPath() + " [因预算未展开，总变更 +"
                        + diff.getAdded() + " / -" + diff.getRemoved() + " 行]");
                continue;
            }
            String snippet = truncateAtLineBoundary(diff.getPatch(), snippetBudget);
            appendPatchBlock(body, sep, snippet + truncationFooter(snippet.length(), diff.getPatch().length(), diff));
            coverageNotes.add("- " + diff.getPath() + " [已截断 " + snippet.length() + "/"
                    + diff.getPatch().length() + " 字符，总变更 +" + diff.getAdded() + " / -"
                    + diff.getRemoved() + " 行]");
        }

        // 3. 在剩余总预算内追加覆盖说明
        if (!coverageNotes.isEmpty()) {
            int remainingSummaryBudget = Math.max(0, MAX_DIFF_CHARS - body.length());
            body.append(boundedCoverageSummary(coverageNotes, remainingSummaryBudget));
        }
        return body.toString();
    }

    /** 规整路径分隔符并剥掉前导 ./，用于改动去重和统一展示 */
    static String normalizePath(String path) {
        if (path == null) {
            return "";
        }
        String value = path.replace('\\', '/').strip();
        while (value.startsWith("./")) {
            value = value.substring(2);
        }
        return value;
    }

    static String normalizeLineEndings(String text) {
        return text.replace("\r\n", "\n").replace('\r', '\n');
    }

    /** 过滤掉非生产代码和纯空白格式化改动，并按规范化路径去重（同文件保留最新快照） */
    private static Map<String, TextChange> deduplicateSubstantiveChanges(Map<String, TextChange> changes) {
        Map<String, TextChange> unique = new LinkedHashMap<>();

        // 只收录有实质内容变化的生产源码，避免格式化或测试文件挤占审查预算
        for (Map.Entry<String, TextChange> entry : changes.entrySet()) {
            String rawPath = entry.getKey();
            TextChange change = entry.getValue();
            if (!SourceFiles.isProductionSource(rawPath) || change == null || change.after() == null
                    || isWhitespaceOnlyChange(rawPath, change.before(), change.after())) {
                continue;
            }
            String path = normalizePath(rawPath);
            if (!path.isEmpty()) {
                unique.put(path, change);
            }
        }
        return unique;
    }

    /** 总长未超预算时直接用换行拼接全部文件 patch */
    private static String joinPatches(List<FileDiff> diffs, int totalLength) {
        StringBuilder out = new StringBuilder(totalLength);
        for (int i = 0; i < diffs.size(); i++) {
            if (i > 0) out.append('\n');
            out.append(diffs.get(i).getPatch());
        }
        return out.toString();
    }

    private static void appendPatchBlock(StringBuilder body, int sep, String text) {
        if (sep > 0) body.append('\n');
        body.append(text);
    }

    private static String truncationFooter(int shown, int total, FileDiff diff) {
        return "\n…（该文件 diff 已截断，展示 " + shown + "/" + total + " 字符，总变更 +"
                + diff.getAdded() + " / -" + diff.getRemoved() + " 行）";
    }

    /** 在剩余字符预算内拼出未完整展开文件的清单，防止提示词里漏报截断事实引发模型瞎猜 */
    private static String boundedCoverageSummary(List<String> notes, int budget) {
        String header = "\n\n[Diff 覆盖说明：以下文件未完整展开，严禁臆测未展示行]";
        if (budget < header.length()) {
            return "";
        }

        // 逐条追加未展开文件说明，预留 36 字符给末尾“另有 N 个文件”汇总行
        StringBuilder out = new StringBuilder(header);
        int tailReserve = 36;
        int included = 0;
        for (int i = 0; i < notes.size(); i++) {
            String line = "\n" + notes.get(i);
            int remainingAfter = notes.size() - i - 1;
            int needed = line.length() + (remainingAfter > 0 ? tailReserve : 0);
            if (out.length() + needed > budget) {
                break;
            }
            out.append(line);
            included++;
        }

        // 若还有文件放不下，在预算允许时补一句省略计数收尾
        int omitted = notes.size() - included;
        if (omitted <= 0) return out.toString();
        String tail = "\n- …（另有 " + omitted + " 个文件未完整展开）";
        if (out.length() + tail.length() <= budget) out.append(tail);
        return out.toString();
    }

    /** Max-Min 水填充分配各文件字符配额：按 patch 从小到大先让小文件吃饱，再把余量均摊给大文件 */
    private static int[] allocateDiffBudgets(List<FileDiff> diffs, int totalBudget) {
        int count = diffs.size();
        int[] allocations = new int[count];
        Integer[] order = new Integer[count];
        for (int i = 0; i < count; i++) {
            order[i] = i;
        }
        Arrays.sort(order, Comparator.comparingInt(i -> diffs.get(i).getPatch().length()));
        int remainingBudget = totalBudget;
        int remainingFiles = count;
        for (int pos = 0; pos < count && remainingBudget > 0 && remainingFiles > 0; pos++) {
            int idx = order[pos];
            // 按最终渲染顺序预留 1 字节给文件间换行分隔符，避免最短文件非首文件时差 1 字节被误截断
            int needed = diffs.get(idx).getPatch().length() + (idx > 0 ? 1 : 0);
            int share = remainingBudget / remainingFiles;
            if (needed <= share
                    || (share < MIN_FILE_DIFF_CHARS && needed <= MIN_FILE_DIFF_CHARS && remainingBudget >= needed)) {
                allocations[idx] = needed;
                remainingBudget -= needed;
                remainingFiles--;
                continue;
            }
            if (share < MIN_FILE_DIFF_CHARS) {
                allocateMinimumSlices(diffs, order, pos, remainingFiles, remainingBudget, allocations);
                break;
            }
            allocateEvenShare(diffs, order, pos, remainingFiles, remainingBudget, allocations);
            break;
        }
        return allocations;
    }

    /** 人均配额跌破最小展开门槛时，只挑前几个能拿到完整最小片段的文件展开，避免全员截成碎渣 */
    private static void allocateMinimumSlices(List<FileDiff> diffs, Integer[] order, int pos, int remainingFiles,
            int remainingBudget, int[] allocations) {
        int expandable = Math.min(remainingFiles, remainingBudget / MIN_FILE_DIFF_CHARS);
        if (expandable <= 0) return;
        int budget = remainingBudget;
        for (int k = pos, left = expandable; k < order.length && left > 0; k++, left--) {
            int targetIdx = order[k];
            int targetNeeded = diffs.get(targetIdx).getPatch().length() + 1;
            int grant = Math.min(targetNeeded, budget / left);
            allocations[targetIdx] = grant;
            budget -= grant;
        }
    }

    /** 将剩余预算均匀分摊给剩下的大文件（余数按顺序逐个补 1 字符） */
    private static void allocateEvenShare(List<FileDiff> diffs, Integer[] order, int pos, int remainingFiles,
            int remainingBudget, int[] allocations) {
        int base = remainingBudget / remainingFiles;
        int extra = remainingBudget % remainingFiles;
        for (int k = pos; k < order.length; k++) {
            int targetIdx = order[k];
            int grant = base + (extra-- > 0 ? 1 : 0);
            allocations[targetIdx] = Math.min(diffs.get(targetIdx).getPatch().length() + 1, grant);
        }
    }

    /** 在不超过 maxChars 的前提下尽量退回换行边界截断，并避开 UTF-16 代理对中间切坏字符 */
    private static String truncateAtLineBoundary(String text, int maxChars) {
        if (text.length() <= maxChars) {
            return text;
        }
        int cut = maxChars;
        int newline = text.lastIndexOf('\n', cut);
        if (newline >= maxChars / 2) {
            cut = newline;
        }
        if (cut > 0 && Character.isHighSurrogate(text.charAt(cut - 1))) {
            cut--;
        }
        return text.substring(0, Math.max(0, cut));
    }

    /**
     * 跨语言安全的纯空白改动判定：Python/YAML 保留行首缩进语义，其余语言保留行内字面量空格语义
     */
    private static boolean isWhitespaceOnlyChange(String path, String before, String after) {
        if (before == null) {
            return after.isBlank();
        }
        if (before.equals(after)) {
            return true;
        }
        boolean indentSensitive = INDENT_SENSITIVE_SUFFIXES.contains(FileNames.dotExtension(path));
        return canonicalNonEmptyLines(before, indentSensitive).equals(canonicalNonEmptyLines(after, indentSensitive));
    }

    /** 抽出全部非空行做归一化对比；缩进敏感语言保留行首空白，其余语言去首尾空白 */
    private static List<String> canonicalNonEmptyLines(String text, boolean preserveLeadingIndent) {
        String normalized = normalizeLineEndings(text);
        List<String> lines = new ArrayList<>();
        for (String line : normalized.split("\n", -1)) {
            String clean = preserveLeadingIndent ? line.stripTrailing() : line.strip();
            if (!clean.isEmpty()) {
                lines.add(clean);
            }
        }
        return lines;
    }

    @Getter
    static class FileDiff {

        private final String path; // 规范化后的相对路径
        private final String patch; // 已脱敏的 unified diff 正文
        private final int added; // 新增行数
        private final int removed; // 删除行数

        FileDiff(String path, String patch, int added, int removed) {
            this.path = path;
            this.patch = patch;
            this.added = added;
            this.removed = removed;
        }
    }
}
