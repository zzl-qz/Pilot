package com.pilot.server.multi;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import com.pilot.core.message.Message;

import lombok.Getter;
import lombok.extern.slf4j.Slf4j;

/**
 * 浏览器子代理跨轮上下文缓存池：每个会话最多保留最近 {@value #MAX_RETAINED_CONTEXTS} 个上下文，
 * 全局按有界 LRU 最多缓存 {@value #MAX_CACHED_SESSIONS} 个会话，防止长期运行内存与页面上下文无界增长。
 */
@Slf4j
class BrowserSubagentSessionPool {

    private static final int MAX_RETAINED_CONTEXTS = 3; // 单会话最多保留的可续跑子代理数
    private static final int MAX_CACHED_SESSIONS = 64; // 全局 LRU 最多缓存的父会话数
    private static final Map<String, BrowserSubagentSessionPool> SESSION_POOLS = new LinkedHashMap<>(16, 0.75f, true);

    @Getter
    static class SubagentContext {
        private final String agentId; // 浏览器子代理 ID
        private final String browserSessionId; // 底层浏览器独立会话 ID
        private final String label; // 界面泳道展示名
        private final List<Message> messages; // 保留的对话历史快照
        private final Runnable closeSession; // 淘汰或清理时关闭底层浏览器会话的回调

        SubagentContext(String agentId, String browserSessionId, String label, List<Message> messages) {
            this(agentId, browserSessionId, label, messages, null);
        }

        SubagentContext(String agentId, String browserSessionId, String label, List<Message> messages,
            Runnable closeSession) {
            this.agentId = agentId;
            this.browserSessionId = browserSessionId;
            this.label = label;
            this.messages = messages;
            this.closeSession = closeSession == null ? () -> {
            } : closeSession;
        }

        void closeSessionQuietly() {
            try {
                closeSession.run();
            } catch (RuntimeException closeError) {
                log.debug("清理缓存池浏览器子代理会话失败: session={}", browserSessionId, closeError);
            }
        }
    }

    private final Map<String, SubagentContext> contexts = new LinkedHashMap<>(); // agentId -> 上下文
    private final Deque<String> order = new ArrayDeque<>(); // 保留顺序队列（队首最旧）

    /** 主会话结束时取出它保留的全部浏览器上下文，在共享锁外关闭页面。 */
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

    /** 每个主会话有自己的续跑记录，不能从别的会话取到原来的登录页面。 */
    static BrowserSubagentSessionPool forSession(String sessionId) {
        List<SubagentContext> evicted = List.of();
        BrowserSubagentSessionPool pool;
        synchronized (SESSION_POOLS) {
            pool = SESSION_POOLS.get(sessionId);
            if (pool != null) return pool;
            pool = new BrowserSubagentSessionPool();
            SESSION_POOLS.put(sessionId, pool);
            if (SESSION_POOLS.size() > MAX_CACHED_SESSIONS) evicted = evictEldestSessionLocked();
        }
        // 关页面可能要等浏览器回应，不占用其他会话查找记录的锁。
        closeAll(evicted);
        return pool;
    }

    synchronized SubagentContext find(String agentId) {
        return contexts.get(agentId);
    }

    /** 从索引和保留顺序里一起拿掉，页面是否关闭由调用方决定。 */
    synchronized SubagentContext remove(String agentId) {
        if (agentId == null || agentId.isBlank()) {
            return null;
        }
        order.remove(agentId);
        return contexts.remove(agentId);
    }

    /** 先把要清理的内容整批取走，让后续查询立即看不到它们。 */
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

    /** 刚续跑过的任务移到队尾，超出容量时先淘汰最早留下的任务。 */
    synchronized List<SubagentContext> remember(SubagentContext context) {
        List<SubagentContext> evicted = new ArrayList<>();
        String id = context.getAgentId();
        order.remove(id);
        order.addLast(id);
        contexts.put(id, context);
        while (order.size() > MAX_RETAINED_CONTEXTS) {
            String oldestId = order.pollFirst();
            if (oldestId == null || oldestId.equals(id)) continue;
            SubagentContext removed = contexts.remove(oldestId);
            if (removed != null) evicted.add(removed);
        }
        return evicted;
    }

    /** 整个主会话被淘汰时，把它留下的所有子页面一并交给外层关闭。 */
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
}
