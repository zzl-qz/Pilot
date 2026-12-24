package com.pilot.server.pipeline;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.Consumer;

import com.pilot.core.approval.ApprovalBroker;
import com.pilot.core.event.SessionEvent;
import com.pilot.core.message.ToolNames;
import com.pilot.core.tool.BoundTool;
import com.pilot.kit.schema.Param;
import com.pilot.kit.tool.ToolMeta;
import com.pilot.kit.util.Checks;
import com.pilot.server.pipeline.PipelineRunner.ExecutionRequest;
import com.pilot.server.pipeline.PipelineRunner.PipelineReport;
import com.pilot.server.pipeline.PipelineRunner.SubagentDispatcher;

/**
 * 模型通过 {@code run_pipeline} 选用现成的流水线，也能把本次的步骤保存下来供下次复用。
 */
@ToolMeta(name = ToolNames.RUN_PIPELINE)
public class RunPipelineTool extends BoundTool<RunPipelineTool.Args> {

    public record Args(@Param(desc = "操作：list（列出可用流水线）、run（执行流水线）、save（保存可复用 YAML 流水线）") String action,
        @Param(desc = "流水线名称（如 per-file-review / test-then-fix / full-delivery 或自定义名称）", required = false) String name,
        @Param(desc = "run 时可选：指定目标文件列表；留空则自动检查当前工作区改动文件", required = false) List<String> files,
        @Param(desc = "run 时可选：覆盖测试/构建命令（如 mvn test / npm test）", required = false) String command,
        @Param(desc = "run 时可选：最大自动修正重试次数（默认 3，最大 5）", required = false) Integer max_retries,
        @Param(desc = "save 时的流水线描述", required = false) String description,
        @Param(desc = "save 时的作用域：project（默认，写入 .pilot/pipelines/）或 user", required = false) String scope,
        @Param(desc = "save 时的步骤列表，每项含 id/kind/title/command/role/prompt/maxRetries", required = false) List<
            Map<String, Object>> steps) {
    }

    private final PipelineStore store; // 流水线目录与 YAML 持久化服务
    private final PipelineRunner runner; // 流水线执行引擎
    private final String sessionId; // 当前所属会话 ID
    private final String runId; // 当前所属主运行 ID
    private final Path workspace; // 目标工作区路径
    private final SubagentDispatcher dispatcher; // 子代理步骤派发回调
    private ApprovalBroker approvals; // 可选审批通道
    private Consumer<SessionEvent> events; // 可选实时事件回调

    public RunPipelineTool(PipelineStore store, PipelineRunner runner, String sessionId, String runId, Path workspace,
        SubagentDispatcher dispatcher) {
        super(Args.class);
        this.store = Checks.isNotNull(store, "store 不能为空");
        this.runner = Checks.isNotNull(runner, "runner 不能为空");
        this.sessionId = sessionId;
        this.runId = runId;
        this.workspace = workspace;
        this.dispatcher = dispatcher;
    }

    /** 绑定当前会话审批通道与实时事件下沉，使流水线卡点审批与 {@code pipeline.updated} 实时直达前端 SSE。 */
    public RunPipelineTool withRuntime(ApprovalBroker approvals, Consumer<SessionEvent> events) {
        this.approvals = approvals;
        this.events = events;
        return this;
    }

    public RunPipelineTool withApprovals(ApprovalBroker approvals) {
        this.approvals = approvals;
        return this;
    }

    public RunPipelineTool withEvents(Consumer<SessionEvent> events) {
        this.events = events;
        return this;
    }

    /** 列表只读，保存会写文件，执行也可能运行命令或修改工作区。 */
    @Override
    public boolean readOnly(Map<String, Object> args) {
        if (args == null) {
            return true;
        }
        Object action = args.get("action");
        String norm = action == null ? "list" : String.valueOf(action).strip().toLowerCase(Locale.ROOT);
        return "list".equals(norm);
    }

    /** 没指定动作时先列出可选项，避免误跑流水线。 */
    @Override
    public String execute(Args args) {
        String action = args == null || args.action() == null ? "list" : args.action().strip().toLowerCase(Locale.ROOT);
        try {
            return switch (action) {
                case "list" -> formatList(store.list(workspace));
                case "run" -> runPipeline(args);
                case "save" -> savePipeline(args);
                default -> "ERROR: 不支持的 run_pipeline action：" + action + "；可用：list / run / save";
            };
        } catch (RuntimeException e) {
            return "ERROR: " + e.getMessage();
        }
    }

    /** 本次临时指定的文件、命令和重试次数随请求传入，原模板保持不变。 */
    private String runPipeline(Args args) {
        if (args.name() == null || args.name().isBlank()) {
            return "ERROR: 执行流水线必须提供 name（可先用 action=\"list\" 查看可用流水线）";
        }
        PipelineDefinition definition = store.find(workspace, args.name()).orElse(null);
        if (definition == null) {
            return "ERROR: 未找到流水线 `" + args.name() + "`，请先用 action=\"list\" 查看或用 action=\"save\" 创建";
        }
        PipelineReport report = runner.execute(new ExecutionRequest(definition, sessionId, runId, workspace,
            args.files(), args.command(), args.max_retries(), dispatcher), approvals, events);
        return report.summary();
    }

    /** 将模型提交的步骤按顺序保存，后续会话可以用名字复用。 */
    private String savePipeline(Args args) {
        if (args.name() == null || args.name().isBlank()) {
            return "ERROR: 保存流水线必须提供 name";
        }
        if (args.steps() == null || args.steps().isEmpty()) {
            return "ERROR: 保存流水线必须提供至少 1 个 steps 定义";
        }
        List<PipelineDefinition.Step> parsedSteps = new ArrayList<>();
        int index = 1;
        for (Map<String, Object> raw : args.steps()) {
            // 给省略编号和标题的步骤补上名字，执行时仍能看出走到了哪一步。
            String id = str(raw.get("id"), "step_" + index++);
            String kind = str(raw.get("kind"), "");
            String title = str(raw.get("title"), id);
            String command = str(raw.get("command"), "");
            String role = str(raw.get("role"), "");
            String prompt = str(raw.get("prompt"), "");
            // 重试次数和审批字段既接受接口里的写法，也兼容带下划线的写法。
            int maxRetries =
                PipelineStore.parseInt(raw.get("maxRetries"), PipelineStore.parseInt(raw.get("max_retries"), 3));
            boolean parallel = bool(raw.get("parallel")) || PipelineDefinition.KIND_PER_FILE_REVIEW.equals(kind);
            boolean requireApproval = bool(raw.get("requireApproval")) || bool(raw.get("require_approval"));
            String approvalPrompt = str(raw.get("approvalPrompt"), str(raw.get("approval_prompt"), ""));
            parsedSteps.add(new PipelineDefinition.Step(id, kind, title, command, role, prompt, maxRetries, parallel,
                requireApproval, approvalPrompt));
        }
        PipelineDefinition saved = store.save(workspace, args.scope(),
            new PipelineDefinition(args.name(), args.description(), args.scope(), parsedSteps));
        return "已保存可复用流水线 `" + saved.name() + "`（scope=" + saved.source() + "，共 " + saved.steps().size() + " 步）。";
    }

    private static boolean bool(Object value) {
        if (value instanceof Boolean b) {
            return b;
        }
        return value != null && Boolean.parseBoolean(value.toString().strip());
    }

    /** 把名字、来源和步骤数一起列出，方便模型选中真正生效的模板。 */
    private static String formatList(List<PipelineDefinition> list) {
        if (list.isEmpty()) {
            return "当前没有可用流水线。";
        }
        StringBuilder out = new StringBuilder("## 可复用流水线列表\n");
        for (PipelineDefinition item : list) {
            out.append("- `").append(item.name()).append("` [").append(item.source()).append("]（")
                .append(item.steps().size()).append(" 步）：").append(item.description()).append('\n');
        }
        return out.toString().strip();
    }

    private static String str(Object value, String fallback) {
        return value == null || value.toString().isBlank() ? fallback : value.toString().strip();
    }
}
