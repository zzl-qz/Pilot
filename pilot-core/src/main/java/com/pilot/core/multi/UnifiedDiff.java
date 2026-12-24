package com.pilot.core.multi;

import com.github.difflib.DiffUtils;
import com.github.difflib.algorithm.DiffAlgorithmListener;
import com.github.difflib.algorithm.myers.MyersDiff;
import com.github.difflib.patch.AbstractDelta;
import com.github.difflib.patch.DeltaType;
import com.pilot.core.nativebridge.PilotNativeGit;
import com.pilot.kit.util.Checks;
import lombok.Getter;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 最小 unified diff 生成与解析工具：输出与 git apply / patch -p1 兼容的补丁文本
 * <p>
 * 优先走原生 imara-diff 桥接；未启用原生库时回退至行级 LCS / Myers 编辑脚本，
 * 供人工审阅、合并预检与快照对比共用同一份变更文本。
 */
public final class UnifiedDiff {

    private static final int CONTEXT = 3; // hunk 上下文行数（与 git 默认一致）
    private static final long MAX_CELLS = 4_000_000L; // LCS 动态规划最大格子数，超出改用 Myers 搜索
    private static final int MAX_EDIT_DISTANCE = 512; // Myers 搜索路径上限，避免大面积改写耗尽内存
    private static final Pattern HUNK_HEADER =
            Pattern.compile("^@@ -(\\d+)(?:,(\\d+))? \\+(\\d+)(?:,(\\d+))? @@.*"); // hunk 行号范围头匹配

    private UnifiedDiff() {
    }

    /**
     * 行级编辑脚本操作项
     */
    @Getter
    static class Op {
        private final char type; // 操作类型：' ' 上下文 / '-' 删除 / '+' 新增
        private final String line; // 行内容（不含换行符）

        Op(char type, String line) {
            this.type = type;
            this.line = line;
        }
    }

    /**
     * 生成完整 unified diff；oldText 为 null 表示新增文件，内容无变化时返回空串
     */
    public static String create(String path, String oldText, String newText) {
        String target = normalize(path);
        String after = newText == null ? "" : newText;
        if (oldText == null) {
            return newFile(target, after);
        }
        if (oldText.equals(after)) {
            return "";
        }

        // 1. 优先尝试原生 diff 实现以获得更优的大文件性能与分块效果
        var nativeDiff = PilotNativeGit.unifiedDiff(target, oldText, after, CONTEXT);
        if (nativeDiff.isPresent()) {
            return nativeDiff.get().diff();
        }

        // 2. 纯 Java 回退：生成编辑脚本并拼装 git 兼容补丁头与 hunk 正文
        List<Op> ops = script(split(oldText), split(after));
        String body = hunks(ops);
        if (body.isEmpty()) {
            return "";
        }
        StringBuilder out = new StringBuilder();
        out.append("diff --git a/").append(target).append(" b/").append(target).append('\n');
        out.append("--- a/").append(target).append('\n');
        out.append("+++ b/").append(target).append('\n');
        out.append(body);
        return out.toString();
    }

    /**
     * 生成删除整个文件的补丁，区别于将已有文件清空
     */
    public static String deleteFile(String path, String oldText) {
        String target = normalize(path);
        List<String> lines = split(oldText);

        // 先写标准 git 删除文件头，空文件删完直接返回不附多余 hunk
        StringBuilder out = new StringBuilder();
        out.append("diff --git a/").append(target).append(" b/").append(target).append('\n');
        out.append("deleted file mode 100644\n");
        out.append("--- a/").append(target).append("\n+++ /dev/null\n");
        if (lines.isEmpty()) return out.toString();
        out.append("@@ -1,").append(lines.size()).append(" +0,0 @@\n");
        for (String line : lines) {
            out.append('-').append(line).append('\n');
        }
        if (!oldText.endsWith("\n") && !oldText.endsWith("\r")) {
            out.append("\\ No newline at end of file\n");
        }
        return out.toString();
    }

    /**
     * 判断补丁是否为空（新增文件补丁视为非空）
     */
    public static boolean isEmpty(String diff) {
        return diff == null || diff.isBlank();
    }

    /**
     * 从 diff 中提取被改动的旧文件 1-based 闭区间列表，用于合并冲突预检
     * <p>
     * 纯插入返回单点区间 [point, point]；无法解析出具体区间时兜底覆盖全文件，宁可多报冲突也不漏报。
     */
    public static List<int[]> oldRanges(String diff) {
        List<int[]> ranges = new ArrayList<>();
        if (diff == null || diff.isBlank()) {
            return ranges;
        }
        int cursor = 0;
        int first = -1;
        int last = -1;
        boolean inHunk = false;

        // 逐行扫描各 hunk：空格和删行推进旧行号游标，纯插入把锚点钉在紧邻旧行上
        for (String line : diff.split("\n", -1)) {
            if (line.startsWith("@@")) {
                flush(ranges, first, last);
                first = -1;
                last = -1;
                Matcher matcher = HUNK_HEADER.matcher(line);
                cursor = matcher.find() ? Integer.parseInt(matcher.group(1)) : 1;
                inHunk = true;
                continue;
            }
            if (!inHunk || line.isEmpty()) {
                continue;
            }
            char mark = line.charAt(0);
            if (mark == ' ') {
                cursor++;
            } else if (mark == '-') {
                first = first < 0 ? cursor : first;
                last = cursor;
                cursor++;
            } else if (mark == '+') {
                int point = Math.max(1, cursor - (first < 0 ? 1 : 0));
                first = first < 0 ? point : first;
                last = Math.max(last, first);
            }
        }
        flush(ranges, first, last);
        if (ranges.isEmpty()) {
            ranges.add(new int[] {1, Integer.MAX_VALUE});
        }
        return ranges;
    }

    /**
     * 统计补丁内的新增与删除行数，返回 [added, removed]
     */
    public static int[] countChanges(String diff) {
        int added = 0;
        int removed = 0;
        if (diff == null || diff.isBlank()) {
            return new int[] {0, 0};
        }

        // 只数 @@ 正文里的 +/- 行，遇到新文件 diff --git 头立刻退出 hunk 防把 ---/+++ 文件头误算进去
        boolean inHunk = false;
        for (String line : diff.split("\n", -1)) {
            if (line.startsWith("diff --git ")) {
                inHunk = false;
                continue;
            }
            if (line.startsWith("@@")) {
                inHunk = true;
                continue;
            }
            if (!inHunk || line.isEmpty()) {
                continue;
            }
            if (line.charAt(0) == '+') {
                added++;
            } else if (line.charAt(0) == '-') {
                removed++;
            }
        }
        return new int[] {added, removed};
    }

    // 把当前收拢好的有效行号闭区间写入结果表
    private static void flush(List<int[]> ranges, int first, int last) {
        if (first > 0 && last >= first) {
            ranges.add(new int[] {first, last});
        }
    }

    // 构造新增文件的 git 补丁（--- /dev/null -> +++ b/path）
    private static String newFile(String path, String text) {
        List<String> lines = split(text);
        StringBuilder out = new StringBuilder();
        out.append("diff --git a/").append(path).append(" b/").append(path).append('\n');
        out.append("new file mode 100644\n");
        out.append("--- /dev/null\n");
        out.append("+++ b/").append(path).append('\n');
        out.append("@@ -0,0 +1,").append(lines.size()).append(" @@\n");
        for (String line : lines) {
            out.append('+').append(line).append('\n');
        }
        return out.toString();
    }

    /**
     * 按上下文窗口合并相邻改动并逐块输出 hunk
     */
    private static String hunks(List<Op> ops) {
        // 先标出全部改动操作的位置，没有改动直接返回空串
        List<Integer> changes = new ArrayList<>();
        for (int i = 0; i < ops.size(); i++) {
            if (ops.get(i).getType() != ' ') {
                changes.add(i);
            }
        }
        if (changes.isEmpty()) {
            return "";
        }

        // 把间距不超过 2*CONTEXT 的相邻改动归并到同一个 hunk，并同步推进旧/新起始行号
        StringBuilder out = new StringBuilder();
        int line = 0;
        int oldStart = 1;
        int newStart = 1;
        int index = 0;
        while (index < changes.size()) {
            int from = Math.max(0, changes.get(index) - CONTEXT);
            int lastChange = changes.get(index);
            int cursor = index;
            while (cursor + 1 < changes.size() && changes.get(cursor + 1) - lastChange <= CONTEXT * 2) {
                cursor++;
                lastChange = changes.get(cursor);
            }
            int to = Math.min(ops.size(), lastChange + CONTEXT + 1);
            while (line < from) {
                char type = ops.get(line++).getType();
                oldStart += type == '+' ? 0 : 1;
                newStart += type == '-' ? 0 : 1;
            }
            out.append(hunk(ops, from, to, oldStart, newStart));
            index = cursor + 1;
        }
        return out.toString();
    }

    // 渲染单个 hunk 块及其 @@ -oldStart,oldCount +newStart,newCount @@ 行号头
    private static String hunk(List<Op> ops, int from, int to, int oldStart, int newStart) {
        int oldCount = 0;
        int newCount = 0;
        StringBuilder body = new StringBuilder();

        // 统计旧文件覆盖行数（空格+删行）和新文件覆盖行数（空格+增行）
        for (int i = from; i < to; i++) {
            Op op = ops.get(i);
            body.append(op.getType()).append(op.getLine()).append('\n');
            if (op.getType() != '+') {
                oldCount++;
            }
            if (op.getType() != '-') {
                newCount++;
            }
        }
        return "@@ -" + oldStart + "," + oldCount + " +" + newStart + "," + newCount + " @@\n" + body;
    }

    /**
     * 生成行级编辑脚本：先剥离公共前后缀，中间段按规模选择 LCS、受限 Myers 或整段替换
     */
    static List<Op> script(List<String> before, List<String> after) {
        List<Op> ops = new ArrayList<>();

        // 1. 剥离公共前后缀，缩小核心比对区间
        int prefix = 0;
        int maxPrefix = Math.min(before.size(), after.size());
        while (prefix < maxPrefix && before.get(prefix).equals(after.get(prefix))) {
            prefix++;
        }
        int suffix = 0;
        int maxSuffix = Math.min(before.size(), after.size()) - prefix;
        while (suffix < maxSuffix
                && before.get(before.size() - 1 - suffix).equals(after.get(after.size() - 1 - suffix))) {
            suffix++;
        }

        // 2. 输出公共前缀、中间差异脚本与公共后缀
        for (int i = 0; i < prefix; i++) {
            ops.add(new Op(' ', before.get(i)));
        }
        List<String> left = before.subList(prefix, before.size() - suffix);
        List<String> right = after.subList(prefix, after.size() - suffix);
        if (left.isEmpty() || right.isEmpty()) {
            appendReplacement(ops, left, right);
        } else if ((long) left.size() * right.size() > MAX_CELLS) {
            appendLargeDiff(ops, left, right);
        } else {
            ops.addAll(lcsOps(left, right));
        }
        for (int i = before.size() - suffix; i < before.size(); i++) {
            ops.add(new Op(' ', before.get(i)));
        }
        return ops;
    }

    // 超出 LCS 格子上限的大文件差异：在受限编辑距离内试跑 Myers，超限退回整段替换
    private static void appendLargeDiff(List<Op> ops, List<String> left, List<String> right) {
        // Myers 的搜索成本随总行数和编辑距离增长，按输入规模动态收紧搜索深度
        int limit = (int) Math.min(MAX_EDIT_DISTANCE, MAX_CELLS / ((long) left.size() + right.size()));
        if (limit < 2 || Math.abs(left.size() - right.size()) > limit || !tryAppendMyersDiff(ops, left, right, limit)) {
            appendReplacement(ops, left, right);
        }
    }

    // 试跑带编辑距离上限的 Myers diff，超限时由监听器抛受检内部异常及时熔断
    private static boolean tryAppendMyersDiff(List<Op> ops, List<String> left, List<String> right, int limit) {
        try {
            var patch = DiffUtils.diff(left, right, new MyersDiff<>(), new EditDistanceLimit(limit), true);
            patch.getDeltas().forEach(delta -> appendDelta(ops, delta));
            return true;
        } catch (EditDistanceExceeded ignored) {
            // 大面积改写超过搜索上限，回退为整段替换展示
            return false;
        }
    }

    private static void appendDelta(List<Op> ops, AbstractDelta<String> delta) {
        if (delta.getType() == DeltaType.EQUAL) {
            delta.getSource().getLines().forEach(line -> ops.add(new Op(' ', line)));
            return;
        }
        delta.getSource().getLines().forEach(line -> ops.add(new Op('-', line)));
        delta.getTarget().getLines().forEach(line -> ops.add(new Op('+', line)));
    }

    private static void appendReplacement(List<Op> ops, List<String> left, List<String> right) {
        left.forEach(line -> ops.add(new Op('-', line)));
        right.forEach(line -> ops.add(new Op('+', line)));
    }

    // 标准倒推 LCS 动态规划：先填公共子序列长度表，再正向回溯产出最简删除/新增序列
    private static List<Op> lcsOps(List<String> left, List<String> right) {
        // 1. 从右下角倒推填满 LCS 长度表
        int n = left.size();
        int m = right.size();
        int[][] table = new int[n + 1][m + 1];
        for (int i = n - 1; i >= 0; i--) {
            for (int j = m - 1; j >= 0; j--) {
                table[i][j] = left.get(i).equals(right.get(j))
                        ? table[i + 1][j + 1] + 1
                        : Math.max(table[i + 1][j], table[i][j + 1]);
            }
        }

        // 2. 从左上角回溯：相等行保留上下文，不相等时优先走较长分支（平手时先出删除再出新增）
        List<Op> ops = new ArrayList<>(n + m);
        int i = 0;
        int j = 0;
        while (i < n && j < m) {
            if (left.get(i).equals(right.get(j))) {
                ops.add(new Op(' ', left.get(i)));
                i++;
                j++;
            } else if (table[i + 1][j] >= table[i][j + 1]) {
                ops.add(new Op('-', left.get(i)));
                i++;
            } else {
                ops.add(new Op('+', right.get(j)));
                j++;
            }
        }
        while (i < n) {
            ops.add(new Op('-', left.get(i++)));
        }
        while (j < m) {
            ops.add(new Op('+', right.get(j++)));
        }
        return ops;
    }

    /**
     * 按行切分文本：统一换行符为 LF，末尾换行不产生虚假空行
     */
    private static List<String> split(String text) {
        String normalized = text == null ? "" : text.replace("\r\n", "\n").replace('\r', '\n');
        if (normalized.isEmpty()) {
            return List.of();
        }
        List<String> lines = new ArrayList<>(List.of(normalized.split("\n", -1)));
        if (!lines.isEmpty() && lines.getLast().isEmpty()) {
            lines.removeLast();
        }
        return lines;
    }

    // 把路径统一成 git 风格的相对正斜杠形式，去掉开头的 ./ 和 /
    private static String normalize(String path) {
        String value = path == null ? "" : path.replace('\\', '/').strip();
        while (value.startsWith("./")) {
            value = value.substring(2);
        }
        while (value.startsWith("/")) {
            value = value.substring(1);
        }
        return value;
    }

    private static class EditDistanceLimit implements DiffAlgorithmListener {

        private final int limit; // 允许的最大编辑距离

        private EditDistanceLimit(int limit) {
            this.limit = limit;
        }

        @Override
        public void diffStart() {
        }

        @Override
        public void diffStep(int distance, int max) {
            Checks.isTrue(distance <= limit, EditDistanceExceeded::new);
        }

        @Override
        public void diffEnd() {
        }
    }

    private static class EditDistanceExceeded extends RuntimeException {
    }
}
