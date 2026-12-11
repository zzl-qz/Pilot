package com.pilot.server.ide;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

import com.pilot.core.message.Message;
import com.pilot.core.model.ModelClient;
import com.pilot.core.model.ModelProfile;
import com.pilot.core.model.ModelResponse;
import com.pilot.core.model.ToolDefinition;
import com.pilot.core.model.diagnostics.ModelRequestScope;
import com.pilot.core.session.SessionService;
import com.pilot.core.session.model.Session;
import com.pilot.server.ide.IdeCompletionService.CompletionRequest;
import com.pilot.server.ide.IdeCompletionService.CompletionResponse;
import com.pilot.server.model.ModelClientProvider;
import com.pilot.server.model.ModelProperties;
import com.pilot.server.model.ModelSettings;
import com.pilot.server.store.InMemorySettingsStore;

class IdeCompletionServiceTest {

    @Test
    void assemblesFimPromptInsideToolsDisabledScope() {
        ModelSettings settings = configuredSettings("https://api.example.test/v1", "fast-model", "sk-test", "");
        AtomicReference<List<Message>> capturedMessages = new AtomicReference<>();
        AtomicReference<List<ToolDefinition>> capturedTools = new AtomicReference<>();
        AtomicReference<ModelRequestScope.State> capturedScope = new AtomicReference<>();

        ModelClient fakeClient = new ModelClient() {
            @Override
            public ModelProfile profile() {
                return profileFor("fast-model");
            }

            @Override
            public ModelResponse chat(List<Message> messages, List<ToolDefinition> tools) {
                capturedMessages.set(messages);
                capturedTools.set(tools);
                capturedScope.set(ModelRequestScope.current());
                return new ModelResponse("a + b;", List.of());
            }
        };

        IdeCompletionService service = new IdeCompletionService(fakeClient, settings, fixedClock(1_000L));
        CompletionRequest request = new CompletionRequest("/ws", "src/Demo.java", "java",
            "public int add(int a, int b) {\n    return ", "\n}", 2, 12, 8, null);

        CompletionResponse response = service.complete("sess-42", request);

        assertEquals(IdeCompletionService.STATUS_OK, response.status());
        assertEquals("a + b;", response.completion());
        assertEquals("fast-model", response.model());
        assertFalse(response.cached());
        assertTrue(response.latencyMs() >= 0L);

        assertTrue(capturedTools.get().isEmpty(), "补全调用不能携带任何工具定义");
        ModelRequestScope.State scope = capturedScope.get();
        assertEquals("ide-complete", scope.purpose());
        assertEquals("ide:complete:src/Demo.java", scope.cacheGroup());
        assertTrue(scope.toolsDisabled(), "补全调用必须在 toolsDisabled=true 作用域中执行");
        assertEquals("sess-42", scope.sessionId());
        assertEquals("", scope.runId());
        assertFalse(ModelRequestScope.current().toolsDisabled(), "退出补全调用后必须恢复 ThreadLocal 作用域");

        List<Message> messages = capturedMessages.get();
        assertEquals(2, messages.size());
        assertEquals("system", messages.get(0).role());
        assertTrue(messages.get(0).content().contains("<PREFIX>"));
        assertTrue(messages.get(0).content().contains("<SUFFIX>"));
        assertEquals("user", messages.get(1).role());
        String userPrompt = messages.get(1).content();
        assertTrue(userPrompt.contains("File: src/Demo.java"));
        assertTrue(userPrompt.contains("Language: java"));
        assertTrue(userPrompt.contains("Cursor: line 2, column 12"));
        assertTrue(userPrompt.contains("Max lines: 8"));
        assertTrue(userPrompt.contains("<PREFIX>public int add(int a, int b) {\n    return </PREFIX>"));
        assertTrue(userPrompt.contains("<SUFFIX>\n}</SUFFIX>"));
    }

    @Test
    void prefersExecutionModelViaModelClientProviderAndFallsBackToMainModel() {
        ModelSettings settings =
            configuredSettings("https://api.example.test/v1", "strong-main", "sk-test", "fast-exec");
        AtomicReference<String> requestedModel = new AtomicReference<>();
        ModelClientProvider provider = new ModelClientProvider(settings, snapshot -> new ModelClient() {
            @Override
            public ModelProfile profile() {
                return profileFor(snapshot.model());
            }

            @Override
            public ModelResponse chat(List<Message> messages, List<ToolDefinition> tools) {
                requestedModel.set(snapshot.model());
                return new ModelResponse("ok();", List.of());
            }
        });

        IdeCompletionService service = new IdeCompletionService(provider, settings, fixedClock(10_000L));
        CompletionRequest req = new CompletionRequest("/ws", "src/App.ts", "typescript", "run", "", 1, 4, null, null);

        CompletionResponse execRes = service.complete("s1", req);
        assertEquals("fast-exec", requestedModel.get());
        assertEquals("fast-exec", execRes.model());
        assertEquals(IdeCompletionService.STATUS_OK, execRes.status());

        // 清空 executionModel 后自动回落到 provider.forRun() 主模型
        settings.updatePhaseModels(null, "");
        CompletionResponse mainRes = service.complete("s1", req);
        assertEquals("strong-main", requestedModel.get());
        assertEquals("strong-main", mainRes.model());
        assertFalse(mainRes.cached(), "切换生效模型后不应复用旧模型缓存");

        // 显式指定 Tab 独立快模时优先路由到指定模型，且与主模型缓存隔离
        CompletionRequest explicitFastReq =
            new CompletionRequest("/ws", "src/App.ts", "typescript", "run", "", 1, 4, null, "qwen2.5-coder-flash");
        CompletionResponse fastRes = service.complete("s1", explicitFastReq);
        assertEquals("qwen2.5-coder-flash", requestedModel.get());
        assertEquals("qwen2.5-coder-flash", fastRes.model());
        assertFalse(fastRes.cached(), "独立快模应与主模型缓存键隔离");

        CompletionResponse fastHit = service.complete("s1", explicitFastReq);
        assertTrue(fastHit.cached(), "相同独立快模与上下文应命中缓存");
        assertEquals("qwen2.5-coder-flash", fastHit.model());
    }

    @Test
    void stripsMarkdownCodeFencesAndPreservesIndentation() {
        assertEquals("    return a + b;",
            IdeCompletionService.sanitizeCompletion("```java\n    return a + b;\n```\n", "if (ok) {\n", "\n}"));
        assertEquals("const x = 1;", IdeCompletionService.sanitizeCompletion("```\nconst x = 1;\n```", "", ""));
        assertEquals("value + 1", IdeCompletionService.sanitizeCompletion("```ts\nvalue + 1", "return ", ";"));
        assertEquals("a + b;", IdeCompletionService.sanitizeCompletion("a + b;", "return ", ""));
    }

    @Test
    void trimsPrefixAndSuffixOverlapsWithoutCorruptingIdentifiers() {
        assertEquals("a + b;", IdeCompletionService.sanitizeCompletion("return a + b;", "    return ", ""));
        assertEquals("const ok = true;", IdeCompletionService.sanitizeCompletion("    const ok = true;", "    ", ""));
        assertEquals("x, y", IdeCompletionService.sanitizeCompletion("x, y);\n", "call(", ");\n}"));
        assertEquals("return result;", IdeCompletionService.sanitizeCompletion("return result;\n}", "    ", "\n}"));
        assertEquals("a + b", IdeCompletionService.sanitizeCompletion("a + b;", "return ", ";"));
        assertEquals("data", IdeCompletionService.sanitizeCompletion("data", "const x = ", "alpha"),
            "不能误截断与后缀首字母恰好相同的标识符字符");
    }

    @Test
    void cachesRepeatHitsExpiresAfterTtlAndEvictsLruEntries() {
        ModelSettings settings = configuredSettings("https://api.example.test/v1", "fast-model", "sk-test", "");
        AtomicInteger calls = new AtomicInteger();
        AtomicLong nowMs = new AtomicLong(100_000L);
        Clock mutableClock = new MutableClock(nowMs);
        ModelClient fakeClient = (messages, tools) -> new ModelResponse("v" + calls.incrementAndGet() + ";", List.of());

        IdeCompletionService service = new IdeCompletionService(fakeClient, settings, mutableClock);
        CompletionRequest req = new CompletionRequest("/ws", "src/A.java", "java", "int x = ", "\n", 1, 9, null, null);

        CompletionResponse first = service.complete("s1", req);
        assertEquals("v1;", first.completion());
        assertFalse(first.cached());
        assertEquals(1, calls.get());

        // 相同上下文在 30s TTL 内命中缓存，不再调用模型
        nowMs.addAndGet(5_000L);
        CompletionResponse second = service.complete("s1", req);
        assertEquals("v1;", second.completion());
        assertTrue(second.cached());
        assertEquals(1, calls.get());

        // 超过 30s TTL 后失效并重新请求模型
        nowMs.addAndGet(IdeCompletionService.CACHE_TTL_MS + 1L);
        CompletionResponse afterTtl = service.complete("s1", req);
        assertEquals("v2;", afterTtl.completion());
        assertFalse(afterTtl.cached());
        assertEquals(2, calls.get());

        // 填充超过 64 条独立键触发 LRU 淘汰最早一条
        for (int i = 0; i < IdeCompletionService.CACHE_MAX_ENTRIES + 1; i++) {
            CompletionRequest distinct =
                new CompletionRequest("/ws", "src/F" + i + ".java", "java", "int n" + i + " = ", "", 1, 10, null, null);
            service.complete("s1", distinct);
        }
        int callsBefore = calls.get();
        CompletionResponse evicted = service.complete("s1", req);
        assertFalse(evicted.cached());
        assertEquals(callsBefore + 1, calls.get());
    }

    @Test
    void enforcesInputBoundsAndHandlesBlankRequests() {
        ModelSettings settings = configuredSettings("https://api.example.test/v1", "fast-model", "sk-test", "");
        AtomicInteger calls = new AtomicInteger();
        AtomicReference<String> capturedUserPrompt = new AtomicReference<>();
        String longOutput = String.join("\n", Collections.nCopies(30, "lineValue();"));

        ModelClient fakeClient = (messages, tools) -> {
            calls.incrementAndGet();
            capturedUserPrompt.set(messages.get(1).content());
            return new ModelResponse(longOutput, List.of());
        };

        IdeCompletionService service = new IdeCompletionService(fakeClient, settings, fixedClock(1_000L));

        // 空白输入直接跳过模型调用
        CompletionResponse blankRes = service.complete("s1",
            new CompletionRequest("/ws", "a.ts", "typescript", "   \n  ", "  ", 1, 1, null, null));
        assertEquals(IdeCompletionService.STATUS_EMPTY, blankRes.status());
        assertEquals("", blankRes.completion());
        assertEquals(0, calls.get());

        CompletionResponse nullRes = service.complete("s1", null);
        assertEquals(IdeCompletionService.STATUS_EMPTY, nullRes.status());
        assertEquals(0, calls.get());

        // 超长 prefix/suffix 截断至末 4000 / 首 1500 字符，且输出行数受限
        String hugePrefix = "A".repeat(2_000) + "B".repeat(IdeCompletionService.MAX_PREFIX_CHARS);
        String hugeSuffix = "C".repeat(IdeCompletionService.MAX_SUFFIX_CHARS) + "D".repeat(1_500);
        CompletionResponse bounded = service.complete("s1",
            new CompletionRequest("/ws", "src/Big.ts", "typescript", hugePrefix, hugeSuffix, 10, 1, 4, null));
        assertEquals(IdeCompletionService.STATUS_OK, bounded.status());
        assertEquals(4, bounded.completion().split("\n", -1).length);
        assertTrue(capturedUserPrompt.get().contains("<PREFIX>" + "B".repeat(IdeCompletionService.MAX_PREFIX_CHARS)));
        assertFalse(capturedUserPrompt.get().contains("A".repeat(10)));
        assertTrue(capturedUserPrompt.get().contains("<SUFFIX>" + "C".repeat(IdeCompletionService.MAX_SUFFIX_CHARS)));
        assertFalse(capturedUserPrompt.get().contains("D".repeat(10)));

        // 超大 maxLines 限制在 24 行，字符上限 1500
        String clampedLines = IdeCompletionService.sanitizeCompletion(longOutput, "", "", 99);
        assertEquals(IdeCompletionService.MAX_LINES_LIMIT, clampedLines.split("\n", -1).length);
        String clampedChars = IdeCompletionService.sanitizeCompletion("x".repeat(2_000), "", "", 24);
        assertEquals(IdeCompletionService.MAX_COMPLETION_CHARS, clampedChars.length());
    }

    @Test
    void returnsGracefulStatusWhenUnconfiguredLocalOrModelErrors() {
        AtomicInteger calls = new AtomicInteger();
        AtomicBoolean failNext = new AtomicBoolean(true);
        ModelClient flakyClient = (messages, tools) -> {
            calls.incrementAndGet();
            if (failNext.get()) {
                throw new RuntimeException("upstream timeout");
            }
            return new ModelResponse("recovered();", List.of());
        };

        // 云端端点且无 API Key -> unconfigured，绝不触发模型调用或 500
        ModelSettings cloudNoKey = configuredSettings("https://api.openai.com/v1", "gpt-4o-mini", "", "");
        IdeCompletionService unconfiguredService =
            new IdeCompletionService(flakyClient, cloudNoKey, fixedClock(1_000L));
        CompletionRequest req = new CompletionRequest("/ws", "src/Main.java", "java", "foo.", "", 1, 5, null, null);
        CompletionResponse unconfigured = unconfiguredService.complete("s1", req);
        assertEquals(IdeCompletionService.STATUS_UNCONFIGURED, unconfigured.status());
        assertEquals("", unconfigured.completion());
        assertEquals(0, calls.get());

        // 本地回环端点免 API Key -> 正常调用；遇到异常时返回 error 且不写入缓存
        ModelSettings localOllama = configuredSettings("http://127.0.0.1:11434/v1", "qwen2.5-coder", "", "");
        IdeCompletionService localService = new IdeCompletionService(flakyClient, localOllama, fixedClock(1_000L));
        CompletionResponse errored = localService.complete("s1", req);
        assertEquals(IdeCompletionService.STATUS_ERROR, errored.status());
        assertEquals("", errored.completion());
        assertEquals(1, calls.get());

        // 故障恢复后再次请求应成功（证明错误未被缓存）
        failNext.set(false);
        CompletionResponse recovered = localService.complete("s1", req);
        assertEquals(IdeCompletionService.STATUS_OK, recovered.status());
        assertEquals("recovered();", recovered.completion());
        assertFalse(recovered.cached());
        assertEquals(2, calls.get());
    }

    @Test
    void controllerSupportsSessionBoundAndDraftCompletionRoutes() {
        ModelSettings settings = configuredSettings("https://api.example.test/v1", "fast-model", "sk-test", "");
        AtomicReference<String> seenSession = new AtomicReference<>();
        ModelClient fakeClient = (messages, tools) -> {
            seenSession.set(ModelRequestScope.current().sessionId());
            return new ModelResponse("42;", List.of());
        };
        IdeCompletionService service = new IdeCompletionService(fakeClient, settings, fixedClock(1_000L));
        SessionService sessions = new SessionService();
        Session session = sessions.createSession("Demo", "/tmp/demo-ws");
        IdeCompletionController controller = new IdeCompletionController(sessions, service);

        IdeCompletionController.CompleteRequest body = new IdeCompletionController.CompleteRequest(null, "src/A.java",
            "java", "int answer = ", "", 1, 14, 6, null);

        CompletionResponse sessionRes = controller.completeForSession(session.id(), body);
        assertEquals(IdeCompletionService.STATUS_OK, sessionRes.status());
        assertEquals("42;", sessionRes.completion());
        assertEquals(session.id(), seenSession.get());

        CompletionResponse draftRes = controller.completeDraft(new IdeCompletionController.CompleteRequest("/tmp/draft",
            "Draft.ts", "typescript", "const x = ", "", 1, 11, 6, null));
        assertEquals(IdeCompletionService.STATUS_OK, draftRes.status());
        assertEquals("", seenSession.get());

        ResponseStatusException notFound =
            assertThrows(ResponseStatusException.class, () -> controller.completeForSession("missing-session", body));
        assertEquals(HttpStatus.NOT_FOUND, notFound.getStatusCode());
    }

    private static ModelSettings configuredSettings(String endpoint, String model, String apiKey,
        String executionModel) {
        ModelSettings settings =
            new ModelSettings(new ModelProperties(apiKey, endpoint, model, List.of()), new InMemorySettingsStore());
        if (executionModel != null && !executionModel.isBlank()) {
            settings.updatePhaseModels(null, executionModel);
        }
        return settings;
    }

    private static ModelProfile profileFor(String model) {
        return ModelProfile.resolve(null, model, ModelProfile.AUTO, ModelProfile.AUTO, "", null, null, null, null);
    }

    private static Clock fixedClock(long epochMs) {
        return Clock.fixed(Instant.ofEpochMilli(epochMs), ZoneOffset.UTC);
    }

    private static final class MutableClock extends Clock {
        private final AtomicLong epochMs;

        private MutableClock(AtomicLong epochMs) {
            this.epochMs = epochMs;
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return Instant.ofEpochMilli(epochMs.get());
        }
    }
}
