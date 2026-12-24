package com.pilot.core.model;

import tools.jackson.databind.JsonNode;

/**
 * 跨协议模型用量解析器：以字段存在性判定是否已观测，prompt_tokens 总量优先，防兼容网关混合字段重复相加
 */
public final class ModelUsageParser {

    private ModelUsageParser() {
    }

    // 解析各厂商格式的 usage 节点：区分精确上报与缺字段，校验缓存命中/未命中自洽性
    public static ModelUsage parse(JsonNode node) {
        if (node == null || node.isNull() || node.isMissingNode()) {
            return null;
        }
        Long readTokens =
                cacheRead(details(node, "prompt_tokens_details", "input_tokens_details", "cached_tokens"), node);
        Long writeTokens =
                cacheWrite(details(node, "prompt_tokens_details", "input_tokens_details", "cache_write_tokens"), node);
        long read = readTokens == null ? 0L : readTokens;
        long write = writeTokens == null ? 0L : writeTokens;
        long input = inputTokens(node, read, write);
        long output = number(node, "completion_tokens")
                ? value(node, "completion_tokens")
                : value(node, "output_tokens");
        long reasoning = value(details(node, "completion_tokens_details", "output_tokens_details", "reasoning_tokens"),
                "reasoning_tokens");
        // 没有总量字段又一字未报：兼容端点会返回全零 usage，等同未报，不能当精确值记账
        if (input == 0 && output == 0 && reasoning == 0 && !reportsTotalInput(node)) {
            return null;
        }
        boolean consistent = !node.has("prompt_cache_miss_tokens")
                || (number(node, "prompt_cache_miss_tokens") && value(node, "prompt_cache_miss_tokens") == input - read);
        return new ModelUsage(input, output, reasoning, read, write, complete(node), readTokens != null && consistent,
                writeTokens != null);
    }

    // 两套命名的同一字段：主字段存在就用主字段，否则退回兼容字段
    private static JsonNode details(JsonNode node, String name, String fallback, String field) {
        JsonNode details = node.path(name);
        return number(details, field) ? details : node.path(fallback);
    }

    // 命中量按权威度取值：details 同名字段、DeepSeek 命中字段、Anthropic 缓存读字段、顶层 cached_tokens；缺失返回 null
    private static Long cacheRead(JsonNode details, JsonNode node) {
        if (number(details, "cached_tokens")) {
            return value(details, "cached_tokens");
        }
        if (number(node, "prompt_cache_hit_tokens")) {
            return value(node, "prompt_cache_hit_tokens");
        }
        if (number(node, "cache_read_input_tokens")) {
            return value(node, "cache_read_input_tokens");
        }
        return number(node, "cached_tokens") ? value(node, "cached_tokens") : null;
    }

    // 写缓存同理：details 优先，其次 Anthropic 的 cache_creation_input_tokens；缺失返回 null
    private static Long cacheWrite(JsonNode details, JsonNode node) {
        if (number(details, "cache_write_tokens")) {
            return value(details, "cache_write_tokens");
        }
        if (number(node, "cache_creation_input_tokens")) {
            return value(node, "cache_creation_input_tokens");
        }
        JsonNode split = node.path("cache_creation");
        return completeWriteSplit(split)
                ? add(value(split, "ephemeral_5m_input_tokens"), value(split, "ephemeral_1h_input_tokens"))
                : null;
    }

    private static boolean completeWriteSplit(JsonNode split) {
        return number(split, "ephemeral_5m_input_tokens") && number(split, "ephemeral_1h_input_tokens");
    }

    // prompt_tokens 是含缓存的总额，优先级最高；只有缺总额时才按协议将缓存量加回 input_tokens
    private static long inputTokens(JsonNode node, long read, long write) {
        if (number(node, "prompt_tokens")) {
            return value(node, "prompt_tokens");
        }
        // DeepSeek 只给命中/未命中两段时，两者之和就是总输入，此时 Anthropic 口径不再叠加
        if (splitInputIsTotal(node)) {
            return add(read, value(node, "prompt_cache_miss_tokens"));
        }
        long input = value(node, "input_tokens");
        return anthropicCachedInput(node) ? add(input, add(read, write)) : input;
    }

    // Anthropic 的 input_tokens 不含缓存读写，缓存量必须加回总量
    private static boolean anthropicCachedInput(JsonNode node) {
        // Responses 的总量已含 details 里的读写，中转同时复制的 Messages 计数不可再次相加
        JsonNode detailed = node.path("input_tokens_details");
        if (number(detailed, "cached_tokens") || number(detailed, "cache_write_tokens")) {
            return false;
        }
        return number(node, "cache_read_input_tokens") || number(node, "cache_creation_input_tokens")
                || completeWriteSplit(node.path("cache_creation"));
    }

    // 判断网关是否按 DeepSeek 拆段口径（hit + miss 且无 input_tokens）上报总输入
    private static boolean splitInputIsTotal(JsonNode node) {
        return !number(node, "input_tokens") && number(node, "prompt_cache_hit_tokens")
                && number(node, "prompt_cache_miss_tokens");
    }

    // 输入与输出均来自端点才算精确用量；DeepSeek 的命中/未命中两段之和也算输入已报
    private static boolean complete(JsonNode node) {
        return (reportsTotalInput(node) || splitInputIsTotal(node))
                && (number(node, "completion_tokens") || number(node, "output_tokens"));
    }

    private static boolean reportsTotalInput(JsonNode node) {
        return number(node, "prompt_tokens") || number(node, "input_tokens");
    }

    // 仅接受非负精确整型值，过滤字符串、浮点或负数脏读数
    private static boolean number(JsonNode node, String name) {
        JsonNode value = node == null ? null : node.get(name);
        return value != null && value.canConvertToExactIntegral() && value.canConvertToLong() && value.asLong() >= 0;
    }

    private static long value(JsonNode node, String name) {
        return number(node, name) ? Math.max(0, node.get(name).asLong()) : 0;
    }

    private static long add(long a, long b) {
        return a > Long.MAX_VALUE - b ? Long.MAX_VALUE : a + b;
    }
}
