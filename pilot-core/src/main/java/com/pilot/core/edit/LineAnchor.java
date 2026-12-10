// 已遵守 Clean Code 规范版本：v1.0
package com.pilot.core.edit;

import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import com.pilot.kit.util.Checks;

/**
 * 行指纹锚点（格式 {@code line:xx}，如 {@code 42:a7}），用于在编辑前校验目标行未被意外改动。
 */
public record LineAnchor(int lineNumber, String hashHex) {
    private static final Pattern ANCHOR_PATTERN = Pattern.compile("^(\\d+):([0-9a-fA-F]{2})$");

    public LineAnchor {
        String rawHash = hashHex;
        Checks.isTrue(lineNumber >= 1, () -> new IllegalArgumentException(
            "Line number " + lineNumber + " is invalid: expected positive 1-based integer"));
        Checks.isTrue(rawHash != null && rawHash.matches("[0-9a-fA-F]{2}"), () -> new IllegalArgumentException(
            "Hash \"" + rawHash + "\" is invalid: expected 2 lowercase hex characters like \"a7\""));
        hashHex = rawHash.toLowerCase(Locale.ROOT);
    }

    /**
     * 解析 {@code "line:xx"} 形式的字符串锚点。
     *
     * <p>示例：{@code LineAnchor anchor = LineAnchor.parse("42:a7");}
     */
    public static LineAnchor parse(String rawAnchor) {
        String trimmed = Checks.isNotBlank(rawAnchor, () -> new IllegalArgumentException(
            "Anchor \"" + rawAnchor + "\" is invalid: expected format \"<line>:<2-hex>\" such as \"42:a7\""));
        Matcher matcher = ANCHOR_PATTERN.matcher(trimmed);
        Checks.isTrue(matcher.matches(), () -> new IllegalArgumentException(
            "Anchor \"" + rawAnchor + "\" is invalid: expected format \"<line>:<2-hex>\" such as \"42:a7\""));
        int parsedLine = Integer.parseInt(matcher.group(1));
        return new LineAnchor(parsedLine, matcher.group(2));
    }

    /**
     * 格式化为标准锚点字符串 {@code line:xx}。
     *
     * <p>示例：{@code String text = anchor.format();}
     */
    public String format() {
        return lineNumber + ":" + hashHex;
    }
}
