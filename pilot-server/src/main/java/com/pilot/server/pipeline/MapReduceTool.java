package com.pilot.server.pipeline;

import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.BooleanSupplier;

import com.pilot.core.message.ToolNames;
import com.pilot.core.model.MeteredModelClient;
import com.pilot.core.model.ModelClient;
import com.pilot.core.prompt.PromptLibrary;
import com.pilot.core.tool.BoundTool;
import com.pilot.kit.schema.Param;
import com.pilot.kit.tool.ToolMeta;
import com.pilot.kit.util.Checks;
import com.pilot.server.multi.SpawnAgentTool;
import com.pilot.server.pipeline.AgenticMapReduceRunner.MapReduceReport;
import com.pilot.server.pipeline.AgenticMapReduceRunner.MapReduceRequest;
import com.pilot.server.pipeline.DeterministicSelectorEngine.Candidate;
import com.pilot.server.pipeline.DeterministicSelectorEngine.SelectionResult;

/**
 * 模型用 {@code map_reduce} 保存一套找代码的规则，先预览范围，再分批检查。
 */
@ToolMeta(name = ToolNames.MAP_REDUCE, readOnly = true)
public class MapReduceTool extends BoundTool<MapReduceTool.Args> {

    public record Args(@Param(desc = "操作：list_selectors | save_selector | preview | run", enumValues = {
        "list_selectors", "save_selector", "preview", "run"}) String action,
        @Param(desc = "选择器名称（save_selector / preview / run 必填）", required = false) String selector_name,
        @Param(desc = "选择器类型：regex | symbol | ast_grep（save_selector 时使用）", required = false,
            enumValues = {"regex", "symbol", "ast_grep"}) String kind,
        @Param(desc = "选择器版本，例如 1.0（save_selector 时使用）", required = false) String version,
        @Param(desc = "选择器说明（save_selector 时使用）", required = false) String description,
        @Param(desc = "匹配表达式：正则或结构化模式（save_selector 时必填）", required = false) String pattern,
        @Param(desc = "可选语言过滤，如 java / ts / py / go", required = false) String language,
        @Param(desc = "可选文件 glob 白名单", required = false) List<String> include_globs,
        @Param(desc = "可选文件 glob 排除名单", required = false) List<String> exclude_globs,
        @Param(desc = "可选符号类型过滤（symbol 模式），如 method / class / function", required = false) String symbol_kind,
        @Param(desc = "保存范围：project（.pilot/selectors，默认，可 Git 追踪）或 user", required = false,
            enumValues = {"project", "user"}) String scope,
        @Param(desc = "run 时传给每个并行 Map 子 Agent 的分析任务指令", required = false) String map_prompt,
        @Param(desc = "run 时传给 Reducer Agent 的汇总去重指令", required = false) String reduce_prompt,
        @Param(desc = "每个并行 Map 分片包含的候选数量（默认 6）", required = false) Integer shard_size){
    }

    private final SelectorStore store; // 版本化选择器持久化仓库
    private final DeterministicSelectorEngine selectorEngine; // 确定性选择器执行引擎
    private final AgenticMapReduceRunner runner; // MapReduce 并行编排引擎
    private final Path workspace; // 目标工作区路径
    private final ModelClient workerModel; // 执行 Map 与 Reduce 的子模型客户端
    private final BooleanSupplier cancelled; // 外部取消信号
    private volatile SpawnAgentTool.UsageSink usageSink; // 子代理请求与 Token 用量回调

    public MapReduceTool(SelectorStore store, DeterministicSelectorEngine selectorEngine, AgenticMapReduceRunner runner,
        Path workspace, ModelClient workerModel, BooleanSupplier cancelled) {
        this(store, selectorEngine, runner, workspace, workerModel, cancelled, SpawnAgentTool.UsageSink.none());
    }

    public MapReduceTool(SelectorStore store, DeterministicSelectorEngine selectorEngine, AgenticMapReduceRunner runner,
        Path workspace, ModelClient workerModel, BooleanSupplier cancelled, SpawnAgentTool.UsageSink usageSink) {
        super(Args.class);
        this.store = Checks.isNotNull(store, "store 不能为空");
        this.selectorEngine = Checks.isNotNull(selectorEngine, "selectorEngine 不能为空");
        this.runner = Checks.isNotNull(runner, "runner 不能为空");
        this.workspace = workspace;
        this.workerModel = workerModel;
        this.cancelled = cancelled == null ? () -> false : cancelled;
        this.usageSink = usageSink == null ? SpawnAgentTool.UsageSink.none() : usageSink;
    }

    /** 绑定子代理用量回调，将并行 Map 与 Reducer 的模型请求及 Token 记入主运行预算与统计。 */
    public MapReduceTool withUsageSink(SpawnAgentTool.UsageSink usageSink) {
        this.usageSink = usageSink == null ? SpawnAgentTool.UsageSink.none() : usageSink;
        return this;
    }

    /** 只有保存规则会写文件，预览和运行都只读现有代码。 */
    @Override
    public boolean readOnly(Map<String, Object> args) {
        if (args == null) {
            return true;
        }
        Object action = args.get("action");
        String norm = action == null ? "" : String.valueOf(action).strip().toLowerCase(Locale.ROOT);
        return !"save_selector".equals(norm);
    }

    @Override
    public String description() {
        return PromptLibrary.standard().get("tools/map_reduce").strip();
    }

    /** 根据模型要求管理选择器、预览范围或正式分析。 */
    @Override
    public String execute(Args args) {
        if (args == null || args.action() == null || args.action().isBlank()) {
            return "ERROR: 缺少 action 参数（可用：list_selectors / save_selector / preview / run）";
        }
        String action = args.action().strip().toLowerCase(Locale.ROOT);
        try {
            // 预览只跑筛选，正式运行才把命中的代码交给模型。
            return switch (action) {
                case "list_selectors" -> formatList(store.list(workspace));
                case "save_selector" -> saveSelector(args);
                case "preview" -> previewSelector(args);
                case "run" -> runMapReduce(args);
                default -> "ERROR: 不支持的 map_reduce action：" + action;
            };
        } catch (RuntimeException e) {
            return "ERROR: " + e.getMessage();
        }
    }

    /** 将规则保存到指定范围，返回实际保存的版本供后续引用。 */
    private String saveSelector(Args args) {
        SelectorDefinition def =
            new SelectorDefinition(args.selector_name(), args.version(), args.description(), args.kind(),
                args.language(), args.include_globs(), args.exclude_globs(), args.pattern(), args.symbol_kind(),
                SelectorDefinition.DEFAULT_CONTEXT_LINES, SelectorDefinition.DEFAULT_MAX_CANDIDATES, args.scope());
        SelectorDefinition saved = store.save(workspace, args.scope(), def);
        return "已持久化版本化选择器 `" + saved.name() + "` v" + saved.version() + "（kind=" + saved.kind() + "，scope="
            + saved.source() + "）。可直接用于 preview 或 run，并支持 Git 版本控制。";
    }

    /** 正式分析前先看看命中了哪些代码，方便调整筛选规则。 */
    private String previewSelector(Args args) {
        SelectorDefinition def = resolveSelector(args);
        SelectionResult res = selectorEngine.select(workspace, def);
        StringBuilder out = new StringBuilder();
        out.append("## 选择器预览：`").append(res.selectorName()).append("` v").append(res.selectorVersion())
            .append("\n- 引擎：").append(res.engineUsed()).append(" | 扫描文件：").append(res.scannedFiles()).append(" | 命中候选：")
            .append(res.candidates().size()).append(res.truncated() ? "（已达上限截断）" : "").append('\n');
        if (!res.engineNote().isBlank()) {
            out.append("> ").append(res.engineNote()).append('\n');
        }
        // 命中总数照常显示，明细只取前二十处，避免挤满对话。
        int shown = Math.min(20, res.candidates().size());
        for (int i = 0; i < shown; i++) {
            Candidate candidate = res.candidates().get(i);
            out.append("- `").append(candidate.location()).append('`');
            if (!candidate.symbol().isEmpty()) {
                out.append(" [").append(candidate.nodeType()).append(' ').append(candidate.symbol()).append(']');
            }
            out.append(" (sha=").append(candidate.contentSha256()).append(")\n");
        }
        if (res.candidates().size() > shown) {
            out.append("… 其余 ").append(res.candidates().size() - shown).append(" 条候选已省略。\n");
        }
        return out.toString().strip();
    }

    /** 分批分析与最后的汇总都用同一个计量入口，计入本轮用量。 */
    private String runMapReduce(Args args) {
        SelectorDefinition def = resolveSelector(args);
        int shardSize = args.shard_size() == null ? 6 : args.shard_size();
        SpawnAgentTool.UsageSink sink = usageSink == null ? SpawnAgentTool.UsageSink.none() : usageSink;
        ModelClient observedModel = workerModel == null ? null
            : MeteredModelClient.observeUsage(workerModel, sink::beforeRequest, sink::afterRequest);
        MapReduceReport report = runner.execute(new MapReduceRequest(workspace, def, args.map_prompt(),
            args.reduce_prompt(), shardSize, observedModel, cancelled));
        return report.reducedReport();
    }

    /** 预览和正式执行按同一规则找已保存的选择器，名字写错就直接报错。 */
    private SelectorDefinition resolveSelector(Args args) {
        String selectorName =
            Checks.isNotBlank(args.selector_name(), "必须提供 selector_name（可先调用 list_selectors 查看或 save_selector 创建）");
        return store.find(workspace, selectorName)
            .orElseThrow(() -> new IllegalArgumentException("未找到选择器：" + selectorName));
    }

    private static String formatList(List<SelectorDefinition> list) {
        if (list.isEmpty()) {
            return "当前没有可用选择器。";
        }
        StringBuilder out = new StringBuilder("## 可复用确定性选择器列表\n");
        for (SelectorDefinition item : list) {
            out.append("- `").append(item.name()).append("` v").append(item.version()).append(" [")
                .append(item.source()).append('/').append(item.kind()).append("]：").append(item.description())
                .append('\n');
        }
        return out.toString().strip();
    }
}
