package com.pilot.server.terminal;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 终端输出流解析工具：处理 OSC 0/2 动态标题提取、标题净化、默认壳标题与 UTF-8 跨块截断检测。
 */
final class TerminalOutputParser {

    private static final int MAX_OSC_CARRY = 512; // 跨读取分片保留的未闭合 OSC 片段长度上限
    private static final int MAX_TITLE_LENGTH = 120; // 终端标签标题最大字符数
    private static final Pattern CTRL_CHARS = Pattern.compile("[\\x00-\\x1F\\x7F]"); // 需剔除的 ASCII 控制字符
    private static final Pattern OSC_TITLE = Pattern.compile("\u001b\\][02];([^\u0007\u001b]*)(?:\u0007|\u001b\\\\)"); // OSC 0/2 标题序列（兼容 BEL 与 ST）
    private static final Pattern OSC_PARTIAL =
        Pattern.compile("\u001b(?:\\](?:[02](?:;[^\u0007\u001b]*(?:\u001b)?)?)?)?$"); // 末尾未闭合的 OSC 前缀

    private TerminalOutputParser() {
    }

    /** 从终端输出中找出设置窗口标题的指令，按出现顺序返回标题。 */
    static List<String> extractOscTitles(String chunk, StringBuilder carry) {
        List<String> titles = new ArrayList<>();
        // 先拼回上次没收完的标题指令，再从这一段里找出所有完整标题。
        String input = (carry.isEmpty() ? "" : carry.toString()) + (chunk == null ? "" : chunk);
        carry.setLength(0);
        if (input.isEmpty()) {
            return titles;
        }

        Matcher matcher = OSC_TITLE.matcher(input);
        int lastEnd = 0;
        while (matcher.find()) {
            String title = sanitizeTitle(matcher.group(1));
            if (!title.isEmpty()) {
                titles.add(title);
            }
            lastEnd = matcher.end();
        }

        // 只留有可能组成标题的短片段，避免一直收不到结束符时越攒越多。
        if (lastEnd >= input.length()) return titles;
        Matcher partial = OSC_PARTIAL.matcher(input.substring(lastEnd));
        if (partial.find() && !partial.group().isEmpty() && partial.group().length() <= MAX_OSC_CARRY) {
            carry.append(partial.group());
        }
        return titles;
    }

    /** 根据 shell 可执行路径生成默认终端标签标题（跨平台兼容正反斜杠与 .exe 后缀） */
    static String defaultTitle(String shell) {
        if (shell == null || shell.isBlank()) {
            return "terminal";
        }
        String normalized = shell.replace('\\', '/');
        String name = normalized.substring(normalized.lastIndexOf('/') + 1);
        return name.endsWith(".exe") ? name.substring(0, name.length() - 4) : name;
    }

    /** 移除控制字符并裁剪过长标题 */
    static String sanitizeTitle(String raw) {
        String clean = raw == null ? "" : CTRL_CHARS.matcher(raw).replaceAll("").strip();
        return clean.length() > MAX_TITLE_LENGTH ? clean.substring(0, MAX_TITLE_LENGTH) : clean;
    }

    /** 计算字节数组末尾被截断的 UTF-8 多字节序列长度（0..3），避免跨分片解码产生乱码 */
    static int trailingIncompleteUtf8(byte[] data) {
        int len = data.length;
        if (len == 0 || (data[len - 1] & 0x80) == 0) {
            return 0;
        }
        // 一个 UTF-8 字符最多占四个字节，从末尾往前跳过续字节，找到首字节就知道还缺不缺。
        for (int back = 1, limit = Math.min(len, 4); back <= limit; back++) {
            int b = data[len - back] & 0xFF;
            if ((b & 0xC0) == 0x80) {
                continue;
            }
            int expected = Integer.numberOfLeadingZeros((~b) & 0xFF) - 24;
            return expected >= 2 && expected <= 4 && expected > back ? back : 0;
        }
        return 0;
    }
}
