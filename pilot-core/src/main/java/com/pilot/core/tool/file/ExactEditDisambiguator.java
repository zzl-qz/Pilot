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

    /** 根据 replace_all 和行号提示从候选命中中敲定最终要改的位置，定不下来就抛带上下文的歧义错。 */
    static List<Match> resolveCandidates(List<Match> candidates, ExactEditBatch.Edit edit, MatchContext ctx) {
        if (candidates.isEmpty()) {
            return List.of();
        }

        // 开启 replace_all 时按范围全收；否则唯一命中直接放行
        if (edit.replaceAll()) {
            return selectForReplaceAll(candidates, edit, ctx);
        }
        if (candidates.size() == 1) {
            return candidates;
        }

        // 多处命中时只有在给了行号提示的情况下才尝试消歧，没给就直接报错
        if (edit.startLine() != null || edit.endLine() != null) {
            return disambiguateByLineHint(candidates, edit.startLine(), edit.endLine(), ctx);
        }
        throw ambiguousMatchError(candidates, ctx, null, false);
    }

    /** 拼装多处命中的报错信息，附带每处行号、建议参数写法以及前后上下文，方便一次补全锚点。 */
    static IllegalArgumentException ambiguousMatchError(List<Match> hits, MatchContext ctx, String detail,
            boolean showHintWindow) {
        List<Integer> oneBased = hits.stream().map(Match::getStartLine).toList();
        List<Integer> zeroBased = hits.stream().map(m -> m.getStartLine() - 1).toList();
        String modePart = ctx.getModeLabel() == null || ctx.getModeLabel().isEmpty() ? ""
                : "（" + ctx.getModeLabel() + "）";
        String reason = detail != null ? detail : "匹配到多处";

        // 批量模式和单处模式的字段路径不一样，提示语按实际调用形态给出示例
        int firstLine = oneBased.getFirst();
        String locationAdvice;
        if (ctx.getEdit().indexed()) {
            String itemPrefix = "edits[" + ctx.getEditIndex() + "]";
            locationAdvice = "请扩大上下文，或在该项中指定 " + itemPrefix + ".start_line / " + itemPrefix + ".end_line（例如 "
                    + itemPrefix + ".start_line: " + firstLine + "）：";
        } else {
            locationAdvice = "请扩大上下文，或指定 start_line（例如 start_line: " + firstLine + "）：";
        }

        // 若是因为行号范围里没命中，顺带把提示行号附近的真实内容打印出来对照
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

    /** replace_all 模式下若带了行号范围，只保留起点落在区间内的命中。 */
    private static List<Match> selectForReplaceAll(List<Match> candidates, ExactEditBatch.Edit edit, MatchContext ctx) {
        if (edit.startLine() == null && edit.endLine() == null) {
            return candidates;
        }

        // 筛选落在 [lo, hi] 内的命中，一处都没落进去就报错并回显提示行号附近内容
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

    /** 用行号区间消歧：按“完整包含 -> 起点落入 -> 存在重叠”由严到宽尝试，只要唯一就选中。 */
    private static List<Match> disambiguateByLineHint(List<Match> candidates, Integer startLine, Integer endLine,
            MatchContext ctx) {
        if (startLine != null && endLine == null) {
            return disambiguateByStartLine(candidates, startLine, ctx);
        }

        // 依次放宽区间判定条件，避免调用方多算或少算一两行就定位失败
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

        // 区间内仍有多处就只展示区间内冲突项，一处没有就展示全文件命中供核对
        String rangeLabel = ExactEditFormatter.formatHintRange(startLine, endLine);
        if (!overlaps.isEmpty()) {
            throw ambiguousMatchError(overlaps, ctx, "在指定行范围 " + rangeLabel + " 内仍匹配到多处", false);
        }
        throw ambiguousMatchError(candidates, ctx,
                "在指定行范围 " + rangeLabel + " 内未命中（文件其他位置共 " + candidates.size() + " 处命中）", true);
    }

    /** 只给了 start_line 时的近邻消歧：精确同行优先，否则要求最近命中与次近命中拉开足够差距。 */
    private static List<Match> disambiguateByStartLine(List<Match> candidates, int startLine, MatchContext ctx) {
        // 精确落在 start_line 且仅此一处，直接命中
        List<Match> exact = candidates.stream().filter(m -> m.getStartLine() == startLine).toList();
        if (exact.size() == 1) {
            return exact;
        }

        // 按距离 start_line 从近到远排，只有明显胜出才自动选中，防把相邻同类代码改错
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

        // 拉不开差距就报错：附近有多处优先列附近几处，否则提示附近未命中并展示其他位置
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
