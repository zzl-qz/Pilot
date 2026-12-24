package com.pilot.core.model;

import com.pilot.kit.util.Checks;

import java.net.URI;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicReference;

/**
 * 模型容量与输入限制：仅已核验的官方端点与型号采用厂商窗口上限，字符上限仍由上下文策略管理
 */
public record ModelCapacity(long contextTokens, long inputTokens, int outputTokens, long marginTokens, int imageTokens,
        Limits limits) {

    // DeepSeek 的 models 接口提供精确计数；GLM 文档仅列 1M/200K/128K，按十进制保守取值
    public enum Limits {
        CUSTOM(0, 0, Integer.MAX_VALUE),
        DEEPSEEK_FLASH(1_048_576, 393_216, 600),
        DEEPSEEK_PRO(1_048_576, 393_216, 0),
        GLM_47(200_000, 128_000, 0),
        GLM_52_53(1_000_000, 128_000, 0),
        GLM_54(1_000_000, 128_000, Integer.MAX_VALUE);

        private final long context; // 官方上下文窗口上限
        private final int output; // 官方单次输出上限
        final int maxImages; // 单次请求允许的最大图片数

        Limits(long context, int output, int maxImages) {
            this.context = context;
            this.output = output;
            this.maxImages = maxImages;
        }

        // 判断官方端点型号在带工具或多轮下是否需要保留历史思考
        boolean preservesThinking(boolean tools) {
            return switch (this) {
                case DEEPSEEK_FLASH, DEEPSEEK_PRO -> tools;
                case GLM_47, GLM_52_53, GLM_54 -> true;
                case CUSTOM -> false;
            };
        }
    }

    private static final AtomicReference<ModelCapacity> ACTIVE = new AtomicReference<>();

    public ModelCapacity(long contextTokens, long inputTokens, int outputTokens, long marginTokens, int imageTokens) {
        this(contextTokens, inputTokens, outputTokens, marginTokens, imageTokens, Limits.CUSTOM);
    }

    // 校验窗口、输出预留与安全余量的几何关系，保证输入预算一定为正
    public ModelCapacity {
        limits = limits == null ? Limits.CUSTOM : limits;
        Checks.isTrue(contextTokens >= 1 && inputTokens >= 1 && outputTokens >= 1 && marginTokens >= 0
                && imageTokens >= 1 && outputTokens < contextTokens && marginTokens < contextTokens - outputTokens,
                "模型容量配置无效：窗口必须大于输出预留与安全余量之和");
    }

    public long inputBudget() {
        return Math.min(inputTokens, contextTokens - outputTokens - marginTokens);
    }

    /**
     * 按端点与型号解析容量：保留用户或进程缩小的预算，官方输出上限只用于夹取配置，不自动增大输出预留
     */
    public static ModelCapacity forEndpoint(String endpoint, String model, Long contextTokens, Integer outputTokens) {
        Limits limits = limitsFor(endpoint, model);
        if (limits == Limits.CUSTOM) {
            return of(contextTokens, outputTokens);
        }

        // 用官方上限向下夹取用户或环境变量配置，绝不偷偷把用户设小的预算调大
        long context = Math.min(limits.context,
                contextTokens == null || contextTokens < 1 ? value("context-tokens", limits.context) : contextTokens);
        long input = Math.min(context, value("input-tokens", context));
        int output = (int) Math.min(limits.output,
                outputTokens == null || outputTokens < 1 ? value("output-tokens", 16_000) : outputTokens);
        ModelCapacity configured = of(context, input, output);
        int image = limits == Limits.DEEPSEEK_FLASH
                ? Math.toIntExact(value("image-tokens", 1024))
                : configured.imageTokens();
        return new ModelCapacity(context, input, configured.outputTokens(), configured.marginTokens(), image, limits);
    }

    /**
     * 按本次模型配置组装容量：空字段回落进程默认值，输出预留过大时夹到窗口可容纳范围
     */
    public static ModelCapacity of(Long contextTokens, Integer outputTokens) {
        return of(contextTokens, contextTokens, outputTokens);
    }

    // 组装指定窗口与输出预留的容量对象：输出最多不超过总窗口一半，余量自动夹取不越界
    public static ModelCapacity of(Long contextTokens, Long inputTokens, Integer outputTokens) {
        ModelCapacity defaults = configured();
        long context = contextTokens == null || contextTokens < 1 ? defaults.contextTokens() : contextTokens;
        long input = inputTokens == null || inputTokens < 1 ? defaults.inputTokens() : inputTokens;
        int output = outputTokens == null || outputTokens < 1 ? defaults.outputTokens() : outputTokens;
        int cappedOutput = (int) Math.min(output, Math.max(1, context / 2));
        long margin = Math.min(defaults.marginTokens(), Math.max(0, context - cappedOutput - 1));
        return new ModelCapacity(context, input, cappedOutput, margin, defaults.imageTokens());
    }

    /**
     * 当前激活的模型容量快照；未显式激活时回落进程默认配置
     */
    public static ModelCapacity active() {
        ModelCapacity value = ACTIVE.get();
        return value == null ? configured() : value;
    }

    public static void activate(ModelCapacity capacity) {
        ACTIVE.set(capacity);
    }

    // 从系统属性/环境变量加载进程级默认容量（默认 128K 窗口、16K 输出、8K 安全余量）
    public static ModelCapacity configured() {
        return new ModelCapacity(value("context-tokens", 128000), value("input-tokens", 128000),
                Math.toIntExact(value("output-tokens", 16000)), value("margin-tokens", 8000),
                Math.toIntExact(value("image-tokens", 2048)));
    }

    // 严格校验是否为标准 443 端口且不带 userinfo 的 HTTPS 地址，非标准地址一律不当官方端点
    private static URI standardHttpsEndpoint(String endpoint) {
        if (endpoint == null) {
            return null;
        }
        URI uri;
        try {
            uri = URI.create(endpoint.strip());
        } catch (IllegalArgumentException ignored) {
            return null;
        }

        // 只放行标准 https://host(:443)/path，拒绝明文 http、非标端口和带账号信息的 URL
        if (!"https".equalsIgnoreCase(uri.getScheme()) || uri.getHost() == null || uri.getRawUserInfo() != null
                || (uri.getPort() != -1 && uri.getPort() != 443)) {
            return null;
        }
        return uri;
    }

    // 仅当域名、路径和型号同时命中已核验官方组合时才启用官方硬限制，防中转网关误用大窗口
    private static Limits limitsFor(String endpoint, String model) {
        URI uri = standardHttpsEndpoint(endpoint);
        if (uri == null || model == null) {
            return Limits.CUSTOM;
        }
        String path = uri.getRawPath().replaceFirst("/$", "");
        String name = model.strip().toLowerCase(Locale.ROOT);

        // 1. DeepSeek 官方端点：Pro 纯文本（0 图），Flash 最多 600 图
        if (ModelProfile.HOST_DEEPSEEK.equalsIgnoreCase(uri.getHost()) && DeepSeekParameters.preserved(name)
                && (path.matches("(?:/v1|/beta)?(?:/chat/completions|/responses)?")
                        || path.matches("/anthropic(?:/v1)?(?:/messages)?"))) {
            return "deepseek-v4-pro".equals(name) ? Limits.DEEPSEEK_PRO : Limits.DEEPSEEK_FLASH;
        }

        // 2. 智谱 GLM 官方端点：按代际匹配 200K / 1M 窗口与视觉能力
        if (ModelProfile.glmHost(uri) && (path.matches("/api/(?:coding/)?paas/v4(?:/chat/completions)?")
                || path.matches("/api/anthropic(?:/v1)?(?:/messages)?") || path.matches("/api/v1(?:/responses)?"))) {
            return switch (name) {
                case "glm-4.7", "glm-4.7-flash", "glm-4.7-flashx" -> Limits.GLM_47;
                case "glm-5.2", "glm-5.3" -> Limits.GLM_52_53;
                case "glm-5.4" -> Limits.GLM_54;
                default -> Limits.CUSTOM;
            };
        }
        return Limits.CUSTOM;
    }

    // 按“JVM 系统属性 > 环境变量 > 默认值”读取数值配置
    private static long value(String key, long fallback) {
        String property = System.getProperty("pilot.model." + key);
        String text = property == null
                ? System.getenv("PILOT_MODEL_" + key.toUpperCase(Locale.ROOT).replace('-', '_'))
                : property;
        return text == null || text.isBlank() ? fallback : Long.parseLong(text);
    }
}
