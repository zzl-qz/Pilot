package com.pilot.server.multi;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import com.pilot.core.message.Message;

/**
 * 浏览器子代理跨轮上下文缓存池：每个会话最多保留最近 {@value #MAX_RETAINED_CONTEXTS} 个子代理上下文，
 * 全局按有界 LRU 最多缓存 {@value #MAX_CACHED_SESSIONS} 个会话，防止长期运行内存无界增长。
 */
final class BrowserSubagentSessionPool {
    private static final int MAX_RETAINED_CONTEXTS = 3;
    private static final int MAX_CACHED_SESSIONS = 64;

    private static final Map<String, BrowserSubagentSessionPool> SESSION_POOLS = new LinkedHashMap<>(16, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, BrowserSubagentSessionPool> eldest) {
            return size() > MAX_CACHED_SESSIONS;
        }
    };

    record SubagentContext(String agentId, String browserSessionId, String label, List<Message> messages) {
    }

    private final Map<String, SubagentContext> contexts = new LinkedHashMap<>();
    private final Deque<String> order = new ArrayDeque<>();

    static void clearSession(String sessionId) {
        if (sessionId == null || sessionId.isBlank()) {
            return;
        }
        synchronized (SESSION_POOLS) {
            SESSION_POOLS.remove(sessionId.strip());
        }
    }

    static int cachedSessionCount() {
        synchronized (SESSION_POOLS) {
            return SESSION_POOLS.size();
        }
    }

    static BrowserSubagentSessionPool forSession(String sessionId) {
        synchronized (SESSION_POOLS) {
            return SESSION_POOLS.computeIfAbsent(sessionId, ignored -> new BrowserSubagentSessionPool());
        }
    }

    synchronized SubagentContext find(String agentId) {
        return contexts.get(agentId);
    }

    synchronized List<SubagentContext> remember(SubagentContext context) {
        List<SubagentContext> evicted = new ArrayList<>();
        order.remove(context.agentId());
        order.addLast(context.agentId());
        contexts.put(context.agentId(), context);
        while (order.size() > MAX_RETAINED_CONTEXTS) {
            String oldestId = order.pollFirst();
            if (oldestId != null && !oldestId.equals(context.agentId())) {
                SubagentContext removed = contexts.remove(oldestId);
                if (removed != null) {
                    evicted.add(removed);
                }
            }
        }
        return evicted;
    }
}
