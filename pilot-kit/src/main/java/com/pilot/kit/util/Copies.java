package com.pilot.kit.util;

import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 不可变防御拷贝与空安全归一化工具：收敛 record 紧凑构造器里高频出现的
 * {@code x == null ? List.of() : List.copyOf(x)} 与 {@code s == null ? "" : s.strip()} 样板。
 */
public final class Copies {
    private Copies() {
    }

    /** 空值或空集合返回 {@link List#of()}，否则返回不可变拷贝。 */
    public static <T> List<T> list(List<T> source) {
        return source == null || source.isEmpty() ? List.of() : List.copyOf(source);
    }

    /** 空值或空集合返回 {@link Set#of()}，否则返回不可变拷贝。 */
    public static <T> Set<T> set(Set<T> source) {
        return source == null || source.isEmpty() ? Set.of() : Set.copyOf(source);
    }

    /** 空值或空映射返回 {@link Map#of()}，否则返回不可变拷贝。 */
    public static <K, V> Map<K, V> map(Map<K, V> source) {
        return source == null || source.isEmpty() ? Map.of() : Map.copyOf(source);
    }

    /** {@code null} 归一化为空串 {@code ""}，保留非空文本原始内容（不裁剪空白）。 */
    public static String text(String value) {
        return value == null ? "" : value;
    }

    /** {@code null} 归一化为空串，否则按 Unicode 语义裁剪首尾空白。 */
    public static String trimmed(String value) {
        return value == null ? "" : value.strip();
    }

    /** 返回第一个非空白文本的去空白值；全部为空时返回空串。 */
    public static String firstNonBlank(String... values) {
        for (String value : values) {
            if (value != null && !value.isBlank()) {
                return value.strip();
            }
        }
        return "";
    }

    /** {@code null} 或全空白时返回 {@code fallback}（其本身为 {@code null} 时返回 {@code ""}），否则返回去空白文本。 */
    public static String trimmedOr(String value, String fallback) {
        if (value == null || value.isBlank()) {
            return fallback == null ? "" : fallback;
        }
        return value.strip();
    }
}
