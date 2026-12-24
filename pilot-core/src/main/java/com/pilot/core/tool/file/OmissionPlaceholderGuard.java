package com.pilot.core.tool.file;

import com.pilot.core.util.Texts;

import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 懒惰省略占位符守卫：落盘前拦截 {@code // ... rest of code ...} 等省略占位注释，避免覆盖并丢失原有代码
 */
final class OmissionPlaceholderGuard {

    private static final Pattern BARE_COMMENT_ELLIPSIS =
            Pattern.compile("^(?://|/\\*|#|<!--|--+)\\s*(?:\\.{3,}|…+)\\s*(?:\\*/|-->)?$");

    private static final Pattern COMMENT_LINE =
            Pattern.compile("^(?://|/\\*|\\*|#|<!--|--+)\\s*(.+?)(?:\\s*(?:\\*/|-->))?$");

    private static final Pattern ELLIPSIS = Pattern.compile("\\.{3,}|…+");

    private static final Pattern OMISSION_PHRASE = Pattern.compile(
            "(?i)\\b(?:rest\\s+of|existing\\s+(?:code|content|file|implementation|methods?|lines?|logic|imports?)"
                    + "|unchanged(?:\\s+(?:code|content|file|lines?|methods?))?|remaining\\s+(?:code|content|file|lines?|methods?)"
                    + "|omitted|same\\s+as\\s+before|keep\\s+existing|previous\\s+(?:code|content|implementation)"
                    + "|other\\s+(?:methods?|functions?|fields?|lines?)|more\\s+code)\\b"
                    + "|(?:其余|剩余|原有|后续)(?:代码|内容|实现|方法|逻辑)|保持不变|此处省略|省略(?:其余|剩余|原有|后续|不变|代码|内容)");

    private OmissionPlaceholderGuard() {
    }

    /**
     * 检查替换或新增文本中是否出现原文本里不存在的懒惰省略占位注释；无问题返回 null
     */
    static String findPlaceholderLine(String newText, String oldText) {
        if (newText == null || newText.isBlank()) {
            return null;
        }
        List<String> oldLines = oldText == null || oldText.isEmpty() ? List.of() : oldText.lines().toList();
        return findPlaceholderLine(newText.lines().toList(), oldLines);
    }

    /**
     * 检查新增行列表（如补丁的 {@code +} 行）中是否出现旧行中不存在的懒惰省略占位注释
     */
    static String findPlaceholderLine(List<String> addedLines, List<String> existingLines) {
        if (addedLines == null || addedLines.isEmpty()) {
            return null;
        }
        Set<String> allowed = collectAllowedLines(existingLines);
        for (String line : addedLines) {
            if (line == null || line.isBlank()) continue;
            String trimmed = line.strip();
            if (allowed.contains(trimmed)) continue;
            if (isOmissionPlaceholder(trimmed)) return trimmed;
        }
        return null;
    }

    private static Set<String> collectAllowedLines(List<String> existingLines) {
        if (existingLines == null || existingLines.isEmpty()) return Set.of();
        Set<String> allowed = new HashSet<>();
        for (String line : existingLines) {
            if (line != null && !line.isBlank()) allowed.add(line.strip());
        }
        return allowed;
    }

    /** 判断单行去空白文本是不是懒惰省略占位注释：支持纯省略号注释或含“其余代码/rest of...”的注释行。 */
    static boolean isOmissionPlaceholder(String trimmedLine) {
        if (trimmedLine == null || trimmedLine.isEmpty()) {
            return false;
        }
        if (BARE_COMMENT_ELLIPSIS.matcher(trimmedLine).matches()) {
            return true;
        }
        Matcher comment = COMMENT_LINE.matcher(trimmedLine);
        if (!comment.matches()) {
            return false;
        }
        String body = comment.group(1);
        return ELLIPSIS.matcher(body).find() && OMISSION_PHRASE.matcher(body.toLowerCase(Locale.ROOT)).find();
    }

    /** 拼装拦截懒惰省略占位符时的报错文案，引导模型写出完整代码或缩小编辑范围。 */
    static String formatError(String location, String matchedLine) {
        String prefix = location == null || location.isBlank() ? "" : location + " ";
        return prefix + "检测到懒惰省略占位注释（" + Texts.oneLine(matchedLine, 80)
                + "），已拒绝写入以防覆盖丢失代码。请写出完整变更内容，或缩小编辑范围仅修改目标片段。";
    }
}
