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

    private static final Set<String> EXPLORE_TOOLS = Set.of(ToolNames.READ_FILE, ToolNames.LIST_DIR, // 只要模型自己开始读/搜代码，首轮定位提示就功成身退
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

    /** 刷新当前阶段提示并重置存活轮次；传入空提示等同清退 */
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

    /** 取出当前仍在有效轮次内的提示正文，过期或为空时返回空串 */
    String activeContent() {
        State snapshot = current;
        if (snapshot == null || snapshot.getRemaining() <= 0 || snapshot.getContent().isBlank()) {
            return "";
        }
        return snapshot.getContent();
    }

    /** 每完成一轮模型请求扣减一次存活轮次，归零后自动清退 */
    void consumeTurn() {
        State snapshot = current;
        if (snapshot == null) {
            return;
        }
        int next = snapshot.getRemaining() - 1;
        current = next > 0 ? new State(snapshot.getContent(), next, snapshot.getCandidates()) : null;
    }

    /** 观测到探索类工具调用，或任意工具访问了候选路径列表里的文件时，立即清退阶段提示 */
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

    /** 统一为正斜杠并去掉开头 ./，确保候选路径和工具参数能准确比对 */
    static String normalizePath(String path) {
        String value = path == null ? "" : path.strip().replace('\\', '/');
        while (value.startsWith("./")) {
            value = value.substring(2);
        }
        return value;
    }
}
