package com.pilot.core.util;

import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.Charset;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * 轻量文本边界工具：判空、单行摘要、忽略大小写检索、二进制探测、容错解码与引号分词
 */
public final class Texts {

    public static final int BINARY_SAMPLE_BYTES = 8000; // 二进制探测仅检查文件头部采样字节数

    private Texts() {
    }

    /**
     * 文本为 null 或仅包含空白字符时返回 true
     */
    public static boolean isBlank(String text) {
        return text == null || text.isBlank();
    }

    /**
     * 将空白折叠为单行，超出 maxChars 时截断并追加省略号
     */
    public static String oneLine(String text, int maxChars) {
        if (text == null) {
            return "";
        }
        String single = text.replaceAll("\\s+", " ").strip();
        return single.length() <= maxChars ? single : single.substring(0, maxChars) + "\u2026";
    }

    /**
     * 忽略大小写子串查找（调用方传入的 lowerNeedle 已为小写）
     */
    public static boolean containsIgnoreCase(String text, String lowerNeedle) {
        if (text == null || lowerNeedle == null) {
            return false;
        }
        int len = lowerNeedle.length();
        if (len == 0) {
            return true;
        }
        int max = text.length() - len;
        if (max < 0) {
            return false;
        }

        // 先靠首字符（大小写两种）快速过滤位置，再做 regionMatches，避免整串 toLowerCase 分配新内存
        char first = lowerNeedle.charAt(0);
        char firstUpper = Character.toUpperCase(first);
        for (int i = 0; i <= max; i++) {
            char c = text.charAt(i);
            if ((c == first || c == firstUpper) && text.regionMatches(true, i, lowerNeedle, 0, len)) {
                return true;
            }
        }
        return false;
    }

    /**
     * 1 起始行号：统计 offset 之前出现的换行符数量
     */
    public static int lineNumberAt(String text, int offset) {
        if (text == null || offset <= 0) {
            return 1;
        }
        int line = 1;
        for (int i = 0; i < offset && i < text.length(); i++) {
            if (text.charAt(i) == '\n') {
                line++;
            }
        }
        return line;
    }

    /**
     * 粗略探测二进制内容：前 BINARY_SAMPLE_BYTES 字节中若出现 NUL 字节则判定为二进制
     */
    public static boolean isBinary(byte[] bytes) {
        int limit = Math.min(bytes.length, BINARY_SAMPLE_BYTES);
        for (int i = 0; i < limit; i++) {
            if (bytes[i] == 0) {
                return true;
            }
        }
        return false;
    }

    /**
     * 容错解码源码字节（BOM / 严格 UTF-8 / GB18030 / ISO-8859-1），供跨包索引与工具共用
     */
    public static String decodeText(byte[] bytes) {
        if (bytes == null || bytes.length == 0) {
            return "";
        }

        // 先认 UTF-8 / UTF-16BE / UTF-16LE 三种 BOM 头并顺手剥掉 BOM 字节
        if (bytes.length >= 3 && (bytes[0] & 0xFF) == 0xEF && (bytes[1] & 0xFF) == 0xBB && (bytes[2] & 0xFF) == 0xBF) {
            return new String(bytes, 3, bytes.length - 3, StandardCharsets.UTF_8);
        }
        if (bytes.length >= 2 && (bytes[0] & 0xFF) == 0xFE && (bytes[1] & 0xFF) == 0xFF) {
            return new String(bytes, 2, bytes.length - 2, StandardCharsets.UTF_16BE);
        }
        if (bytes.length >= 2 && (bytes[0] & 0xFF) == 0xFF && (bytes[1] & 0xFF) == 0xFE) {
            return new String(bytes, 2, bytes.length - 2, StandardCharsets.UTF_16LE);
        }

        // 无 BOM 时按 严格 UTF-8 -> 严格 GB18030 -> 永不失败的 ISO-8859-1 依次兜底，兼容国内老项目中文源码
        String utf8 = tryDecodeStrict(bytes, StandardCharsets.UTF_8);
        if (utf8 != null) {
            return utf8;
        }
        String gb = tryDecodeStrict(bytes, Charset.forName("GB18030"));
        return gb != null ? gb : new String(bytes, StandardCharsets.ISO_8859_1);
    }

    /**
     * 按严格模式解码字节：遇到非法或不可映射字节直接返回 null，让上层换下一种编码试
     */
    private static String tryDecodeStrict(byte[] bytes, Charset charset) {
        try {
            return charset.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(bytes))
                    .toString();
        } catch (CharacterCodingException e) {
            return null;
        }
    }

    /**
     * 按空白切分命令行词元，尊重成对单引号与双引号（不解析 shell 变量或反斜杠转义）
     */
    public static List<String> splitQuotedWords(String text) {
        if (text == null || text.isBlank()) {
            return List.of();
        }

        // 逐字符扫描：引号内保留空白原样收集，引号外遇到空白才切出当前词元
        List<String> words = new ArrayList<>();
        StringBuilder current = new StringBuilder();
        char quote = 0;
        for (int i = 0; i < text.length(); i++) {
            char ch = text.charAt(i);
            if (quote != 0 && ch == quote) {
                quote = 0;
                continue;
            }
            if (quote != 0) {
                current.append(ch);
                continue;
            }
            if (ch == '\'' || ch == '"') {
                quote = ch;
                continue;
            }
            if (!Character.isWhitespace(ch)) {
                current.append(ch);
                continue;
            }
            flushWord(words, current);
        }

        // 把尾巴里残留的最后一个词刷进列表
        flushWord(words, current);
        return words;
    }

    /**
     * 当前缓冲非空时提交成一个词元并清空缓冲
     */
    private static void flushWord(List<String> words, StringBuilder current) {
        if (current.isEmpty()) return;
        words.add(current.toString());
        current.setLength(0);
    }
}
