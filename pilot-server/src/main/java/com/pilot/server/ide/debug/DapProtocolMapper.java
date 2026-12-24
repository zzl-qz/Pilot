package com.pilot.server.ide.debug;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import com.pilot.server.ide.debug.DebugAdapter.StepKind;
import com.pilot.server.ide.debug.DebugModels.BreakpointResult;
import com.pilot.server.ide.debug.DebugModels.BreakpointSpec;
import com.pilot.server.ide.debug.DebugModels.DebugSessionState;
import com.pilot.server.ide.debug.DebugModels.DebugThread;
import com.pilot.server.ide.debug.DebugModels.StackFrameInfo;
import com.pilot.server.ide.debug.DebugModels.VariableInfo;

import lombok.Getter;
import tools.jackson.databind.JsonNode;

/**
 * DAP 协议报文构造与 JSON 领域映射工具：负责初始化参数、异常过滤器识别、断点载荷准备与线程/栈帧/作用域/变量映射。
 */
final class DapProtocolMapper {

    private DapProtocolMapper() {
    }

    @Getter
    static class ScopeRef {

        private final String name; // 作用域展示名称
        private final int variablesReference; // 作用域变量容器引用号
        private final boolean expensive; // 是否标记为高开销作用域

        ScopeRef(String name, int variablesReference, boolean expensive) {
            this.name = name;
            this.variablesReference = variablesReference;
            this.expensive = expensive;
        }
    }

    @Getter
    static class ExceptionFilters {

        private final String caughtFilterId; // 已捕获异常过滤器标识
        private final String uncaughtFilterId; // 未捕获异常过滤器标识

        ExceptionFilters(String caughtFilterId, String uncaughtFilterId) {
            this.caughtFilterId = caughtFilterId;
            this.uncaughtFilterId = uncaughtFilterId;
        }
    }

    @Getter
    static class PreparedBreakpoints {

        private final List<Map<String, Object>> wireBreakpoints; // 发送给 DAP 适配器的有效断点载荷
        private final List<BreakpointSpec> enabledSpecs; // 已启用断点列表
        private final List<BreakpointResult> disabledResults; // 禁用或非法行号的预生成结果

        PreparedBreakpoints(List<Map<String, Object>> wireBreakpoints, List<BreakpointSpec> enabledSpecs,
            List<BreakpointResult> disabledResults) {
            this.wireBreakpoints = wireBreakpoints;
            this.enabledSpecs = enabledSpecs;
            this.disabledResults = disabledResults;
        }
    }

    static Map<String, Object> buildInitializeArguments() {
        return Map.of("clientID", "pilot-ide", "clientName", "Pilot IDE", "adapterID", "pilot-dap", "pathFormat",
            "path", "linesStartAt1", true, "columnsStartAt1", true, "supportsVariableType", true);
    }

    /** 调试器对捕获和未捕获异常的叫法不同，优先用它在握手时给的名字。 */
    static ExceptionFilters detectExceptionFilters(JsonNode caps, String defaultCaught, String defaultUncaught) {
        String caught = defaultCaught;
        String uncaught = defaultUncaught;
        JsonNode filters = caps.path("exceptionBreakpointFilters");
        if (!filters.isArray()) return new ExceptionFilters(caught, uncaught);
        for (JsonNode item : filters) {
            String id = item.path("filter").asString("");
            // 只在比较时忽略大小写，发回去时仍要用对方原来的 ID。
            String lower = id.toLowerCase(Locale.ROOT);
            if ("all".equals(lower) || "raised".equals(lower) || "caught".equals(lower)) {
                caught = id;
            } else if ("uncaught".equals(lower) || "unhandled".equals(lower)) {
                uncaught = id;
            }
        }
        return new ExceptionFilters(caught, uncaught);
    }

    /** 只把有效且启用的断点发给调试器，其他断点也要向编辑器说明状态。 */
    static PreparedBreakpoints prepareBreakpoints(String normRel, List<BreakpointSpec> specs) {
        List<Map<String, Object>> wireBps = new ArrayList<>();
        List<BreakpointSpec> enabled = new ArrayList<>();
        List<BreakpointResult> disabled = new ArrayList<>();
        for (BreakpointSpec spec : specs == null ? List.<BreakpointSpec>of() : specs) {
            if (spec.line() < 1 || !spec.isEnabled()) {
                disabled.add(new BreakpointResult("dap-bp-disabled-" + spec.line(), normRel, spec.line(), false,
                    spec.line() < 1 ? "无效行号" : "已禁用"));
                continue;
            }
            // 两份列表保持同一顺序，回包里按位置找回原来的断点。
            enabled.add(spec);
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("line", spec.line());
            if (spec.hasCondition()) {
                item.put("condition", spec.condition());
            }
            if (spec.hasLogMessage()) {
                item.put("logMessage", spec.logMessage());
            }
            wireBps.add(item);
        }
        return new PreparedBreakpoints(List.copyOf(wireBps), List.copyOf(enabled), List.copyOf(disabled));
    }

    /** 有些调试器用同一个选项覆盖两类异常，这时只发一次。 */
    static List<String> buildExceptionFilters(boolean caught, boolean uncaught, String caughtFilterId,
        String uncaughtFilterId) {
        List<String> filters = new ArrayList<>();
        if (caught) {
            filters.add(caughtFilterId);
        }
        if (uncaught && !filters.contains(uncaughtFilterId)) {
            filters.add(uncaughtFilterId);
        }
        return List.copyOf(filters);
    }

    /** 有具体栈帧时在该帧里求值，没指定就让调试器决定上下文。 */
    static Map<String, Object> buildEvaluateArguments(String expression, int frameId) {
        Map<String, Object> args = new LinkedHashMap<>();
        args.put("expression", expression.strip());
        args.put("context", "repl");
        if (frameId >= 0) {
            args.put("frameId", frameId);
        }
        return args;
    }

    static String mapStepCommand(StepKind kind) {
        return switch (kind) {
            case OVER -> "next";
            case INTO -> "stepIn";
            case OUT -> "stepOut";
        };
    }

    /** 优先按名称找变量所在的范围，找不到时选第一个能展开的范围。 */
    static int findScopeRef(List<ScopeRef> scopes, String scopeName) {
        int matched = findNamedScopeRef(scopes, scopeName);
        if (matched > 0) return matched;
        for (ScopeRef scope : scopes) {
            if (scope.getVariablesReference() > 0) return scope.getVariablesReference();
        }
        return -1;
    }

    private static int findNamedScopeRef(List<ScopeRef> scopes, String scopeName) {
        if (scopeName == null || scopeName.isBlank()) return -1;
        String target = scopeName.strip();
        for (ScopeRef scope : scopes) {
            if (scope.getVariablesReference() > 0 && scope.getName().equalsIgnoreCase(target)) {
                return scope.getVariablesReference();
            }
        }
        return -1;
    }

    /** 调试器可能把断点移到最近的可执行行，回给编辑器时以实际行号为准。 */
    static List<BreakpointResult> mapBreakpointResults(String normRel, List<BreakpointSpec> enabled, JsonNode returned,
        List<BreakpointResult> seed) {
        List<BreakpointResult> out = new ArrayList<>(seed);
        for (int i = 0; i < enabled.size(); i++) {
            BreakpointSpec spec = enabled.get(i);
            JsonNode node = returned.isArray() && i < returned.size() ? returned.get(i) : null;
            String id = node != null && !node.path("id").isMissingNode() ? node.path("id").asString("dap-bp-" + i)
                : "dap-bp-" + normRel + ":" + spec.line();
            int line = node != null ? node.path("line").asInt(spec.line()) : spec.line();
            boolean verified = node == null || node.path("verified").asBoolean(true);
            String msg = node != null ? node.path("message").asString(null) : null;
            out.add(new BreakpointResult(id, normRel, line, verified, msg));
        }
        return List.copyOf(out);
    }

    /** 通过上次暂停事件的线程 ID 标出当前线程，不能假定它排在第一位。 */
    static List<DebugThread> mapThreads(JsonNode arr, int pausedThreadId, DebugSessionState state) {
        if (!arr.isArray()) {
            return List.of();
        }
        List<DebugThread> out = new ArrayList<>(arr.size());
        for (JsonNode t : arr) {
            int id = t.path("id").asInt(1);
            boolean current = id == pausedThreadId;
            out.add(new DebugThread(String.valueOf(id), t.path("name").asString("thread-" + id), state.wire(),
                state == DebugSessionState.PAUSED && current, current));
        }
        return List.copyOf(out);
    }

    /** 保留调试器返回的栈帧 ID，后面展开变量仍得用它。 */
    static List<StackFrameInfo> mapFrames(JsonNode arr, Path workspaceRoot) {
        if (!arr.isArray()) {
            return List.of();
        }
        List<StackFrameInfo> out = new ArrayList<>(arr.size());
        for (JsonNode sf : arr) {
            int fid = sf.path("id").asInt(0);
            String rawPath = sf.path("source").path("path").asString(sf.path("source").path("name").asString(""));
            // 能定位到项目里的源码才转成相对路径，否则保留原始名字供查看。
            Path resolved = DebugPathSupport.fromFileUrl(rawPath);
            String rel = resolved == null ? null : DebugPathSupport.toRelativePath(workspaceRoot, resolved);
            out.add(new StackFrameInfo(String.valueOf(fid), sf.path("name").asString("frame"), "",
                rel != null ? rel : rawPath, sf.path("line").asInt(0), rel != null));
        }
        return List.copyOf(out);
    }

    /** 先拿各组变量的引用，是否值得立刻展开由调用方根据读取代价决定。 */
    static List<ScopeRef> mapScopes(JsonNode arr) {
        if (!arr.isArray()) {
            return List.of();
        }
        List<ScopeRef> out = new ArrayList<>(arr.size());
        for (JsonNode s : arr) {
            out.add(new ScopeRef(s.path("name").asString("Locals"), s.path("variablesReference").asInt(0),
                s.path("expensive").asBoolean(false)));
        }
        return List.copyOf(out);
    }

    /** 引用号大于 0 才能继续展开，普通值无需再向调试器请求子项。 */
    static List<VariableInfo> mapVariables(JsonNode arr) {
        if (!arr.isArray()) {
            return List.of();
        }
        List<VariableInfo> out = new ArrayList<>(arr.size());
        for (JsonNode v : arr) {
            int childRef = v.path("variablesReference").asInt(0);
            out.add(new VariableInfo(v.path("name").asString(""), v.path("value").asString(""),
                v.path("type").asString("unknown"), childRef > 0 ? String.valueOf(childRef) : null, childRef > 0));
        }
        return List.copyOf(out);
    }

    static int parseIntOrDefault(String raw, int fallback) {
        if (raw == null || raw.isBlank()) {
            return fallback;
        }
        try {
            return Integer.parseInt(raw.strip());
        } catch (NumberFormatException e) {
            return fallback;
        }
    }
}
