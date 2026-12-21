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
    public static final String PATCH_FAILURE_MARKER = "[连续补丁失败提示]";
    public static final int PATCH_FAILURE_WARN_THRESHOLD = 2;

    private static final Logger LOGGER = LoggerFactory.getLogger(EditOscillationTracker.class);
    private static final int MAX_HISTORY_STATES = 12;
    private static final int REVERT_THRESHOLD = 2;
    private static final Map<ReadGuard, EditOscillationTracker> BY_GUARD = new WeakHashMap<>();

    private static final class FileHistory {
        private final Deque<String> states = new ArrayDeque<>(MAX_HISTORY_STATES + 1);
        private int consecutiveReverts;
        private int consecutivePatchFailures;

        private boolean recordTransition(String beforeHash, String afterHash) {
            consecutivePatchFailures = 0;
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

        private int recordPatchFailure() {
            consecutivePatchFailures++;
            return consecutivePatchFailures;
        }

        private void clearPatchFailures() {
            consecutivePatchFailures = 0;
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

    /**
     * 记录目标文件的一次补丁应用失败并返回该文件的连续失败次数；
     * 当同一文件随后通过 {@link #recordEdit} 成功落盘或调用 {@link #clear} 时自动归零。
     */
    public int recordPatchFailure(Path file) {
        if (file == null) {
            return 0;
        }
        Path key = normalize(file);
        int[] failures = {0};
        histories.compute(key, (ignored, current) -> {
            FileHistory history = current == null ? new FileHistory() : current;
            failures[0] = history.recordPatchFailure();
            return history;
        });
        return failures[0];
    }

    /** 清零指定文件的连续编辑/补丁失败计数（例如调用 read_file 重新核对原文后），同时保留振荡版本历史。 */
    public void clearPatchFailures(Path file) {
        if (file == null) {
            return;
        }
        Path key = normalize(file);
        histories.computeIfPresent(key, (ignored, history) -> {
            history.clearPatchFailures();
            return history;
        });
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

    public static String formatPatchFailureWarning(String displayPath, int consecutiveFailures, Integer hintLine) {
        String pathLabel = displayPath == null || displayPath.isBlank() ? "目标文件" : "文件 " + displayPath;
        String actionHint = hintLine != null && hintLine > 0
            ? "请立即调用 read_file 查看第 " + hintLine + " 行附近窗口，或改用 @@ -" + hintLine
                + " @@ 并附带候选片段中前后 3 行唯一上下文，切勿继续重试相同的裸 @@ hunk。"
            : "请立即调用 read_file 查看目标行附近窗口，或改用带行号的 @@ -<line> @@ 头并附带候选片段中前后 3 行唯一上下文，切勿继续重试相同的裸 @@ hunk。";
        return PATCH_FAILURE_MARKER + " " + pathLabel + " 已连续 " + consecutiveFailures + " 次补丁失败。" + actionHint;
    }

    public static String formatEditFailureWarning(String displayPath, int consecutiveFailures,
        boolean editFileEnabled) {
        String pathLabel = displayPath == null || displayPath.isBlank() ? "目标文件" : "文件 " + displayPath;
        String recovery = editFileEnabled ? "请先 read_file 精确读取目标行段（或按错误中的匹配行号定位），再改用聚焦的 edit_file 完成修改。"
            : "请先 read_file 精确读取目标行段（或按错误中的匹配行号定位），再拆分为更小、单文件的 apply_patch hunk 完成修改。";
        return PATCH_FAILURE_MARKER + " " + pathLabel + " 已连续编辑失败 " + consecutiveFailures + " 次，不要继续猜原文或重发整份大补丁："
            + recovery;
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
