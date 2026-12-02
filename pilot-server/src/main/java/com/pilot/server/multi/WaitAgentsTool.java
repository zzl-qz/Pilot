package com.pilot.server.multi;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;

import com.pilot.core.message.ToolNames;
import com.pilot.core.tool.Tool;
import com.pilot.core.tool.ToolResult;
import com.pilot.core.tool.ToolSchemas;

/**
 * {@code wait_agents}：等待一个或多个后台子代理完成并汇总回收结果。
 */
public final class WaitAgentsTool implements Tool {
    private final SubagentService service;
    private final SubagentService.RunContext context;

    public WaitAgentsTool(SubagentService service, SubagentService.RunContext context) {
        this.service = Objects.requireNonNull(service, "service must not be null");
        this.context = Objects.requireNonNull(context, "context must not be null");
    }

    @Override
    public String name() {
        return ToolNames.WAIT_AGENTS;
    }

    @Override
    public Map<String, Object> parameters() {
        Map<String, Object> props = new LinkedHashMap<>();
        props.put("agent_ids", Map.of("type", "array", "items", Map.of("type", "string"), "description",
            "要等待的子代理 ID 列表；留空表示等待当前会话全部运行中的后台子代理"));
        props.put("timeout_seconds",
            Map.of("type", "integer", "minimum", 1, "maximum", 600, "default", 120, "description", "最长等待秒数（默认 120）"));
        props.put("mode",
            Map.of("type", "string", "enum", List.of("all", "any"), "description", "all = 等全部完成（默认）；any = 任意一个完成即返回"));
        return ToolSchemas.object(props, List.of());
    }

    @Override
    public boolean readOnly() {
        return true;
    }

    @Override
    public String execute(Map<String, Object> args) {
        return executeResult(args).text();
    }

    @Override
    public ToolResult executeResult(Map<String, Object> args) {
        List<String> ids = parseIds(args == null ? null : args.get("agent_ids"));
        int timeout = parseInt(args == null ? null : args.get("timeout_seconds"), 120);
        boolean waitAny = "any".equalsIgnoreCase(args == null ? "" : SubagentSupport.text(args.get("mode")));
        return service.waitAgents(context, ids, timeout, waitAny);
    }

    private static List<String> parseIds(Object raw) {
        if (raw instanceof Collection<?> list) {
            List<String> out = new ArrayList<>();
            for (Object item : list) {
                String text = SubagentSupport.text(item);
                if (!text.isEmpty()) {
                    out.add(text);
                }
            }
            return out;
        }
        String single = SubagentSupport.text(raw);
        return single.isEmpty() ? List.of() : List.of(single);
    }

    private static int parseInt(Object raw, int fallback) {
        if (raw instanceof Number n) {
            return n.intValue();
        }
        String text = SubagentSupport.text(raw).toLowerCase(Locale.ROOT);
        if (text.isEmpty()) {
            return fallback;
        }
        try {
            return Integer.parseInt(text);
        } catch (NumberFormatException e) {
            return fallback;
        }
    }
}
