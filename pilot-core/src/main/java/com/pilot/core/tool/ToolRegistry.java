package com.pilot.core.tool;

import com.pilot.core.message.ToolNames;
import com.pilot.core.model.ToolDefinition;
import com.pilot.kit.util.Checks;
import com.pilot.kit.util.Copies;
import lombok.extern.slf4j.Slf4j;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Predicate;
import java.util.function.Supplier;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * 工具注册表：按名称查找工具，并按运行时可用性与三段稳定顺序生成模型工具定义
 * <p>
 * {@link #find} 返回全部已注册工具（含暂不可用者，供执行层返回明确原因）；
 * {@link #definitions()} 与 {@link #names()} 仅包含当前可用且已向模型公开的工具。
 */
@Slf4j
public class ToolRegistry implements AutoCloseable {

    /**
     * 低频与按需工具默认延迟加载，不进首轮请求 schema，以保护 KV 前缀缓存并控制首轮上下文体量
     */
    private static final Set<String> DEFERRED = Set.of(
            ToolNames.OFFICE, ToolNames.BROWSER, ToolNames.BROWSER_AGENT,
            ToolNames.RUN_E2E_SPEC, ToolNames.PROMOTE_GOAL, ToolNames.PREPARE_RUNTIME,
            "local_resources", "publish_artifact", "mcp_tools", "mcp_call",
            "remember", "read_memory", "lsp", "command_tasks", ToolNames.COMMAND_INPUT,
            "propose_skill", "install_skill", ToolNames.SEND_AGENT_MESSAGE, ToolNames.WAIT_AGENTS,
            ToolNames.CLOSE_AGENT, ToolNames.MERGE_AGENT_WORKTREE, ToolNames.COORDINATE_SESSION,
            ToolNames.DELEGATE_SESSION, ToolNames.SWARM_BOARD, ToolNames.RUN_PIPELINE,
            ToolNames.MAP_REDUCE, ToolNames.SEARCH_HISTORY, ToolNames.SEARCH_MEMORY,
            "read_task_history", "workspace_overview", "process_list", "read_attachment");

    /**
     * 主会话首轮延迟、但窄白名单子代理与 review 模式仍可直接使用的扩展工具集
     */
    public static final Set<String> SESSION_DEFERRED =
            CoreToolExposure.sessionDeferred(CoreToolExposure.EditMode.EDIT_AND_CREATE);

    private static final Pattern SEARCH_TERM_SEP = Pattern.compile("[\\s,，、/]+"); // 延迟工具搜索词分隔符

    private final Set<String> deferredNames = ConcurrentHashMap.newKeySet(); // 当前标记为延迟加载的工具名
    private final ConcurrentMap<String, Tool> tools = new ConcurrentHashMap<>(); // 工具名 -> 已注册工具实例
    private volatile Supplier<List<String>> declarationDenials = List::of; // 动态声明拒绝规则快照提供器
    private final CopyOnWriteArrayList<String> tailOrder = new CopyOnWriteArrayList<>(); // 尾部稳定段工具注册顺序
    private final CopyOnWriteArrayList<String> enabled = new CopyOnWriteArrayList<>(); // 已启用延迟工具的激活顺序
    private final CopyOnWriteArrayList<AutoCloseable> closeHooks = new CopyOnWriteArrayList<>(); // 关闭时释放的关联资源

    /**
     * 延迟工具开启结果：分别记录已打开、暂不可用、已为核心工具与未知名称四类状态
     */
    public record EnableResult(
            List<String> opened,
            Map<String, String> unavailable,
            List<String> alreadyCore,
            List<String> unknown) {

        public EnableResult {
            opened = Copies.list(opened);
            unavailable = Copies.map(unavailable);
            alreadyCore = Copies.list(alreadyCore);
            unknown = Copies.list(unknown);
        }
    }

    public ToolRegistry() {
        deferredNames.addAll(DEFERRED);
    }

    /**
     * 创建子注册表：仅继承父表的动态声明规则，不共享工具实例或启用状态
     */
    public ToolRegistry(ToolRegistry parent) {
        this();
        if (parent != null) {
            declarationDenials = parent.declarationDenials;
        }
    }

    /**
     * 配置声明级拒绝规则；仅裁剪模型看到的声明，执行层仍通过 {@link #find} 查工具并独立鉴权
     */
    public void withDeclarationDenials(Supplier<List<String>> rules) {
        declarationDenials = Checks.isNotNull(rules, "rules 不能为空");
    }

    /**
     * 获取本次声明快照过滤谓词；带路径、命令或动作限定的条件规则不排除整个工具
     */
    public Predicate<String> declarationFilter() {
        List<String> denied = declarationDenials.get();
        if (denied.isEmpty()) {
            return name -> true;
        }
        return name -> denied.stream().noneMatch(rule -> "*".equals(rule) || rule.equalsIgnoreCase(name));
    }

    public void register(Tool tool) {
        Checks.isNotNull(tool, "tool 不能为空");
        Tool previous = tools.putIfAbsent(tool.name(), tool);
        Checks.isTrue(previous == null, "工具已重复注册：" + tool.name());
    }

    /**
     * 注册为尾部稳定段工具（如运行期/阶段性工具）：按注册顺序追加在核心字母序工具之后，不推移核心工具前缀
     */
    public void registerTail(Tool tool) {
        register(tool);
        deferredNames.remove(tool.name());
        tailOrder.addIfAbsent(tool.name());
    }

    /**
     * 注册为按需延迟加载工具（如动态 MCP/插件工具）：首次请求不带 schema，调用 enable_tools 或直调后公开
     */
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

    /**
     * 移除被厂商原生能力替代或不再需要的已注册工具
     */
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

    /**
     * 按条件批量剥离已注册与已启用的工具（如只读分析/规划模式移除全部写工具）
     */
    public void removeIf(Predicate<Tool> predicate) {
        Checks.isNotNull(predicate, "predicate 不能为空");
        for (Tool tool : tools()) {
            if (predicate.test(tool)) {
                remove(tool.name());
            }
        }
    }

    /**
     * 返回全部已注册工具（按名称升序，含暂不可用者）
     */
    public List<Tool> tools() {
        List<Tool> result = new ArrayList<>(tools.values());
        result.sort(Comparator.comparing(Tool::name));
        return List.copyOf(result);
    }

    /**
     * 返回当前可用且已向模型公开 schema 的工具列表
     * <p>
     * 保持三段式稳定顺序：核心工具按名称升序在前，尾部注册工具按注册顺序居中，
     * 已启用延迟工具按激活顺序追加在后，避免增删阶段工具或中途激活延迟工具推移核心 KV 前缀。
     */
    public List<Tool> availableTools() {
        Predicate<String> declared = declarationFilter();
        Set<String> tailSet = Set.copyOf(tailOrder);

        // 1. 核心段：非延迟、非尾部，按名称升序稳定输出
        List<Tool> core = tools().stream()
                .filter(tool -> !deferredNames.contains(tool.name())
                        && !tailSet.contains(tool.name())
                        && declared.test(tool.name())
                        && listed(tool))
                .toList();

        // 2. 尾部稳定段：按注册顺序固定排在核心段之后
        List<Tool> tail = tailOrder.stream()
                .filter(declared)
                .map(tools::get)
                .filter(tool -> tool != null && !deferredNames.contains(tool.name()) && listed(tool))
                .toList();

        // 3. 扩展段：已启用的延迟工具按激活顺序追加在末尾
        List<Tool> extended = enabled.stream()
                .filter(declared)
                .map(tools::get)
                .filter(tool -> tool != null && listed(tool))
                .toList();

        return Stream.concat(Stream.concat(core.stream(), tail.stream()), extended.stream()).toList();
    }

    /**
     * 把当前可用的延迟工具加入后续请求；未知或暂不可用工具不会误报已打开
     */
    public List<String> enable(List<String> names) {
        return enableDetailed(names).opened();
    }

    /**
     * 校验并开启指定延迟工具，如实返回已打开、暂不可用、已为核心工具与未知名称四类结果
     */
    public EnableResult enableDetailed(List<String> names) {
        if (names == null) return new EnableResult(List.of(), Map.of(), List.of(), List.of());

        // 逐个按「不存在 -> 声明规则拒绝 -> 运行时不可用 -> 延迟工具打开 / 已为核心工具」分类归档
        Set<String> opened = new LinkedHashSet<>();
        Map<String, String> unavailable = new LinkedHashMap<>();
        Set<String> alreadyCore = new LinkedHashSet<>();
        Set<String> unknown = new LinkedHashSet<>();
        Predicate<String> declared = declarationFilter();

        for (String name : names) {
            if (name == null || name.isBlank()) continue;
            String key = name.strip();
            Tool tool = tools.get(key);
            if (tool == null) {
                unknown.add(key);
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
                opened.add(key);
            } else {
                alreadyCore.add(key);
            }
        }
        return new EnableResult(List.copyOf(opened), unavailable, List.copyOf(alreadyCore), List.copyOf(unknown));
    }

    /**
     * 按关键词搜索已注册的延迟工具（留空或 * 返回全部延迟工具）
     */
    public List<Tool> searchDeferred(String query) {
        // 先筛出声明规则允许暴露的全部延迟工具，空串或 * 直接全量返回
        String needle = Copies.trimmed(query).toLowerCase(Locale.ROOT);
        Predicate<String> declared = declarationFilter();
        List<Tool> allDeferred = tools().stream()
                .filter(tool -> deferredNames.contains(tool.name()) && declared.test(tool.name()))
                .toList();
        if (needle.isEmpty() || "*".equals(needle)) {
            return allDeferred;
        }

        // 把查询按中英文分隔符拆词，命中工具名或描述里的任一词即纳入结果
        String[] terms = SEARCH_TERM_SEP.split(needle);
        List<Tool> matched = new ArrayList<>();
        for (Tool tool : allDeferred) {
            String hay = (tool.name() + " " + Copies.text(tool.description())).toLowerCase(Locale.ROOT);
            if (matchesAnyTerm(hay, needle, terms)) {
                matched.add(tool);
            }
        }
        return List.copyOf(matched);
    }

    /**
     * 模型直接调用尚未公开的延迟工具时当场打开，本次调用照常执行
     */
    public void enableIfDeferred(String name) {
        if (name == null || !deferredNames.contains(name)) {
            return;
        }
        Tool tool = tools.get(name);
        if (tool != null && declarationFilter().test(name) && available(tool).available()) {
            enabled.addIfAbsent(name);
        }
    }

    /**
     * 返回本会话已启用的延迟工具（按激活顺序），供上层续跑时回灌 {@link #enable(List)}
     */
    public List<String> enabledDeferredTools() {
        return List.copyOf(enabled);
    }

    /**
     * 返回已注册但当前不可用的工具及原因，供系统提示词与界面展示能力缺口
     */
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
     * 按 {@link #availableTools()} 的三段稳定顺序输出工具定义，保证相同工具集请求体一致
     */
    public List<ToolDefinition> definitions() {
        return availableTools().stream()
                .map(tool -> new ToolDefinition(tool.name(), tool.description(), tool.parameters()))
                .toList();
    }

    /**
     * 返回当前可用工具名称集合，供系统提示词按工具过滤依赖段落
     */
    public Set<String> names() {
        return availableTools().stream().map(Tool::name).collect(Collectors.toUnmodifiableSet());
    }

    public Map<String, Tool> asMap() {
        return Map.copyOf(tools);
    }

    /**
     * 登记注册表关闭时需一并释放的关联资源（如临时 LSP 管理器）
     */
    public void onClose(AutoCloseable hook) {
        if (hook != null) {
            closeHooks.add(hook);
        }
    }

    /**
     * 迁移子视图派生的关闭钩子
     */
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
                log.warn("释放工具关闭钩子失败", error);
            }
        }
        closeHooks.clear();
    }

    /**
     * 探测工具可用性；探测抛异常按不可用处理，避免单工具探测失败拖垮整次请求
     */
    public static Availability available(Tool tool) {
        try {
            Availability availability = tool.availability();
            return availability == null ? Availability.ready() : availability;
        } catch (RuntimeException e) {
            return Availability.unavailable("能力探测失败：" + e.getMessage());
        }
    }

    // 仅当工具当前可用且（不是延迟工具或已被显式开启）时才向模型公开 schema
    private boolean listed(Tool tool) {
        if (!available(tool).available()) {
            return false;
        }
        return !deferredNames.contains(tool.name()) || enabled.contains(tool.name());
    }

    // 整串或任意拆词命中即算匹配
    private static boolean matchesAnyTerm(String hay, String fullNeedle, String[] terms) {
        if (hay.contains(fullNeedle)) {
            return true;
        }
        for (String term : terms) {
            if (!term.isBlank() && hay.contains(term)) {
                return true;
            }
        }
        return false;
    }
}
