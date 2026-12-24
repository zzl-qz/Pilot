package com.pilot.core.model;

import java.util.Locale;

/**
 * 原生服务端工具被端点明确拒绝时抛出的异常：仅可确认未受理的只读原生工具拒绝允许降级，鉴权、限流、断流不重放
 */
public class NativeToolRejectedException extends ModelClientException {

    private final boolean protocolRejected; // 是否为整个协议路由本身被拒绝（如 404/405）

    public NativeToolRejectedException(String message) {
        this(message, false);
    }

    // 构造原生工具/协议拒绝异常（protocolRejected=true 表示整条路由 404/405 不可用）
    public NativeToolRejectedException(String message, boolean protocolRejected) {
        super(ModelFailureKind.PERMANENT, message);
        this.protocolRejected = protocolRejected;
    }

    public boolean protocolRejected() {
        return protocolRejected;
    }

    // 判断 HTTP 错误是否明确是“网关不支持原生协议或原生网页工具”（排除欠费和模型不存在）
    public static boolean rejected(int status, String body) {
        String detail = body == null ? "" : body.toLowerCase(Locale.ROOT);
        if (ModelFailureSignals.billingOrQuota(detail)) {
            return false;
        }

        // 1. 405 或不含 model 的 404 路由缺失，说明网关根本没提供该原生协议入口
        if (status == 405) {
            return true;
        }
        if (status == 404) {
            return !detail.contains("model") && (detail.contains("not found") || detail.contains("route"));
        }

        // 2. 400/422 且明确点名 web_search / web_fetch / server tool 不被支持时，允许关原生工具重试
        if (status != 400 && status != 422) {
            return false;
        }
        return (detail.contains("web_search") || detail.contains("web_fetch") || detail.contains("server tool"))
                && (detail.contains("unsupported") || detail.contains("not support") || detail.contains("unknown")
                        || detail.contains("not allowed") || detail.contains("invalid tool"));
    }
}
