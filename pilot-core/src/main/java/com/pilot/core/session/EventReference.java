package com.pilot.core.session;

/**
 * 正式事件过大时向订阅者发送的定位引用，由客户端拉取原事件后再推进游标
 */
public record EventReference(long sequence, String sessionId, String runId, String type) {
}
