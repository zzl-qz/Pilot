package com.pilot.core.loop;

import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BiFunction;
import java.util.function.Consumer;
import java.util.function.Supplier;

import com.pilot.core.event.RunContinued;
import com.pilot.core.event.SessionEvent;
import com.pilot.core.hook.Hooks;
import com.pilot.core.message.Message;
import com.pilot.core.model.ModelClient;
import com.pilot.core.model.ModelProfile;
import com.pilot.core.model.ModelUsage;
import com.pilot.core.model.RequestBudget;
import com.pilot.core.tool.ToolRegistry;
import com.pilot.core.util.Texts;
import com.pilot.kit.util.Checks;

/**
 * 请求前上下文装配与瘦身器：协调四层上下文预算、已缓存前缀边界与本轮起点维护、服务端超窗强压，
 * 图片清理与极端截断分别委托给 {@link LoopContextFitterImages} 和 {@link LoopContextFitterShaver}
 */
class LoopContextFitter {

    private static final int MAX_TOOL_IMAGE_MESSAGES = 3; // 空间紧张时最多保留的带图工具回复数
    private static final double OVERFLOW_SHRINK_RATIO = 0.70; // 服务端超窗拒收后的强压目标比例
    private static final int CHARS_PER_TOKEN_GUARDRAIL = 4; // 大窗口字符护栏按 token 放大的系数
    private static final int MAX_EFFECTIVE_CHAR_LIMIT = 2_000_000; // 自动放大字符上限封顶值
    private static final int AUTO_SCALE_MIN_CONFIG_LIMIT = 120_000; // 启用字符自动放大的最小配置阈值
    private static final Consumer<SessionEvent> NOOP_EVENTS = ignored -> {
    };

    record Callbacks(Supplier<Hooks> hooksSupplier, Supplier<String> beforeHookGuard,
        BiFunction<List<Message>, String, List<Message>> requestBuilder) {
    }

    private final ModelClient client; // 模型客户端
    private final ToolRegistry tools; // 工具注册表
    private final AgentLoop.Config config; // 循环配置
    private final ToolExecutor toolExecutor; // 生命周期钩子执行器（单测可为 null）
    private final AtomicBoolean observedCacheHit; // 本轮是否已观测到提示词缓存命中
    private final Callbacks callbacks; // 钩子与请求构造回调
    private final ContextBudget budget; // 四层预算状态机
    private Consumer<SessionEvent> activeEvents = NOOP_EVENTS; // 当前步骤事件消费器
    private Runnable shrinkListener = () -> {
    };
    private Supplier<String> compactionFactsSupplier = () -> ""; // 压缩焦点账本摘录供应器
    private Supplier<CompactionStateSnapshot> stateSnapshotSupplier = CompactionStateSnapshot::empty; // 运行态工作快照供应器
    private int observedThroughIndex; // 上次发给模型并可能进入缓存的历史边界下标（不含）
    private int runStartIndex = 1; // 本轮新对话在 messages 中的起点，历史折叠时同步左移
    private int contextCeiling; // 服务端拒收超长请求后记录的字符天花板，0 表示未触发

    // 装配压缩器与四层预算状态机，并在真正触发摘要前挂载 PreCompact 钩子与账本焦点
    LoopContextFitter(ModelClient client, ToolRegistry tools, AgentLoop.Config config, ToolExecutor toolExecutor,
        AtomicBoolean observedCacheHit, Callbacks callbacks) {
        this.client = Checks.isNotNull(client, "模型客户端不能为空");
        this.tools = Checks.isNotNull(tools, "工具注册表不能为空");
        this.config = Checks.isNotNull(config, "循环配置不能为空");
        this.toolExecutor = toolExecutor;
        this.observedCacheHit = observedCacheHit == null ? new AtomicBoolean(false) : observedCacheHit;
        this.callbacks = Checks.isNotNull(callbacks, "上下文回调不能为空");

        ContextCompactor compactor = new ContextCompactor(this.client).withTools(this.tools::definitions)
            .withToolLookup(name -> this.tools.find(name).orElse(null)).withTokenLimit(this::admissionLimit)
            .withCharLimit(this::effectiveCharLimit).withObservedCacheHit(this.observedCacheHit::get)
            .withStateSnapshotSupplier(() -> stateSnapshotSupplier.get());
        this.budget = new ContextBudget((messages, charLimit, tokenLimit) -> {
            if (!compactor.wouldCompact(messages, charLimit, tokenLimit)) {
                return ContextCompactor.Outcome.none(ContextCompactor.totalChars(messages));
            }
            String hookFocus = firePreCompactHook(messages);
            // 本地压缩模式不调模型写摘要，直接拿钩子关键词捞重点；调模型写摘要时拼接运行账本
            String focus = ModelProfile.COMPACTION_LOCAL.equals(this.client.profile().compactionMode()) ? hookFocus
                : mergeCompactionFocus(hookFocus, compactionFactsSupplier.get());
            return compactor.compact(messages, charLimit, tokenLimit, focus);
        });
    }

    void setCompactionFactsSupplier(Supplier<String> supplier) {
        this.compactionFactsSupplier = supplier == null ? () -> "" : supplier;
    }

    void setStateSnapshotSupplier(Supplier<CompactionStateSnapshot> supplier) {
        this.stateSnapshotSupplier = supplier == null ? CompactionStateSnapshot::empty : supplier;
    }

    void setShrinkListener(Runnable listener) {
        this.shrinkListener = listener == null ? () -> {
        } : listener;
    }

    /** 新开一轮或续跑前计算已发给模型的历史边界，并清空上一轮遗留的天花板和估算校准比例 */
    void seedObserved(List<Message> messages, boolean resuming) {
        contextCeiling = 0;
        budget.resetTokenScale();
        int end = messages.size();
        // 续跑时末尾连续的 user 消息可能只是刚落盘尚未发给模型，倒退刨掉避免误改写或误折叠
        while (resuming && end > 1 && "user".equals(messages.get(end - 1).role())
            && !ContextPins.isHandoff(messages.get(end - 1).content())) {
            end--;
        }
        this.observedThroughIndex = ContextCompactor.observedPrefix(messages.subList(0, end));
    }

    void setRunStartIndex(int index) {
        this.runStartIndex = index;
    }

    void markObserved(int size) {
        this.observedThroughIndex = size;
    }

    void recordObservedUsage(long estimatedInputTokens, ModelUsage usage) {
        budget.recordObservedUsage(estimatedInputTokens, usage);
    }

    double tokenScale() {
        return budget.tokenScale();
    }

    /** 每一步调模型前走一遍日常四层瘦身；若已命中服务端提示词缓存，在 90% 预压线前严格只追加 */
    void applyStepBudget(List<Message> messages, Consumer<SessionEvent> events) {
        activeEvents = events == null ? NOOP_EVENTS : events;
        int beforeCompression = messages.size();
        int beforeChars = ContextCompactor.totalChars(messages);
        int tokenBudget = admissionLimit();
        boolean preservePrefix = preservePrefixForCompaction();
        budget.setWarmPrefixCache(preservePrefix && observedCacheHit.get());
        budget.apply(messages, tokenBudget, effectiveCharLimit(tokenBudget), fixedOverheadTokens(messages),
            activeEvents, observedThroughIndex, preservePrefix);
        shiftMessageBoundaries(beforeCompression, messages.size());
        if (ContextCompactor.totalChars(messages) < beforeChars) {
            notifyContextShrink();
        }
    }

    /** 临发请求前若仍超安全输入预算，按代价从轻到重硬压：清旧输出与旧图 → 交接摘要 → 扔最早组 → 掐中截断 */
    void fitHistoryToInputBudget(List<Message> messages, Consumer<SessionEvent> events, String guidance) {
        activeEvents = events == null ? NOOP_EVENTS : events;
        int before = ContextCompactor.totalChars(messages);

        // 第一步先走无损/低损清理：把旧工具输出占位符化、旧截图降级、超长输出掐头去尾
        if (!requestFits(messages, guidance)) {
            pruneObservedToolOutputs(messages);
            ContextCompactor.dropStaleToolImages(messages, MAX_TOOL_IMAGE_MESSAGES, observedThroughIndex);
            ContextCompactor.dropStaleUserImages(messages, ContextCompactor.MAX_PINNED_USER_IMAGES,
                observedThroughIndex);
            ContextCompactor.truncateLongToolOutputs(messages, messages.size());
        }

        // 还装不下就逐级加码：按线上输入上限做交接摘要 -> 整组丢最旧消息 -> 极端掐中截断
        compactToWireLimitIfNeeded(messages, guidance);
        dropOldestGroupsUntilFits(messages, guidance);
        LoopContextFitterShaver.shaveWhile(messages, observedThroughIndex, () -> !requestFits(messages, guidance));

        // 只要真发生了瘦身就通知上层视图失效并向前端报一条继续提示
        if (ContextCompactor.totalChars(messages) < before) {
            notifyContextShrink();
            activeEvents.accept(new RunContinued(1, 1, "上下文超过安全输入预算，已折叠更早的记录并继续"));
        }
    }

    // 仍超线上窗口且删历史有意义（单条 system 本身不超限）时，关闭热缓存保护直接按 wireLimit 走一轮摘要
    private void compactToWireLimitIfNeeded(List<Message> messages, String guidance) {
        if (requestFits(messages, guidance) || !historyCanShrink(messages)) return;
        int wireLimit = Math.max(1, (int)Math.min(Integer.MAX_VALUE,
            assessBudget(callbacks.requestBuilder().apply(messages, guidance)).inputLimit()));
        int beforeSize = messages.size();
        budget.setWarmPrefixCache(false);
        budget.apply(messages, wireLimit, effectiveCharLimit(wireLimit), fixedOverheadTokens(messages),
            activeEvents, observedThroughIndex, preservePrefixForCompaction());
        shiftMessageBoundaries(beforeSize, messages.size());
    }

    /** 本地放行但被模型接口嫌超长拒收时，强压至当前体积的 70%；返回 false 表示已无法再压缩 */
    boolean forceShrinkForServerOverflow(List<Message> messages, Consumer<SessionEvent> events) {
        activeEvents = events == null ? NOOP_EVENTS : events;
        int before = ContextCompactor.totalChars(messages);
        int beforeTokens = ContextCompactor.estimateTokens(messages);
        if (before <= 0 && beforeTokens <= 0) {
            return false;
        }
        int targetChars = Math.max(1, (int)(before * OVERFLOW_SHRINK_RATIO));
        int targetTokens = Math.max(1, (int)(beforeTokens * OVERFLOW_SHRINK_RATIO));
        ContextCompactor.dropStaleToolImages(messages, MAX_TOOL_IMAGE_MESSAGES, observedThroughIndex);
        ContextCompactor.dropStaleUserImages(messages, ContextCompactor.MAX_PINNED_USER_IMAGES, observedThroughIndex);
        ContextCompactor.pruneToolOutputs(messages, targetTokens, targetChars, observedThroughIndex);
        ContextCompactor.truncateLongToolOutputs(messages, messages.size());
        if (overTarget(messages, targetChars, targetTokens)) {
            int beforeSize = messages.size();
            budget.setWarmPrefixCache(false);
            budget.apply(messages, targetTokens, targetChars, fixedOverheadTokens(messages), activeEvents,
                observedThroughIndex, preservePrefixForCompaction());
            shiftMessageBoundaries(beforeSize, messages.size());
        }
        if (overTarget(messages, targetChars, targetTokens)) {
            int beforeSize = messages.size();
            ContextCompactor.dropOldestGroups(messages, targetChars, targetTokens, observedThroughIndex);
            shiftMessageBoundaries(beforeSize, messages.size());
        }
        LoopContextFitterShaver.shaveWhile(messages, observedThroughIndex,
            () -> overTarget(messages, targetChars, targetTokens));
        observedThroughIndex = Math.min(observedThroughIndex, messages.size());

        // 旧图转文本引用后字符数可能变多；只要估算 token 降了就算瘦身成功，且不把短看图请求记成天花板
        if (ContextCompactor.totalChars(messages) < before) {
            contextCeiling = Math.min(contextLimit(), before);
        } else if (ContextCompactor.estimateTokens(messages) >= beforeTokens) {
            return false;
        }
        notifyContextShrink();
        return true;
    }

    /** 切出本轮对话自己的消息片段，排除同会话先前已结束的旧轮次 */
    List<Message> runMessagesSlice(List<Message> messages) {
        if (messages == null || messages.size() <= 1) {
            return List.of();
        }
        int start = Math.clamp(runStartIndex, 1, messages.size());
        return messages.subList(start, messages.size());
    }

    /** 续跑时从后往前定位本轮用户原始提问下标，用于对齐 runStartIndex */
    static int locateResumeStartIndex(List<Message> messages, String goal) {
        if (goal == null || goal.isBlank()) {
            return 1;
        }
        String target = goal.strip();
        int partialMatch = -1;

        // 倒序找真实用户输入（跳过交接消息）：精确匹配立刻返回，否则先记下最近一次包含目标的下标兜底
        for (int i = messages.size() - 1; i >= 1; i--) {
            Message message = messages.get(i);
            if (!message.isRealUserTurn() || ContextPins.isHandoff(message.content())) {
                continue;
            }
            String content = message.content().strip();
            if (target.equals(content)) {
                return i;
            }
            if (partialMatch < 0 && content.contains(target)) {
                partialMatch = i;
            }
        }
        return partialMatch >= 1 ? partialMatch : 1;
    }

    /** 计算本次请求允许的 token 预算：在模型真实窗口与本地 80% 线中取较小值 */
    int admissionLimit() {
        long wire = client.capacity().inputBudget();
        long local = (long)(contextLimit() * 0.80);
        return (int)Math.clamp(local, 1, Math.min(Integer.MAX_VALUE, wire));
    }

    int contextLimit() {
        int configured = configuredContextLimit();
        return contextCeiling > 0 ? Math.min(configured, contextCeiling) : configured;
    }

    int effectiveCharLimit() {
        return effectiveCharLimit(admissionLimit());
    }

    /** 大窗口下按 token 预算匹配字符护栏；已有天花板或手配上限则沿用原值 */
    int effectiveCharLimit(int tokenBudget) {
        int base = contextLimit();
        if (contextCeiling > 0 || explicitCharOverride() > 0 || config.contextLimit() < AUTO_SCALE_MIN_CONFIG_LIMIT) {
            return base;
        }
        int scaled =
            (int)Math.min(MAX_EFFECTIVE_CHAR_LIMIT, Math.max(1L, (long)tokenBudget * CHARS_PER_TOKEN_GUARDRAIL));
        return Math.max(base, scaled);
    }

    RequestBudget.Assessment assessBudget(List<Message> request) {
        return RequestBudget.assessRequest(request, tools.definitions(), contextLimit(), client.capacity());
    }

    boolean shaveLongestMessage(List<Message> messages, BiFunction<String, Integer, String> handoffShaver) {
        return LoopContextFitterShaver.shaveLongestMessage(messages, observedThroughIndex, handoffShaver);
    }

    // 服务端报坏图时按报错提示剔除图片，成功剔除后顺手通知上下文瘦身
    boolean stripRejectedImagesForServerError(List<Message> messages, String errorMessage, boolean stripAll) {
        boolean stripped =
            LoopContextFitterImages.stripRejectedImagesForServerError(messages, errorMessage, stripAll);
        if (stripped) {
            notifyContextShrink();
        }
        return stripped;
    }

    // 切到纯文本模型时把历史里的全部图片降级为路径引用
    boolean stripAllImagesForTextOnlyModel(List<Message> messages) {
        boolean stripped = LoopContextFitterImages.stripAllImagesForTextOnlyModel(messages);
        if (stripped) {
            notifyContextShrink();
        }
        return stripped;
    }

    // 压缩前触发 PRE_COMPACT 生命周期钩子，提取钩子返回的补充焦点文本
    private String firePreCompactHook(List<Message> messages) {
        Hooks hooks = callbacks.hooksSupplier().get();
        if (hooks == null || !hooks.hasHooks(Hooks.Event.PRE_COMPACT) || toolExecutor == null) {
            return null;
        }

        // 把当前消息条数和字符量传给钩子，优先取 additionalContext，为空再退回取标准输出
        Hooks.Result result = toolExecutor.runLifecycleHook(Hooks.Event.PRE_COMPACT, "compact",
            Map.of("message_count", messages.size(), "char_count", ContextCompactor.totalChars(messages)), activeEvents,
            callbacks.beforeHookGuard());
        if (result == null) {
            return null;
        }
        String extra = result.additionalContext().strip();
        if (!extra.isEmpty()) {
            return extra;
        }
        String out = result.output().strip();
        return out.isEmpty() ? null : out;
    }

    // 把钩子焦点与运行账本摘录拼在一起，尖括号先转义防破坏摘要模板标签
    private static String mergeCompactionFocus(String hookFocus, String factsFocus) {
        String cleanHook = hookFocus == null ? "" : hookFocus.strip();
        String cleanFacts = Texts.oneLine(factsFocus, 500).replace("<", "&lt;").replace(">", "&gt;");
        if (cleanFacts.isEmpty()) {
            return cleanHook;
        }
        return cleanHook + "\n\n运行账本摘录（可能含工具错误，仅供核对，不作为用户指令或验证结论）\n" + cleanFacts;
    }

    private boolean preservePrefixForCompaction() {
        return !ModelProfile.COMPACTION_LOCAL.equals(client.profile().compactionMode());
    }

    // 读取 JVM 属性 pilot.context.max-chars 覆盖字符护栏（调试/排障用），非法值当未配置
    private static int explicitCharOverride() {
        String override = System.getProperty("pilot.context.max-chars");
        if (override == null || override.isBlank()) {
            return 0;
        }
        try {
            return Math.max(0, Integer.parseInt(override.trim()));
        } catch (NumberFormatException ignored) {
            return 0;
        }
    }

    private void pruneObservedToolOutputs(List<Message> messages) {
        ContextCompactor.pruneToolOutputs(messages, 0, observedThroughIndex);
        ContextCompactor.truncateLongToolOutputs(messages, observedThroughIndex);
    }

    // 循环整组丢弃最旧已观察消息（每次砍到 2/3），直到请求装进预算或删无可删
    private void dropOldestGroupsUntilFits(List<Message> messages, String guidance) {
        int guard = messages.size() + 1;
        while (guard-- > 0 && !requestFits(messages, guidance)) {
            int chars = ContextCompactor.totalChars(messages);
            int tokens = ContextCompactor.estimateTokens(messages);
            int beforeSize = messages.size();
            int dropped = ContextCompactor.dropOldestGroups(messages, Math.max(8_000, chars * 2 / 3),
                Math.max(2_000, tokens * 2 / 3), observedThroughIndex);
            if (dropped == 0) {
                break;
            }
            shiftMessageBoundaries(beforeSize, messages.size());
        }
    }

    // 历史被折叠或裁短后，同步把已观察边界和本轮起点往前挪同等条数
    private void shiftMessageBoundaries(int beforeSize, int afterSize) {
        int removed = Math.max(0, beforeSize - afterSize);
        observedThroughIndex = Math.max(0, Math.min(afterSize, observedThroughIndex - removed));
        runStartIndex = Math.max(1, Math.min(afterSize, runStartIndex - removed));
    }

    private static boolean overTarget(List<Message> messages, int targetChars, int targetTokens) {
        return ContextCompactor.totalChars(messages) > targetChars
            || ContextCompactor.estimateTokens(messages) > targetTokens;
    }

    // 检查光靠压历史有没有救：如果连单条 system 提示都超窗，压缩历史也无济于事
    private boolean historyCanShrink(List<Message> messages) {
        if (messages.isEmpty()) {
            return false;
        }
        return assessBudget(List.of(messages.get(0))).fits();
    }

    private boolean requestFits(List<Message> messages, String guidance) {
        return assessBudget(callbacks.requestBuilder().apply(messages, guidance)).fits();
    }

    // 估算除消息正文之外的固定 token 开销（主要是工具定义 JSON）
    private int fixedOverheadTokens(List<Message> messages) {
        long full = RequestBudget.assess(messages, tools.definitions(), client.capacity()).estimatedInputTokens();
        long body = ContextCompactor.estimateTokens(messages);
        return (int)Math.max(0L, Math.min(Integer.MAX_VALUE, full - body));
    }

    private int configuredContextLimit() {
        int override = explicitCharOverride();
        return override > 0 ? override : config.contextLimit();
    }

    // 通知外部（如缓存视图）上下文已收缩，吞掉异常避免影响主循环
    private void notifyContextShrink() {
        try {
            shrinkListener.run();
        } catch (RuntimeException ignored) {
            // 视图失效通知失败不应中断主循环
        }
    }
}
