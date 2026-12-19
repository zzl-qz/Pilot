package com.pilot.core.tool.runtime;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Map;
import java.util.WeakHashMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.pilot.core.util.Sha256;

/**
 * 编辑振荡守卫：按规范化文件路径维护最近内容 SHA-256 摘要环，
 * 捕获成功写入却反复在相同版本间来回切换（如 A→B→A→B）的无效振荡并给出事实提醒。
 */
public final class EditOscillationTracker {
    public static final String OSCILLATION_MARKER = "[编辑振荡提示]";

    private static final Logger LOGGER = LoggerFactory.getLogger(EditOscillationTracker.class);
    private static final int MAX_HISTORY_STATES = 12;
    private static final int REVERT_THRESHOLD = 2;
    private static final Map<ReadGuard, EditOscillationTracker> BY_GUARD = new WeakHashMap<>();

    private static final class FileHistory {
        private final Deque<String> states = new ArrayDeque<>(MAX_HISTORY_STATES + 1);
        private int consecutiveReverts;

        private boolean recordTransition(String beforeHash, String afterHash) {
            if (states.isEmpty()) {
                appendState(beforeHash);
                appendState(afterHash);
                consecutiveReverts = 0;
                return false;
            }
            if (!beforeHash.equals(states.peekLast())) {
                advanceState(beforeHash);
            }
            advanceState(afterHash);
            return consecutiveReverts >= REVERT_THRESHOLD;
        }

        private void advanceState(String hash) {
            if (states.contains(hash)) {
                consecutiveReverts++;
            } else {
                consecutiveReverts = 0;
            }
            appendState(hash);
        }

        private void appendState(String hash) {
            states.addLast(hash);
            while (states.size() > MAX_HISTORY_STATES) {
                states.removeFirst();
            }
        }
    }

    private final ConcurrentMap<Path, FileHistory> histories = new ConcurrentHashMap<>();

    /**
     * 为同一会话的 {@link ReadGuard} 返回共享振荡追踪器：当多个写工具共享同一个 {@link ReadTracker} 时，
     * 跨工具切换的 A→B→A→B 振荡同样会被捕获；测试用的匿名 {@link ReadGuard} 或 {@code null} 各自独立，避免测试串扰。
     */
    public static EditOscillationTracker forGuard(ReadGuard guard) {
        if (!(guard instanceof ReadTracker)) {
            return new EditOscillationTracker();
        }
        synchronized (BY_GUARD) {
            return BY_GUARD.computeIfAbsent(guard, ignored -> new EditOscillationTracker());
        }
    }

    /**
     * 记录一次已成功落盘的文本变更；当目标文件连续回退到近期已出现过的精确内容版本达到阈值（A→B→A→B）时返回 {@code true}。
     */
    public boolean recordEdit(Path file, String beforeContent, String afterContent) {
        if (file == null || beforeContent == null || afterContent == null) {
            return false;
        }
        String beforeHash = Sha256.hex(beforeContent);
        String afterHash = Sha256.hex(afterContent);
        if (beforeHash.equals(afterHash)) {
            return false;
        }
        Path key = normalize(file);
        boolean[] oscillating = {false};
        histories.compute(key, (ignored, current) -> {
            FileHistory history = current == null ? new FileHistory() : current;
            oscillating[0] = history.recordTransition(beforeHash, afterHash);
            return history;
        });
        return oscillating[0];
    }

    /** 清理指定文件的历史记录（例如文件被删除后避免后续重建误报）。 */
    public void clear(Path file) {
        if (file == null) {
            return;
        }
        histories.remove(normalize(file));
    }

    public static String formatWarning(String displayPath) {
        return OSCILLATION_MARKER + " 文件 " + displayPath
            + " 的内容在最近几次编辑中反复在相同版本间来回切换（A→B→A→B）。请先用 git_diff 或 read_file 查看完整上下文与报错根因，切勿继续来回改写同一片段。";
    }

    private static Path normalize(Path file) {
        Path abs = file.toAbsolutePath().normalize();
        if (Files.exists(abs)) {
            try {
                return abs.toRealPath();
            } catch (IOException error) {
                LOGGER.debug("解析编辑振荡路径失败，回退规范路径: {}", file, error);
            }
        }
        return abs;
    }
}
