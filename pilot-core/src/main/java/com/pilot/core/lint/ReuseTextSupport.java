package com.pilot.core.lint;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 复制扫描辅助文本工具：负责有效代码行抽取、LCS 增量行掩码计算、平凡行过滤与结构骨架脱敏
 */
final class ReuseTextSupport {

    private static final long MAX_LCS_CELLS = 2_000_000L; // 超过该网格规模时退化为多重集计数差集
    private static final Pattern NUMBER = Pattern.compile("(?<![\\w.])-?\\d+(?:\\.\\d+)?(?![\\w.])"); // 数值字面量
    private static final Pattern IDENT = Pattern.compile("\\b[A-Za-z_][A-Za-z0-9_]*\\b"); // 标识符
    private static final Pattern TRIVIAL_RETURN =
            Pattern.compile("return(?:\\s+(?:0|1|-1|null|true|false|this|\"\"|''))?;?"); // 平凡返回语句
    private static final Pattern WHITESPACE_RUN = Pattern.compile("\\s+"); // 连续空白归一
    private static final Set<String> KEEP = Set.of(
            "if", "else", "for", "while", "return", "new", "null", "true", "false",
            "try", "catch", "throw", "switch", "case", "break", "continue", "function",
            "public", "private", "protected", "static", "class", "void", "const", "let", "var", "echo"); // 骨架归一时保留的语言控制关键字

    private ReuseTextSupport() {
    }

    /**
     * 过滤空行、注释、导入与注解，仅保留参与重复度比对的有效代码行
     */
    static List<String> meaningful(String text) {
        List<String> lines = new ArrayList<>();
        if (text == null || text.isEmpty()) {
            return lines;
        }
        // 按行剥掉空白与注释/导包/注解头，只留真正参与重复度统计的语句行
        for (String raw : text.split("\\R")) {
            String line = raw.strip();
            if (line.isEmpty() || line.startsWith("//") || line.startsWith("#") || line.startsWith("*")
                    || line.startsWith("/*") || line.startsWith("import ") || line.startsWith("package ")
                    || line.startsWith("namespace ") || line.startsWith("use ") || line.startsWith("@")) {
                continue;
            }
            lines.add(line);
        }
        return lines;
    }

    /**
     * 判断是否为纯花括号、控制流关键字或平凡 return 等不计入重复告警的行
     */
    static boolean trivial(String line) {
        String text = line.strip();
        return text.equals("{") || text.equals("}") || text.equals(");") || text.equals(";") || text.equals("try {")
                || text.equals("else {") || text.equals("} else {") || text.equals("finally {")
                || text.equals("} finally {") || text.equals("break;") || text.equals("continue;")
                || TRIVIAL_RETURN.matcher(text).matches();
    }

    /**
     * 标记 after 相对 before 真正新增或改写的行，避免向既有相似方法插入 1~2 行守卫时误报换名复制
     */
    static boolean[] addedMask(List<String> before, List<String> after) {
        boolean[] mask = new boolean[after.size()];
        if (before.isEmpty()) {
            Arrays.fill(mask, true);
            return mask;
        }

        // 1. 裁剪相同前后缀，缩小差异比对窗口
        int prefix = 0;
        int limit = Math.min(before.size(), after.size());
        while (prefix < limit && before.get(prefix).equals(after.get(prefix))) {
            prefix++;
        }
        int bEnd = before.size();
        int aEnd = after.size();
        while (bEnd > prefix && aEnd > prefix && before.get(bEnd - 1).equals(after.get(aEnd - 1))) {
            bEnd--;
            aEnd--;
        }

        // 2. 小规模走精确 LCS 差异标记，超大规模退化为计数差集以控内存
        int m = bEnd - prefix;
        int n = aEnd - prefix;
        if (n <= 0) {
            return mask;
        }
        if (m <= 0) {
            Arrays.fill(mask, prefix, aEnd, true);
            return mask;
        }
        if ((long) m * n > MAX_LCS_CELLS) {
            markExcess(before, after, prefix, bEnd, aEnd, mask);
            return mask;
        }
        markLcsDiff(before, after, prefix, m, n, mask);
        return mask;
    }

    /**
     * 将单行代码归一为结构骨架：脱敏字符串与数字，并将非关键字标识符统一替换为 v
     */
    static String skeleton(String line) {
        String masked = maskStringLiterals(line);
        masked = NUMBER.matcher(masked).replaceAll("0");
        Matcher id = IDENT.matcher(masked);
        StringBuilder out = new StringBuilder();
        while (id.find()) {
            String token = id.group();
            id.appendReplacement(out, KEEP.contains(token) ? token : "v");
        }
        id.appendTail(out);
        return WHITESPACE_RUN.matcher(out.toString()).replaceAll(" ").strip();
    }

    /**
     * 线性脱敏单/双引号字符串字面量，避免超长字符串触发正则回溯栈溢出
     */
    static String maskStringLiterals(String line) {
        int len = line.length();
        StringBuilder out = new StringBuilder(len);
        int i = 0;
        // 遇到完整闭合的单/双引号串就替换成空串 ""，未闭合的裸引号原样保留
        while (i < len) {
            char c = line.charAt(i);
            if (c != '"' && c != '\'') {
                out.append(c);
                i++;
                continue;
            }
            int end = findClosingQuoteEnd(line, i, c);
            if (end >= 0) {
                out.append("\"\"");
                i = end;
            } else {
                out.append(c);
                i++;
            }
        }
        return out.toString();
    }

    /** 从起始引号后线性扫描匹配的闭合引号下标（含反斜杠转义跳过），未闭合返回 -1 */
    private static int findClosingQuoteEnd(String line, int openIndex, char quote) {
        int len = line.length();
        int j = openIndex + 1;
        // 碰到反斜杠跳过其后一个字符，防止把转义引号误当成字符串结尾
        while (j < len) {
            char ch = line.charAt(j);
            if (ch == '\\') {
                j += (j + 1 < len) ? 2 : 1;
            } else if (ch == quote) {
                return j + 1;
            } else {
                j++;
            }
        }
        return -1;
    }

    /** 用动态规划求中间差异段的最长公共子序列，把 after 中未落入 LCS 的行标为新增 */
    private static void markLcsDiff(List<String> before, List<String> after, int offset, int m, int n, boolean[] mask) {
        // 1. 自底向上填后缀 LCS 长度表
        int[][] dp = new int[m + 1][n + 1];
        for (int i = m - 1; i >= 0; i--) {
            String left = before.get(offset + i);
            for (int j = n - 1; j >= 0; j--) {
                dp[i][j] = left.equals(after.get(offset + j))
                        ? dp[i + 1][j + 1] + 1 : Math.max(dp[i + 1][j], dp[i][j + 1]);
            }
        }

        // 2. 沿表正向回溯：相同行双双前进，否则优先推进旧行，落在 after 侧多出来的行标为新增
        int i = 0;
        int j = 0;
        while (i < m && j < n) {
            if (before.get(offset + i).equals(after.get(offset + j))) {
                i++;
                j++;
            } else if (dp[i + 1][j] >= dp[i][j + 1]) {
                i++;
            } else {
                mask[offset + j] = true;
                j++;
            }
        }
        while (j < n) {
            mask[offset + j] = true;
            j++;
        }
    }

    /** 超大文件退化分支：按多重集频次抵消旧行，仅把净多出来的行标为新增以控内存 */
    private static void markExcess(List<String> before, List<String> after, int offset, int bEnd, int aEnd,
            boolean[] mask) {
        // 先统计改动前中间段每行出现次数，再扫描改动后逐次抵消，余额归零后的即标为新增
        Map<String, Integer> remaining = new HashMap<>();
        for (int i = offset; i < bEnd; i++) {
            remaining.merge(before.get(i), 1, Integer::sum);
        }
        for (int j = offset; j < aEnd; j++) {
            String line = after.get(j);
            int left = remaining.getOrDefault(line, 0);
            if (left > 0) {
                remaining.put(line, left - 1);
            } else {
                mask[j] = true;
            }
        }
    }
}
