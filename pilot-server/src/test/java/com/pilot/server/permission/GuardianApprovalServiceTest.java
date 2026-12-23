package com.pilot.server.permission;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.pilot.core.approval.ApprovalBroker;
import com.pilot.core.approval.GuardianApprovalReviewer;
import com.pilot.core.approval.InMemoryApprovalBroker;
import com.pilot.core.event.RunContinued;
import com.pilot.core.event.SessionEvent;
import com.pilot.core.message.Message;
import com.pilot.core.message.ToolNames;
import com.pilot.core.model.ModelResponse;
import com.pilot.core.tool.ToolRegistry;
import com.pilot.core.tool.command.RunCommandTool;
import com.pilot.core.workspace.PathValidator;
import com.pilot.server.model.ModelClientProvider;
import com.pilot.server.model.ModelProperties;
import com.pilot.server.model.ModelSettings;
import com.pilot.server.store.InMemorySettingsStore;

class GuardianApprovalServiceTest {
    @TempDir
    Path workspace;

    @Test
    void disabledByDefaultReturnsOriginalBrokerUntouched() {
        InMemoryApprovalBroker delegate = new InMemoryApprovalBroker(Duration.ofSeconds(5));
        GuardianApprovalService service =
            new GuardianApprovalService(GuardianApprovalProperties.disabled(), (messages, tools) -> null, null);
        assertFalse(service.isActive());
        assertSame(delegate, service.wrap(delegate,
            new GuardianApprovalService.WrapContext("s1", new ToolRegistry(), List::of, event -> {
            })));
        assertThrows(IllegalArgumentException.class, () -> service.wrap(null, null));
    }

    @Test
    void routesConfiguredLightweightModelEnforcesCommandRiskGuardHardRedlineAndEmitsAuditEvents() {
        InMemorySettingsStore store = new InMemorySettingsStore();
        ModelSettings settings = new ModelSettings(
            new ModelProperties("k", "https://api.openai.com/v1", "gpt-5.4", List.of("gpt-5.4", "gpt-5.1-mini")),
            store);
        AtomicReference<String> usedModel = new AtomicReference<>("");
        AtomicInteger modelCalls = new AtomicInteger();

        ModelClientProvider provider = new ModelClientProvider(settings, snapshot -> (messages, tools) -> {
            usedModel.set(snapshot.model());
            modelCalls.incrementAndGet();
            String body = messages.get(1).content();
            assertFalse(body.contains("sk-live-secret-999999999999"), "父会话历史凭据必须脱敏");
            return new ModelResponse("{\"decision\":\"ALLOW\",\"riskScore\":10,\"reason\":\"低风险测试命令\"}", List.of());
        });

        ToolRegistry tools = new ToolRegistry();
        tools.register(new RunCommandTool(new PathValidator(workspace)));

        GuardianApprovalProperties props = new GuardianApprovalProperties(true, "gpt-5.1-mini", 4_000L, 35);
        GuardianApprovalService service = new GuardianApprovalService(props, provider, settings);
        InMemoryApprovalBroker delegate = new InMemoryApprovalBroker(Duration.ofSeconds(5));
        List<SessionEvent> emitted = new ArrayList<>();
        ApprovalBroker wrapped = service.wrap(delegate, new GuardianApprovalService.WrapContext("s1", tools,
            () -> List.of(Message.user("帮我跑测试，Bearer sk-live-secret-999999999999")), emitted::add));

        // 1. 合法低风险命令 -> 走轻量模型 gpt-5.1-mini 自动放行并记录审计事件
        CompletableFuture<Boolean> allowed =
            wrapped.register("s1", "c_ok", ToolNames.RUN_COMMAND, "git status", Map.of("command", "git status"));
        assertTrue(allowed.isDone() && allowed.join());
        assertEquals("gpt-5.1-mini", usedModel.get());
        assertEquals(1, modelCalls.get());
        assertEquals(1, service.recentAuditEvents().size());
        assertEquals("s1", service.recentAuditEvents().getFirst().sessionId());
        assertEquals(GuardianApprovalReviewer.Decision.ALLOW, service.recentAuditEvents().getFirst().decision());
        assertTrue(emitted.stream().anyMatch(e -> e instanceof RunContinued rc && rc.reason().contains("自动放行")));

        // 2. 命中 CommandRiskGuard 硬红线的危险删除命令 -> 绝不调用模型、绝不放行、发出拦截审计事件
        CompletableFuture<Boolean> blocked =
            wrapped.register("s1", "c_hard", ToolNames.RUN_COMMAND, "rm -rf /", Map.of("command", "rm -rf /"));
        assertTrue(blocked.isDone() && !blocked.join());
        assertEquals(1, modelCalls.get(), "命中 CommandRiskGuard 硬红线后不得调用 Guardian 模型");
        assertTrue(wrapped.takeRejectionReason("c_hard").contains("Guardian 拦截"));
        assertEquals(2, service.recentAuditEvents().size());
        assertEquals(GuardianApprovalReviewer.Decision.DENY, service.recentAuditEvents().get(1).decision());
        assertTrue(emitted.stream().anyMatch(e -> e instanceof RunContinued rc && rc.reason().contains("安全拦截")));
    }
}
