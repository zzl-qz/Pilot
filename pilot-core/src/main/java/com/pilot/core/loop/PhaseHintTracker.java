package com.pilot.core.loop;

import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;

import com.pilot.core.message.ToolCall;
import com.pilot.core.message.ToolNames;

import lombok.Getter;

/**
 * 阶段尾部非持久化引导状态机：管理候选定位提示的存活轮次，并在模型发起探索读取或命中候选路径后立即清退
 */
class PhaseHintTracker {

    private static final Set<String> EXPLORE_TOOLS = Set.of(ToolNames.READ_FILE, ToolNames.LIST_DIR,
        ToolNames.SEARCH_TEXT, ToolNames.GLOB_FILES, "code_symbol", "file_outline");

    /**
     * 当前生效的阶段提示不可变快照
     */
    @Getter
    private static class State {

        private final String content; // 引导提示正文
        private final int remaining; // 剩余可注入轮次
        private final Set<String> candidates; // 归一化后的候选路径集合

        private State(String content, int remaining, Set<String> candidates) {
            this.content = content;
            this.remaining = remaining;
            this.candidates = candidates;
        }
    }

    private final int defaultTurns; // 每次刷新提示时的默认存活轮次
    private volatile State current; // 当前激活的阶段提示快照

    PhaseHintTracker(int defaultTurns) {
        this.defaultTurns = Math.max(1, defaultTurns);
    }

    void refresh(String hint, Set<String> candidatePaths) {
        if (hint == null || hint.isBlank()) {
            this.current = null;
            return;
        }
        Set<String> normalized = candidatePaths == null ? Set.of()
            : candidatePaths.stream().filter(Objects::nonNull).map(PhaseHintTracker::normalizePath)
                .filter(p -> !p.isBlank()).collect(Collectors.toUnmodifiableSet());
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
        if (snapshot == null || snapshot.getRemaining() <= 0 || snapshot.getContent().isBlank()) {
            return "";
        }
        return snapshot.getContent();
    }

    void consumeTurn() {
        State snapshot = current;
        if (snapshot == null) {
            return;
        }
        int next = snapshot.getRemaining() - 1;
        current = next > 0 ? new State(snapshot.getContent(), next, snapshot.getCandidates()) : null;
    }

    void clearIfExplored(ToolCall call) {
        State snapshot = current;
        if (snapshot == null || call == null) {
            return;
        }
        // 模型已发起有效代码读取或检索时立即清退首轮定位提示，避免尾部移位破坏前缀缓存
        if (EXPLORE_TOOLS.contains(call.name())) {
            clear();
            return;
        }
        if (snapshot.getCandidates().isEmpty() || call.args() == null) {
            return;
        }
        Object raw = call.args().get("path");
        if (raw == null) {
            return;
        }
        String normalized = normalizePath(raw.toString());
        if (!normalized.isBlank() && snapshot.getCandidates().contains(normalized)) {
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
