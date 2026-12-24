package com.pilot.core.tool.file;

import com.pilot.core.tool.file.ExactEditMatcher.Match;
import lombok.Getter;

import java.util.Comparator;
import java.util.List;

/**
 * 精确替换多处命中消歧器：处理 replace_all 范围筛选、start_line/end_line 邻近与自适应行距消歧及歧义报错装配
 */
final class ExactEditDisambiguator {

    private static final int LINE_HINT_CLOSE_PROXIMITY = 5; // start_line 极近距离唯一判定半径
    private static final int LINE_HINT_MAX_PROXIMITY = 30; // start_line 自适应消歧最大行距
    private static final int LINE_HINT_MIN_MARGIN = 15; // 次近命中必须拉开的最小行差
    private static final int LINE_HINT_RATIO_FACTOR = 2; // 次近命中距离与最近命中的最小倍率

    private ExactEditDisambiguator() {
    }

    static List<Match> resolveCandidates(List<Match> candidates, ExactEditBatch.Edit edit, MatchContext ctx) {
        if (candidates.isEmpty()) {
            return List.of();
        }
        if (edit.replaceAll()) {
            return selectForReplaceAll(candidates, edit, ctx);
        }
        if (candidates.size() == 1) {
            return candidates;
        }
        if (edit.startLine() != null || edit.endLine() != null) {
            return disambiguateByLineHint(candidates, edit.startLine(), edit.endLine(), ctx);
        }
        throw ambiguousMatchError(candidates, ctx, null, false);
    }

    static IllegalArgumentException ambiguousMatchError(List<Match> hits, MatchContext ctx, String detail,
            boolean showHintWindow) {
        List<Integer> oneBased = hits.stream().map(Match::getStartLine).toList();
        List<Integer> zeroBased = hits.stream().map(m -> m.getStartLine() - 1).toList();
        String modePart = ctx.getModeLabel() == null || ctx.getModeLabel().isEmpty() ? ""
                : "（" + ctx.getModeLabel() + "）";
        String reason = detail != null ? detail : "匹配到多处";
        int firstLine = oneBased.getFirst();
        String locationAdvice;
        if (ctx.getEdit().indexed()) {
            String itemPrefix = "edits[" + ctx.getEditIndex() + "]";
            locationAdvice = "请扩大上下文，或在该项中指定 " + itemPrefix + ".start_line / " + itemPrefix + ".end_line（例如 "
                    + itemPrefix + ".start_line: " + firstLine + "）：";
        } else {
            locationAdvice = "请扩大上下文，或指定 start_line（例如 start_line: " + firstLine + "）：";
        }

        StringBuilder message = new StringBuilder();
        message.append("edits[").append(ctx.getEditIndex()).append("] 的 old_string").append(modePart).append(reason)
                .append("（第 ").append(ExactEditFormatter.formatLineNumbers(oneBased)).append(" 行），无法唯一定位。")
                .append(locationAdvice);
        String actualWindow = showHintWindow
                ? ExactEditFormatter.formatLinesAroundHint(ctx.getSourceLines(),
                        ctx.getEdit().startLine(), ctx.getEdit().endLine())
                : "";
        if (!actualWindow.isEmpty()) {
            message.append('\n').append(actualWindow).append("\n文件其他位置的命中：");
        }
        message.append('\n').append(
                ExactEditFormatter.formatAmbiguousMatches(ctx.getSourceLines(), zeroBased, ctx.getMatchLines()));
        return new IllegalArgumentException(message.toString());
    }

    private static List<Match> selectForReplaceAll(List<Match> candidates, ExactEditBatch.Edit edit, MatchContext ctx) {
        if (edit.startLine() == null && edit.endLine() == null) {
            return candidates;
        }
        int lo = edit.startLine() == null ? 1 : edit.startLine();
        int hi = edit.endLine() == null ? Integer.MAX_VALUE : edit.endLine();
        List<Match> filtered = candidates.stream().filter(m -> m.getStartLine() >= lo && m.getStartLine() <= hi)
                .toList();
        if (filtered.isEmpty()) {
            String rangeLabel = ExactEditFormatter.formatHintRange(edit.startLine(), edit.endLine());
            throw ambiguousMatchError(candidates, ctx,
                    "在指定行范围 " + rangeLabel + " 内未命中（文件其他位置共 " + candidates.size() + " 处命中）", true);
        }
        return filtered;
    }

    private static List<Match> disambiguateByLineHint(List<Match> candidates, Integer startLine, Integer endLine,
            MatchContext ctx) {
        if (startLine != null && endLine == null) {
            return disambiguateByStartLine(candidates, startLine, ctx);
        }
        int lo = startLine == null ? 1 : startLine;
        int hi = endLine == null ? Integer.MAX_VALUE : endLine;
        List<Match> contained = candidates.stream().filter(m -> m.getStartLine() >= lo && m.getEndLine() <= hi)
                .toList();
        if (contained.size() == 1) {
            return contained;
        }
        List<Match> startsIn = candidates.stream().filter(m -> m.getStartLine() >= lo && m.getStartLine() <= hi)
                .toList();
        if (startsIn.size() == 1) {
            return startsIn;
        }
        List<Match> overlaps = candidates.stream().filter(m -> m.getEndLine() >= lo && m.getStartLine() <= hi).toList();
        if (overlaps.size() == 1) {
            return overlaps;
        }
        String rangeLabel = ExactEditFormatter.formatHintRange(startLine, endLine);
        if (!overlaps.isEmpty()) {
            throw ambiguousMatchError(overlaps, ctx, "在指定行范围 " + rangeLabel + " 内仍匹配到多处", false);
        }
        throw ambiguousMatchError(candidates, ctx,
                "在指定行范围 " + rangeLabel + " 内未命中（文件其他位置共 " + candidates.size() + " 处命中）", true);
    }

    private static List<Match> disambiguateByStartLine(List<Match> candidates, int startLine, MatchContext ctx) {
        List<Match> exact = candidates.stream().filter(m -> m.getStartLine() == startLine).toList();
        if (exact.size() == 1) {
            return exact;
        }
        List<Match> byDistance = candidates.stream()
                .sorted(Comparator.comparingInt((Match m) -> Math.abs(m.getStartLine() - startLine))
                        .thenComparingInt(Match::getStartLine))
                .toList();
        int nearestDist = Math.abs(byDistance.get(0).getStartLine() - startLine);
        int secondDist = Math.abs(byDistance.get(1).getStartLine() - startLine);
        boolean closeUnique = nearestDist <= LINE_HINT_CLOSE_PROXIMITY && secondDist > LINE_HINT_CLOSE_PROXIMITY;
        boolean adaptiveUnique = nearestDist <= LINE_HINT_MAX_PROXIMITY
                && secondDist >= nearestDist * LINE_HINT_RATIO_FACTOR
                && (secondDist - nearestDist) >= LINE_HINT_MIN_MARGIN;
        if (closeUnique || adaptiveUnique) {
            return List.of(byDistance.get(0));
        }
        List<Match> near = candidates.stream()
                .filter(m -> Math.abs(m.getStartLine() - startLine) <= LINE_HINT_MAX_PROXIMITY).toList();
        if (near.size() > 1) {
            throw ambiguousMatchError(near, ctx, "在 start_line=" + startLine + " 附近仍匹配到多处", false);
        }
        throw ambiguousMatchError(candidates, ctx,
                "在 start_line=" + startLine + " 附近未命中（文件其他位置共 " + candidates.size() + " 处命中）", true);
    }

    @Getter
    static class MatchContext {

        private final List<String> sourceLines; // 源文件全部行列表
        private final int editIndex; // 当前替换项在批次中的下标
        private final int matchLines; // 目标旧文本跨越的行数
        private final String modeLabel; // 命中的容错档位中文描述
        private final ExactEditBatch.Edit edit; // 当前替换项定义

        MatchContext(List<String> sourceLines, int editIndex, int matchLines, String modeLabel,
                ExactEditBatch.Edit edit) {
            this.sourceLines = sourceLines;
            this.editIndex = editIndex;
            this.matchLines = matchLines;
            this.modeLabel = modeLabel;
            this.edit = edit;
        }
    }
}
