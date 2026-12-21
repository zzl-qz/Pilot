package com.pilot.core.tool;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Predicate;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import com.pilot.core.message.ToolNames;
import com.pilot.core.model.ToolDefinition;
import com.pilot.kit.util.Checks;

/**
 * 工具注册表：按名称查找工具，并生成模型请求所需的工具定义。
 *
 * <p>{@link #find} 返回所有已注册工具（包括暂不可用的，执行层据此给出明确原因）；
 * {@link #definitions()} 与 {@link #names()} 只包含当前可用的工具，
 * 即「向模型声明的能力」以运行时实际握手结果为准，而不是以注册为准。
 */
public final class ToolRegistry implements AutoCloseable {
    private static final org.slf4j.Logger LOGGER = org.slf4j.LoggerFactory.getLogger(ToolRegistry.class);
    /**
     * 低频与按需工具不进首轮请求的 schema，保持日常高频正交原语（含 {@code manage_service}）在首轮稳定可调用、
     * 低频工具按需激活，既保护 KV 前缀缓存，又防止冷门工具撑大首轮上下文。
     */
    private static final Set<String> DEFERRED = Set.of(ToolNames.OFFICE, ToolNames.BROWSER, ToolNames.BROWSER_AGENT,
        ToolNames.RUN_E2E_SPEC, ToolNames.PROMOTE_GOAL, ToolNames.PREPARE_RUNTIME, "local_resources",
        "publish_artifact", "mcp_tools", "mcp_call", "remember", "read_memory", "lsp", "command_tasks",
        ToolNames.COMMAND_INPUT, "propose_skill", "install_skill", ToolNames.SEND_AGENT_MESSAGE, ToolNames.WAIT_AGENTS,
        ToolNames.CLOSE_AGENT, ToolNames.MERGE_AGENT_WORKTREE, ToolNames.COORDINATE_SESSION, ToolNames.DELEGATE_SESSION,
        ToolNames.SWARM_BOARD, ToolNames.RUN_PIPELINE, ToolNames.MAP_REDUCE, ToolNames.SEARCH_HISTORY,
        ToolNames.SEARCH_MEMORY, "read_task_history", "workspace_overview", "process_list", "read_attachment");

    /**
     * 主会话首轮延迟、但受 {@code AgentScope} 显式白名单约束的子代理与 review 模式仍可直接使用的工作区/搜索/扩展编辑工具。
     * 由主会话装配层通过 {@link #registerDeferred(Tool)} 登记，避免影响无 {@code enable_tools} 的窄白名单子代理。
     */
    public static final Set<String> SESSION_DEFERRED =
        CoreToolExposure.sessionDeferred(CoreToolExposure.EditMode.EDIT_AND_CREATE);
    private final Set<String> deferredNames = ConcurrentHashMap.newKeySet();
    private final ConcurrentMap<String, Tool> tools = new ConcurrentHashMap<>();
    private volatile Supplier<List<String>> declarationDenials = List::of;
    /** 阶段/运行期工具按注册顺序固定排在核心字母序之后、延迟激活工具之前，避免增删破坏核心工具 KV 前缀。 */
    private final CopyOnWriteArrayList<String> tailOrder = new CopyOnWriteArrayList<>();
    /**
     * 已启用的延迟工具，按激活顺序保存。
     * 顺序就是请求里的追加顺序：中途打开一个工具只在末尾新增一项，前面已有的定义一个字节都不动。
     */
    private final CopyOnWriteArrayList<String> enabled = new CopyOnWriteArrayList<>();
    private final CopyOnWriteArrayList<AutoCloseable> closeHooks = new CopyOnWriteArrayList<>();

    public record EnableResult(List<String> opened, Map<String, String> unavailable, List<String> alreadyCore,
        List<String> unknown) {
    }

    public ToolRegistry() {
        deferredNames.addAll(DEFERRED);
    }

    /** 子代理按自身作用域注册工具，只继承父表的动态声明规则，不共享工具实例或启用状态。 */
    public ToolRegistry(ToolRegistry parent) {
        this();
        if (parent != null) {
            declarationDenials = parent.declarationDenials;
        }
    }

    /** 仅裁剪模型看到的声明。执行仍用 find 查找原工具，依照当时的实际参数独立鉴权。 */
    public void withDeclarationDenials(Supplier<List<String>> rules) {
        declarationDenials = Objects.requireNonNull(rules, "rules must not be null");
    }

    /** 每次生成声明只取一次规则快照。带路径、命令或动作限定的规则不能据此排除整个工具。 */
    public Predicate<String> declarationFilter() {
        List<String> denied = declarationDenials.get();
        if (denied.isEmpty()) {
            return name -> true;
        }
        return name -> denied.stream().noneMatch(rule -> "*".equals(rule) || rule.equalsIgnoreCase(name));
    }

    public void register(Tool tool) {
        Objects.requireNonNull(tool, "tool must not be null");
        Tool previous = tools.putIfAbsent(tool.name(), tool);
        Checks.isTrue(previous == null, () -> new IllegalArgumentException("tool already registered: " + tool.name()));
    }

    /** 注册为尾部稳定段工具（如运行期/阶段性工具）：按注册顺序追加在核心字母序工具之后，不推移核心工具定义。 */
    public void registerTail(Tool tool) {
        register(tool);
        deferredNames.remove(tool.name());
        tailOrder.addIfAbsent(tool.name());
    }

    /** 注册为按需延迟加载工具（如动态 MCP/插件工具）：首次请求不带 schema，调用 enable_tools 或直接调用后公开。 */
    public void registerDeferred(Tool tool) {
        register(tool);
        tailOrder.remove(tool.name());
        deferredNames.add(tool.name());
    }

    public boolean isDeferred(String name) {
        return name != null && deferredNames.contains(name);
    }

    public Optional<Tool> find(String name) {
        return name == null ? Optional.empty() : Optional.ofNullable(tools.get(name));
    }

    /** Remove a run-specific tool that is superseded by a provider-native capability. */
    public Optional<Tool> remove(String name) {
        if (name == null) {
            return Optional.empty();
        }
        tailOrder.remove(name);
        enabled.remove(name);
        if (!DEFERRED.contains(name)) {
            deferredNames.remove(name);
        }
        return Optional.ofNullable(tools.remove(name));
    }

    /** 按条件批量剥离已注册与已启用的工具（例如只读分析/规划模式移除全部写工具）。 */
    public void removeIf(Predicate<Tool> predicate) {
        Objects.requireNonNull(predicate, "predicate must not be null");
        for (Tool tool : tools()) {
            if (predicate.test(tool)) {
                tools.remove(tool.name());
                tailOrder.remove(tool.name());
                enabled.remove(tool.name());
                if (!DEFERRED.contains(tool.name())) {
                    deferredNames.remove(tool.name());
                }
            }
        }
    }

    /** 全部已注册工具，含暂不可用的。 */
    public List<Tool> tools() {
        ArrayList<Tool> result = new ArrayList<>(tools.values());
        result.sort(Comparator.comparing(Tool::name));
        return List.copyOf(result);
    }

    /**
     * 当前可用、并且已经向模型公开 schema 的工具。
     *
     * <p>三段式稳定顺序：核心工具按名称升序在前，尾部注册工具按注册顺序居中，已启用的延迟工具按激活顺序追加在后。
     * 这样注册阶段/运行期工具或中途打开 {@code browser} 都只追加在尾部，不会把按字母序排的核心工具整体推移。
     */
    public List<Tool> availableTools() {
        Predicate<String> declared = declarationFilter();
        Set<String> tailSet = Set.copyOf(tailOrder);
        List<Tool> core = tools().stream().filter(tool -> !deferredNames.contains(tool.name())
            && !tailSet.contains(tool.name()) && declared.test(tool.name()) && listed(tool)).toList();
        List<Tool> tail = tailOrder.stream().filter(declared).map(tools::get)
            .filter(tool -> tool != null && !deferredNames.contains(tool.name()) && listed(tool)).toList();
        List<Tool> extended =
            enabled.stream().filter(declared).map(tools::get).filter(tool -> tool != null && listed(tool)).toList();
        return Stream.concat(Stream.concat(core.stream(), tail.stream()), extended.stream()).toList();
    }

    /** 把当前可用的延迟工具加入后续请求。未知或暂不可用的工具不会误报已打开。 */
    public List<String> enable(List<String> names) {
        return enableDetailed(names).opened();
    }

    /** 校验并开启指定的延迟工具，如实返回已打开、暂不可用、已为核心工具与未知名称四类结果。 */
    public EnableResult enableDetailed(List<String> names) {
        ArrayList<String> opened = new ArrayList<>();
        Map<String, String> unavailable = new LinkedHashMap<>();
        ArrayList<String> alreadyCore = new ArrayList<>();
        ArrayList<String> unknown = new ArrayList<>();
        if (names == null) {
            return new EnableResult(List.of(), Map.of(), List.of(), List.of());
        }
        Predicate<String> declared = declarationFilter();
        for (String name : names) {
            if (name == null || name.isBlank()) {
                continue;
            }
            String key = name.strip();
            Tool tool = tools.get(key);
            if (tool == null) {
                if (!unknown.contains(key)) {
                    unknown.add(key);
                }
                continue;
            }
            if (!declared.test(key)) {
                unavailable.putIfAbsent(key, "当前权限规则已拒绝该工具");
                continue;
            }
            Availability state = available(tool);
            if (!state.available()) {
                unavailable.putIfAbsent(key, state.reason());
                continue;
            }
            if (deferredNames.contains(key)) {
                enabled.addIfAbsent(key);
                if (!opened.contains(key)) {
                    opened.add(key);
                }
            } else if (!alreadyCore.contains(key)) {
                alreadyCore.add(key);
            }
        }
        return new EnableResult(List.copyOf(opened), Map.copyOf(unavailable), List.copyOf(alreadyCore),
            List.copyOf(unknown));
    }

    /** 按关键词搜索已注册的延迟工具（留空返回全部延迟工具）。 */
    public List<Tool> searchDeferred(String query) {
        String needle = query == null ? "" : query.strip().toLowerCase(Locale.ROOT);
        Predicate<String> declared = declarationFilter();
        List<Tool> allDeferred =
            tools().stream().filter(tool -> deferredNames.contains(tool.name()) && declared.test(tool.name())).toList();
        if (needle.isEmpty() || "*".equals(needle)) {
            return allDeferred;
        }
        String[] terms = needle.split("[\\s,，、/]+");
        ArrayList<Tool> matched = new ArrayList<>();
        for (Tool tool : allDeferred) {
            String hay = (tool.name() + " " + Objects.toString(tool.description(), "")).toLowerCase(Locale.ROOT);
            boolean hit = hay.contains(needle);
            if (!hit) {
                for (String term : terms) {
                    if (!term.isBlank() && hay.contains(term)) {
                        hit = true;
                        break;
                    }
                }
            }
            if (hit) {
                matched.add(tool);
            }
        }
        return List.copyOf(matched);
    }

    /** 模型直接调用了还没公开的延迟工具时，当场打开，这一次调用照常执行。 */
    public void enableIfDeferred(String name) {
        if (name == null || !deferredNames.contains(name)) {
            return;
        }
        Tool tool = tools.get(name);
        if (tool != null && declarationFilter().test(name) && available(tool).available()) {
            enabled.addIfAbsent(name);
        }
    }

    /** 本会话已启用的延迟工具，按激活顺序；上层在续跑时原样回灌 {@link #enable(List)}。 */
    public List<String> enabledDeferredTools() {
        return List.copyOf(enabled);
    }

    private boolean listed(Tool tool) {
        if (!available(tool).available()) {
            return false;
        }
        return !deferredNames.contains(tool.name()) || enabled.contains(tool.name());
    }

    /** 已注册但当前不可用的工具及原因，供系统提示词和界面说明缺口。 */
    public Map<String, String> unavailable() {
        Map<String, String> result = new LinkedHashMap<>();
        for (Tool tool : tools()) {
            Availability availability = available(tool);
            if (!availability.available()) {
                result.put(tool.name(), availability.reason());
            }
        }
        return Map.copyOf(result);
    }

    /**
     * 工具定义按 {@link #availableTools()} 的两段顺序输出：核心工具名称升序在前，已启用延迟工具按激活顺序在后。
     * 相同工具集的请求体因此稳定（便于缓存与测试）。
     */
    public List<ToolDefinition> definitions() {
        return availableTools().stream()
            .map(tool -> new ToolDefinition(tool.name(), tool.description(), tool.parameters())).toList();
    }

    /** 当前可用的工具名，供系统提示词按工具过滤依赖段落。 */
    public Set<String> names() {
        return availableTools().stream().map(Tool::name).collect(Collectors.toUnmodifiableSet());
    }

    public Map<String, Tool> asMap() {
        return Map.copyOf(tools);
    }

    /** 登记注册表关闭时需一并释放的关联资源（如临时 LSP 管理器）。 */
    public void onClose(AutoCloseable hook) {
        if (hook != null) {
            closeHooks.add(hook);
        }
    }

    /** 迁移子视图派生的关闭钩子。 */
    public void copyCloseHooksFrom(ToolRegistry source) {
        if (source != null && source != this) {
            closeHooks.addAll(source.closeHooks);
        }
    }

    @Override
    public void close() {
        for (AutoCloseable hook : closeHooks) {
            try {
                hook.close();
            } catch (Exception error) {
                LOGGER.warn("释放工具关闭钩子失败", error);
            }
        }
        closeHooks.clear();
    }

    /** 能力探测抛异常按不可用处理：宁可少声明，也不能让注册表读取失败拖垮请求。 */
    public static Availability available(Tool tool) {
        try {
            Availability availability = tool.availability();
            return availability == null ? Availability.ready() : availability;
        } catch (RuntimeException e) {
            return Availability.unavailable("能力探测失败：" + e.getMessage());
        }
    }
}
