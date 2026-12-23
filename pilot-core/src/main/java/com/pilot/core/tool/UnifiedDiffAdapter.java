package com.pilot.core.tool;

import com.pilot.kit.util.Copies;
import lombok.Getter;

import java.util.ArrayList;
import java.util.List;

/**
 * 通用补丁格式归一化：剥离外层 Markdown 代码围栏，并将标准 Git / Unified Diff
 * 无损转换为 Codex V4A 补丁格式，全过程采用线性扫描（零正则回溯），已在 V4A 格式下的输入原样透传
 */
public final class UnifiedDiffAdapter {

    private static final String BEGIN_PATCH = "*** Begin Patch"; // V4A 补丁起止标记（开始）
    private static final String END_PATCH = "*** End Patch"; // V4A 补丁起止标记（结束）
    private static final String DEV_NULL = "/dev/null"; // Unified Diff 新增/删除占位路径

    private UnifiedDiffAdapter() {
    }

    /**
     * 解析出的 Unified Diff hunk 新旧行数计数
     */
    @Getter
    private static class HunkCounts {
        private final int oldCount; // 旧文件参与行数（上下文 + 删除）
        private final int newCount; // 新文件参与行数（上下文 + 新增）

        HunkCounts(int oldCount, int newCount) {
            this.oldCount = oldCount;
            this.newCount = newCount;
        }
    }

    /**
     * 单个范围段（L[,N]）的解析结果
     */
    @Getter
    private static class HunkSpan {
        private final int count; // 当前段覆盖行数
        private final int nextIndex; // 解析结束后的下一个字符位置

        HunkSpan(int count, int nextIndex) {
            this.count = count;
            this.nextIndex = nextIndex;
        }
    }

    /**
     * 归一化补丁文本：剥离代码围栏、补齐裸 V4A 起止标记，或将 Unified/Git Diff 转为 V4A 补丁
     */
    public static String normalize(String rawPatch) {
        if (rawPatch == null) {
            return "";
        }
        String stripped = stripOuterCodeFence(rawPatch.replace("\r\n", "\n").replace('\r', '\n'));
        List<String> lines = stripped.lines().toList();
        int first = firstNonBlank(lines);
        if (first < 0) {
            return stripped;
        }

        // 1. 完整 V4A 原样透传，裸 V4A 自动补齐 Begin/End 包装
        String head = lines.get(first).strip();
        if (BEGIN_PATCH.equals(head)) {
            return stripped;
        }
        if (startsWithBareV4aHeader(head)) {
            return wrapBareV4a(lines, first);
        }

        // 2. 标准 Unified / Git Diff 转换为 V4A 格式，非 diff 文本原样交由下游报错
        if (!looksLikeUnifiedDiff(lines, first)) {
            return stripped;
        }
        return translateUnifiedToV4a(lines, first);
    }

    private static boolean startsWithBareV4aHeader(String head) {
        return head.startsWith("*** Update File: ")
                || head.startsWith("*** Add File: ")
                || head.startsWith("*** Delete File: ");
    }

    private static String wrapBareV4a(List<String> lines, int first) {
        int last = lastNonBlank(lines);
        boolean hasEnd = last >= first && END_PATCH.equals(lines.get(last).strip());
        List<String> out = new ArrayList<>(lines.size() - first + 2);
        out.add(BEGIN_PATCH);
        out.addAll(lines.subList(first, last + 1));
        if (!hasEnd) {
            out.add(END_PATCH);
        }
        return String.join("\n", out);
    }

    private static String stripOuterCodeFence(String text) {
        List<String> lines = text.lines().toList();
        int start = firstNonBlank(lines);
        int end = lastNonBlank(lines);
        if (start < 0 || end <= start) {
            return text;
        }
        String firstLine = lines.get(start).strip();
        String lastLine = lines.get(end).strip();
        if (firstLine.startsWith("```") && "```".equals(lastLine)) {
            return String.join("\n", lines.subList(start + 1, end));
        }
        return text;
    }

    private static boolean looksLikeUnifiedDiff(List<String> lines, int start) {
        String first = lines.get(start);
        if (first.startsWith("diff --git ")) {
            return true;
        }
        if (first.startsWith("--- ") && looksLikeDiffFilePath(first.substring(4))) {
            for (int i = start + 1; i < Math.min(lines.size(), start + 4); i++) {
                String candidate = lines.get(i);
                if (candidate.startsWith("+++ ") && looksLikeDiffFilePath(candidate.substring(4))) {
                    return true;
                }
            }
        }
        return false;
    }

    private static String translateUnifiedToV4a(List<String> lines, int start) {
        List<String> out = new ArrayList<>();
        out.add(BEGIN_PATCH);
        int i = start;
        while (i < lines.size()) {
            String line = lines.get(i);
            if (line.isBlank() || isIgnoredMetaLine(line)) {
                i++;
                continue;
            }
            if (line.startsWith("diff --git ")) {
                i = parseFileSection(lines, i + 1, out);
                continue;
            }
            if (line.startsWith("--- ")) {
                i = parseFileSection(lines, i, out);
                continue;
            }
            i++;
        }
        out.add(END_PATCH);
        return String.join("\n", out);
    }

    private static int parseFileSection(List<String> lines, int start, List<String> out) {
        // 1. 扫描文件头元信息（rename / --- / +++），遇到 @@ 或下一文件头停止
        int i = start;
        String oldPath = null;
        String newPath = null;
        String renameFrom = null;
        String renameTo = null;
        while (i < lines.size()) {
            String line = lines.get(i);
            if (line.startsWith("diff --git ") || line.startsWith("@@")) {
                break;
            }
            if (line.startsWith("rename from ")) {
                renameFrom = line.substring("rename from ".length()).strip();
            } else if (line.startsWith("rename to ")) {
                renameTo = line.substring("rename to ".length()).strip();
            } else if (line.startsWith("--- ")) {
                oldPath = parseDiffPath(line.substring(4));
            } else if (line.startsWith("+++ ")) {
                newPath = parseDiffPath(line.substring(4));
            }
            i++;
        }

        // 2. 判定新增、删除或更新（含重命名）并消费对应正文
        boolean isAdd = isDevNull(oldPath) && !isDevNull(newPath);
        boolean isDelete = !isDevNull(oldPath) && isDevNull(newPath);
        if (isAdd) {
            out.add("*** Add File: " + newPath);
            return consumeAddBody(lines, i, out);
        }
        if (isDelete) {
            out.add("*** Delete File: " + oldPath);
            return skipUntilNextFile(lines, i);
        }

        String targetOld = !isDevNull(oldPath) ? oldPath : renameFrom;
        String targetNew = !isDevNull(newPath) ? newPath : renameTo;
        if (targetOld == null || targetOld.isBlank()) {
            return skipUntilNextFile(lines, i);
        }
        out.add("*** Update File: " + targetOld);
        if (targetNew != null && !targetNew.isBlank() && !targetNew.equals(targetOld)) {
            out.add("*** Move to: " + targetNew);
        }
        return consumeUpdateHunks(lines, i, out);
    }

    private static int consumeAddBody(List<String> lines, int start, List<String> out) {
        int i = start;
        int newRemaining = 0;
        while (i < lines.size()) {
            String line = lines.get(i);
            if (isNextFileBoundary(lines, i, newRemaining > 0)) {
                break;
            }
            if (line.startsWith("@@")) {
                HunkCounts counts = parseUnifiedHunkCounts(line);
                newRemaining = counts != null ? counts.getNewCount() : 0;
                i++;
                continue;
            }
            if (line.startsWith("\\ No newline")) {
                i++;
                continue;
            }
            if (line.startsWith("+")) {
                out.add(line);
                if (newRemaining > 0) {
                    newRemaining--;
                }
            }
            i++;
        }
        return i;
    }

    private static int consumeUpdateHunks(List<String> lines, int start, List<String> out) {
        int i = start;
        int oldRemaining = 0;
        int newRemaining = 0;
        while (i < lines.size()) {
            String line = lines.get(i);
            if (isNextFileBoundary(lines, i, oldRemaining > 0 || newRemaining > 0)) {
                break;
            }
            if (line.startsWith("\\ No newline")) {
                i++;
                continue;
            }
            if (line.startsWith("@@")) {
                HunkCounts counts = parseUnifiedHunkCounts(line);
                oldRemaining = counts != null ? counts.getOldCount() : 0;
                newRemaining = counts != null ? counts.getNewCount() : 0;
                out.add(line);
            } else if (line.startsWith(" ") || line.isEmpty()) {
                out.add(line.isEmpty() ? " " : line);
                if (oldRemaining > 0) {
                    oldRemaining--;
                }
                if (newRemaining > 0) {
                    newRemaining--;
                }
            } else if (line.startsWith("-")) {
                out.add(line);
                if (oldRemaining > 0) {
                    oldRemaining--;
                }
            } else if (line.startsWith("+")) {
                out.add(line);
                if (newRemaining > 0) {
                    newRemaining--;
                }
            }
            i++;
        }
        return i;
    }

    private static int skipUntilNextFile(List<String> lines, int start) {
        int i = start;
        while (i < lines.size() && !isNextFileBoundary(lines, i, false)) {
            i++;
        }
        return i;
    }

    private static boolean isNextFileBoundary(List<String> lines, int index, boolean inActiveHunk) {
        String line = lines.get(index);
        if (line.startsWith("diff --git ")) {
            return true;
        }
        // 处于活跃 hunk 内部时，不把正文里的 --- / +++ 误判为新文件头（如 Markdown/YAML frontmatter）
        if (inActiveHunk || !line.startsWith("--- ") || index + 1 >= lines.size()) {
            return false;
        }
        String next = lines.get(index + 1);
        return next.startsWith("+++ ")
                && looksLikeDiffFilePath(line.substring(4))
                && looksLikeDiffFilePath(next.substring(4));
    }

    /**
     * 线性解析统一差异 hunk 行数（@@ -L[,N] +L[,N] @@），用于跟踪活跃 hunk 剩余行数
     */
    private static HunkCounts parseUnifiedHunkCounts(String line) {
        if (!line.startsWith("@@")) {
            return null;
        }
        int len = line.length();
        int pos = skipSpaces(line, 2);
        if (pos >= len || line.charAt(pos) != '-') {
            return null;
        }
        HunkSpan oldSpan = parseHunkSpan(line, pos + 1);
        if (oldSpan == null) {
            return null;
        }
        pos = skipSpaces(line, oldSpan.getNextIndex());
        if (pos >= len || line.charAt(pos) != '+') {
            return null;
        }
        HunkSpan newSpan = parseHunkSpan(line, pos + 1);
        if (newSpan == null) {
            return null;
        }
        pos = skipSpaces(line, newSpan.getNextIndex());
        if (pos + 1 >= len || line.charAt(pos) != '@' || line.charAt(pos + 1) != '@') {
            return null;
        }
        return new HunkCounts(oldSpan.getCount(), newSpan.getCount());
    }

    private static HunkSpan parseHunkSpan(String line, int start) {
        int len = line.length();
        int i = start;
        int startNum = 0;
        while (i < len && Character.isDigit(line.charAt(i))) {
            startNum = startNum * 10 + (line.charAt(i) - '0');
            i++;
        }
        if (i == start) {
            return null;
        }
        int count = startNum == 0 ? 0 : 1;
        if (i < len && line.charAt(i) == ',') {
            int countStart = ++i;
            count = 0;
            while (i < len && Character.isDigit(line.charAt(i))) {
                count = count * 10 + (line.charAt(i) - '0');
                i++;
            }
            if (i == countStart) {
                return null;
            }
        }
        return new HunkSpan(count, i);
    }

    private static int skipSpaces(String line, int start) {
        int pos = start;
        int len = line.length();
        while (pos < len && line.charAt(pos) == ' ') {
            pos++;
        }
        return pos;
    }

    private static boolean looksLikeDiffFilePath(String raw) {
        String cleaned = stripDiffHeaderMeta(raw);
        if (cleaned.isEmpty()) {
            return false;
        }
        if (DEV_NULL.equals(cleaned) || "dev/null".equals(cleaned)) {
            return true;
        }
        if (cleaned.indexOf('/') < 0 && cleaned.indexOf('.') < 0) {
            return false;
        }
        String parsed = parseDiffPath(raw);
        if (parsed.isEmpty()) {
            return false;
        }
        for (int i = 0; i < parsed.length(); i++) {
            char c = parsed.charAt(i);
            if (c != '.' && c != '/' && c != '\\' && !Character.isWhitespace(c)) {
                return true;
            }
        }
        return false;
    }

    private static String stripDiffHeaderMeta(String raw) {
        String cleaned = Copies.trimmed(raw);
        int tab = cleaned.indexOf('\t');
        if (tab >= 0) {
            cleaned = cleaned.substring(0, tab).strip();
        }
        if (cleaned.length() >= 2 && cleaned.startsWith("\"") && cleaned.endsWith("\"")) {
            cleaned = cleaned.substring(1, cleaned.length() - 1);
        }
        return cleaned;
    }

    private static boolean isIgnoredMetaLine(String line) {
        return line.startsWith("index ")
                || line.startsWith("old mode ")
                || line.startsWith("new mode ")
                || line.startsWith("deleted file mode ")
                || line.startsWith("new file mode ")
                || line.startsWith("similarity index ")
                || line.startsWith("dissimilarity index ")
                || line.startsWith("copy from ")
                || line.startsWith("copy to ");
    }

    private static String parseDiffPath(String raw) {
        String cleaned = stripDiffHeaderMeta(raw);
        if (DEV_NULL.equals(cleaned) || "dev/null".equals(cleaned)) {
            return DEV_NULL;
        }
        if (cleaned.startsWith("a/") || cleaned.startsWith("b/")) {
            return cleaned.substring(2);
        }
        return cleaned;
    }

    private static boolean isDevNull(String path) {
        return path == null || path.isBlank() || DEV_NULL.equals(path);
    }

    private static int firstNonBlank(List<String> lines) {
        for (int i = 0; i < lines.size(); i++) {
            if (!lines.get(i).isBlank()) {
                return i;
            }
        }
        return -1;
    }

    private static int lastNonBlank(List<String> lines) {
        for (int i = lines.size() - 1; i >= 0; i--) {
            if (!lines.get(i).isBlank()) {
                return i;
            }
        }
        return -1;
    }
}
