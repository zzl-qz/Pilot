package com.pilot.core.model;

import com.pilot.kit.wire.Jsons;
import tools.jackson.databind.JsonNode;

import java.util.List;
import java.util.Locale;

/**
 * HTTP 状态码与错误文本里的失败信号识别器：供客户端分类与重试兜底共用，保证两边判断口径一致；
 * 仅鉴权/权限、余额或额度耗尽、模型不支持、请求或响应结构非法判为永久失败，其余可连通故障均允许重试
 */
public final class ModelFailureSignals {

    // 明确的余额不足、额度耗尽或账户欠费信号
    private static final List<String> BILLING_MARKERS = List.of("insufficient_quota", "exceeded your current quota",
            "billing_not_active", "billing hard limit", "payment required", "insufficient balance",
            "credit balance is too low", "quota has been exhausted", "余额不足", "额度已用尽", "额度已耗尽", "欠费");
    private static final List<String> CONTEXT_OVERFLOW_MARKERS = List.of("context_length_exceeded",
            "maximum context length", "prompt is too long", "too many tokens", "input is too long",
            "exceeds the context", "exceed context limit", "exceeds context limit", "context window", "token limit",
            "exceeds the maximum number of tokens", "maximum number of tokens allowed", "prompt token count",
            "input token count", "token count exceeds", "request_too_large", "request too large",
            "exceeds the maximum size", "payload too large", "request entity too large",
            "reduce the length of the messages", "上下文超限", "上下文长度");
    private static final List<String> INVALID_IMAGE_MARKERS = List.of("invalid image", "invalid_image",
            "image_parse_error", "corrupted or truncated", "could not be decoded", "could not process image",
            "unable to process input image", "failed to decode image", "cannot decode image", "unsupported image",
            "malformed image", "image data is corrupted", "invalid base64 image", "invalid media_type", "图片损坏",
            "无法解码图片", "无效图片");
    private static final List<String> UNSUPPORTED_VISION_MARKERS = List.of("unknown variant `image_url`",
            "unknown variant 'image_url'", "unknown variant \"image_url\"", "unknown variant `input_image`",
            "unknown variant 'input_image'", "image_url is not supported", "input_image is not supported",
            "does not support image", "do not support image", "does not support vision", "do not support vision",
            "does not support multimodal", "do not support multimodal", "not support image", "not support vision",
            "not support multimodal", "images are not supported", "image input is not supported",
            "image inputs are not supported", "vision is not supported", "multimodal is not supported",
            "not a vision model", "not a multimodal model", "cannot read image", "cannot accept image",
            "model does not support images", "不支持图片", "不支持图像", "不支持视觉", "不支持多模态", "仅支持文本", "纯文本模型");
    private static final List<String> UNSUPPORTED_TOOLS_MARKERS = List.of("does not support tools",
            "do not support tools", "tools is not supported", "tools are not supported",
            "does not support function calling", "do not support function calling", "function calling is not supported",
            "tool calling is not supported", "tool_choice is not supported", "unsupported parameter: 'tools'",
            "unsupported parameter: \"tools\"", "unknown field `tools`", "不支持工具调用", "不支持函数调用");
    private static final List<String> CLIENT_AUTH_MARKERS = List.of("invalid_api_key", "incorrect api key",
            "invalid api key", "authentication_error", "invalid x-api-key", "missing api key", "api key not valid",
            "expired api key", "api_key_invalid", "invalid_token", "invalid token", "令牌无效", "密钥无效");
    private static final List<String> TRANSIENT_UPSTREAM_RELAY_MARKERS = List.of("upstream access forbidden",
            "upstream service", "upstream error", "upstream_error", "upstream unavailable", "upstream timeout",
            "upstream request failed", "upstream closed", "bad gateway", "service unavailable", "gateway timeout",
            "temporarily unavailable", "temporarily overloaded", "connection reset", "unexpected eof",
            "no available channel", "no available distributor", "rate_limit_exceeded", "rate_limit", "too many requests",
            "overloaded", "channel is saturated", "server is busy", "上游负载", "负载过高", "系统繁忙");
    private static final List<String> TRANSIENT_STREAM_CODES = List.of("rate_limit_exceeded", "rate_limit_error",
            "server_error", "internal_error", "overloaded", "overloaded_error", "timeout", "upstream_error",
            "service_unavailable", "bad_gateway", "gateway_timeout", "api_error");

    private ModelFailureSignals() {
    }

    /**
     * 错误文本是否明确说明余额不足、额度耗尽或账户欠费
     */
    public static boolean billingOrQuota(String text) {
        if (text == null || text.isEmpty()) {
            return false;
        }
        return containsAny(text.toLowerCase(Locale.ROOT), BILLING_MARKERS);
    }

    /**
     * 按端点厂商语义修正客户端异常分类（如智谱 429 套餐受限属于永久失败，不重连）
     */
    public static ModelFailureKind classifyClientFailure(ModelClientException client, ModelProfile profile) {
        if (client == null || client.kind() == null) {
            return ModelFailureKind.PERMANENT;
        }
        if (client.kind() == ModelFailureKind.TRANSIENT && client.statusCode() == 429 && profile != null
                && ModelProfile.PROVIDER_GLM.equals(profile.provider()) && glmSubscriptionBlocked(client.getMessage())) {
            return ModelFailureKind.PERMANENT;
        }
        return client.kind();
    }

    /**
     * 仅由已确认的 GLM 端点在 HTTP 429 时调用；并发限流 1302 和临时过载 1305 仍可重试
     */
    public static boolean glmSubscriptionBlocked(String detail) {
        int start = detail == null ? -1 : detail.indexOf('{');
        if (start < 0) {
            return false;
        }
        try {
            JsonNode code = Jsons.mapper().readTree(detail.substring(start)).path("error").path("code");
            return switch (code.asString("")) {
                case "1113", "1309", "1310", "1311", "1313", "1314", "1315", "1316", "1317", "1318", "1319", "1320",
                        "1321" -> true;
                default -> false;
            };
        } catch (RuntimeException ignored) {
            // 兼容层返回的截断 JSON 或普通文本无法确认厂商错误码
            return false;
        }
    }

    /**
     * HTTP 状态码分类：402 与余额不足的 429 判永久失败，408/429/5xx 及中转上游瞬态抖动判可重试
     */
    public static ModelFailureKind statusKind(int statusCode, String body) {
        if (statusCode == 402 || billingOrQuota(body)) {
            return ModelFailureKind.PERMANENT;
        }
        if (contextOverflow(statusCode, body)) {
            return ModelFailureKind.CONTEXT_OVERFLOW;
        }
        if (invalidImage(statusCode, body)) {
            return ModelFailureKind.INVALID_IMAGE;
        }
        // 中转网关在已鉴权请求上因上游节点池抖动/无可用渠道/限流过载返回的 400/403/404 瞬态故障属于可重试错误
        if ((statusCode == 400 || statusCode == 403 || statusCode == 404) && transientUpstreamRelay(body)) {
            return ModelFailureKind.TRANSIENT;
        }
        return statusCode == 408 || statusCode == 429 || statusCode >= 500
                ? ModelFailureKind.TRANSIENT
                : ModelFailureKind.PERMANENT;
    }

    /**
     * 是否属于中转网关/上游服务池瞬态故障（排除客户端 API Key 鉴权失败与余额耗尽）
     */
    public static boolean transientUpstreamRelay(String text) {
        if (text == null || text.isBlank() || billingOrQuota(text) || clientAuthError(text)) {
            return false;
        }
        return containsAny(text.toLowerCase(Locale.ROOT), TRANSIENT_UPSTREAM_RELAY_MARKERS);
    }

    /**
     * 流式响应建连后服务端下发的错误帧是否属于可自动重试的瞬态上游/限流/过载故障
     */
    public static boolean transientStreamError(String code, String type, String detail, boolean explicitRetryable) {
        String combined = ((code == null ? "" : code) + " " + (type == null ? "" : type) + " "
                + (detail == null ? "" : detail)).strip();
        if (combined.isEmpty() && !explicitRetryable) {
            return false;
        }

        // 1. 欠费/额度耗尽与 API Key 错误绝不重试，优先级高于一切瞬态信号
        if (billingOrQuota(combined) || clientAuthError(combined)) {
            return false;
        }
        if (explicitRetryable) {
            return true;
        }

        // 2. 命中常见流式瞬态错误码、中转节点抖动或限流/过载关键词时允许上层退避重试
        String lowerCode = code == null ? "" : code.strip().toLowerCase(Locale.ROOT);
        String lowerType = type == null ? "" : type.strip().toLowerCase(Locale.ROOT);
        if (TRANSIENT_STREAM_CODES.contains(lowerCode) || TRANSIENT_STREAM_CODES.contains(lowerType)) {
            return true;
        }
        if (transientUpstreamRelay(combined)) {
            return true;
        }
        String lower = combined.toLowerCase(Locale.ROOT);
        return lower.contains("rate_limit") || lower.contains("too many requests") || lower.contains("overloaded")
                || lower.contains("server_error") || lower.contains("internal_error") || lower.contains("temporarily");
    }

    /**
     * 上游模型接口是否明确拒绝损坏、截断、格式不匹配或当前纯文本模型不支持的图片输入（常见 HTTP 400 / 422）
     */
    public static boolean invalidImage(int statusCode, String body) {
        if (unsupportedImageInput(statusCode, body)) {
            return true;
        }
        if ((statusCode != 400 && statusCode != 422) || body == null || body.isBlank()) {
            return false;
        }
        String lower = body.toLowerCase(Locale.ROOT);
        if (!lower.contains("image") && !lower.contains("media_type") && !lower.contains("图片")) {
            return false;
        }
        return containsAny(lower, INVALID_IMAGE_MARKERS);
    }

    /**
     * 当前模型端点或纯文本模型不支持多模态视觉输入（如 DeepSeek、纯文本 Ollama 等返回 HTTP 400/422）
     */
    public static boolean unsupportedImageInput(int statusCode, String body) {
        if ((statusCode != 400 && statusCode != 422) || body == null || body.isBlank()) {
            return false;
        }

        // 命中显式“不支持视觉”文案，或服务端反序列化多模态 content 数组/image_url 变体时报错
        String lower = body.toLowerCase(Locale.ROOT);
        if (containsAny(lower, UNSUPPORTED_VISION_MARKERS)) {
            return true;
        }
        if ((lower.contains("image_url") || lower.contains("input_image"))
                && (lower.contains("unknown variant") || lower.contains("invalid type")
                        || lower.contains("not supported") || lower.contains("unsupported")
                        || lower.contains("expected a string"))) {
            return true;
        }
        return lower.contains("invalid type: sequence, expected a string") && lower.contains("content");
    }

    /**
     * 判断上游是否明确提示输入超过上下文窗口（400/413/422）；重发同一份正文不会变好
     */
    public static boolean contextOverflow(int statusCode, String body) {
        if (statusCode == 413) {
            return true;
        }
        if ((statusCode != 400 && statusCode != 422) || body == null || body.isBlank()) {
            return false;
        }
        return containsAny(body.toLowerCase(Locale.ROOT), CONTEXT_OVERFLOW_MARKERS);
    }

    /**
     * 异常链中是否明确提示模型或服务端不支持原生工具/函数调用
     */
    public static boolean unsupportedToolCalling(Throwable error) {
        for (Throwable cause = error; cause != null; cause = cause.getCause()) {
            if (unsupportedToolCalling(cause.getMessage())) {
                return true;
            }
        }
        return false;
    }

    /**
     * 错误文本是否明确提示模型或服务端不支持原生工具/函数调用
     */
    public static boolean unsupportedToolCalling(String text) {
        if (text == null || text.isBlank()) {
            return false;
        }
        return containsAny(text.toLowerCase(Locale.ROOT), UNSUPPORTED_TOOLS_MARKERS);
    }

    private static boolean clientAuthError(String text) {
        return containsAny(text.toLowerCase(Locale.ROOT), CLIENT_AUTH_MARKERS);
    }

    // 判断错误正文是否包含任意一个预设特征词
    private static boolean containsAny(String lowerText, List<String> markers) {
        for (String marker : markers) {
            if (lowerText.contains(marker)) {
                return true;
            }
        }
        return false;
    }
}
