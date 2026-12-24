package com.pilot.core.edit;

import com.pilot.kit.util.Copies;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Locale;

/**
 * 行级内容指纹工具：为每行生成稳定的 2 位十六进制指纹并渲染带锚点的代码窗口
 */
public final class LineFingerprint {

    private static final int FNV_OFFSET_BASIS = 0x811c9dc5; // FNV-1a 32 位初始偏移基值
    private static final int FNV_PRIME = 0x01000193; // FNV-1a 32 位质数乘子

    private LineFingerprint() {
    }

    /**
     * 计算单行去首尾空白后的 2 位十六进制内容指纹
     */
    public static String computeHash(String lineText) {
        // 先去掉首尾空白再算 FNV-1a，避免只是缩进空格差了一位就误判成内容漂移
        String normalized = Copies.trimmed(lineText);
        byte[] bytes = normalized.getBytes(StandardCharsets.UTF_8);
        int hash = FNV_OFFSET_BASIS;
        for (byte item : bytes) {
            hash ^= (item & 0xff);
            hash *= FNV_PRIME;
        }
        // 把 32 位哈希的 4 个字节异或折成 1 字节（2 位十六进制），省 token 又够用来抓错行
        int folded = ((hash >>> 24) ^ (hash >>> 16) ^ (hash >>> 8) ^ hash) & 0xff;
        return String.format(Locale.ROOT, "%02x", folded);
    }

    /**
     * 生成 line:xx 形式的单行锚点对象
     */
    public static LineAnchor anchorForLine(int lineNumber, String lineText) {
        return new LineAnchor(lineNumber, computeHash(lineText));
    }

    /**
     * 格式化单行为 line:xx|源码，便于模型读取后直接引用锚点
     */
    public static String formatLine(int lineNumber, String lineText) {
        String safeText = Copies.text(lineText);
        return lineNumber + ":" + computeHash(safeText) + "|" + safeText;
    }

    /**
     * 渲染指定 1-based 闭区间内的带指纹代码片段
     */
    public static String formatWindow(List<String> lines, int startLine, int endLine) {
        if (lines == null || lines.isEmpty()) {
            return "";
        }

        // 把请求范围夹紧到文件真实行号区间内，防止越界
        int clampedStart = Math.max(1, startLine);
        int clampedEnd = Math.min(lines.size(), endLine);

        // 逐行拼成 line:xx|源码 格式，方便调用方失配时直接照着新锚点重试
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
     * 校验给定锚点是否与当前文件行列表精确匹配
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
