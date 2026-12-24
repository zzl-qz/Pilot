package com.pilot.server.agent;

import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;

import org.springframework.stereotype.Component;

/**
 * 记下每个会话额外打开过哪些工具，让后续请求能继续使用。
 */
@Component
public class DeferredToolRegistry {

    private final ConcurrentMap<String, List<String>> toolsBySession = new ConcurrentHashMap<>(); // 会话 ID -> 已启用延迟工具名列表

    public void remember(String sessionId, List<String> toolNames) {
        toolsBySession.put(sessionId, List.copyOf(toolNames));
    }

    public List<String> snapshot(String sessionId) {
        return toolsBySession.get(sessionId);
    }

    public void forget(String sessionId) {
        toolsBySession.remove(sessionId);
    }
}
