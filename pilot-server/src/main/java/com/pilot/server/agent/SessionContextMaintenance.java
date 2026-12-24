package com.pilot.server.agent;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.regex.Pattern;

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
import com.pilot.core.prompt.PromptLibrary;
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

import lombok.Getter;
import lombok.extern.slf4j.Slf4j;

/**
 * 在主循环之外查看上下文用量、手动压缩历史和生成下一步建议。
 * 手动压缩和正常对话共用同一个会话，保存摘要前要确认用户没在这段时间发来新消息。
 */
@Slf4j
class SessionContextMaintenance {

    private static final int MAX_SESSION_PREFIX_CACHE = 256; // LRU 前缀快照缓存容量上限
    private static final PromptLibrary PROMPTS = PromptLibrary.standard(); // 标准提示词模板库
    private static final int MIN_COMPACT_MESSAGES = 3; // 允许手动压缩的最小历史消息数
    private static final int MIN_COMPACT_TOKENS = 1_000; // 允许手动压缩的最小估算 Token 数
    private static final int RECENT_SUGGESTION_TURNS = 6; // 下一步建议截取的最近消息条数
    private static final int MAX_SUGGESTION_CHARS = 60; // 下一步建议最大保留字符数
    private static final double LOCAL_BUDGET_RATIO = 0.80; // 本地字符预算折算系数
    private static final Pattern LINE_BREAKS = Pattern.compile("[\\r\\n]+"); // 换行折叠为单空格
    private static final Pattern SURROUNDING_QUOTES = Pattern.compile("^[\"“'`]+|[\"”'`]+$"); // 去除建议首尾引号
    private static final CompactionCopy COMPACT_COPY = new CompactionCopy("任务运行中不能压缩，请先暂停或等待本轮结束",
        "压缩期间会话已启动新任务，本次压缩结果未覆盖历史", "压缩期间会话历史已变更，请重试压缩", "没有足够的早期内容可安全折叠，模型记忆保持不变", "已压缩 ", " 条较早消息");
    private static final CompactionCopy SUMMARIZE_COPY = new CompactionCopy("任务运行中不能摘要，请先暂停或等待本轮结束",
        "摘要期间会话已启动新任务，本次结果未覆盖历史", "摘要期间会话历史已变更，请重试", "未能从该节点生成有效摘要，模型记忆保持不变", "已从该节点摘要折叠 ", " 条消息");

    private final SessionService sessions; // 会话元数据服务
    private final ConversationRepository conversations; // 对话历史仓储
    private final ModelClient modelClient; // 模型请求客户端
    private final AgentProperties properties; // 全局代理上下文配置
    private final ModelSettings modelSettings; // 模型运行时配置
    private final RunRegistry registry; // 在途运行注册表
    private final SessionQueue sessionQueue; // 会话分段锁队列
    private final AgentRunPreparation preparation; // 重建压缩所需的提示和工具
    private final DeferredToolRegistry deferredTools; // 会话延迟工具快照注册表
    private final EventPublisher publisher; // 会话事件发布器
    private final CompactionStateCollector stateCollector; // 可选压缩运行态采集器
    // 最近一次主运行冻结的系统提示与工具表快照，让手动/自动压缩共享同一前缀缓存键；按 LRU 上限淘汰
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
        ContextDeps checkedContext = Checks.isNotNull(context, "context 不能为空");
        ModelDeps checkedModel = Checks.isNotNull(model, "model 不能为空");
        this.sessions = checkedContext.sessions();
        this.conversations = checkedContext.conversations();
        // 压缩和启动任务都要用同一把会话锁，避免各自写回不同版本的历史。
        this.registry = checkedContext.registry();
        this.sessionQueue = checkedContext.sessionQueue();
        this.modelClient = checkedModel.modelClient();
        this.properties = checkedModel.properties();
        this.modelSettings = checkedModel.modelSettings();
        this.preparation = Checks.isNotNull(preparation, "preparation 不能为空");
        this.deferredTools = Checks.isNotNull(deferredTools, "deferredTools 不能为空");
        this.publisher = Checks.isNotNull(publisher, "publisher 不能为空");
        this.stateCollector = stateCollector;
    }

    /** 估算下一次请求会占多少上下文，并判断现在能不能手动压缩。 */
    ContextStatus contextStatus(String sessionId) {
        List<Message> history = conversations.load(sessionId);
        int historyTokens = ContextCompactor.estimateTokens(history);
        // 真正发给模型的还有系统提示和工具列表，不能只算用户看到的聊天内容。
        SessionPrefixSnapshot prefix = history.isEmpty() ? null : sessionPrefixes.get(sessionId);
        int fixedTokens = prefix == null ? 0
            : (int)Math.min(Integer.MAX_VALUE,
                ContextComposition.estimate(List.of(Message.system(prefix.getSystemPrompt())), prefix.getTools(),
                    prefix.getPromptSources()).totalTokens());
        int used = historyTokens + fixedTokens;
        // 本地上限和模型能接收的上限，哪个更小就按哪个算。
        long wire = activeInputBudget();
        long local = (long)(properties.contextMaxChars() * LOCAL_BUDGET_RATIO);
        int limit = (int)Math.max(1, Math.min(local, wire));
        int fixedChars = prefix == null ? 0 : prefix.getSystemPrompt().length();
        return new ContextStatus(history.size(), used, limit, true,
            registry.activeRun(sessionId).isEmpty() && history.size() > MIN_COMPACT_MESSAGES
                && historyTokens >= MIN_COMPACT_TOKENS,
            Math.min(100, Math.round(used * 100f / limit)), segments(history, fixedChars));
    }

    /** 给手动压缩留出下一轮继续对话的空间，太短的历史就不再压一遍。 */
    CompactionResult compactContext(String sessionId, String focus) {
        return runManualCompaction(sessionId, COMPACT_COPY,
            (history, tokensBefore) -> history.size() <= MIN_COMPACT_MESSAGES || tokensBefore < MIN_COMPACT_TOKENS
                ? new CompactionResult(false, 0, tokensBefore, tokensBefore, "当前上下文还很轻，不需要压缩") : null,
            (compactor, working, history, tokensBefore) -> {
                // 文本长度和模型实际用量都要收紧，避免字符少了却仍然放不进模型。
                int historyChars = ContextCompactor.totalChars(history);
                int targetChars = Math.max(MIN_COMPACT_TOKENS,
                    Math.min(properties.contextMaxChars() / 2, Math.max(MIN_COMPACT_TOKENS, historyChars * 2 / 3)));
                int budgetHalfTokens =
                    (int)Math.max(MIN_COMPACT_TOKENS, Math.min(Integer.MAX_VALUE, activeInputBudget() / 2L));
                int targetTokens = Math.max(MIN_COMPACT_TOKENS,
                    Math.min(budgetHalfTokens, Math.max(MIN_COMPACT_TOKENS, tokensBefore * 2 / 3)));
                return compactor.compact(working, targetChars, targetTokens, focus);
            }, true);
    }

    /** 压缩用的列表最前面多了一条系统提示，所以用户选的消息位置要向后移一位。 */
    CompactionResult summarizeFrom(String sessionId, int fromIndex, String focus) {
        return runManualCompaction(sessionId, SUMMARIZE_COPY,
            (history, tokensBefore) -> fromIndex < 0 || fromIndex >= history.size()
                ? new CompactionResult(false, 0, tokensBefore, tokensBefore, "所选节点之后没有可摘要的对话内容") : null,
            (compactor, working, history, tokensBefore) -> compactor.summarizeFrom(working, fromIndex + 1, focus),
            false);
    }

    /** 根据最近几轮生成一句输入建议，失败时不打断正常聊天。 */
    NextStepSuggestionResponse suggestNextStep(String sessionId, boolean force) {
        NextStepSuggestionResponse skipped = checkSuggestionPreconditions(sessionId, force);
        if (skipped != null) {
            return skipped;
        }
        String recentContext = buildRecentContext(conversations.load(sessionId));
        if (recentContext.isEmpty()) {
            return new NextStepSuggestionResponse("", true, "empty_history");
        }
        // 这次只要一句建议，不给模型调用工具执行任务的机会。
        List<Message> request = List.of(
            Message.system(PROMPTS.render("session/next-step-suggestion", Map.of()).strip()),
            Message.user(recentContext));
        try {
            var response =
                ModelRequestScope.within("suggestion", null, true, () -> modelClient.chat(request, List.of()));
            // 如果模型仍然要求调工具，就不要把这次响应当成建议展示。
            if (response == null || !response.toolCalls().isEmpty()) {
                return new NextStepSuggestionResponse("", true, "none");
            }
            return parseSuggestionText(response.content());
        } catch (RuntimeException failure) {
            log.debug("跳过下一步输入建议（session={}）：{}", sessionId, failure.getMessage());
            return new NextStepSuggestionResponse("", true, "error");
        }
    }

    /** 同一工作区的系统提示没变时，保留之前已经观察到的缓存命中情况。 */
    void recordPrefixSnapshot(String sessionId, AgentRunPreparation.PreparedRun prepared) {
        sessionPrefixes.compute(sessionId, (ignored, prev) -> {
            boolean warm = prev != null && Objects.equals(prev.getWorkspace(), prepared.workspace())
                && Objects.equals(prev.getSystemPrompt(), prepared.systemPrompt()) && prev.isCacheWarm();
            return new SessionPrefixSnapshot(prepared.workspace(), prepared.systemPrompt(), prepared.promptSources(),
                prepared.tools().definitions(), warm);
        });
    }

    void markPrefixWarm(String sessionId) {
        sessionPrefixes.computeIfPresent(sessionId, (ignored, current) -> new SessionPrefixSnapshot(
            current.getWorkspace(), current.getSystemPrompt(), current.getPromptSources(), current.getTools(), true));
    }

    /** 运行中启用了新工具，下一次压缩也得带上更新后的工具说明。 */
    void refreshPrefixTools(String sessionId, List<ToolDefinition> definitions) {
        sessionPrefixes.computeIfPresent(sessionId,
            (ignored, current) -> new SessionPrefixSnapshot(current.getWorkspace(), current.getSystemPrompt(),
                current.getPromptSources(), List.copyOf(definitions), current.isCacheWarm()));
    }

    void removePrefix(String sessionId) {
        sessionPrefixes.remove(sessionId);
    }

    /** 只看主模型实际报告的缓存读写，其他请求命中不能说明当前前缀也已缓存。 */
    static boolean isWarmCacheReport(RequestReport report) {
        if (report == null || !"main".equals(report.purpose()) || report.usage() == null) {
            return false;
        }
        ModelUsage usage = report.usage();
        return (usage.cacheReadObserved() && usage.cachedInputTokens() > 0)
            || (usage.cacheWriteObserved() && usage.cacheWriteTokens() > 0);
    }

    /** 即使用户主动要建议，也别在本轮还没结束时发起另一个请求。 */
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

    /** 只取最近几条有文字的消息，供模型猜测用户可能想接着做什么。 */
    private static String buildRecentContext(List<Message> history) {
        if (history == null || history.isEmpty()) {
            return "";
        }
        int from = Math.max(0, history.size() - RECENT_SUGGESTION_TURNS);
        StringBuilder context = new StringBuilder();
        for (int i = from; i < history.size(); i++) {
            Message msg = history.get(i);
            // 图片和空消息没有可用的文字内容，跳过后保留其他消息的说话人。
            if (msg.isToolImages() || msg.content() == null || msg.content().isBlank()) {
                continue;
            }
            context.append('[').append(msg.role()).append("] ").append(Texts.oneLine(msg.content(), 280)).append('\n');
        }
        return context.toString();
    }

    /** 建议只占一行，模型明确回答没有建议时就让输入框留空。 */
    private static NextStepSuggestionResponse parseSuggestionText(String raw) {
        if (raw == null) {
            return new NextStepSuggestionResponse("", true, "none");
        }
        String folded = LINE_BREAKS.matcher(raw).replaceAll(" ");
        String text = SURROUNDING_QUOTES.matcher(folded).replaceAll("").strip();
        if (text.isBlank() || "NONE".equalsIgnoreCase(text)) {
            return new NextStepSuggestionResponse("", true, "none");
        }
        if (text.length() > MAX_SUGGESTION_CHARS) {
            text = text.substring(0, MAX_SUGGESTION_CHARS).strip();
        }
        return new NextStepSuggestionResponse(text, false, "");
    }

    /** 锁内取一份历史，锁外等模型做摘要，写回前再确认原对话没有被人改过。 */
    private CompactionResult runManualCompaction(String sessionId, CompactionCopy copy,
        ShortCircuitCheck shortCircuitCheck, CompactionRunner runner, boolean passCacheWarm) {
        // 只在读取快照与最终落盘时持有分段锁，绝不持锁发起远程 LLM 压缩调用，避免冻结同桶其它会话
        CompactionSnapshot snapshot = sessionQueue.withLock(sessionId, () -> {
            Checks.isTrue(!registry.activeRun(sessionId).isPresent(),
                () -> new IllegalStateException(copy.getActiveRunError()));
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
        if (snapshot.getShortCircuit() != null) {
            return snapshot.getShortCircuit();
        }
        SessionPrefixSnapshot prefix = snapshot.getPrefix();
        // 临时补上和主循环一样的系统提示和工具，压缩后的历史里不存这条提示。
        ArrayList<Message> working = new ArrayList<>(snapshot.getHistory().size() + 1);
        working.add(Message.system(prefix.getSystemPrompt()));
        working.addAll(snapshot.getHistory());
        String compactRun = "compact_" + UUID.randomUUID();
        RunUsageAccumulator usage = new RunUsageAccumulator();
        ModelClient measured =
            new MeteredModelClient(modelClient, sessionId, "compaction", prefix.getPromptSources(), report -> {
                publisher.publish(sessionId, compactRun, new ModelRequestCompleted(report));
                publisher.publish(sessionId, compactRun, usage.request(report));
            }).withRunContext(sessionId, compactRun)
                .withNativeToolPolicy(preparation.nativeToolPolicy(prefix.getWorkspace()));
        ContextCompactor compactor = new ContextCompactor(measured).withTools(prefix::getTools)
            .withTokenLimit(this::manualCompactionAdmissionLimit).withCharLimit(properties::contextMaxChars)
            .withStateSnapshotSupplier(stateCollector == null ? CompactionStateSnapshot::empty
                : () -> stateCollector.collect(sessionId, null));
        if (passCacheWarm) {
            compactor.withObservedCacheHit(prefix::isCacheWarm);
        }
        ContextCompactor.Outcome outcome =
            runner.run(compactor, working, snapshot.getHistory(), snapshot.getTokensBefore());
        if (!outcome.compacted()) {
            return new CompactionResult(false, 0, snapshot.getTokensBefore(), snapshot.getTokensBefore(),
                copy.getUnchangedMessage());
        }
        // 等模型回复时用户可能已经开了新任务，不能把刚收到的新消息覆盖掉。
        List<Message> compacted = List.copyOf(working.subList(1, working.size()));
        return sessionQueue.withLock(sessionId, () -> {
            Checks.isTrue(!registry.activeRun(sessionId).isPresent(),
                () -> new IllegalStateException(copy.getRaceStartError()));
            List<Message> latest = conversations.load(sessionId);
            Checks.isTrue(latest.equals(snapshot.getHistory()),
                () -> new IllegalStateException(copy.getRaceHistoryError()));
            conversations.save(sessionId, compacted);
            int tokensAfter = ContextCompactor.estimateTokens(compacted);
            publisher.publish(sessionId, compactRun, new ContextCompacted(outcome.coveredMessages(),
                outcome.charactersBefore(), outcome.charactersAfter(), outcome.summary()));
            return new CompactionResult(true, outcome.coveredMessages(), snapshot.getTokensBefore(), tokensAfter,
                copy.getSuccessPrefix() + outcome.coveredMessages() + copy.getSuccessSuffix());
        });
    }

    /** 手动压缩尽量沿用上次运行的系统提示，服务重启后按当前工作区重建。 */
    private SessionPrefixSnapshot resolveCompactionPrefix(String sessionId, String currentWorkspace,
        List<Message> history) {
        SessionPrefixSnapshot cached = sessionPrefixes.get(sessionId);
        // 用户切过工作区时，之前的项目规则和工具不能直接拿来用。
        if (cached != null && Objects.equals(cached.getWorkspace(), currentWorkspace)) {
            return cached;
        }
        // 重建时按续跑处理，避免把压缩当成用户新发来的一轮任务。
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

    /** 真正发起压缩也要同时受本地配置和当前模型输入上限约束。 */
    private int manualCompactionAdmissionLimit() {
        long wire = activeInputBudget();
        long local = (long)(properties.contextMaxChars() * LOCAL_BUDGET_RATIO);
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

    @FunctionalInterface
    interface EventPublisher {
        void publish(String sessionId, String runId, SessionEvent event);
    }

    @FunctionalInterface
    private interface CompactionRunner {
        ContextCompactor.Outcome run(ContextCompactor compactor, List<Message> working, List<Message> history,
            int tokensBefore);
    }

    @FunctionalInterface
    private interface ShortCircuitCheck {
        CompactionResult check(List<Message> history, int tokensBefore);
    }

    record ContextDeps(SessionService sessions, ConversationRepository conversations, RunRegistry registry,
        SessionQueue sessionQueue) {
    }

    record ModelDeps(ModelClient modelClient, AgentProperties properties, ModelSettings modelSettings) {
    }

    @Getter
    private static class CompactionCopy {

        private final String activeRunError; // 运行中禁止压缩/摘要错误文案
        private final String raceStartError; // 并发启动新任务冲突文案
        private final String raceHistoryError; // 并发历史变更冲突文案
        private final String unchangedMessage; // 未发生折叠时的提示文案
        private final String successPrefix; // 成功反馈前缀
        private final String successSuffix; // 成功反馈后缀

        private CompactionCopy(String activeRunError, String raceStartError, String raceHistoryError,
            String unchangedMessage, String successPrefix, String successSuffix) {
            this.activeRunError = activeRunError;
            this.raceStartError = raceStartError;
            this.raceHistoryError = raceHistoryError;
            this.unchangedMessage = unchangedMessage;
            this.successPrefix = successPrefix;
            this.successSuffix = successSuffix;
        }
    }

    @Getter
    private static class CompactionSnapshot {

        private final List<Message> history; // 压缩前读取的会话历史快照
        private final int tokensBefore; // 压缩前估算 Token 数
        private final SessionPrefixSnapshot prefix; // 压缩请求复用的前缀快照
        private final CompactionResult shortCircuit; // 无需调用模型时的短路返回结果

        private CompactionSnapshot(List<Message> history, int tokensBefore, SessionPrefixSnapshot prefix,
            CompactionResult shortCircuit) {
            this.history = history;
            this.tokensBefore = tokensBefore;
            this.prefix = prefix;
            this.shortCircuit = shortCircuit;
        }
    }
}
