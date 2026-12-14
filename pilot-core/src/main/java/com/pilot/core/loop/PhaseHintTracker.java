package com.pilot.core.loop;

import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;

import com.pilot.core.message.ToolCall;
import com.pilot.core.message.ToolNames;

/**
 * 阶段尾部非持久化引导的状态机：管理候选定位提示的存活轮次，并在模型进入探索、
 * 命中候选读取或发生首次编辑后立即清退，避免尾部移位破坏前缀缓存。
 */
final class PhaseHintTracker {
    private static final Set<String> EXPLORE_TOOLS = Set.of(ToolNames.READ_FILE, ToolNames.LIST_DIR,
        ToolNames.SEARCH_TEXT, ToolNames.GLOB_FILES, "code_symbol", "file_outline");

    private record State(String content, int remaining, Set<String> candidates) {
    }

    private final int defaultTurns;
    private volatile State current;

    PhaseHintTracker(int defaultTurns) {
        this.defaultTurns = Math.max(1, defaultTurns);
    }

    void refresh(String hint, Set<String> candidatePaths) {
        if (hint == null || hint.isBlank()) {
            this.current = null;
            return;
        }
        Set<String> normalized = candidatePaths == null ? Set.of() : candidatePaths.stream().filter(Objects::nonNull)
            .map(PhaseHintTracker::normalizePath).filter(p -> !p.isBlank()).collect(Collectors.toUnmodifiableSet());
        this.current = new State(hint.strip(), defaultTurns, normalized);
    }

    void clear() {
        this.current = null;
    }

    boolean hasHint() {
        return current != null;
    }

    String activeContent() {
        State snapshot = current;
        if (snapshot == null || snapshot.remaining() <= 0 || snapshot.content().isBlank()) {
            return "";
        }
        return snapshot.content();
    }

    void consumeTurn() {
        State snapshot = current;
        if (snapshot == null) {
            return;
        }
        int next = snapshot.remaining() - 1;
        current = next > 0 ? new State(snapshot.content(), next, snapshot.candidates()) : null;
    }

    void clearIfExplored(ToolCall call) {
        State snapshot = current;
        if (snapshot == null || call == null) {
            return;
        }
        // 模型只要已经发起有效代码读取或检索（无论是否命中候选清单），首轮预定位提示就已经完成使命，
        // 立即清退可避免无路径任务里尾部提示连续多轮移位破坏前缀缓存。
        if (EXPLORE_TOOLS.contains(call.name())) {
            clear();
            return;
        }
        if (snapshot.candidates().isEmpty() || call.args() == null) {
            return;
        }
        Object raw = call.args().get("path");
        if (raw == null) {
            return;
        }
        String normalized = normalizePath(raw.toString());
        if (!normalized.isBlank() && snapshot.candidates().contains(normalized)) {
            clear();
        }
    }

    static String normalizePath(String path) {
        String value = path == null ? "" : path.strip().replace('\\', '/');
        while (value.startsWith("./")) {
            value = value.substring(2);
        }
        return value;
    }
}
