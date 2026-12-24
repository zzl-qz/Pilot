package com.pilot.server.run;

import com.pilot.kit.util.Copies;

/**
 * {@code /review} 让模型只读审查指定范围，省略范围时默认看当前工作区的未提交改动。
 */
public record ReviewMode(boolean active, String scope) {

    private static final String PREFIX = "/review"; // 审查模式命令前缀

    public static ReviewMode parse(String input) {
        String text = Copies.trimmed(input);
        if (!text.startsWith(PREFIX)) {
            return new ReviewMode(false, "");
        }
        String rest = text.substring(PREFIX.length());
        // 避免 /reviewx 等前缀撞车，仅允许紧跟空白或直接结束
        if (!rest.isEmpty() && !Character.isWhitespace(rest.charAt(0))) {
            return new ReviewMode(false, "");
        }
        return new ReviewMode(true, rest.strip());
    }

    /** 审查范围说明；未指定范围时默认审查当前工作区未提交改动。 */
    public String scopeText() {
        return scope.isEmpty() ? "当前工作区的未提交改动（以 git status 与 git diff 实查为准）" : scope;
    }
}
