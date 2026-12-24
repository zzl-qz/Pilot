package com.pilot.kit.wire;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

/**
 * 全仓共用的轻量 JSON 工具：复用一份线程安全的 Jackson 3 ObjectMapper，并顺手提供读文件、宽松取文本/数字的小方法
 */
public final class Jsons {

    private static final ObjectMapper SHARED = JsonMapper.builder().build(); // 全局共享的不可变 ObjectMapper，避免四处重复创建

    private Jsons() {
    }

    /**
     * 返回全局共享的不可变 Jackson 3 ObjectMapper
     */
    public static ObjectMapper mapper() {
        return SHARED;
    }

    /**
     * 把任意对象序列化成紧凑 JSON 字符串
     */
    public static String toJson(Object value) {
        return SHARED.writeValueAsString(value);
    }

    /**
     * 把 JSON 字符串解析成 JsonNode 树
     */
    public static JsonNode readTree(String json) {
        return SHARED.readTree(json);
    }

    /**
     * 把 UTF-8 JSON 字节数组解析成 JsonNode 树
     */
    public static JsonNode readTree(byte[] bytes) {
        return SHARED.readTree(bytes);
    }

    /**
     * 读取本地 JSON 对象文件，文件不存在或内容为空时直接返回 null 而不报错
     */
    public static Map<?, ?> readMapFile(Path file) throws IOException {
        if (file == null || !Files.isRegularFile(file)) return null;
        byte[] bytes = Files.readAllBytes(file);
        if (bytes.length == 0) return null;
        return SHARED.readValue(bytes, Map.class);
    }

    /**
     * 从弱类型 JSON 值里安全取出文本并去首尾空白，null 返回空串
     */
    public static String asText(Object value) {
        return value == null ? "" : String.valueOf(value).strip();
    }

    /**
     * 从弱类型 JSON 值里宽松提取 long（兼容 Number 和数字字符串），解析不了时返回兜底值
     */
    public static long asLong(Object value, long fallback) {
        if (value instanceof Number number) return number.longValue();
        String raw = asText(value);
        if (raw.isBlank()) return fallback;
        try {
            return Long.parseLong(raw);
        } catch (NumberFormatException ignored) {
            return fallback;
        }
    }
}
