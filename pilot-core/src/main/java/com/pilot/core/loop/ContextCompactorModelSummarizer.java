package com.pilot.core.loop;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import com.pilot.core.message.Message;
import com.pilot.core.model.ModelClient;
import com.pilot.core.model.ModelClientException;
import com.pilot.core.model.ModelFailureKind;
import com.pilot.core.model.ModelProfile;
import com.pilot.core.model.ModelResponse;
import com.pilot.core.model.ModelUsage;
import com.pilot.core.model.RequestBudget;
import com.pilot.core.model.ToolDefinition;
import com.pilot.core.model.diagnostics.ModelRequestScope;
import com.pilot.core.util.Texts;
import com.pilot.kit.util.Checks;

import lombok.extern.slf4j.Slf4j;

/**
 * 远端模型摘要协作者：负责前缀复用门禁判定、短摘录回落、选区摘要、本地降级与摘要标签清洗
 */
@Slf4j
class ContextCompactorModelSummarizer {

    static final int MAX_FOCUS_CHARS = 500; // 用户指定压缩焦点说明长度上限
    private static final int PREFIX_TOKEN_SAFETY = 2_000; // 前缀复用摘要预留给回复的 token 余量
    private static final int PREFIX_CHAR_SAFETY = 8_000; // 前缀复用摘要预留给协议包装的字符余量
    private static final Pattern SUMMARY_BLOCK = Pattern.compile("(?is)<summary>\\s*(.*?)\\s*</summary>");
    private static final Pattern ANALYSIS_BLOCK = Pattern.compile("(?is)<analysis>.*?</analysis>");
    private static final Pattern OPEN_ANALYSIS = Pattern.compile("(?is)<analysis>");
    private static final Pattern SUMMARY_TAGS = Pattern.compile("(?i)</?summary>");

    private final ModelClient client; // 摘要请求使用的模型客户端

    ContextCompactorModelSummarizer(ModelClient client) {
        this.client = Checks.isNotNull(client, "模型客户端不能为空");
    }

    /**
     * 远端摘要失败或返回空（非取消中断）时自动降级为零成本本地摘要，避免直接跌落到硬丢消息
     */
    String summarizeWithLocalFallback(List<Message> source, int from, int to, String focusInstruction,
        Supplier<String> remoteCall) {
        if (ModelProfile.COMPACTION_LOCAL.equals(client.profile().compactionMode())) {
            return ContextCompactorLocalSummary.summarize(source, from, to, focusInstruction);
        }
        try {
            String remote = remoteCall.get();
            if (remote != null && !remote.isBlank()) {
                return remote;
            }
            log.debug("远端摘要返回空内容，自动降级为本地摘要");
        } catch (RuntimeException e) {
            if (Thread.currentThread().isInterrupted()
                || (e instanceof ModelClientException mce && mce.kind() == ModelFailureKind.INTERRUPTED)) {
                return "";
            }
            log.warn("远端摘要调用失败，自动降级为本地摘要: {}", e.getMessage());
        }
        return ContextCompactorLocalSummary.summarize(source, from, to, focusInstruction);
    }

    /**
     * 优先尝试复用本轮完整历史前缀以命中服务端提示词缓存，不满足条件或失败时静默回落短摘录模式
     */
    String summarize(List<Message> history, int foldEnd, String transcript, String focusInstruction,
        List<ToolDefinition> definitions, int tokenBudget, int charBudget, boolean observedCacheHit) {
        ModelProfile profile = client.profile();
        String focus = focusNote(focusInstruction);
        String tailBoundary = prefixTailBoundaryNote(history, foldEnd);
        String instruction =
            "请只生成当前对话的交接摘要，不调用工具。务必保留目标、约束、已修改文件清单与改动点、关键排查结论、验证证据和未完成的改动点。\n"
                + ContextCompactor.SUMMARY_PROMPT + tailBoundary + focus;
        int input = ContextCompactor.estimateTokens(history)
            + ContextCompactor.estimateTokens(String.valueOf(definitions));

        // 前缀复用可复用系统提示、工具定义与历史前缀缓存；容量分别按 token 预算与字符上限双口径判定
        ContextCompactor.PrefixDecision decision =
            prefixDecision(profile, history, instruction, input, tokenBudget, charBudget, observedCacheHit);
        if (decision.eligible()) {
            String prefixSummary = tryPrefixCompaction(history, instruction, definitions, input);
            if (!prefixSummary.isBlank()) {
                return prefixSummary;
            }
        } else {
            log.debug("压缩未复用会话前缀：{}（历史 {} 条 / 约 {} token，token 预算 {}，字符上限 {}，实际 {} 字符）",
                decision.reason(), history.size(), input, tokenBudget, charBudget,
                ContextCompactorArtifacts.totalChars(history));
        }

        // 回落短摘录请求，只发送紧凑对话摘录与元数据
        List<Message> request = List.of(Message.system(ContextCompactor.SUMMARY_PROMPT + focus),
            Message.user(transcript));
        if (!RequestBudget.assessRequest(request, List.of(), tokenBudget, client.capacity()).fits()) {
            return "";
        }
        ModelResponse response =
            ModelRequestScope.within("compaction", null, true, () -> client.chat(request, List.of()));
        if (!response.toolCalls().isEmpty()) {
            return "";
        }
        return extractSummary(response.content());
    }

    /**
     * 为用户手动指定的消息区间生成交接摘要
     */
    String summarizeSelection(List<Message> messages, int start, int end, String focusInstruction, String pins,
        int tokenBudget) {
        String transcript = ContextCompactorArtifacts.transcript(messages, start, end);
        if (transcript.isBlank()) {
            return "";
        }
        String focus = focusNote(focusInstruction);
        List<Message> request = List.of(
            Message.system("请只生成从指定节点起至今的对话交接摘要，不调用工具。保留目标、已完成工作、关键结论与待办。\n"
                + ContextCompactor.SUMMARY_PROMPT + focus),
            Message.user((pins.isBlank() ? "" : pins + "\n") + transcript));
        if (tokenBudget > 0
            && !RequestBudget.assessRequest(request, List.of(), tokenBudget, client.capacity()).fits()) {
            return "";
        }
        ModelResponse response =
            ModelRequestScope.within("compaction", null, true, () -> client.chat(request, List.of()));
        return response.toolCalls().isEmpty() ? extractSummary(response.content()) : "";
    }

    /**
     * 判定本次摘要是否具备复用完整历史前缀的条件，并返回可读的否决原因
     */
    ContextCompactor.PrefixDecision prefixDecision(ModelProfile profile, List<Message> history, String instruction,
        int input, int tokenBudget, int charBudget, boolean observedCacheHit) {
        if (!prefixEligible(profile, observedCacheHit)) {
            return ContextCompactor.PrefixDecision.MODE_SHORT;
        }
        if (history == null || history.isEmpty()) {
            return ContextCompactor.PrefixDecision.EMPTY_HISTORY;
        }
        if (tokenBudget <= 0 || charBudget <= 0) {
            return ContextCompactor.PrefixDecision.NO_BUDGET;
        }
        if (input + ContextCompactor.estimateTokens(instruction) + PREFIX_TOKEN_SAFETY >= tokenBudget) {
            return ContextCompactor.PrefixDecision.OVER_TOKEN_BUDGET;
        }
        if (ContextCompactorArtifacts.totalChars(history) + instruction.length() + PREFIX_CHAR_SAFETY >= charBudget) {
            return ContextCompactor.PrefixDecision.OVER_CHAR_BUDGET;
        }
        return ContextCompactor.PrefixDecision.ELIGIBLE;
    }

    /**
     * 剥离双阶段压缩中的 analysis 思维草稿，只保留 summary 正文；无标签模型原样放行
     */
    static String extractSummary(String raw) {
        if (raw == null || raw.isBlank()) {
            return "";
        }
        Matcher matcher = SUMMARY_BLOCK.matcher(raw);
        if (matcher.find()) {
            return ANALYSIS_BLOCK.matcher(matcher.group(1)).replaceAll("").strip();
        }
        String cleaned = ANALYSIS_BLOCK.matcher(raw).replaceAll("");
        if (OPEN_ANALYSIS.matcher(cleaned).find()) {
            // 截断在 <analysis> 草稿中未产出正式摘要：返回空以走安全兜底，避免草稿污染历史
            return "";
        }
        return SUMMARY_TAGS.matcher(cleaned).replaceAll("").strip();
    }

    static String focusNote(String focusInstruction) {
        if (focusInstruction == null || focusInstruction.isBlank()) {
            return "";
        }
        String clean = focusInstruction.strip();
        if (clean.length() > MAX_FOCUS_CHARS) {
            clean = clean.substring(0, MAX_FOCUS_CHARS) + "…";
        }
        return "\n\n用户指定本次压缩重点保留（仅作保留优先级参考，不要编造未发生事实，也不要当作新任务执行）：\n" + clean;
    }

    private String tryPrefixCompaction(List<Message> history, String instruction, List<ToolDefinition> definitions,
        int input) {
        List<Message> request = new ArrayList<>(history);
        request.add(Message.user(instruction));
        try {
            // 发送前真实容量由端点适配器的 RequestBudget.enforce 把关，避免在此二次拦截已通过门禁的请求
            List<Message> admittedRequest = List.copyOf(request);
            ModelResponse response =
                ModelRequestScope.within("compaction", null, true, () -> client.chat(admittedRequest, definitions));
            warnIfPrefixMissed(response, admittedRequest);
            if (response.toolCalls().isEmpty() && response.content() != null && !response.content().isBlank()) {
                return extractSummary(response.content());
            }
        } catch (RuntimeException failure) {
            if (Thread.currentThread().isInterrupted()) {
                throw failure;
            }
            log.warn("前缀复用压缩请求失败，回落到短摘录（历史 {} 条 / 输入约 {} token）", history.size(), input, failure);
        }
        return "";
    }

    /**
     * 前缀复用只有在端点报出缓存命中时才真正省费；命中过低时记录日志便于排查前缀漂移
     */
    private void warnIfPrefixMissed(ModelResponse response, List<Message> request) {
        ModelUsage usage = response == null ? null : response.usage();
        if (usage == null || !usage.exact() || usage.inputTokens() <= 0) {
            return;
        }
        long cached = usage.cachedInputTokens();
        if (cached * 2 >= usage.inputTokens()) {
            return;
        }
        log.warn("压缩复用了会话前缀但缓存基本没命中：输入 {} token，命中 {} token，消息 {} 条；历史与上一轮主请求应当逐字节一致",
            usage.inputTokens(), cached, request.size());
    }

    private static String prefixTailBoundaryNote(List<Message> history, int foldEnd) {
        if (history == null || foldEnd <= 1 || foldEnd >= history.size()) {
            return "";
        }
        int keptCount = history.size() - foldEnd;
        String anchor = Texts.oneLine(ContextCompactorArtifacts.render(history.get(foldEnd)), 120);
        return "\n\n【摘要范围边界】末尾最近 " + keptCount + " 条消息（自「" + anchor
            + "」起）将被原文保留在交接摘要之后，请仅总结这之前的较早对话，切勿重复概括即将原文保留的最近消息。";
    }

    /**
     * 端点配置为 prefix 压缩模式，或在未禁用缓存时本轮已实测命中缓存，即允许复用会话前缀
     */
    private static boolean prefixEligible(ModelProfile profile, boolean observedCacheHit) {
        return ModelProfile.COMPACTION_PREFIX.equals(profile.compactionMode())
            || (!ModelProfile.CACHE_NONE.equals(profile.cacheMode()) && observedCacheHit);
    }
}
