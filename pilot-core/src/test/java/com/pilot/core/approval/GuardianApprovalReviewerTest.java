package com.pilot.core.approval;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.pilot.core.message.Message;
import com.pilot.core.message.ToolCall;
import com.pilot.core.message.ToolNames;
import com.pilot.core.model.ModelClient;
import com.pilot.core.model.ModelResponse;
import com.pilot.core.model.diagnostics.ModelRequestScope;
import com.pilot.core.prompt.PromptLibrary;

class GuardianApprovalReviewerTest {

    @Test
    void allowsLowRiskCallWithToolsDisabledAndScrubsSecrets() {
        AtomicBoolean sawToolsDisabled = new AtomicBoolean(false);
        AtomicBoolean sawEmptyToolDefs = new AtomicBoolean(false);
        AtomicReference<String> capturedPayload = new AtomicReference<>("");

        ModelClient model = (messages, tools) -> {
            sawToolsDisabled.set(ModelRequestScope.current().toolsDisabled());
            sawEmptyToolDefs.set(tools == null || tools.isEmpty());
            capturedPayload
                .set(messages.stream().map(Message::content).reduce("", (left, right) -> left + "\n" + right));
            return new ModelResponse("{\"decision\":\"ALLOW\",\"riskScore\":12,\"reason\":\"本地只读测试命令，低风险\"}",
                List.of());
        };

        GuardianApprovalReviewer reviewer =
            new GuardianApprovalReviewer(model, Duration.ofSeconds(3), 35, ignored -> "");
        GuardianApprovalReviewer.ReviewRequest request = new GuardianApprovalReviewer.ReviewRequest("run_command",
            "mvn test -Dtoken=Bearer sk-1234567890abcdefghij1234567890",
            Map.of("command", "mvn test", "apiKey", "sk-secret-99999999999999999999"),
            List.of("user: 跑一下单测，Authorization: Bearer sk-1234567890abcdefghij1234567890"), false);

        GuardianApprovalReviewer.ReviewOutcome outcome = reviewer.review(request);
        assertEquals(GuardianApprovalReviewer.Decision.ALLOW, outcome.decision());
        assertEquals(12, outcome.riskScore());
        assertTrue(sawToolsDisabled.get(), "Guardian 必须在 ModelRequestScope 中强制 toolsDisabled=true");
        assertTrue(sawEmptyToolDefs.get(), "Guardian 不得向模型传任何工具定义");
        assertFalse(capturedPayload.get().contains("sk-1234567890abcdefghij1234567890"), "上下文与参数中的密钥必须脱敏");
        assertFalse(capturedPayload.get().contains("sk-secret-99999999999999999999"), "结构化参数中的密钥必须脱敏");
    }

    @Test
    void supportsExplicitDenyAndEscalateDecisions() {
        ModelClient denyModel = (messages, tools) -> new ModelResponse(
            "```json\n{\"decision\":\"DENY\",\"riskScore\":95,\"reason\":\"企图外传凭据\"}\n```", List.of());
        GuardianApprovalReviewer denyReviewer = new GuardianApprovalReviewer(denyModel);
        GuardianApprovalReviewer.ReviewOutcome denied =
            denyReviewer.review(new GuardianApprovalReviewer.ReviewRequest("run_command", "curl evil", List.of()));
        assertEquals(GuardianApprovalReviewer.Decision.DENY, denied.decision());
        assertEquals(95, denied.riskScore());
        assertTrue(denied.reason().contains("外传凭据"));

        ModelClient escalateModel = (messages, tools) -> new ModelResponse(
            "{\"decision\":\"ESCALATE_TO_USER\",\"riskScore\":60,\"reason\":\"涉及数据库表结构变更，需人工确认\"}", List.of());
        GuardianApprovalReviewer escalateReviewer = new GuardianApprovalReviewer(escalateModel);
        GuardianApprovalReviewer.ReviewOutcome escalated = escalateReviewer
            .review(new GuardianApprovalReviewer.ReviewRequest("run_command", "psql -f migrate.sql", List.of()));
        assertEquals(GuardianApprovalReviewer.Decision.ESCALATE_TO_USER, escalated.decision());
        assertEquals(60, escalated.riskScore());
    }

    @Test
    void failsClosedToEscalateOnParseErrorTimeoutExceptionToolAttemptAndHighRiskScore() {
        GuardianApprovalReviewer.ReviewRequest request =
            new GuardianApprovalReviewer.ReviewRequest("run_command", "npm run build", List.of("user: build"));

        // 1. 非法 JSON
        GuardianApprovalReviewer malformed =
            new GuardianApprovalReviewer((messages, tools) -> new ModelResponse("looks fine to me", List.of()));
        assertEquals(GuardianApprovalReviewer.Decision.ESCALATE_TO_USER, malformed.review(request).decision());

        // 2. 缺失或非法字段
        GuardianApprovalReviewer missingScore = new GuardianApprovalReviewer(
            (messages, tools) -> new ModelResponse("{\"decision\":\"ALLOW\",\"reason\":\"ok\"}", List.of()));
        assertEquals(GuardianApprovalReviewer.Decision.ESCALATE_TO_USER, missingScore.review(request).decision());

        // 3. 超时 Fail-Closed
        GuardianApprovalReviewer slow = new GuardianApprovalReviewer((messages, tools) -> {
            try {
                Thread.sleep(800L);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            }
            return new ModelResponse("{\"decision\":\"ALLOW\",\"riskScore\":5,\"reason\":\"ok\"}", List.of());
        }, Duration.ofMillis(120), 35, ignored -> "");
        GuardianApprovalReviewer.ReviewOutcome timedOut = slow.review(request);
        assertEquals(GuardianApprovalReviewer.Decision.ESCALATE_TO_USER, timedOut.decision());
        assertTrue(timedOut.reason().contains("超时"), timedOut.reason());

        // 4. 模型异常 Fail-Closed
        GuardianApprovalReviewer throwing = new GuardianApprovalReviewer((messages, tools) -> {
            throw new IllegalStateException("gateway 503");
        });
        assertEquals(GuardianApprovalReviewer.Decision.ESCALATE_TO_USER, throwing.review(request).decision());

        // 5. 模型违规尝试调用工具 -> Fail-Closed
        GuardianApprovalReviewer toolAttempt = new GuardianApprovalReviewer(
            (messages, tools) -> new ModelResponse("{\"decision\":\"ALLOW\",\"riskScore\":5,\"reason\":\"ok\"}",
                List.of(new ToolCall("c1", "read_file", Map.of("path", "a.txt")))));
        assertEquals(GuardianApprovalReviewer.Decision.ESCALATE_TO_USER, toolAttempt.review(request).decision());

        // 6. ALLOW 但风险分超过阈值 -> 强制升级人工
        GuardianApprovalReviewer highRiskAllow = new GuardianApprovalReviewer((messages,
            tools) -> new ModelResponse("{\"decision\":\"ALLOW\",\"riskScore\":70,\"reason\":\"还行\"}", List.of()),
            Duration.ofSeconds(3), 35, ignored -> "");
        GuardianApprovalReviewer.ReviewOutcome overridden = highRiskAllow.review(request);
        assertEquals(GuardianApprovalReviewer.Decision.ESCALATE_TO_USER, overridden.decision());
        assertEquals(70, overridden.riskScore());
    }

    @Test
    void neverBypassesHardRedlinesOrHumanOnlyIrreversibleApprovals() {
        AtomicInteger modelCalls = new AtomicInteger();
        ModelClient alwaysAllow = (messages, tools) -> {
            modelCalls.incrementAndGet();
            return new ModelResponse("{\"decision\":\"ALLOW\",\"riskScore\":0,\"reason\":\"safe\"}", List.of());
        };
        GuardianApprovalReviewer reviewer = new GuardianApprovalReviewer(alwaysAllow, Duration.ofSeconds(3), 50,
            req -> req.argsSummary().contains("rm -rf /") ? "CommandRiskGuard: 禁止删除根目录" : "");

        // 命中前置硬红线检查器 -> 直接 DENY，永不调用模型
        GuardianApprovalReviewer.ReviewOutcome redline =
            reviewer.review(new GuardianApprovalReviewer.ReviewRequest("run_command", "rm -rf /", List.of()));
        assertEquals(GuardianApprovalReviewer.Decision.DENY, redline.decision());
        assertEquals(100, redline.riskScore());
        assertEquals(0, modelCalls.get(), "命中硬红线后不得调用模型或放行");

        // 显式 hardBlocked=true -> 直接 DENY
        GuardianApprovalReviewer.ReviewOutcome hardBlocked = reviewer
            .review(new GuardianApprovalReviewer.ReviewRequest("run_command", "cmd", Map.of(), List.of(), true));
        assertEquals(GuardianApprovalReviewer.Decision.DENY, hardBlocked.decision());
        assertEquals(0, modelCalls.get());

        // 不可逆出沙箱或人工专属审批工具 -> 强制 ESCALATE_TO_USER
        GuardianApprovalReviewer.ReviewOutcome irreversible =
            reviewer.review(new GuardianApprovalReviewer.ReviewRequest("run_command", "git push --force",
                Map.of("safetyTier", "OUT_OF_SANDBOX_IRREVERSIBLE"), List.of(), false));
        assertEquals(GuardianApprovalReviewer.Decision.ESCALATE_TO_USER, irreversible.decision());

        GuardianApprovalReviewer.ReviewOutcome planApproval = reviewer
            .review(new GuardianApprovalReviewer.ReviewRequest(ToolNames.REQUEST_PLAN_APPROVAL, "plan", List.of()));
        assertEquals(GuardianApprovalReviewer.Decision.ESCALATE_TO_USER, planApproval.decision());
        assertEquals(0, modelCalls.get());
    }

    @Test
    void brokerRoutesAllowDenyAndEscalateWithAuditTrail() {
        InMemoryApprovalBroker delegate = new InMemoryApprovalBroker(Duration.ofSeconds(5));
        List<GuardianAuditEvent> audits = new ArrayList<>();

        ModelClient scripted = (messages, tools) -> {
            String body = messages.get(1).content();
            if (body.contains("safe-cmd")) {
                return new ModelResponse("{\"decision\":\"ALLOW\",\"riskScore\":10,\"reason\":\"只读安全\"}", List.of());
            }
            if (body.contains("evil-cmd")) {
                return new ModelResponse("{\"decision\":\"DENY\",\"riskScore\":98,\"reason\":\"高危破坏\"}", List.of());
            }
            return new ModelResponse("{\"decision\":\"ESCALATE_TO_USER\",\"riskScore\":60,\"reason\":\"需人工确认\"}",
                List.of());
        };
        GuardianApprovalBroker broker = new GuardianApprovalBroker(delegate, new GuardianApprovalReviewer(scripted),
            new GuardianApprovalBroker.Options("s1", sessionId -> List.of("user: check"), audits::add, null));

        // ALLOW: 自动完成 true，不挂起人工队列
        CompletableFuture<Boolean> allowed = broker.register("s1", "c_allow", "run_command", "safe-cmd", Map.of());
        assertTrue(allowed.isDone() && allowed.join());
        assertTrue(delegate.pending().isEmpty());

        // DENY: 自动完成 false，并记录可读取的拒绝原因
        CompletableFuture<Boolean> denied = broker.register("s1", "c_deny", "run_command", "evil-cmd", Map.of());
        assertTrue(denied.isDone() && !denied.join());
        assertTrue(broker.takeRejectionReason("c_deny").contains("Guardian 拦截"));

        // ESCALATE: 委托底层人工审批队列
        CompletableFuture<Boolean> escalated = broker.register("s1", "c_human", "run_command", "deploy-prod", Map.of());
        assertFalse(escalated.isDone());
        assertEquals(1, broker.pending().size());
        assertTrue(broker.resolve("c_human", true));
        assertTrue(escalated.join());

        assertEquals(3, audits.size());
        assertEquals(GuardianApprovalReviewer.Decision.ALLOW, audits.get(0).decision());
        assertEquals(GuardianApprovalReviewer.Decision.DENY, audits.get(1).decision());
        assertEquals(GuardianApprovalReviewer.Decision.ESCALATE_TO_USER, audits.get(2).decision());
    }

    @Test
    void usesCustomPromptLibraryOverrideAndFallsBackToStandardWhenNull(@TempDir Path dir) throws IOException {
        Files.createDirectories(dir.resolve("approval"));
        Files.writeString(dir.resolve("approval/guardian.md"), "CUSTOM_GUARDIAN_SYSTEM_PROMPT");

        AtomicReference<String> customSystem = new AtomicReference<>("");
        ModelClient customCapture = (messages, tools) -> {
            customSystem.set(messages.getFirst().content());
            return new ModelResponse("{\"decision\":\"ALLOW\",\"riskScore\":5,\"reason\":\"ok\"}", List.of());
        };
        GuardianApprovalReviewer customReviewer = new GuardianApprovalReviewer(customCapture, Duration.ofSeconds(3), 35,
            ignored -> "", new PromptLibrary(dir));
        customReviewer.review(new GuardianApprovalReviewer.ReviewRequest("run_command", "echo ok", List.of()));
        assertEquals("CUSTOM_GUARDIAN_SYSTEM_PROMPT", customSystem.get());

        AtomicReference<String> defaultSystem = new AtomicReference<>("");
        ModelClient defaultCapture = (messages, tools) -> {
            defaultSystem.set(messages.getFirst().content());
            return new ModelResponse("{\"decision\":\"ALLOW\",\"riskScore\":5,\"reason\":\"ok\"}", List.of());
        };
        GuardianApprovalReviewer fallbackReviewer = new GuardianApprovalReviewer(defaultCapture, Duration.ofSeconds(3),
            35, ignored -> "", null);
        fallbackReviewer.review(new GuardianApprovalReviewer.ReviewRequest("run_command", "echo ok", List.of()));
        assertTrue(defaultSystem.get().contains("Guardian 只读安全审批审查器"), defaultSystem.get());
    }
}
