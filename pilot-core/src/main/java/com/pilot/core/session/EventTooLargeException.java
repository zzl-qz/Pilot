package com.pilot.core.session;

import com.pilot.kit.wire.ApiStatus;

/**
 * 单条历史事件超过允许大小上限时抛出的异常
 */
@ApiStatus(value = 413, fallback = "事件内容超过大小限制")
public class EventTooLargeException extends RuntimeException {

    public EventTooLargeException() {
        super("单条历史事件超过 8 MiB，无法自动恢复，请检查事件数据");
    }
}
