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

    private static String copied(List<String> beforeLines, List<String> afterLines, boolean[] added,
            List<String> siblings, int window, boolean structural, int times) {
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

    private static String repeatedLine(List<String> beforeLines, List<String> afterLines) {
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

    private static void add(Map<String, Integer> into, Map<String, Integer> more) {
        for (Map.Entry<String, Integer> entry : more.entrySet()) {
            into.merge(entry.getKey(), entry.getValue(), Integer::sum);
        }
    }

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

    private static int addedInWindow(boolean[] added, int start, int window) {
        int count = 0;
        for (int i = start; i < start + window; i++) {
            if (added[i]) {
                count++;
            }
        }
        return count;
    }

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

    private static boolean allTrivial(List<String> lines, int start, int window) {
        for (int i = start; i < start + window; i++) {
            if (!ReuseTextSupport.trivial(lines.get(i))) {
                return false;
            }
        }
        return true;
    }

    private static int logic(List<String> lines, int start, int window) {
        int count = 0;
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

    private static String key(List<String> lines, int start, boolean structural, int window) {
        StringBuilder out = new StringBuilder();
        for (int i = start; i < start + window; i++) {
            String line = lines.get(i);
            out.append(structural ? ReuseTextSupport.skeleton(line) : line.strip()).append('\n');
        }
        return out.toString();
    }
}
