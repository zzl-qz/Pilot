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
 * 在隔离浏览器里验证 Web 应用的工具门面：支持页面导航、DOM 快照、交互/填表/上传、截图与控制台网络诊断
 * <p>
 * 权限按动作区分：观察类（导航 / 快照 / 截图 / 控制台 / 网络 / 等待）视为只读；
 * 点击、输入、选择、上传为本机交互（{@link LocalInteraction}）；evaluate 默认每次审批，除非用户为站点记住了授权。
 */
public class BrowserTool extends PromptedTool implements LocalInteraction {

    private final BrowserBackend backend; // 浏览器后端执行通道
    private final String sessionId; // 当前浏览器会话标识
    private final PathValidator paths; // 工作区路径校验器
    private final BrowserToolPolicy policy; // 权限分类、域名白名单与本地自治围栏
    private final BrowserToolEvidence evidence; // 结构化证据与运行态健康信号分发器
    private final BrowserToolHandoff handoff; // 用户人工接管等待协作者
    private final BrowserToolExecutor executor; // 常规动作与 turbo batch 执行器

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
     * 站点级授权断言：用户在审批卡上「记住这个站点」后，{@code evaluate} 不再逐次打断；上传、下载与敏感页不受影响
     */
    public BrowserTool withSiteTrust(BiPredicate<String, Map<String, Object>> trust) {
        policy.setSiteTrust(trust);
        return this;
    }

    /**
     * 外网域名白名单断言：返回 true 表示该域名已在本会话或永久白名单内，普通页面访问免重复弹窗审批
     */
    public BrowserTool withDomainAllowlist(Predicate<String> allowed) {
        policy.setDomainAllowlist(allowed);
        return this;
    }

    /**
     * 显式配置主机放行/拒绝清单（覆盖进程环境变量 PILOT_BROWSER_ALLOW_HOSTS / PILOT_BROWSER_DENY_HOSTS）
     */
    public BrowserTool withHostPolicy(String allowHosts, String denyHosts) {
        policy.setHostPolicy(allowHosts, denyHosts);
        return this;
    }

    /**
     * 完全放行（AUTO）模式断言：为 true 时内置浏览器操作直接放行；支付页交接与危险下载审查仍由执行层兜底
     */
    public BrowserTool withAutoApprove(BooleanSupplier autoApprove) {
        policy.setAutoApprove(autoApprove);
        return this;
    }

    /**
     * 本地回环自治围栏：开启时允许严格回环且非敏感页面的 evaluate / script 与工作区内非敏感 upload 免审批弹窗
     */
    public BrowserTool withAutonomousLocalFence(BooleanSupplier autonomousLocalFence) {
        policy.setAutonomousLocalFence(autonomousLocalFence);
        return this;
    }

    /**
     * 注册浏览器运行态健康信号回调，供完成门禁等组件直接消费结构化健康证据
     */
    public BrowserTool withRuntimeHealthListener(Consumer<BrowserRuntimeHealth> listener) {
        evidence.setRuntimeHealthListener(listener);
        return this;
    }

    /**
     * 返回最近一次浏览器操作提取出的结构化运行态健康信号
     */
    public Optional<BrowserRuntimeHealth> lastRuntimeHealth() {
        return evidence.lastRuntimeHealth();
    }

    public BrowserTool withAllowEvaluate(boolean allowEvaluate) {
        policy.setAllowEvaluate(allowEvaluate);
        return this;
    }

    BrowserTool withHandoffTimeout(Duration timeout) {
        handoff.setHandoffTimeout(timeout);
        return this;
    }

    BrowserTool withUnattendedHandoffTimeout(Duration timeout) {
        handoff.setUnattendedHandoffTimeout(timeout);
        return this;
    }

    /**
     * 从 sidecar 返回的 {@code metadata} 规范化提取的浏览器运行态健康证据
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
         * 从 sidecar 返回的原始 metadata 规范化构造健康对象，兼容顶层计数、嵌套 runtime/counts 对象与列表形态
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

        private static int extractErrorCount(Map<String, Object> meta, String primaryKey, String altKey) {
            int direct = readCount(meta.get(primaryKey));
            if (direct >= 0) {
                return direct;
            }
            int alt = readCount(meta.get(altKey));
            if (alt >= 0) {
                return alt;
            }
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
        String targetUrl = policy.effectiveTargetUrl(args);
        String paymentUrl = policy.paymentTargetUrl(action, args, targetUrl);
        if (!paymentUrl.isEmpty()) {
            String blocked = "已拦截敏感支付或结账页面上的自动操作（" + paymentUrl
                    + "）。请改用 browser(action=\"handoff\", kind=\"payment\", reason=\"请用户在页面上亲自完成支付或确认订单\") 交由用户完成。";
            evidence.record(new BrowserToolEvidence.Source(action, paymentUrl, "", Map.of(), "payment"), "blocked",
                    blocked, null);
            return ToolResult.text(blocked);
        }
        // 用户接管：交互与导航温和拦下，观察类放行以提供页面上下文
        if (backend.interactionsPaused(sessionId) && BrowserToolSchema.PAUSED_BLOCKS.contains(action)) {
            return ToolResult.text("用户已接管浏览器并暂停了智能体的页面操作。"
                    + "登录、验证码或 MFA 请由用户在当前页面完成；snapshot / screenshot / console / network / wait 等观察动作仍可用。"
                    + "用户恢复后先重新 snapshot 验证登录态，不要重放接管前的旧 ref 或交互动作。");
        }
        return null;
    }
}
