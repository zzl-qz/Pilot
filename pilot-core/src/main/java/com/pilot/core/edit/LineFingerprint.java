// 已遵守 Clean Code 规范版本：v1.0
package com.pilot.core.edit;

import java.nio.charset.StandardCharsets;
import java.util.List;

import com.pilot.kit.util.Copies;

/**
 * 行级内容指纹工具：为每行生成稳定的 2 位十六进制指纹并渲染带锚点的代码窗口。
 */
public final class LineFingerprint {
    private static final int FNV_OFFSET_BASIS = 0x811c9dc5;
    private static final int FNV_PRIME = 0x01000193;

    private LineFingerprint() {
    }

    /**
     * 计算单行去首尾空白后的 2 位十六进制内容指纹。
     *
     * <p>示例：{@code String hash = LineFingerprint.computeHash("return total;");}
     */
    public static String computeHash(String lineText) {
        String normalized = Copies.trimmed(lineText);
        byte[] bytes = normalized.getBytes(StandardCharsets.UTF_8);
        int hash = FNV_OFFSET_BASIS;
        for (byte item : bytes) {
            hash ^= (item & 0xff);
            hash *= FNV_PRIME;
        }
        int folded = ((hash >>> 24) ^ (hash >>> 16) ^ (hash >>> 8) ^ hash) & 0xff;
        return String.format("%02x", folded);
    }

    /**
     * 生成 {@code line:xx} 形式的单行锚点对象。
     *
     * <p>示例：{@code LineAnchor anchor = LineFingerprint.anchorForLine(12, "int count = 0;");}
     */
    public static LineAnchor anchorForLine(int lineNumber, String lineText) {
        return new LineAnchor(lineNumber, computeHash(lineText));
    }

    /**
     * 格式化单行为 {@code line:xx|源码}，便于模型读取后直接引用锚点。
     *
     * <p>示例：{@code String rendered = LineFingerprint.formatLine(12, "int count = 0;");}
     */
    public static String formatLine(int lineNumber, String lineText) {
        String safeText = Copies.text(lineText);
        return lineNumber + ":" + computeHash(safeText) + "|" + safeText;
    }

    /**
     * 渲染指定 1-based 闭区间内的带指纹代码片段。
     *
     * <p>示例：{@code String snippet = LineFingerprint.formatWindow(lines, 1, 20);}
     */
    public static String formatWindow(List<String> lines, int startLine, int endLine) {
        if (lines == null || lines.isEmpty()) {
            return "";
        }
        int clampedStart = Math.max(1, startLine);
        int clampedEnd = Math.min(lines.size(), endLine);
        StringBuilder output = new StringBuilder();
        for (int lineNumber = clampedStart; lineNumber <= clampedEnd; lineNumber++) {
            if (lineNumber > clampedStart) {
                output.append('\n');
            }
            output.append(formatLine(lineNumber, lines.get(lineNumber - 1)));
        }
        return output.toString();
    }

    /**
     * 校验给定锚点是否与当前文件行列表精确匹配。
     *
     * <p>示例：{@code boolean isMatched = LineFingerprint.isMatchingLine(anchor, lines);}
     */
    public static boolean isMatchingLine(LineAnchor anchor, List<String> lines) {
        if (anchor == null || lines == null) {
            return false;
        }
        int lineNumber = anchor.lineNumber();
        if (lineNumber < 1 || lineNumber > lines.size()) {
            return false;
        }
        return computeHash(lines.get(lineNumber - 1)).equals(anchor.hashHex());
    }
}
