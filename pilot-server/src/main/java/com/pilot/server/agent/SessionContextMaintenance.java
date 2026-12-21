package com.pilot.server.agent;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

import com.pilot.core.event.ContextCompacted;
import com.pilot.core.event.ModelRequestCompleted;
import com.pilot.core.event.SessionEvent;
import com.pilot.core.loop.CompactionStateSnapshot;
import com.pilot.core.loop.ContextCompactor;
import com.pilot.core.message.Message;
import com.pilot.core.model.ContextComposition;
import com.pilot.core.model.MeteredModelClient;
import com.pilot.core.model.ModelCapacity;
import com.pilot.core.model.ModelClient;
import com.pilot.core.model.ModelUsage;
import com.pilot.core.model.RequestReport;
import com.pilot.core.model.ToolDefinition;
import com.pilot.core.model.diagnostics.ModelRequestScope;
import com.pilot.core.session.SessionService;
import com.pilot.core.session.model.Session;
import com.pilot.core.session.repository.ConversationRepository;
import com.pilot.core.util.Texts;
import com.pilot.kit.util.Checks;
import com.pilot.server.config.AgentProperties;
import com.pilot.server.model.ModelSettings;
import com.pilot.server.run.RunRegistry;
import com.pilot.server.run.RunStarter.CompactionResult;
import com.pilot.server.run.RunStarter.ContextStatus;
import com.pilot.server.run.RunStarter.NextStepSuggestionResponse;

import lombok.extern.slf4j.Slf4j;

/**
 * 会话上下文维护协作者：统一管理前缀缓存快照、上下文用量统计、手动压缩、节点摘要与空输入框下一步建议，
 * 让 {@link AgentRunService} 聚焦于运行生命周期与队列调度。
 */
@Slf4j
final class SessionContextMaintenance {
    private static final int MAX_SESSION_PREFIX_CACHE = 256;

    @FunctionalInterface
    interface EventPublisher {
        void publish(String sessionId, String runId, SessionEvent event);
    }

    @FunctionalInterface
    private interface CompactionRunner {
        ContextCompactor.Outcome run(ContextCompactor compactor, List<Message> working, List<Message> history,
            int tokensBefore);
    }

    record ContextDeps(SessionService sessions, ConversationRepository conversations, RunRegistry registry,
        SessionQueue sessionQueue) {
    }

    record ModelDeps(ModelClient modelClient, AgentProperties properties, ModelSettings modelSettings) {
    }

    private record CompactionCopy(String activeRunError, String raceStartError, String raceHistoryError,
        String unchangedMessage, String successPrefix, String successSuffix) {
    }

    private record CompactionSnapshot(List<Message> history, int tokensBefore, SessionPrefixSnapshot prefix,
        CompactionResult shortCircuit) {
    }

    private final SessionService sessions;
    private final ConversationRepository conversations;
    private final ModelClient modelClient;
    private final AgentProperties properties;
    private final ModelSettings modelSettings;
    private final RunRegistry registry;
    private final SessionQueue sessionQueue;
    private final AgentRunPreparation preparation;
    private final DeferredToolRegistry deferredTools;
    private final EventPublisher publisher;
    private final CompactionStateCollector stateCollector;

    /** 最近一次主运行冻结的系统提示与工具表快照，让手动压缩与自动压缩保持同一前缀缓存键；按 LRU 上限淘汰。 */
    private final Map<String, SessionPrefixSnapshot> sessionPrefixes =
        Collections.synchronizedMap(new LinkedHashMap<>(64, 0.75f, true) {
            @Override
            protected boolean removeEldestEntry(Map.Entry<String, SessionPrefixSnapshot> eldest) {
                return size() > MAX_SESSION_PREFIX_CACHE;
            }
        });

    SessionContextMaintenance(ContextDeps context, ModelDeps model, AgentRunPreparation preparation,
        DeferredToolRegistry deferredTools, EventPublisher publisher) {
        this(context, model, preparation, deferredTools, publisher, null);
    }

    SessionContextMaintenance(ContextDeps context, ModelDeps model, AgentRunPreparation preparation,
        DeferredToolRegistry deferredTools, EventPublisher publisher, CompactionStateCollector stateCollector) {
        this.sessions = context.sessions();
        this.conversations = context.conversations();
        this.registry = context.registry();
        this.sessionQueue = context.sessionQueue();
        this.modelClient = model.modelClient();
        this.properties = model.properties();
        this.modelSettings = model.modelSettings();
        this.preparation = preparation;
        this.deferredTools = deferredTools;
        this.publisher = publisher;
        this.stateCollector = stateCollector;
    }

    ContextStatus contextStatus(String sessionId) {
        List<Message> history = conversations.load(sessionId);
        int historyTokens = ContextCompactor.estimateTokens(history);
        SessionPrefixSnapshot prefix = history.isEmpty() ? null : sessionPrefixes.get(sessionId);
        int fixedTokens =
            prefix == null ? 0
                : (int)Math.min(Integer.MAX_VALUE, ContextComposition
                    .estimate(List.of(Message.system(prefix.systemPrompt())), prefix.tools(), prefix.promptSources())
                    .totalTokens());
        int used = historyTokens + fixedTokens;
        long wire = activeInputBudget();
        long local = (long)(properties.contextMaxChars() * 0.80);
        int limit = (int)Math.max(1, Math.min(local, wire));
        int fixedChars = prefix == null ? 0 : prefix.systemPrompt().length();
        return new ContextStatus(history.size(), used, limit, true,
            registry.activeRun(sessionId).isEmpty() && history.size() > 3 && historyTokens >= 1_000,
            Math.min(100, Math.round(used * 100f / limit)), segments(history, fixedChars));
    }

    private static final CompactionCopy COMPACT_COPY = new CompactionCopy("任务运行中不能压缩，请先暂停或等待本轮结束",
        "压缩期间会话已启动新任务，本次压缩结果未覆盖历史", "压缩期间会话历史已变更，请重试压缩", "没有足够的早期内容可安全折叠，模型记忆保持不变", "已压缩 ", " 条较早消息");
    private static final CompactionCopy SUMMARIZE_COPY = new CompactionCopy("任务运行中不能摘要，请先暂停或等待本轮结束",
        "摘要期间会话已启动新任务，本次结果未覆盖历史", "摘要期间会话历史已变更，请重试", "未能从该节点生成有效摘要，模型记忆保持不变", "已从该节点摘要折叠 ", " 条消息");

    CompactionResult compactContext(String sessionId, String focus) {
        return runManualCompaction(sessionId, COMPACT_COPY,
            (history, tokensBefore) -> history.size() <= 3 || tokensBefore < 1_000
                ? new CompactionResult(false, 0, tokensBefore, tokensBefore, "当前上下文还很轻，不需要压缩") : null,
            (compactor, working, history, tokensBefore) -> {
                int historyChars = ContextCompactor.totalChars(history);
                int targetChars =
                    Math.max(1_000, Math.min(properties.contextMaxChars() / 2, Math.max(1_000, historyChars * 2 / 3)));
                int budgetHalfTokens = (int)Math.max(1_000L, Math.min(Integer.MAX_VALUE, activeInputBudget() / 2L));
                int targetTokens = Math.max(1_000, Math.min(budgetHalfTokens, Math.max(1_000, tokensBefore * 2 / 3)));
                return compactor.compact(working, targetChars, targetTokens, focus);
            }, true);
    }

    CompactionResult summarizeFrom(String sessionId, int fromIndex, String focus) {
        return runManualCompaction(sessionId, SUMMARIZE_COPY,
            (history, tokensBefore) -> fromIndex < 0 || fromIndex >= history.size()
                ? new CompactionResult(false, 0, tokensBefore, tokensBefore, "所选节点之后没有可摘要的对话内容") : null,
            (compactor, working, history, tokensBefore) -> compactor.summarizeFrom(working, fromIndex + 1, focus),
            false);
    }

    NextStepSuggestionResponse suggestNextStep(String sessionId, boolean force) {
        NextStepSuggestionResponse skipped = checkSuggestionPreconditions(sessionId, force);
        if (skipped != null) {
            return skipped;
        }
        String recentContext = buildRecentContext(conversations.load(sessionId));
        if (recentContext.isEmpty()) {
            return new NextStepSuggestionResponse("", true, "empty_history");
        }
        List<Message> request = List.of(
            Message
                .system("你是编码助手，请基于最近对话提出一句不超过 28 个字的具体下一步输入建议（供空输入框 Tab 采纳）。仅输出这句建议本身，不要引号、序号或解释；若当前无需后续操作请只回复 NONE。"),
            Message.user(recentContext));
        try {
            var response =
                ModelRequestScope.within("suggestion", null, true, () -> modelClient.chat(request, List.of()));
            if (response == null || !response.toolCalls().isEmpty()) {
                return new NextStepSuggestionResponse("", true, "none");
            }
            return parseSuggestionText(response.content());
        } catch (RuntimeException failure) {
            log.debug("跳过下一步输入建议（session={}）：{}", sessionId, failure.getMessage());
            return new NextStepSuggestionResponse("", true, "error");
        }
    }

    private NextStepSuggestionResponse checkSuggestionPreconditions(String sessionId, boolean force) {
        if (registry.activeRun(sessionId).isPresent()) {
            return new NextStepSuggestionResponse("", true, "running");
        }
        ModelSettings.Snapshot snapshot = modelSettings.snapshot();
        boolean missingRemoteConfig = (snapshot.model() == null || snapshot.model().isBlank())
            && (snapshot.endpoint() == null || snapshot.endpoint().isBlank());
        if (!force && (snapshot.isLocalEndpoint() || missingRemoteConfig)) {
            return new NextStepSuggestionResponse("", true,
                snapshot.isLocalEndpoint() ? "local_endpoint" : "unconfigured_model");
        }
        return null;
    }

    private static String buildRecentContext(List<Message> history) {
        if (history == null || history.isEmpty()) {
            return "";
        }
        int from = Math.max(0, history.size() - 6);
        StringBuilder context = new StringBuilder();
        for (int i = from; i < history.size(); i++) {
            Message msg = history.get(i);
            if (msg.isToolImages() || msg.content() == null || msg.content().isBlank()) {
                continue;
            }
            context.append('[').append(msg.role()).append("] ").append(Texts.oneLine(msg.content(), 280)).append('\n');
        }
        return context.toString();
    }

    private static NextStepSuggestionResponse parseSuggestionText(String raw) {
        if (raw == null) {
            return new NextStepSuggestionResponse("", true, "none");
        }
        String text = raw.replaceAll("[\\r\\n]+", " ").replaceAll("^[\"“'`]+|[\"”'`]+$", "").strip();
        if (text.isBlank() || "NONE".equalsIgnoreCase(text)) {
            return new NextStepSuggestionResponse("", true, "none");
        }
        if (text.length() > 60) {
            text = text.substring(0, 60).strip();
        }
        return new NextStepSuggestionResponse(text, false, "");
    }

    void recordPrefixSnapshot(String sessionId, AgentRunPreparation.PreparedRun prepared) {
        sessionPrefixes.compute(sessionId, (ignored, prev) -> {
            boolean warm = prev != null && Objects.equals(prev.workspace(), prepared.workspace())
                && Objects.equals(prev.systemPrompt(), prepared.systemPrompt()) && prev.cacheWarm();
            return new SessionPrefixSnapshot(prepared.workspace(), prepared.systemPrompt(), prepared.promptSources(),
                prepared.tools().definitions(), warm);
        });
    }

    void markPrefixWarm(String sessionId) {
        sessionPrefixes.computeIfPresent(sessionId, (ignored, current) -> new SessionPrefixSnapshot(current.workspace(),
            current.systemPrompt(), current.promptSources(), current.tools(), true));
    }

    void refreshPrefixTools(String sessionId, List<ToolDefinition> definitions) {
        sessionPrefixes.computeIfPresent(sessionId, (ignored, current) -> new SessionPrefixSnapshot(current.workspace(),
            current.systemPrompt(), current.promptSources(), List.copyOf(definitions), current.cacheWarm()));
    }

    void removePrefix(String sessionId) {
        sessionPrefixes.remove(sessionId);
    }

    static boolean isWarmCacheReport(RequestReport report) {
        if (report == null || !"main".equals(report.purpose()) || report.usage() == null) {
            return false;
        }
        ModelUsage usage = report.usage();
        return (usage.cacheReadObserved() && usage.cachedInputTokens() > 0)
            || (usage.cacheWriteObserved() && usage.cacheWriteTokens() > 0);
    }

    @FunctionalInterface
    private interface ShortCircuitCheck {
        CompactionResult check(List<Message> history, int tokensBefore);
    }

    private CompactionResult runManualCompaction(String sessionId, CompactionCopy copy,
        ShortCircuitCheck shortCircuitCheck, CompactionRunner runner, boolean passCacheWarm) {
        // 只在读取快照与最终落盘时持有分段锁，绝不持锁发起远程 LLM 压缩调用，避免冻结同桶其它会话。
        CompactionSnapshot snapshot = sessionQueue.withLock(sessionId, () -> {
            Checks.isTrue(!registry.activeRun(sessionId).isPresent(),
                () -> new IllegalStateException(copy.activeRunError()));
            List<Message> history = conversations.load(sessionId);
            int tokensBefore = ContextCompactor.estimateTokens(history);
            CompactionResult skip = shortCircuitCheck.check(history, tokensBefore);
            if (skip != null) {
                return new CompactionSnapshot(history, tokensBefore, null, skip);
            }
            String currentWorkspace = sessions.find(sessionId).map(Session::workspace).orElse(null);
            SessionPrefixSnapshot prefix = resolveCompactionPrefix(sessionId, currentWorkspace, history);
            return new CompactionSnapshot(history, tokensBefore, prefix, null);
        });
        if (snapshot.shortCircuit() != null) {
            return snapshot.shortCircuit();
        }
        ArrayList<Message> working = new ArrayList<>(snapshot.history().size() + 1);
        working.add(Message.system(snapshot.prefix().systemPrompt()));
        working.addAll(snapshot.history());
        String compactRun = "compact_" + UUID.randomUUID();
        RunUsageAccumulator usage = new RunUsageAccumulator();
        ModelClient measured =
            new MeteredModelClient(modelClient, sessionId, "compaction", snapshot.prefix().promptSources(), report -> {
                publisher.publish(sessionId, compactRun, new ModelRequestCompleted(report));
                publisher.publish(sessionId, compactRun, usage.request(report));
            }).withRunContext(sessionId, compactRun)
                .withNativeToolPolicy(preparation.nativeToolPolicy(snapshot.prefix().workspace()));
        ContextCompactor compactor = new ContextCompactor(measured).withTools(snapshot.prefix()::tools)
            .withTokenLimit(this::manualCompactionAdmissionLimit).withCharLimit(properties::contextMaxChars)
            .withStateSnapshotSupplier(stateCollector == null ? CompactionStateSnapshot::empty
                : () -> stateCollector.collect(sessionId, null));
        if (passCacheWarm) {
            compactor.withObservedCacheHit(snapshot.prefix()::cacheWarm);
        }
        ContextCompactor.Outcome outcome = runner.run(compactor, working, snapshot.history(), snapshot.tokensBefore());
        if (!outcome.compacted()) {
            return new CompactionResult(false, 0, snapshot.tokensBefore(), snapshot.tokensBefore(),
                copy.unchangedMessage());
        }
        List<Message> compacted = List.copyOf(working.subList(1, working.size()));
        return sessionQueue.withLock(sessionId, () -> {
            Checks.isTrue(!registry.activeRun(sessionId).isPresent(),
                () -> new IllegalStateException(copy.raceStartError()));
            List<Message> latest = conversations.load(sessionId);
            Checks.isTrue(latest.equals(snapshot.history()), () -> new IllegalStateException(copy.raceHistoryError()));
            conversations.save(sessionId, compacted);
            int tokensAfter = ContextCompactor.estimateTokens(compacted);
            publisher.publish(sessionId, compactRun, new ContextCompacted(outcome.coveredMessages(),
                outcome.charactersBefore(), outcome.charactersAfter(), outcome.summary()));
            return new CompactionResult(true, outcome.coveredMessages(), snapshot.tokensBefore(), tokensAfter,
                copy.successPrefix() + outcome.coveredMessages() + copy.successSuffix());
        });
    }

    private SessionPrefixSnapshot resolveCompactionPrefix(String sessionId, String currentWorkspace,
        List<Message> history) {
        SessionPrefixSnapshot cached = sessionPrefixes.get(sessionId);
        if (cached != null && Objects.equals(cached.workspace(), currentWorkspace)) {
            return cached;
        }
        AgentRunPreparation.PreparedRun prepared =
            preparation.prepare(
                new AgentRunPreparation.PreparationInput(sessionId, "compact", "", null, true, history, false, null,
                    false, modelClient.nativeCapabilities(), deferredTools.snapshot(sessionId)),
                (items, explanation) -> {
                }, tools -> {
                }, false);
        preparation.alignCompactionExecutionTools(prepared, sessionId, modelClient, conversations, modelSettings);
        return new SessionPrefixSnapshot(prepared.workspace(), prepared.systemPrompt(), prepared.promptSources(),
            prepared.tools().definitions(), false);
    }

    private long activeInputBudget() {
        ModelCapacity cap = modelClient == null ? null : modelClient.capacity();
        return cap != null ? cap.inputBudget() : ModelCapacity.active().inputBudget();
    }

    private int manualCompactionAdmissionLimit() {
        long wire = activeInputBudget();
        long local = (long)(properties.contextMaxChars() * 0.80);
        return (int)Math.max(1, Math.min(Integer.MAX_VALUE, Math.min(local, wire)));
    }

    /** 模型记忆按角色的构成：角色顺序固定（user / assistant / tool / system），前端按序叠加成占比条。 */
    private static List<ContextStatus.Segment> segments(List<Message> history, int fixedSystemChars) {
        Map<String, int[]> byRole = new LinkedHashMap<>();
        for (Message message : history) {
            int[] totals = byRole.computeIfAbsent(message.role(), ignored -> new int[2]);
            totals[0] += 1;
            totals[1] += message.content() == null ? 0 : message.content().length();
        }
        if (fixedSystemChars > 0) {
            int[] systemTotals = byRole.computeIfAbsent("system", ignored -> new int[2]);
            systemTotals[0] += 1;
            systemTotals[1] += fixedSystemChars;
        }
        List<ContextStatus.Segment> segments = new ArrayList<>();
        for (String role : List.of("user", "assistant", "tool", "system")) {
            int[] totals = byRole.remove(role);
            if (totals != null) {
                segments.add(new ContextStatus.Segment(role, totals[0], totals[1]));
            }
        }
        // 罕见的其他角色照实保留，不吞数据
        byRole.forEach((role, totals) -> segments.add(new ContextStatus.Segment(role, totals[0], totals[1])));
        return segments;
    }
}
