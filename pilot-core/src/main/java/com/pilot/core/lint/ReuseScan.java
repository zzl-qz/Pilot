package com.pilot.core.lint;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * 增量复制造轮子扫描器：只报告本次新增代码引入的重复实现
 * <p>
 * 连续 6 行出现一次即报；连续 4 行累计满 3 处才报；单条非平凡语句新增满 4 次时报（return 1 等平凡语句忽略）。
 */
final class ReuseScan {

    static final int WINDOW = 6; // 长窗口行数阈值
    private static final int SHORT_WINDOW = 4; // 短窗口行数阈值
    private static final int SHORT_TIMES = 3; // 短窗口触发报告的最小出现次数
    private static final int LINE_TIMES = 4; // 单条非平凡语句触发报告的最小新增次数
    private static final int PREVIEW_CHARS = 80; // 命中片段预览最大字符数

    // 纯方法/构造器声明行与简单字段赋值不算业务控制逻辑，避免连续 fluent setter 误报换名复制
    // 占有量词 ++ 与 *+ 为正则安全守卫硬约束，防止对抗输入引发回溯栈溢出或 ReDoS
    private static final Pattern METHOD_DECLARATION = Pattern.compile(
            "^(?:(?:public|private|protected|static|final|synchronized|default|abstract)\\s++)++[\\w<>\\[\\],.?\\s]++\\([^)]*+\\)\\s*+(?:throws\\s++[\\w.,\\s]++)?\\{?$");
    private static final Pattern SIMPLE_FIELD_ASSIGN =
            Pattern.compile("^this\\.[A-Za-z_][A-Za-z0-9_]*\\s*=\\s*[^;]+;$");

    private ReuseScan() {
    }

    /**
     * 对比改动前后文本与同目录兄弟文件，返回本次新增的复制告警列表
     */
    static List<String> scan(String path, String before, String after, List<String> siblings) {
        List<String> beforeLines = ReuseTextSupport.meaningful(before);
        List<String> afterLines = ReuseTextSupport.meaningful(after);
        boolean[] added = ReuseTextSupport.addedMask(beforeLines, afterLines);
        List<String> out = new ArrayList<>();

        // 1. 按严重程度从高到低依次检测原样复制、换名复制与短重复（命中一项即停止同级块重复提示）
        String exact = copied(beforeLines, afterLines, added, siblings, WINDOW, false, 1);
        String renamed = exact == null ? copied(beforeLines, afterLines, added, siblings, WINDOW, true, 1) : null;
        String shortExact = exact == null && renamed == null
                ? copied(beforeLines, afterLines, added, siblings, SHORT_WINDOW, false, SHORT_TIMES) : null;
        String shortRenamed = exact == null && renamed == null && shortExact == null
                ? copied(beforeLines, afterLines, added, siblings, SHORT_WINDOW, true, SHORT_TIMES) : null;
        if (exact != null) {
            out.add(path + ": 有至少 " + WINDOW + " 行连续代码和已有实现逐字相同，属于原样复制（命中片段：" + exact + "）");
        } else if (renamed != null) {
            out.add(path + ": 有至少 " + WINDOW + " 行逻辑和已有实现只是名字不同，属于换名复制（命中片段：" + renamed + "）");
        } else if (shortExact != null) {
            out.add(path + ": 有 " + SHORT_WINDOW + " 行连续代码重复了至少 " + SHORT_TIMES + " 次，属于短重复（命中片段：" + shortExact + "）");
        } else if (shortRenamed != null) {
            out.add(path + ": 有 " + SHORT_WINDOW + " 行逻辑只是名字不同，而且重复了至少 " + SHORT_TIMES
                    + " 次（命中片段：" + shortRenamed + "）");
        }

        // 2. 补充检测单条非平凡语句的高频新增重复
        String line = repeatedLine(beforeLines, afterLines);
        if (line != null) {
            out.add(path + ": 语句 " + line + " 这次新增了至少 " + LINE_TIMES + " 次。先看能不能收成一处");
        }
        return List.copyOf(out);
    }

    static boolean trivial(String line) {
        return ReuseTextSupport.trivial(line);
    }

    static String skeleton(String line) {
        return ReuseTextSupport.skeleton(line);
    }

    static String maskStringLiterals(String line) {
        return ReuseTextSupport.maskStringLiterals(line);
    }

    /** 按指定窗口大小和比对模式（原文/骨架）查找本次新增引入的重复代码块，命中返回预览片段 */
    private static String copied(List<String> beforeLines, List<String> afterLines, boolean[] added,
            List<String> siblings, int window, boolean structural, int times) {
        // 1. 分别统计旧文件、新文件、含新增行的窗口以及兄弟文件组成的语料库出现次数
        Map<String, Integer> before = windows(beforeLines, structural, window);
        Map<String, String> samples = new HashMap<>();
        Map<String, Integer> after = countsOf(afterLines, null, structural, window, null);
        Map<String, Integer> fresh = countsOf(afterLines, added, structural, window, samples);
        Map<String, Integer> corpus = new HashMap<>(before);
        if (siblings != null) {
            for (String sibling : siblings) {
                add(corpus, windows(ReuseTextSupport.meaningful(sibling), structural, window));
            }
        }

        // 2. 只针对本次数量净增的窗口判定重复：长窗口撞已有实现或同文件出现两次即报，短窗口需累计达 times 次
        for (Map.Entry<String, Integer> entry : fresh.entrySet()) {
            String key = entry.getKey();
            int afterCount = after.getOrDefault(key, 0);
            int oldCount = before.getOrDefault(key, 0);
            int seen = corpus.getOrDefault(key, 0);
            if (afterCount <= oldCount) {
                continue;
            }
            if (times <= 1 && (seen > 0 || afterCount >= 2)) {
                return samples.getOrDefault(key, "");
            }
            int total = seen - oldCount + afterCount;
            if (times > 1 && total >= times) {
                return samples.getOrDefault(key, "");
            }
        }
        return null;
    }

    /** 找出本次新增出现次数达到 LINE_TIMES 且非平凡的单条重复语句 */
    private static String repeatedLine(List<String> beforeLines, List<String> afterLines) {
        // 1. 用改动前的有效行建多重集计数，抵消掉原本就存在的旧语句
        Map<String, Integer> existing = new HashMap<>();
        for (String line : beforeLines) {
            existing.merge(line, 1, Integer::sum);
        }
        Map<String, Integer> added = new HashMap<>();
        for (String line : afterLines) {
            int left = existing.getOrDefault(line, 0);
            if (left > 0) {
                existing.put(line, left - 1);
                continue;
            }
            if (!ReuseTextSupport.trivial(line)) {
                added.merge(line, 1, Integer::sum);
            }
        }

        // 2. 返回第一条新增频次达标的截断预览文本
        for (Map.Entry<String, Integer> entry : added.entrySet()) {
            if (entry.getValue() >= LINE_TIMES) {
                String text = entry.getKey();
                return text.length() > PREVIEW_CHARS ? text.substring(0, PREVIEW_CHARS) : text;
            }
        }
        return null;
    }

    private static Map<String, Integer> windows(List<String> lines, boolean structural, int window) {
        return countsOf(lines, null, structural, window, null);
    }

    /** 把右侧窗口频次表合并累加到左侧语料表 */
    private static void add(Map<String, Integer> into, Map<String, Integer> more) {
        for (Map.Entry<String, Integer> entry : more.entrySet()) {
            into.merge(entry.getKey(), entry.getValue(), Integer::sum);
        }
    }

    /** 滑动扫描互不重叠的连续代码窗口并统计键频次（按需过滤新增行数、逻辑行密度与最小文本长度） */
    private static Map<String, Integer> countsOf(List<String> lines, boolean[] added, boolean structural, int window,
            Map<String, String> samples) {
        Map<String, Integer> counts = new HashMap<>();
        if (lines.size() < window) {
            return counts;
        }
        Map<String, Integer> lastEnd = new HashMap<>();
        int minLogic = window >= WINDOW ? 3 : 2;
        int minKey = window >= WINDOW ? 40 : 24;
        int minAdded = window >= WINDOW ? 3 : 2;
        for (int i = 0; i + window <= lines.size(); i++) {
            if (allTrivial(lines, i, window)) {
                continue;
            }
            if (added != null && addedInWindow(added, i, window) < minAdded) {
                continue;
            }
            if (structural && logic(lines, i, window) < minLogic) {
                continue;
            }
            String key = key(lines, i, structural, window);
            if (key.length() < minKey) {
                continue;
            }
            // 同文件内仅统计互不重叠窗口，避免连续早返回守卫链因滑动窗口重叠自匹配误报换名复制
            if (i < lastEnd.getOrDefault(key, 0)) {
                continue;
            }
            lastEnd.put(key, i + window);
            counts.merge(key, 1, Integer::sum);
            if (samples != null) {
                samples.putIfAbsent(key, preview(lines, i, window));
            }
        }
        return counts;
    }

    /** 统计当前窗口内被标记为本次新增的行数 */
    private static int addedInWindow(boolean[] added, int start, int window) {
        int count = 0;
        for (int i = start; i < start + window; i++) {
            if (added[i]) {
                count++;
            }
        }
        return count;
    }

    /** 挑出窗口里第一条有意义的代码行做截断预览，便于模型定位重复点 */
    private static String preview(List<String> lines, int start, int window) {
        for (int i = start; i < start + window; i++) {
            String text = lines.get(i).strip();
            if (!ReuseTextSupport.trivial(text)) {
                return text.length() > PREVIEW_CHARS ? text.substring(0, PREVIEW_CHARS) + "…" : text;
            }
        }
        String first = lines.get(start).strip();
        return first.length() > PREVIEW_CHARS ? first.substring(0, PREVIEW_CHARS) + "…" : first;
    }

    /** 判断窗口内是否全由花括号或平凡 return 等样板行构成 */
    private static boolean allTrivial(List<String> lines, int start, int window) {
        for (int i = start; i < start + window; i++) {
            if (!ReuseTextSupport.trivial(lines.get(i))) {
                return false;
            }
        }
        return true;
    }

    /** 统计窗口内真正包含控制流或函数调用的业务语句行，排除纯方法签名和简单 this.x 赋值 */
    private static int logic(List<String> lines, int start, int window) {
        int count = 0;
        // 只有带调用或分支循环的语句才算逻辑行，防止数据类构造器/getter 被换名复制误报
        for (int i = start; i < start + window; i++) {
            String line = lines.get(i).strip();
            if (ReuseTextSupport.trivial(line) || METHOD_DECLARATION.matcher(line).matches()
                    || SIMPLE_FIELD_ASSIGN.matcher(line).matches()) {
                continue;
            }
            if (line.contains("(") || line.contains(" if ") || line.startsWith("if ") || line.contains(" for ")
                    || line.startsWith("for ") || line.contains("return ") || line.contains("while ")
                    || line.startsWith("while ")) {
                count++;
            }
        }
        return count;
    }

    /** 把窗口内各行拼成比对键（结构模式取脱敏骨架，原样模式取去首尾空白原行） */
    private static String key(List<String> lines, int start, boolean structural, int window) {
        StringBuilder out = new StringBuilder();
        for (int i = start; i < start + window; i++) {
            String line = lines.get(i);
            out.append(structural ? ReuseTextSupport.skeleton(line) : line.strip()).append('\n');
        }
        return out.toString();
    }
}
