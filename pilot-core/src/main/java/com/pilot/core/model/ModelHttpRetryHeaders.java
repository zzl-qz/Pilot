package com.pilot.core.model;

import java.net.http.HttpHeaders;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.function.ToLongFunction;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * HTTP 限流与重试退避响应头解析器：支持 Retry-After、OpenAI 与 Anthropic 限流重置头
 */
final class ModelHttpRetryHeaders {

    private static final Pattern DURATION_PART = Pattern.compile("(\\d+(?:\\.\\d+)?)(ms|s|m|h)"); // 复合时长片段（如 1m30s）

    private static final List<String[]> OPENAI_RATE_LIMIT_PAIRS = List.of(
            new String[] {"x-ratelimit-remaining-requests", "x-ratelimit-reset-requests"},
            new String[] {"x-ratelimit-remaining-tokens", "x-ratelimit-reset-tokens"});

    private static final List<String[]> ANTHROPIC_RATE_LIMIT_PAIRS = List.of(
            new String[] {"anthropic-ratelimit-requests-remaining", "anthropic-ratelimit-requests-reset"},
            new String[] {"anthropic-ratelimit-tokens-remaining", "anthropic-ratelimit-tokens-reset"},
            new String[] {"anthropic-ratelimit-input-tokens-remaining", "anthropic-ratelimit-input-tokens-reset"},
            new String[] {"anthropic-ratelimit-output-tokens-remaining", "anthropic-ratelimit-output-tokens-reset"});

    private ModelHttpRetryHeaders() {
    }

    /**
     * 解析服务端建议的退避毫秒数；无有效提示时返回 -1
     */
    static long retryAfterMs(HttpHeaders headers, Instant now) {
        if (headers == null) {
            return -1L;
        }
        Instant clock = now == null ? Instant.now() : now;

        // 优先使用标准 Retry-After 响应头，不在传输层截短服务端冷却下限
        long millis = headers.firstValue("retry-after-ms").map(value -> parseNonNegativeMillis(value, 1.0)).orElse(-1L);
        long retryAfter = headers.firstValue("retry-after")
                .map(value -> parseRetryAfterValue(value, clock)).orElse(-1L);
        if (millis >= 0 || retryAfter >= 0) {
            return Math.max(millis, retryAfter);
        }

        Optional<String> resetAfter = headers.firstValue("x-ratelimit-reset-after");
        if (resetAfter.isPresent()) {
            long parsed = parseDurationMillis(resetAfter.get());
            if (parsed >= 0) {
                return parsed;
            }
        }

        long openAiReset = parsePairedRateLimitHeaders(headers, OPENAI_RATE_LIMIT_PAIRS,
                ModelHttpRetryHeaders::parseDurationMillis);
        if (openAiReset >= 0) {
            return openAiReset;
        }

        long anthropicReset = parsePairedRateLimitHeaders(headers, ANTHROPIC_RATE_LIMIT_PAIRS,
                raw -> parseIsoInstantDelayMs(raw, clock));
        return anthropicReset >= 0 ? anthropicReset : -1L;
    }

    private static long parsePairedRateLimitHeaders(HttpHeaders headers, List<String[]> pairs,
            ToLongFunction<String> parser) {
        long exhaustedDelay = -1L;
        long fallbackDelay = -1L;
        for (String[] pair : pairs) {
            Optional<String> reset = headers.firstValue(pair[1]);
            if (reset.isEmpty()) {
                continue;
            }
            long delay = parser.applyAsLong(reset.get());
            if (delay < 0) {
                continue;
            }
            Optional<String> remaining = headers.firstValue(pair[0]);
            if (remaining.isPresent() && "0".equals(remaining.get().strip())) {
                exhaustedDelay = Math.max(exhaustedDelay, delay);
            } else if (remaining.isEmpty()) {
                fallbackDelay = Math.max(fallbackDelay, delay);
            }
        }
        return exhaustedDelay >= 0 ? exhaustedDelay : fallbackDelay;
    }

    static long parseDurationMillis(String raw) {
        if (raw == null || raw.isBlank()) {
            return -1L;
        }
        long numericSeconds = parseNonNegativeMillis(raw, 1_000.0);
        if (numericSeconds >= 0) {
            return numericSeconds;
        }
        String text = raw.strip().toLowerCase(Locale.ROOT);
        Matcher matcher = DURATION_PART.matcher(text);
        int cursor = 0;
        double totalMs = 0.0;
        boolean matched = false;
        while (matcher.find()) {
            if (matcher.start() != cursor) {
                return -1L;
            }
            matched = true;
            cursor = matcher.end();
            double value;
            try {
                value = Double.parseDouble(matcher.group(1));
            } catch (NumberFormatException ignored) {
                return -1L;
            }
            if (Double.isNaN(value) || Double.isInfinite(value) || value < 0) {
                return -1L;
            }
            double unitMs = switch (matcher.group(2)) {
                case "ms" -> 1.0;
                case "s" -> 1_000.0;
                case "m" -> 60_000.0;
                case "h" -> 3_600_000.0;
                default -> 0.0;
            };
            totalMs += value * unitMs;
        }
        if (!matched || cursor != text.length()) {
            return -1L;
        }
        return (long) Math.ceil(totalMs);
    }

    private static long parseIsoInstantDelayMs(String raw, Instant now) {
        if (raw == null || raw.isBlank()) {
            return -1L;
        }
        String text = raw.strip();
        try {
            Instant target = Instant.parse(text);
            return Math.max(0L, Duration.between(now, target).toMillis());
        } catch (DateTimeParseException ignored) {
            try {
                Instant target = OffsetDateTime.parse(text).toInstant();
                return Math.max(0L, Duration.between(now, target).toMillis());
            } catch (DateTimeParseException ignoredAgain) {
                return -1L;
            }
        }
    }

    private static long parseRetryAfterValue(String raw, Instant now) {
        long seconds = parseNonNegativeMillis(raw, 1_000.0);
        if (seconds >= 0) {
            return seconds;
        }
        try {
            Instant target = ZonedDateTime.parse(raw.strip(), DateTimeFormatter.RFC_1123_DATE_TIME).toInstant();
            return Math.max(0L, Duration.between(now == null ? Instant.now() : now, target).toMillis());
        } catch (DateTimeParseException ignored) {
            return -1L;
        }
    }

    private static long parseNonNegativeMillis(String raw, double multiplier) {
        if (raw == null || raw.isBlank()) {
            return -1L;
        }
        try {
            double value = Double.parseDouble(raw.strip());
            if (Double.isNaN(value) || Double.isInfinite(value) || value < 0) {
                return -1L;
            }
            return (long) Math.ceil(value * multiplier);
        } catch (NumberFormatException ignored) {
            return -1L;
        }
    }
}
