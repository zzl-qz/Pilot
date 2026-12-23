package com.pilot.kit.util;

import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 防御拷贝与空值归一化工具
 */
public final class Copies {

    private Copies() {
    }

    /**
     * 空值或空列表返回空不可变列表，否则返回不可变拷贝
     */
    public static <T> List<T> list(List<T> source) {
        if (source == null || source.isEmpty()) {
            return List.of();
        }
        return List.copyOf(source);
    }

    /**
     * 空值或空集合返回空不可变集合，否则返回不可变拷贝
     */
    public static <T> Set<T> set(Set<T> source) {
        if (source == null || source.isEmpty()) {
            return Set.of();
        }
        return Set.copyOf(source);
    }

    /**
     * 空值或空 Map 返回空不可变 Map，否则返回不可变拷贝
     */
    public static <K, V> Map<K, V> map(Map<K, V> source) {
        if (source == null || source.isEmpty()) {
            return Map.of();
        }
        return Map.copyOf(source);
    }

    /**
     * null 归一化为空串，非空内容原样保留（不裁剪空白）
     */
    public static String text(String value) {
        return value == null ? "" : value;
    }

    /**
     * null 归一化为空串，非空内容按 Unicode 规则去除首尾空白
     */
    public static String trimmed(String value) {
        return value == null ? "" : value.strip();
    }

    /**
     * 返回第一个非空白文本的去空白结果，全部为空时返回空串
     */
    public static String firstNonBlank(String... values) {
        if (values == null) {
            return "";
        }
        for (String value : values) {
            if (value != null && !value.isBlank()) {
                return value.strip();
            }
        }
        return "";
    }

    /**
     * 为 null 或全空白时返回兜底值（兜底值本身为 null 则返回空串），否则返回去空白文本
     */
    public static String trimmedOr(String value, String fallback) {
        if (value == null || value.isBlank()) {
            return fallback == null ? "" : fallback;
        }
        return value.strip();
    }
}
