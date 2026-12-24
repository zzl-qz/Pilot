package com.pilot.server.config;

import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.ConstructorBinding;

import com.pilot.core.config.EngineConfig;
import com.pilot.core.lint.LintGate;
import com.pilot.core.lint.ProcessLintRunner;
import com.pilot.core.permission.PermissionMode;
import com.pilot.core.tool.CoreToolExposure;
import com.pilot.kit.util.Checks;

import lombok.extern.slf4j.Slf4j;

/**
 * Agent 运行配置：控制工作区边界、权限模式、步数与预算熔断、收尾门禁、仓库快照档位与网络重连上限。
 */
@Slf4j
@ConfigurationProperties(prefix = "pilot.agent")
public record AgentProperties(String workspace, PermissionMode permissionMode, int maxSteps, Integer repeatRemindAt,
    Integer repeatAbortAt, int approvalTimeoutSeconds, int runThreads, Integer contextMaxChars,
    Boolean completionChecks, Boolean goalModeEnabled, Integer directMaxRequests, Long directMaxInputTokens,
    Long directMaxOutputTokens, Long directMaxActiveMillis, Long goalMaxInputTokens, Long goalMaxOutputTokens,
    Long goalMaxActiveMillis, Boolean lintGateEnabled, String lintOnFailure, Boolean preflightLocalizationEnabled,
    String repositoryBrief, Boolean selfReviewEnabled, Boolean independentReviewEnabled, Boolean shallowLintEnabled,
    Boolean adversarialReviewEnabled, Integer networkAutoReconnectAttempts) {

    private static final Set<String> REPOSITORY_BRIEF_MODES = Set.of("full", "brief", "off"); // 允许的仓库快照档位
    private static final int DEFAULT_MAX_STEPS = 1_000; // 单次运行默认最大模型调用轮数
    private static final int DEFAULT_DIRECT_MAX_REQUESTS = 500; // 普通任务默认请求收敛上限（对齐 OpenHands）
    private static final long DEFAULT_MAX_INPUT_TOKENS = 50_000_000L; // 默认累计输入 Token 高位熔断阈值
    private static final long DEFAULT_MAX_OUTPUT_TOKENS = 2_000_000L; // 默认累计输出 Token 高位熔断阈值
    private static final long DEFAULT_MAX_ACTIVE_MILLIS = 8 * 60 * 60_000L; // 默认模型活跃时长高位熔断阈值（8 小时）

    public static final int DEFAULT_NETWORK_AUTO_RECONNECT_ATTEMPTS = 5; // 网络临时断连默认自动重连次数
    public static final int HARD_MAX_NETWORK_AUTO_RECONNECT_ATTEMPTS = 10; // 网络自动重连硬上限，防误配置死循环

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

    /** 显式指定仓库快照档位的兼容构造，其余字段沿用默认值 */
    public AgentProperties(String workspace, PermissionMode mode, int steps, Integer remind, Integer abort, int timeout,
        int threads, Integer chars, Boolean checks, Boolean goals, Integer directMaxRequests, Long directMaxInputTokens,
        Long directMaxOutputTokens, Long directMaxActiveMillis, Long goalMaxInputTokens, Long goalMaxOutputTokens,
        Long goalMaxActiveMillis, Boolean lintGateEnabled, String lintOnFailure, String repositoryBrief) {
        this(workspace, mode, steps, remind, abort, timeout, threads, chars, checks, goals, directMaxRequests,
            directMaxInputTokens, directMaxOutputTokens, directMaxActiveMillis, goalMaxInputTokens, goalMaxOutputTokens,
            goalMaxActiveMillis, lintGateEnabled, lintOnFailure, null, repositoryBrief, null, null, null, null, null);
    }

    /** 保留 21 参兼容构造，高摩擦审查门禁默认关闭 */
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

    /** 保留 24 参兼容构造，异步对抗复核与重连上限沿用默认值 */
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

    /** 保留 25 参兼容构造，网络自动重连上限沿用默认有界配置 */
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

    @ConstructorBinding
    public AgentProperties {
        // 规范化工作区路径、权限与基础并发/步数边界
        workspace = workspace == null || workspace.isBlank() ? Path.of("").toAbsolutePath().normalize().toString()
            : Path.of(workspace).toAbsolutePath().normalize().toString();
        permissionMode = permissionMode == null ? PermissionMode.AUTO : permissionMode;
        maxSteps = maxSteps < 1 ? DEFAULT_MAX_STEPS : maxSteps;

        // 提醒档必须早于中断档：配反时启动即报错，不静默修正
        int abort = repeatAbortAt == null || repeatAbortAt < 1 ? 5 : repeatAbortAt;
        int remind = repeatRemindAt == null ? 3 : repeatRemindAt;
        Checks.isTrue(remind >= 0 && (remind == 0 || remind < abort),
            "pilot.agent.repeat-remind-at 必须为 0（关闭提醒）或小于 repeat-abort-at（当前 " + abort + "）");
        repeatRemindAt = remind;
        repeatAbortAt = abort;

        approvalTimeoutSeconds = approvalTimeoutSeconds < 1 ? 300 : approvalTimeoutSeconds;
        runThreads = runThreads < 1 ? 4 : Math.min(runThreads, 16);
        contextMaxChars =
            contextMaxChars == null || contextMaxChars < 20_000 ? 400_000 : Math.min(contextMaxChars, 2_000_000);

        // 通用收尾检查门默认关闭；Goal 独立核验与显式 Stop 钩子始终生效
        if (completionChecks == null) {
            completionChecks = systemFlagTrue("pilot.agent.completion-checks");
        }

        // 收敛普通任务与 Goal 模式的高位事故熔断阈值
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

        // 解析规范检查、预定位与高摩擦审查门禁开关（默认按需回落系统属性）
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

        // 网络自动重连收敛到 [0, 10]
        int reconnect = networkAutoReconnectAttempts != null ? networkAutoReconnectAttempts
            : firstIntegerProperty(DEFAULT_NETWORK_AUTO_RECONNECT_ATTEMPTS,
                "pilot.agent.network-auto-reconnect-attempts", "pilot.retry.network-auto-reconnect-attempts");
        networkAutoReconnectAttempts = Math.max(0, Math.min(reconnect, HARD_MAX_NETWORK_AUTO_RECONNECT_ATTEMPTS));

        // 仓库快照档位严格校验，默认 brief，写错直接启动失败
        repositoryBrief = repositoryBrief == null || repositoryBrief.isBlank() ? "brief"
            : repositoryBrief.strip().toLowerCase(Locale.ROOT);
        Checks.isTrue(REPOSITORY_BRIEF_MODES.contains(repositoryBrief),
            "pilot.agent.repository-brief 只能是 full、brief 或 off（当前 " + repositoryBrief + "）");
    }

    /** 是否启用 Goal 模式（未显式关闭时默认开启） */
    public boolean goalModeEnabledValue() {
        return !Boolean.FALSE.equals(goalModeEnabled);
    }

    /** 仓库快照是否注入；off 时首条运行也不附带快照 */
    public boolean repositoryBriefEnabled() {
        return !"off".equals(repositoryBrief);
    }

    /** full 档位带目录树；brief 档位仅保留分支、脏文件数与构建/lint 概要 */
    public boolean repositoryBriefDetailed() {
        return "full".equals(repositoryBrief);
    }

    /** 确定性 Pre-flight 候选目标预定位是否开启（默认开启） */
    public boolean preflightLocalizationEnabledValue() {
        return !Boolean.FALSE.equals(preflightLocalizationEnabled);
    }

    /** 收尾 lint 门禁是否开启（默认关闭） */
    public boolean lintGateEnabledValue() {
        return Boolean.TRUE.equals(lintGateEnabled);
    }

    /** 按当前开关与失败策略构造本次运行的规范检查门禁 */
    public LintGate lintGate() {
        return lintGate(lintGateEnabledValue());
    }

    /** 按显式启用状态与失败策略构造规范检查门禁，供运行时开关复用 */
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

    /** 收尾前强制模型自审开关（默认关闭） */
    public boolean selfReviewEnabledValue() {
        return Boolean.TRUE.equals(selfReviewEnabled);
    }

    /** 同步阻塞式独立代码精简审查开关（默认关闭） */
    public boolean independentReviewEnabledValue() {
        return Boolean.TRUE.equals(independentReviewEnabled);
    }

    /** 无仓库 lint 时的内置浅层启发式检查开关（默认关闭） */
    public boolean shallowLintEnabledValue() {
        return Boolean.TRUE.equals(shallowLintEnabled);
    }

    /** 异步对抗复核开关（默认关闭） */
    public boolean adversarialReviewEnabledValue() {
        return Boolean.TRUE.equals(adversarialReviewEnabled);
    }

    /** 通用收尾检查门开关（默认关闭；Goal 核验与 Stop 钩子不受影响） */
    public boolean completionChecksEnabled() {
        return Boolean.TRUE.equals(completionChecks);
    }

    /** 桥接当前服务端运行配置为无 Spring 耦合的不可变内核配置快照 */
    public EngineConfig toEngineConfig() {
        // approvalTimeoutSeconds 是人工审批等待时长，不能混用为模型请求超时，沿用内核默认模型超时
        EngineConfig defaults = EngineConfig.loadFromSources(System.getProperties(), System.getenv());
        return new EngineConfig(maxSteps, contextMaxChars, defaults.modelRequestTimeout(),
            defaults.isOutputLimitEnabled(), defaults.isSandboxEnabled());
    }

    /** 返回网络临时断连的自动重连上限（默认 5，严格收敛在 [0, 10]） */
    public int networkAutoReconnectAttemptsValue() {
        return networkAutoReconnectAttempts;
    }

    /** 解析主会话规范编辑工具模式（优先系统属性，其次环境变量，默认 auto） */
    public String editToolMode() {
        String raw = readPropertyOrEnv(CoreToolExposure.EDIT_MODE_PROPERTY, CoreToolExposure.EDIT_MODE_ENV);
        String effective = raw.isEmpty() ? "auto" : raw;
        CoreToolExposure.resolveEditMode(null, effective);
        return effective;
    }

    /** 解析独立对抗代码审阅专用模型或预设名（未配置时返回空串） */
    public String reviewModel() {
        return readPropertyOrEnv("pilot.agent.review-model", "PILOT_AGENT_REVIEW_MODEL");
    }

    /** 解析受控外部只读参考目录列表（以分号、逗号或换行分隔以兼容 Windows 盘符路径） */
    public List<Path> readOnlyRootPaths() {
        String raw = readPropertyOrEnv("pilot.agent.read-only-roots", "PILOT_AGENT_READ_ONLY_ROOTS");
        if (raw.isEmpty()) {
            return List.of();
        }
        List<Path> parsed = new ArrayList<>();
        // 分隔符里别加冒号，否则 Windows 的盘符会和后面的路径分开。
        for (String entry : raw.split("[;,\\r\\n]+")) {
            String trimmed = entry.strip();
            if (trimmed.isEmpty()) {
                continue;
            }
            try {
                // 逐项解析，一个路径写错时仍让其余目录生效。
                parsed.add(Path.of(trimmed));
            } catch (InvalidPathException pathError) {
                log.warn("忽略非法只读参考目录配置项 ({}): {}", trimmed, pathError.getMessage());
            }
        }
        return List.copyOf(parsed);
    }

    private static String readPropertyOrEnv(String propertyKey, String envKey) {
        String raw = System.getProperty(propertyKey, "").strip();
        if (!raw.isEmpty()) {
            return raw;
        }
        String env = System.getenv(envKey);
        return env == null ? "" : env.strip();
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
