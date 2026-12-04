package com.pilot.kit.test;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * 厂商 SSE/JSON 响应录放器：用纯文本 fixture 保存真实 HTTP 状态、头与逐行 SSE 帧，
 * 供本地离线确定性回放，不调用外部模型接口。
 */
public final class SseFixtureRecorder {
    public record RecordedResponse(int status, String contentType, Map<String, String> headers, String body) {
        public RecordedResponse {
            headers = headers == null ? Map.of() : Map.copyOf(headers);
            contentType =
                contentType == null || contentType.isBlank() ? "text/event-stream; charset=utf-8" : contentType;
            body = body == null ? "" : body;
        }
    }

    private SseFixtureRecorder() {
    }

    public static String serialize(RecordedResponse response) {
        Objects.requireNonNull(response, "response");
        StringBuilder out = new StringBuilder();
        out.append("STATUS ").append(response.status()).append('\n');
        out.append("CONTENT-TYPE ").append(response.contentType()).append('\n');
        for (Map.Entry<String, String> entry : response.headers().entrySet()) {
            out.append("HEADER ").append(entry.getKey()).append(": ").append(entry.getValue()).append('\n');
        }
        out.append('\n');
        out.append(response.body());
        return out.toString();
    }

    public static RecordedResponse parse(String raw) {
        Objects.requireNonNull(raw, "raw");
        String normalized = raw.replace("\r\n", "\n");
        int split = normalized.indexOf("\n\n");
        if (split < 0) {
            return new RecordedResponse(200, "text/event-stream; charset=utf-8", Map.of(), normalized);
        }
        String head = normalized.substring(0, split);
        String body = normalized.substring(split + 2);
        int status = 200;
        String contentType = "text/event-stream; charset=utf-8";
        Map<String, String> headers = new LinkedHashMap<>();
        for (String line : head.split("\n")) {
            if (line.startsWith("STATUS ")) {
                status = Integer.parseInt(line.substring("STATUS ".length()).trim());
            } else if (line.startsWith("CONTENT-TYPE ")) {
                contentType = line.substring("CONTENT-TYPE ".length()).trim();
            } else if (line.startsWith("HEADER ")) {
                String pair = line.substring("HEADER ".length());
                int colon = pair.indexOf(':');
                if (colon > 0) {
                    headers.put(pair.substring(0, colon).trim(), pair.substring(colon + 1).trim());
                }
            }
        }
        return new RecordedResponse(status, contentType, headers, body);
    }

    public static void writeTo(Path path, RecordedResponse response) throws IOException {
        Path parent = path.getParent();
        if (parent != null) {
            Files.createDirectories(parent);
        }
        Files.writeString(path, serialize(response), StandardCharsets.UTF_8);
    }

    public static RecordedResponse loadFrom(Path path) throws IOException {
        return parse(Files.readString(path, StandardCharsets.UTF_8));
    }

    public static RecordedResponse loadResource(Class<?> anchor, String resourcePath) {
        String normalized = resourcePath.startsWith("/") ? resourcePath : "/" + resourcePath;
        try (InputStream stream = anchor.getResourceAsStream(normalized)) {
            if (stream == null) {
                throw new IllegalArgumentException("找不到录放 fixture：" + normalized);
            }
            return parse(new String(stream.readAllBytes(), StandardCharsets.UTF_8));
        } catch (IOException failure) {
            throw new IllegalStateException("读取录放 fixture 失败：" + normalized, failure);
        }
    }

    public static RecordedResponse sse(String... frames) {
        return new RecordedResponse(200, "text/event-stream; charset=utf-8", Map.of(),
            String.join("\n", List.of(frames)) + "\n");
    }

    public static RecordedResponse json(int status, String body) {
        return new RecordedResponse(status, "application/json; charset=utf-8", Map.of(), body);
    }
}
