package com.pilot.core.loop;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.function.Function;
import java.util.function.Predicate;

import com.pilot.core.message.ToolCall;

/**
 * 工具批并行分组规划器：统计连续可并行只读批，以及写目标跨平台词法归一化后互不重叠的并行写批
 */
final class ToolTurnParallelPlanner {

    private ToolTurnParallelPlanner() {
    }

    /**
     * 计算从指定下标起最多可合并为一批并行执行的连续工具数（读批与写批严格分离）
     */
    static int parallelRun(List<ToolCall> calls, int from, ToolTurn.ParallelPolicy policy) {
        if (policy == null || !policy.precheck()) {
            return 1;
        }
        if (policy.parallelSafe().test(calls.get(from))) {
            return countParallelSafe(calls, from, policy.parallelSafe());
        }
        return countDisjointWrites(calls, from, policy.writeTargets());
    }

    private static int countParallelSafe(List<ToolCall> calls, int from, Predicate<ToolCall> parallelSafe) {
        int count = 0;
        for (int index = from; index < calls.size() && count < ToolTurn.MAX_PARALLEL_READS; index++) {
            if (!parallelSafe.test(calls.get(index))) {
                break;
            }
            count++;
        }
        return count;
    }

    /**
     * 向后累积连续写工具：任一工具未声明路径或与已占用路径存在重叠时立即截止
     */
    private static int countDisjointWrites(List<ToolCall> calls, int from,
        Function<ToolCall, Set<String>> writeTargets) {
        if (writeTargets == null) {
            return 1;
        }
        Set<String> first = normalizeTargets(writeTargets.apply(calls.get(from)));
        if (first.isEmpty()) {
            return 1;
        }
        Set<String> claimed = new HashSet<>(first);
        int count = 1;
        for (int index = from + 1; index < calls.size() && count < ToolTurn.MAX_PARALLEL_READS; index++) {
            Set<String> next = normalizeTargets(writeTargets.apply(calls.get(index)));
            if (next.isEmpty() || overlapsAny(claimed, next)) {
                break;
            }
            claimed.addAll(next);
            count++;
        }
        return count;
    }

    /**
     * 对写目标做跨平台安全词法归一化（不查磁盘）；任一路径无法安全判定时返回空集退回串行
     */
    private static Set<String> normalizeTargets(Set<String> raw) {
        if (raw == null || raw.isEmpty()) {
            return Set.of();
        }
        Set<String> normalized = new HashSet<>(raw.size());
        for (String path : raw) {
            String clean = normalizePath(path);
            if (clean == null) {
                return Set.of();
            }
            normalized.add(clean);
        }
        return normalized;
    }

    /**
     * 安全词法归一化单个路径：统一斜杠与小写并折叠重复斜杠及相对段；越界或盘符相对路径返回 null
     */
    private static String normalizePath(String rawPath) {
        if (rawPath == null) {
            return null;
        }
        String clean = rawPath.strip().replace('\\', '/');
        if (clean.isEmpty()) {
            return null;
        }
        String root = "";
        int pos = 0;
        if (clean.length() >= 2 && Character.isLetter(clean.charAt(0)) && clean.charAt(1) == ':') {
            if (clean.length() < 3 || clean.charAt(2) != '/') {
                return null;
            }
            root = Character.toLowerCase(clean.charAt(0)) + ":/";
            pos = 3;
        } else if (clean.startsWith("/")) {
            root = "/";
            pos = 1;
        }

        List<String> segments = new ArrayList<>();
        int len = clean.length();
        while (pos < len) {
            while (pos < len && clean.charAt(pos) == '/') {
                pos++;
            }
            if (pos >= len) {
                break;
            }
            int end = clean.indexOf('/', pos);
            if (end < 0) {
                end = len;
            }
            String part = clean.substring(pos, end);
            pos = end + 1;
            if (".".equals(part)) continue;
            if ("..".equals(part) && segments.isEmpty()) return null;
            if ("..".equals(part)) {
                segments.removeLast();
                continue;
            }
            segments.add(part.toLowerCase(Locale.ROOT));
        }
        if (segments.isEmpty()) {
            return root.isEmpty() ? null : root;
        }
        return root + String.join("/", segments);
    }

    /**
     * 判定两批归一化路径是否存在同路径或父子目录冲突（含根路径 / 与盘符根）
     */
    private static boolean overlapsAny(Set<String> claimed, Set<String> candidates) {
        for (String candidate : candidates) {
            if (overlapsClaimed(claimed, candidate)) return true;
        }
        return false;
    }

    private static boolean overlapsClaimed(Set<String> claimed, String candidate) {
        for (String existing : claimed) {
            if (isSameOrAncestor(existing, candidate) || isSameOrAncestor(candidate, existing)) return true;
        }
        return false;
    }

    private static boolean isSameOrAncestor(String parent, String child) {
        if (parent.equals(child) || "/".equals(parent)) {
            return true;
        }
        return parent.endsWith("/") ? child.startsWith(parent) : child.startsWith(parent + "/");
    }
}
