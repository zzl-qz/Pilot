package com.pilot.core.tool;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

/**
 * 把低频工具的参数说明留到真正要用的那一轮再放进请求，同时支持按关键词发现可用的扩展工具。
 * 每次请求少带一整份用不到的 schema，长任务才不容易被固定底噪顶满。
 */
public final class EnableToolsTool implements Tool {
    public static final String NAME = "enable_tools";

    private final ToolRegistry registry;

    public EnableToolsTool(ToolRegistry registry) {
        this.registry = registry;
    }

    @Override
    public String name() {
        return NAME;
    }

    @Override
    public String description() {
        return "发现或打开还没放进本次请求的扩展工具。传 names 打开指定工具（例如 browser、office、mcp_call、remember、read_memory），或传 query 按关键词检索可用扩展工具；如实反馈工具是否可用。";
    }

    @Override
    public Map<String, Object> parameters() {
        Map<String, Object> properties = new LinkedHashMap<>();
        properties.put("names", Map.of("type", "array", "description", "要打开的工具名列表", "items", Map.of("type", "string")));
        properties.put("query", ToolSchemas.string("可选：按关键词检索延迟加载的扩展工具名与简介（传 * 可列出全部）"));
        return ToolSchemas.object(properties, List.of());
    }

    @Override
    public boolean readOnly() {
        return true;
    }

    @Override
    public String execute(Map<String, Object> args) {
        List<String> names = parseNames(args == null ? null : args.get("names"));
        String query = ToolSupport.stringArg(args, "query");
        if (names.isEmpty()) {
            return searchResponse(query);
        }
        ToolRegistry.EnableResult result = registry.enableDetailed(names);
        List<String> lines = new ArrayList<>();
        if (!result.opened().isEmpty()) {
            lines.add("已打开：" + String.join("、", result.opened()) + "。下一轮请求会带上它们的完整参数说明。");
            for (String opened : result.opened()) {
                registry.find(opened).ifPresent(tool -> lines.add("- " + opened + parameterSummary(tool)));
            }
        }
        if (!result.alreadyCore().isEmpty()) {
            lines.add("以下工具已在当前请求中可用（无需再次打开）：" + String.join("、", result.alreadyCore()) + "。");
        }
        if (!result.unavailable().isEmpty()) {
            String details = result.unavailable().entrySet().stream().map(e -> e.getKey() + "（" + e.getValue() + "）")
                .collect(Collectors.joining("；"));
            lines.add("以下工具当前不可用，未打开：" + details + "。");
        }
        if (!result.unknown().isEmpty()) {
            List<String> availableDeferred = registry.searchDeferred("*").stream()
                .filter(tool -> ToolRegistry.available(tool).available()).map(Tool::name).toList();
            String hint = availableDeferred.isEmpty() ? "" : " 当前可打开的扩展工具：" + String.join("、", availableDeferred);
            lines.add("未找到以下工具：" + String.join("、", result.unknown()) + "。" + hint);
        }
        if (lines.isEmpty()) {
            return "没有新打开的工具。请传入有效的扩展工具名，或使用 query 参数检索可用扩展工具。";
        }
        return String.join("\n", lines);
    }

    private String searchResponse(String query) {
        List<Tool> matches = registry.searchDeferred(query == null ? "*" : query);
        if (matches.isEmpty()) {
            return "未找到匹配「" + (query == null ? "" : query.strip()) + "」的扩展工具。";
        }
        List<String> availableLines = new ArrayList<>();
        List<String> unavailableLines = new ArrayList<>();
        for (Tool tool : matches) {
            Availability state = ToolRegistry.available(tool);
            String desc = firstLine(tool.description());
            if (state.available()) {
                availableLines.add("- " + tool.name() + "：" + desc);
            } else {
                unavailableLines.add("- " + tool.name() + "（不可用：" + state.reason() + "）");
            }
        }
        StringBuilder out = new StringBuilder();
        if (!availableLines.isEmpty()) {
            out.append("可打开的扩展工具（传入 names 即可激活）：\n").append(String.join("\n", availableLines));
        }
        if (!unavailableLines.isEmpty()) {
            if (!out.isEmpty()) {
                out.append("\n\n");
            }
            out.append("当前不可用的扩展工具：\n").append(String.join("\n", unavailableLines));
        }
        return out.toString();
    }

    private static List<String> parseNames(Object raw) {
        List<String> names = new ArrayList<>();
        if (raw instanceof List<?> values) {
            for (Object value : values) {
                if (value != null && !value.toString().isBlank()) {
                    names.add(value.toString().strip());
                }
            }
        } else if (raw != null && !raw.toString().isBlank()) {
            names.add(raw.toString().strip());
        }
        return names;
    }

    private static String parameterSummary(Tool tool) {
        Map<String, Object> schema = tool.parameters();
        if (schema == null || !(schema.get("properties") instanceof Map<?, ?> props) || props.isEmpty()) {
            return "（无参数）";
        }
        String keys = props.keySet().stream().map(Object::toString).collect(Collectors.joining(", "));
        return "（参数：" + keys + "）";
    }

    private static String firstLine(String text) {
        if (text == null || text.isBlank()) {
            return "扩展工具";
        }
        String line = text.lines().findFirst().orElse("").strip();
        return line.length() > 100 ? line.substring(0, 100) + "…" : line;
    }
}
