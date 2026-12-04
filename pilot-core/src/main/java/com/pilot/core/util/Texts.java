package com.pilot.core.util;

/**
 * 极简文本与边界护卫工具：统一去空白、必填校验、区间裁剪、压行与二进制探测。
 *
 * <p>集中收敛全仓高频出现的 {@code s == null || s.isBlank()}、{@code s == null ? "" : s.strip()}
 * 与 {@code Math.max/Math.min} 样板，保证全仓统一按 Unicode {@link String#strip()} 归一化空白。
 */
public final class Texts {
    /** 判断二进制时只看开头这么多字节。 */
    public static final int BINARY_SAMPLE_BYTES = 8000;

    private Texts() {
    }

    /** {@code null} 或仅含空白字符时返回 {@code true}。 */
    public static boolean isBlank(String text) {
        return text == null || text.isBlank();
    }

    /** 归一化为去首尾 Unicode 空白的非空字符串，{@code null} 转为 {@code ""}。 */
    public static String clean(String text) {
        return text == null ? "" : text.strip();
    }

    /** 归一化后仍为空白时返回 {@code fallback}（本身为 {@code null} 时返回 {@code ""}）。 */
    public static String cleanOr(String text, String fallback) {
        String stripped = clean(text);
        return stripped.isEmpty() ? (fallback == null ? "" : fallback) : stripped;
    }

    /** 校验非空白并返回去首尾空白的结果；失败抛出 {@link IllegalArgumentException}。 */
    public static String requireNonBlank(String text, String message) {
        String stripped = clean(text);
        if (stripped.isEmpty()) {
            throw new IllegalArgumentException(message == null || message.isBlank() ? "参数不能为空" : message);
        }
        return stripped;
    }

    /** 将整数值裁剪到 {@code [min, max]} 闭区间。 */
    public static int clamp(int value, int min, int max) {
        if (min > max) {
            throw new IllegalArgumentException("min must not exceed max");
        }
        return Math.max(min, Math.min(max, value));
    }

    /** 将长整数值裁剪到 {@code [min, max]} 闭区间。 */
    public static long clamp(long value, long min, long max) {
        if (min > max) {
            throw new IllegalArgumentException("min must not exceed max");
        }
        return Math.max(min, Math.min(max, value));
    }

    /**
     * 把一段文本压成一行：连续空白并成一个空格，去掉首尾空白，超长就截断并加省略号。
     * 用在日志、摘要、事件标题这些只能放一行的地方。
     */
    public static String oneLine(String text, int maxChars) {
        if (text == null) {
            return "";
        }
        String single = text.replaceAll("\\s+", " ").strip();
        return single.length() <= maxChars ? single : single.substring(0, maxChars) + "…";
    }

    /** 开头一段里有没有 NUL 字节，有就当二进制文件。只是粗略判断。 */
    public static boolean isBinary(byte[] bytes) {
        int limit = Math.min(bytes.length, BINARY_SAMPLE_BYTES);
        for (int i = 0; i < limit; i++) {
            if (bytes[i] == 0) {
                return true;
            }
        }
        return false;
    }
}
