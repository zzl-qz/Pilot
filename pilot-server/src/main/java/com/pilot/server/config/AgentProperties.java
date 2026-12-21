package com.pilot.server.config;

import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.properties.ConfigurationProperties;

import com.pilot.core.config.EngineConfig;
import com.pilot.core.lint.LintGate;
import com.pilot.core.lint.ProcessLintRunner;
import com.pilot.core.permission.PermissionMode;
import com.pilot.core.tool.CoreToolExposure;
import com.pilot.kit.util.Checks;

/**
 * Agent 运行配置。
 *
 * @param workspace             工作区根目录，所有工具只能访问其内部
 * @param permissionMode        READ_ONLY / ASK / AUTO_EDIT / AUTO；默认 AUTO
 * @param maxSteps              单次运行最大模型调用轮数
 * @param repeatRemindAt        相同工具调用连续无新结果达到该次数时注入提醒；不填默认 3，配 0 关闭提醒
 * @param repeatAbortAt         相同失败工具调用连续重复达到该次数时硬熔断；不填默认 5
 * @param approvalTimeoutSeconds 审批等待超时（秒），超时按拒绝处理
 * @param runThreads            同时执行的 run 数，单个 run 卡住时不影响其他会话
 * @param contextMaxChars       上下文预算（字符估算）。太小会频繁压缩、丢细节，任务做得浅
 * @param completionChecks      通用收尾检查门，默认关闭（普通对话完成后直接交付，不撤回流式草稿）；Goal 独立核验与 Stop 钩子始终生效，可手动开启
 * @param directMaxRequests     单个普通任务的模型请求收敛上限（默认 500，对齐 OpenHands）；继续执行开新一段额度，不用它判断任务是否完成
 * @param directMaxInputTokens  普通执行累计输入的高位事故熔断
 * @param directMaxOutputTokens 普通执行累计输出的高位事故熔断
 * @param directMaxActiveMillis 普通执行模型活跃时间的高位事故熔断
 * @param lintGateEnabled      收尾时是否运行当前仓库的 lint。默认关闭，开启严格收尾门禁或显式设为 true 时启用
 * @param lintOnFailure        规范没过时的处理：retry 先改，次数用尽且测试通过才放行（默认）；pass 直接记录并放行；stop 直接终止
 * @param preflightLocalizationEnabled 是否在每次新用户消息进入循环前执行确定性候选目标预定位；默认开启，设为 false 可做对照
 * @param repositoryBrief      仓库快照档位：brief（默认）只留分支、脏文件数、构建与 lint；full 另带目录树；off 不注入
 */
@ConfigurationProperties(prefix = "pilot.agent")
public record AgentProperties(String workspace, PermissionMode permissionMode, int maxSteps, Integer repeatRemindAt,
    Integer repeatAbortAt, int approvalTimeoutSeconds, int runThreads, Integer contextMaxChars,
    Boolean completionChecks, Boolean goalModeEnabled, Integer directMaxRequests, Long directMaxInputTokens,
    Long directMaxOutputTokens, Long directMaxActiveMillis, Long goalMaxInputTokens, Long goalMaxOutputTokens,
    Long goalMaxActiveMillis, Boolean lintGateEnabled, String lintOnFailure, Boolean preflightLocalizationEnabled,
    String repositoryBrief, Boolean selfReviewEnabled, Boolean independentReviewEnabled, Boolean shallowLintEnabled,
    Boolean adversarialReviewEnabled, Integer networkAutoReconnectAttempts) {
    private static final Logger LOG = LoggerFactory.getLogger(AgentProperties.class);
    private static final Set<String> REPOSITORY_BRIEF_MODES = Set.of("full", "brief", "off");
    private static final int DEFAULT_MAX_STEPS = 1_000;
    /** 单个普通任务的模型请求收敛上限；对齐 OpenHands 的 max_iterations 默认值 500，继续执行会开新一段额度。 */
    private static final int DEFAULT_DIRECT_MAX_REQUESTS = 500;
    private static final long DEFAULT_MAX_INPUT_TOKENS = 50_000_000L;
    private static final long DEFAULT_MAX_OUTPUT_TOKENS = 2_000_000L;
    private static final long DEFAULT_MAX_ACTIVE_MILLIS = 8 * 60 * 60_000L;
    /** 网络临时断连的默认自动重连次数。 */
    public static final int DEFAULT_NETWORK_AUTO_RECONNECT_ATTEMPTS = 5;
    /** 网络自动重连的硬上限，防止误配置引发无限重连循环。 */
    public static final int HARD_MAX_NETWORK_AUTO_RECONNECT_ATTEMPTS = 10;

    public AgentProperties(String workspace, PermissionMode mode, int steps, Integer remind, Integer abort, int timeout,
        int threads, Integer chars, Boolean checks) {
        this(workspace, mode, steps, remind, abort, timeout, threads, chars, checks, false, null, null, null, null,
            null, null, null, null, null, null, null, null, null, null, null, null);
    }

    public AgentProperties(String workspace, PermissionMode mode, int steps, Integer remind, Integer abort, int timeout,
        int threads, Integer chars, Boolean checks, Boolean goals) {
        this(workspace, mode, steps, remind, abort, timeout, threads, chars, checks, goals, null, null, null, null,
            null, null, null, null, null, null, null, null, null, null, null, null);
    }

    public AgentProperties(String workspace, PermissionMode mode, int steps, Integer remind, Integer abort, int timeout,
        int threads, Integer chars, Boolean checks, Boolean goals, Integer directMaxRequests, Long directMaxInputTokens,
        Long directMaxOutputTokens, Long directMaxActiveMillis, Long goalMaxInputTokens, Long goalMaxOutputTokens,
        Long goalMaxActiveMillis, Boolean lintGateEnabled, String lintOnFailure) {
        this(workspace, mode, steps, remind, abort, timeout, threads, chars, checks, goals, directMaxRequests,
            directMaxInputTokens, directMaxOutputTokens, directMaxActiveMillis, goalMaxInputTokens, goalMaxOutputTokens,
            goalMaxActiveMillis, lintGateEnabled, lintOnFailure, null, null, null, null, null, null, null);
    }

    /** 显式指定仓库快照档位的装配入口；其余字段照旧走默认值。 */
    public AgentProperties(String workspace, PermissionMode mode, int steps, Integer remind, Integer abort, int timeout,
        int threads, Integer chars, Boolean checks, Boolean goals, Integer directMaxRequests, Long directMaxInputTokens,
        Long directMaxOutputTokens, Long directMaxActiveMillis, Long goalMaxInputTokens, Long goalMaxOutputTokens,
        Long goalMaxActiveMillis, Boolean lintGateEnabled, String lintOnFailure, String repositoryBrief) {
        this(workspace, mode, steps, remind, abort, timeout, threads, chars, checks, goals, directMaxRequests,
            directMaxInputTokens, directMaxOutputTokens, directMaxActiveMillis, goalMaxInputTokens, goalMaxOutputTokens,
            goalMaxActiveMillis, lintGateEnabled, lintOnFailure, null, repositoryBrief, null, null, null, null, null);
    }

    /** 保留 21 参兼容构造，可选的高摩擦审查门禁默认关闭。 */
    public AgentProperties(String workspace, PermissionMode mode, int steps, Integer remind, Integer abort, int timeout,
        int threads, Integer chars, Boolean checks, Boolean goals, Integer directMaxRequests, Long directMaxInputTokens,
        Long directMaxOutputTokens, Long directMaxActiveMillis, Long goalMaxInputTokens, Long goalMaxOutputTokens,
        Long goalMaxActiveMillis, Boolean lintGateEnabled, String lintOnFailure, Boolean preflightLocalizationEnabled,
        String repositoryBrief) {
        this(workspace, mode, steps, remind, abort, timeout, threads, chars, checks, goals, directMaxRequests,
            directMaxInputTokens, directMaxOutputTokens, directMaxActiveMillis, goalMaxInputTokens, goalMaxOutputTokens,
            goalMaxActiveMillis, lintGateEnabled, lintOnFailure, preflightLocalizationEnabled, repositoryBrief, null,
            null, null, null, null);
    }

    /** 保留 24 参兼容构造，异步对抗性审查默认开启。 */
    public AgentProperties(String workspace, PermissionMode mode, int steps, Integer remind, Integer abort, int timeout,
        int threads, Integer chars, Boolean checks, Boolean goals, Integer directMaxRequests, Long directMaxInputTokens,
        Long directMaxOutputTokens, Long directMaxActiveMillis, Long goalMaxInputTokens, Long goalMaxOutputTokens,
        Long goalMaxActiveMillis, Boolean lintGateEnabled, String lintOnFailure, Boolean preflightLocalizationEnabled,
        String repositoryBrief, Boolean selfReviewEnabled, Boolean independentReviewEnabled,
        Boolean shallowLintEnabled) {
        this(workspace, mode, steps, remind, abort, timeout, threads, chars, checks, goals, directMaxRequests,
            directMaxInputTokens, directMaxOutputTokens, directMaxActiveMillis, goalMaxInputTokens, goalMaxOutputTokens,
            goalMaxActiveMillis, lintGateEnabled, lintOnFailure, preflightLocalizationEnabled, repositoryBrief,
            selfReviewEnabled, independentReviewEnabled, shallowLintEnabled, null, null);
    }

    /** 保留 25 参兼容构造，网络自动重连上限沿用默认有界配置。 */
    public AgentProperties(String workspace, PermissionMode mode, int steps, Integer remind, Integer abort, int timeout,
        int threads, Integer chars, Boolean checks, Boolean goals, Integer directMaxRequests, Long directMaxInputTokens,
        Long directMaxOutputTokens, Long directMaxActiveMillis, Long goalMaxInputTokens, Long goalMaxOutputTokens,
        Long goalMaxActiveMillis, Boolean lintGateEnabled, String lintOnFailure, Boolean preflightLocalizationEnabled,
        String repositoryBrief, Boolean selfReviewEnabled, Boolean independentReviewEnabled, Boolean shallowLintEnabled,
        Boolean adversarialReviewEnabled) {
        this(workspace, mode, steps, remind, abort, timeout, threads, chars, checks, goals, directMaxRequests,
            directMaxInputTokens, directMaxOutputTokens, directMaxActiveMillis, goalMaxInputTokens, goalMaxOutputTokens,
            goalMaxActiveMillis, lintGateEnabled, lintOnFailure, preflightLocalizationEnabled, repositoryBrief,
            selfReviewEnabled, independentReviewEnabled, shallowLintEnabled, adversarialReviewEnabled, null);
    }

    public boolean goalModeEnabledValue() {
        return !Boolean.FALSE.equals(goalModeEnabled);
    }

    @org.springframework.boot.context.properties.bind.ConstructorBinding
    public AgentProperties {
        workspace = workspace == null || workspace.isBlank() ? Path.of("").toAbsolutePath().normalize().toString()
            : Path.of(workspace).toAbsolutePath().normalize().toString();
        // Pilot 默认 AUTO；READ_ONLY、ASK、AUTO_EDIT 可按任务需要配置，工作区边界仍生效。
        permissionMode = permissionMode == null ? PermissionMode.AUTO : permissionMode;
        maxSteps = maxSteps < 1 ? DEFAULT_MAX_STEPS : maxSteps;
        int abort = repeatAbortAt == null || repeatAbortAt < 1 ? 5 : repeatAbortAt;
        // 提醒档必须早于中断档：配反了启动就报错，不静默修正
        int remind = repeatRemindAt == null ? 3 : repeatRemindAt;
        Checks.isTrue(remind >= 0 && (remind == 0 || remind < abort), () -> new IllegalArgumentException(
            "pilot.agent.repeat-remind-at 必须为 0（关闭提醒）或小于 repeat-abort-at（当前 " + abort + "）"));
        repeatRemindAt = remind;
        repeatAbortAt = abort;
        approvalTimeoutSeconds = approvalTimeoutSeconds < 1 ? 300 : approvalTimeoutSeconds;
        runThreads = runThreads < 1 ? 4 : Math.min(runThreads, 16);
        contextMaxChars =
            contextMaxChars == null || contextMaxChars < 20_000 ? 400_000 : Math.min(contextMaxChars, 2_000_000);
        // 通用收尾检查门默认关闭（对齐主流工作台：普通对话直接交付、不撤回流式草稿；编辑时即时内联诊断仍保留）。
        // Goal 独立核验与用户显式配置的 Stop 钩子始终生效，不受此默认开关影响。
        if (completionChecks == null) {
            completionChecks = systemFlagTrue("pilot.agent.completion-checks");
        }
        int directRequests = directMaxRequests == null ? DEFAULT_DIRECT_MAX_REQUESTS : directMaxRequests;
        directMaxRequests = directRequests < 4 ? maxSteps : Math.min(directRequests, maxSteps);
        directMaxInputTokens = directMaxInputTokens == null || directMaxInputTokens < 50_000 ? DEFAULT_MAX_INPUT_TOKENS
            : directMaxInputTokens;
        directMaxOutputTokens = directMaxOutputTokens == null || directMaxOutputTokens < 5_000
            ? DEFAULT_MAX_OUTPUT_TOKENS : directMaxOutputTokens;
        directMaxActiveMillis = directMaxActiveMillis == null || directMaxActiveMillis < 60_000
            ? DEFAULT_MAX_ACTIVE_MILLIS : directMaxActiveMillis;
        goalMaxInputTokens =
            goalMaxInputTokens == null || goalMaxInputTokens < 10_000 ? DEFAULT_MAX_INPUT_TOKENS : goalMaxInputTokens;
        goalMaxOutputTokens = goalMaxOutputTokens == null || goalMaxOutputTokens < 1_000 ? DEFAULT_MAX_OUTPUT_TOKENS
            : goalMaxOutputTokens;
        goalMaxActiveMillis = goalMaxActiveMillis == null || goalMaxActiveMillis < 60_000 ? DEFAULT_MAX_ACTIVE_MILLIS
            : goalMaxActiveMillis;
        // 收尾规范检查门禁默认关闭；开启严格收尾门禁或显式设为 true 时启用。
        if (lintGateEnabled == null) {
            lintGateEnabled = systemFlagTrue("pilot.agent.lint-gate-enabled");
        }
        if (lintOnFailure == null || lintOnFailure.isBlank()) {
            String policy = System.getProperty("pilot.agent.lint-on-failure");
            lintOnFailure = policy == null || policy.isBlank() ? "retry" : policy.strip();
        }
        if (preflightLocalizationEnabled == null) {
            String flag = System.getProperty("pilot.agent.preflight-localization-enabled");
            preflightLocalizationEnabled = flag == null || flag.isBlank() || !"false".equalsIgnoreCase(flag.strip());
        }
        // 高摩擦的收尾自审、同步阻塞独立代码审查、启发式浅检查与对抗复核默认关闭，避免撤回流式草稿或误拦正常改动。
        if (selfReviewEnabled == null) {
            selfReviewEnabled = systemFlagTrue("pilot.agent.self-review-enabled");
        }
        if (independentReviewEnabled == null) {
            independentReviewEnabled = systemFlagTrue("pilot.agent.independent-review-enabled");
        }
        if (shallowLintEnabled == null) {
            shallowLintEnabled = systemFlagTrue("pilot.agent.shallow-lint-enabled");
        }
        if (adversarialReviewEnabled == null) {
            adversarialReviewEnabled = systemFlagTrue("pilot.agent.adversarial-review-enabled");
        }
        int reconnect = networkAutoReconnectAttempts != null ? networkAutoReconnectAttempts
            : firstIntegerProperty(DEFAULT_NETWORK_AUTO_RECONNECT_ATTEMPTS,
                "pilot.agent.network-auto-reconnect-attempts", "pilot.retry.network-auto-reconnect-attempts");
        networkAutoReconnectAttempts = Math.max(0, Math.min(reconnect, HARD_MAX_NETWORK_AUTO_RECONNECT_ATTEMPTS));
        // 仓库快照档位：写错就启动失败，不静默当成 brief 或 full。
        // 默认 brief：目录树模型一条 list_dir 就能拿到更新的，没必要每会话先塞一份。
        repositoryBrief = repositoryBrief == null || repositoryBrief.isBlank() ? "brief"
            : repositoryBrief.strip().toLowerCase(Locale.ROOT);
        String repositoryBriefForMessage = repositoryBrief;
        Checks.isTrue(REPOSITORY_BRIEF_MODES.contains(repositoryBrief), () -> new IllegalArgumentException(
            "pilot.agent.repository-brief 只能是 full、brief 或 off（当前 " + repositoryBriefForMessage + "）"));
    }

    /** 仓库快照是否注入。off 时首条 run 也不带快照。 */
    public boolean repositoryBriefEnabled() {
        return !"off".equals(repositoryBrief);
    }

    /** full 带目录树；brief（默认）只留分支、脏文件数、构建与 lint。 */
    public boolean repositoryBriefDetailed() {
        return "full".equals(repositoryBrief);
    }

    /** 确定性 Pre-flight 候选目标预定位默认开启。 */
    public boolean preflightLocalizationEnabledValue() {
        return !Boolean.FALSE.equals(preflightLocalizationEnabled);
    }

    /** 收尾 lint 默认关闭；开启严格收尾门禁或显式设为 true 时启用。 */
    public boolean lintGateEnabledValue() {
        return Boolean.TRUE.equals(lintGateEnabled);
    }

    /** 按开关和失败策略构造本次运行的规范检查。默认只执行仓库真实 lint，不启用浅层裸数字/滑窗启发式告警。 */
    public LintGate lintGate() {
        return lintGate(lintGateEnabledValue());
    }

    /** 按显式启用状态与失败策略构造规范检查（供运行时严格收尾门禁开关复用）。 */
    public LintGate lintGate(boolean enabled) {
        if (!enabled) {
            return LintGate.disabled();
        }
        LintGate.FailurePolicy policy = LintGate.FailurePolicy.RETRY;
        if ("stop".equalsIgnoreCase(lintOnFailure)) {
            policy = LintGate.FailurePolicy.STOP;
        } else if ("pass".equalsIgnoreCase(lintOnFailure)) {
            policy = LintGate.FailurePolicy.PASS;
        }
        return new LintGate(true, ProcessLintRunner.INSTANCE, policy).withShallowChecks(shallowLintEnabledValue());
    }

    /** 收尾前强制追加一轮模型自审；默认关闭，通过验证的改动可直接交付。 */
    public boolean selfReviewEnabledValue() {
        return Boolean.TRUE.equals(selfReviewEnabled);
    }

    /** 同步阻塞式独立代码精简审查器；默认关闭，避免在收尾阶段静默冻结界面或强迫无关重构。 */
    public boolean independentReviewEnabledValue() {
        return Boolean.TRUE.equals(independentReviewEnabled);
    }

    /** 无仓库 lint 时的内置裸数字/重复字符串与启发式 ReuseScan/SiblingHints；默认关闭。 */
    public boolean shallowLintEnabledValue() {
        return Boolean.TRUE.equals(shallowLintEnabled);
    }

    /** 异步对抗性审查（Devil's Advocate）默认关闭；/boost 或显式开启时，在复杂排查/架构决策下异步质疑逻辑漏洞。 */
    public boolean adversarialReviewEnabledValue() {
        return Boolean.TRUE.equals(adversarialReviewEnabled);
    }

    /** 通用收尾检查门默认关闭；Goal 模式独立核验与 Stop 钩子始终生效。 */
    public boolean completionChecksEnabled() {
        return Boolean.TRUE.equals(completionChecks);
    }

    /**
     * 桥接当前服务端运行配置为不可变 {@link EngineConfig} 快照，供内核模块无 Spring 耦合消费。
     *
     * <p>示例：{@code EngineConfig config = agentProperties.toEngineConfig();}
     */
    public EngineConfig toEngineConfig() {
        // approvalTimeoutSeconds 是人工审批等待时长，不能混用为模型请求超时，沿用内核默认模型超时配置。
        EngineConfig defaults = EngineConfig.loadFromSources(System.getProperties(), System.getenv());
        return new EngineConfig(maxSteps, contextMaxChars, defaults.modelRequestTimeout(),
            defaults.isOutputLimitEnabled(), defaults.isSandboxEnabled());
    }

    /** 网络临时断连的自动重连上限（默认 5，严格收敛在 [0, 10]）。 */
    public int networkAutoReconnectAttemptsValue() {
        return networkAutoReconnectAttempts;
    }

    /**
     * 解析主会话规范编辑工具模式配置（优先系统属性 {@code pilot.agent.edit-tool-mode}，
     * 其次环境变量 {@code PILOT_AGENT_EDIT_TOOL_MODE}，默认 {@code auto}）。
     *
     * <p>示例：{@code String mode = agentProperties.editToolMode();}
     */
    public String editToolMode() {
        String raw = System.getProperty(CoreToolExposure.EDIT_MODE_PROPERTY, "").strip();
        if (raw.isEmpty()) {
            String env = System.getenv(CoreToolExposure.EDIT_MODE_ENV);
            raw = env == null ? "" : env.strip();
        }
        String effective = raw.isEmpty() ? "auto" : raw;
        CoreToolExposure.resolveEditMode(null, effective);
        return effective;
    }

    /**
     * 解析独立对抗代码审阅专用模型或预设名（优先系统属性 {@code pilot.agent.review-model}，
     * 其次环境变量 {@code PILOT_AGENT_REVIEW_MODEL}，未配置时返回空串）。
     *
     * <p>示例：{@code String reviewModel = agentProperties.reviewModel();}
     */
    public String reviewModel() {
        String raw = System.getProperty("pilot.agent.review-model", "").strip();
        if (raw.isEmpty()) {
            String env = System.getenv("PILOT_AGENT_REVIEW_MODEL");
            raw = env == null ? "" : env.strip();
        }
        return raw;
    }

    /**
     * 解析受控的外部只读参考目录清单（优先系统属性 {@code pilot.agent.read-only-roots}，其次环境变量
     * {@code PILOT_AGENT_READ_ONLY_ROOTS}，以分号、逗号或换行分隔以兼容 Windows 盘符路径）。
     *
     * <p>示例：{@code List<Path> referenceDirs = agentProperties.readOnlyRootPaths();}
     */
    public List<Path> readOnlyRootPaths() {
        String raw = System.getProperty("pilot.agent.read-only-roots", "").strip();
        if (raw.isEmpty()) {
            String env = System.getenv("PILOT_AGENT_READ_ONLY_ROOTS");
            raw = env == null ? "" : env.strip();
        }
        if (raw.isEmpty()) {
            return List.of();
        }
        List<Path> parsed = new ArrayList<>();
        for (String entry : raw.split("[;,\\r\\n]+")) {
            String trimmed = entry.strip();
            if (trimmed.isEmpty()) {
                continue;
            }
            try {
                parsed.add(Path.of(trimmed));
            } catch (InvalidPathException pathError) {
                LOG.warn("忽略非法只读参考目录配置项 ({}): {}", trimmed, pathError.getMessage());
            }
        }
        return List.copyOf(parsed);
    }

    private static boolean systemFlagTrue(String key) {
        return "true".equalsIgnoreCase(System.getProperty(key, "").strip());
    }

    private static int firstIntegerProperty(int fallback, String... keys) {
        for (String key : keys) {
            Integer parsed = Integer.getInteger(key);
            if (parsed != null) {
                return parsed;
            }
        }
        return fallback;
    }
}
