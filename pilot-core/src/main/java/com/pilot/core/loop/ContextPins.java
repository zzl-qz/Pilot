package com.pilot.core.loop;

import java.util.List;
import java.util.Set;
import java.util.function.Function;

import com.pilot.core.message.Message;
import com.pilot.core.message.ToolCall;
import com.pilot.core.tool.Tool;

import tools.jackson.databind.JsonNode;

/**
 * 压缩确定性元数据门面：由程序维护用户原文、硬约束、死路黑名单、改动与验证状态及证据引用，
 * 不交给摘要模型重写；具体提取、工具追踪与预算降级委托给同包 {@code ContextPins*} 协作者
 */
final class ContextPins {

    static final String MARKER = "\n<pilot_context_metadata>"; // 元数据块起始标签
    static final String END = "</pilot_context_metadata>"; // 元数据块结束标签
    static final String MANUAL_HANDOFF_PREFIX = "[自此处起上下文交接摘要]"; // 手动触发交接摘要前缀
    static final String TEST_VETO_PREFIX = "\n测试报告: "; // 测试报告否决零退出码标记前缀

    private static final String HANDOFF_PREFIX = "[上下文交接摘要"; // 自动交接摘要前缀
    private static final String DROPPED_PREFIX = "[更早的 "; // 硬裁剪丢弃占位前缀

    private ContextPins() {
    }

    static String capture(List<Message> messages, int end, String source) {
        return capture(messages, end, source, name -> null);
    }

    /** 扫描 [1, end) 消息，确定性提取用户诉求、硬约束、工具改动、验证与死路并渲染元数据块 */
    static String capture(List<Message> messages, int end, String source, Function<String, Tool> toolLookup) {
        int safeEnd = messages == null ? 0 : Math.min(end, messages.size());
        if (safeEnd <= 1) {
            return new ContextPinsBudgetSlots(1, source == null ? "" : source, 0).rendered();
        }
        Function<String, Tool> lookup = toolLookup == null ? name -> null : toolLookup;
        ContextPinsState state = new ContextPinsState();
        for (Message message : messages.subList(1, safeEnd)) {
            String text = message.content();
            if ("user".equals(message.role())) captureUserMessage(text, state);
            if (message.hasToolCalls()) indexToolCalls(message.toolCalls(), state);
            // 只从原始工具消息提取引用、技能、环境限制、死路与改动/验证状态，不二次截取摘要 JSON
            if ("tool".equals(message.role())) {
                ContextPinsToolTracker.processToolResult(message, text, state, lookup);
            }
        }
        return ContextPinsBudgetSlots.fromState(state, source, safeEnd - 1).rendered();
    }

    // 处理 user 消息：旧交接消息走元数据继承，普通消息抓技能激活、原文诉求和硬约束
    private static void captureUserMessage(String text, ContextPinsState state) {
        if (isHandoff(text)) {
            ContextPinsExtractor.mergeHandoff(text, state);
            return;
        }
        ContextPinsExtractor.addActivatedSkill(text, state.getSkills());
        if (ContextPinsExtractor.isInternal(text)) return;
        state.getRequests().add(text);
        ContextPinsExtractor.extractUserConstraints(text, state.getUserConstraints());
    }

    // 按 callId 建索引，后面读到 tool 回执时才能反查当初调了哪个工具、传了什么参数
    private static void indexToolCalls(List<ToolCall> calls, ContextPinsState state) {
        for (ToolCall call : calls) {
            state.getCallsById().put(call.callId(), call);
        }
    }

    // 判断是否为压缩交接或硬裁剪生成的占位消息（区分于真实用户输入）
    static boolean isHandoff(String text) {
        return text != null && (text.startsWith(HANDOFF_PREFIX) || text.startsWith(MANUAL_HANDOFF_PREFIX)
            || text.startsWith(DROPPED_PREFIX));
    }

    /** 交接头与末尾元数据块由程序重建，仅提取中间正文作为可继承的历史摘录 */
    static String handoffBody(String text) {
        int end = text.lastIndexOf(MARKER);
        if (!isHandoff(text) || end < 0 || !text.endsWith(END)) {
            return "";
        }
        int firstLine = text.indexOf('\n');
        return firstLine < end ? text.substring(firstLine + 1, end).strip() : "";
    }

    /** 在正文末尾追加说明；若消息以闭合元数据块收尾，则插在元数据块之前以保持尾部锚定 */
    static String appendBodyNote(String content, String note) {
        if (content == null || note == null || note.isEmpty()) {
            return content == null ? "" : content;
        }
        int start = content.lastIndexOf(MARKER);
        int endTag = start < 0 ? -1 : content.lastIndexOf(END);
        if (start >= 0 && endTag > start && endTag + END.length() == content.length()) {
            return content.substring(0, start) + note + content.substring(start);
        }
        return content + note;
    }

    /** 从交接或硬裁剪消息的元数据块中提取已改文件路径，供文件清单跨硬裁剪继承 */
    static void extractModifiedFiles(String text, Set<String> target) {
        if (text == null || target == null) {
            return;
        }

        // 先解析尾部 JSON 元数据块，找不到或格式不对直接退出
        JsonNode metadata = parsedMetadata(text);
        if (metadata == null || !metadata.path("modified_files").isArray()) {
            return;
        }

        // 逐条校验路径合法性后再收进集合，防噪声文本混入文件清单
        for (JsonNode item : metadata.path("modified_files")) {
            String path = item.asString("").strip();
            if (ToolCallPaths.validTrackedPath(path)) {
                target.add(path);
            }
        }
    }

    static String shaveHandoff(String content, int maxChars) {
        return ContextPinsBudgetSlots.shaveHandoff(content, maxChars);
    }

    static String limit(String pins, int max) {
        return ContextPinsBudgetSlots.limit(pins, max);
    }

    static boolean commandTool(String name) {
        return ContextPinsToolTracker.commandTool(name);
    }

    static String localToolFailure(String tool, String text) {
        return ContextPinsToolTracker.localToolFailure(tool, text);
    }

    static String testVeto(String header, String text) {
        return ContextPinsToolTracker.testVeto(header, text);
    }

    static String commandHeader(String text) {
        return ContextPinsToolTracker.commandHeader(text);
    }

    static JsonNode parsedMetadata(String text) {
        return ContextPinsBudgetSlots.parsedMetadata(text);
    }
}
