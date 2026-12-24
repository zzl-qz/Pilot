package com.pilot.core.browser;

import com.pilot.core.browser.BrowserBatchReport.RunState;
import com.pilot.core.tool.ToolResult;
import com.pilot.core.workspace.PathValidator;
import com.pilot.kit.util.Copies;
import lombok.Getter;
import lombok.extern.slf4j.Slf4j;

import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;

/**
 * 把打开网页、填表、提交和检查结果放在一次浏览器调用里，按给定顺序逐步执行。
 * <p>
 * 执行期间可能发生跳转，用户也可能中途接手，所以每一步都要重新检查当前页面。
 * 某一步失败时，是否继续由 stopOnError 决定。
 */
@Slf4j
final class BrowserBatchExecutor {

    // 会修改页面状态或提交数据的交互类动作（在敏感支付页上禁止自动执行）
    private static final Set<String> INTERACTIVE_OPS = Set.of("click", "dblclick", "right_click", "hover", "fill",
            "fill_form", "type", "press", "paste", "select", "check", "uncheck", "scroll", "drag", "dialog", "emulate",
            "upload", "switch_tab");
    // 用户接管暂停浏览器后必须拦下的动作（包含导航与交互）
    private static final Set<String> PAUSE_BLOCKED_OPS = Set.of("navigate", "reload", "back", "forward", "resize",
            "click", "dblclick", "right_click", "hover", "fill", "fill_form", "type", "press", "paste", "select",
            "check", "uncheck", "scroll", "drag", "dialog", "emulate", "upload", "switch_tab");

    // 一批操作结束后也走单次操作的截图检查，免得把损坏的图片当成结果发出去
    @FunctionalInterface
    interface BatchFinalizer {
        ToolResult finish(String status, String text, String screenshotPath, Map<String, Object> metadata,
                String gateKind);
    }

    // 批量执行共享上下文
    @Getter
    static class Context {
        private final BrowserBackend backend; // 底层 Playwright 后端
        private final String sessionId; // 当前会话 ID
        private final PathValidator paths; // 工作区路径校验器（截图落地用）
        private final Supplier<Path> nextScreenshot; // 分配下一张临时截图路径
        private final BatchFinalizer finalizer; // 统一收口回调

        Context(BrowserBackend backend, String sessionId, PathValidator paths, Supplier<Path> nextScreenshot,
                BatchFinalizer finalizer) {
            this.backend = backend;
            this.sessionId = sessionId;
            this.paths = paths;
            this.nextScreenshot = nextScreenshot;
            this.finalizer = finalizer;
        }
    }

    // 同一批操作共用的站点许可和执行选项
    @Getter
    private static class StepScope {
        private final boolean approvedExternal; // 本批次是否已获外网/私网审批
        private final String approvedHost; // 锁定的已审批主机名
        private final String expectedUrl; // 审批时绑定的页面地址
        private final boolean fastStep; // 非最后一步的交互动作走快步通道，省去多余截图

        StepScope(boolean approvedExternal, String approvedHost, String expectedUrl, boolean fastStep) {
            this.approvedExternal = approvedExternal;
            this.approvedHost = approvedHost;
            this.expectedUrl = expectedUrl;
            this.fastStep = fastStep;
        }
    }

    private BrowserBatchExecutor() {
    }

    // 按顺序跑完这一批，把出错前做过哪些操作也一起返回
    static ToolResult execute(Context ctx, Map<String, Object> command) {
        // 先记下哪些输入是密码或验证码，后面写执行记录和报错时都要遮住
        List<Map<String, Object>> steps = extractSteps(command);
        boolean stopOnError = !Boolean.FALSE.equals(command.get("stopOnError"));
        int delayMs = command.get("delayMs") instanceof Number n ? Math.clamp(n.intValue(), 0, 1000) : 0;
        boolean approvedExternal = Boolean.TRUE.equals(command.get("approvedExternal"));
        String approvedHost = BrowserBatchReport.str(command.get("approvedHost"));
        String expectedUrl = BrowserBatchReport.str(command.get("expected_url"));
        boolean observeAfter = Boolean.TRUE.equals(command.get("observeAfter"));

        RunState state = new RunState();
        state.setLastUrl(Copies.firstNonBlank(ctx.getBackend().currentUrl(ctx.getSessionId()), expectedUrl));
        BrowserBatchReport.collectSensitiveValues(steps, state.getSecrets());

        // 先告诉用户浏览器正在自动操作，随后每一步都要允许用户接手
        ctx.getBackend().setAgentControl(ctx.getSessionId(), true, "批量执行 " + steps.size() + " 步");
        for (int i = 0; i < steps.size(); i++) {
            Map<String, Object> step = steps.get(i);
            int stepNo = i + 1;
            String op = BrowserBatchReport.str(step.get("op")).toLowerCase(Locale.ROOT);
            ToolResult guardBlocked = checkStepSafety(ctx, state, stepNo, steps.size(), op, approvedExternal,
                    approvedHost);
            if (guardBlocked != null) {
                return guardBlocked;
            }
            boolean fastStep = i + 1 < steps.size() && INTERACTIVE_OPS.contains(op);
            ToolResult failed = executeSingleStep(ctx, state, step, stepNo, steps.size(), op,
                    new StepScope(approvedExternal, approvedHost, expectedUrl, fastStep), stopOnError);
            if (failed != null) return failed;
            if (delayMs > 0 && i + 1 < steps.size()) sleepDelay(delayMs);
        }

        // 若调用方要求执行完顺手看一眼，且最后一步本身不是观测/截图，就补拍一次视口
        String freshObservation = "";
        if (observeAfter && !"observe".equals(state.getLastExecutedOp())
                && !"screenshot".equals(state.getLastExecutedOp())) {
            freshObservation = captureFreshObservation(ctx, state);
        }
        String body = BrowserBatchReport.buildSuccessText(state, steps.size(), freshObservation);
        String status = state.getFailedSteps() > 0 ? "error" : "ok";
        return ctx.getFinalizer().finish(status, body, state.getLastScreenshot(),
                BrowserBatchReport.buildMergedMetadata(state), "");
    }

    static String maskSecrets(String text, List<String> secrets) {
        return BrowserBatchReport.maskSecrets(text, secrets);
    }

    // 当前页可能和批准时不同，不能沿用第一步检查的结果
    private static ToolResult checkStepSafety(Context ctx, RunState state, int stepNo, int total, String op,
            boolean approvedExternal, String approvedHost) {
        // 用户已经接手，不能抢走他正在输入的焦点
        if (ctx.getBackend().interactionsPaused(ctx.getSessionId()) && PAUSE_BLOCKED_OPS.contains(op)) {
            state.getTrace().add(stepNo + ". [PAUSED] " + op + ": 用户已接管浏览器");
            String text = "用户已接管浏览器并暂停了批量操作（停在第 " + stepNo + "/" + total + " 步 " + op
                    + " 前）。登录、验证码或 MFA 请由用户在当前页面完成；恢复后先重新 snapshot 验证状态。\n已完成轨迹：\n"
                    + String.join("\n", state.getTrace());
            return ctx.getFinalizer().finish("blocked", text, state.getLastScreenshot(),
                    BrowserBatchReport.buildMergedMetadata(state), "manual");
        }

        // 普通页面也可能在上一步后跳到了付款页，这时只能请用户接手
        String liveUrl = Copies.firstNonBlank(ctx.getBackend().currentUrl(ctx.getSessionId()), state.getLastUrl());
        if (INTERACTIVE_OPS.contains(op) && BrowserCommand.isPaymentUrl(liveUrl)) {
            state.getTrace().add(stepNo + ". [BLOCKED] " + op + ": 敏感支付页面");
            String text = "已拦截敏感支付或结账页面上的自动操作（" + liveUrl + "，批量第 " + stepNo + "/" + total
                    + " 步）。请改用 browser(action=\"handoff\", kind=\"payment\", reason=\"请用户在页面上亲自完成支付或确认订单\") 交由用户完成。\n已完成轨迹：\n"
                    + String.join("\n", state.getTrace());
            return ctx.getFinalizer().finish("blocked", text, state.getLastScreenshot(),
                    BrowserBatchReport.buildMergedMetadata(state), "payment");
        }

        // 从本机网页跳到了外网，原本的本地操作许可不再适用
        if (!approvedExternal && BrowserCommand.isExternalUrl(liveUrl)) {
            state.getTrace().add(stepNo + ". [BLOCKED] " + op + ": 未审批外网页面 " + liveUrl);
            String text = "ERROR: 批量操作第 " + stepNo + "/" + total + " 步前检测到页面已跳转至未审批外网地址（" + liveUrl
                    + "），已中止后续步骤。\n已完成轨迹：\n" + String.join("\n", state.getTrace());
            return ctx.getFinalizer().finish("blocked", text, state.getLastScreenshot(),
                    BrowserBatchReport.buildMergedMetadata(state), "");
        }

        // 用户允许访问的是刚才那个站点，换了域名也要停下
        if (!approvedExternal || approvedHost.isEmpty() || liveUrl.isBlank()
                || BrowserCommand.sameBatchExternalHost(BrowserCommand.hostOf(liveUrl), approvedHost)) {
            return null;
        }
        state.getTrace().add(stepNo + ". [BLOCKED] " + op + ": 越过已审批站点边界 " + liveUrl);
        String text = "ERROR: 批量操作第 " + stepNo + "/" + total + " 步越过已审批外网站点边界（当前：" + liveUrl + "，预期域名："
                + approvedHost + "），已中止。\n已完成轨迹：\n" + String.join("\n", state.getTrace());
        return ctx.getFinalizer().finish("blocked", text, state.getLastScreenshot(),
                BrowserBatchReport.buildMergedMetadata(state), "");
    }

    // 普通步骤失败时看 stopOnError，允许继续也得把这次失败记下来
    private static ToolResult executeSingleStep(Context ctx, RunState state, Map<String, Object> step, int stepNo,
            int total, String op, StepScope scope, boolean stopOnError) {
        try {
            BrowserBackend.Reply reply = runScopedStep(ctx, state, step, op, scope);
            BrowserBatchReport.recordStepSuccess(state, stepNo, op, reply);
            return null;
        } catch (BrowserBackend.BrowserException failure) {
            state.setFailedSteps(state.getFailedSteps() + 1);
            String reason = BrowserBatchReport.maskSecrets(
                    BrowserBatchReport.firstLine(failure.getMessage(), "步骤执行失败"), state.getSecrets());
            state.getTrace().add(stepNo + ". [FAIL] " + op + ": " + reason);
            if (stopOnError) return failFastResult(ctx, state, stepNo, total, op, reason);
            return null;
        }
    }

    // 有些检查要组合几次浏览器查询，其他操作可以直接发过去
    private static BrowserBackend.Reply runScopedStep(Context ctx, RunState state, Map<String, Object> step, String op,
            StepScope scope) {
        // 这三项由 Java 端核对结果，浏览器只需提供当前页面的信息
        if ("assert_text".equals(op)) {
            return BrowserBatchAssertions.executeAssertText(ctx, step);
        }
        if ("assert_url".equals(op)) {
            return BrowserBatchAssertions.executeAssertUrl(ctx, state, step);
        }
        if ("assert_no_errors".equals(op)) {
            return BrowserBatchAssertions.executeAssertNoErrors(ctx, state, step);
        }

        // 每一步用一份独立的参数，避免这一步的截图路径影响下一步
        Map<String, Object> stepCmd = new LinkedHashMap<>(step);
        if (scope.isFastStep()) stepCmd.put("_fastBatch", true);
        Path workspaceOutput = resolveStepScreenshotOutput(ctx, op, step, stepCmd);
        if ("observe".equals(op) || "screenshot".equals(op)) {
            stepCmd.put("path", ctx.getNextScreenshot().get().toString());
        }
        applyApprovedExternalScope(stepCmd, scope);

        // 下发 sidecar 执行；如果步骤带了工作区 outputPath，顺手把截图落到工作区
        Duration stepTimeout = BrowserTool.timeout(op, step);
        BrowserBackend.Reply reply = ctx.getBackend().execute(ctx.getSessionId(), stepCmd, stepTimeout);
        if (workspaceOutput != null) return finalizeWorkspaceScreenshot(ctx, reply, workspaceOutput);
        return reply;
    }

    // 工作区的保存位置由 Java 校验，浏览器只拿到临时截图路径
    private static Path resolveStepScreenshotOutput(Context ctx, String op, Map<String, Object> step,
            Map<String, Object> stepCmd) {
        if (!"screenshot".equals(op)) return null;
        stepCmd.remove("outputPath");
        BrowserCommand.OutputPathResolution res = BrowserCommand.resolveScreenshotOutputPath(step, ctx.getPaths());
        if (res.error() != null) throw new BrowserBackend.BrowserException(res.error());
        return res.target();
    }

    // 把整批获准访问的站点带到这一步，避免子步骤另选域名
    private static void applyApprovedExternalScope(Map<String, Object> stepCmd, StepScope scope) {
        if (!scope.isApprovedExternal()) return;
        stepCmd.put("approvedExternal", true);
        if (!scope.getApprovedHost().isEmpty()) stepCmd.put("approvedHost", scope.getApprovedHost());
        if (!scope.getExpectedUrl().isEmpty()) stepCmd.put("expected_url", scope.getExpectedUrl());
    }

    // 校验 sidecar 产出的截图并复制到工作区目标路径，同时把展示路径写回元数据与正文
    private static BrowserBackend.Reply finalizeWorkspaceScreenshot(Context ctx, BrowserBackend.Reply reply,
            Path workspaceOutput) {
        String saveError = BrowserTool.validateAndSaveWorkspaceScreenshot(reply.screenshot(), workspaceOutput);
        if (saveError != null) {
            throw new BrowserBackend.BrowserException(saveError);
        }
        String displayPath = ctx.getPaths() != null ? ctx.getPaths().display(workspaceOutput)
                : workspaceOutput.toAbsolutePath().normalize().toString();
        Map<String, Object> enrichedMeta = new LinkedHashMap<>(reply.metadata());
        enrichedMeta.put("outputPath", displayPath);
        String baseText = reply.text() == null ? "已截图" : reply.text();
        return new BrowserBackend.Reply(baseText + "\n工作区截图: " + displayPath, reply.screenshot(), enrichedMeta);
    }

    // 出错后先看看页面停在哪里，给用户的报告里就能带上失败时的画面
    private static ToolResult failFastResult(Context ctx, RunState state, int stepNo, int total, String op,
            String reason) {
        String observation = captureFreshObservation(ctx, state);
        String body = BrowserBatchReport.buildFailFastText(state, stepNo, total, op, reason, observation);
        return ctx.getFinalizer().finish("error", body, state.getLastScreenshot(),
                BrowserBatchReport.buildMergedMetadata(state), "");
    }

    // 拍一次带标注的当前视口观测，失败或收尾时附给模型看；本身失败时不覆盖原错误
    private static String captureFreshObservation(Context ctx, RunState state) {
        Map<String, Object> observeCmd = new LinkedHashMap<>();
        observeCmd.put("op", "observe");
        observeCmd.put("path", ctx.getNextScreenshot().get().toString());
        observeCmd.put("annotate", true);
        observeCmd.put("viewportOnly", true);

        // 页面上可能还留着刚才输入的密码，拿到文字后先遮住敏感内容，再控制长度
        try {
            BrowserBackend.Reply reply = ctx.getBackend().execute(ctx.getSessionId(), observeCmd,
                    BrowserTool.timeout("observe", Map.of()));
            BrowserBatchReport.mergeMetadata(state, reply);
            String text = reply == null || reply.text() == null ? "" : reply.text();
            return BrowserBatchReport.clip(BrowserBatchReport.maskSecrets(text, state.getSecrets()),
                    BrowserBatchReport.MAX_OBSERVATION_TEXT_CHARS);
        } catch (BrowserBackend.BrowserException e) {
            log.debug("批量操作追加视口观测失败: {}", e.getMessage());
            return "（未能获取最新视口观测："
                    + BrowserBatchReport.maskSecrets(BrowserBatchReport.firstLine(e.getMessage(), "未知错误"),
                            state.getSecrets())
                    + "）";
        }
    }

    // 安全提取 command 中的 steps 列表，过滤掉非 Map 项
    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> extractSteps(Map<String, Object> command) {
        Object raw = command.get("steps");
        if (!(raw instanceof List<?> list)) {
            return List.of();
        }
        List<Map<String, Object>> steps = new ArrayList<>(list.size());
        for (Object item : list) {
            if (item instanceof Map<?, ?> map) {
                steps.add((Map<String, Object>) map);
            }
        }
        return steps;
    }

    // 步骤间可选延时；被中断时第一时间恢复中断标志
    private static void sleepDelay(int delayMs) {
        try {
            Thread.sleep(delayMs);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
