package com.pilot.core.tool.runtime;

import com.pilot.core.util.Sha256;
import lombok.extern.slf4j.Slf4j;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Map;
import java.util.WeakHashMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;

/**
 * 编辑振荡守卫：按规范化文件路径维护最近内容 SHA-256 摘要环，
 * 捕获成功写入却反复在相同版本间来回切换（如 A→B→A→B）的无效振荡并给出事实提醒
 */
@Slf4j
public class EditOscillationTracker {

    public static final String OSCILLATION_MARKER = "[编辑振荡提示]"; // 振荡告警前缀标记
    public static final String PATCH_FAILURE_MARKER = "[连续补丁失败提示]"; // 连续补丁失败告警前缀标记
    public static final int PATCH_FAILURE_WARN_THRESHOLD = 2; // 触发连续补丁失败提醒的次数阈值

    private static final int MAX_HISTORY_STATES = 12; // 单文件保留的最近内容摘要环容量
    private static final int REVERT_THRESHOLD = 2; // 连续回退到历史版本的振荡告警阈值
    private static final Map<ReadGuard, EditOscillationTracker> BY_GUARD = new WeakHashMap<>(); // 会话级 ReadGuard 绑定表

    private final ConcurrentMap<Path, FileHistory> histories = new ConcurrentHashMap<>(); // 规范化路径 -> 编辑版本与失败计数历史

    private static class FileHistory {
        private final Deque<String> states = new ArrayDeque<>(MAX_HISTORY_STATES + 1); // 近期落盘内容 SHA-256 摘要环
        private int consecutiveReverts; // 连续命中历史版本的回退次数
        private int consecutivePatchFailures; // 连续补丁/编辑失败次数

        // 记录一次成功落盘的 before -> after 状态迁移，并清零连续补丁失败计数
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

        // 新摘要曾在历史环中出现过就累加回退计数，否则说明在往前推进并清零
        private void advanceState(String hash) {
            if (states.contains(hash)) {
                consecutiveReverts++;
            } else {
                consecutiveReverts = 0;
            }
            appendState(hash);
        }

        // 写入环形队列尾部，超过 12 个版本淘汰最旧摘要
        private void appendState(String hash) {
            states.addLast(hash);
            while (states.size() > MAX_HISTORY_STATES) {
                states.removeFirst();
            }
        }
    }

    /**
     * 为同一会话的 {@link ReadGuard} 返回共享振荡追踪器：多个写工具共享同一 {@link ReadTracker} 时
     * 跨工具切换的 A→B→A→B 振荡同样会被捕获；测试用匿名实现或 null 各自独立避免串扰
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
     * 记录一次已成功落盘的文本变更；当目标文件连续回退到近期历史版本达到阈值时返回 true
     */
    public boolean recordEdit(Path file, String beforeContent, String afterContent) {
        if (file == null || beforeContent == null || afterContent == null) {
            return false;
        }

        // 先算前后内容 SHA-256，内容没变化不算一次编辑，有变化则原子推进该文件的版本环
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
     * 记录目标文件的一次补丁应用失败并返回连续失败次数；成功落盘或 {@link #clear} 后自动归零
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

    /**
     * 清零指定文件的连续编辑/补丁失败计数（如 read_file 重新核对后），保留振荡版本历史
     */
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

    /**
     * 清理指定文件的历史记录（如文件被删除后避免后续重建误报）
     */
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

    // 格式化连续补丁失败时的纠偏提示（若定位到候选行号则直接给出带行号的 @@ 建议）
    public static String formatPatchFailureWarning(String displayPath, int consecutiveFailures, Integer hintLine) {
        String pathLabel = formatPathLabel(displayPath);
        String actionHint = hintLine != null && hintLine > 0
                ? "请立即调用 read_file 查看第 " + hintLine + " 行附近窗口，或改用 @@ -" + hintLine
                        + " @@ 并附带候选片段中前后 3 行唯一上下文，切勿继续重试相同的裸 @@ hunk。"
                : "请立即调用 read_file 查看目标行附近窗口，或改用带行号的 @@ -<line> @@ 头并附带候选片段中前后 3 行唯一上下文，切勿继续重试相同的裸 @@ hunk。";
        return PATCH_FAILURE_MARKER + " " + pathLabel + " 已连续 " + consecutiveFailures + " 次补丁失败。" + actionHint;
    }

    // 格式化普通编辑工具连续失败时的自纠偏提示
    public static String formatEditFailureWarning(String displayPath, int consecutiveFailures,
                                                  boolean editFileEnabled) {
        String pathLabel = formatPathLabel(displayPath);
        String recovery = editFileEnabled
                ? "请先 read_file 精确读取目标行段（或按错误中的匹配行号定位），再改用聚焦的 edit_file 完成修改。"
                : "请先 read_file 精确读取目标行段（或按错误中的匹配行号定位），再拆分为更小、单文件的 apply_patch hunk 完成修改。";
        return "[自纠偏提示] " + pathLabel + " 已连续编辑失败 " + consecutiveFailures + " 次，不要继续猜原文或重发整份大补丁：" + recovery;
    }

    private static String formatPathLabel(String displayPath) {
        return displayPath == null || displayPath.isBlank() ? "目标文件" : "文件 " + displayPath;
    }

    // 归一化文件路径（存在时尽量解析软链），确保同一文件不同写法共享同一历史环
    private static Path normalize(Path file) {
        Path abs = file.toAbsolutePath().normalize();
        if (!Files.exists(abs)) return abs;
        try {
            return abs.toRealPath();
        } catch (IOException error) {
            log.debug("解析编辑振荡路径失败，回退规范路径: {}", file, error);
            return abs;
        }
    }
}
