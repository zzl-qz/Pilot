package com.pilot.core.tool.runtime;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 工具输出归档引用的格式与识别规则
 */
public final class ToolOutputArchiveReference {

    public static final String UNARCHIVED_MARKER = "[工具输出未归档，禁止清理原文]"; // 未归档输出的尾部保护标记

    private static final Pattern TRAILING_REFERENCE = Pattern.compile(
            "(\\[工具输出存档 run_id=[A-Za-z0-9][A-Za-z0-9._-]* call_id=[A-Za-z0-9][A-Za-z0-9._-]*[^\\n\\]]*\\])$"); // 尾部真实归档引用匹配模式

    private ToolOutputArchiveReference() {
    }

    public static boolean isUnarchived(String text) {
        return text != null && text.stripTrailing().endsWith(UNARCHIVED_MARKER);
    }

    /**
     * 提取末尾真实的归档引用；正文中提及的格式示例不视为归档引用
     */
    public static String trailingReference(String text) {
        if (text == null || text.isEmpty()) {
            return null;
        }
        Matcher matcher = TRAILING_REFERENCE.matcher(text.stripTrailing());
        return matcher.find() ? matcher.group(1) : null;
    }
}
