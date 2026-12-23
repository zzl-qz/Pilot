package com.pilot.core.config;

import com.pilot.kit.util.Checks;
import com.pilot.kit.util.Copies;
import lombok.EqualsAndHashCode;
import lombok.Getter;

import java.time.Duration;
import java.util.Map;
import java.util.Properties;

/**
 * 不可变内核配置快照：在启动边界统一解析环境变量与系统属性，避免业务代码直接耦合全局静态状态
 */
@Getter
@EqualsAndHashCode
public class EngineConfig {

    public static final int DEFAULT_MAX_STEPS = 120;
    public static final int DEFAULT_CONTEXT_CHAR_LIMIT = 120_000;
    public static final Duration DEFAULT_MODEL_TIMEOUT = Duration.ofSeconds(90);

    private final int maxSteps; // 单次运行最大步数
    private final int contextCharLimit; // 上下文字符预算上限
    private final Duration modelRequestTimeout; // 单次模型请求超时
    private final boolean outputLimitEnabled; // 是否启用输出长度上限
    private final boolean sandboxEnabled; // 是否启用命令沙箱

    public EngineConfig(int maxSteps, int contextCharLimit, Duration modelRequestTimeout,
                        boolean isOutputLimitEnabled, boolean isSandboxEnabled) {
        requirePositive("maxSteps", maxSteps, 1);
        requirePositive("contextCharLimit", contextCharLimit, 1_000);
        Checks.isTrue(modelRequestTimeout != null && !modelRequestTimeout.isNegative() && !modelRequestTimeout.isZero(),
                "Invalid modelRequestTimeout \"%s\": expected positive Duration".formatted(modelRequestTimeout));

        this.maxSteps = maxSteps;
        this.contextCharLimit = contextCharLimit;
        this.modelRequestTimeout = modelRequestTimeout;
        this.outputLimitEnabled = isOutputLimitEnabled;
        this.sandboxEnabled = isSandboxEnabled;
    }

    /**
     * 返回默认内核配置，适用于零外部依赖的单元测试与本地默认运行
     */
    public static EngineConfig createDefaults() {
        return new EngineConfig(DEFAULT_MAX_STEPS, DEFAULT_CONTEXT_CHAR_LIMIT, DEFAULT_MODEL_TIMEOUT, true, true);
    }

    /**
     * 从显式传入的系统属性与环境变量映射构建配置（便于测试注入，不隐式读全局环境）
     */
    public static EngineConfig loadFromSources(Properties properties, Map<String, String> environment) {
        int steps = parsePositiveInt("maxSteps",
                readOption(properties, environment, "pilot.engine.max-steps", "PILOT_ENGINE_MAX_STEPS"),
                DEFAULT_MAX_STEPS);
        int chars = parsePositiveInt("contextCharLimit",
                readOption(properties, environment, "pilot.engine.context-limit", "PILOT_ENGINE_CONTEXT_LIMIT"),
                DEFAULT_CONTEXT_CHAR_LIMIT);
        int timeoutSeconds = parsePositiveInt("modelRequestTimeoutSeconds",
                readOption(properties, environment, "pilot.model.timeout-seconds", "PILOT_MODEL_TIMEOUT_SECONDS"),
                (int) DEFAULT_MODEL_TIMEOUT.toSeconds());
        boolean isOutputLimit = parseBooleanFlag(readOption(properties, environment,
                "pilot.model.chat-send-output-limit", "PILOT_MODEL_CHAT_SEND_OUTPUT_LIMIT"), true);
        boolean isSandbox = parseBooleanFlag(
                readOption(properties, environment, "pilot.sandbox.enabled", "PILOT_SANDBOX_ENABLED"), true);
        return new EngineConfig(steps, chars, Duration.ofSeconds(timeoutSeconds), isOutputLimit, isSandbox);
    }

    public int maxSteps() {
        return maxSteps;
    }

    public int contextCharLimit() {
        return contextCharLimit;
    }

    public Duration modelRequestTimeout() {
        return modelRequestTimeout;
    }

    private static void requirePositive(String fieldName, int value, int minimum) {
        Checks.isTrue(value >= minimum, "Invalid %s \"%d\": expected integer >= %d".formatted(fieldName, value, minimum));
    }

    private static String readOption(Properties properties, Map<String, String> environment, String propertyKey,
                                     String environmentKey) {
        String propertyValue = properties == null ? null : properties.getProperty(propertyKey);
        String envValue = environment == null ? null : environment.get(environmentKey);
        String selected = Copies.firstNonBlank(propertyValue, envValue);
        return selected.isEmpty() ? null : selected;
    }

    private static int parsePositiveInt(String fieldName, String rawValue, int fallback) {
        if (rawValue == null) {
            return fallback;
        }
        try {
            int parsed = Integer.parseInt(rawValue);
            requirePositive(fieldName, parsed, 1);
            return parsed;
        } catch (NumberFormatException parseError) {
            throw new IllegalArgumentException(
                    "Invalid %s \"%s\": expected positive integer".formatted(fieldName, rawValue), parseError);
        }
    }

    private static boolean parseBooleanFlag(String rawValue, boolean fallback) {
        if (rawValue == null) {
            return fallback;
        }
        if ("true".equalsIgnoreCase(rawValue)) {
            return true;
        }
        Checks.isTrue("false".equalsIgnoreCase(rawValue),
                "Invalid boolean flag \"%s\": expected \"true\" or \"false\"".formatted(rawValue));
        return false;
    }
}
