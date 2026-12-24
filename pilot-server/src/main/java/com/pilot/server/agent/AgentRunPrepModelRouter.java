package com.pilot.server.agent;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;

import com.pilot.core.event.ModelPhaseChanged;
import com.pilot.core.model.MeteredModelClient;
import com.pilot.core.model.ModelClient;
import com.pilot.core.model.NativeCapability;
import com.pilot.core.model.PhaseRoutingModelClient;
import com.pilot.core.model.RequestReport;
import com.pilot.server.agent.AgentRunPreparation.MainModelRouting;
import com.pilot.server.agent.AgentRunPreparation.PreparedRun;
import com.pilot.server.config.AgentProperties;
import com.pilot.server.model.ModelClientProvider;
import com.pilot.server.model.ModelSettings;

/**
 * 主任务、审查和子任务可以选不同的模型。这里决定用哪一个，并把每次调用的用量记回本轮。
 */
class AgentRunPrepModelRouter {

    private final AgentProperties properties; // 全局代理模型默认配置

    AgentRunPrepModelRouter(AgentProperties properties) {
        this.properties = properties;
    }

    /** 先选本轮主模型，再把每次请求的用量记到对应会话和运行上。 */
    ModelClient meteredMainClient(PreparedRun prepared, ModelClient delegate, String sessionId, String runId,
        Consumer<RequestReport> reports, MainModelRouting routing, Supplier<Set<NativeCapability>> nativePolicy) {
        MainModelRouting effective = routing == null ? MainModelRouting.EMPTY : routing;
        ModelSettings modelSettings = effective.modelSettings();
        String modelProfileOverride = effective.modelProfileOverride();
        Consumer<ModelPhaseChanged> phaseListener = effective.phaseListener();
        if (!(delegate instanceof ModelClientProvider provider)) {
            return new MeteredModelClient(delegate, sessionId, "main", prepared.promptSources(), reports)
                .withRunContext(sessionId, runId).withNativeToolPolicy(nativePolicy);
        }
        // 用户这次点名的模型优先，不能再按全局设置切走。
        if (modelProfileOverride != null && !modelProfileOverride.isBlank()) {
            return new MeteredModelClient(provider.forRunModel(modelProfileOverride),
                sessionId + ":profile:" + modelProfileOverride.strip(), "main", prepared.promptSources(), reports)
                .withRunContext(sessionId, runId).withNativeToolPolicy(nativePolicy);
        }
        // 没指定模型时，先试按阶段选择，没配才用默认模型。
        ModelClient routed = modelSettings == null ? null
            : resolveSettingsRoutedClient(prepared, provider, modelSettings, sessionId, runId, reports, phaseListener,
                effective.routerSink(), nativePolicy);
        if (routed != null) return routed;
        return new MeteredModelClient(provider.forRun(), sessionId, "main", prepared.promptSources(), reports)
            .withRunContext(sessionId, runId).withNativeToolPolicy(nativePolicy);
    }

    /** 只做计划时直接用规划模型。普通执行才需要在规划、执行和审查之间切换。 */
    private ModelClient resolveSettingsRoutedClient(PreparedRun prepared, ModelClientProvider provider,
        ModelSettings modelSettings, String sessionId, String runId, Consumer<RequestReport> reports,
        Consumer<ModelPhaseChanged> phaseListener, Consumer<PhaseRoutingModelClient> routerSink,
        Supplier<Set<NativeCapability>> nativePolicy) {
        ModelSettings.Snapshot snap = modelSettings.snapshot();
        if (prepared.planMode() && !snap.planningModel().isBlank()) {
            return new MeteredModelClient(provider.forRunModel(snap.planningModel()), sessionId + ":planning",
                "planning", prepared.promptSources(), reports).withRunContext(sessionId, runId)
                .withNativeToolPolicy(nativePolicy);
        }
        if (prepared.review().active() || prepared.planMode() || !snap.hasDualModelRouting()) {
            return null;
        }
        ModelClient planner = provider.forRunModel(snap.effectivePlanningModel());
        ModelClient executor = provider.forRunModel(snap.effectiveExecutionModel());
        String configuredReview = resolveConfiguredReviewModel(modelSettings);
        ModelClient reviewClient = configuredReview.isEmpty() ? null : provider.forRunModel(configuredReview);
        PhaseRoutingModelClient router = new PhaseRoutingModelClient(planner, executor, reviewClient);
        // 把阶段变化和实际选中的模型一起发给前端。
        if (phaseListener != null) {
            router.withTransitionListener(transition -> {
                String activeModel = router.profile() != null ? router.profile().model() : "";
                phaseListener.accept(new ModelPhaseChanged(transition.from().name(), transition.to().name(),
                    activeModel, transition.reason()));
            });
        }
        if (routerSink != null) {
            routerSink.accept(router);
        }
        // 外层统一包一层 MeteredModelClient：保证 target instanceof PhaseRoutingModelClient 生效，
        // 从而恢复 REPLAN 阶段遥测，且跨阶段切模型时共享同一 previousModel 触发 MODEL_SWITCH_MARKER。
        return new MeteredModelClient(router, sessionId, "main", prepared.promptSources(), reports)
            .withRunContext(sessionId, runId).withNativeToolPolicy(nativePolicy);
    }

    /** 审查优先用单独配置的模型，没配时尽量换一个模型看这份改动。 */
    ModelClient meteredReviewClient(ModelClient configuredDelegate, ModelClient executionClient,
        ModelSettings modelSettings, String sessionId, String runId, Consumer<RequestReport> reports) {
        String configuredReview = resolveConfiguredReviewModel(modelSettings);
        if (!configuredReview.isEmpty() && configuredDelegate instanceof ModelClientProvider provider) {
            return new MeteredModelClient(provider.forRunModel(configuredReview),
                sessionId + ":code-review:" + configuredReview, "code-review", List.of(), reports)
                .withRunContext(sessionId, runId);
        }
        // 先问本轮已经选好的模型组合，里面可能就有审查模型。
        ModelClient phaseReview = resolvePhaseReviewClient(executionClient, sessionId, runId, reports);
        if (phaseReview != null) return phaseReview;
        if (!(configuredDelegate instanceof ModelClientProvider provider) || executionClient == null) {
            return executionClient;
        }
        // 再找其他提供方，实在找不到就沿用执行模型。
        var crossProvider = provider.heterogeneousFallbackFor(executionClient.profile());
        if (crossProvider.isEmpty()) return executionClient;
        return new MeteredModelClient(crossProvider.get(), sessionId + ":code-review:fallback", "code-review",
            List.of(), reports).withRunContext(sessionId, runId);
    }

    /** 单独指定的审查模型可以和执行模型相同，自动挑选时才要求有差异。 */
    private ModelClient resolvePhaseReviewClient(ModelClient executionClient, String sessionId, String runId,
        Consumer<RequestReport> reports) {
        PhaseRoutingModelClient router = PhaseRoutingModelClient.unwrap(executionClient);
        if (router == null) return null;
        ModelClient selected = router.selectReviewClient(executionClient);
        if (selected == null) return null;
        boolean eligible = router.reviewClient() == selected
            || PhaseRoutingModelClient.isHeterogeneous(executionClient.profile(), selected.profile());
        if (!eligible) return null;
        return new MeteredModelClient(selected, sessionId + ":code-review:phase", "code-review", List.of(), reports)
            .withRunContext(sessionId, runId);
    }

    /** 同一轮里几个子任务选中同一个模型时，共用一份带用量统计的客户端。 */
    static Function<String, ModelClient> meteredChildRoute(ModelClient configured, String sessionId, String runId,
        Consumer<RequestReport> reports, Supplier<Set<NativeCapability>> nativePolicy) {
        if (!(configured instanceof ModelClientProvider provider)) {
            return null;
        }
        Map<String, ModelClient> routed = new ConcurrentHashMap<>();
        return model -> routed.computeIfAbsent(model.strip(),
            name -> new MeteredModelClient(provider.forRunModel(name), sessionId + ":subagent:" + name, "subagent",
                List.of(), reports).withRunContext(sessionId, runId).withNativeToolPolicy(nativePolicy));
    }

    /** 先看用户在设置页选了什么，留空再看启动配置。 */
    private String resolveConfiguredReviewModel(ModelSettings modelSettings) {
        String configured = modelSettings == null ? null : modelSettings.reviewModel();
        if (configured != null && !configured.isBlank()) return configured.strip();
        return properties == null ? "" : properties.reviewModel();
    }
}
