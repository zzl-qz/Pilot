package com.pilot.core.loop;

import java.util.HashMap;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * 流式正文复读检测器：在固定尾部窗口内同时拦截连续完全相同行、逐行扩写列表以及重复长句，
 * 在模型退化刷屏早期及时止损
 */
class StreamRepeatGuard {

    static final int IDENTICAL_LINES = 8; // 连续相同非空行触发阈值
    private static final int MIN_LINE_CHARS = 6; // 忽略过短的括号、分隔线与表格边框
    private static final int WINDOW_CHARS = 8_000; // 滑动扫描窗口最大字符数
    private static final int CHECK_EVERY_CHARS = 64; // 每次检查的增量步长，降低逐 token 开销
    private static final int GROWING_LINES = 5; // 连续逐行扩写触发阈值
    private static final int MIN_GROWING_CHARS = 8; // 参与逐行扩写判定的最短行长度
    private static final int MIN_SENTENCE_CHARS = 24; // 参与重复长句判定的最短句长度
    private static final int REPEATED_SENTENCES = 4; // 窗口内相同长句重复触发阈值
    private static final int SENTENCE_WINDOW = 16; // 仅检查最近若干句，避免远距离正常呼应误报
    private static final Pattern SENTENCE_END = Pattern.compile("[。！？\\n]"); // 分句分隔符
    private static final String MARKDOWN_MARKS = "*#-> 　"; // 句首需剥离的 Markdown 修饰符

    private final StringBuilder tail = new StringBuilder(); // 最近输出文本的滑动尾部缓冲
    private int sinceCheck; // 距离上次扫描累计新增的字符数

    /**
     * 吃进一段增量文本；命中复读返回重复计数，否则返回 0
     */
    int accept(String delta) {
        if (delta == null || delta.isEmpty()) {
            return 0;
        }
        // 把新碎片拼到滑动尾部，超过 8000 字符就切掉最老的头部控内存
        tail.append(delta);
        if (tail.length() > WINDOW_CHARS) {
            tail.delete(0, tail.length() - WINDOW_CHARS);
        }

        // 每攒够 64 字符或遇到换行才扫一次，避免每个 token 都做整窗切分
        sinceCheck += delta.length();
        if (sinceCheck < CHECK_EVERY_CHARS && delta.indexOf('\n') < 0) {
            return 0;
        }
        sinceCheck = 0;

        // 按开销从低到高依次检查：完全相同行 -> 逐行扩写 -> 窗口内重复长句
        int lines = repeatedLines();
        if (lines > 0) {
            return lines;
        }
        int growing = growingLines();
        return growing > 0 ? growing : repeatedSentences();
    }

    /**
     * 检测逐行前缀扩写：后一行完整保留前一行并略微加长
     */
    private int growingLines() {
        String[] lines = tail.toString().split("\n", -1);
        String longer = null;
        int run = 0;
        // 跳过尚未换行的末段，避免未写完的一行造成误判
        for (int index = lines.length - 2; index >= 0; index--) {
            String line = lines[index].strip();
            if (line.length() < MIN_GROWING_CHARS) {
                continue;
            }
            if (longer == null) {
                longer = line;
                run = 1;
            } else if (extendsLine(line, longer)) {
                run++;
                longer = line;
            } else {
                break;
            }
            if (run >= GROWING_LINES) {
                return run;
            }
        }
        return 0;
    }

    /**
     * 判断 longer 是否是在 shorter 后面直接追加了内容（典型的前缀逐行扩写复读）
     */
    private static boolean extendsLine(String shorter, String longer) {
        return longer.length() > shorter.length() && longer.startsWith(shorter);
    }

    /**
     * 从倒数第二行往前扫连续完全相同的非空行，跳过末尾还没写完的半截行
     */
    private int repeatedLines() {
        String[] lines = tail.toString().split("\n", -1);
        String last = null;
        int run = 0;
        // 跳过最后一截尚未换行的增量，忽略过短的符号/边框行，碰到第一行不一样的立刻停
        for (int index = lines.length - 2; index >= 0; index--) {
            String line = lines[index].strip();
            if (line.length() < MIN_LINE_CHARS) {
                continue;
            }
            if (last == null) {
                last = line;
                run = 1;
            } else if (line.equals(last)) {
                run++;
            } else {
                break;
            }
            if (run >= IDENTICAL_LINES) {
                return run;
            }
        }
        return 0;
    }

    /**
     * 仅统计完整相同的长句，避免同主题不同条目的列举被误判为复读
     */
    private int repeatedSentences() {
        String[] sentences = SENTENCE_END.split(tail.toString(), -1);
        Map<String, Integer> counts = new HashMap<>();
        int observed = 0;
        // 只回看最近 SENTENCE_WINDOW 句，剥掉句首 Markdown 列表符后按整句精准计数
        for (int index = sentences.length - 2; index >= 0 && observed < SENTENCE_WINDOW; index--) {
            String sentence = stripMarks(sentences[index]);
            if (sentence.isEmpty()) {
                continue;
            }
            observed++;
            if (sentence.length() < MIN_SENTENCE_CHARS) {
                continue;
            }
            int count = counts.merge(sentence, 1, Integer::sum);
            if (count >= REPEATED_SENTENCES) {
                return count;
            }
        }
        return 0;
    }

    /**
     * 剥离句首的列表/标题 Markdown 符号（* # - > 空格），避免换个项目符号就绕过长句去重
     */
    private static String stripMarks(String value) {
        String text = value == null ? "" : value.strip();
        int start = 0;
        while (start < text.length() && MARKDOWN_MARKS.indexOf(text.charAt(start)) >= 0) {
            start++;
        }
        return text.substring(start);
    }
}
