package com.pilot.core.tool.agent;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import com.pilot.core.tool.Availability;
import com.pilot.core.tool.BoundTool;
import com.pilot.core.tool.Tool;
import com.pilot.core.tool.ToolRegistry;
import com.pilot.kit.schema.Param;
import com.pilot.kit.tool.ToolMeta;

/**
 * 把低频工具的参数说明留到真正要用的那一轮再放进请求，同时支持按关键词发现可用的扩展工具。
 * 每次请求少带一整份用不到的 schema，长任务才不容易被固定底噪顶满。
 */
@ToolMeta(name = EnableToolsTool.NAME,
    description = "仅用于按需发现或开启未在当前请求中展开的延迟扩展工具（如 browser_agent 用于 Web UI 点击验收、write_file、delete_file、move_file、list_dir、run_e2e_spec、git_*、command_logs/stop_command、spawn_agent、web_search/web_fetch、office、mcp_* 等），或传 query 检索（* 列全部）；已在工具列表中的内置核心工具（如 read_file、edit_file、create_file、search_text、glob_files、run_command、command_status、update_plan）默认已就绪，可直接调用，无需 enable_tools。",
    readOnly = true)
public final class EnableToolsTool extends BoundTool.ReadOnly<EnableToolsTool.Args> {
    public static final String NAME = "enable_tools";

    public record Args(@Param(required = false, desc = "要打开的工具名列表") List<String> names,
        @Param(required = false, desc = "按关键词检索延迟工具（* 列全部）") String query) {
    }

    private final ToolRegistry registry;

    public EnableToolsTool(ToolRegistry registry) {
        super(Args.class);
        this.registry = registry;
    }

    @Override
    public String execute(Args args) {
        List<String> names = args.names().stream().filter(s -> s != null && !s.isBlank()).map(String::strip).toList();
        if (names.isEmpty()) {
            return searchResponse(args.query());
        }
        List<String> previouslyEnabled = registry.enabledDeferredTools();
        ToolRegistry.EnableResult result = registry.enableDetailed(names);
        List<String> newlyOpened = result.opened().stream().filter(name -> !previouslyEnabled.contains(name)).toList();
        List<String> alreadyOpen = result.opened().stream().filter(previouslyEnabled::contains).toList();
        List<String> lines = new ArrayList<>();
        if (!newlyOpened.isEmpty()) {
            lines.add("已打开：" + String.join("、", newlyOpened) + "。下一轮请求会带上它们的完整参数说明。");
            for (String opened : newlyOpened) {
                registry.find(opened).ifPresent(tool -> lines.add("- " + opened + parameterSummary(tool)));
            }
        }
        // 重复开启不改变任何状态，明确告知已就绪，避免模型以为上次没生效而反复调用
        if (!alreadyOpen.isEmpty()) {
            lines.add("以下扩展工具此前已打开，可直接调用（无需重复 enable_tools）：" + String.join("、", alreadyOpen) + "。");
            for (String opened : alreadyOpen) {
                registry.find(opened).ifPresent(tool -> lines.add("- " + opened + parameterSummary(tool)));
            }
        }
        if (!result.alreadyCore().isEmpty()) {
            lines.add("以下内置核心工具默认已就绪，可直接调用（无需再次 enable_tools）：" + String.join("、", result.alreadyCore()) + "。");
            for (String core : result.alreadyCore()) {
                registry.find(core).ifPresent(tool -> lines.add("- " + core + parameterSummary(tool)));
            }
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
        String rawQuery = query == null ? "*" : query.strip();
        List<Tool> matches = registry.searchDeferred(rawQuery);
        if (matches.isEmpty()) {
            List<Tool> coreMatches = findMatchingCoreTools(rawQuery);
            if (!coreMatches.isEmpty()) {
                String listed = coreMatches.stream().map(tool -> "- " + tool.name() + parameterSummary(tool))
                    .collect(Collectors.joining("\n"));
                return "「" + rawQuery + "」对应的以下内置核心工具默认已就绪，可直接调用（无需 enable_tools）：\n" + listed;
            }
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

    private List<Tool> findMatchingCoreTools(String rawQuery) {
        if (rawQuery == null || rawQuery.isBlank() || "*".equals(rawQuery)) {
            return List.of();
        }
        String needle = rawQuery.toLowerCase(java.util.Locale.ROOT);
        return registry.availableTools().stream()
            .filter(tool -> !registry.isDeferred(tool.name())
                && (tool.name().toLowerCase(java.util.Locale.ROOT).contains(needle)
                    || String.valueOf(tool.description()).toLowerCase(java.util.Locale.ROOT).contains(needle)))
            .toList();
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
