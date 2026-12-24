package com.pilot.core.model;

import com.pilot.core.message.Message;
import com.pilot.core.message.ToolCall;
import com.pilot.kit.util.Checks;
import com.pilot.kit.wire.Jsons;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * 通用模型文本工具协议降级：仅对 generic 端点生效，且仅在端点明确拒绝原生 tools 或连续返回非法工具调用 JSON 时切换；
 * 官方供应商与正常正文/代码示例绝不触发或解析此协议
 */
public final class TextToolCallProtocol {

    private static final ObjectMapper JSON = Jsons.mapper();
    private static final Pattern TOOL_CALL_BLOCK = Pattern.compile("(?is)<tool_call\\b[^>]*>([\\s\\S]*?)</tool_call>");
    private static final Pattern OPEN_CALL = Pattern.compile("(?is)<tool_call\\b[^>]*>\\s*\\{");
    private static final String PROTOCOL_RESOURCE = "prompts/model/text-tool-protocol.md"; // 内置文本工具协议模板路径
    private static final String PROTOCOL_RELATIVE_PATH = "model/text-tool-protocol.md"; // 外部覆盖目录相对路径
    private static final String PROMPTS_DIR_PROPERTY = "pilot.prompts.dir"; // 外部提示词目录系统属性名
    private static final String PROMPTS_DIR_ENV = "PILOT_PROMPTS_DIR"; // 外部提示词目录环境变量名
    private static volatile String cachedProtocolTemplate; // classpath 协议模板缓存

    private TextToolCallProtocol() {
    }

    /**
     * 将包含工具调用与工具结果的消息历史转换为纯文本对话，并在尾部附带一次性文本工具协议说明
     */
    public static List<Message> adaptRequest(List<Message> messages, List<ToolDefinition> tools) {
        List<Message> base = messages == null ? List.of() : messages;
        if (tools == null || tools.isEmpty()) {
            return List.copyOf(base);
        }

        // 把历史里的原生 tool_calls 和 tool 结果改写成 <tool_call>/<tool_result> 纯文本，再在尾部挂临时协议说明
        List<Message> adapted = new ArrayList<>(base.size() + 1);
        for (Message msg : base) {
            if ("assistant".equals(msg.role()) && !msg.toolCalls().isEmpty()) {
                adapted.add(rewriteAssistantWithTextCalls(msg));
            } else if ("tool".equals(msg.role())) {
                String callId = msg.toolCallId() == null ? "" : msg.toolCallId().replace("\"", "");
                adapted.add(Message.user("<tool_result call_id=\"" + callId + "\">\n" + msg.content() + "\n</tool_result>"));
            } else {
                adapted.add(msg);
            }
        }
        adapted.add(Message.ephemeralRuntime(buildInstruction(tools)));
        return List.copyOf(adapted);
    }

    /**
     * 检查正文在 Markdown 围栏代码块和行内反引号代码之外是否存在成对的 tool_call 标签
     */
    public static boolean containsToolCallTag(String content) {
        if (content == null || content.isEmpty()) {
            return false;
        }
        for (int[] span : parseableSpans(content)) {
            Matcher matcher = TOOL_CALL_BLOCK.matcher(content);
            matcher.region(span[0], span[1]);
            if (matcher.find()) {
                return true;
            }
        }
        return false;
    }

    /**
     * 解析响应正文中 Markdown 围栏与行内反引号代码之外的 tool_call 块，
     * 返回剥离有效调用块并置 TOOL_CALLS 结束原因的新响应；无合法调用时原样返回
     */
    public static ModelResponse parseResponse(ModelResponse response, List<ToolDefinition> allowedTools) {
        if (response == null || response.finishReason() != ModelResponse.FinishReason.STOP
                || (response.toolCalls() != null && !response.toolCalls().isEmpty())) {
            return response;
        }
        String content = response.content();
        if (content == null || content.isBlank() || allowedTools == null || allowedTools.isEmpty()) {
            return response;
        }

        // 只在代码块和行内反引号之外的区间提取白名单工具调用，抽完后把标签本身从展示正文里剥干净
        Set<String> allowed = allowedTools.stream().map(ToolDefinition::name).collect(Collectors.toSet());
        List<ToolCall> calls = new ArrayList<>();
        List<int[]> stripRanges = new ArrayList<>();
        for (int[] span : parseableSpans(content)) {
            collectCallsInSpan(content, span, allowed, calls, stripRanges);
        }
        if (calls.isEmpty()) return response;
        String cleaned = stripRanges(content, stripRanges);
        return new ModelResponse(cleaned, List.copyOf(calls), response.usage(), ModelResponse.FinishReason.TOOL_CALLS,
                response.reasoningContent());
    }

    // 在单个非代码区间里提取所有成对 <tool_call> 块；若尾部留有未闭合的开始标签则整批拒绝防半截执行
    private static void collectCallsInSpan(String content, int[] span, Set<String> allowed, List<ToolCall> calls,
            List<int[]> stripRanges) {
        Matcher matcher = TOOL_CALL_BLOCK.matcher(content);
        matcher.region(span[0], span[1]);
        int cursor = span[0];

        // 1. 逐个解析成对闭合的工具调用块并记录待剥离的字符区间
        while (matcher.find()) {
            cursor = matcher.end();
            ToolCall parsed = parseSingleCall(matcher.group(1), allowed);
            if (parsed == null) continue;
            calls.add(parsed);
            stripRanges.add(new int[] {matcher.start(), matcher.end()});
        }

        // 2. 扫尾检查有没有吐到一半被截断的未闭合 <tool_call>{...
        if (OPEN_CALL.matcher(content).region(cursor, span[1]).find()) {
            throw new ModelClientException(ModelFailureKind.MALFORMED_TOOL_CALL, "文本工具调用未闭合，整批调用均未执行");
        }
    }

    // 把带原生 toolCalls 的历史助手消息改写成内联 <tool_call> 文本块（清空 toolCalls 字段）
    private static Message rewriteAssistantWithTextCalls(Message msg) {
        StringBuilder body = new StringBuilder();
        if (msg.content() != null && !msg.content().isBlank()) {
            body.append(msg.content().strip()).append("\n\n");
        }

        // 按原顺序把每个工具调用序列化成 <tool_call>{"name":...,"arguments":...}</tool_call>
        for (int i = 0; i < msg.toolCalls().size(); i++) {
            ToolCall call = msg.toolCalls().get(i);
            if (i > 0) {
                body.append('\n');
            }
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("name", call.name());
            payload.put("arguments", call.args() == null ? Map.of() : call.args());
            body.append("<tool_call>")
                    .append(JSON.writeValueAsString(CanonicalJson.ordered(payload)))
                    .append("</tool_call>");
        }
        return new Message(msg.role(), body.toString(), List.of(), msg.toolCallId(), msg.attachments(),
                msg.imagePositions(), msg.reasoningContent());
    }

    // 生成附在尾部临时上下文里的文本工具调用说明与全量工具 Schema 清单
    private static String buildInstruction(List<ToolDefinition> tools) {
        // 先逐条拼出当前允许调用的工具名、描述和参数 Schema，再交给协议模板统一渲染
        StringBuilder toolList = new StringBuilder();
        for (ToolDefinition tool : tools) {
            toolList.append("- ").append(tool.name());
            if (tool.description() != null && !tool.description().isBlank()) {
                toolList.append(": ").append(tool.description().replace('\n', ' ').strip());
            }
            if (tool.parameters() != null && !tool.parameters().isEmpty()) {
                toolList.append(" | schema: ").append(JSON.writeValueAsString(CanonicalJson.ordered(tool.parameters())));
            }
            toolList.append('\n');
        }
        String template = stripFrontmatter(loadProtocolTemplate());
        Checks.isTrue(template.contains("{{tools}}"), "文本工具调用协议模板缺少 {{tools}} 占位符");
        return template.replace("{{tools}}", toolList.toString().stripTrailing()).strip();
    }

    // 直接读取 prompts/model/text-tool-protocol.md（支持外部目录热覆盖并回落 classpath），避免 model -> prompt 循环依赖
    private static String loadProtocolTemplate() {
        String override = loadExternalOverride();
        if (override != null) return override;
        String cached = cachedProtocolTemplate;
        if (cached != null) return cached;
        String loaded = readClasspathTemplate();
        cachedProtocolTemplate = loaded;
        return loaded;
    }

    // 外部覆盖目录配置了同名模板时实时读盘，未配置或文件不存在返回 null 交由上层回落 classpath
    private static String loadExternalOverride() {
        String configured = System.getProperty(PROMPTS_DIR_PROPERTY);
        if (configured == null || configured.isBlank()) {
            configured = System.getenv(PROMPTS_DIR_ENV);
        }
        if (configured == null || configured.isBlank()) return null;
        Path override = Path.of(configured.strip()).toAbsolutePath().normalize().resolve(PROTOCOL_RELATIVE_PATH);
        return Files.isRegularFile(override) ? readExternalTemplate(override) : null;
    }

    // 读取外部覆盖目录中的 UTF-8 协议模板
    private static String readExternalTemplate(Path file) {
        try {
            return Files.readString(file, StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new UncheckedIOException("读取文本工具协议覆盖模板失败：" + file, e);
        }
    }

    // 从打包 classpath 资源读取内置协议模板，缺失时快速失败
    private static String readClasspathTemplate() {
        try (InputStream in = TextToolCallProtocol.class.getClassLoader().getResourceAsStream(PROTOCOL_RESOURCE)) {
            Checks.isTrue(in != null, () -> new IllegalStateException(
                    "找不到提示词资源 " + PROTOCOL_RESOURCE + "；确认它位于 pilot-core/src/main/resources/prompts 并且已打包"));
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new UncheckedIOException("读取提示词资源失败：" + PROTOCOL_RESOURCE, e);
        }
    }

    // 若覆盖模板带有头部 frontmatter，剥离 --- 区块仅保留正文
    private static String stripFrontmatter(String template) {
        List<String> lines = template.lines().toList();
        if (lines.isEmpty() || !"---".equals(lines.getFirst().strip())) {
            return template;
        }
        for (int i = 1; i < lines.size(); i++) {
            if ("---".equals(lines.get(i).strip())) {
                return String.join("\n", lines.subList(i + 1, lines.size()));
            }
        }
        return template;
    }

    // 解析单块 <tool_call> JSON（兼容 name/tool/function 与 arguments/args/parameters 常见别名）
    private static ToolCall parseSingleCall(String rawBody, Set<String> allowed) {
        JsonNode root = ModelHttp.parseToolObject(JSON, rawBody.strip());

        // 仅放行在当前允许工具白名单里的工具名，参数字段依次兼容三种常见命名
        String name = firstText(root, "name", "tool", "function");
        if (name.isBlank() || !allowed.contains(name)) {
            return null;
        }
        JsonNode argsNode = root.get("arguments");
        if (argsNode == null) {
            argsNode = root.get("args");
        }
        if (argsNode == null) {
            argsNode = root.get("parameters");
        }
        return new ToolCall("text_call_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12), name,
                ModelHttp.parseToolArgs(JSON, argsNode));
    }

    // 按优先级读取 JSON 对象里第一个非空字符串字段
    private static String firstText(JsonNode node, String... keys) {
        for (String key : keys) {
            JsonNode child = node.get(key);
            if (child == null || !child.isString()) continue;
            String value = child.asString().strip();
            if (!value.isEmpty()) return value;
        }
        return "";
    }

    // 按行追踪 Markdown 围栏代码块（``` / ~~~）与行内反引号代码片段，返回可解析文本工具标签的闭开区间列表
    private static List<int[]> parseableSpans(String text) {
        List<int[]> nonFenced = nonFencedSpans(text);
        if (nonFenced.isEmpty()) {
            return List.of();
        }
        List<int[]> spans = new ArrayList<>(nonFenced.size());
        for (int[] block : nonFenced) {
            appendNonInlineCodeSpans(text, block[0], block[1], spans);
        }
        return spans;
    }

    // 在单段非围栏文本里挖掉成对反引号包裹的行内代码，收集剩余可解析子区间
    private static void appendNonInlineCodeSpans(String text, int start, int end, List<int[]> out) {
        int cursor = start;
        int i = start;

        // 按 CommonMark 规则匹配等长反引号对；找不到闭合反引号就当普通字符继续走
        while (i < end) {
            if (text.charAt(i) != '`') {
                i++;
                continue;
            }
            int openLen = backtickRunLength(text, i, end);
            int closePos = findClosingBackticks(text, i + openLen, end, openLen);
            if (closePos < 0) {
                i += openLen;
                continue;
            }
            if (i > cursor) {
                out.add(new int[] {cursor, i});
            }
            i = closePos + openLen;
            cursor = i;
        }
        if (cursor < end) {
            out.add(new int[] {cursor, end});
        }
    }

    // 统计从 pos 开始连续反引号的长度
    private static int backtickRunLength(String text, int pos, int end) {
        int run = 0;
        while (pos + run < end && text.charAt(pos + run) == '`') {
            run++;
        }
        return run;
    }

    // 查找与开反引号长度完全相等的闭合反引号起始下标，找不到返回 -1
    private static int findClosingBackticks(String text, int from, int end, int targetLen) {
        int i = from;

        // 跳过长度不等的反引号串，严格匹配恰好 targetLen 个连续反引号
        while (i < end) {
            if (text.charAt(i) != '`') {
                i++;
                continue;
            }
            int run = backtickRunLength(text, i, end);
            if (run == targetLen) {
                return i;
            }
            i += run;
        }
        return -1;
    }

    // 按行追踪 Markdown 围栏代码块（``` / ~~~），返回所有位于围栏外的闭开区间 [start, end) 并合并相邻行
    private static List<int[]> nonFencedSpans(String text) {
        List<int[]> spans = new ArrayList<>();
        int len = text.length();
        int idx = 0;
        boolean inFence = false;
        char fenceChar = 0;
        int fenceLen = 0;
        int spanStart = -1;

        // 逐行扫描：遇到至少 3 个 ` 或 ~ 开启围栏并刷出前一段正文区间，直到碰到同字符且足够长的闭合围栏
        while (idx < len) {
            int lineEnd = text.indexOf('\n', idx);
            int nextIdx = lineEnd >= 0 ? lineEnd + 1 : len;
            int trimmedEnd = lineEnd >= 0 && lineEnd > idx && text.charAt(lineEnd - 1) == '\r'
                    ? lineEnd - 1
                    : (lineEnd >= 0 ? lineEnd : len);
            if (inFence) {
                inFence = !isClosingFence(text, idx, trimmedEnd, fenceChar, fenceLen);
                idx = nextIdx;
                continue;
            }
            int fenceRun = leadingFenceRun(text, idx, trimmedEnd);
            if (fenceRun < 3) {
                spanStart = spanStart < 0 ? idx : spanStart;
                idx = nextIdx;
                continue;
            }
            flushSpan(spans, spanStart, idx);
            spanStart = -1;
            inFence = true;
            fenceChar = text.charAt(skipIndent(text, idx, trimmedEnd));
            fenceLen = fenceRun;
            idx = nextIdx;
        }
        if (!inFence && spanStart >= 0 && spanStart < len) {
            spans.add(new int[] {spanStart, len});
        }
        return spans;
    }

    private static void flushSpan(List<int[]> spans, int spanStart, int end) {
        if (spanStart >= 0) spans.add(new int[] {spanStart, end});
    }

    // 跳过 Markdown 围栏行首最多 3 个缩进空格
    private static int skipIndent(String text, int start, int end) {
        int i = start;
        int spaces = 0;
        while (i < end && spaces < 3 && text.charAt(i) == ' ') {
            i++;
            spaces++;
        }
        return i;
    }

    // 统计行首连续 ` 或 ~ 围栏字符个数（不是围栏行返回 0）
    private static int leadingFenceRun(String text, int start, int end) {
        int i = skipIndent(text, start, end);
        if (i >= end) {
            return 0;
        }

        // 仅统计连续同类围栏符号，调用方据此判断是否 >= 3
        char ch = text.charAt(i);
        if (ch != '`' && ch != '~') {
            return 0;
        }
        int run = 0;
        while (i + run < end && text.charAt(i + run) == ch) {
            run++;
        }
        return run;
    }

    // 判断当前行是否为合法闭合围栏：同符号、长度 >= 开围栏、行尾只能有空白
    private static boolean isClosingFence(String text, int start, int end, char fenceChar, int openLen) {
        int i = skipIndent(text, start, end);
        if (i >= end || text.charAt(i) != fenceChar) {
            return false;
        }

        // 闭合围栏不能短于开围栏，且后面不能再跟任何非空白字符（比如语言标签）
        int run = 0;
        while (i + run < end && text.charAt(i + run) == fenceChar) {
            run++;
        }
        if (run < openLen) {
            return false;
        }
        for (int k = i + run; k < end; k++) {
            if (!Character.isWhitespace(text.charAt(k))) {
                return false;
            }
        }
        return true;
    }

    // 从原文中抠掉已提取的 <tool_call> 区间，返回留给用户阅读的干净正文
    private static String stripRanges(String content, List<int[]> ranges) {
        StringBuilder out = new StringBuilder(content.length());
        int cursor = 0;
        for (int[] range : ranges) {
            if (range[0] > cursor) {
                out.append(content, cursor, range[0]);
            }
            cursor = Math.max(cursor, range[1]);
        }
        if (cursor < content.length()) {
            out.append(content, cursor, content.length());
        }
        return out.toString().strip();
    }
}
