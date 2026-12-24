package com.pilot.core.tool.file;

import com.pilot.core.tool.file.ApplyPatchPlanner.PatchException;
import com.pilot.core.tool.file.PatchParser.Hunk;
import com.pilot.core.util.Texts;
import lombok.Getter;

import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 补丁 @@ 定位头与作用域消歧器：解析 unified 行号头与符号块边界、执行多处命中消歧及锚点窗口回显
 */
final class ApplyPatchHeaderScope {

    private static final int ANCHOR_WINDOW_RADIUS = 8; // 定位失败时锚点附近回显半径
    private static final int ANCHOR_LINE_MAX_CHARS = 160; // 锚点回显单行截断长度
    private static final int MAX_AMBIGUOUS_PREVIEW_HITS = 4; // 多处命中预览最多展示候选数
    private static final int AMBIGUOUS_CONTEXT_LINES = 2; // 多处命中预览前后上下文行数
    private static final int PREFERRED_LINE_CLOSE_DISTANCE = 8; // 行号头极近唯一判定半径
    private static final int PREFERRED_LINE_MAX_DISTANCE = 50; // 行号头自适应消歧最大行距
    private static final int PREFERRED_LINE_MIN_MARGIN = 15; // 次近候选需拉开的最小行差
    private static final int PREFERRED_LINE_RATIO_FACTOR = 2; // 次近候选距离与最近候选的最小倍率
    private static final Pattern UNIFIED_HEADER =
            Pattern.compile("^-(\\d+)(?:,\\d+)?(?:\\s+\\+\\d+(?:,\\d+)?)?(?:\\s*@@\\s*(.*))?$"); // unified diff 行号头正则

    private ApplyPatchHeaderScope() {
    }

    static int parseUnifiedPreferredLine(String header) {
        Matcher unified = UNIFIED_HEADER.matcher(header.strip());
        return unified.matches() ? Integer.parseInt(unified.group(1)) : -1;
    }

    /**
     * 支持标准 unified diff 行号头（@@ -L,N +L,N @@）及符号定位头（含作用域边界用于多处命中消歧）
     */
    static HeaderScope resolveHeaderScope(List<String> lines, String header, int from) {
        String trimmed = header.strip();
        Matcher unified = UNIFIED_HEADER.matcher(trimmed);
        if (unified.matches()) return resolveUnifiedHeaderScope(lines, unified, from);
        int at = indexOfLine(lines, trimmed, from);
        return at >= 0 ? new HeaderScope(at + 1, -1, findSymbolScopeEnd(lines, at)) : null;
    }

    private static HeaderScope resolveUnifiedHeaderScope(List<String> lines, Matcher unified, int from) {
        int lineNum = Integer.parseInt(unified.group(1));
        String trailing = unified.group(2);
        if (trailing == null || trailing.isBlank()) return new HeaderScope(from, lineNum, Integer.MAX_VALUE);
        int found = indexOfLineNearest(lines, trailing, from, lineNum);
        // 不截断前文扫描，保留 cursor 下界并将 lineNum 仅作为多处命中的消歧权重
        return found >= 0
                ? new HeaderScope(found + 1, lineNum, findSymbolScopeEnd(lines, found))
                : new HeaderScope(from, lineNum, Integer.MAX_VALUE);
    }

    /**
     * 基于 @@ 符号作用域与 unified 行号头消歧；无 @@ 或作用域内仍不唯一时保持严格报错，绝不猜测
     */
    static List<Integer> disambiguateHunkHits(List<Integer> hits, HeaderScope scope) {
        if (hits.size() <= 1 || scope == null) return hits;
        List<Integer> current = narrowBySymbolScope(hits, scope.getScopeEndExclusive());
        if (current.size() == 1 || scope.getPreferredLine() <= 0) return current;
        List<Integer> byLine = disambiguateByPreferredLine(current, scope.getPreferredLine());
        return byLine.size() == 1 ? byLine : current;
    }

    private static List<Integer> narrowBySymbolScope(List<Integer> hits, int scopeEndExclusive) {
        if (scopeEndExclusive == Integer.MAX_VALUE) return hits;
        List<Integer> inScope = hits.stream().filter(at -> at < scopeEndExclusive).toList();
        return inScope.isEmpty() ? hits : inScope;
    }

    /** 构造多处命中歧义报错，顺带给出带行号的 @@ 定位示例和各候选处上下文预览 */
    static PatchException ambiguousHunk(List<String> lines, List<Integer> hits, int wantedSize, String shown,
            int number) {
        int firstLine = hits.getFirst() + 1;
        String exampleHeader = hits.size() > 1 ? "@@ -" + firstLine + " @@ 或 @@ -" + (hits.get(1) + 1) + " @@"
                : "@@ -" + firstLine + " @@";
        return new PatchException(shown + " 的 hunk " + number + " 匹配到多处（第 "
                + ExactEditFormatter.formatZeroBasedLines(hits) + " 行），无法唯一定位。请改用带行号定位的 hunk 头（如 " + exampleHeader
                + "）或补足前后 2–3 行唯一上下文（也可用 @@ 函数/类名 缩小范围）：\n"
                + ExactEditFormatter.formatAmbiguousMatches(lines, hits, wantedSize, MAX_AMBIGUOUS_PREVIEW_HITS,
                        AMBIGUOUS_CONTEXT_LINES),
                firstLine);
    }

    /**
     * 定位失败时若存在 @@ 行号头或 @@ 符号锚点，直接回显该锚点 ±8 行带行号原文
     */
    static String formatAnchorWindow(List<String> lines, Hunk hunk, HeaderScope scope) {
        if (lines == null || lines.isEmpty() || scope == null) {
            return "";
        }

        // 优先用 unified 行号头当锚点；没有行号头但命中了 @@ 符号头时用符号所在行当锚点
        int anchorLine;
        String label;
        if (scope.getPreferredLine() > 0) {
            anchorLine = scope.getPreferredLine();
            label = "@@ -" + anchorLine;
        } else if (hunk.header() != null && !hunk.header().isBlank() && scope.getStart() > 0) {
            anchorLine = scope.getStart();
            label = "@@ " + Texts.oneLine(hunk.header(), 40);
        } else {
            return "";
        }

        // 把锚点夹紧到文件合法行范围内，渲染前后 ±8 行并高亮锚点行本身
        int total = lines.size();
        int clamped = Math.max(1, Math.min(total, anchorLine));
        int windowFrom = Math.max(1, clamped - ANCHOR_WINDOW_RADIUS);
        int windowTo = Math.min(total, clamped + ANCHOR_WINDOW_RADIUS);

        StringBuilder out = new StringBuilder();
        out.append("定位点（").append(label).append("）附近第 ").append(windowFrom).append('-').append(windowTo).append(" 行");
        if (anchorLine > total) {
            out.append("（超出文件总行数 ").append(total).append("，以下为末尾实际内容）：");
        } else {
            out.append("实际内容：");
        }
        for (int line = windowFrom; line <= windowTo; line++) {
            out.append(line == clamped && anchorLine <= total ? "\n> " : "\n  ").append(line).append(": ")
                    .append(Texts.oneLine(lines.get(line - 1), ANCHOR_LINE_MAX_CHARS));
        }
        return out.toString();
    }

    /** 按 unified 行号头做严格保守消歧：只有最近候选明显领先次近候选时才唯一选中，否则保留歧义报错 */
    private static List<Integer> disambiguateByPreferredLine(List<Integer> candidates, int targetLine) {
        // 先扫一遍算出距离 targetLine 最近与次近的两个候选距离
        int bestAt = -1;
        int bestDist = Integer.MAX_VALUE;
        int secondDist = Integer.MAX_VALUE;
        for (int at : candidates) {
            int dist = Math.abs((at + 1) - targetLine);
            if (dist < bestDist) {
                secondDist = bestDist;
                bestDist = dist;
                bestAt = at;
            } else if (dist < secondDist) {
                secondDist = dist;
            }
        }
        if (bestAt < 0) {
            return candidates;
        }

        // 三档安全消歧：精确命中该行 / 唯一落在 8 行半径内 / 落在 50 行内且比第二名近至少 15 行且达到 2 倍优势
        if (bestDist == 0 && secondDist > 0) {
            return List.of(bestAt);
        }
        if (bestDist <= PREFERRED_LINE_CLOSE_DISTANCE && secondDist > PREFERRED_LINE_CLOSE_DISTANCE) {
            return List.of(bestAt);
        }
        if (bestDist <= PREFERRED_LINE_MAX_DISTANCE && secondDist - bestDist >= PREFERRED_LINE_MIN_MARGIN
                && secondDist >= bestDist * PREFERRED_LINE_RATIO_FACTOR) {
            return List.of(bestAt);
        }
        return candidates;
    }

    /** 按缩进估算 @@ 符号锚点对应函数/代码块的大致结束行，用来在多处同名命中时框定作用域 */
    private static int findSymbolScopeEnd(List<String> lines, int anchorIdx) {
        // 向下跳过空行、注释行和缩进更深的块体行；回到同级或更浅缩进（非 else/catch/finally 续接）即认为作用域结束
        int anchorIndent = leadingIndentWidth(lines.get(anchorIdx));
        for (int i = anchorIdx + 1; i < lines.size(); i++) {
            String line = lines.get(i);
            if (line.isBlank()) {
                continue;
            }
            String trimmed = line.strip();
            if (isCommentOnlyLine(trimmed)) {
                continue;
            }
            if (leadingIndentWidth(line) > anchorIndent) continue;
            if (trimmed.startsWith("}")) return i + 1;
            if (!trimmed.startsWith("else") && !trimmed.startsWith("catch") && !trimmed.startsWith("finally")) {
                return i;
            }
        }
        return lines.size();
    }

    private static boolean isCommentOnlyLine(String trimmed) {
        return trimmed.startsWith("//") || trimmed.startsWith("/*") || trimmed.startsWith("*")
                || trimmed.startsWith("#");
    }

    private static int leadingIndentWidth(String line) {
        int width = 0;
        for (int i = 0; i < line.length(); i++) {
            char c = line.charAt(i);
            if (c == ' ') {
                width++;
            } else if (c == '\t') {
                width += 4;
            } else {
                break;
            }
        }
        return width;
    }

    private static int indexOfLine(List<String> lines, String header, int from) {
        return indexOfLineNearest(lines, header, from, -1);
    }

    /** 按精确相等 -> 前缀匹配 -> 子串包含 3 档逐级查找 @@ 符号定位行，有 preferredLine 时挑离它最近的 */
    private static int indexOfLineNearest(List<String> lines, String header, int from, int preferredLine) {
        String needle = header.strip();
        int targetIdx = preferredLine > 0 ? preferredLine - 1 : -1;
        for (int tier = 0; tier < 3; tier++) {
            int best = indexOfLineInTier(lines, needle, from, targetIdx, tier);
            if (best >= 0) return best;
        }
        return -1;
    }

    private static int indexOfLineInTier(List<String> lines, String needle, int from, int targetIdx, int tier) {
        int best = -1;
        int bestDist = Integer.MAX_VALUE;
        for (int i = from; i < lines.size(); i++) {
            if (!matchesHeaderTier(lines.get(i).strip(), needle, tier)) continue;
            if (targetIdx < 0) return i;
            int dist = Math.abs(i - targetIdx);
            if (dist < bestDist) {
                bestDist = dist;
                best = i;
            }
        }
        return best;
    }

    private static boolean matchesHeaderTier(String stripped, String needle, int tier) {
        return switch (tier) {
            case 0 -> stripped.equals(needle);
            case 1 -> stripped.startsWith(needle);
            default -> stripped.contains(needle);
        };
    }

    @Getter
    static class HeaderScope {

        private final int start; // 本次扫描起始行索引（0-based）
        private final int preferredLine; // unified 行号头提示的 1-based 偏好行号，无则为 -1
        private final int scopeEndExclusive; // 符号作用域结束行索引（不含），无界为 Integer.MAX_VALUE

        HeaderScope(int start, int preferredLine, int scopeEndExclusive) {
            this.start = start;
            this.preferredLine = preferredLine;
            this.scopeEndExclusive = scopeEndExclusive;
        }

        static HeaderScope plain(int start) {
            return new HeaderScope(start, -1, Integer.MAX_VALUE);
        }
    }
}
