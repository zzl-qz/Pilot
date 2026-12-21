package com.pilot.core.tool;

import java.util.ArrayList;
import java.util.List;

/**
 * 通用补丁格式归一化：剥离外层 Markdown 代码围栏，并把标准 Git / Unified Diff
 * （{@code diff --git} / {@code --- a/... +++ b/...}）无损转换为 Codex V4A 补丁格式，
 * 使任意模型家族调用 {@code apply_patch} 都能一次通过。
 *
 * <p>全部线性扫描（零正则回溯），已在 V4A 格式下的输入原样透传。
 */
public final class UnifiedDiffAdapter {
    private static final String BEGIN_PATCH = "*** Begin Patch";
    private static final String END_PATCH = "*** End Patch";

    private UnifiedDiffAdapter() {
    }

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
        String head = lines.get(first).strip();
        if (BEGIN_PATCH.equals(head)) {
            return stripped;
        }
        if (startsWithBareV4aHeader(head)) {
            return wrapBareV4a(lines, first);
        }
        if (!looksLikeUnifiedDiff(lines, first)) {
            return stripped;
        }
        return translateUnifiedToV4a(lines, first);
    }

    private static boolean startsWithBareV4aHeader(String head) {
        return head.startsWith("*** Update File: ") || head.startsWith("*** Add File: ")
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
        out.add("*** Begin Patch");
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
        out.add("*** End Patch");
        return String.join("\n", out);
    }

    private static int parseFileSection(List<String> lines, int start, List<String> out) {
        int i = start;
        String oldPath = null;
        String newPath = null;
        String renameFrom = null;
        String renameTo = null;
        while (i < lines.size()) {
            String line = lines.get(i);
            if (line.startsWith("diff --git ")) {
                break;
            }
            if (line.startsWith("@@")) {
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
                int[] counts = parseUnifiedHunkCounts(line);
                newRemaining = counts != null ? counts[1] : 0;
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
                int[] counts = parseUnifiedHunkCounts(line);
                oldRemaining = counts != null ? counts[0] : 0;
                newRemaining = counts != null ? counts[1] : 0;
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
        if (inActiveHunk || !line.startsWith("--- ") || index + 1 >= lines.size()) {
            return false;
        }
        String next = lines.get(index + 1);
        return next.startsWith("+++ ") && looksLikeDiffFilePath(line.substring(4))
            && looksLikeDiffFilePath(next.substring(4));
    }

    /** 线性解析统一差异 hunk 行数（@@ -L[,N] +L[,N] @@），用于判断当前是否处于有效 hunk 剩余行内。 */
    private static int[] parseUnifiedHunkCounts(String line) {
        if (!line.startsWith("@@")) {
            return null;
        }
        int pos = 2;
        int len = line.length();
        while (pos < len && line.charAt(pos) == ' ') {
            pos++;
        }
        if (pos >= len || line.charAt(pos) != '-') {
            return null;
        }
        int[] oldRange = parseHunkSpan(line, pos + 1);
        if (oldRange == null) {
            return null;
        }
        pos = oldRange[2];
        while (pos < len && line.charAt(pos) == ' ') {
            pos++;
        }
        if (pos >= len || line.charAt(pos) != '+') {
            return null;
        }
        int[] newRange = parseHunkSpan(line, pos + 1);
        if (newRange == null) {
            return null;
        }
        pos = newRange[2];
        while (pos < len && line.charAt(pos) == ' ') {
            pos++;
        }
        if (pos + 1 >= len || line.charAt(pos) != '@' || line.charAt(pos + 1) != '@') {
            return null;
        }
        return new int[] {oldRange[1], newRange[1]};
    }

    private static int[] parseHunkSpan(String line, int start) {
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
        return new int[] {startNum, count, i};
    }

    private static boolean looksLikeDiffFilePath(String raw) {
        String cleaned = stripDiffHeaderMeta(raw);
        if (cleaned.isEmpty()) {
            return false;
        }
        if ("/dev/null".equals(cleaned) || "dev/null".equals(cleaned)) {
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
        String cleaned = raw == null ? "" : raw.strip();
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
        return line.startsWith("index ") || line.startsWith("old mode ") || line.startsWith("new mode ")
            || line.startsWith("deleted file mode ") || line.startsWith("new file mode ")
            || line.startsWith("similarity index ") || line.startsWith("dissimilarity index ")
            || line.startsWith("copy from ") || line.startsWith("copy to ");
    }

    private static String parseDiffPath(String raw) {
        String cleaned = stripDiffHeaderMeta(raw);
        if ("/dev/null".equals(cleaned) || "dev/null".equals(cleaned)) {
            return "/dev/null";
        }
        if (cleaned.startsWith("a/") || cleaned.startsWith("b/")) {
            return cleaned.substring(2);
        }
        return cleaned;
    }

    private static boolean isDevNull(String path) {
        return path == null || path.isBlank() || "/dev/null".equals(path);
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
