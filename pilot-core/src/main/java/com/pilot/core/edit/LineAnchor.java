package com.pilot.core.edit;

import com.pilot.kit.util.Checks;
import lombok.EqualsAndHashCode;
import lombok.Getter;

import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 行指纹锚点（格式 line:xx，如 42:a7），用于在编辑前校验目标行未被意外改动
 */
@Getter
@EqualsAndHashCode
public class LineAnchor {

    private static final Pattern ANCHOR_PATTERN = Pattern.compile("^(\\d+):([0-9a-fA-F]{2})$"); // 完整锚点格式 line:xx
    private static final Pattern HASH_PATTERN = Pattern.compile("^[0-9a-fA-F]{2}$"); // 2 位十六进制指纹格式

    private final int lineNumber; // 1 起始行号
    private final String hashHex; // 2 位小写十六进制行指纹

    /**
     * 校验行号与指纹格式并统一转小写，避免大小写差异导致锚点比对失败
     */
    public LineAnchor(int lineNumber, String hashHex) {
        Checks.isTrue(lineNumber >= 1, "行号必须为正整数：" + lineNumber);
        Checks.isTrue(hashHex != null && HASH_PATTERN.matcher(hashHex).matches(),
                "行指纹必须为 2 位十六进制字符：" + hashHex);
        this.lineNumber = lineNumber;
        this.hashHex = hashHex.toLowerCase(Locale.ROOT);
    }

    /**
     * 解析 line:xx 形式的字符串锚点
     */
    public static LineAnchor parse(String rawAnchor) {
        String trimmed = Checks.isNotBlank(rawAnchor, "锚点不能为空，期望格式为 line:xx");
        Matcher matcher = ANCHOR_PATTERN.matcher(trimmed);
        Checks.isTrue(matcher.matches(), "锚点格式非法（期望 line:xx）：" + rawAnchor);
        return new LineAnchor(Integer.parseInt(matcher.group(1)), matcher.group(2));
    }

    /**
     * 格式化为标准锚点字符串 line:xx
     */
    public String format() {
        return lineNumber + ":" + hashHex;
    }

    public int lineNumber() {
        return lineNumber;
    }

    public String hashHex() {
        return hashHex;
    }
}
