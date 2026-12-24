package com.pilot.core.tool.command;

import lombok.Getter;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 嵌套 Shell 与内联脚本提取器：负责提取 python/node/ruby/perl/php 与 POSIX/PowerShell/cmd 内联脚本、
 * 解码 PowerShell Base64 EncodedCommand，以及按静态绑定表展开 Shell 变量
 */
final class CommandPolicyShellAnalyzer {

    private static final Set<String> POSIX_SHELLS = Set.of("sh", "bash", "zsh", "dash", "fish");
    private static final Pattern SHELL_VAR_REF = Pattern.compile(
            "\\$(?:\\{([A-Za-z_][A-Za-z0-9_]*)\\}|([A-Za-z_][A-Za-z0-9_]*))");

    /**
     * 内联脚本语言（python/node/ruby/perl/php）代码片段提取结果
     */
    @Getter
    static class InlineRuntimeMatch {

        private final int tokenIndex; // 代码片段所在参数索引
        private final String script; // 提取出的脚本文本

        InlineRuntimeMatch(int tokenIndex, String script) {
            this.tokenIndex = tokenIndex;
            this.script = script;
        }
    }

    /**
     * 嵌套 Shell（sh/bash/cmd/powershell）脚本文本提取结果
     */
    @Getter
    static class InlineShellExtract {

        static final InlineShellExtract EMPTY = new InlineShellExtract(null, false);

        private final String script; // 解码或提取出的脚本文本
        private final boolean invalidEncoded; // 是否存在无法解码的 PowerShell EncodedCommand

        InlineShellExtract(String script, boolean invalidEncoded) {
            this.script = script;
            this.invalidEncoded = invalidEncoded;
        }
    }

    private CommandPolicyShellAnalyzer() {
    }

    /**
     * 提取 python/node/ruby/perl/php 的内联代码参数与索引；未命中返回 null
     */
    static InlineRuntimeMatch extractInlineRuntimeScript(List<String> tokens) {
        if (tokens == null || tokens.size() < 2) {
            return null;
        }
        String executable = CommandPolicy.leaf(tokens.getFirst());
        Set<String> flags = runtimeScriptFlags(executable);
        if (flags.isEmpty()) {
            return null;
        }
        for (int i = 1; i < tokens.size(); i++) {
            String tok = tokens.get(i);
            if ("--".equals(tok)) {
                break;
            }
            if (flags.contains(tok)) {
                return i + 1 < tokens.size() ? new InlineRuntimeMatch(i + 1, tokens.get(i + 1)) : null;
            }
            String attached = extractAttachedRuntimeScript(executable, flags, tok);
            if (attached != null) {
                return new InlineRuntimeMatch(i, attached);
            }
        }
        return null;
    }

    private static Set<String> runtimeScriptFlags(String executable) {
        return switch (executable) {
            case "python", "python3" -> Set.of("-c");
            case "node" -> Set.of("-e", "--eval", "-p", "--print");
            case "ruby", "perl" -> Set.of("-e", "-E");
            case "php" -> Set.of("-r");
            default -> Set.of();
        };
    }

    private static String extractAttachedRuntimeScript(String executable, Set<String> flags, String tok) {
        for (String flag : flags) {
            if (flag.startsWith("--") && tok.startsWith(flag + "=")) {
                return tok.substring(flag.length() + 1);
            }
            if (!flag.startsWith("--") && tok.startsWith(flag) && tok.length() > flag.length()) {
                String rest = tok.substring(flag.length());
                return "node".equals(executable) && rest.startsWith("=") ? rest.substring(1) : rest;
            }
        }
        return null;
    }

    /**
     * 提取 POSIX Shell、PowerShell（含 -EncodedCommand）与 cmd /c 的内联脚本文本
     */
    static InlineShellExtract extractInlineShellScript(List<String> tokens) {
        if (tokens == null || tokens.size() < 2) {
            return InlineShellExtract.EMPTY;
        }
        String executable = CommandPolicy.leaf(tokens.getFirst());
        if (POSIX_SHELLS.contains(executable)) {
            return extractPosixShellScript(tokens);
        }
        if ("powershell".equals(executable) || "pwsh".equals(executable)) {
            return extractPowerShellScript(tokens);
        }
        if ("cmd".equals(executable)) {
            return extractCmdShellScript(tokens);
        }
        return InlineShellExtract.EMPTY;
    }

    private static InlineShellExtract extractPosixShellScript(List<String> tokens) {
        int i = 1;
        boolean sawCommandFlag = false;
        while (i < tokens.size()) {
            String tok = tokens.get(i);
            String lower = tok.toLowerCase(Locale.ROOT);
            if ("--".equals(tok)) {
                i++;
                break;
            }
            if ("-o".equals(lower) || "+o".equals(lower)) {
                i += 2;
                continue;
            }
            if ("-c".equals(lower) || isPosixMergedCommandFlag(lower)) {
                sawCommandFlag = true;
                i++;
                continue;
            }
            if (!tok.startsWith("-") && !tok.startsWith("+")) {
                break;
            }
            i++;
        }
        return sawCommandFlag && i < tokens.size()
                ? new InlineShellExtract(tokens.get(i), false)
                : InlineShellExtract.EMPTY;
    }

    private static InlineShellExtract extractPowerShellScript(List<String> tokens) {
        for (int i = 1; i < tokens.size(); i++) {
            String flag = tokens.get(i).toLowerCase(Locale.ROOT);
            if (flag.length() >= 2 && "-command".startsWith(flag)) {
                return i + 1 < tokens.size()
                        ? new InlineShellExtract(tokens.get(i + 1), false)
                        : InlineShellExtract.EMPTY;
            }
            if (!"-ec".equals(flag) && (flag.length() < 2 || !"-encodedcommand".startsWith(flag))) continue;
            if (i + 1 >= tokens.size()) return new InlineShellExtract(null, true);
            String decoded = decodePowerShellEncodedCommand(tokens.get(i + 1));
            return decoded == null ? new InlineShellExtract(null, true) : new InlineShellExtract(decoded, false);
        }
        return InlineShellExtract.EMPTY;
    }

    private static InlineShellExtract extractCmdShellScript(List<String> tokens) {
        for (int i = 1; i < tokens.size() - 1; i++) {
            String flag = tokens.get(i).toLowerCase(Locale.ROOT);
            if ("/c".equals(flag) || "/k".equals(flag)) {
                return new InlineShellExtract(tokens.get(i + 1), false);
            }
        }
        return InlineShellExtract.EMPTY;
    }

    private static boolean isPosixMergedCommandFlag(String flag) {
        if (flag.length() < 3 || flag.charAt(0) != '-' || flag.charAt(1) == '-' || flag.indexOf('c', 1) < 0) {
            return false;
        }
        for (int i = 1; i < flag.length(); i++) {
            char ch = flag.charAt(i);
            if (ch < 'a' || ch > 'z') {
                return false;
            }
        }
        return true;
    }

    /**
     * 解码 PowerShell Base64 UTF-16LE 的 -EncodedCommand 载荷；非法或含空字符返回 null
     */
    static String decodePowerShellEncodedCommand(String encoded) {
        if (encoded == null || encoded.isBlank()) {
            return null;
        }
        String cleaned = CommandRiskGuard.stripQuotes(encoded).replaceAll("\\s+", "");
        if (cleaned.isEmpty() || cleaned.length() % 4 != 0) {
            return null;
        }
        try {
            byte[] raw = Base64.getDecoder().decode(cleaned);
            if (raw.length == 0 || raw.length % 2 != 0) {
                return null;
            }
            String decoded = new String(raw, StandardCharsets.UTF_16LE);
            return decoded.indexOf('\0') >= 0 ? null : decoded;
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    /**
     * 按静态绑定表展开 {@code $VAR} / {@code ${VAR}}；遇到命令替换、未绑定变量或展开超限时返回 null
     */
    static List<String> expandStaticVars(String raw, Map<String, List<String>> bindings) {
        if (raw == null || raw.contains("$(") || raw.contains("`")) {
            return null;
        }
        Matcher matcher = SHELL_VAR_REF.matcher(raw);
        List<String> current = List.of("");
        int lastEnd = 0;
        while (matcher.find()) {
            List<String> values = bindings.get(matcher.group(1) != null ? matcher.group(1) : matcher.group(2));
            if (values == null || values.isEmpty()) {
                return null;
            }
            current = appendExpanded(current, raw.substring(lastEnd, matcher.start()), values);
            if (current == null) {
                return null;
            }
            lastEnd = matcher.end();
        }
        String tail = raw.substring(lastEnd);
        List<String> done = new ArrayList<>(current.size());
        for (String item : current) {
            if (hasDynamicSyntax(item + tail)) {
                return null;
            }
            done.add(item + tail);
        }
        return done;
    }

    private static List<String> appendExpanded(List<String> prefixes, String literal, List<String> values) {
        List<String> next = new ArrayList<>();
        for (String prefix : prefixes) {
            if (!appendExpandedValues(next, prefix + literal, values)) return null;
        }
        return next;
    }

    private static boolean appendExpandedValues(List<String> next, String base, List<String> values) {
        for (String val : values) {
            if (hasDynamicSyntax(val) || next.size() >= CommandPolicy.MAX_STATIC_EXPANDED) return false;
            next.add(base + val);
        }
        return true;
    }

    static boolean hasDynamicSyntax(String value) {
        return value != null && (value.indexOf('$') >= 0 || value.indexOf('`') >= 0);
    }
}
