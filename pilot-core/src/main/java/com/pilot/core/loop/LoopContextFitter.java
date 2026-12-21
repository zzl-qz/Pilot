package com.pilot.core.loop;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BiFunction;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import com.pilot.core.event.RunContinued;
import com.pilot.core.event.SessionEvent;
import com.pilot.core.hook.Hooks;
import com.pilot.core.message.Attachment;
import com.pilot.core.message.Message;
import com.pilot.core.model.ModelClient;
import com.pilot.core.model.ModelProfile;
import com.pilot.core.model.ModelUsage;
import com.pilot.core.model.RequestBudget;
import com.pilot.core.tool.ToolRegistry;
import com.pilot.core.util.Texts;

/**
 * 封装单轮 {@link AgentLoop} 的上下文窗口准入、四层预算压缩、服务端超限强制收缩与消息前缀边界追踪。
 *
 * <p>集中维护 {@code observedThroughIndex}、{@code runStartIndex} 与 {@code contextCeiling}，
 * 保证任何前缀折叠或丢组都同步左移边界，不破坏前缀缓存也不丢失本轮起止锚点。
 */
final class LoopContextFitter {
    /** 预算压力下保留最近几条带图片的工具观察；更早的换成文字说明。 */
    private static final int MAX_TOOL_IMAGE_MESSAGES = 3;
    /** 服务端已用真实窗口拒绝超长输入时，按当前实际大小的这个比例强制收缩，一次留出重试余量。 */
    private static final double OVERFLOW_SHRINK_RATIO = 0.70;
    /** 英文/源码场景约 3.5–4 字符/token；内存字符护栏至少匹配真实 token 窗口的 4 倍，防止大窗口在 ~52% 处因默认 400k 字符线提前清缓存。 */
    private static final int CHARS_PER_TOKEN_GUARDRAIL = 4;
    private static final int MAX_EFFECTIVE_CHAR_LIMIT = 2_000_000;
    private static final int AUTO_SCALE_MIN_CONFIG_LIMIT = 120_000;
    private static final Pattern ERROR_MESSAGE_INDEX =
        Pattern.compile("(?i)(?:messages|input|contents)\\s*(?:\\[|\\.)\\s*(\\d+)"
            + "(?:\\]?\\s*\\.\\s*(?:content|parts)\\s*(?:\\[|\\.)\\s*(\\d+))?");

    record Callbacks(Supplier<Hooks> hooksSupplier, Supplier<String> beforeHookGuard,
        BiFunction<List<Message>, String, List<Message>> requestBuilder) {
    }

    private final ModelClient client;
    private final ToolRegistry tools;
    private final AgentLoop.Config config;
    private final ToolExecutor toolExecutor;
    private final AtomicBoolean observedCacheHit;
    private final Callbacks callbacks;
    private final ContextBudget budget;
    private Consumer<SessionEvent> activeEvents = ignored -> {
    };

    private Runnable shrinkListener = () -> {
    };
    private Supplier<String> compactionFactsSupplier = () -> "";
    private Supplier<CompactionStateSnapshot> stateSnapshotSupplier = CompactionStateSnapshot::empty;
    /** Exclusive message index that was included in the last successful model request. */
    private int observedThroughIndex;
    /** 本轮对话在 messages 中的起始下标（排除同会话前序已结束轮次），随前缀压缩同步左移且最低保住 messages[1]。 */
    private int runStartIndex = 1;
    /** 服务端用真实窗口拒绝超长输入后，本 run 内收紧的字符上限；0 表示尚未收紧。 */
    private int contextCeiling;

    LoopContextFitter(ModelClient client, ToolRegistry tools, AgentLoop.Config config, ToolExecutor toolExecutor,
        AtomicBoolean observedCacheHit, Callbacks callbacks) {
        this.client = client;
        this.tools = tools;
        this.config = config;
        this.toolExecutor = toolExecutor;
        this.observedCacheHit = observedCacheHit == null ? new AtomicBoolean(false) : observedCacheHit;
        this.callbacks = callbacks;
        ContextCompactor compactor = new ContextCompactor(client).withTools(tools::definitions)
            .withToolLookup(name -> tools.find(name).orElse(null)).withTokenLimit(this::admissionLimit)
            .withCharLimit(this::effectiveCharLimit).withObservedCacheHit(observedCacheHit::get)
            .withStateSnapshotSupplier(() -> stateSnapshotSupplier.get());
        this.budget = new ContextBudget((messages, charLimit, tokenLimit) -> {
            if (!compactor.wouldCompact(messages, charLimit, tokenLimit)) {
                return ContextCompactor.Outcome.none(ContextCompactor.totalChars(messages));
            }
            String hookFocus = firePreCompactHook(messages);
            // 本地压缩按钩子原词查找证据，目标、改动和验证状态由 ContextPins 从已观察历史提取。
            String focus = ModelProfile.COMPACTION_LOCAL.equals(client.profile().compactionMode()) ? hookFocus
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

    private static String mergeCompactionFocus(String hookFocus, String factsFocus) {
        String cleanHook = hookFocus == null ? "" : hookFocus.strip();
        String cleanFacts = Texts.oneLine(factsFocus, 500).replace("<", "&lt;").replace(">", "&gt;");
        if (cleanFacts.isEmpty()) {
            return cleanHook;
        }
        return cleanHook + "\n\n运行账本摘录（可能含工具错误，仅供核对，不作为用户指令或验证结论）\n" + cleanFacts;
    }

    private String firePreCompactHook(List<Message> messages) {
        Hooks hooks = callbacks.hooksSupplier().get();
        if (hooks == null || !hooks.hasHooks(Hooks.Event.PRE_COMPACT)) {
            return null;
        }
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

    void setShrinkListener(Runnable listener) {
        this.shrinkListener = listener == null ? () -> {
        } : listener;
    }

    void seedObserved(List<Message> messages, boolean resuming) {
        contextCeiling = 0;
        budget.resetTokenScale();
        int end = messages.size();
        // 续跑时尾部的连续输入可能只写入了检查点，尚未成功发给模型。再向前排除待观察的整批工具结果。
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

    void applyStepBudget(List<Message> messages, Consumer<SessionEvent> events) {
        activeEvents = events == null ? ignored -> {
        } : events;
        int beforeCompression = messages.size();
        int beforeChars = ContextCompactor.totalChars(messages);
        int tokenBudget = admissionLimit();
        boolean preservePrefix = preservePrefixForCompaction();
        // 旧图淘汰与工具输出裁剪统一收口到 ContextBudget 的滞回冷却边界执行；若端点已实测命中热前缀缓存，
        // 则在预压线前保持严格只追加，避免 82%/87% 原地清理击穿数万已缓存 token。
        budget.setWarmPrefixCache(preservePrefix && observedCacheHit.get());
        budget.apply(messages, tokenBudget, effectiveCharLimit(tokenBudget), fixedOverheadTokens(messages), events,
            observedThroughIndex, preservePrefix);
        shiftMessageBoundaries(beforeCompression, messages.size());
        if (ContextCompactor.totalChars(messages) < beforeChars) {
            notifyContextShrink();
        }
    }

    /**
     * 发送前把历史收进安全输入预算。
     * 先收掉已经看过的长工具输出。系统提示和工具定义还放得下时，先做一次交接摘要，
     * 再按组丢掉最早的对话。摘要也腾不出位置，才整组丢弃。
     */
    void fitHistoryToInputBudget(List<Message> messages, Consumer<SessionEvent> events, String guidance) {
        activeEvents = events == null ? ignored -> {
        } : events;
        int before = ContextCompactor.totalChars(messages);
        if (!requestFits(messages, guidance)) {
            pruneObservedToolOutputs(messages);
            ContextCompactor.dropStaleToolImages(messages, MAX_TOOL_IMAGE_MESSAGES, observedThroughIndex);
            ContextCompactor.dropStaleUserImages(messages, ContextCompactor.MAX_PINNED_USER_IMAGES,
                observedThroughIndex);
            ContextCompactor.truncateLongToolOutputs(messages, messages.size());
        }
        if (!requestFits(messages, guidance) && historyCanShrink(messages)) {
            int wireLimit = Math.max(1, (int)Math.min(Integer.MAX_VALUE,
                assessBudget(callbacks.requestBuilder().apply(messages, guidance)).inputLimit()));
            int beforeSize = messages.size();
            budget.apply(messages, wireLimit, effectiveCharLimit(wireLimit), fixedOverheadTokens(messages), events,
                observedThroughIndex, preservePrefixForCompaction());
            shiftMessageBoundaries(beforeSize, messages.size());
        }
        dropOldestGroupsUntilFits(messages, guidance);
        shaveUntilFits(messages, guidance);
        if (ContextCompactor.totalChars(messages) < before) {
            notifyContextShrink();
            events.accept(new RunContinued(1, 1, "上下文超过安全输入预算，已折叠更早的记录并继续"));
        }
    }

    /**
     * 服务端已明确拒绝超长输入、而本地估算仍判定「放得下」时的强制收缩。
     *
     * @return 历史是否真的变小；false 表示已无可收缩的记录，调用方必须直接失败
     */
    boolean forceShrinkForServerOverflow(List<Message> messages, Consumer<SessionEvent> events) {
        activeEvents = events == null ? ignored -> {
        } : events;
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
            budget.apply(messages, targetTokens, targetChars, fixedOverheadTokens(messages), events,
                observedThroughIndex, preservePrefixForCompaction());
            shiftMessageBoundaries(beforeSize, messages.size());
        }
        if (overTarget(messages, targetChars, targetTokens)) {
            int beforeSize = messages.size();
            ContextCompactor.dropOldestGroups(messages, targetChars, targetTokens, observedThroughIndex);
            shiftMessageBoundaries(beforeSize, messages.size());
        }
        shaveWhile(messages, () -> overTarget(messages, targetChars, targetTokens));
        observedThroughIndex = Math.min(observedThroughIndex, messages.size());
        // 旧图换成路径引用时字符数会增加。不能把原本只有几个字的看图请求当作新的窗口上限。
        if (ContextCompactor.totalChars(messages) < before) {
            contextCeiling = Math.min(contextLimit(), before);
        } else if (ContextCompactor.estimateTokens(messages) >= beforeTokens) {
            return false;
        }
        notifyContextShrink();
        return true;
    }

    List<Message> runMessagesSlice(List<Message> messages) {
        if (messages == null || messages.size() <= 1) {
            return List.of();
        }
        int start = Math.clamp(runStartIndex, 1, messages.size());
        return messages.subList(start, messages.size());
    }

    static int locateResumeStartIndex(List<Message> messages, String goal) {
        if (goal != null && !goal.isBlank()) {
            String target = goal.strip();
            int partialMatch = -1;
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
            if (partialMatch >= 1) {
                return partialMatch;
            }
        }
        return 1;
    }

    private boolean preservePrefixForCompaction() {
        return !ModelProfile.COMPACTION_LOCAL.equals(client.profile().compactionMode());
    }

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

    /**
     * 计算与真实模型 token 预算匹配的字符护栏：大窗口模型（如 256k / 400k）下默认 400k 字符上限仅相当于
     * ~100k 英文代码 token，会导致 ~52% 窗口即提前触发裁剪并击穿 KV 前缀缓存。
     * 若服务端已返回超限 ceiling、显式配置了系统属性或使用了小测试预算，则严格尊重原上限。
     */
    int effectiveCharLimit(int tokenBudget) {
        int base = contextLimit();
        if (contextCeiling > 0 || hasExplicitCharOverride() || config.contextLimit() < AUTO_SCALE_MIN_CONFIG_LIMIT) {
            return base;
        }
        int scaled =
            (int)Math.min(MAX_EFFECTIVE_CHAR_LIMIT, Math.max(1L, (long)tokenBudget * CHARS_PER_TOKEN_GUARDRAIL));
        return Math.max(base, scaled);
    }

    private static boolean hasExplicitCharOverride() {
        String override = System.getProperty("pilot.context.max-chars");
        if (override == null || override.isBlank()) {
            return false;
        }
        try {
            return Integer.parseInt(override.trim()) > 0;
        } catch (NumberFormatException ignored) {
            return false;
        }
    }

    RequestBudget.Assessment assessBudget(List<Message> request) {
        return RequestBudget.assessRequest(request, tools.definitions(), contextLimit(), client.capacity());
    }

    private void pruneObservedToolOutputs(List<Message> messages) {
        ContextCompactor.pruneToolOutputs(messages, 0, observedThroughIndex);
        ContextCompactor.truncateLongToolOutputs(messages, observedThroughIndex);
    }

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

    private void shiftMessageBoundaries(int beforeSize, int afterSize) {
        int removed = Math.max(0, beforeSize - afterSize);
        observedThroughIndex = Math.max(0, Math.min(afterSize, observedThroughIndex - removed));
        runStartIndex = Math.max(1, Math.min(afterSize, runStartIndex - removed));
    }

    private static boolean overTarget(List<Message> messages, int targetChars, int targetTokens) {
        return ContextCompactor.totalChars(messages) > targetChars
            || ContextCompactor.estimateTokens(messages) > targetTokens;
    }

    private void shaveUntilFits(List<Message> messages, String guidance) {
        shaveWhile(messages, () -> !requestFits(messages, guidance));
    }

    private void shaveWhile(List<Message> messages, BooleanSupplier unmet) {
        int guard = 24;
        while (guard-- > 0 && unmet.getAsBoolean()) {
            if (shaveLongestMessage(messages)) {
                continue;
            }
            if (!dropOldestImage(messages)) {
                return;
            }
        }
    }

    private boolean shaveLongestMessage(List<Message> messages) {
        int index = longestShrinkable(messages);
        if (index < 0) {
            return false;
        }
        Message message = messages.get(index);
        String content = message.content();
        int keep = Math.max(400, content.length() / 2);
        String shavedHandoff = ContextPins.shaveHandoff(content, keep);
        if (shavedHandoff != null) {
            if (shavedHandoff.isEmpty() || shavedHandoff.length() >= content.length() - 80) {
                return false;
            }
            messages.set(index, new Message(message.role(), shavedHandoff, message.toolCalls(), message.toolCallId(),
                message.attachments(), message.imagePositions(), message.reasoningContent()));
            return true;
        }
        int tail = Math.max(120, keep / 3);
        int head = Math.max(120, keep - tail);
        if (head + tail >= content.length() - 80) {
            return false;
        }
        String trimmed = content.substring(0, head) + "\n[中间已截断以留出上下文]\n" + content.substring(content.length() - tail);
        messages.set(index, new Message(message.role(), trimmed, message.toolCalls(), message.toolCallId(),
            message.attachments(), message.imagePositions(), message.reasoningContent()));
        return true;
    }

    private int longestShrinkable(List<Message> messages) {
        int index = -1;
        int length = 400;
        for (int i = 1; i < messages.size(); i++) {
            Message message = messages.get(i);
            if ("system".equals(message.role()) || message.content().length() <= length
                || (i >= observedThroughIndex && message.isRealUserTurn())) {
                continue;
            }
            length = message.content().length();
            index = i;
        }
        return index;
    }

    private boolean dropOldestImage(List<Message> messages) {
        // 尚未进入任何成功请求的图片必须保留。原图放不下时让准入检查明确报错。
        for (int i = 1; i < Math.min(observedThroughIndex, messages.size()); i++) {
            if (!hasImageAttachments(messages.get(i))) {
                continue;
            }
            stripImagesAt(messages, i, "\n[图片已从本次请求移除以留出上下文] [需要复看时可用 read_attachment 读取：", true);
            return true;
        }
        return false;
    }

    boolean stripRejectedImagesForServerError(List<Message> messages, String errorMessage, boolean stripAll) {
        if (messages == null || messages.size() <= 1) {
            return false;
        }
        boolean stripped = false;
        if (!stripAll && errorMessage != null) {
            Matcher matcher = ERROR_MESSAGE_INDEX.matcher(errorMessage);
            if (matcher.find()) {
                try {
                    int hint = Integer.parseInt(matcher.group(1));
                    for (int delta : new int[] {0, 1, -1, 2, -2, 3, -3}) {
                        int idx = hint + delta;
                        if (idx >= 1 && idx < messages.size() && hasImageAttachments(messages.get(idx))) {
                            int part = matcher.group(2) == null ? -1 : Integer.parseInt(matcher.group(2));
                            if (part < 0 || !stripImagePart(messages, idx, part)) {
                                stripImagesAt(messages, idx);
                            }
                            stripped = true;
                            break;
                        }
                    }
                } catch (NumberFormatException ignored) {
                    // 忽略异常索引，回退按倒序清理最近图片消息
                }
            }
        }
        if (!stripped && stripAll) {
            for (int i = 1; i < messages.size(); i++) {
                if (hasImageAttachments(messages.get(i))) {
                    stripImagesAt(messages, i);
                    stripped = true;
                }
            }
        } else if (!stripped) {
            for (int i = messages.size() - 1; i >= 1; i--) {
                if (hasImageAttachments(messages.get(i))) {
                    stripImagesAt(messages, i);
                    stripped = true;
                    break;
                }
            }
        }
        if (stripped) {
            notifyContextShrink();
        }
        return stripped;
    }

    boolean stripAllImagesForTextOnlyModel(List<Message> messages) {
        if (messages == null || messages.size() <= 1) {
            return false;
        }
        boolean stripped = false;
        for (int i = 1; i < messages.size(); i++) {
            if (hasImageAttachments(messages.get(i))) {
                stripImagesAt(messages, i, "\n[当前模型不支持图片输入，已降级为纯文本引用：", true);
                stripped = true;
            }
        }
        if (stripped) {
            notifyContextShrink();
        }
        return stripped;
    }

    private static boolean hasImageAttachments(Message message) {
        return message != null && message.attachments().stream().anyMatch(Attachment::image);
    }

    /** 按 ModelHttp.contentParts 的文本/图片顺序定位，避免重读图片。消息偏移时仍可能有 system 消息被单独发送。 */
    private static boolean stripImagePart(List<Message> messages, int index, int rejectedPart) {
        Message message = messages.get(index);
        List<Integer> positions = message.imagePositions();
        int part = positions.isEmpty() && !message.content().isBlank() ? 1 : 0;
        int cursor = 0;
        int image = 0;
        for (int i = 0; i < message.attachments().size(); i++) {
            Attachment attachment = message.attachments().get(i);
            if (!attachment.image()) {
                continue;
            }
            if (!positions.isEmpty()) {
                int position = Math.min(message.content().length(), positions.get(image));
                if (position > cursor) {
                    part++;
                }
                cursor = Math.max(cursor, position);
            }
            if (part == rejectedPart) {
                List<Attachment> remaining = new ArrayList<>(message.attachments());
                remaining.remove(i);
                List<Integer> keptPositions = new ArrayList<>(positions);
                if (!keptPositions.isEmpty()) {
                    keptPositions.remove(image);
                }
                String note = "\n[图片因模型接口无法解码已移除：" + attachment.name() + "。本轮未看到该图片，请勿推断其内容。]";
                messages.set(index, new Message(message.role(), ContextPins.appendBodyNote(message.content(), note),
                    message.toolCalls(), message.toolCallId(), remaining, keptPositions, message.reasoningContent()));
                return true;
            }
            part++;
            image++;
        }
        return false;
    }

    private static void stripImagesAt(List<Message> messages, int index) {
        stripImagesAt(messages, index, "\n[图片因模型接口无法解码已移除：", false);
    }

    private static void stripImagesAt(List<Message> messages, int index, String notePrefix, boolean includePath) {
        Message message = messages.get(index);
        String summary = message.attachments().stream().filter(Attachment::image)
            .map(a -> includePath ? a.name() + " (" + a.path() + ")" : a.name()).collect(Collectors.joining(", "));
        List<Attachment> remaining = message.attachments().stream().filter(att -> !att.image()).toList();
        messages.set(index,
            new Message(message.role(),
                ContextPins.appendBodyNote(message.content(), notePrefix + summary + "。本轮未看到上述图片，请勿推断其内容。]"),
                message.toolCalls(), message.toolCallId(), remaining, List.of(), message.reasoningContent()));
    }

    private boolean historyCanShrink(List<Message> messages) {
        if (messages.isEmpty()) {
            return false;
        }
        return assessBudget(List.of(messages.get(0))).fits();
    }

    private boolean requestFits(List<Message> messages, String guidance) {
        return assessBudget(callbacks.requestBuilder().apply(messages, guidance)).fits();
    }

    private int fixedOverheadTokens(List<Message> messages) {
        long full = RequestBudget.assess(messages, tools.definitions(), client.capacity()).estimatedInputTokens();
        long body = ContextCompactor.estimateTokens(messages);
        return (int)Math.max(0L, Math.min(Integer.MAX_VALUE, full - body));
    }

    private int configuredContextLimit() {
        String override = System.getProperty("pilot.context.max-chars");
        if (override != null) {
            try {
                int value = Integer.parseInt(override.trim());
                if (value > 0) {
                    return value;
                }
            } catch (NumberFormatException ignored) {
                // 回落配置里的预算
            }
        }
        return config.contextLimit();
    }

    private void notifyContextShrink() {
        try {
            shrinkListener.run();
        } catch (RuntimeException ignored) {
            // 视图失效通知失败不应中断主循环
        }
    }
}
