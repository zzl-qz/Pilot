package com.pilot.core.loop;

import java.util.List;
import java.util.function.BooleanSupplier;
import java.util.function.Function;
import java.util.function.IntSupplier;
import java.util.function.Supplier;

import com.pilot.core.message.Message;
import com.pilot.core.model.ModelClient;
import com.pilot.core.model.ModelProfile;
import com.pilot.core.model.TokenEstimate;
import com.pilot.core.model.ToolDefinition;
import com.pilot.core.prompt.PromptLibrary;
import com.pilot.core.tool.Tool;
import com.pilot.kit.util.Checks;

/**
 * 上下文压缩门面：按代价从低到高编排四层历史收缩（占位符化 → 首尾截断 → 交接摘要 → 硬裁剪），
 * 具体清理、模型摘要、本地摘要与产物拼装分别委托给同包 {@code ContextCompactor*} 协作者
 */
public class ContextCompactor {

    /** 压缩后显式告知模型本对话为延续会话，避免把摘要误读为全新对话 */
    public static final String CONTINUATION_NOTICE = "此会话是之前对话的继续，上下文已压缩";
    /** 摘要提示词正文来自 prompts/compact/summary.md */
    static final String SUMMARY_PROMPT = PromptLibrary.standard().get("compact/summary");
    /** 折叠或硬裁剪时最多永久钉住最近几张用户原图，更早原图保留路径引用 */
    static final int MAX_PINNED_USER_IMAGES = 2;

    private static final int MIN_KEEP_GROUPS = 5; // 默认保底保留的最近消息组数
    private static final double KEEP_RATIO = 0.50; // 摘要后期望保留尾部占目标预算的比例
    private static final int MAX_KEEP_RESERVE_CHARS = 48_000; // 大窗口下尾部保留字符上限
    private static final int MAX_KEEP_RESERVE_TOKENS = 16_000; // 大窗口下尾部保留 token 上限
    private static final double MIN_GAIN_RATIO = 0.05; // 压缩净收益下限，低于该值不值得替换历史

    /** @param coveredMessages 被折叠的消息条数；0 表示未压缩 */
    public record Outcome(int coveredMessages, int charactersBefore, int charactersAfter, String summary) {
        public boolean compacted() {
            return coveredMessages > 0;
        }

        static Outcome none(int characters) {
            return new Outcome(0, characters, characters, "");
        }
    }

    /** 前缀复用门禁判定结果，用于显式记录缓存复用是否开启及否决原因 */
    enum PrefixDecision {
        ELIGIBLE("可以复用", true), MODE_SHORT("端点未开前缀缓存", false), EMPTY_HISTORY("没有历史可复用", false),
        NO_BUDGET("拿不到预算", false), OVER_TOKEN_BUDGET("超过 token 预算", false), OVER_CHAR_BUDGET("超过字符上限", false);

        private final String reason; // 判定说明
        private final boolean eligible; // 是否允许复用历史前缀

        PrefixDecision(String reason, boolean eligible) {
            this.reason = reason;
            this.eligible = eligible;
        }

        String reason() {
            return reason;
        }

        boolean eligible() {
            return eligible;
        }
    }

    private final ModelClient client; // 模型客户端
    private final int minKeepGroups; // 最少保留的最近消息组数
    private final ContextCompactorModelSummarizer modelSummarizer; // 远端摘要与前缀门禁协作者
    private Supplier<List<ToolDefinition>> tools = List::of; // 当前可用工具定义供应器
    private IntSupplier tokenLimit = () -> Integer.MAX_VALUE; // 完整请求 token 输入预算
    private IntSupplier charLimit = () -> Integer.MAX_VALUE; // 内存字符上限护栏
    private BooleanSupplier observedCacheHit = () -> false; // 本轮是否已观测到服务端缓存命中
    private Function<String, Tool> toolLookup = name -> null; // 工具实例查询器，缺失时退回按名推断
    private Supplier<CompactionStateSnapshot> stateSnapshotSupplier = CompactionStateSnapshot::empty; // 运行态工作快照供应器

    public ContextCompactor(ModelClient client) {
        this(client, MIN_KEEP_GROUPS);
    }

    /** 创建压缩器并指定最少保留的最近消息组数 */
    public ContextCompactor(ModelClient client, int minKeepGroups) {
        this.client = Checks.isNotNull(client, "模型客户端不能为空");
        Checks.isTrue(minKeepGroups >= 1, "最小保留消息组数必须大于等于 1");
        this.minKeepGroups = minKeepGroups;
        this.modelSummarizer = new ContextCompactorModelSummarizer(client);
    }

    public ContextCompactor withTools(Supplier<List<ToolDefinition>> value) {
        this.tools = value;
        return this;
    }

    public ContextCompactor withTokenLimit(IntSupplier value) {
        this.tokenLimit = value;
        return this;
    }

    public ContextCompactor withToolLookup(Function<String, Tool> value) {
        this.toolLookup = value == null ? name -> null : value;
        return this;
    }

    public ContextCompactor withCharLimit(IntSupplier value) {
        this.charLimit = value;
        return this;
    }

    public ContextCompactor withObservedCacheHit(BooleanSupplier value) {
        this.observedCacheHit = value;
        return this;
    }

    public ContextCompactor withStateSnapshotSupplier(Supplier<CompactionStateSnapshot> value) {
        this.stateSnapshotSupplier = value == null ? CompactionStateSnapshot::empty : value;
        return this;
    }

    /**
     * 单预算兼容入口：字符预算与 token 预算取同值
     */
    public Outcome compact(List<Message> messages, int limit) {
        return compact(messages, limit, limit);
    }

    /**
     * 双预算版本：字符预算与 token 预算同时卡，按更紧的那个决定保留尾部范围
     */
    public Outcome compact(List<Message> messages, int targetChars, int targetTokens) {
        return compact(messages, targetChars, targetTokens, null);
    }

    /** 核心压缩入口：算出可折叠前缀，生成摘要并拼装确定性产物，净收益够格才原地替换 */
    public Outcome compact(List<Message> messages, int targetChars, int targetTokens, String focusInstruction) {
        int beforeChars = totalChars(messages);
        if (!wouldCompact(messages, targetChars, targetTokens)) {
            return Outcome.none(beforeChars);
        }
        List<int[]> groups = ContextCompactorPruner.groups(messages);
        int start = compactionStartGroup(messages, groups, targetChars, targetTokens);
        if (start <= 0 || start >= groups.size()) {
            return Outcome.none(beforeChars);
        }

        // 先捕获确定性元数据和源快照指纹，再执行远端或本地摘要
        int end = groups.get(start)[0];
        String pins = captureLimitedPins(messages, 0, end, targetChars);
        List<Message> sourceSnapshot = List.copyOf(messages);
        String sourceFingerprint = ContextCompactorArtifacts.sourceFingerprint(sourceSnapshot);
        int tokenBudget = Math.max(0, tokenLimit.getAsInt());
        int charBudget = Math.max(0, charLimit.getAsInt());
        String summary = modelSummarizer.summarizeWithLocalFallback(messages, 1, end, focusInstruction,
            () -> modelSummarizer.summarize(messages, end,
                pins + "\n" + ContextCompactorArtifacts.transcript(messages, 1, end), focusInstruction, tools.get(),
                tokenBudget, charBudget, observedCacheHit.getAsBoolean()));
        if (summary.isBlank() || !ContextCompactorArtifacts.sourceFingerprint(messages).equals(sourceFingerprint)) {
            return Outcome.none(beforeChars);
        }

        // 拼装交接摘要、文件清单、技术线索、运行态快照与受限附件，并校验压缩净收益
        ContextCompactorArtifacts.PinnedAttachments pinned =
            ContextCompactorArtifacts.boundedAttachments(ContextCompactorArtifacts.attachments(messages, 1, end));
        String enriched = enrichSummary(summary, messages, 1, end, pins, pinned);
        int covered = end - 1;
        String replacement = header(covered) + enriched + pins;
        int foldedChars = ContextCompactorArtifacts.chars(messages, 1, end);
        int foldedTokens = ContextCompactorArtifacts.tokens(messages, 1, end);
        double charGain = (foldedChars - replacement.length()) / (double)Math.max(1, targetChars);
        Message handoff = Message.user(replacement, pinned.getKept());
        double tokenGain = (foldedTokens - estimateTokens(List.of(handoff))) / (double)Math.max(1, targetTokens);
        if (Math.max(charGain, tokenGain) < MIN_GAIN_RATIO) {
            return Outcome.none(beforeChars);
        }

        messages.subList(1, end).clear();
        messages.add(1, handoff);
        return new Outcome(covered, beforeChars, totalChars(messages), enriched);
    }

    /**
     * 按用户指定起点折叠后续对话：保留 [0, fromIndex) 原文，将 [fromIndex, end) 总结为一条交接摘要
     */
    public Outcome summarizeFrom(List<Message> messages, int fromIndex) {
        return summarizeFrom(messages, fromIndex, null);
    }

    /** 带关注焦点的定点折叠：确保切点不把一组工具调用劈成两半，再用模型或本地摘要替换尾部 */
    public Outcome summarizeFrom(List<Message> messages, int fromIndex, String focusInstruction) {
        if (messages == null || messages.isEmpty()) {
            return Outcome.none(0);
        }

        // 跳过 system 提示词，并把切点往前回齐到所在消息组开头，防拆散 assistant+tool 成对消息
        int beforeChars = totalChars(messages);
        int minIndex = "system".equals(messages.get(0).role()) ? 1 : 0;
        int start = Math.max(minIndex, fromIndex);
        if (start >= messages.size()) {
            return Outcome.none(beforeChars);
        }
        for (int[] group : ContextCompactorPruner.groups(messages)) {
            if (start > group[0] && start < group[1]) {
                start = group[0];
                break;
            }
        }
        int end = messages.size();
        int covered = end - start;
        if (covered <= 0) {
            return Outcome.none(beforeChars);
        }

        // 先锁定上下文元数据和消息快照，再调摘要器；期间历史若被并发改掉就直接放弃写入
        int charBudget = Math.max(4_000, charLimit.getAsInt());
        String pins = captureLimitedPins(messages, start, end, charBudget);
        boolean local = ModelProfile.COMPACTION_LOCAL.equals(client.profile().compactionMode());
        int effectiveStart = start;
        int tokenBudget = Math.max(0, tokenLimit.getAsInt());
        List<Message> snapshot = List.copyOf(messages);
        String summary = modelSummarizer.summarizeWithLocalFallback(snapshot, effectiveStart, end, focusInstruction,
            () -> modelSummarizer.summarizeSelection(snapshot, effectiveStart, end, focusInstruction, pins,
                tokenBudget));
        if (summary.isBlank() || !snapshot.equals(messages)) {
            return Outcome.none(beforeChars);
        }

        // 拼出完整交接消息；本地摘要若越压越长则放弃替换，免得白白把原文变模糊
        ContextCompactorArtifacts.PinnedAttachments pinned =
            ContextCompactorArtifacts.boundedAttachments(ContextCompactorArtifacts.attachments(messages, start, end));
        String enriched = enrichSummary(summary, messages, start, end, pins, pinned);
        String replacement = ContextPins.MANUAL_HANDOFF_PREFIX + " " + CONTINUATION_NOTICE + "（用户触发，已折叠后续 "
            + covered + " 条消息）\n" + enriched + pins;
        Message handoff = Message.user(replacement, pinned.getKept());
        if (local && replacement.length() >= ContextCompactorArtifacts.chars(messages, start, end)
            && estimateTokens(List.of(handoff)) >= ContextCompactorArtifacts.tokens(messages, start, end)) {
            return Outcome.none(beforeChars);
        }
        messages.subList(start, end).clear();
        messages.add(start, handoff);
        return new Outcome(covered, beforeChars, totalChars(messages), enriched);
    }

    /**
     * 预判本次调用是否真的需要折叠历史，避免无操作压缩误触发 PreCompact 钩子
     */
    public boolean wouldCompact(List<Message> messages, int targetChars, int targetTokens) {
        if (messages == null || messages.size() <= 1) {
            return false;
        }
        if (totalChars(messages) <= targetChars && estimateTokens(messages) <= targetTokens) {
            return false;
        }
        List<int[]> groups = ContextCompactorPruner.groups(messages);
        if (groups.size() <= minKeepGroups) {
            return false;
        }
        int start = compactionStartGroup(messages, groups, targetChars, targetTokens);
        return start > 0 && start < groups.size();
    }

    PrefixDecision prefixDecision(ModelProfile profile, List<Message> history, String instruction, int input,
        int tokenBudget, int charBudget) {
        return modelSummarizer.prefixDecision(profile, history, instruction, input, tokenBudget, charBudget,
            observedCacheHit.getAsBoolean());
    }

    public static int pruneToolOutputs(List<Message> messages, int limit) {
        return pruneToolOutputs(messages, limit, limit, observedPrefix(messages));
    }

    public static int pruneToolOutputs(List<Message> messages, int limit, int observedThroughIndex) {
        return pruneToolOutputs(messages, limit, limit, observedThroughIndex);
    }

    public static int pruneToolOutputs(List<Message> messages, int tokenBudget, int charBudget,
        int observedThroughIndex) {
        return ContextCompactorPruner.pruneToolOutputs(messages, tokenBudget, charBudget, observedThroughIndex);
    }

    public static int observedPrefix(List<Message> messages) {
        return ContextCompactorPruner.observedPrefix(messages);
    }

    public static int dropStaleToolImages(List<Message> messages, int keep) {
        return dropStaleToolImages(messages, keep, observedPrefix(messages));
    }

    public static int dropStaleToolImages(List<Message> messages, int keep, int observedThrough) {
        return ContextCompactorPruner.dropStaleToolImages(messages, keep, observedThrough);
    }

    public static int dropStaleUserImages(List<Message> messages, int keepImages) {
        return dropStaleUserImages(messages, keepImages, observedPrefix(messages));
    }

    public static int dropStaleUserImages(List<Message> messages, int keepImages, int observedThrough) {
        return ContextCompactorPruner.dropStaleUserImages(messages, keepImages, observedThrough);
    }

    public static int truncateLongToolOutputs(List<Message> messages) {
        return truncateLongToolOutputs(messages, observedPrefix(messages));
    }

    public static int truncateLongToolOutputs(List<Message> messages, int observedThroughIndex) {
        return ContextCompactorPruner.truncateLongToolOutputs(messages, observedThroughIndex);
    }

    public static int dropOldestGroups(List<Message> messages, int limit) {
        return dropOldestGroups(messages, limit, limit);
    }

    public static int dropOldestGroups(List<Message> messages, int targetChars, int targetTokens) {
        return dropOldestGroups(messages, targetChars, targetTokens, messages.size());
    }

    static int dropOldestGroups(List<Message> messages, int targetChars, int targetTokens, int observedThrough) {
        return ContextCompactorPruner.dropOldestGroups(messages, targetChars, targetTokens, observedThrough);
    }

    public static int estimateTokens(List<Message> messages) {
        return TokenEstimate.of(messages);
    }

    public static int estimateTokens(String content) {
        return TokenEstimate.of(content);
    }

    public static int totalChars(List<Message> messages) {
        return ContextCompactorArtifacts.totalChars(messages);
    }

    static String extractSummary(String raw) {
        return ContextCompactorModelSummarizer.extractSummary(raw);
    }

    static String renderToolSnippet(String content) {
        return ContextCompactorArtifacts.renderToolSnippet(content);
    }

    // 采集被折叠区间的结构化上下文元数据，并按预算上限做裁剪防元数据喧宾夺主
    private String captureLimitedPins(List<Message> messages, int fingerprintStart, int end, int charBudget) {
        String fingerprint = ContextCompactorArtifacts.sourceFingerprint(messages.subList(fingerprintStart, end));
        String pins = ContextPins.capture(messages, end, fingerprint, toolLookup);
        int pinLimit = Math.min(ContextCompactorArtifacts.SUMMARY_INPUT_CHARS / 2, Math.max(4_000, charBudget / 3));
        return pins.length() > pinLimit ? ContextPins.limit(pins, pinLimit) : pins;
    }

    // 在模型/本地摘要后面依次拼上文件清单、用户技术线索、运行态快照和附件省略提示
    private String enrichSummary(String rawSummary, List<Message> messages, int from, int to, String pins,
        ContextCompactorArtifacts.PinnedAttachments pinned) {
        String summary = ContextCompactorArtifacts.boundedSummary(rawSummary);
        summary += ContextCompactorArtifacts.fileHistory(messages, from, to, toolLookup);
        summary += ContextCompactorArtifacts.userClues(messages, from, to, summary);
        summary += ContextCompactorArtifacts.renderStateSnapshot(messages, from, to, pins, toolLookup,
            stateSnapshotSupplier);
        if (!pinned.getOmittedNote().isEmpty()) {
            summary += pinned.getOmittedNote();
        }
        return summary;
    }

    // 从最新消息组往前回溯，算出尾部保留与前面折叠的分界组号
    private int compactionStartGroup(List<Message> messages, List<int[]> groups, int targetChars, int targetTokens) {
        int reserveChars = Math.min(MAX_KEEP_RESERVE_CHARS, Math.max(1, (int)(targetChars * KEEP_RATIO)));
        int reserveTokens = Math.min(MAX_KEEP_RESERVE_TOKENS, Math.max(1, (int)(targetTokens * KEEP_RATIO)));
        int start = groups.size();
        int keptGroups = 0;
        int keptChars = 0;
        int keptTokens = 0;
        while (start > 0) {
            int[] group = groups.get(start - 1);
            int sizeChars = ContextCompactorArtifacts.chars(messages, group);
            int sizeTokens = ContextCompactorArtifacts.tokens(messages, group);
            // 最近 minKeepGroups 组无论多大都保留，之后任一预算超限即停止回溯
            if (keptGroups >= minKeepGroups
                && (keptChars + sizeChars > reserveChars || keptTokens + sizeTokens > reserveTokens)) {
                break;
            }
            keptChars += sizeChars;
            keptTokens += sizeTokens;
            keptGroups++;
            start--;
        }
        return start;
    }

    private static String header(int covered) {
        return "[上下文交接摘要] " + CONTINUATION_NOTICE + "（自动生成，已折叠 " + covered + " 条较早消息）\n";
    }
}
