package com.pilot.core.model.diagnostics;

import com.pilot.core.util.SecretScrubber;
import lombok.Getter;
import lombok.extern.slf4j.Slf4j;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 默认关闭的模型请求调试落盘器：开启后将脱敏后的真实线上传输请求体落盘至
 * {@code <dataDir>/debug-requests/<sessionId>/<runId>/req-<seq>.json}，供单步诊断与反事实重放使用。
 * 默认关闭时不产生任何目录或磁盘 I/O；落盘异常只记日志，绝不阻断模型调用。
 */
@Slf4j
public final class ModelRequestDumper {

    private static final Config DISABLED = new Config(false, null); // 默认关闭配置哨兵
    private static final Set<String> SENSITIVE_KEYS = Set.of("authorization", "api_key", "apikey", "x-api-key",
            "x_api_key", "access_token", "refresh_token", "secret", "client_secret", "private_key", "password",
            "encrypted_content", "reasoning_content", "signature", "thoughtsignature", "thought_signature");
    private static final int MAX_TRACKED_RUNS = 256; // 内存中最多保留的运行序号键数量

    @Getter
    private static class Config {
        private final boolean enabled; // 是否启用请求落盘
        private final Path root; // 数据目录根路径

        private Config(boolean enabled, Path root) {
            this.enabled = enabled;
            this.root = root;
        }
    }

    private static volatile Config config = DISABLED; // 当前生效的落盘配置快照
    private static final ConcurrentHashMap<String, AtomicInteger> SEQUENCES = new ConcurrentHashMap<>(); // 按 session/run 递增的请求序号

    private ModelRequestDumper() {
    }

    /**
     * 更新落盘开关与数据根目录，并重置内存序号表
     */
    public static void configure(boolean enabled, Path dataDirRoot) {
        if (!enabled || dataDirRoot == null) {
            config = DISABLED;
            SEQUENCES.clear();
            return;
        }
        config = new Config(true, dataDirRoot.toAbsolutePath().normalize());
        SEQUENCES.clear();
    }

    /**
     * 返回当前是否已启用模型请求调试落盘
     */
    public static boolean isEnabled() {
        return config.isEnabled();
    }

    /**
     * 开启时将脱敏后的请求记录异步安全地写入磁盘；异常静默降级为调试日志
     */
    public static void recordIfEnabled(URI endpoint, ObjectMapper mapper, Object orderedBody) {
        Config current = config;
        if (!current.isEnabled() || current.getRoot() == null || mapper == null) {
            return;
        }

        // 解析当前调用栈追踪维度并分配递增序号
        ModelRequestScope.State scope = ModelRequestScope.current();
        String sessionId = safeSegment(scope.getSessionId(), "unknown-session");
        String runId = safeSegment(scope.getRunId(), "ad-hoc");
        String key = sessionId + "/" + runId;
        if (SEQUENCES.size() >= MAX_TRACKED_RUNS && !SEQUENCES.containsKey(key)) {
            SEQUENCES.clear();
        }
        int seq = SEQUENCES.computeIfAbsent(key, ignored -> new AtomicInteger()).incrementAndGet();

        // 组装脱敏后的请求元数据并落盘，同时收紧文件权限
        Map<String, Object> record = new LinkedHashMap<>();
        record.put("sequence", seq);
        record.put("sessionId", scope.getSessionId());
        record.put("runId", scope.getRunId());
        record.put("purpose", scope.getPurpose());
        record.put("timestamp", Instant.now().toString());
        record.put("endpoint", sanitizeEndpoint(endpoint));
        Path target = current.getRoot().resolve("debug-requests").resolve(sessionId).resolve(runId)
                .resolve("req-" + seq + ".json");
        try {
            record.put("body", sanitizeValue(orderedBody, mapper));
            Files.createDirectories(target.getParent());
            Files.writeString(target, mapper.writeValueAsString(record), StandardCharsets.UTF_8);
            restrictOwnerOnly(target);
        } catch (IOException | RuntimeException e) {
            log.debug("模型请求调试落盘失败（已忽略，不影响主请求）：{}", target, e);
        }
    }

    // 在 POSIX 系统下把落盘文件收紧为 600（仅本人可读写），Windows 下静默跳过
    private static void restrictOwnerOnly(Path file) {
        try {
            Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rw-------"));
        } catch (UnsupportedOperationException | IOException | SecurityException ignored) {
            // Windows 或非 POSIX 文件系统不抛出异常，保持降级兼容
        }
    }

    /**
     * 剥除查询参数与用户信息，防止网关 URL 中附带的 key/token 落盘
     */
    static String sanitizeEndpoint(URI endpoint) {
        if (endpoint == null) {
            return "";
        }
        try {
            return new URI(endpoint.getScheme(), null, endpoint.getHost(), endpoint.getPort(), endpoint.getPath(), null,
                    null).toString();
        } catch (Exception ignored) {
            String raw = endpoint.toString();
            int query = raw.indexOf('?');
            return query >= 0 ? raw.substring(0, query) : raw;
        }
    }

    // 递归脱敏请求体里的任意嵌套结构：敏感键/推理密文直接替成 [REDACTED]，普通字符串再走 SecretScrubber
    private static Object sanitizeValue(Object value, ObjectMapper mapper) {
        if (value instanceof JsonNode node) {
            return sanitizeValue(mapper.convertValue(node, Object.class), mapper);
        }

        // Map 按键名和所在块类型判断是否敏感；List 逐项递归；字符串过一遍密钥扫描器
        if (value instanceof Map<?, ?> map) {
            Map<String, Object> clean = new LinkedHashMap<>();
            for (Map.Entry<?, ?> entry : map.entrySet()) {
                String name = String.valueOf(entry.getKey());
                clean.put(name, isSensitiveKey(name, map) ? "[REDACTED]" : sanitizeValue(entry.getValue(), mapper));
            }
            return clean;
        }
        if (value instanceof List<?> list) {
            List<Object> clean = new ArrayList<>(list.size());
            for (Object item : list) {
                clean.add(sanitizeValue(item, mapper));
            }
            return clean;
        }
        if (value instanceof String text) {
            return SecretScrubber.scrub(text);
        }
        return value;
    }

    // 识别需要整值打码的字段：除鉴权密钥外，还遮罩各家协议里的思考原文、加密签名与密文块
    private static boolean isSensitiveKey(String name, Map<?, ?> block) {
        String key = name.toLowerCase(Locale.ROOT).strip();
        if (SENSITIVE_KEYS.contains(key)) {
            return true;
        }
        return switch (String.valueOf(block.get("type"))) {
            case "reasoning" -> "content".equals(key) || "summary".equals(key);
            case "thinking" -> "thinking".equals(key);
            case "redacted_thinking" -> "data".equals(key);
            case "reasoning_text" -> "text".equals(key);
            default -> "text".equals(key) && Boolean.TRUE.equals(block.get("thought"));
        };
    }

    // 把 sessionId / runId 洗成安全的单级目录名（防路径穿越和前导点号），并截断到 96 字符
    private static String safeSegment(String raw, String fallback) {
        if (raw == null || raw.isBlank()) {
            return fallback;
        }
        String cleaned = raw.strip().replaceAll("[^A-Za-z0-9._-]", "_");
        while (cleaned.startsWith(".")) {
            cleaned = cleaned.substring(1);
        }
        if (cleaned.isEmpty()) {
            return fallback;
        }
        return cleaned.length() > 96 ? cleaned.substring(0, 96) : cleaned;
    }
}
