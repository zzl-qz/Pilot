package com.pilot.core.browser;

import com.pilot.core.message.ToolNames;
import com.pilot.core.tool.Availability;
import com.pilot.core.tool.LocalInteraction;
import com.pilot.core.tool.PromptedTool;
import com.pilot.core.tool.ToolResult;
import com.pilot.core.workspace.PathValidator;
import com.pilot.kit.util.Checks;
import com.pilot.kit.util.Copies;

import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.BiPredicate;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Predicate;

/**
 * 在隔离的浏览器里打开网页、操作表单，再用快照、截图和报错记录核对结果。
 * <p>
 * 查看页面和动手操作要分开判断。例如截图通常只读，但指定工作区文件就涉及写入。
 * 点击、输入、上传等还要看当前站点。用户可以为特定站点记住脚本授权。
 */
public class BrowserTool extends PromptedTool implements LocalInteraction {

    private final BrowserBackend backend; // 浏览器后端执行通道
    private final String sessionId; // 当前浏览器会话标识
    private final PathValidator paths; // 工作区路径校验器
    private final BrowserToolPolicy policy; // 哪些站点能访问，哪些操作需要用户确认
    private final BrowserToolEvidence evidence; // 记下页面报错和实际生成的文件
    private final BrowserToolHandoff handoff; // 等用户操作完再把当前页面交回模型
    private final BrowserToolExecutor executor; // 常规动作与 turbo batch 执行器

    // 同一会话里，无论是模型操作还是用户接管，都得记到同一份浏览器记录里
    public BrowserTool(BrowserBackend backend, String sessionId, PathValidator paths) {
        super(ToolNames.BROWSER);
        this.backend = Checks.isNotNull(backend, "backend 不能为空");
        this.sessionId = Copies.trimmedOr(sessionId, "default");
        this.paths = paths;
        this.policy = new BrowserToolPolicy(this.backend, this.sessionId, paths);
        this.evidence = new BrowserToolEvidence(this.sessionId);
        BrowserToolAntiSpin antiSpin = new BrowserToolAntiSpin();
        this.handoff = new BrowserToolHandoff(this.backend, this.sessionId, this.evidence, antiSpin);
        this.executor = new BrowserToolExecutor(this.backend, this.sessionId, paths, this.policy, this.evidence,
                antiSpin);
    }

    // 子任务也能开浏览器，记录时要能找回它属于哪次对话、哪一轮
    public BrowserTool withRunContext(String parentSessionId, String runId, String agentId) {
        evidence.setRunContext(parentSessionId, runId, agentId);
        return this;
    }

    public BrowserTool withEvidenceRecorder(BrowserEvidenceRecorder recorder) {
        evidence.setEvidenceRecorder(recorder);
        return this;
    }

    public BrowserTool withHandoffBroker(BrowserHandoffBroker broker) {
        handoff.setBroker(broker);
        return this;
    }

    /**
     * 用户记住本站的脚本授权后，不用每次执行都再问。上传和下载仍要另查。
     */
    public BrowserTool withSiteTrust(BiPredicate<String, Map<String, Object>> trust) {
        policy.setSiteTrust(trust);
        return this;
    }

    /**
     * 允许访问的域名既可能是本次会话临时放行的，也可能是用户以前保存的。
     */
    public BrowserTool withDomainAllowlist(Predicate<String> allowed) {
        policy.setDomainAllowlist(allowed);
        return this;
    }

    /**
     * 用当前配置覆盖环境变量里的允许和禁止访问清单。
     */
    public BrowserTool withHostPolicy(String allowHosts, String denyHosts) {
        policy.setHostPolicy(allowHosts, denyHosts);
        return this;
    }

    /**
     * 开了自动批准也要在执行前检查页面，例如支付操作仍要交给用户。
     */
    public BrowserTool withAutoApprove(BooleanSupplier autoApprove) {
        policy.setAutoApprove(autoApprove);
        return this;
    }

    /**
     * 本机测试页可以少弹几次确认。敏感页面和敏感文件仍要另外检查。
     */
    public BrowserTool withAutonomousLocalFence(BooleanSupplier autonomousLocalFence) {
        policy.setAutonomousLocalFence(autonomousLocalFence);
        return this;
    }

    /**
     * 把页面报错交给任务验收逻辑，避免仅凭工具返回的文字判断结果。
     */
    public BrowserTool withRuntimeHealthListener(Consumer<BrowserRuntimeHealth> listener) {
        evidence.setRuntimeHealthListener(listener);
        return this;
    }

    /**
     * 最近一次操作时，浏览器看到了哪些错误。
     */
    public Optional<BrowserRuntimeHealth> lastRuntimeHealth() {
        return evidence.lastRuntimeHealth();
    }

    // 开关 evaluate / cdp 权限（受限子代理可关闭，强制走结构化观测与脚本）
    public BrowserTool withAllowEvaluate(boolean allowEvaluate) {
        policy.setAllowEvaluate(allowEvaluate);
        return this;
    }

    // 配置常规有前端连接时的人工接管等待超时（测试可用短超时）
    BrowserTool withHandoffTimeout(Duration timeout) {
        handoff.setHandoffTimeout(timeout);
        return this;
    }

    // 配置无人值守/无前端连接时的快速接管等待超时
    BrowserTool withUnattendedHandoffTimeout(Duration timeout) {
        handoff.setUnattendedHandoffTimeout(timeout);
        return this;
    }

    /**
     * 浏览器实际报告的页面、控制台和网络错误，供后续检查使用。
     */
    public record BrowserRuntimeHealth(String action, String url, int consoleErrors, int pageErrors,
            int failedRequests, Boolean layoutPass, boolean inspected, boolean observationFailed, String status,
            String summary, Instant timestamp) {

        public BrowserRuntimeHealth {
            action = Copies.trimmed(action);
            url = Copies.trimmed(url);
            consoleErrors = Math.max(0, consoleErrors);
            pageErrors = Math.max(0, pageErrors);
            failedRequests = Math.max(0, failedRequests);
            status = Copies.trimmed(status);
            summary = Copies.trimmed(summary);
            timestamp = timestamp == null ? Instant.now() : timestamp;
        }

        public boolean hasRuntimeErrors() {
            return consoleErrors > 0 || pageErrors > 0 || failedRequests > 0;
        }

        public boolean layoutFailed() {
            return Boolean.FALSE.equals(layoutPass);
        }

        public boolean healthy() {
            return !hasRuntimeErrors() && !observationFailed && !layoutFailed() && !"error".equals(status)
                    && !"blocked".equals(status);
        }

        /**
         * 兼容几种浏览器返回格式。有的直接给错误数，有的把错误分组或逐项列出来。
         */
        public static BrowserRuntimeHealth fromMetadata(String action, String url, Map<String, Object> metadata,
                String status, String summary, boolean inspected) {
            Map<String, Object> meta = metadata == null ? Map.of() : metadata;
            int consoleErrors = extractErrorCount(meta, "consoleErrors", "consoleErrorCount");
            int pageErrors = extractErrorCount(meta, "pageErrors", "pageErrorCount");
            int failedRequests = extractErrorCount(meta, "failedRequests", "failedRequestCount");
            Boolean layoutPass = meta.get("layoutPass") instanceof Boolean pass ? pass : null;
            boolean observationFailed = Boolean.TRUE.equals(meta.get("observationFailed"))
                    || BrowserEvidenceRecord.OBSERVATION_FAILED.equals(summary);
            boolean effectiveInspected = inspected || Boolean.TRUE.equals(meta.get("inspected")) || layoutPass != null;
            return new BrowserRuntimeHealth(action, url, consoleErrors, pageErrors, failedRequests, layoutPass,
                    effectiveInspected, observationFailed, status, summary, Instant.now());
        }

        // 不同版本把计数放在不同位置，找到一份就够了，不能把同一批错误加两次
        private static int extractErrorCount(Map<String, Object> meta, String primaryKey, String altKey) {
            // 先看最外层，旧字段名也要认
            int direct = readCount(meta.get(primaryKey));
            if (direct >= 0) {
                return direct;
            }
            int alt = readCount(meta.get(altKey));
            if (alt >= 0) {
                return alt;
            }

            // 外层没有的话，再到各个分组里找
            for (String containerKey : List.of("counts", "runtime", "health", "diagnostics")) {
                if (meta.get(containerKey) instanceof Map<?, ?> nested) {
                    int nestedPrimary = readCount(nested.get(primaryKey));
                    if (nestedPrimary >= 0) {
                        return nestedPrimary;
                    }
                    int nestedAlt = readCount(nested.get(altKey));
                    if (nestedAlt >= 0) {
                        return nestedAlt;
                    }
                }
            }
            return 0;
        }

        // 给了明细就数条数，读不到时返回 -1，和确认没有错误的 0 区分开
        private static int readCount(Object raw) {
            if (raw instanceof Number n) {
                return Math.max(0, n.intValue());
            }
            if (raw instanceof Collection<?> list) {
                return list.size();
            }
            return -1;
        }
    }

    @Override
    public Map<String, Object> parameters() {
        return BrowserToolSchema.parameters(policy.isAllowEvaluate());
    }

    @Override
    public boolean readOnly(Map<String, Object> args) {
        return policy.readOnly(args);
    }

    @Override
    public boolean localInteraction(Map<String, Object> args) {
        return policy.localInteraction(args);
    }

    @Override
    public Availability availability() {
        return backend.availability();
    }

    @Override
    public boolean confirm(Map<String, Object> args) {
        return policy.confirm(args);
    }

    @Override
    public String approvalDescription(Map<String, Object> args) {
        return BrowserToolApproval.description(policy, paths, args);
    }

    @Override
    public Map<String, Object> approvalBinding(Map<String, Object> args) {
        return BrowserToolApproval.binding(policy, args);
    }

    @Override
    public String execute(Map<String, Object> args) {
        return executeResult(args).text();
    }

    // 操作意外中断也得撤掉“Agent 控制中”的提示，否则用户会以为浏览器还被占着
    @Override
    public ToolResult executeResult(Map<String, Object> args) {
        try {
            return dispatchAction(args);
        } catch (RuntimeException | Error failure) {
            backend.setAgentControl(sessionId, false, "");
            throw failure;
        }
    }

    static String validateAndSaveWorkspaceScreenshot(String rawScreenshotPath, Path workspaceOutput) {
        return BrowserToolScreenshots.validateAndSaveWorkspaceScreenshot(rawScreenshotPath, workspaceOutput);
    }

    static Duration timeout(String action, Map<String, Object> args) {
        return BrowserToolSchema.timeout(action, args);
    }

    public static Path nextRecordingDir(String browserSessionId) {
        return BrowserToolScreenshots.nextRecordingDir(browserSessionId);
    }

    public static Path nextRecordingFile(String browserSessionId) {
        return BrowserToolScreenshots.nextRecordingFile(browserSessionId);
    }

    // 用户接管时只等用户确认，不把 handoff 当作网页命令发给浏览器
    private ToolResult dispatchAction(Map<String, Object> args) {
        String action = BrowserToolSchema.action(args);
        ToolResult validation = validateAction(action, args);
        if (validation != null) {
            return validation;
        }
        if ("handoff".equals(action)) {
            return handoff.execute(args);
        }
        return executor.execute(action, args);
    }

    // 审批到执行之间页面可能已经跳转，用户也可能刚刚接手，发命令前还要再查
    private ToolResult validateAction(String action, Map<String, Object> args) {
        if (action == null) {
            return ToolResult.text("ERROR: 缺少参数 action");
        }
        if (!BrowserToolSchema.ACTIONS.contains(action)) {
            return ToolResult.text(
                    "ERROR: 未知 action: " + action + "；可用：" + String.join(", ", BrowserToolSchema.ACTIONS));
        }
        if (!policy.isAllowEvaluate() && ("evaluate".equals(action) || "cdp".equals(action))) {
            return ToolResult.text("ERROR: 当前浏览器子代理不允许执行 " + action + "；请使用 observe / snapshot / script 等结构化动作。");
        }

        // 支付页不能自动点，记下哪一页被拦住，方便用户接着操作
        String targetUrl = policy.effectiveTargetUrl(args);
        String paymentUrl = policy.paymentTargetUrl(action, args, targetUrl);
        if (!paymentUrl.isEmpty()) {
            String blocked = "已拦截敏感支付或结账页面上的自动操作（" + paymentUrl
                    + "）。请改用 browser(action=\"handoff\", kind=\"payment\", reason=\"请用户在页面上亲自完成支付或确认订单\") 交由用户完成。";
            evidence.record(new BrowserToolEvidence.Source(action, paymentUrl, "", Map.of(), "payment"), "blocked",
                    blocked, null);
            return ToolResult.text(blocked);
        }

        // 用户接手后仍可以看页面，但不能抢着点击、输入或切走标签页
        if (backend.interactionsPaused(sessionId) && BrowserToolSchema.PAUSED_BLOCKS.contains(action)) {
            return ToolResult.text("用户已接管浏览器并暂停了智能体的页面操作。"
                    + "登录、验证码或 MFA 请由用户在当前页面完成；snapshot / screenshot / console / network / wait 等观察动作仍可用。"
                    + "用户恢复后先重新 snapshot 验证登录态，不要重放接管前的旧 ref 或交互动作。");
        }
        return null;
    }
}
