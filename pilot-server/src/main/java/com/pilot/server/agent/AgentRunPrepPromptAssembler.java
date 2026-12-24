package com.pilot.server.agent;

import java.nio.file.Path;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;
import java.util.stream.Collectors;

import com.pilot.core.message.Message;
import com.pilot.core.message.ToolNames;
import com.pilot.core.model.ContextComposition;
import com.pilot.core.plan.PlanItem;
import com.pilot.core.prompt.PromptLibrary;
import com.pilot.core.session.SessionService;
import com.pilot.core.session.model.Session;
import com.pilot.core.session.repository.PlanRepository;
import com.pilot.core.skill.SkillCatalog;
import com.pilot.kit.util.Checks;
import com.pilot.server.memory.MemoryService;
import com.pilot.server.run.PipelineMode;
import com.pilot.server.run.ReviewMode;
import com.pilot.server.run.TaskControlService;
import com.pilot.server.skill.SkillService;
import com.pilot.server.store.PilotDataDir;
import com.pilot.server.tool.WorkspaceToolFactory;
import com.pilot.server.work.products.WorkProductService;

import lombok.Getter;
import lombok.extern.slf4j.Slf4j;

/**
 * 拼出模型每次请求前看到的说明。稳定的项目规则放在前面，容易变化的技能和记忆放在后面。
 */
@Slf4j
class AgentRunPrepPromptAssembler {

    private static final PromptLibrary PROMPTS = PromptLibrary.standard(); // 标准提示词模板库
    private static final int TURN_MEMORY_RECALL_LIMIT = 5; // 单轮情景记忆召回上限

    private final SessionService sessions; // 会话元数据服务
    private final WorkspaceToolFactory toolFactory; // 工作区路径解析工厂
    private final TaskControlService taskControls; // 任务契约提示服务
    private final PlanRepository plans; // 会话计划仓储
    private final SkillService skills; // 技能目录与激活服务

    private PilotDataDir dataDir; // 可选数据目录（记忆存储根目录）
    private MemoryService memoryService; // 可选情景记忆召回服务
    private WorkProductService workProducts; // 可选会话产物发布服务

    AgentRunPrepPromptAssembler(SessionService sessions, WorkspaceToolFactory toolFactory,
        TaskControlService taskControls, PlanRepository plans, SkillService skills) {
        this.sessions = Checks.isNotNull(sessions, "sessions 不能为空");
        this.toolFactory = Checks.isNotNull(toolFactory, "toolFactory 不能为空");
        this.taskControls = Checks.isNotNull(taskControls, "taskControls 不能为空");
        this.plans = Checks.isNotNull(plans, "plans 不能为空");
        this.skills = skills;
    }

    void setDataDir(PilotDataDir dataDir) {
        this.dataDir = dataDir;
    }

    void setMemoryService(MemoryService memoryService) {
        this.memoryService = memoryService;
    }

    void setWorkProducts(WorkProductService workProducts) {
        this.workProducts = workProducts;
    }

    /** 项目规则和模式说明放前面，容易变化的技能列表、记忆放最后。 */
    List<ContextComposition.Source> systemPromptParts(String workspace, Set<String> availableTools,
        SkillCatalog catalog, PromptModes modes) {
        Map<String, String> variables = new LinkedHashMap<>(PromptLibrary.environment(workspace));
        variables.put("skills", skills.catalogText(catalog));
        List<ContextComposition.Source> staticParts = new ArrayList<>();
        List<ContextComposition.Source> dynamicParts = new ArrayList<>();
        // 技能目录会随安装情况变化，单独留到后面拼。
        for (ContextComposition.Source source : PROMPTS.systemParts(variables, availableTools)) {
            if ("skills".equals(source.category())) {
                dynamicParts.add(source);
            } else {
                staticParts.add(source);
            }
        }
        String rules = projectRules(workspace);
        if (!rules.isEmpty()) {
            staticParts.add(new ContextComposition.Source("rules", rules));
        }
        appendModeSection(staticParts, modes, availableTools);
        String memory = ProjectRuleLoader.loadMemory(toolFactory.resolve(workspace),
            dataDir == null ? null : dataDir.file("memory"), PROMPTS);
        if (!memory.isEmpty()) {
            dynamicParts.add(new ContextComposition.Source("rules", memory));
        }
        if (dynamicParts.isEmpty()) return List.copyOf(staticParts);
        List<ContextComposition.Source> parts = new ArrayList<>(staticParts);
        // 在静态前缀与动态会话段之间插入明确缓存边界，确保记忆或技能变更不击穿静态系统提示缓存
        ContextComposition.Source first = dynamicParts.getFirst();
        parts.add(new ContextComposition.Source(first.category(),
            ContextComposition.DYNAMIC_SYSTEM_BOUNDARY + "\n" + first.text()));
        for (int i = 1; i < dynamicParts.size(); i++) {
            parts.add(dynamicParts.get(i));
        }
        return List.copyOf(parts);
    }

    String currentTaskContext(String sessionId) {
        return currentTaskContext(sessionId, planBrief(sessionId), LocalDate.now().toString());
    }

    /** 冻结本次运行启动时的初始计划快照与运行日期，避免 update_plan 或跨午夜重复把整份目标写进持久历史。 */
    Supplier<String> taskContextSource(String sessionId) {
        String initialPlan = planBrief(sessionId);
        String runDate = LocalDate.now().toString();
        return () -> currentTaskContext(sessionId, initialPlan, runDate);
    }

    /** 把用户点名的技能补入本次对话。找不到时也明确告诉模型，免得它照猜的执行。 */
    List<Message> activateSkill(List<Message> history, String workspace, String requestedSkill) {
        if (requestedSkill == null) {
            return history;
        }
        String activate = skills.activateText(skills.catalogFor(workspace), requestedSkill);
        if (activate == null) {
            activate = "（用户指定了技能 " + requestedSkill + "，但该技能当前不可用：未找到或校验未通过。）";
        }
        List<Message> seeded = new ArrayList<>(history);
        seeded.add(Message.user(activate));
        return List.copyOf(seeded);
    }

    /** 按本轮用户输入召回工作区情景记忆，挂接在当前轮输入上下文而非系统提示，防止击穿多轮 KV 前缀缓存。 */
    String recallMemoryForTurn(Path resolvedWorkspace, String rawInput) {
        if (memoryService == null || resolvedWorkspace == null || rawInput == null || rawInput.isBlank()) {
            return "";
        }
        try {
            return memoryService.recallForTask(resolvedWorkspace, rawInput, TURN_MEMORY_RECALL_LIMIT);
        } catch (RuntimeException e) {
            log.debug("本轮情景记忆召回跳过: {}", e.getMessage());
            return "";
        }
    }

    /** 将编码前实施计划以只读内联产物发布到会话产物栏，便于前端浏览与评论。 */
    void publishInlinePlanArtifact(String sessionId, String runId, String title, String markdown) {
        if (workProducts == null || markdown == null || markdown.isBlank()) {
            return;
        }
        try {
            workProducts.publishInline(sessionId, runId, null, title == null || title.isBlank() ? "实施计划" : title,
                "编码前待确认/已确认实施计划（含任务分解与每步验证方式）", WorkProductService.ARTIFACT_IMPLEMENTATION_PLAN, markdown);
        } catch (RuntimeException e) {
            log.debug("发布内联实施计划产物跳过: {}", e.getMessage());
        }
    }

    /** 只读场景只选一套说明，避免一边要求审查、一边又让模型执行修改。 */
    private void appendModeSection(List<ContextComposition.Source> staticParts, PromptModes modes,
        Set<String> availableTools) {
        // 审查有自己的范围，优先于旁路问答和计划模式。
        if (modes.getReview().active()) {
            staticParts.add(new ContextComposition.Source("system",
                PROMPTS.render("review/protocol", Map.of("scope", modes.getReview().scopeText())).strip()));
        } else if (modes.isSideSession()) {
            staticParts.add(
                new ContextComposition.Source("system", PROMPTS.render("mode/side-session", Map.of()).strip()));
        } else if (modes.isGrillMode()) {
            staticParts.add(new ContextComposition.Source("system", PROMPTS.render("mode/grill", Map.of()).strip()));
        } else if (modes.isPlanMode()) {
            staticParts.add(new ContextComposition.Source("system", PROMPTS.render("mode/plan", Map.of()).strip()));
        } else {
            appendActiveModeProtocols(staticParts, modes, availableTools);
        }
    }

    /** 真正执行时可以同时指定多个模式，各自的要求都要保留。 */
    private void appendActiveModeProtocols(List<ContextComposition.Source> staticParts, PromptModes modes,
        Set<String> availableTools) {
        if (modes.isBrowserMode()) {
            staticParts
                .add(new ContextComposition.Source("system", PROMPTS.render("browser/protocol", Map.of()).strip()));
        }
        // 用户点名了 Ego 时还要说清楚用哪个入口，免得模型改走命令行。
        if (modes.isEgoBrowserMode()) {
            staticParts.add(
                new ContextComposition.Source("system", PROMPTS.render("browser/ego-protocol", Map.of()).strip()));
        }
        if (modes.isTeamworkMode()) {
            staticParts
                .add(new ContextComposition.Source("system", PROMPTS.render("teamwork/protocol", Map.of()).strip()));
        }
        if (modes.isSwarmMode()) {
            staticParts
                .add(new ContextComposition.Source("system", PROMPTS.render("swarm/protocol", Map.of()).strip()));
        }
        appendGoalProtocol(staticParts, modes, availableTools);
        if (modes.isBoostMode()) {
            staticParts
                .add(new ContextComposition.Source("system", PROMPTS.render("boost/protocol", Map.of()).strip()));
        }
        // 流水线除了模式名，还可能带着用户指定的任务名和参数。
        PipelineMode pipelineMode = modes.getPipelineMode();
        if (pipelineMode == null || !pipelineMode.active()) return;
        String target = pipelineMode.pipelineName();
        String arg = pipelineMode.argument();
        StringBuilder details = new StringBuilder();
        if (!target.isBlank()) details.append(" 目标流水线：").append(target).append("。");
        if (!arg.isBlank()) details.append(" 附加参数/命令：").append(arg).append("。");
        staticParts.add(new ContextComposition.Source("system",
            PROMPTS.render("mode/pipeline", Map.of("details", details.toString())).strip()));
    }

    /** 当前确实能派子任务，才提示模型怎么分工。 */
    private void appendGoalProtocol(List<ContextComposition.Source> staticParts, PromptModes modes,
        Set<String> availableTools) {
        if (!modes.isGoalMode()) return;
        staticParts.add(new ContextComposition.Source("system", PROMPTS.render("goal/protocol", Map.of()).strip()));
        if (availableTools.contains(ToolNames.SPAWN_AGENT)) {
            staticParts.add(
                new ContextComposition.Source("system", PROMPTS.render("goal/orchestration", Map.of()).strip()));
        }
    }

    /** 把原始任务和当前计划放在一起，防止模型只盯着最后一轮的要求。 */
    private String currentTaskContext(String sessionId, String planSummary, String todayDate) {
        String workspace = sessions.find(sessionId).map(Session::workspace).orElse(null);
        String workspaceName = PromptLibrary.environment(workspace).get("workspace");
        StringBuilder out = new StringBuilder();
        out.append("当前工作区：").append(workspaceName).append("\n\n").append(taskControls.stablePrompt(sessionId))
            .append("\n历史目标或验收范围不明时，先 read_task_history 恢复用户原文，不能按摘要自行缩小范围。\n\n")
            .append(PROMPTS.render("system/today", Map.of("today", todayDate)).strip());
        if (planSummary != null && !planSummary.isBlank()) {
            out.append("\n\n").append(planSummary);
        }
        // 实时并发协同态势经 RuntimePromptAssembler 瞬态尾部注入，不写入持久 taskContext 以免污染前缀缓存
        return out.toString();
    }

    private String projectRules(String workspace) {
        Path root;
        try {
            root = toolFactory.resolve(workspace);
        } catch (RuntimeException failure) {
            return "";
        }
        return ProjectRuleLoader.load(root, PROMPTS);
    }

    /** 只列没完成的步骤，区分从未列过计划和已全部做完。 */
    private String planBrief(String sessionId) {
        List<PlanItem> items = plans.load(sessionId);
        if (items.isEmpty()) {
            return "";
        }
        List<PlanItem> open = items.stream().filter(PlanItem::open).toList();
        if (open.isEmpty()) {
            return PROMPTS.render("system/plan-done", Map.of()).strip();
        }
        String list =
            open.stream().map(item -> "- [" + item.status() + "] " + item.step()).collect(Collectors.joining("\n"));
        return PROMPTS.render("system/plan-context", Map.of("planItems", list)).strip();
    }

    /** 渲染系统提示词所需的运行模式开关快照。 */
    @Getter
    static class PromptModes {

        private final ReviewMode review; // 独立审查模式配置
        private final boolean planMode; // 是否处于只读分析与规划模式
        private final boolean browserMode; // 是否激活浏览器模式
        private final boolean egoBrowserMode; // 是否定向使用本机 Ego Lite 引擎
        private final boolean goalMode; // 是否激活 /goal 持续目标模式
        private final boolean teamworkMode; // 是否激活 /teamwork 协同模式
        private final boolean swarmMode; // 是否激活 /swarm 蜂群模式
        private final PipelineMode pipelineMode; // 可选 /pipeline 编排参数
        private final boolean grillMode; // 是否处于 /grill-me 逐题追问模式
        private final boolean boostMode; // 是否激活 /boost 深度排障模式
        private final boolean sideSession; // 是否为 /btw 旁路只读会话

        PromptModes(ReviewMode review, boolean planMode, boolean browserMode, boolean egoBrowserMode, boolean goalMode,
            boolean teamworkMode, boolean swarmMode, PipelineMode pipelineMode, boolean grillMode, boolean boostMode,
            boolean sideSession) {
            this.review = review;
            this.planMode = planMode;
            this.browserMode = browserMode;
            this.egoBrowserMode = egoBrowserMode;
            this.goalMode = goalMode;
            this.teamworkMode = teamworkMode;
            this.swarmMode = swarmMode;
            this.pipelineMode = pipelineMode;
            this.grillMode = grillMode;
            this.boostMode = boostMode;
            this.sideSession = sideSession;
        }
    }
}
