package com.pilot.core.flow;

import java.util.Locale;
import java.util.Map;
import java.util.Set;

/** 工作流守卫的工具参数判定辅助：识别只读内联计划、可写子代理、蜂群写操作与 MapReduce 选择器落盘。 */
final class WorkflowToolRules {
    private static final Set<String> SWARM_READ_ACTIONS = Set.of("read", "list", "status", "board", "get");
    private static final Set<String> MUTATING_SPAWN_MODES = Set.of("worker", "write", "edit", "coder");

    private WorkflowToolRules() {
    }

    static boolean isInlinePlanArtifact(Map<String, Object> args) {
        if (args == null) {
            return false;
        }
        Object path = args.get("path");
        if (path != null && !String.valueOf(path).isBlank()) {
            return false;
        }
        String kind = lowerArg(args, "kind");
        return "implementation_plan".equals(kind) || "task_list".equals(kind);
    }

    static boolean isMutatingSpawn(Map<String, Object> args) {
        if (args == null) {
            return false;
        }
        if (Boolean.TRUE.equals(args.get("write")) || Boolean.TRUE.equals(args.get("worktree"))) {
            return true;
        }
        String mode = lowerArg(args, "mode");
        if (MUTATING_SPAWN_MODES.contains(mode)) {
            return true;
        }
        String isolation = lowerArg(args, "isolation");
        if ("worktree".equals(isolation)) {
            return true;
        }
        String agent = lowerArg(args, "agent");
        if (!agent.isEmpty() && !"read".equals(mode)) {
            return true;
        }
        return !lowerArg(args, "resumeAgentId").isEmpty() || !lowerArg(args, "resume_agent_id").isEmpty();
    }

    static boolean isMutatingSwarmBoard(Map<String, Object> args) {
        String action = lowerArg(args, "action");
        return !action.isEmpty() && !SWARM_READ_ACTIONS.contains(action);
    }

    static boolean isMutatingMapReduce(Map<String, Object> args) {
        return "save_selector".equals(lowerArg(args, "action"));
    }

    private static String lowerArg(Map<String, Object> args, String key) {
        if (args == null) {
            return "";
        }
        Object val = args.get(key);
        return val == null ? "" : String.valueOf(val).strip().toLowerCase(Locale.ROOT);
    }
}
