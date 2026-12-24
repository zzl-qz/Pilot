package com.pilot.core.coordination;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 跨会话协调图的确定性诊断工具：检测未关闭请求或交接构成的互等死锁环路，以及等待目标停滞或异常终止风险
 */
final class CoordinationDiagnostics {

    private static final Set<String> BROKEN_TARGET_STATUSES = Set.of("FAILED", "CANCELLED", "INTERRUPTED"); // 无法自动回应的异常终态

    private CoordinationDiagnostics() {
    }

    /** 根据当前会话状态与未关闭请求/交接构建等待图，统一排查互等死锁和停滞依赖 */
    static List<CoordinationAlert> analyze(List<CoordinationSessionView> sessions, List<CoordinationRequest> requests,
        List<CoordinationHandoff> handoffs) {
        Map<String, CoordinationSessionView> byId = new LinkedHashMap<>();
        for (CoordinationSessionView session : sessions) {
            byId.put(session.sessionId(), session);
        }

        // 汇总所有未关闭协作请求与任务交接构成的有向等待图
        Map<String, Set<String>> waitFor = new LinkedHashMap<>();
        for (CoordinationRequest request : requests) {
            if (!request.status().open()) continue;
            waitFor.computeIfAbsent(request.fromSessionId(), ignored -> new LinkedHashSet<>())
                .add(request.toSessionId());
        }
        for (CoordinationHandoff handoff : handoffs) {
            if (!handoff.status().open()) continue;
            waitFor.computeIfAbsent(handoff.fromSessionId(), ignored -> new LinkedHashSet<>())
                .add(handoff.toSessionId());
        }
        if (waitFor.isEmpty()) return List.of();

        // 先找互相等待构成的闭环死锁，再查单向等待的下游会话是否已卡死或异常终止
        List<CoordinationAlert> alerts = new ArrayList<>();
        detectDeadlocks(waitFor, alerts);
        detectStalledDependencies(waitFor, byId, alerts);
        return List.copyOf(alerts);
    }

    /** 按节点字典序启动 DFS 找所有等待环路，保证告警顺序确定且不重复 */
    private static void detectDeadlocks(Map<String, Set<String>> waitFor, List<CoordinationAlert> alerts) {
        Set<String> seenSignatures = new LinkedHashSet<>();
        List<String> nodes = new ArrayList<>(waitFor.keySet());
        nodes.sort(Comparator.naturalOrder());
        for (String start : nodes) {
            List<String> path = new ArrayList<>();
            path.add(start);
            dfs(start, start, waitFor, path, new LinkedHashSet<>(List.of(start)), seenSignatures, alerts);
        }
    }

    /** 深度优先追踪等待链，回到起点且长度至少为 2 时记为一条互等死锁环路 */
    private static void dfs(String origin, String current, Map<String, Set<String>> waitFor, List<String> path,
        Set<String> inPath, Set<String> seenSignatures, List<CoordinationAlert> alerts) {
        for (String next : waitFor.getOrDefault(current, Set.of())) {
            if (next.equals(origin) && path.size() >= 2) {
                recordDeadlockCycle(path, seenSignatures, alerts);
            } else if (!inPath.contains(next) && waitFor.containsKey(next)) {
                inPath.add(next);
                path.add(next);
                dfs(origin, next, waitFor, path, inPath, seenSignatures, alerts);
                path.removeLast();
                inPath.remove(next);
            }
        }
    }

    /** 对命中环路做规范化去重后生成死锁告警 */
    private static void recordDeadlockCycle(List<String> path, Set<String> seenSignatures,
        List<CoordinationAlert> alerts) {
        List<String> canonical = canonicalCycle(path);
        if (!seenSignatures.add(String.join("->", canonical))) return;
        alerts.add(new CoordinationAlert(CoordinationAlert.DEADLOCK, canonical,
            "检测到会话互相等待（" + canonical.size() + " 个会话形成等待环路），请撤销或人工介入其中一项请求/交接"));
    }

    /**
     * 将环路旋转到字典序最小节点打头，确保同一环路生成唯一签名
     */
    private static List<String> canonicalCycle(List<String> cycle) {
        int minIdx = 0;
        for (int i = 1; i < cycle.size(); i++) {
            if (cycle.get(i).compareTo(cycle.get(minIdx)) < 0) {
                minIdx = i;
            }
        }
        List<String> rotated = new ArrayList<>(cycle.size());
        for (int i = 0; i < cycle.size(); i++) {
            rotated.add(cycle.get((minIdx + i) % cycle.size()));
        }
        return List.copyOf(rotated);
    }

    /** 扫描所有等待边，找出目标会话已经停滞或异常停止的依赖风险 */
    private static void detectStalledDependencies(Map<String, Set<String>> waitFor,
        Map<String, CoordinationSessionView> byId, List<CoordinationAlert> alerts) {
        for (Map.Entry<String, Set<String>> entry : waitFor.entrySet()) {
            for (String target : entry.getValue()) {
                checkTargetDependency(entry.getKey(), target, byId, alerts);
            }
        }
    }

    /** 检查单条等待边的目标会话状态：停滞或已异常停止时补一条依赖风险告警 */
    private static void checkTargetDependency(String waiter, String target,
        Map<String, CoordinationSessionView> byId, List<CoordinationAlert> alerts) {
        CoordinationSessionView view = byId.get(target);
        if (view == null) return;
        if (view.stalled()) {
            alerts.add(new CoordinationAlert(CoordinationAlert.STALLED_DEPENDENCY, List.of(waiter, target),
                "等待中的目标会话长时间无新活动（疑似停滞），建议切换查看或撤销待处理请求"));
        } else if (BROKEN_TARGET_STATUSES.contains(view.status())) {
            alerts.add(new CoordinationAlert(CoordinationAlert.STALLED_DEPENDENCY, List.of(waiter, target),
                "等待中的目标会话已异常停止（" + statusLabel(view.status()) + "），不会自动回应待处理请求"));
        }
    }

    /** 把异常终态代码翻成给用户看的中文状态标签 */
    private static String statusLabel(String status) {
        return switch (status) {
            case "FAILED" -> "失败";
            case "CANCELLED" -> "已取消";
            case "INTERRUPTED" -> "已中断";
            default -> status;
        };
    }
}
