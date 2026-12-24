package com.pilot.server.multi;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BiConsumer;
import java.util.function.BiPredicate;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.function.Supplier;
import java.util.regex.Pattern;

import com.pilot.core.approval.ApprovalBroker;
import com.pilot.core.browser.BrowserBackend;
import com.pilot.core.browser.BrowserCommand;
import com.pilot.core.browser.BrowserEvidenceRecord;
import com.pilot.core.browser.BrowserEvidenceRecorder;
import com.pilot.core.browser.BrowserHandoffBroker;
import com.pilot.core.browser.BrowserTool;
import com.pilot.core.event.SessionEvent;
import com.pilot.core.loop.AgentLoop;
import com.pilot.core.message.Message;
import com.pilot.core.message.ToolNames;
import com.pilot.core.model.ModelClient;
import com.pilot.core.permission.PermissionGate;
import com.pilot.core.prompt.PromptLibrary;
import com.pilot.core.tool.Availability;
import com.pilot.core.tool.BoundTool;
import com.pilot.core.tool.ToolResult;
import com.pilot.core.workspace.PathValidator;
import com.pilot.kit.schema.Param;
import com.pilot.kit.tool.ToolMeta;
import com.pilot.kit.util.Copies;

import lombok.Getter;

/**
 * {@code browser_agent}：独立隔离的浏览器子代理工具。
 *
 * <p>每个子代理拥有独立的浏览器上下文（{@code sessionId::browser::agentId}）与对话历史，
 * 只暴露禁用 {@code evaluate} 的结构化 {@code browser} 工具，执行后仅回传简洁结论与宿主机核验摘要。
 */
@ToolMeta(name = ToolNames.BROWSER_AGENT, parallelSafe = true)
public class BrowserSubagentTool extends BoundTool.ParallelReadOnly<BrowserSubagentTool.Args> {

    public record Args(@Param(desc = "要由浏览器子代理完成的页面任务、验证步骤或验收要求") String task,
        @Param(desc = "可选起始 URL（本机回环地址或外网公开 HTTPS）", required = false) String url,
        @Param(desc = "完成任务所需的必要背景信息（子代理不继承主对话历史，可在此补充前置条件、测试账号或接口预期）", required = false) String background,
        @Param(desc = "起始页面属于外网公开 HTTPS 时设为 true", required = false) Boolean external,
        @Param(desc = "外网浏览或交互的目的说明，便于用户审批与记录", required = false) String purpose,
        @Param(desc = "复用已有浏览器子代理（填入上次返回的 agent_id），继续其原页面与上下文", required = false) String resume_agent_id,
        @Param(desc = "在界面浏览器泳道显示的简短名称，例如「移动端回归」", required = false) String label,
        @Param(desc = "是否显式开启过程录屏（无头且无 UI 观看时默认关闭以提速）", required = false) Boolean record) {
        public Args(String task, String url, String background, Boolean external, String purpose, String resumeAgentId,
            String label) {
            this(task, url, background, external, purpose, resumeAgentId, label, null);
        }
    }

    public static final int DEFAULT_MAX_STEPS = 20;
    public static final int DEFAULT_MAX_SPAWNS_PER_RUN = 4;
    public static final int DEFAULT_MAX_CONCURRENT = 3;
    static final int MAX_RETAINED_SCREENSHOTS = 2;

    private static final Pattern RAW_HTML_DOC =
        Pattern.compile("(?is)<!doctype\\s+html[^>]*>[\\s\\S]*|<html\\b[^>]*>[\\s\\S]*?</html>");
    private static final Pattern RAW_DATA_IMAGE =
        Pattern.compile("data:image/[a-zA-Z0-9.+-]+;base64,[A-Za-z0-9+/=\\r\\n]{64,}");
    private static final PromptLibrary PROMPTS = PromptLibrary.standard(); // 标准提示词模板库

    public record Budget(int maxSteps, int maxSpawnsPerRun, int maxConcurrent) {
        public static final Budget DEFAULT =
            new Budget(DEFAULT_MAX_STEPS, DEFAULT_MAX_SPAWNS_PER_RUN, DEFAULT_MAX_CONCURRENT);

        /** 单次能走多少步、总共能新建多少次、允许同时执行多少个任务分别设限。 */
        public Budget {
            maxSteps = maxSteps < 2 ? DEFAULT_MAX_STEPS : Math.min(maxSteps, 60);
            maxSpawnsPerRun = maxSpawnsPerRun < 1 ? DEFAULT_MAX_SPAWNS_PER_RUN : Math.min(maxSpawnsPerRun, 16);
            maxConcurrent = maxConcurrent < 1 ? DEFAULT_MAX_CONCURRENT : Math.min(maxConcurrent, 8);
        }
    }

    public record Dependencies(BrowserBackend backend, String sessionId, String runId, PathValidator paths,
        ModelClient client, PermissionGate permissionGate, ApprovalBroker approvals, AgentLoop.Config config,
        Consumer<SessionEvent> events, BooleanSupplier cancelled, SpawnAgentTool.UsageSink usageSink,
        BrowserHandoffBroker handoffs, BrowserEvidenceRecorder evidenceSink) {
    }

    @Getter
    static class Invocation {
        private final String task;
        private final String url;
        private final String background;
        private final boolean external;
        private final String purpose;
        private final BrowserSubagentSessionPool.SubagentContext resumed;
        private final String agentId;
        private final String browserSessionId;
        private final String label;
        private final List<Message> priorHistory;
        private final Boolean record;
        private final String error;

        Invocation(String task, String url, String background, boolean external, String purpose,
            BrowserSubagentSessionPool.SubagentContext resumed, String agentId, String browserSessionId, String label,
            List<Message> priorHistory, Boolean record, String error) {
            this.task = task;
            this.url = url;
            this.background = background;
            this.external = external;
            this.purpose = purpose;
            this.resumed = resumed;
            this.agentId = agentId;
            this.browserSessionId = browserSessionId;
            this.label = label;
            this.priorHistory = priorHistory;
            this.record = record;
            this.error = error;
        }

        static Invocation error(String task, String error) {
            return new Invocation(task, "", "", false, "", null, "", "", "", List.of(), null, error);
        }
    }

    private final BrowserSubagentRunner runner; // 浏览器子代理执行器
    private final AtomicInteger runSpawns = new AtomicInteger(); // 本轮已创建的浏览器子代理计数

    public BrowserSubagentTool(Dependencies dependencies) {
        this(dependencies, Budget.DEFAULT);
    }

    public BrowserSubagentTool(Dependencies dependencies, Budget budget) {
        super(Args.class);
        this.runner = new BrowserSubagentRunner(dependencies, budget);
    }

    /** 会话删除或重置时释放跨轮保留的浏览器子代理上下文缓存。 */
    public static void clearSession(String sessionId) {
        BrowserSubagentSessionPool.clearSession(sessionId);
    }

    static int cachedSessionCount() {
        return BrowserSubagentSessionPool.cachedSessionCount();
    }

    static BrowserSubagentSessionPool sessionPoolFor(String sessionId) {
        return BrowserSubagentSessionPool.forSession(sessionId);
    }

    public BrowserSubagentTool withChildRoute(Supplier<String> route, Function<String, ModelClient> models) {
        runner.setChildRoute(route, models);
        return this;
    }

    public BrowserSubagentTool withHostObservations(BiConsumer<String, List<BrowserEvidenceRecord>> sink) {
        runner.setHostObservations(sink);
        return this;
    }

    public BrowserSubagentTool withAutoApprove(BooleanSupplier autoApprove) {
        runner.setAutoApprove(autoApprove);
        return this;
    }

    public BrowserSubagentTool withAutonomousLocalFence(BooleanSupplier autonomousLocalFence) {
        runner.setAutonomousLocalFence(autonomousLocalFence);
        return this;
    }

    public BrowserSubagentTool withRuntimeHealthListener(Consumer<BrowserTool.BrowserRuntimeHealth> listener) {
        runner.setRuntimeHealthListener(listener);
        return this;
    }

    public BrowserSubagentTool withSiteTrust(BiPredicate<String, Map<String, Object>> trust) {
        runner.setSiteTrust(trust);
        return this;
    }

    public BrowserSubagentTool withDomainAllowlist(Predicate<String> allowed) {
        runner.setDomainAllowlist(allowed);
        return this;
    }

    /** 子代理内部每步仍受 PermissionGate 与 ApprovalBroker 保护，工具委派本身不阻塞 READ_ONLY/ASK 规划。 */
    @Override
    public Availability availability() {
        return runner.availability();
    }

    @Override
    public String execute(Args args) {
        return executeResult(args).text();
    }

    @Override
    public ToolResult executeResult(Args args) {
        Invocation invocation = resolveInvocation(args);
        if (invocation.getError() != null) {
            return ToolResult.text(invocation.getError());
        }
        return runner.run(invocation);
    }

    static String buildHostFacts(String agentId, String browserSessionId, List<BrowserEvidenceRecord> records) {
        return buildHostFacts(agentId, browserSessionId, "", records);
    }

    static String buildHostFacts(String agentId, String browserSessionId, String routedModel,
        List<BrowserEvidenceRecord> records) {
        return BrowserSubagentHostFacts.build(agentId, browserSessionId, routedModel, records);
    }

    /** 防止子代理把整页原始 HTML 或 base64 图片直接粘贴进最终结论，污染主代理对话上下文。 */
    static String sanitizeConclusion(String raw) {
        if (raw == null || raw.isBlank()) {
            return "";
        }
        String cleaned = RAW_HTML_DOC.matcher(raw).replaceAll("[已省略原始 HTML 文档]");
        cleaned = RAW_DATA_IMAGE.matcher(cleaned).replaceAll("[已省略原始图片数据]");
        return cleaned.strip();
    }

    /** 首次打开和回到旧页面需要不同的操作提示。 */
    static String buildPrompt(String task, String url, String background, boolean external, String purpose,
        boolean resuming) {
        // 续跑时页面可能已被用户改过，先看当前状态，别照旧截图接着点。
        String resumePrefix = resuming
            ? "继续同一浏览器子代理任务（保留原页面与登录状态；先 observe 视觉确认当前状态再按需继续）。\n" : "";
        StringBuilder details = new StringBuilder();
        if (background != null && !background.isBlank()) {
            details.append("\n必要背景：").append(background.strip());
        }
        // 有明确起始地址才建议导航，没指定地址时不强迫刷新已有页面。
        if (!url.isBlank()) {
            details.append("\n起始地址：").append(url).append(external ? "（external=true）" : "")
                .append("\n建议首步直接调用 browser(action=\"navigate\", url=..., observeAfter=true) 一次拿到带元素编号角标的视口截图与交互清单。");
        }
        if (!purpose.isBlank()) {
            details.append("\n目的说明：").append(purpose);
        }
        return PROMPTS.render("subagent/browser-task",
            Map.of("resumePrefix", resumePrefix, "task", task, "details", details.toString())).strip();
    }

    /** 先确认要开新浏览器还是沿用已有页面，再准备交给子代理的背景和标识。 */
    private Invocation resolveInvocation(Args args) {
        String task = args == null || args.task() == null ? "" : args.task();
        if (task.isBlank()) {
            return Invocation.error(task, "ERROR: task 不能为空");
        }
        String resumeId = args.resume_agent_id() == null ? "" : args.resume_agent_id();
        BrowserSubagentSessionPool.SubagentContext resumed = null;
        // 指定了续跑就得找到原来的会话，不能悄悄改成新页面。只有新建才扣次数。
        if (!resumeId.isBlank()) {
            resumed = runner.sessionPool().find(resumeId);
            if (resumed == null) {
                return Invocation.error(task, "ERROR: 没有找到浏览器子代理 " + resumeId + " 的已有上下文，无法续跑");
            }
        } else if (runSpawns.incrementAndGet() > runner.budget().maxSpawnsPerRun()) {
            return Invocation.error(task, "ERROR: 本轮浏览器子代理创建次数已达上限 " + runner.budget().maxSpawnsPerRun()
                + " 次；请基于现有结果汇总交付，或传入 resume_agent_id 复用已有浏览器子代理。");
        }

        // 恢复时两种 ID 都要沿用，否则能读到旧对话却找不到原来的浏览器。
        String agentId = resumed != null ? resumed.getAgentId()
            : "bagent_" + UUID.randomUUID().toString().substring(0, 8);
        String browserSessionId = resumed != null ? resumed.getBrowserSessionId()
            : runner.sessionId() + "::browser::" + agentId;
        String requestedLabel = Copies.text(args.label());
        String label = !requestedLabel.isBlank() ? requestedLabel : resumed != null && !resumed.getLabel().isBlank()
            ? resumed.getLabel() : task.length() > 16 ? task.substring(0, 16) + "…" : task;
        String requestedUrl = Copies.trimmed(args.url());
        // 即便调用方没填 external，也要根据目标地址判断是否在访问外站。
        boolean isExternal = Boolean.TRUE.equals(args.external()) || BrowserCommand.isExternalUrl(requestedUrl);
        String requestedPurpose = Copies.trimmed(args.purpose());
        String effectivePurpose = !requestedPurpose.isBlank() ? requestedPurpose : (isExternal ? task.strip() : "");
        return new Invocation(task, requestedUrl, Copies.text(args.background()), isExternal, effectivePurpose, resumed,
            agentId, browserSessionId, label, resumed == null ? List.of() : resumed.getMessages(), args.record(), null);
    }
}
