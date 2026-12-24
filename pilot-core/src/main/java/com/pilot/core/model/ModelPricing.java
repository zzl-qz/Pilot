package com.pilot.core.model;

import com.pilot.kit.util.Checks;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.Locale;

/**
 * 每百万 Token 单价配置：缺失单价不代表免费，估算结果仅供参考且不替代服务商账单
 */
public record ModelPricing(String currency, BigDecimal input, BigDecimal cachedInput, BigDecimal cacheWrite,
        BigDecimal output, String source) {

    // 校验币种格式（3 位大写字母）、各单价非负上限与来源说明长度
    public ModelPricing {
        currency = currency == null || currency.isBlank() ? "USD" : currency.strip().toUpperCase(Locale.ROOT);
        Checks.isTrue(currency.matches("[A-Z]{3}"), "币种必须是三个英文字母");
        for (BigDecimal rate : new BigDecimal[] {input, cachedInput, cacheWrite, output}) {
            Checks.isTrue(rate == null || (rate.signum() >= 0 && rate.compareTo(new BigDecimal("1000000")) <= 0),
                    "每百万 token 单价必须在 0 到 1000000 之间");
        }
        source = source == null ? "" : source.strip();
        Checks.isTrue(source.length() <= 300, "报价来源不能超过 300 个字符");
    }

    public static ModelPricing unknown() {
        return new ModelPricing("USD", null, null, null, null, "");
    }

    // 根据模型返回的精确用量与配置单价估算本次请求费用；任一关键维度缺失直接返回未知费用
    public Cost estimate(ModelUsage usage) {
        if (usage == null || !usage.exact()) {
            return Cost.unknown(currency, "模型未返回完整用量");
        }

        // 缓存读写单价与普通输入不同但响应没报对应缓存用量时，宁可报未知也绝不瞎算误导用户
        if ((!usage.cacheReadObserved() && cachedInput != null && !same(input, cachedInput))
                || (!usage.cacheWriteObserved() && cacheWrite != null && !same(input, cacheWrite))) {
            return Cost.unknown(currency, "缓存计费用量不完整");
        }

        // 分别核算全价输入、缓存命中读、缓存写入与输出四段费用并求和
        BigDecimal plain = charge(usage.fullPriceInputTokens(), input);
        BigDecimal read = charge(usage.cachedInputTokens(), cachedInput);
        BigDecimal write = charge(usage.cacheWriteTokens(), cacheWrite);
        BigDecimal generated = charge(usage.outputTokens(), output);
        if (plain == null || read == null || write == null || generated == null) {
            return Cost.unknown(currency, "尚未配置完整模型单价");
        }
        return new Cost(currency, plain.add(read).add(write).add(generated), plain, read, write, generated,
                source.isBlank() ? "配置单价" : source, "按模型用量与单价估算，以服务商账单为准");
    }

    private static boolean same(BigDecimal a, BigDecimal b) {
        return a != null && b != null && a.compareTo(b) == 0;
    }

    // 按每百万 token 单价计算分项金额，0 token 直接返回 0（不强求该项有报价）
    private static BigDecimal charge(long tokens, BigDecimal price) {
        if (tokens == 0) {
            return BigDecimal.ZERO;
        }
        return price == null
                ? null
                : price.multiply(BigDecimal.valueOf(tokens))
                        .divide(BigDecimal.valueOf(1_000_000), 12, RoundingMode.HALF_UP);
    }

    public record Cost(String currency, BigDecimal total, BigDecimal input, BigDecimal cachedInput,
            BigDecimal cacheWrite, BigDecimal output, String source, String note) {

        public static Cost unknown(String currency, String note) {
            return new Cost(currency, null, null, null, null, null, "", note);
        }
    }
}
