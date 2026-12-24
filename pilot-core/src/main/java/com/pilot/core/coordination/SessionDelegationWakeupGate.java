package com.pilot.core.coordination;

import java.time.Instant;
import java.util.ArrayDeque;
import java.util.Comparator;
import java.util.Deque;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 主会话唤醒闸门：负责计算主会话委派聚合指纹、已通知指纹去重与 10 分钟滑动窗口熔断限流
 */
class SessionDelegationWakeupGate {

    private final Map<String, String> notifiedDigests = new LinkedHashMap<>(); // 主会话最近已通知状态指纹
    private final Map<String, Deque<Instant>> wakeupHistory = new HashMap<>(); // 主会话唤醒时间滑动窗口

    /** 启动恢复持久化快照中的已通知指纹 */
    void restore(Map<String, String> savedDigests) {
        if (savedDigests != null) {
            notifiedDigests.putAll(savedDigests);
        }
    }

    /** 返回已通知指纹映射，供持久化快照拷贝落盘 */
    Map<String, String> notifiedDigests() {
        return notifiedDigests;
    }

    /** 计算主会话下全部委派状态的确定性 SHA-256 指纹 */
    String computeMasterDigest(List<SessionDelegation> delegations, String masterSessionId) {
        List<String> lines = delegations.stream().filter(item -> item.masterSessionId().equals(masterSessionId))
            .sorted(Comparator.comparing(SessionDelegation::id)).map(SessionDelegation::digestLine).toList();
        return SessionDelegation.sha256Hex(String.join("\n", lines));
    }

    /** 只读预检该指纹是否允许唤醒主会话（不消耗窗口额度、不更新已通知指纹） */
    boolean canAcquire(String masterSessionId, String digest, Instant now) {
        if (masterSessionId == null || masterSessionId.isBlank() || digest == null || digest.isBlank()) {
            return false;
        }
        return canAcquireClean(masterSessionId.strip(), digest.strip(), now);
    }

    /** 校验指纹去重与滑动窗口熔断，通过后记录本次唤醒时间与已通知指纹 */
    boolean tryAcquire(String masterSessionId, String digest, Instant now) {
        if (masterSessionId == null || masterSessionId.isBlank() || digest == null || digest.isBlank()) {
            return false;
        }
        String master = masterSessionId.strip();
        String cleanDigest = digest.strip();
        if (!canAcquireClean(master, cleanDigest, now)) {
            return false;
        }
        wakeupHistory.computeIfAbsent(master, ignored -> new ArrayDeque<>()).addLast(now);
        notifiedDigests.put(master, cleanDigest);
        return true;
    }

    /** 先比对已通知指纹去重，再滚掉 10 分钟窗口外的旧记录检查唤醒次数是否超限 */
    private boolean canAcquireClean(String master, String cleanDigest, Instant now) {
        if (cleanDigest.equals(notifiedDigests.get(master))) {
            return false;
        }
        Instant cutoff = now.minus(SessionDelegationService.MASTER_WAKEUP_WINDOW);
        Deque<Instant> timestamps = wakeupHistory.get(master);
        if (timestamps == null) {
            return true;
        }
        while (!timestamps.isEmpty() && !timestamps.peekFirst().isAfter(cutoff)) {
            timestamps.removeFirst();
        }
        return timestamps.size() < SessionDelegationService.MAX_MASTER_WAKEUPS_PER_WINDOW;
    }
}
