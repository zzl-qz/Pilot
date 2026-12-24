package com.pilot.core.model;

import com.pilot.core.message.Message;
import com.pilot.core.model.diagnostics.ModelRequestScope;
import com.pilot.core.util.Sha256;
import com.pilot.kit.util.Checks;
import com.pilot.kit.util.Copies;
import com.pilot.kit.wire.Jsons;
import lombok.Getter;
import lombok.extern.slf4j.Slf4j;
import tools.jackson.databind.ObjectMapper;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.Supplier;
import java.util.stream.Collectors;

/**
 * 覆盖主调用、压缩、子代理和失败尝试的统一记账与前缀连续性观测边界
 */
@Slf4j
public class MeteredModelClient extends DelegatingModelClient {

    private static final ObjectMapper JSON = Jsons.mapper();

    private final String group; // 提示词缓存分组标识
    private final String purpose; // 默认请求用途（如 main、subagent、compaction）
    private final List<ContextComposition.Source> sources; // 系统提示词来源分段清单
    private final Consumer<RequestReport> sink; // 单次请求报告接收器
    private final ConcurrentHashMap<String, Baseline> previous = new ConcurrentHashMap<>(); // 按用途与线程记录的上轮稳定前缀基线
    private volatile String previousModel; // 上一次实际调用的模型名
    private volatile String traceSessionId = ""; // 调试落盘关联会话 ID
    private volatile String traceRunId = ""; // 调试落盘关联运行 ID
    private volatile Supplier<Set<NativeCapability>> nativeToolPolicy = () -> Set.of(NativeCapability.values()); // 每次请求生效的原生工具白名单策略

    @Getter
    private static class Baseline {
        private final String model; // 供应商与模型复合标识
        private final String tools; // 工具清单摘要指纹
        private final List<String> messages; // 稳定历史消息哈希序列

        private Baseline(String model, String tools, List<String> messages) {
            this.model = model;
            this.tools = tools;
            this.messages = messages;
        }
    }

    // 构造记账包装客户端，绑定缓存分组、默认用途、系统提示词来源分段与报告输出回调
    public MeteredModelClient(ModelClient delegate, String group, String purpose,
            List<ContextComposition.Source> sources, Consumer<RequestReport> sink) {
        super(delegate);
        this.group = group;
        this.purpose = purpose;
        this.sources = Copies.list(sources);
        this.sink = sink;
    }

    /**
     * 绑定当前会话与运行 ID，供调试级完整请求落盘按 sessionId/runId 归档（默认关闭时无额外开销）
     */
    public MeteredModelClient withRunContext(String sessionId, String runId) {
        this.traceSessionId = sessionId == null ? "" : sessionId;
        this.traceRunId = runId == null ? "" : runId;
        return this;
    }

    /**
     * 在每次请求（含重试）开始时读取工作区规则，底层客户端可安全地由多个会话共用
     */
    public MeteredModelClient withNativeToolPolicy(Supplier<Set<NativeCapability>> policy) {
        this.nativeToolPolicy = Checks.isNotNull(policy, "policy 不能为空");
        return this;
    }

    // 按当前工作区的原生工具策略动态过滤底层客户端声明的原生能力集合
    @Override
    public Set<NativeCapability> nativeCapabilities() {
        Set<NativeCapability> allowed = nativeToolPolicy.get();
        return NativeCapability.permitted(delegate().nativeCapabilities()).stream()
                .filter(allowed::contains)
                .collect(Collectors.toUnmodifiableSet());
    }

    /**
     * 观察一次已获准的请求用量；预算和请求用途由调用方决定
     */
    public static ModelClient observeUsage(ModelClient delegate, Runnable beforeRequest,
            BiConsumer<Long, ModelUsage> afterRequest) {
        // 能力与降级由 DelegatingModelClient 统一穿透，这里只负责记账与 before/after 钩子
        return new DelegatingModelClient(delegate) {
            @Override
            public ModelResponse chat(List<Message> messages, List<ToolDefinition> tools) {
                return chat(messages, tools, null, null);
            }

            @Override
            public ModelResponse chat(List<Message> messages, List<ToolDefinition> tools, Consumer<String> text,
                    Consumer<String> reasoning) {
                beforeRequest.run();
                long started = System.nanoTime();
                ModelResponse response = null;
                try {
                    response = delegate.chat(messages, tools, text, reasoning);
                    return response;
                } finally {
                    afterRequest.accept(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started),
                            response == null ? ModelUsage.unknown() : response.usage());
                }
            }
        };
    }

    @Override
    public ModelResponse chat(List<Message> messages, List<ToolDefinition> tools) {
        return invoke(messages, tools, null, null, false);
    }

    @Override
    public ModelResponse chat(List<Message> messages, List<ToolDefinition> tools, Consumer<String> text) {
        return invoke(messages, tools, text, null, true);
    }

    @Override
    public ModelResponse chat(List<Message> messages, List<ToolDefinition> tools, Consumer<String> text,
            Consumer<String> reasoning) {
        return invoke(messages, tools, text, reasoning, true);
    }

    // 统一调度入口：切模型时先清洗不兼容的思考签名；若未吐字且因缓存参数被拒则自动关闭缓存重发一次
    private ModelResponse invoke(List<Message> messages, List<ToolDefinition> tools, Consumer<String> text,
            Consumer<String> reasoning, boolean streaming) {
        // 1. 抓一份底层客户端快照；如果前后两次实际模型变了，先剥离不兼容的跨模型思考签名/密文
        ModelClient target = delegate().snapshot();
        ModelProfile targetProfile = target.profile();
        String model = targetProfile == null ? "" : targetProfile.model();
        List<Message> outbound = messages;
        if (model != null && !model.isBlank() && previousModel != null && !previousModel.equals(model)) {
            outbound = ReasoningEnvelope.prepareForModelSwitch(messages, targetProfile, model);
        }
        if (model != null && !model.isBlank()) {
            previousModel = model;
        }

        // 2. 发起请求；若尚未吐出首字且服务端明确拒绝显式缓存/参数，自动禁用该参数后重发一次
        AtomicLong first = new AtomicLong(-1);
        try {
            return attempt(target, outbound, tools, text, reasoning, streaming, first);
        } catch (RuntimeException failure) {
            if (first.get() >= 0 || Thread.currentThread().isInterrupted()
                    || !target.disableRejectedCache(failure)) {
                throw failure;
            }
            return attempt(target, outbound, tools, text, reasoning, streaming, new AtomicLong(-1));
        }
    }

    // 一次重试也是一次单独的请求，无论成功还是中途断开都要留下这次的耗时和用量
    private ModelResponse attempt(ModelClient target, List<Message> messages, List<ToolDefinition> tools,
            Consumer<String> text, Consumer<String> reasoning, boolean streaming, AtomicLong first) {
        // 调用结束后可能已经切到下一阶段，要按发请求时的模型和阶段记账
        ModelProfile profile = target.profile();
        String phaseBeforeCall = target instanceof PhaseRoutingModelClient phased ? phased.currentPhase().name() : "";
        long startedAt = System.currentTimeMillis();
        long started = System.nanoTime();
        ContextComposition composition = ContextComposition.estimate(messages, tools, sources);
        String actualPurpose =
                ModelRequestScope.current().purpose().isBlank() ? purpose : ModelRequestScope.current().purpose();
        RequestReport.Prefix prefix = inspect(profile, messages, tools, actualPurpose);
        ModelResponse response = null;
        String status = "failed";
        try {
            // 思考和正文谁先有内容，就用谁的时间计算首字延迟。空片段不算
            Consumer<String> onText = value -> {
                if (value != null && !value.isEmpty()) {
                    first.compareAndSet(-1, elapsed(started));
                }
                if (text != null) {
                    text.accept(value);
                }
            };
            Consumer<String> onReasoning = value -> {
                if (value != null && !value.isEmpty()) {
                    first.compareAndSet(-1, elapsed(started));
                }
                if (reasoning != null) {
                    reasoning.accept(value);
                }
            };
            Set<NativeCapability> allowed = nativeToolPolicy.get();
            if ("subagent".equals(purpose)) {
                // 子任务没有拿到的工具，不能借模型内置的同名工具重新用上
                allowed = allowed.stream()
                        .filter(cap -> tools != null && tools.stream().anyMatch(tool -> cap.toolName().equals(tool.name())))
                        .collect(Collectors.toUnmodifiableSet());
            }
            Set<String> names = allowed.stream().map(NativeCapability::toolName).collect(Collectors.toUnmodifiableSet());
            ModelRequestScope.State request = new ModelRequestScope.State(actualPurpose, group, false, traceSessionId,
                    traceRunId, "", names::contains);
            response = ModelRequestScope.within(request,
                    () -> streaming ? target.chat(messages, tools, onText, onReasoning) : target.chat(messages, tools));
            status = "completed";
            return response;
        } finally {
            // 出错也可能已经花了时间和额度。没有完整回答时仍要留下本次尝试的记录
            ModelUsage usage = resolveReportedUsage(response, composition);
            String effectiveEffort = ModelRequestScope.current().reasoningEffort();
            String scopedPhase = ModelRequestScope.currentPhase();
            String effectivePhase = !phaseBeforeCall.isBlank()
                    ? phaseBeforeCall
                    : (!scopedPhase.isBlank() ? scopedPhase : actualPurpose);
            RequestReport report = new RequestReport(UUID.randomUUID().toString(), actualPurpose, profile.model(),
                    profile.provider(), startedAt, elapsed(started), first.get() < 0 ? null : first.get(), status,
                    usage, composition, profile.pricing().estimate(usage), prefix,
                    effectiveEffort == null || effectiveEffort.isBlank() ? null : effectiveEffort, effectivePhase);

            // 写统计失败不能让上层再发一遍已经成功的请求
            try {
                sink.accept(report);
            } catch (RuntimeException failure) {
                log.warn("模型请求统计写入失败，未重放已完成的模型请求", failure);
            }
        }
    }

    // 没有拿到准确用量时先用本地估值，免得面板把一次实际调用显示成零消耗
    private static ModelUsage resolveReportedUsage(ModelResponse response, ContextComposition composition) {
        if (response == null) {
            return ModelUsage.unknown();
        }
        ModelUsage usage = response.usage();
        if (usage == null) {
            return new ModelUsage(composition.totalTokens(), 0, 0, false);
        }
        if (!usage.exact()) {
            return new ModelUsage(Math.max(composition.totalTokens(), usage.inputTokens()), usage.outputTokens(),
                    usage.reasoningTokens(), false);
        }
        return usage;
    }

    // 对比本轮与上一轮的稳定前缀哈希，诊断缓存是否命中或因改模型/改工具/改指令/改历史而失效
    private RequestReport.Prefix inspect(ModelProfile profile, List<Message> messages, List<ToolDefinition> tools,
            String purpose) {
        String toolHash = hash(JSON.writeValueAsString(CanonicalJson.ordered(tools == null
                ? List.of()
                : tools.stream()
                        .map(t -> Map.of("name", t.name(), "description", t.description(), "parameters", t.parameters()))
                        .toList())));
        List<String> hashes = messages.stream()
                .map(message -> hash(JSON.writeValueAsString(CanonicalJson.ordered(Map.of(
                        "role", message.role(),
                        "text", message.content(),
                        "calls", message.toolCalls().stream()
                                .map(c -> Map.of("id", c.callId(), "name", c.name(), "args", c.args()))
                                .toList(),
                        "result", message.toolCallId() == null ? "" : message.toolCallId(),
                        "attachments", message.attachments(),
                        "positions", message.imagePositions())))))
                .toList();
        int stableEnd = messages.size();
        while (stableEnd > 0 && isTrailingEphemeral(messages.get(stableEnd - 1))) {
            stableEnd--;
        }
        List<String> stableHashes = hashes.subList(0, stableEnd);
        // 子代理并发不互相比较；每个线程/用途只保留稳定历史前缀摘要，避免尾部瞬态提示退场被误报为 history_changed
        String key = purpose + ":" + Thread.currentThread().threadId();
        String modelKey = profile.provider() + ":" + profile.model();
        Baseline old = previous.put(key, new Baseline(modelKey, toolHash, List.copyOf(stableHashes)));
        String digest = hash(toolHash + String.join("", hashes));
        if (old == null) return new RequestReport.Prefix(profile.cacheMode(), digest, 0, "initial");
        if (!old.getModel().equals(modelKey)) {
            return new RequestReport.Prefix(profile.cacheMode(), digest, 0, "model_changed");
        }
        if (!old.getTools().equals(toolHash)) {
            return new RequestReport.Prefix(profile.cacheMode(), digest, 0, "tools_changed");
        }
        int common = commonPrefixLength(stableHashes, old.getMessages());
        String reason = common == old.getMessages().size()
                ? "append_only"
                : common == 0 ? "instructions_changed" : "history_changed";
        return new RequestReport.Prefix(profile.cacheMode(), digest, common, reason);
    }

    // 计算两份消息哈希列表的公共前缀条数
    private static int commonPrefixLength(List<String> current, List<String> prior) {
        int common = 0;
        while (common < current.size() && common < prior.size() && current.get(common).equals(prior.get(common))) {
            common++;
        }
        return common;
    }

    // 识别挂在消息列表尾部的瞬态上下文或模型切换提示，排除出稳定前缀对比
    private static boolean isTrailingEphemeral(Message message) {
        if (message.isEphemeralRuntimeContext()) {
            return true;
        }
        return "user".equals(message.role()) && message.content() != null
                && message.content().stripLeading().startsWith(Message.MODEL_SWITCH_MARKER);
    }

    public static String hash(String value) {
        return Sha256.hex(value);
    }

    private static long elapsed(long start) {
        return Math.max(0, (System.nanoTime() - start) / 1_000_000);
    }
}
