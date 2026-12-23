package com.pilot.core.model;

import com.pilot.core.message.Attachment;
import com.pilot.core.message.Message;
import com.pilot.core.message.ToolCall;
import com.pilot.core.nativebridge.PilotNativeNlp;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.OptionalInt;

/**
 * 文本 Token 计数工具：提供 O(n) 多语种感知启发式估算（of），以及基于进程内 Rust tiktoken-rs
 * 的精确 BPE 计数（exactBpe，原生库不可用时平滑回退到启发式估算）
 */
public final class TokenEstimate {

    private static final int CLASS_OTHER = 0; // 空白或符号字符类别
    private static final int CLASS_ASCII_WORD = 1; // ASCII 字母数字类别
    private static final int CLASS_WIDE = 2; // CJK 等非 ASCII 宽字符类别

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

    /**
     * 使用进程内 Rust tiktoken-rs 精确计算整批消息的 BPE Token 总数（默认 o200k_base）
     */
    public static int exactBpe(List<Message> messages) {
        return exactBpe(messages, null);
    }

    /**
     * 使用进程内 Rust tiktoken-rs 按指定编码精确计算整批消息的 BPE Token 总数（单次 FFM 批量调用）
     */
    public static int exactBpe(List<Message> messages, String encoding) {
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
        OptionalInt nativeTotal = PilotNativeNlp.countTokensBatch(texts, encoding);
        if (nativeTotal.isPresent()) {
            return structuralTokens + nativeTotal.getAsInt();
        }
        return of(messages);
    }

    /**
     * 使用进程内 Rust tiktoken-rs 精确计算单段文本的 BPE Token 数量，不可用时回退启发式估算
     */
    public static int exactBpe(String content) {
        return exactBpe(content, null);
    }

    /**
     * 使用进程内 Rust tiktoken-rs 按指定编码精确计算单段文本的 BPE Token 数量，不可用时回退启发式估算
     */
    public static int exactBpe(String content, String encoding) {
        if (content == null || content.isEmpty()) {
            return 0;
        }
        OptionalInt exact = PilotNativeNlp.countTokens(content, encoding);
        return exact.isPresent() ? exact.getAsInt() : of(content);
    }

    /**
     * 多语种与代码结构感知的 O(n) 保守 Token 估算：ASCII 词 4 字符 1 token、代码符号 2 字符 1 token、
     * CJK 等非 ASCII 字符 1 字符 1 token、增补平面代理对 2 token，并补充中英混排切换边界开销
     */
    public static int of(String content) {
        if (content == null || content.isEmpty()) {
            return 0;
        }
        int asciiWord = 0;
        int asciiSymbol = 0;
        int wide = 0;
        int supplementary = 0;
        int scriptTransitions = 0;
        int prevClass = CLASS_OTHER;
        int len = content.length();

        for (int i = 0; i < len; i++) {
            char ch = content.charAt(i);
            if (ch < 0x80) {
                if (isAsciiWordOrSpace(ch)) {
                    asciiWord++;
                    if (prevClass == CLASS_WIDE && ch > ' ') {
                        scriptTransitions++;
                    }
                    prevClass = ch > ' ' ? CLASS_ASCII_WORD : CLASS_OTHER;
                } else {
                    asciiSymbol++;
                    prevClass = CLASS_OTHER;
                }
            } else if (Character.isHighSurrogate(ch) && i + 1 < len
                    && Character.isLowSurrogate(content.charAt(i + 1))) {
                supplementary++;
                prevClass = CLASS_OTHER;
                i++;
            } else {
                wide++;
                if (prevClass == CLASS_ASCII_WORD) {
                    scriptTransitions++;
                }
                prevClass = CLASS_WIDE;
            }
        }
        int asciiTokens = (asciiWord + 3) / 4 + (asciiSymbol + 1) / 2;
        int boundaryTokens = scriptTransitions / 4;
        return asciiTokens + wide + supplementary * 2 + boundaryTokens;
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

    private static boolean isAsciiWordOrSpace(char ch) {
        return (ch >= 'a' && ch <= 'z') || (ch >= 'A' && ch <= 'Z') || (ch >= '0' && ch <= '9') || ch == ' '
                || ch == '\t' || ch == '\n' || ch == '\r';
    }
}
