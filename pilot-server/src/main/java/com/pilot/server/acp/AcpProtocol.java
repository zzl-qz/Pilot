package com.pilot.server.acp;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

import com.pilot.kit.util.Checks;

import tools.jackson.core.StreamReadConstraints;
import tools.jackson.core.json.JsonFactory;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

/**
 * ACP（Agent Client Protocol）JSON-RPC 2.0 线缆编解码与帧解析工具。
 * 同时兼容 NDJSON（按行分隔）与 LSP 风格的 Content-Length 帧头，适配主流编辑器客户端。
 */
public final class AcpProtocol {

    public static final String JSONRPC_VERSION = "2.0"; // JSON-RPC 协议版本号
    public static final int PROTOCOL_VERSION = 1; // 当前支持的 ACP 协议版本

    public static final int ERR_PARSE = -32700; // JSON 解析失败
    public static final int ERR_INVALID_REQUEST = -32600; // 非法请求结构
    public static final int ERR_METHOD_NOT_FOUND = -32601; // 未知方法名
    public static final int ERR_INVALID_PARAMS = -32602; // 参数缺失或类型非法
    public static final int ERR_INTERNAL = -32603; // 服务端内部错误
    public static final int ERR_RESOURCE_NOT_FOUND = -32002; // 目标文件或终端不存在
    public static final int ERR_WORKSPACE_VIOLATION = -32003; // 路径或命令越出工作区边界
    public static final int ERR_SESSION_NOT_FOUND = -32004; // 会话标识不存在

    public static final int MAX_FRAME_BYTES = 8 * 1024 * 1024; // 单帧最大字节上限（8 MiB）
    private static final int MAX_HEADER_LINE_BYTES = 8192; // 帧头单行最大字节数
    private static final int MAX_HEADER_LINES = 32; // 帧头最大行数上限
    private static final String CONTENT_LENGTH_PREFIX = "content-length:"; // Content-Length 头部小写前缀
    private static final String CONTENT_TYPE_PREFIX = "content-type:"; // Content-Type 头部小写前缀

    public enum Framing {
        NDJSON, CONTENT_LENGTH
    }

    public record Frame(byte[] payload, Framing framing) {
    }

    /** JSON-RPC 2.0 结构化错误，统一映射为带标准错误码的错误响应。 */
    public static class RpcException extends RuntimeException {

        private final int code; // JSON-RPC 标准或扩展错误码
        private final transient Object data; // 可选附加错误详情

        public RpcException(int code, String message) {
            this(code, message, null);
        }

        public RpcException(int code, String message, Object data) {
            super(message == null ? "RPC error " + code : message);
            this.code = code;
            this.data = data;
        }

        public int code() {
            return code;
        }

        public Object data() {
            return data;
        }
    }

    private AcpProtocol() {
    }

    /** 构建带解析上限保护的 Jackson ObjectMapper，防止深层嵌套或超大载荷耗尽内存。 */
    public static ObjectMapper createMapper() {
        return JsonMapper.builder(JsonFactory.builder()
            .streamReadConstraints(StreamReadConstraints.builder().maxNestingDepth(64)
                .maxDocumentLength(MAX_FRAME_BYTES).maxStringLength(MAX_FRAME_BYTES).maxNameLength(4096)
                .maxNumberLength(128).maxTokenCount(200_000).build())
            .build()).build();
    }

    /** 读取下一条 JSON-RPC 帧；遇到干净 EOF 返回 null，跳过帧间空白行。 */
    public static Frame readFrame(BufferedInputStream in) throws IOException {
        byte[] firstLine = readNonEmptyLine(in);
        if (firstLine == null) {
            return null;
        }
        String headerCandidate = new String(firstLine, StandardCharsets.UTF_8).strip();
        String lower = headerCandidate.toLowerCase(Locale.ROOT);
        if (lower.startsWith(CONTENT_LENGTH_PREFIX) || lower.startsWith(CONTENT_TYPE_PREFIX)) {
            byte[] body = readContentLengthBody(in, headerCandidate);
            return new Frame(body, Framing.CONTENT_LENGTH);
        }
        return new Frame(firstLine, Framing.NDJSON);
    }

    /** 将消息按指定帧格式写入输出流并立即刷新；调用方须负责同步访问。 */
    public static void writeMessage(OutputStream out, ObjectMapper mapper, Object message, Framing framing)
        throws IOException {
        byte[] jsonBytes = mapper.writeValueAsBytes(message);
        if (framing == Framing.CONTENT_LENGTH) {
            String header = "Content-Length: " + jsonBytes.length + "\r\n\r\n";
            out.write(header.getBytes(StandardCharsets.US_ASCII));
            out.write(jsonBytes);
        } else {
            out.write(jsonBytes);
            out.write('\n');
        }
        out.flush();
    }

    /** 把 JSON 解析错误转成客户端认得的错误码，当前这一条消息单独报错。 */
    public static JsonNode parsePayload(ObjectMapper mapper, byte[] payload) {
        try {
            JsonNode node = mapper.readTree(payload);
            Checks.isNotNull(node, () -> new RpcException(ERR_PARSE, "Empty JSON-RPC payload"));
            return node;
        } catch (RpcException e) {
            throw e;
        } catch (RuntimeException e) {
            throw new RpcException(ERR_PARSE, "Malformed JSON: " + e.getMessage());
        }
    }

    public static boolean hasMethod(JsonNode message) {
        JsonNode method = message.get("method");
        return method != null && method.isTextual() && !method.asText().isBlank();
    }

    public static boolean isResponse(JsonNode message) {
        return !hasMethod(message) && message.has("id") && (message.has("result") || message.has("error"));
    }

    /** 将 JSON-RPC id 转为不会在字符串与数字间冲突的稳定查找键。 */
    public static String idKey(JsonNode id) {
        if (id == null || id.isNull()) {
            return "null";
        }
        if (id.isTextual()) {
            return "s:" + id.asText();
        }
        if (id.isNumber()) {
            return "n:" + id.asText();
        }
        return "o:" + id;
    }

    /** 字符串“1”和数字 1 是两个请求，等待回执时不能共用一个键。 */
    public static String idKey(Object id) {
        if (id == null) {
            return "null";
        }
        if (id instanceof String text) {
            return "s:" + text;
        }
        if (id instanceof Number number) {
            return "n:" + number;
        }
        return "o:" + id;
    }

    /** 请求即使没有返回内容，也要带原来的 ID 和一个空结果。 */
    public static Map<String, Object> response(JsonNode id, Object result) {
        Map<String, Object> envelope = new LinkedHashMap<>();
        envelope.put("jsonrpc", JSONRPC_VERSION);
        envelope.put("id", id);
        envelope.put("result", result == null ? Map.of() : result);
        return envelope;
    }

    /** 出错也要带回原请求编号，客户端才知道该结束哪一次等待。 */
    public static Map<String, Object> errorResponse(JsonNode id, int code, String message, Object data) {
        Map<String, Object> error = new LinkedHashMap<>();
        error.put("code", code);
        error.put("message", message == null ? "Unknown error" : message);
        if (data != null) {
            error.put("data", data);
        }
        Map<String, Object> envelope = new LinkedHashMap<>();
        envelope.put("jsonrpc", JSONRPC_VERSION);
        envelope.put("id", id);
        envelope.put("error", error);
        return envelope;
    }

    /** 通知不要求对方回复，所以没有请求 ID。 */
    public static Map<String, Object> notification(String method, Object params) {
        Map<String, Object> envelope = new LinkedHashMap<>();
        envelope.put("jsonrpc", JSONRPC_VERSION);
        envelope.put("method", method);
        if (params != null) {
            envelope.put("params", params);
        }
        return envelope;
    }

    public static Map<String, Object> request(Object id, String method, Object params) {
        Map<String, Object> envelope = new LinkedHashMap<>();
        envelope.put("jsonrpc", JSONRPC_VERSION);
        envelope.put("id", id);
        envelope.put("method", method);
        if (params != null) {
            envelope.put("params", params);
        }
        return envelope;
    }

    /** 必填项要有实际内容，只有空格也算没填。 */
    public static String requireString(JsonNode params, String field) {
        Checks.isTrue(params != null && params.isObject(),
            () -> new RpcException(ERR_INVALID_PARAMS, "Missing params object"));
        JsonNode value = params.get(field);
        Checks.isTrue(value != null && value.isTextual() && !value.asText().isBlank(),
            () -> new RpcException(ERR_INVALID_PARAMS, "Missing required string parameter: " + field));
        return value.asText();
    }

    /** 只有没传值时才用默认值，传了别的类型就要指出参数错误。 */
    public static String optionalString(JsonNode params, String field, String fallback) {
        if (params == null || !params.isObject()) {
            return fallback;
        }
        JsonNode value = params.get(field);
        if (value == null || value.isNull()) {
            return fallback;
        }
        Checks.isTrue(value.isTextual(),
            () -> new RpcException(ERR_INVALID_PARAMS, "Parameter must be a string: " + field));
        return value.asText();
    }

    /** 缺省时交给调用方决定取值，传入小数或数字字符串时直接报参数错误。 */
    public static Integer optionalInt(JsonNode params, String field) {
        if (params == null || !params.isObject()) {
            return null;
        }
        JsonNode value = params.get(field);
        if (value == null || value.isNull()) {
            return null;
        }
        Checks.isTrue(value.isIntegralNumber(),
            () -> new RpcException(ERR_INVALID_PARAMS, "Parameter must be an integer: " + field));
        return value.intValue();
    }

    /** 跳过消息之间的空行，遇到输入结束才返回空引用。 */
    private static byte[] readNonEmptyLine(BufferedInputStream in) throws IOException {
        while (true) {
            byte[] line = readRawLine(in, MAX_FRAME_BYTES);
            if (line == null) {
                return null;
            }
            if (!isBlankLine(line)) {
                return line;
            }
        }
    }

    /** 首行已经被读走，接着读到头部和正文之间的空行。 */
    private static byte[] readContentLengthBody(BufferedInputStream in, String firstHeader) throws IOException {
        int contentLength = parseContentLengthHeader(firstHeader, -1);
        for (int count = 1; count < MAX_HEADER_LINES; count++) {
            byte[] next = readRawLine(in, MAX_HEADER_LINE_BYTES);
            if (next == null) {
                throw new RpcException(ERR_PARSE, "Unexpected EOF while reading JSON-RPC headers");
            }
            if (next.length == 0) {
                break;
            }
            String header = new String(next, StandardCharsets.UTF_8).strip();
            contentLength = parseContentLengthHeader(header, contentLength);
        }
        // 先限制长度再分配空间，长度按字节算，不能按中文字符个数算。
        int expectedLength = contentLength;
        Checks.isTrue(expectedLength > 0 && expectedLength <= MAX_FRAME_BYTES,
            () -> new RpcException(ERR_PARSE, "Invalid Content-Length: " + expectedLength));
        byte[] payload = in.readNBytes(expectedLength);
        // 读到流末尾可能拿不到约定的字节数，不能把半条消息交给解析器。
        Checks.isTrue(payload.length == expectedLength,
            () -> new RpcException(ERR_PARSE, "Truncated JSON-RPC Content-Length payload"));
        return payload;
    }

    /** 遇到其他头字段时保留已经读到的长度。 */
    private static int parseContentLengthHeader(String header, int current) {
        String lower = header.toLowerCase(Locale.ROOT);
        if (!lower.startsWith(CONTENT_LENGTH_PREFIX)) {
            return current;
        }
        String raw = header.substring(CONTENT_LENGTH_PREFIX.length()).strip();
        try {
            return Integer.parseInt(raw);
        } catch (NumberFormatException e) {
            throw new RpcException(ERR_PARSE, "Malformed Content-Length header: " + raw);
        }
    }

    /** 按字节找换行符，别把下一段定长正文提前读进字符缓冲区。 */
    private static byte[] readRawLine(BufferedInputStream in, int maxBytes) throws IOException {
        ByteArrayOutputStream buffer = new ByteArrayOutputStream(256);
        int b;
        boolean sawAny = false;
        while ((b = in.read()) != -1) {
            sawAny = true;
            // 同时兼容 LF 和 CRLF。
            if (b == '\n') {
                return stripTrailingCr(buffer);
            }
            Checks.isTrue(buffer.size() < maxBytes,
                () -> new RpcException(ERR_PARSE, "JSON-RPC frame exceeds max byte limit: " + maxBytes));
            buffer.write(b);
        }
        // 区分“没有下一行”和“最后一行没带换行符”。
        if (!sawAny) {
            return null;
        }
        return stripTrailingCr(buffer);
    }

    private static byte[] stripTrailingCr(ByteArrayOutputStream buffer) {
        byte[] raw = buffer.toByteArray();
        if (raw.length > 0 && raw[raw.length - 1] == '\r') {
            byte[] trimmed = new byte[raw.length - 1];
            System.arraycopy(raw, 0, trimmed, 0, trimmed.length);
            return trimmed;
        }
        return raw;
    }

    private static boolean isBlankLine(byte[] bytes) {
        for (byte value : bytes) {
            if (value != ' ' && value != '\t' && value != '\r') {
                return false;
            }
        }
        return true;
    }
}
