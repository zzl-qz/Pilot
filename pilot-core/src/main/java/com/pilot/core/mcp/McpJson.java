package com.pilot.core.mcp;

import com.pilot.kit.util.Checks;
import tools.jackson.core.StreamReadConstraints;
import tools.jackson.core.json.JsonFactory;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * MCP 受限 JSON 帧与配置文件读取工具：在分配整行字符串与构建 JSON 树之前执行严格边界限制
 */
final class McpJson {

    static final int MAX_FRAME_BYTES = 8 * 1024 * 1024; // 单帧消息字节上限（8 MiB）
    static final int MAX_CONFIG_BYTES = 1024 * 1024; // 配置文件字节上限（1 MiB）

    private static final JsonMapper MAPPER = JsonMapper.builder(JsonFactory.builder()
            .streamReadConstraints(StreamReadConstraints.builder()
                    .maxNestingDepth(64)
                    .maxDocumentLength(MAX_FRAME_BYTES)
                    .maxStringLength(MAX_FRAME_BYTES)
                    .maxNameLength(4096)
                    .maxNumberLength(128)
                    .maxTokenCount(100_000)
                    .build())
            .build()).build(); // 带深度/长度/令牌数硬上限的 JSON 解析器

    private McpJson() {
    }

    // 按换行逐字节读一帧 stdio 报文，超字节上限立刻报错，防畸形长行把内存撑爆
    static byte[] readFrame(InputStream input, int limit) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream(Math.min(8192, limit));
        int value;
        while ((value = input.read()) != -1) {
            if (value == '\n') {
                return bytes.toByteArray();
            }
            Checks.isTrue(bytes.size() < limit, () -> new McpException("MCP 消息超过原始字节大小上限（" + limit + " 字节），已关闭连接"));
            bytes.write(value);
        }
        Checks.isTrue(bytes.size() == 0, () -> new McpException("MCP 输出在消息换行前结束，结果不完整"));
        return null;
    }

    // 用带深度和令牌上限的受限解析器把字节转成 JsonNode
    static JsonNode parse(byte[] bytes) {
        try {
            return MAPPER.readTree(bytes);
        } catch (RuntimeException e) {
            throw new McpException("MCP JSON 无效或超过解析限制（深度、令牌数、字段长度）");
        }
    }

    // 最多读 1 MiB + 1 字节来判断配置文件有没有超限，超限直接拒读
    static JsonNode readConfig(Path path) throws IOException {
        try (InputStream input = Files.newInputStream(path)) {
            byte[] bytes = input.readNBytes(MAX_CONFIG_BYTES + 1);
            Checks.isTrue(bytes.length <= MAX_CONFIG_BYTES,
                    () -> new McpException("MCP 配置超过大小上限（" + MAX_CONFIG_BYTES + " 字节）"));
            return parse(bytes);
        }
    }
}
