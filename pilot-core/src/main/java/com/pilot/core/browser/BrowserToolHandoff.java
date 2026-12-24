package com.pilot.core.browser;

import com.pilot.core.tool.ToolResult;
import com.pilot.core.tool.ToolSupport;

import java.time.Duration;
import java.time.Instant;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * 遇到登录、验证码或支付时，把浏览器交给用户。等用户确认完成后，再告诉模型现在停在哪个页面。
 */
class BrowserToolHandoff {

    private static final Duration DEFAULT_HANDOFF_TIMEOUT = Duration.ofMinutes(10); // 交互会话接管默认超时
    private static final Duration DEFAULT_UNATTENDED_TIMEOUT = Duration.ofSeconds(15); // 无交互控制面板时的宽限超时
    private static final Set<String> HANDOFF_KINDS = Set.of("auth", "captcha", "payment", "manual");

    private final BrowserBackend backend; // 浏览器后端
    private final String sessionId; // 浏览器会话标识
    private final BrowserToolEvidence evidence; // 证据记录协作者
    private final BrowserToolAntiSpin antiSpin; // 防空转状态重置

    private BrowserHandoffBroker handoffBroker; // 接管协议协调器
    private Duration handoffTimeout = DEFAULT_HANDOFF_TIMEOUT; // 当前生效的接管等待上限
    private Duration unattendedHandoffTimeout = DEFAULT_UNATTENDED_TIMEOUT; // 无交互客户端宽限时长

    BrowserToolHandoff(BrowserBackend backend, String sessionId, BrowserToolEvidence evidence,
            BrowserToolAntiSpin antiSpin) {
        this.backend = backend;
        this.sessionId = sessionId;
        this.evidence = evidence;
        this.antiSpin = antiSpin;
    }

    void setBroker(BrowserHandoffBroker broker) {
        this.handoffBroker = broker;
    }

    void setHandoffTimeout(Duration timeout) {
        if (timeout != null && !timeout.isNegative() && !timeout.isZero()) {
            this.handoffTimeout = timeout;
        }
    }

    void setUnattendedHandoffTimeout(Duration timeout) {
        if (timeout != null && !timeout.isNegative() && !timeout.isZero()) {
            this.unattendedHandoffTimeout = timeout;
        }
    }

    ToolResult execute(Map<String, Object> args) {
        backend.setAgentControl(sessionId, false, "等待用户接管");
        try {
            return handleHandoff(args);
        } finally {
            // 取消、超时也要去掉“等待用户接管”的提示
            backend.setAgentControl(sessionId, false, "");
        }
    }

    private ToolResult handleHandoff(Map<String, Object> args) {
        antiSpin.reset();
        String kind = normalizeKind(ToolSupport.stringArg(args, "kind"));
        String reason = defaultReason(kind, ToolSupport.stringArg(args, "reason"));

        // 先去掉页面上的操作标记，免得挡住用户要点的按钮
        String currentUrl = resolveCurrentUrl(args);
        backend.clearOverlay(sessionId);
        BrowserToolEvidence.Source source = new BrowserToolEvidence.Source("handoff", currentUrl, "", Map.of(), kind);
        if (handoffBroker == null) {
            String note = "已请求用户接管浏览器（" + kind + "：" + reason + "）。请用户在页面完成后告知继续；恢复后先重新 snapshot 验证状态。";
            evidence.record(source, "handoff", note, null);
            return ToolResult.text(note);
        }

        // 面板连的是父会话，用户接管的却可能是子任务的浏览器，所以两个会话都要带上
        String parentSessionId = evidence.getParentSessionId();
        BrowserHandoffBroker.PendingHandoff pending = new BrowserHandoffBroker.PendingHandoff(
                "hoff_" + UUID.randomUUID().toString().substring(0, 8), parentSessionId, sessionId,
                evidence.getAgentId(), kind, reason, currentUrl, Instant.now(), null);
        evidence.record(source, "handoff", reason, null);
        try {
            CompletableFuture<BrowserHandoffBroker.Resolution> pendingFuture =
                    handoffBroker.request(pending, handoffTimeout);
            BrowserHandoffBroker.Resolution resolution = awaitResolution(pendingFuture, parentSessionId);
            if (resolution != null) return finalizeResolution(source, resolution);
            handoffBroker.cancel(sessionId, "无交互客户端连接");
            String note = "当前会话未连接交互式浏览器控制面板，无法进行人工接管（" + kind + "：" + reason
                    + "）。请勿继续等待接管；请改用自动化测试或接口验证，或在最终答复中如实说明受阻点。";
            evidence.record(source, "blocked", note, null);
            return ToolResult.text(note);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            handoffBroker.cancel(sessionId, "任务已中断");
            return ToolResult.text("ERROR: 等待用户完成浏览器接管时任务被中断");
        } catch (TimeoutException e) {
            handoffBroker.cancel(sessionId, "等待超时");
            return ToolResult.text("ERROR: 等待用户完成浏览器接管超时，已结束等待。");
        } catch (ExecutionException e) {
            handoffBroker.cancel(sessionId, "等待异常");
            return ToolResult.text("ERROR: 等待用户接管失败：" + e.getMessage());
        }
    }

    // 返回 null 表示没人连着面板。有人在但一直没确认，才按等待超时处理
    private BrowserHandoffBroker.Resolution awaitResolution(
            CompletableFuture<BrowserHandoffBroker.Resolution> pendingFuture, String parentSessionId)
            throws InterruptedException, ExecutionException, TimeoutException {
        // 面板可能还在打开，先给它一点时间连上，别让无人值守的任务白等十分钟
        boolean interactiveInitially = handoffBroker.hasInteractiveClient(parentSessionId);
        Duration initialWait = interactiveInitially || unattendedHandoffTimeout.compareTo(handoffTimeout) >= 0
                ? handoffTimeout : unattendedHandoffTimeout;
        try {
            return pendingFuture.get(initialWait.toMillis(), TimeUnit.MILLISECONDS);
        } catch (TimeoutException firstTimeout) {
            // 这段时间内连上了，就接着等同一个请求，已经等过的时间也算在总时长里
            if (initialWait.compareTo(handoffTimeout) < 0 && handoffBroker.hasInteractiveClient(parentSessionId)) {
                long remainingMs = Math.max(1L, handoffTimeout.toMillis() - initialWait.toMillis());
                return pendingFuture.get(remainingMs, TimeUnit.MILLISECONDS);
            }
            if (!handoffBroker.hasInteractiveClient(parentSessionId)) {
                return null;
            }
            throw firstTimeout;
        }
    }

    private ToolResult finalizeResolution(BrowserToolEvidence.Source source,
            BrowserHandoffBroker.Resolution resolution) {
        if (!resolution.completed()) {
            String cancelled = "已取消浏览器接管" + (resolution.note().isBlank() ? "" : "：" + resolution.note())
                    + "。请向用户确认下一步计划，不要重复盲目发起接管。";
            evidence.record(source, "blocked", cancelled, null);
            return ToolResult.text(cancelled);
        }

        // 用户可能已经切了标签页，接管前拿到的按钮编号不能再拿来点
        backend.invalidateRefs(sessionId);
        String describeText = "";
        String afterUrl = "";
        String afterTitle = "";
        String afterGate = "";
        BrowserBackend.Reply after = describeQuietly();
        if (after != null) {
            describeText = after.text() == null ? "" : after.text();
            afterUrl = BrowserToolSchema.str(after.metadata().get("url"));
            afterTitle = BrowserToolSchema.str(after.metadata().get("title"));
            afterGate = BrowserToolSchema.gateKindOf(after.metadata().get("gate"));
        }

        // 用户点了“完成”只说明可以继续操作，是否真的登录成功还要重新看页面
        String resumed = "用户已完成浏览器接管" + (resolution.note().isBlank() ? "" : "（说明：" + resolution.note() + "）")
                + "。旧页面引用（ref）已全部失效，请先重新 snapshot 验证当前页面与登录状态，再继续操作。"
                + (describeText.isBlank() ? "" : "\n" + describeText);
        BrowserToolEvidence.Source resumedSource = new BrowserToolEvidence.Source("handoff", afterUrl, afterTitle,
                after == null ? Map.of() : after.metadata(), afterGate);
        evidence.record(resumedSource, "ok", resumed, null);
        return ToolResult.text(resumed);
    }

    private String resolveCurrentUrl(Map<String, Object> args) {
        String currentUrl = BrowserToolSchema.targetUrl(args);
        BrowserBackend.Reply current = describeQuietly();
        if (current == null) return currentUrl;
        String describedUrl = BrowserToolSchema.str(current.metadata().get("url"));
        return describedUrl.isEmpty() ? currentUrl : describedUrl;
    }

    // 读不到页面也得允许用户接管，地址和标题可以稍后再取
    private BrowserBackend.Reply describeQuietly() {
        try {
            return backend.execute(sessionId, Map.of("op", "describe"), BrowserToolSchema.ACTION_TIMEOUT);
        } catch (BrowserBackend.BrowserException ignored) {
            return null;
        }
    }

    private static String normalizeKind(String rawKind) {
        if (rawKind == null) return "manual";
        String lower = rawKind.toLowerCase(Locale.ROOT);
        return HANDOFF_KINDS.contains(lower) ? lower : "manual";
    }

    private static String defaultReason(String kind, String reason) {
        if (reason != null) {
            return reason;
        }
        return switch (kind) {
            case "auth" -> "需要用户在页面完成登录或 MFA 验证";
            case "captcha" -> "需要用户在页面完成人机验证";
            case "payment" -> "需要用户在页面亲自确认并完成支付";
            default -> "需要用户接管浏览器完成后续操作";
        };
    }
}
