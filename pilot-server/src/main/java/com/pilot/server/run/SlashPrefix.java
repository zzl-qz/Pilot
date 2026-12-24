package com.pilot.server.run;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

import com.pilot.kit.util.Copies;

import lombok.Getter;

/**
 * 只认消息开头的命令。多个模式连写时，先把命令逐个取走，留下的正文交给各模式共用。
 */
final class SlashPrefix {

    private static final List<String> COMPOSABLE_MODES =
        List.of("/goal", "/boost", "/swarm", "/teamwork", "/browser", "/ego-browser"); // 允许在消息最前端连续组合的模式前缀

    private SlashPrefix() {
    }

    /** 剥离单个斜杠前缀；colon 为 true 时额外接受半角与全角冒号分隔。 */
    static String rest(String input, String prefix, boolean colon) {
        String text = Copies.trimmed(input);
        if (text.length() < prefix.length() || !text.regionMatches(true, 0, prefix, 0, prefix.length())) {
            return null;
        }
        // 单独写命令也算开启了模式，用空串表示还没给任务正文，null 才表示没命中。
        String tail = text.substring(prefix.length());
        if (tail.isEmpty()) {
            return "";
        }
        // 看清命令后面是什么字符，避免把名字更长的另一条命令截成两半。
        char next = tail.charAt(0);
        if (Character.isWhitespace(next)) {
            return tail.strip();
        }
        if (colon && (next == ':' || next == '：')) {
            return tail.substring(1).strip();
        }
        return null;
    }

    /** 连续剥离消息最前端的可组合模式前缀；命中目标前缀时返回纯净任务正文，否则返回 null。 */
    static String composableRest(String input, String prefix) {
        String remaining = Copies.trimmed(input);
        if (remaining.isEmpty()) {
            return null;
        }
        String target = prefix.toLowerCase(Locale.ROOT);
        Set<String> matched = new LinkedHashSet<>();
        // 例如 /goal /boost 修测试，两种模式拿到的正文都应是“修测试”。
        while (!remaining.isEmpty() && remaining.charAt(0) == '/') {
            MatchedPrefix hit = matchComposablePrefix(remaining);
            // 遇到不认识的斜杠开头内容就停下，它可能是正文里的文件路径。
            if (hit == null) break;
            matched.add(hit.getMode());
            remaining = hit.getRest();
        }
        return matched.contains(target) ? remaining : null;
    }

    private static MatchedPrefix matchComposablePrefix(String remaining) {
        for (String mode : COMPOSABLE_MODES) {
            String candidate = rest(remaining, mode, true);
            if (candidate != null) return new MatchedPrefix(mode, candidate);
        }
        return null;
    }

    @Getter
    private static class MatchedPrefix {
        private final String mode; // 命中的模式前缀
        private final String rest; // 剥离前缀后的剩余正文

        private MatchedPrefix(String mode, String rest) {
            this.mode = mode;
            this.rest = rest;
        }
    }
}
