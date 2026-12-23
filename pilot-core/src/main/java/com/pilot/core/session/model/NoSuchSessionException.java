package com.pilot.core.session.model;

import com.pilot.kit.wire.ApiStatus;

/**
 * 会话不存在异常（接入层映射为 HTTP 404）
 */
@ApiStatus(value = 404, fallback = "会话不存在")
public class NoSuchSessionException extends RuntimeException {

    public NoSuchSessionException(String sessionId) {
        super("session not found: " + sessionId);
    }
}
