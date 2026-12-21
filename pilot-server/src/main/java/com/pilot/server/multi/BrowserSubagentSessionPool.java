package com.pilot.server.multi;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import com.pilot.core.message.Message;

import lombok.extern.slf4j.Slf4j;

/**
 * 浏览器子代理跨轮上下文缓存池：每个会话最多保留最近 {@value #MAX_RETAINED_CONTEXTS} 个子代理上下文，
 * 全局按有界 LRU 最多缓存 {@value #MAX_CACHED_SESSIONS} 个会话，防止长期运行内存与浏览器上下文无界增长。
 */
@Slf4j
final class BrowserSubagentSessionPool {
    private static final int MAX_RETAINED_CONTEXTS = 3;
    private static final int MAX_CACHED_SESSIONS = 64;

    private static final Map<String, BrowserSubagentSessionPool> SESSION_POOLS = new LinkedHashMap<>(16, 0.75f, true);

    record SubagentContext(String agentId, String browserSessionId, String label, List<Message> messages,
        Runnable closeSession) {
        SubagentContext {
            closeSession = closeSession == null ? () -> {
            } : closeSession;
        }

        SubagentContext(String agentId, String browserSessionId, String label, List<Message> messages) {
            this(agentId, browserSessionId, label, messages, null);
        }

        void closeSessionQuietly() {
            try {
                closeSession.run();
            } catch (RuntimeException closeError) {
                log.debug("清理缓存池浏览器子代理会话失败: session={}", browserSessionId, closeError);
            }
        }
    }

    private final Map<String, SubagentContext> contexts = new LinkedHashMap<>();
    private final Deque<String> order = new ArrayDeque<>();

    static void clearSession(String sessionId) {
        if (sessionId == null || sessionId.isBlank()) {
            return;
        }
        BrowserSubagentSessionPool removed;
        synchronized (SESSION_POOLS) {
            removed = SESSION_POOLS.remove(sessionId.strip());
        }
        if (removed != null) {
            closeAll(removed.drain());
        }
    }

    static int cachedSessionCount() {
        synchronized (SESSION_POOLS) {
            return SESSION_POOLS.size();
        }
    }

    static BrowserSubagentSessionPool forSession(String sessionId) {
        List<SubagentContext> evicted = List.of();
        BrowserSubagentSessionPool pool;
        synchronized (SESSION_POOLS) {
            pool = SESSION_POOLS.get(sessionId);
            if (pool == null) {
                pool = new BrowserSubagentSessionPool();
                SESSION_POOLS.put(sessionId, pool);
                if (SESSION_POOLS.size() > MAX_CACHED_SESSIONS) {
                    evicted = evictEldestSessionLocked();
                }
            }
        }
        closeAll(evicted);
        return pool;
    }

    private static List<SubagentContext> evictEldestSessionLocked() {
        List<SubagentContext> drained = new ArrayList<>();
        Iterator<Map.Entry<String, BrowserSubagentSessionPool>> iterator = SESSION_POOLS.entrySet().iterator();
        while (SESSION_POOLS.size() > MAX_CACHED_SESSIONS && iterator.hasNext()) {
            BrowserSubagentSessionPool eldest = iterator.next().getValue();
            iterator.remove();
            drained.addAll(eldest.drain());
        }
        return drained;
    }

    private static void closeAll(List<SubagentContext> contexts) {
        for (SubagentContext context : contexts) {
            context.closeSessionQuietly();
        }
    }

    synchronized SubagentContext find(String agentId) {
        return contexts.get(agentId);
    }

    synchronized SubagentContext remove(String agentId) {
        if (agentId == null || agentId.isBlank()) {
            return null;
        }
        order.remove(agentId);
        return contexts.remove(agentId);
    }

    synchronized List<SubagentContext> drain() {
        if (contexts.isEmpty()) {
            order.clear();
            return List.of();
        }
        List<SubagentContext> drained = List.copyOf(contexts.values());
        contexts.clear();
        order.clear();
        return drained;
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
