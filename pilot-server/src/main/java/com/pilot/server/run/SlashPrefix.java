package com.pilot.server.run;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * 斜杠命令前缀：忽略大小写，且必须落在词边界。不匹配时返回 {@code null}。
 * {@code colon} 为真时，额外接受 {@code /cmd:} 与全角冒号；并支持开头的多个可组合模式前缀（如 {@code /goal /boost 任务}）。
 */
final class SlashPrefix {
    private static final List<String> COMPOSABLE_MODES =
        List.of("/goal", "/boost", "/swarm", "/teamwork", "/browser", "/ego-browser");

    private SlashPrefix() {
    }

    static String rest(String input, String prefix, boolean colon) {
        String text = input == null ? "" : input.strip();
        if (text.length() < prefix.length() || !text.regionMatches(true, 0, prefix, 0, prefix.length())) {
            return null;
        }
        String tail = text.substring(prefix.length());
        if (tail.isEmpty()) {
            return "";
        }
        char next = tail.charAt(0);
        if (Character.isWhitespace(next)) {
            return tail.strip();
        }
        if (colon && (next == ':' || next == '：')) {
            return tail.substring(1).strip();
        }
        return null;
    }

    /**
     * 从消息最前端连续剥离可组合模式前缀（如 {@code /goal /boost ...}、{@code /swarm /goal ...}），
     * 若目标 {@code prefix} 命中则返回剥离所有开头模式前缀后的纯净任务正文，否则返回 {@code null}。
     */
    static String composableRest(String input, String prefix) {
        String remaining = input == null ? "" : input.strip();
        if (remaining.isEmpty()) {
            return null;
        }
        String target = prefix.toLowerCase(Locale.ROOT);
        Set<String> matched = new LinkedHashSet<>();
        while (!remaining.isEmpty() && remaining.charAt(0) == '/') {
            String nextRest = null;
            String hit = null;
            for (String mode : COMPOSABLE_MODES) {
                String candidate = rest(remaining, mode, true);
                if (candidate != null) {
                    hit = mode;
                    nextRest = candidate;
                    break;
                }
            }
            if (hit == null) {
                break;
            }
            matched.add(hit);
            remaining = nextRest;
        }
        return matched.contains(target) ? remaining : null;
    }
}
