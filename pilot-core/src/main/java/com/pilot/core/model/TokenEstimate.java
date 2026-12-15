package com.pilot.core.model;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.OptionalInt;

import com.pilot.core.message.Attachment;
import com.pilot.core.message.Message;
import com.pilot.core.message.ToolCall;
import com.pilot.core.nativebridge.PilotNativeNlp;

/**
 * 文本 Token 计数工具：
 * <ul>
 *   <li>{@link #of(String)} / {@link #of(List)}：面向高频压缩与保守预算预检的 O(n) 启发式估算（ASCII 4 字符 1 token，非 ASCII 1 字符 1 token），零跨界开销且对高重复/密文载荷保底不低估；</li>
 *   <li>{@link #exactBpe(String)} / {@link #exactBpe(List)}：调用进程内 Rust {@code tiktoken-rs}（{@code o200k_base}）做精确 BPE 计数，原生库不可用时平滑回退到 {@link #of}。</li>
 * </ul>
 */
public final class TokenEstimate {
    private TokenEstimate() {
    }

    public static int of(List<Message> messages) {
        if (messages == null || messages.isEmpty()) {
            return 0;
        }
        int total = 0;
        int imageTokens = ModelCapacity.active().imageTokens();
        for (Message message : messages) {
            total += of(message.content()) + of(message.reasoningContent());
            for (ToolCall call : message.toolCalls()) {
                total += of(call.name()) + ofValue(call.args());
            }
            for (Attachment attachment : message.attachments()) {
                total += attachment.image() ? imageTokens : of(attachment.name());
            }
        }
        return total;
    }

    /** 使用进程内 Rust {@code tiktoken-rs} 精确计算整批消息的 BPE Token 总数（单次 FFM 批量调用）。 */
    public static int exactBpe(List<Message> messages) {
        if (messages == null || messages.isEmpty()) {
            return 0;
        }
        List<String> texts = new ArrayList<>();
        int structuralTokens = 0;
        int imageTokens = ModelCapacity.active().imageTokens();
        for (Message message : messages) {
            addIfNonEmpty(texts, message.content());
            addIfNonEmpty(texts, message.reasoningContent());
            for (ToolCall call : message.toolCalls()) {
                addIfNonEmpty(texts, call.name());
                structuralTokens += collectValueTexts(call.args(), texts);
            }
            for (Attachment attachment : message.attachments()) {
                if (attachment.image()) {
                    structuralTokens += imageTokens;
                } else {
                    addIfNonEmpty(texts, attachment.name());
                }
            }
        }
        if (texts.isEmpty()) {
            return structuralTokens;
        }
        OptionalInt nativeTotal = PilotNativeNlp.countTokensBatch(texts);
        if (nativeTotal.isPresent()) {
            return structuralTokens + nativeTotal.getAsInt();
        }
        return of(messages);
    }

    /** 使用进程内 Rust {@code tiktoken-rs} 精确计算单段文本的 BPE Token 数量，不可用时回退 {@link #of(String)}。 */
    public static int exactBpe(String content) {
        if (content == null || content.isEmpty()) {
            return 0;
        }
        OptionalInt exact = PilotNativeNlp.countTokens(content);
        return exact.isPresent() ? exact.getAsInt() : of(content);
    }

    private static int ofValue(Object value) {
        if (value == null) {
            return 0;
        }
        if (value instanceof String text) {
            return of(text);
        }
        if (value instanceof Map<?, ?> map) {
            int sum = 0;
            for (Map.Entry<?, ?> entry : map.entrySet()) {
                sum += of(String.valueOf(entry.getKey())) + ofValue(entry.getValue()) + 1;
            }
            return sum;
        }
        if (value instanceof Iterable<?> items) {
            int sum = 0;
            for (Object item : items) {
                sum += ofValue(item) + 1;
            }
            return sum;
        }
        return of(value.toString());
    }

    private static int collectValueTexts(Object value, List<String> texts) {
        if (value == null) {
            return 0;
        }
        if (value instanceof String text) {
            addIfNonEmpty(texts, text);
            return 0;
        }
        if (value instanceof Map<?, ?> map) {
            int extra = 0;
            for (Map.Entry<?, ?> entry : map.entrySet()) {
                addIfNonEmpty(texts, String.valueOf(entry.getKey()));
                extra += collectValueTexts(entry.getValue(), texts) + 1;
            }
            return extra;
        }
        if (value instanceof Iterable<?> items) {
            int extra = 0;
            for (Object item : items) {
                extra += collectValueTexts(item, texts) + 1;
            }
            return extra;
        }
        addIfNonEmpty(texts, value.toString());
        return 0;
    }

    private static void addIfNonEmpty(List<String> texts, String value) {
        if (value != null && !value.isEmpty()) {
            texts.add(value);
        }
    }

    public static int of(String content) {
        if (content == null || content.isEmpty()) {
            return 0;
        }
        int ascii = 0;
        int wide = 0;
        for (int i = 0; i < content.length(); i++) {
            if (content.charAt(i) < 0x80) {
                ascii++;
            } else {
                wide++;
            }
        }
        return (ascii + 3) / 4 + wide;
    }
}
