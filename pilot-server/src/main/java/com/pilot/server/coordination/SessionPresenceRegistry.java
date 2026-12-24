package com.pilot.server.coordination;

import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import com.pilot.core.coordination.SessionPresence;

/**
 * 谁在线只看本次服务收到的活动记录。正常断开时移除，意外失联也会在超时后失效。
 */
@Component
public class SessionPresenceRegistry implements SessionPresence {

    private final ConcurrentMap<String, Long> onlineAt = new ConcurrentHashMap<>(); // 会话最近在线时间戳（毫秒）
    private final long ttlMillis; // 在线态过期兜底时长（毫秒）

    public SessionPresenceRegistry(@Value("${pilot.coordination.presence-ttl-ms:300000}") long ttlMillis) {
        this.ttlMillis = Math.max(1_000L, ttlMillis);
    }

    /** 打开看板或建立事件流时登记；重复登记刷新时间戳。 */
    public void markOnline(String sessionId) {
        if (sessionId == null || sessionId.isBlank()) {
            return;
        }
        onlineAt.put(sessionId, System.currentTimeMillis());
    }

    /** 连接正常关闭时立即撤销在线登记。 */
    public void markOffline(String sessionId) {
        if (sessionId == null || sessionId.isBlank()) {
            return;
        }
        onlineAt.remove(sessionId);
    }

    /** 用最后一次活动时间判断，断线时来不及注销的会话也会过期。 */
    @Override
    public boolean isOnline(String sessionId) {
        if (sessionId == null || sessionId.isBlank()) {
            return false;
        }
        Long seen = onlineAt.get(sessionId);
        if (seen == null) {
            return false;
        }
        if (System.currentTimeMillis() - seen > ttlMillis) {
            // 只删除刚才读到的旧时间，避免把这期间收到的新心跳也清掉。
            onlineAt.remove(sessionId, seen);
            return false;
        }
        return true;
    }

    /** 返回当前仍在有效期内的在线会话集合。 */
    public Set<String> onlineSessions() {
        long now = System.currentTimeMillis();
        onlineAt.entrySet().removeIf(entry -> now - entry.getValue() > ttlMillis);
        return Set.copyOf(onlineAt.keySet());
    }

    /** 返回在线计数与 TTL 指标供看板展示。 */
    public Map<String, Object> metrics() {
        return Map.of("online", onlineSessions().size(), "ttlMillis", ttlMillis);
    }
}
