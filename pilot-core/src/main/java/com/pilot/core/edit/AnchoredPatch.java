// 已遵守 Clean Code 规范版本：v1.0
package com.pilot.core.edit;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

import com.pilot.kit.util.Checks;

/**
 * 内存级行指纹补丁应用器：先全量校验锚点与区间重叠，再自底向上无漂移应用修改。
 */
public final class AnchoredPatch {
    private static final int CONFLICT_WINDOW_RADIUS = 3;

    private AnchoredPatch() {
    }

    /**
     * 对单个文件文本应用一组行指纹编辑操作，保持原换行符风格与末尾换行习惯。
     *
     * <p>示例：{@code String updated = AnchoredPatch.applyToContent("App.java", source, List.of(operation));}
     */
    public static String applyToContent(String fileLabel, String originalContent,
        List<AnchoredEditOperation> operations) {
        Checks.isNotNull(originalContent,
            () -> new IllegalArgumentException("Original content null is invalid: expected non-null string"));
        Checks.isTrue(operations != null && !operations.isEmpty(), () -> new IllegalArgumentException(
            "Operations list is empty: expected at least one AnchoredEditOperation"));
        boolean hasBom = originalContent.startsWith("\uFEFF");
        String body = hasBom ? originalContent.substring(1) : originalContent;
        String lineSeparator = detectLineSeparator(body);
        boolean hasTrailingNewline = body.endsWith("\n") || body.endsWith("\r");
        List<String> lines = splitIntoLines(body);
        validateAllAnchors(fileLabel, lines, operations);
        validateNonOverlapping(fileLabel, operations);
        applyOperationsBottomUp(lines, operations);
        String joined = joinLines(lines, lineSeparator, hasTrailingNewline);
        return hasBom ? "\uFEFF" + joined : joined;
    }

    private static String detectLineSeparator(String content) {
        int crlf = 0;
        int lf = 0;
        int cr = 0;
        int len = content.length();
        for (int i = 0; i < len; i++) {
            char ch = content.charAt(i);
            if (ch == '\r') {
                if (i + 1 < len && content.charAt(i + 1) == '\n') {
                    crlf++;
                    i++;
                } else {
                    cr++;
                }
            } else if (ch == '\n') {
                lf++;
            }
        }
        if (crlf > lf && crlf >= cr) {
            return "\r\n";
        }
        if (cr > lf && cr > crlf) {
            return "\r";
        }
        return "\n";
    }

    private static List<String> splitIntoLines(String content) {
        if (content.isEmpty()) {
            return new ArrayList<>();
        }
        String normalized = content.replace("\r\n", "\n").replace('\r', '\n');
        if (normalized.endsWith("\n")) {
            normalized = normalized.substring(0, normalized.length() - 1);
        }
        String[] parts = normalized.split("\n", -1);
        List<String> lines = new ArrayList<>(parts.length);
        for (String part : parts) {
            lines.add(part);
        }
        return lines;
    }

    private static List<String> splitReplacementLines(String replacementText) {
        // 空串在 REPLACE_RANGE / INSERT_AFTER 中代表写入单个空行，删除行应显式使用 DELETE_RANGE。
        if (replacementText.isEmpty()) {
            return List.of("");
        }
        return splitIntoLines(replacementText);
    }

    private static void validateAllAnchors(String fileLabel, List<String> lines,
        List<AnchoredEditOperation> operations) {
        for (AnchoredEditOperation operation : operations) {
            assertAnchorMatches(fileLabel, lines, operation.startAnchor());
            if (!operation.endAnchor().equals(operation.startAnchor())) {
                assertAnchorMatches(fileLabel, lines, operation.endAnchor());
            }
        }
    }

    private static void assertAnchorMatches(String fileLabel, List<String> lines, LineAnchor anchor) {
        Checks.isTrue(LineFingerprint.isMatchingLine(anchor, lines), () -> {
            int startLine = Math.max(1, anchor.lineNumber() - CONFLICT_WINDOW_RADIUS);
            int endLine = Math.min(lines.size(), anchor.lineNumber() + CONFLICT_WINDOW_RADIUS);
            String window = LineFingerprint.formatWindow(lines, startLine, endLine);
            return new AnchorMismatchException(fileLabel, anchor, window);
        });
    }

    private static void validateNonOverlapping(String fileLabel, List<AnchoredEditOperation> operations) {
        List<AnchoredEditOperation> ascending = new ArrayList<>(operations);
        ascending.sort(Comparator.comparingInt(item -> item.startAnchor().lineNumber()));
        for (int i = 1; i < ascending.size(); i++) {
            AnchoredEditOperation previous = ascending.get(i - 1);
            AnchoredEditOperation current = ascending.get(i);
            Checks.isTrue(current.startAnchor().lineNumber() > previous.endAnchor().lineNumber(),
                () -> new IllegalArgumentException(
                    "Overlapping edit ranges in " + fileLabel + ": [" + previous.startAnchor().format() + ".."
                        + previous.endAnchor().format() + "] and [" + current.startAnchor().format() + ".."
                        + current.endAnchor().format() + "] overlap: expected disjoint line ranges"));
        }
    }

    private static void applyOperationsBottomUp(List<String> lines, List<AnchoredEditOperation> operations) {
        List<AnchoredEditOperation> descending = new ArrayList<>(operations);
        descending
            .sort(Comparator.<AnchoredEditOperation>comparingInt(item -> item.startAnchor().lineNumber()).reversed());
        for (AnchoredEditOperation operation : descending) {
            applySingleOperation(lines, operation);
        }
    }

    private static void applySingleOperation(List<String> lines, AnchoredEditOperation operation) {
        int startIndex = operation.startAnchor().lineNumber() - 1;
        int endIndex = operation.endAnchor().lineNumber() - 1;
        if (operation.action() == EditAction.DELETE_RANGE) {
            lines.subList(startIndex, endIndex + 1).clear();
            return;
        }
        List<String> replacementLines = splitReplacementLines(operation.replacementText());
        if (operation.action() == EditAction.INSERT_AFTER) {
            lines.addAll(startIndex + 1, replacementLines);
            return;
        }
        lines.subList(startIndex, endIndex + 1).clear();
        lines.addAll(startIndex, replacementLines);
    }

    private static String joinLines(List<String> lines, String lineSeparator, boolean hasTrailingNewline) {
        if (lines.isEmpty()) {
            return "";
        }
        String joined = String.join(lineSeparator, lines);
        return hasTrailingNewline ? joined + lineSeparator : joined;
    }
}
