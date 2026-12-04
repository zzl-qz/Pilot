package com.pilot.server.config;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.atomic.AtomicLong;

import com.pilot.core.event.AssistantBlockEvent;

/**
 * 助手消息块协议的全局与按会话灰度开关及可观测指标。
 * 默认开启全局双写；可通过会话级覆盖单独启停，便于灰度或故障回滚。
 */
public class AssistantBlockControl {
    public record MetricsSnapshot(boolean blocksEnabled, int sessionOverrides, long blocksEmitted, long blocksSettled,
        long blocksAborted, long dualWriteMismatches, double avgBlocksPerTurn) {
    }

    private volatile boolean globalEnabled;
    private final ConcurrentMap<String, Boolean> sessionOverrides = new ConcurrentHashMap<>();
    private final AtomicLong blocksEmitted = new AtomicLong();
    private final AtomicLong blocksSettled = new AtomicLong();
    private final AtomicLong blocksAborted = new AtomicLong();
    private final AtomicLong dualWriteMismatches = new AtomicLong();
    private final AtomicLong turnsWithBlocks = new AtomicLong();
    private final AtomicLong settledBlocksAcrossTurns = new AtomicLong();

    public AssistantBlockControl(boolean globalEnabled) {
        this.globalEnabled = globalEnabled;
    }

    public boolean enabled(String sessionId) {
        if (sessionId != null) {
            Boolean override = sessionOverrides.get(sessionId);
            if (override != null) {
                return override;
            }
        }
        return globalEnabled;
    }

    public void setGlobalEnabled(boolean enabled) {
        this.globalEnabled = enabled;
    }

    public void overrideSession(String sessionId, Boolean enabled) {
        if (sessionId == null || sessionId.isBlank()) {
            return;
        }
        if (enabled == null) {
            sessionOverrides.remove(sessionId);
        } else {
            sessionOverrides.put(sessionId, enabled);
        }
    }

    public Map<String, Boolean> sessionOverrides() {
        return Map.copyOf(sessionOverrides);
    }

    public void recordBlockEvent(AssistantBlockEvent event) {
        if (event == null) {
            return;
        }
        blocksEmitted.incrementAndGet();
        if (event.isAborted()) {
            blocksAborted.incrementAndGet();
        } else if (event.settled()) {
            blocksSettled.incrementAndGet();
        }
    }

    public void recordTurnCompleted(int settledCount) {
        if (settledCount > 0) {
            turnsWithBlocks.incrementAndGet();
            settledBlocksAcrossTurns.addAndGet(settledCount);
        }
    }

    public void recordDualWriteMismatch() {
        dualWriteMismatches.incrementAndGet();
    }

    public MetricsSnapshot metrics() {
        long turns = turnsWithBlocks.get();
        double avg = turns == 0 ? 0.0 : (double)settledBlocksAcrossTurns.get() / turns;
        return new MetricsSnapshot(globalEnabled, sessionOverrides.size(), blocksEmitted.get(), blocksSettled.get(),
            blocksAborted.get(), dualWriteMismatches.get(), avg);
    }
}
