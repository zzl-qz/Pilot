package com.pilot.server.compat;

import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;

import com.pilot.core.contract.Contracts;
import com.pilot.core.hook.Hooks;
import com.pilot.core.mcp.McpManager;
import com.pilot.core.mcp.McpServerConfig;
import com.pilot.core.mcp.McpToolInfo;
import com.pilot.core.mcp.McpTrustStore;
import com.pilot.core.message.ToolNames;
import com.pilot.core.session.SessionService;
import com.pilot.core.session.model.Session;
import com.pilot.core.skill.SkillCatalog;
import com.pilot.core.skill.SkillManifest;
import com.pilot.core.skill.SkillProblem;
import com.pilot.core.skill.SkillSource;
import com.pilot.kit.util.Checks;
import com.pilot.kit.util.Copies;
import com.pilot.server.config.AgentProperties;
import com.pilot.server.skill.SkillService;

/**
 * 升级前插件能力只读体检服务：统一汇总 MCP 服务器、技能与钩子的兼容状态（ok / changed / broken / unknown），
 * 全程不启动 MCP 进程、不执行钩子且不写入任何配置。
 */
@Service
public class PluginCompatService {

    public static final String OK = "ok";
    public static final String CHANGED = "changed";
    public static final String BROKEN = "broken";
    public static final String UNKNOWN = "unknown";

    private static final int MAX_HOOK_COMMAND_CHARS = 60; // 钩子展示标签允许的最大命令预览长度
    private static final Set<String> FALLBACK_TOOL_NAMES = Set.of(ToolNames.READ_FILE, ToolNames.LIST_DIR,
        ToolNames.GLOB_FILES, ToolNames.SEARCH_TEXT, ToolNames.EDIT_FILE, ToolNames.CREATE_FILE, ToolNames.APPLY_PATCH,
        ToolNames.RUN_COMMAND, ToolNames.WEB_SEARCH, ToolNames.WEB_FETCH, ToolNames.UPDATE_PLAN); // 工具注册表不可用时的常见内置工具兜底集合

    /**
     * @param details   供界面展开的具体条目，例如「工具 X 已不在服务器声明的清单里」
     * @param contracts 这一项声明的契约（{@code id@major}）；没有声明时为空
     */
    public record Item(String kind, String name, String source, String status, String reason, List<String> details,
        List<String> contracts) {
        public Item {
            details = Copies.list(details);
            contracts = Copies.list(contracts);
        }

        /** 只有类型与名字的最小项，供不涉及契约的来源使用。 */
        public Item(String kind, String name, String source, String status, String reason, List<String> details) {
            this(kind, name, source, status, reason, details, List.of());
        }
    }

    public record Counts(int ok, int changed, int broken, int unknown) {
    }

    public record Report(Instant generatedAt, String workspace, Counts counts, List<Item> items, String markdown) {
    }

    private final SessionService sessions; // 会话查询服务（解析目标工作区）
    private final WorkspaceToolLookup toolFactory; // 工作区路径解析与已注册工具名查询接口
    private final SkillService skills; // 技能目录服务（可选，为空或禁用时跳过技能检查）
    private final AgentProperties agentProperties; // 默认工作区回退配置
    private final ObjectProvider<McpManager> mcpManager; // 可选 MCP 管理器延迟提供者

    public PluginCompatService(SessionService sessions, WorkspaceToolLookup toolFactory, SkillService skills,
        AgentProperties agentProperties, ObjectProvider<McpManager> mcpManager) {
        this.sessions = Checks.isNotNull(sessions, "SessionService 不能为空");
        this.toolFactory = Checks.isNotNull(toolFactory, "WorkspaceToolLookup 不能为空");
        this.skills = skills;
        this.agentProperties = Checks.isNotNull(agentProperties, "AgentProperties 不能为空");
        this.mcpManager = mcpManager;
    }

    /** 检查指定会话所在工作区的 MCP、技能与钩子兼容情况并生成结构化与 Markdown 报告。 */
    public Report inspect(String sessionId) {
        Path workspace = workspaceOf(sessionId);
        Set<String> toolNames = currentToolNames(workspace);

        // 汇总 MCP、技能与钩子三类检查项，并按类型与名称稳定排序
        List<Item> items = new ArrayList<>();
        items.addAll(mcpItems(workspace));
        items.addAll(skillItems(workspace, toolNames));
        items.addAll(hookItems(workspace, toolNames));
        items.sort(Comparator.comparing(Item::kind).thenComparing(Item::name));
        return new Report(Instant.now(), workspace.toString(), counts(items), List.copyOf(items), markdown(items));
    }

    /** 只对照当前工作区的信任记录，不为检查兼容性临时启动服务。 */
    private List<Item> mcpItems(Path workspace) {
        McpManager manager = mcpManager == null ? null : mcpManager.getIfAvailable();
        if (manager == null || manager.trustStore() == null) {
            return List.of();
        }
        Map<String, McpServerConfig> servers = manager.servers(workspace);
        McpTrustStore trustStore = manager.trustStore();
        List<Item> items = new ArrayList<>();
        for (McpServerConfig config : servers.values()) {
            items.add(inspectMcpServer(workspace, manager, trustStore, config));
        }
        return items;
    }

    /** 先比对启动命令，再看以前批准过的工具有没有变更或消失。 */
    private Item inspectMcpServer(Path workspace, McpManager manager, McpTrustStore trustStore,
        McpServerConfig config) {
        String name = config.name();
        McpTrustStore.ServerTrust trust = trustStore.record(workspace, name).orElse(null);
        if (trust == null) {
            return new Item("mcp", name, "workspace", OK, "尚未信任；首次启动会请求批准，不会被升级影响", List.of());
        }
        if (!trust.configHash().equals(McpTrustStore.hash(config))) {
            return new Item("mcp", name, "workspace", CHANGED, "启动命令与已信任的版本不同；下次启动会重新请求批准", List.of());
        }
        if (trust.tools().isEmpty()) {
            return new Item("mcp", name, "workspace", UNKNOWN, "已信任但还没有观测过工具清单；下一次启动才会钉住", List.of());
        }
        if (!manager.running(workspace, name)) {
            return new Item("mcp", name, "workspace", UNKNOWN, "服务器当前未运行，无法比对工具定义", List.of());
        }

        // 比对运行期观测到的工具哈希与本地已钉住记录，识别新增、定义变化与消失的工具
        List<McpToolInfo> observed = manager.knownTools(workspace, name);
        List<String> details = new ArrayList<>();
        boolean changed = false;
        boolean broken = false;
        Set<String> observedNames = new HashSet<>();
        for (McpToolInfo tool : observed) {
            observedNames.add(tool.name());
            McpTrustStore.ToolPin pin = trust.tools().get(tool.name());
            if (pin == null) {
                details.add("新增工具 " + tool.name() + "：未钉住，首次调用会请求批准");
                changed = true;
            } else if (!pin.hash().equals(McpTrustStore.hash(tool))) {
                details.add("工具定义变化 " + tool.name() + "：需要重新批准");
                changed = true;
            }
        }
        for (String pinned : trust.tools().keySet()) {
            if (!observedNames.contains(pinned)) {
                details.add("已钉住的工具 " + pinned + " 不再被服务器声明");
                broken = true;
            }
        }
        String status = broken ? BROKEN : changed ? CHANGED : OK;
        String reason = broken ? "有已钉住的工具消失，依赖它的调用会失败" : changed ? "工具定义有变化，相关调用会退回逐次审批" : "与已信任记录一致";
        return new Item("mcp", name, "workspace", status, reason, details);
    }

    /** 只检查外部技能，连加载都没通过的也给用户列出来。 */
    private List<Item> skillItems(Path workspace, Set<String> toolNames) {
        if (skills == null || !skills.enabled()) {
            return List.of();
        }
        SkillCatalog catalog = skills.catalogFor(workspace.toString());
        List<Item> items = new ArrayList<>();
        for (SkillManifest manifest : catalog.list()) {
            if (manifest.source() == SkillSource.BUILTIN) {
                continue;
            }
            items.add(inspectSkill(manifest, toolNames));
        }

        // 校验失败的技能不在 list() 中，直接采用校验器原因上报为 broken，避免页面静默缺失
        for (SkillProblem problem : catalog.invalid()) {
            items.add(new Item("skill", problem.name(), "", BROKEN, problem.reason(), List.of(problem.reason())));
        }
        return items;
    }

    /** 区分整个技能不能用和仅有部分功能受影响这两种情况。 */
    private Item inspectSkill(SkillManifest manifest, Set<String> toolNames) {
        List<String> details = new ArrayList<>();
        boolean broken = false;
        boolean changed = false;

        // 契约优先：缺少必需契约标记为 broken，缺少可选契约标记为 changed 降级
        Contracts.Check required = Contracts.check(manifest.requires());
        if (!required.satisfied()) {
            broken = true;
            details.add("缺少必需契约，不会加载：" + required.describe());
        }
        Contracts.Check optional = Contracts.check(manifest.requiresOptional());
        if (!optional.satisfied()) {
            changed = true;
            details.add("可选契约不满足，功能降级：" + optional.describe());
        }

        // 未声明契约的旧技能回退按 allowed-tools 宽松提示，仅降级不阻断
        if (collectMissingAllowedTools(manifest, toolNames, details)) changed = true;

        String status = broken ? BROKEN : changed ? CHANGED : OK;
        String reason = broken ? "缺少必需契约，这个技能不会被加载" : changed ? "可加载，但部分依赖当前不满足" : "与当前核心一致";
        String source = manifest.source() == null ? "" : manifest.source().name().toLowerCase(Locale.ROOT);
        return new Item("skill", manifest.name(), source, status, reason, details,
            contractRefs(manifest.requires(), manifest.requiresOptional()));
    }

    /** 老技能没声明依赖时，从它允许调用的工具里找可能缺的那几个。 */
    private static boolean collectMissingAllowedTools(SkillManifest manifest, Set<String> toolNames,
        List<String> details) {
        if (!manifest.requires().isEmpty() || !manifest.requiresOptional().isEmpty() || manifest.allowedTools() == null) {
            return false;
        }
        boolean missingAny = false;
        for (String tool : manifest.allowedTools()) {
            if (matchesTool(toolNames, tool)) continue;
            details.add("声明的工具 " + tool + " 当前不可用");
            missingAny = true;
        }
        return missingAny;
    }

    private static List<String> contractRefs(List<String> required, List<String> optional) {
        List<String> all = new ArrayList<>(required == null ? List.of() : required);
        all.addAll(optional == null ? List.of() : optional);
        return List.copyOf(all);
    }

    /** 钩子配置即使能读出来，也可能已经匹配不到任何工具。 */
    private List<Item> hookItems(Path workspace, Set<String> toolNames) {
        Hooks hooks = Hooks.load(workspace);
        List<Item> items = new ArrayList<>();
        for (Hooks.Command command : hooks.commands()) {
            Hooks.Spec spec = command.spec();
            boolean matched = toolNames.stream().anyMatch(spec::matches);
            List<String> details = new ArrayList<>();
            if (!matched) {
                details.add("matcher「" + spec.matcher() + "」没有命中任何已注册工具");
            }
            items.add(new Item("hook", label(spec), command.source() == null ? "" : command.source().toString(),
                matched ? OK : BROKEN, matched ? "钩子仍会触发" : "matcher 指向的工具不存在，这条钩子不会再执行；升级后不会报错，只会静默不生效", details));
        }

        // 因契约不满足而被跳过的钩子组同样需要显式列出，避免用户在能力页误以为配置丢失
        for (Hooks.Skipped skipped : hooks.skipped()) {
            items.add(new Item("hook", skipped.matcher() + " → （未加载）", "", BROKEN, "契约不满足，这组钩子没有加载：" + skipped.reason(),
                List.of(skipped.reason())));
        }
        return items;
    }

    private static String label(Hooks.Spec spec) {
        String command = spec.command() == null ? "" : spec.command().strip();
        String shortened =
            command.length() > MAX_HOOK_COMMAND_CHARS ? command.substring(0, MAX_HOOK_COMMAND_CHARS) + "…" : command;
        return spec.matcher() + " → " + shortened;
    }

    private Set<String> currentToolNames(Path workspace) {
        Set<String> names = toolFactory.toolNames(workspace.toString());
        // 注册表不可用时回退内置工具名，避免误把全部钩子判定为失效
        return names == null || names.isEmpty() ? FALLBACK_TOOL_NAMES : names;
    }

    /** 没指定工具时都能匹配，指定了就忽略大小写核对当前工具名。 */
    private static boolean matchesTool(Set<String> toolNames, String declared) {
        if (declared == null || declared.isBlank()) {
            return true;
        }
        String stripped = declared.strip();
        return toolNames.stream().anyMatch(name -> name.equalsIgnoreCase(stripped));
    }

    /** 优先按会话自己的工作区检查插件，找不到会话配置时使用默认目录。 */
    private Path workspaceOf(String sessionId) {
        Session session = sessionId == null ? null : sessions.find(sessionId).orElse(null);
        String configured = session == null ? null : session.workspace();
        String target = configured == null || configured.isBlank() ? agentProperties.workspace() : configured;
        return toolFactory.resolve(target);
    }

    /** 只统计认识的状态，汇总数字和明细里的四种标记对应。 */
    private static Counts counts(List<Item> items) {
        int ok = 0;
        int changed = 0;
        int broken = 0;
        int unknown = 0;
        for (Item item : items) {
            if (item.status() == null) {
                continue;
            }
            // 明确标成 UNKNOWN 的才算暂时无法判断，缺少状态的直接跳过。
            switch (item.status()) {
                case OK -> ok++;
                case CHANGED -> changed++;
                case BROKEN -> broken++;
                case UNKNOWN -> unknown++;
                default -> {
                }
            }
        }
        return new Counts(ok, changed, broken, unknown);
    }

    /** 导出表格时转义名称和原因，免得其中的竖线把一列拆成两列。 */
    private static String markdown(List<Item> items) {
        StringBuilder out = new StringBuilder("| 类型 | 名称 | 状态 | 说明 |\n| --- | --- | --- | --- |\n");
        for (Item item : items) {
            out.append("| ").append(item.kind()).append(" | ").append(escapeCell(item.name())).append(" | ")
                .append(item.status()).append(" | ").append(escapeCell(item.reason())).append(" |\n");
        }
        if (items.isEmpty()) {
            out.append("\n当前工作区没有需要检查的插件。\n");
        }
        return out.toString();
    }

    private static String escapeCell(String value) {
        return value == null ? "" : value.replace("|", "\\|").replace('\n', ' ');
    }
}
