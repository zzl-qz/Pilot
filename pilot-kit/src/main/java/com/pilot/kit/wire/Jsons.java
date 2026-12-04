package com.pilot.kit.wire;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

/**
 * 全仓共享的轻量 JSON 工具。
 *
 * <p>Jackson 3 的 {@link ObjectMapper} 实例完全不可变且线程安全；集中复用一份共享实例，
 * 消除各业务类重复 {@code new ObjectMapper()}，并提供零样板的读写与弱类型字段提取辅助方法。
 */
public final class Jsons {
    private static final ObjectMapper SHARED = JsonMapper.builder().build();

    private Jsons() {
    }

    /** 返回全局共享的不可变 Jackson 3 {@link ObjectMapper}。 */
    public static ObjectMapper mapper() {
        return SHARED;
    }

    public static String toJson(Object value) {
        return SHARED.writeValueAsString(value);
    }

    public static String toPrettyJson(Object value) {
        return SHARED.writerWithDefaultPrettyPrinter().writeValueAsString(value);
    }

    public static <T> T fromJson(String json, Class<T> type) {
        return SHARED.readValue(json, type);
    }

    public static <T> T fromJson(String json, TypeReference<T> type) {
        return SHARED.readValue(json, type);
    }

    public static <T> T fromJson(byte[] bytes, Class<T> type) {
        return SHARED.readValue(bytes, type);
    }

    public static JsonNode readTree(String json) {
        return SHARED.readTree(json);
    }

    public static JsonNode readTree(byte[] bytes) {
        return SHARED.readTree(bytes);
    }

    /** 读取本地 JSON 对象文件；文件不存在或为空时返回 {@code null}。 */
    public static Map<?, ?> readMapFile(Path file) throws IOException {
        if (file == null || !Files.isRegularFile(file)) {
            return null;
        }
        byte[] bytes = Files.readAllBytes(file);
        if (bytes.length == 0) {
            return null;
        }
        return SHARED.readValue(bytes, Map.class);
    }

    /** 从反序列化后的弱类型 JSON 值中提取去首尾空白的文本，null 返回空串。 */
    public static String asText(Object value) {
        return value == null ? "" : String.valueOf(value).strip();
    }

    /** 从反序列化后的弱类型 JSON 值中提取整数，解析失败返回 {@code fallback}。 */
    public static long asLong(Object value, long fallback) {
        if (value instanceof Number number) {
            return number.longValue();
        }
        String raw = asText(value);
        if (raw.isBlank()) {
            return fallback;
        }
        try {
            return Long.parseLong(raw);
        } catch (NumberFormatException ignored) {
            return fallback;
        }
    }
}
