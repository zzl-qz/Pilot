package com.pilot.core.tool.agent;

import com.pilot.core.tool.Availability;
import com.pilot.core.tool.BoundTool;
import com.pilot.core.tool.Tool;
import com.pilot.core.tool.ToolRegistry;
import com.pilot.kit.schema.Param;
import com.pilot.kit.tool.ToolMeta;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.stream.Collectors;

/**
 * 按需开启延迟扩展工具并支持关键词检索，减少每轮请求携带的无关工具 schema 底噪
 */
@ToolMeta(name = EnableToolsTool.NAME,
        description = "仅用于按需发现或开启未在当前请求中展开的延迟扩展工具（如 browser_agent 用于 Web UI 点击验收、write_file、delete_file、move_file、list_dir、run_e2e_spec、git_*、command_logs/stop_command、spawn_agent、web_search/web_fetch、office、mcp_* 等），或传 query 检索（* 列全部）；已在工具列表中的内置核心工具（如 read_file、edit_file、create_file、search_text、glob_files、run_command、command_status、update_plan）默认已就绪，可直接调用，无需 enable_tools。",
        readOnly = true)
public class EnableToolsTool extends BoundTool.ReadOnly<EnableToolsTool.Args> {

    public static final String NAME = "enable_tools"; // 工具注册名称

    private static final int SUMMARY_MAX_CHARS = 100; // 检索摘要单行截断长度

    public record Args(
            @Param(required = false, desc = "要打开的工具名列表") List<String> names,
            @Param(required = false, desc = "按关键词检索延迟工具（* 列全部）") String query) {
    }

    private final ToolRegistry registry; // 会话工具注册表

    public EnableToolsTool(ToolRegistry registry) {
        super(Args.class);
        this.registry = registry;
    }

    @Override
    public String execute(Args args) {
        List<String> names = args.names().stream()
                .filter(s -> s != null && !s.isBlank())
                .map(String::strip)
                .toList();

        // 没给工具名就只做检索，让调用方先看有哪些工具可选。
        if (names.isEmpty()) {
            return searchResponse(args.query());
        }

        // 先记下已经打开的工具，才能告诉模型哪些可以直接用，哪些要等下一轮才拿到参数说明。
        List<String> previouslyEnabled = registry.enabledDeferredTools();
        ToolRegistry.EnableResult result = registry.enableDetailed(names);
        List<String> newlyOpened = result.opened().stream()
                .filter(name -> !previouslyEnabled.contains(name))
                .toList();
        List<String> alreadyOpen = result.opened().stream()
                .filter(previouslyEnabled::contains)
                .toList();

        List<String> lines = new ArrayList<>();
        if (!newlyOpened.isEmpty()) {
            lines.add("已打开：" + String.join("、", newlyOpened) + "。下一轮请求会带上它们的完整参数说明。");
            appendToolSummaries(lines, newlyOpened);
        }
        if (!alreadyOpen.isEmpty()) {
            lines.add("以下扩展工具此前已打开，可直接调用（无需重复 enable_tools）：" + String.join("、", alreadyOpen) + "。");
            appendToolSummaries(lines, alreadyOpen);
        }
        if (!result.alreadyCore().isEmpty()) {
            lines.add("以下内置核心工具默认已就绪，可直接调用（无需再次 enable_tools）：" + String.join("、", result.alreadyCore()) + "。");
            appendToolSummaries(lines, result.alreadyCore());
        }

        // 已知但暂时用不了的工具要说清原因，拼错名字的交给后面单独提示。
        if (!result.unavailable().isEmpty()) {
            String details = result.unavailable().entrySet().stream()
                    .map(e -> e.getKey() + "（" + e.getValue() + "）")
                    .collect(Collectors.joining("；"));
            lines.add("以下工具当前不可用，未打开：" + details + "。");
        }
        appendUnknownTools(lines, result.unknown());
        if (lines.isEmpty()) {
            return "没有新打开的工具。请传入有效的扩展工具名，或使用 query 参数检索可用扩展工具。";
        }
        return String.join("\n", lines);
    }

    // 列出未找到的扩展工具名，并顺带提示当前真正可打开的扩展工具清单
    private void appendUnknownTools(List<String> lines, List<String> unknown) {
        if (unknown.isEmpty()) return;
        List<String> availableDeferred = registry.searchDeferred("*").stream()
                .filter(tool -> ToolRegistry.available(tool).available())
                .map(Tool::name)
                .toList();
        String hint = availableDeferred.isEmpty() ? "" : " 当前可打开的扩展工具：" + String.join("、", availableDeferred);
        lines.add("未找到以下工具：" + String.join("、", unknown) + "。" + hint);
    }

    // 给本次涉及的工具逐条附带参数名列表，让模型本轮就知道怎么传参
    private void appendToolSummaries(List<String> lines, List<String> toolNames) {
        for (String toolName : toolNames) {
            registry.find(toolName).ifPresent(tool -> lines.add("- " + toolName + parameterSummary(tool)));
        }
    }

    // 没传 names 时按 query 检索延迟工具，并拆成「可打开」和「当前不可用」两段展示
    private String searchResponse(String query) {
        String rawQuery = query == null ? "*" : query.strip();
        List<Tool> matches = registry.searchDeferred(rawQuery);
        if (matches.isEmpty()) return emptySearchResponse(rawQuery, query);

        // 先按可用性分组，避免把缺环境/未配置的工具混在可直接开启列表里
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

        // 先输出可用扩展工具，有不可用项再补一段说明原因
        StringBuilder out = new StringBuilder();
        if (!availableLines.isEmpty()) {
            out.append("可打开的扩展工具（传入 names 即可激活）：\n").append(String.join("\n", availableLines));
        }
        if (unavailableLines.isEmpty()) return out.toString();
        if (!out.isEmpty()) out.append("\n\n");
        out.append("当前不可用的扩展工具：\n").append(String.join("\n", unavailableLines));
        return out.toString();
    }

    // 扩展工具没搜到时，反查是不是已经默认就绪的核心工具，提醒模型直接调用别白找
    private String emptySearchResponse(String rawQuery, String query) {
        List<Tool> coreMatches = findMatchingCoreTools(rawQuery);
        if (coreMatches.isEmpty()) return "未找到匹配「" + (query == null ? "" : query.strip()) + "」的扩展工具。";
        String listed = coreMatches.stream()
                .map(tool -> "- " + tool.name() + parameterSummary(tool))
                .collect(Collectors.joining("\n"));
        return "「" + rawQuery + "」对应的以下内置核心工具默认已就绪，可直接调用（无需 enable_tools）：\n" + listed;
    }

    // 在非延迟的已暴露核心工具里按名称或描述做子串匹配
    private List<Tool> findMatchingCoreTools(String rawQuery) {
        if (rawQuery == null || rawQuery.isBlank() || "*".equals(rawQuery)) {
            return List.of();
        }
        String needle = rawQuery.toLowerCase(Locale.ROOT);
        return registry.availableTools().stream()
                .filter(tool -> !registry.isDeferred(tool.name())
                        && (tool.name().toLowerCase(Locale.ROOT).contains(needle)
                        || String.valueOf(tool.description()).toLowerCase(Locale.ROOT).contains(needle)))
                .toList();
    }

    // 提取工具参数顶层键名拼成简短提示
    private static String parameterSummary(Tool tool) {
        Map<String, Object> schema = tool.parameters();
        if (schema == null || !(schema.get("properties") instanceof Map<?, ?> props) || props.isEmpty()) {
            return "（无参数）";
        }
        String keys = props.keySet().stream().map(Object::toString).collect(Collectors.joining(", "));
        return "（参数：" + keys + "）";
    }

    // 取工具说明首行并截断到 100 字，防止大段描述撑爆搜索列表
    private static String firstLine(String text) {
        if (text == null || text.isBlank()) {
            return "扩展工具";
        }
        String line = text.lines().findFirst().orElse("").strip();
        return line.length() > SUMMARY_MAX_CHARS ? line.substring(0, SUMMARY_MAX_CHARS) + "…" : line;
    }
}
