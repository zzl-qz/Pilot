package com.pilot.server.multi;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;

import com.pilot.core.approval.ApprovalBroker;
import com.pilot.core.event.RunCompleted;
import com.pilot.core.event.SessionEvent;
import com.pilot.core.event.SubagentFinished;
import com.pilot.core.event.SubagentStarted;
import com.pilot.core.loop.AgentLoop;
import com.pilot.core.message.Message;
import com.pilot.core.message.ToolNames;
import com.pilot.core.model.ModelClient;
import com.pilot.core.multi.profile.AgentProfile;
import com.pilot.core.multi.profile.AgentProfileCatalog;
import com.pilot.core.permission.PermissionGate;
import com.pilot.core.prompt.PromptLibrary;
import com.pilot.core.tool.ToolRegistry;
import com.pilot.core.tool.ToolResult;
import com.pilot.core.workspace.AgentScope;
import com.pilot.kit.util.Checks;
import com.pilot.kit.util.Copies;

/**
 * {@code spawn_agent} 未绑定持久化运行时时的轻量内存执行器，承载独立单测与本地检出回退路径。
 */
class SpawnAgentStandaloneRunner {

    private static final String ISOLATION_PROMPT = SubagentService.READ_ISOLATION_PROMPT;
    private static final Set<String> FORBIDDEN_TOOLS = Set.of(ToolNames.SPAWN_AGENT, ToolNames.SEND_AGENT_MESSAGE,
        ToolNames.WAIT_AGENTS, ToolNames.CLOSE_AGENT, ToolNames.MERGE_AGENT_WORKTREE, ToolNames.COORDINATE_SESSION,
        ToolNames.DELEGATE_SESSION, ToolNames.PROMOTE_GOAL, ToolNames.UPDATE_PLAN, ToolNames.STOP_COMMAND,
        ToolNames.WAIT_UNTIL, ToolNames.RECORD_RESEARCH, ToolNames.ASK_USER, ToolNames.BROWSER_AGENT,
        ToolNames.RUN_PIPELINE, ToolNames.MAP_REDUCE);
    private static final PromptLibrary PROMPTS = PromptLibrary.standard();

    private final ModelClient client; // 父级默认模型客户端
    private final ToolRegistry tools; // 构造期冻结的只读隔离工具快照
    private final PermissionGate permissionGate; // 基础权限门禁
    private final ApprovalBroker approvals; // 工具审批协调器
    private final AgentLoop.Config parentConfig; // 父代理循环配置
    private final AgentLoop.Config defaultConfig; // 默认只读子代理循环配置
    private final Supplier<List<Message>> history; // 父会话历史读取器
    private final Consumer<SessionEvent> events; // 父会话事件汇聚口
    private final BooleanSupplier cancelled; // 父任务取消信号
    private final SpawnAgentTool.UsageSink usageSink; // 子请求用量统计回调
    private final AgentProfileCatalog profiles; // 可用自定义代理目录
    private final SpawnAgentTool.Budget budget; // 单轮派生与请求预算
    private final AtomicInteger runSpawns = new AtomicInteger(); // 本轮累计派生计数
    private final Semaphore readSlots = new Semaphore(SpawnAgentTool.MAX_PARALLEL_READ_SUBAGENTS); // 只读并发槽位池
    private final Semaphore writeSlots = new Semaphore(SpawnAgentTool.MAX_PARALLEL_WRITE_SUBAGENTS); // 写入并发槽位池
    private final AtomicInteger runRequests = new AtomicInteger(); // 本轮共享子请求计数
    private final Map<String, List<Message>> transcripts = new ConcurrentHashMap<>(); // 独立模式续跑对话缓存

    private Path checkoutWorkspace; // 独立检出所属父工作区
    private SubagentCheckouts checkouts; // 独立检出管理器
    private Function<AgentScope, ToolRegistry> scopedTools; // 按作用域构造子工具表的工厂
    private Function<Path, ToolRegistry> rootedTools = path -> null; // 按独立检出目录重建工具表的工厂
    private Function<Path, String> handoff = path -> ""; // 独立检出差异交回回调
    private Map<String, ModelClient> alternateModels = Map.of(); // 显式命名的替代模型表
    private Supplier<String> childRoute = () -> ""; // 默认子代理模型路由名提供器
    private Function<String, ModelClient> routedModels = name -> null; // 按路由名创建模型客户端

    /** 没接入会话服务时，子代理沿用父任务的模型和审批，但单独限制能用的工具和步数。 */
    SpawnAgentStandaloneRunner(ModelClient client, ToolRegistry tools, PermissionGate permissionGate,
        ApprovalBroker approvals, AgentLoop.Config config, Supplier<List<Message>> history,
        Consumer<SessionEvent> events, BooleanSupplier cancelled, SpawnAgentTool.UsageSink usageSink,
        AgentProfileCatalog profiles, SpawnAgentTool.Budget budget) {
        this.client = Checks.isNotNull(client, "client 不能为空");
        this.tools = isolatedTools(Checks.isNotNull(tools, "tools 不能为空"));
        this.permissionGate = Checks.isNotNull(permissionGate, "permissionGate 不能为空");
        this.approvals = Checks.isNotNull(approvals, "approvals 不能为空");
        this.budget = budget == null ? SpawnAgentTool.Budget.DEFAULT : budget;
        this.parentConfig = Checks.isNotNull(config, "config 不能为空");
        // 先备好普通只读任务的配置，有角色限制或需要写文件时再重建。
        this.defaultConfig = SubagentSupport.subagentConfig(this.parentConfig, this.budget.maxSteps(),
            ISOLATION_PROMPT);
        this.history = Checks.isNotNull(history, "history 不能为空");
        this.events = Checks.isNotNull(events, "events 不能为空");
        this.cancelled = Checks.isNotNull(cancelled, "cancelled 不能为空");
        this.usageSink = Checks.isNotNull(usageSink, "usageSink 不能为空");
        this.profiles = profiles == null ? AgentProfileCatalog.EMPTY : profiles;
    }

    void setAlternateModels(Map<String, ModelClient> models) {
        this.alternateModels = Copies.map(models);
    }

    void setChildRoute(Supplier<String> route, Function<String, ModelClient> models) {
        this.childRoute = route == null ? () -> "" : route;
        this.routedModels = models == null ? name -> null : models;
    }

    void setScopedTools(Function<AgentScope, ToolRegistry> factory) {
        this.scopedTools = factory;
    }

    void setWorkspaceTools(Function<Path, ToolRegistry> rooted, Function<Path, String> handoff) {
        this.rootedTools = rooted == null ? path -> null : rooted;
        this.handoff = handoff == null ? path -> "" : handoff;
    }

    void setCheckouts(Path workspace, SubagentCheckouts checkouts) {
        this.checkoutWorkspace = workspace;
        this.checkouts = checkouts;
    }

    /** 新任务可以带上父会话历史，续跑则必须能找到原子代理的对话。 */
    ToolResult execute(SpawnAgentTool.Args args, String mode, String isolation) {
        String task = args == null ? "" : Copies.trimmed(args.task());
        if (task.isEmpty()) {
            return ToolResult.text("ERROR: task 不能为空");
        }
        boolean inherit = "all".equals(Copies.trimmed(args.fork_turns()));
        String resumeId = Copies.trimmed(args.resumeAgentId());
        if (!resumeId.isEmpty() && "write".equals(mode)) {
            return ToolResult.text("ERROR: 续跑只支持只读子代理");
        }
        List<Message> prior = resumeId.isEmpty() ? List.of() : transcripts.get(resumeId);
        if (prior == null) return ToolResult.text("ERROR: 没有找到子代理 " + resumeId + " 的已有结论，无法继续");

        // 校验角色定义、解析模型客户端并按需获取写模式独立检出目录
        String agentName = SpawnAgentTool.lower(args.agent());
        AgentProfile profile;
        ModelClient chosen;
        SubagentCheckouts.Opened opened;
        try {
            profile = resolveProfile(agentName, mode);
            chosen = resolveModelClient(args, profile);
            opened = acquireWriteCheckout(isolation, mode);
        } catch (IllegalArgumentException | IllegalStateException e) {
            return ToolResult.text("ERROR: " + e.getMessage());
        }
        Path checkoutPath = opened == null ? null : opened.path();
        String checkoutNote = opened == null ? "" : "\n\n独立检出：" + opened.path()
            + (opened.diff() == null || opened.diff().isBlank() ? "" : "\n" + opened.diff());

        String displayName = Copies.trimmed(args.name()).isEmpty() ? agentName : Copies.trimmed(args.name());
        try {
            // 只给新派出的任务计次，追问已有结论不占派发次数。
            if (resumeId.isEmpty() && runSpawns.incrementAndGet() > budget.maxSpawnsPerRun()) {
                return ToolResult.text("ERROR: 本轮子代理派生次数已达到 " + budget.maxSpawnsPerRun()
                    + " 次；请先合并已有结果，由父代理继续执行或阶段交付。");
            }
            return runChildLoop(task, mode, inherit, resumeId, prior, profile, chosen, displayName, checkoutPath,
                checkoutNote);
        } finally {
            // 即使因为超出次数提前返回，也得归还刚申请的检出名额。
            if (checkoutPath != null) {
                checkouts.release(checkoutPath);
            }
        }
    }

    /** 独立运行一轮子任务，把过程事件和最终留下的文件、检查结果交还父任务。 */
    private ToolResult runChildLoop(String task, String mode, boolean inherit, String resumeId, List<Message> prior,
        AgentProfile profile, ModelClient chosen, String displayName, Path checkoutPath, String initialCheckoutNote) {
        String agentId = resumeId.isEmpty() ? "agent_" + UUID.randomUUID().toString().substring(0, 8) : resumeId;
        events.accept(new SubagentStarted(agentId, profile == null ? task : profile.prefixGoal(task), displayName));
        SubagentSupport.ArtifactCollector artifacts = new SubagentSupport.ArtifactCollector();
        AtomicReference<RunCompleted> completion = new AtomicReference<>();
        AtomicInteger toolSteps = new AtomicInteger();
        List<String> recentSteps = new ArrayList<>();
        // 读写任务各自排队，等写权限的任务不用占着只读名额。
        boolean writable = "write".equals(mode);
        Semaphore slotPool = writable ? writeSlots : readSlots;
        boolean slotHeld = false;
        boolean finishedSent = false;
        ToolRegistry effectiveTools = null;
        String checkoutNote = initialCheckoutNote;
        try {
            slotPool.acquire();
            slotHeld = true;
            // 按本次读写模式收紧角色权限，再用同一范围准备工具和审批检查。
            AgentScope effectiveScope = profile == null ? (writable ? AgentScope.readWrite(List.of(), List.of())
                : AgentScope.readOnly(List.of(), List.of())) : profile.scope().withWritable(writable);
            effectiveTools = buildChildTools(checkoutPath, profile, effectiveScope);
            PermissionGate effectiveGate = profile == null ? permissionGate
                : SubagentService.scopedPermissionGate(permissionGate, effectiveScope, profile.name());
            AgentLoop.Config baseConfig = buildStandaloneConfig(profile, writable, effectiveScope);
            AgentLoop.Config effectiveConfig = profile == null ? baseConfig
                : SpawnAgentTool.roleConfig(baseConfig, profile);
            int stepLimit = profile != null && profile.maxSteps() >= 2 ? profile.maxSteps() : budget.maxSteps();
            AgentLoop loop = new AgentLoop(boundedClient(chosen, stepLimit), effectiveTools, effectiveGate, approvals,
                effectiveConfig, cancelled::getAsBoolean).withExecutionPolicy(artifacts);
            SubagentService.wireContextShrinkListener(loop, effectiveTools);

            // 续跑优先接上子代理自己的对话，避免重新读一轮父会话历史。
            List<Message> context = resumeId.isEmpty() ? (inherit ? history.get() : List.of()) : prior;
            String prompt = buildStandalonePrompt(task, resumeId, profile, writable, checkoutPath);
            AgentLoop.Result result = loop.run(prompt, context, event -> {
                SubagentService.recordToolStep(recentSteps, toolSteps, event);
                SubagentSupport.forwardChildEvent(events, event, agentId, completion, true);
            });
            // 失败也可能已经拿到有用的结论，先记住对话供后面追问。
            remember(agentId, result);
            String manifest = resultManifest(artifacts, completion.get());
            String closing = SubagentSupport.truncateSummary(result.finalText());
            if (result.failed()) {
                String code = result.failureCode() == null ? "UNKNOWN" : result.failureCode();
                // 区分模型自己写的阶段结论和系统生成的报错，只有前者算部分完成。
                boolean authored = SubagentSupport.hasAuthoredConclusion(closing, code);
                String recovery = standaloneRecovery(agentId, authored ? "partial" : "failed", code, artifacts,
                    recentSteps, toolSteps.get(), writable);
                String report = authored
                    ? "[子代理阶段结算：" + SubagentSupport.settlementNote(code) + "]\n\n" + closing + manifest
                        + recovery + agentLine(agentId)
                    : "ERROR: 子代理未完成：" + code + manifest + recovery + agentLine(agentId);
                events.accept(new SubagentFinished(agentId, report, false, code, authored));
                finishedSent = true;
                return new ToolResult(report, artifacts.changedPaths(), artifacts.checks());
            }
            String summary = closing + manifest;
            String report = closing.isBlank() ? "子代理完成，但没有返回文本结论。" + manifest : summary;
            // 成功后再把独立目录里的交接信息附到工具结果，方便父任务接手。
            checkoutNote = appendCheckoutHandoff(checkoutPath, checkoutNote);
            events.accept(new SubagentFinished(agentId, summary, true, "COMPLETED", false));
            finishedSent = true;
            return new ToolResult(report + agentLine(agentId) + checkoutNote, artifacts.changedPaths(),
                artifacts.checks());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            String report = "ERROR: 等待子代理空位时被中断";
            if (!finishedSent) {
                events.accept(new SubagentFinished(agentId, report, false, "INTERRUPTED", false));
                finishedSent = true;
            }
            return ToolResult.text(report);
        } catch (RuntimeException e) {
            String reason = "子代理异常：" + (e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage());
            String recovery = standaloneRecovery(agentId, "failed", "RUNTIME_ERROR", artifacts, recentSteps,
                toolSteps.get(), writable);
            String report = "ERROR: " + reason + resultManifest(artifacts, completion.get()) + recovery
                + agentLine(agentId);
            if (!finishedSent) {
                events.accept(new SubagentFinished(agentId, report, false, "RUNTIME_ERROR", false));
            }
            return new ToolResult(report, artifacts.changedPaths(), artifacts.checks());
        } finally {
            // 只关本轮临时组装的工具，直接借用的那份后面还要用。
            if (effectiveTools != null && effectiveTools != this.tools) {
                effectiveTools.close();
            }
            if (slotHeld) {
                slotPool.release();
            }
        }
    }

    /** 点名的角色必须存在，指定写模式也不能把只读角色改成可写。 */
    private AgentProfile resolveProfile(String agentName, String mode) {
        if (agentName.isEmpty()) return null;
        AgentProfile profile = profiles.find(agentName).orElse(null);
        if (profile == null) {
            String available = profiles.nameListText();
            throw new IllegalArgumentException(
                "引用的代理 " + agentName + " 不存在（可用：" + (available.isEmpty() ? "无" : available) + "）");
        }
        if (!profile.writable() && "write".equals(mode)) {
            throw new IllegalArgumentException("代理 " + agentName + " 配置为只读（writable=false），禁止以 write 模式运行");
        }
        return profile;
    }

    /** 要求隔离写入却拿不到目录就停止，避免误改父工作区。 */
    private SubagentCheckouts.Opened acquireWriteCheckout(String isolation, String mode) {
        if (!"worktree".equals(isolation) || !"write".equals(mode)) return null;
        if (checkouts == null || checkoutWorkspace == null) {
            throw new IllegalStateException("无法创建独立检出。未修改父工作区。");
        }
        SubagentCheckouts.Opened opened = checkouts.acquire(checkoutWorkspace);
        if (!opened.ok()) throw new IllegalStateException(opened.error());
        return opened;
    }

    private String appendCheckoutHandoff(Path checkoutPath, String checkoutNote) {
        if (checkoutPath == null) return checkoutNote;
        String handed = handoff.apply(checkoutPath);
        return handed == null || handed.isBlank() ? checkoutNote : checkoutNote + "\n" + handed;
    }

    /** 先看这次点名的模型，再看角色默认值，两边都没指定才走子任务的默认选择。 */
    private ModelClient resolveModelClient(SpawnAgentTool.Args args, AgentProfile profile) {
        String argModel = Copies.trimmed(args.model());
        String desiredModel = !argModel.isEmpty() ? argModel : (profile == null ? "" : profile.model());
        if (desiredModel.isEmpty()) {
            return SubagentSupport.resolveRoutedClient(client, childRoute.get(), routedModels);
        }
        // 指定了名字就必须找到对应的模型，不能悄悄改用父模型。
        ModelClient found = alternateModels.get(desiredModel);
        if (found == null) {
            found = routedModels.apply(desiredModel);
        }
        if (found == null) {
            String names = String.join("、", alternateModels.keySet());
            throw new IllegalArgumentException("模型 " + desiredModel + " 未配置（可用："
                + (names.isEmpty() ? "仅父模型" : names) + "）");
        }
        return found;
    }

    /** 新任务说明读写边界，续跑时直接给出新问题，提醒它沿用已有结论。 */
    private String buildStandalonePrompt(String task, String resumeId, AgentProfile profile, boolean writable,
        Path checkoutPath) {
        String goal = profile == null ? task : profile.prefixGoal(task);
        String prompt = resumeId.isEmpty()
            ? PROMPTS.render(writable ? "subagent/task-write" : "subagent/task", Map.of("task", goal)).strip()
            : PROMPTS.render("subagent/task-resume", Map.of("task", goal)).strip();
        if (checkoutPath != null) {
            prompt = prompt + "\n工作目录是独立检出 " + checkoutPath + "，不要改父目录。";
        }
        return prompt;
    }

    /** 只读角色如果获准运行检查命令，也要换用允许验证的提示词。 */
    private AgentLoop.Config buildStandaloneConfig(AgentProfile profile, boolean writable, AgentScope scope) {
        int stepLimit = profile != null && profile.maxSteps() >= 2 ? profile.maxSteps() : budget.maxSteps();
        String addition = writable ? SubagentService.WRITE_ISOLATION_PROMPT
            : (!scope.allowCommands().isEmpty() ? SubagentService.VERIFY_ISOLATION_PROMPT : ISOLATION_PROMPT);
        if (!writable && scope.allowCommands().isEmpty() && stepLimit == budget.maxSteps()) {
            return this.defaultConfig;
        }
        return SubagentSupport.subagentConfig(this.parentConfig, stepLimit, addition);
    }

    /** 按子代理编号保留对话副本，后续追问可以接着这轮继续。 */
    private void remember(String agentId, AgentLoop.Result result) {
        if (result == null || result.conversation() == null || result.conversation().isEmpty()) {
            return;
        }
        transcripts.put(agentId, List.copyOf(result.conversation()));
    }

    /** 单个子代理的请求次数和父任务下所有子代理的总次数都要限制。 */
    private ModelClient boundedClient(ModelClient delegate, int maxSteps) {
        int maxRequests = maxSteps + 1;
        return SubagentSupport.boundedClient(delegate, maxRequests,
            "子代理已达到独立模型请求上限 " + maxRequests + "，返回已有证据给父代理收尾。", runRequests, budget.maxRequestsPerRun(),
            "本轮所有子代理累计模型请求已达到 " + budget.maxRequestsPerRun() + "，请由父代理合并已有证据并收尾。", usageSink);
    }

    /** 优先用指向独立目录的工具，没有独立目录时再按角色范围组装。 */
    private ToolRegistry buildChildTools(Path checkoutPath, AgentProfile profile, AgentScope scope) {
        if (checkoutPath != null) {
            ToolRegistry rooted = rootedTools.apply(checkoutPath);
            ToolRegistry base = rooted == null ? this.tools : SubagentPolicySupport.withoutRecursion(tools, rooted);
            return profile == null ? base : SpawnAgentTool.filterTools(base, profile);
        }
        ToolRegistry built = scopedTools == null ? null : scopedTools.apply(scope);
        if (built != null) return SubagentPolicySupport.withoutRecursion(tools, built);
        return profile == null ? this.tools : SpawnAgentTool.filterTools(this.tools, profile);
    }

    // 在父工具注册表继续变化前冻结一份只读能力快照，移除所有派生与目标控制工具
    private static ToolRegistry isolatedTools(ToolRegistry source) {
        ToolRegistry isolated = new ToolRegistry(source);
        source.tools().stream().filter(tool -> tool.readOnly() && !FORBIDDEN_TOOLS.contains(tool.name()))
            .forEach(isolated::register);
        return isolated;
    }

    /** 只读任务可以带编号续跑，写任务把已改文件和检查进度交给父任务接着做。 */
    private static String standaloneRecovery(String agentId, String status, String code,
        SubagentSupport.ArtifactCollector artifacts, List<String> recentSteps, int totalSteps, boolean writable) {
        String progress = SubagentService.formatCompletedProgress(recentSteps, totalSteps, artifacts.changedPaths(),
            artifacts.checks());
        String hint = writable ? "已保留本轮改动与检查进度，请基于上述产物继续收尾。"
            : "可调用 spawn_agent(resumeAgentId=\"" + agentId + "\", task=\"继续未完成部分\") 断点续跑，无需从头重来。";
        return SubagentService.recoveryBlock(new SubagentService.RecoveryInfo(agentId, status, code,
            artifacts.changedPaths(), artifacts.checks(), progress), "", hint);
    }

    private static String agentLine(String agentId) {
        return "\nagent_id: " + agentId;
    }

    // 拼接可供父代理合并的结果清单，生命周期状态仍由父 run 决定
    private static String resultManifest(SubagentSupport.ArtifactCollector artifacts, RunCompleted completed) {
        List<String> openSteps = completed == null ? List.of() : completed.openSteps();
        return "\n\n<subagent_result>\nchanged_files: " + artifacts.changedPaths() + "\nchecks: "
            + artifacts.checks() + "\nopen_steps: " + openSteps + "\n</subagent_result>";
    }
}
