package com.pilot.core.coordination;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;

import com.pilot.core.session.model.Session;
import com.pilot.kit.util.Checks;

/**
 * 活跃委派图的防环、深度/扇出护栏、幂等去重与隔离工作树归属校验工具
 */
final class SessionDelegationGraph {

    private SessionDelegationGraph() {
    }

    /** 检测新增 masterId -> workerId 边是否会在活跃委派图中构成环路 */
    static boolean wouldCreateCycle(List<SessionDelegation> delegations, String masterId, String workerId) {
        Set<String> visited = new HashSet<>();
        Deque<String> frontier = new ArrayDeque<>();
        frontier.addLast(workerId);
        while (!frontier.isEmpty()) {
            String current = frontier.removeFirst();
            if (!visited.add(current)) continue;
            if (expandDelegationFrontier(delegations, current, masterId, frontier)) return true;
        }
        return false;
    }

    /** 从当前节点沿活跃委派边继续往外扩展，只要能绕回 masterId 就判定成环 */
    private static boolean expandDelegationFrontier(List<SessionDelegation> delegations, String current, String masterId,
        Deque<String> frontier) {
        for (SessionDelegation item : delegations) {
            if (!item.status().active() || !item.masterSessionId().equals(current)) continue;
            if (item.workerSessionId().equals(masterId)) return true;
            frontier.addLast(item.workerSessionId());
        }
        return false;
    }

    /** 计算会话在当前活跃委派图中的最大祖先深度（无上级委派时为 0） */
    static int delegationDepth(List<SessionDelegation> delegations, String sessionId) {
        return maxGraphDepth(delegations, sessionId, true, new HashSet<>());
    }

    /** 校验新增委派边未突破最大层级与单主会话扇出硬上限 */
    static void enforceDepthAndFanout(List<SessionDelegation> delegations, String masterId, String workerId) {
        Checks.isTrue(withinDepthLimit(delegations, masterId, workerId),
            () -> new CoordinationRefusedException(CoordinationRefusedException.DENIED, masterId, null,
                "已达到最大委派层级上限（" + SessionDelegationService.MAX_DELEGATION_DEPTH + "），禁止继续向下委派"));
        Checks.isTrue(
            countActiveByMaster(delegations, masterId) < SessionDelegationService.MAX_ACTIVE_DELEGATIONS_PER_MASTER,
            () -> new CoordinationRefusedException(CoordinationRefusedException.DENIED, masterId, null,
                "主会话活跃委派数已达上限（" + SessionDelegationService.MAX_ACTIVE_DELEGATIONS_PER_MASTER + "）"));
    }

    /** 判断终态委派重试重新激活后是否仍满足防环、层级与扇出护栏 */
    static boolean canReactivate(List<SessionDelegation> delegations, SessionDelegation current) {
        if (!current.status().terminal()) {
            return true;
        }
        return !wouldCreateCycle(delegations, current.masterSessionId(), current.workerSessionId())
            && withinDepthLimit(delegations, current.masterSessionId(), current.workerSessionId())
            && countActiveByMaster(delegations,
                current.masterSessionId()) < SessionDelegationService.MAX_ACTIVE_DELEGATIONS_PER_MASTER;
    }

    /** 查找同一主从会话下目标摘要一致的活跃委派记录，实现幂等防重派 */
    static Optional<SessionDelegation> findActiveDuplicate(List<SessionDelegation> delegations, String masterId,
        String workerId, String objectiveHash) {
        return delegations.stream().filter(item -> item.status().active() && item.masterSessionId().equals(masterId)
            && item.workerSessionId().equals(workerId) && item.objectiveHash().equals(objectiveHash)).findFirst();
    }

    /**
     * 判断 worktreeIsolated=true 是否获准绕过同目录作用域检查：
     * 仅允许同一非空 projectId，或双方均无 projectId 且目标目录为归属主会话范围的真实 linked git worktree
     */
    static boolean isAuthorizedWorktreeBypass(Session master, Session worker, boolean worktreeIsolated,
        CoordinationScopeResolver scopes) {
        if (!worktreeIsolated) {
            return false;
        }
        if (master.projectId() != null && master.projectId().equals(worker.projectId())) {
            return true;
        }
        return master.projectId() == null && worker.projectId() == null
            && isLinkedGitWorktree(worker.workspace(), scopes.resolve(master));
    }

    /**
     * 校验 workerWorkspace 是否确为归属 masterScope 仓库的真实 linked git worktree：
     * 要求存在常规文件 .git，且其 gitdir 指向的路径落入 masterScope 范围
     */
    static boolean isLinkedGitWorktree(String workerWorkspace, ProjectCoordinationScope masterScope) {
        if (workerWorkspace == null || workerWorkspace.isBlank() || masterScope == null || masterScope.isEmpty()) {
            return false;
        }
        try {
            Path workerDir = Path.of(workerWorkspace.strip()).toAbsolutePath().normalize();
            Path dotGit = workerDir.resolve(".git");
            if (!Files.isRegularFile(dotGit)) return false;
            return matchesGitDir(workerDir, Files.readAllLines(dotGit, StandardCharsets.UTF_8), masterScope);
        } catch (IOException | InvalidPathException failure) {
            return false;
        }
    }

    /** 解析 .git 文件中的 gitdir 指向，确认它真正落在主会话协调范围内 */
    private static boolean matchesGitDir(Path workerDir, List<String> lines, ProjectCoordinationScope masterScope) {
        for (String line : lines) {
            String trimmed = line.strip();
            if (!trimmed.regionMatches(true, 0, "gitdir:", 0, "gitdir:".length())) continue;
            String rawTarget = trimmed.substring("gitdir:".length()).strip();
            if (rawTarget.isEmpty()) return false;
            Path gitDir = Path.of(rawTarget);
            Path resolved = (gitDir.isAbsolute() ? gitDir : workerDir.resolve(gitDir)).normalize();
            return masterScope.includes(resolved);
        }
        return false;
    }

    /** 同时把主会话上方深度与子会话下方子树高度加在一起算，防止连上之后总链长破限 */
    private static boolean withinDepthLimit(List<SessionDelegation> delegations, String masterId, String workerId) {
        int masterDepth = maxGraphDepth(delegations, masterId, true, new HashSet<>());
        int workerSubtree = maxGraphDepth(delegations, workerId, false, new HashSet<>());
        return masterDepth < SessionDelegationService.MAX_DELEGATION_DEPTH
            && masterDepth + 1 + workerSubtree <= SessionDelegationService.MAX_DELEGATION_DEPTH;
    }

    /** 统计主会话当前名下尚未进入终态的活跃委派数量 */
    private static long countActiveByMaster(List<SessionDelegation> delegations, String masterId) {
        return delegations.stream().filter(item -> item.status().active() && item.masterSessionId().equals(masterId))
            .count();
    }

    /** 递归求节点在活跃委派图中的最大向上祖先深度或向下子树深度，用 activePath 防历史脏数据成环死递归 */
    private static int maxGraphDepth(List<SessionDelegation> delegations, String node, boolean upward,
        Set<String> activePath) {
        // 已在当前递归路径里就直接折返，兜底防异常环路把栈打爆
        if (!activePath.add(node)) {
            return 0;
        }

        // 按方向（向上找上级主会话 / 向下找下级子会话）枚举所有活跃邻边，取最深分支
        int deepest = 0;
        for (SessionDelegation item : delegations) {
            if (!item.status().active()) {
                continue;
            }
            String next = upward ? (item.workerSessionId().equals(node) ? item.masterSessionId() : null)
                : (item.masterSessionId().equals(node) ? item.workerSessionId() : null);
            if (next != null) {
                deepest = Math.max(deepest, 1 + maxGraphDepth(delegations, next, upward, activePath));
            }
        }
        activePath.remove(node);
        return deepest;
    }
}
