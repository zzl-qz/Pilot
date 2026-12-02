package com.pilot.core.mcp;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 展开 MCP 配置中的 {@code ${ENV_VAR}} 与 {@code ${ENV_VAR:-default}} 占位符，避免密钥明文写入仓库 {@code .mcp.json}。
 */
final class McpEnvExpander {
    private static final Pattern PLACEHOLDER = Pattern.compile("\\$\\{([A-Za-z_][A-Za-z0-9_]*)(?::-([^}]*))?}");

    private McpEnvExpander() {
    }

    static String expand(String raw, Function<String, String> envLookup) {
        if (raw == null || raw.isEmpty() || !raw.contains("${")) {
            return raw == null ? "" : raw;
        }
        Function<String, String> lookup = envLookup == null ? System::getenv : envLookup;
        Matcher matcher = PLACEHOLDER.matcher(raw);
        StringBuilder out = new StringBuilder(raw.length());
        while (matcher.find()) {
            String name = matcher.group(1);
            String fallback = matcher.group(2);
            String value = lookup.apply(name);
            String replacement = value != null && !value.isEmpty() ? value : (fallback != null ? fallback : "");
            matcher.appendReplacement(out, Matcher.quoteReplacement(replacement));
        }
        matcher.appendTail(out);
        return out.toString();
    }

    static List<String> expandList(List<String> values, Function<String, String> envLookup) {
        if (values == null || values.isEmpty()) {
            return List.of();
        }
        List<String> expanded = new ArrayList<>(values.size());
        for (String item : values) {
            expanded.add(expand(item, envLookup));
        }
        return List.copyOf(expanded);
    }

    static Map<String, String> expandMap(Map<String, String> values, Function<String, String> envLookup) {
        if (values == null || values.isEmpty()) {
            return Map.of();
        }
        Map<String, String> expanded = new LinkedHashMap<>(values.size());
        for (Map.Entry<String, String> entry : values.entrySet()) {
            expanded.put(entry.getKey(), expand(entry.getValue(), envLookup));
        }
        return Map.copyOf(expanded);
    }
}
