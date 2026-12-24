package com.pilot.core.loop;

import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.Objects;

import com.pilot.core.lint.LintGate;
import com.pilot.core.lint.SiblingHints;
import com.pilot.core.loop.ToolExecutor.OutcomeStatus;
import com.pilot.core.message.ToolCall;
import com.pilot.core.message.ToolNames;
import com.pilot.core.tool.Tool;
import com.pilot.core.tool.ToolPaths;
import com.pilot.core.tool.ToolRegistry;
import com.pilot.core.tool.ToolResults;
import com.pilot.core.tool.WritesFiles;
import com.pilot.core.tool.file.ReadFileTool;
import com.pilot.core.tool.runtime.EditOscillationTracker;
import com.pilot.core.tool.runtime.ToolCallJournal;
import com.pilot.core.tool.runtime.ToolOutputArchiveReference;
import com.pilot.core.verify.VerificationFailureExtractor;

import lombok.extern.slf4j.Slf4j;

/**
 * 工具执行后处理协作者：负责幂等账本重放与持久化、读守卫同步、编辑反馈（Lint / 同目录提示 / 编辑振荡）、
 * 失败摘要提取、长输出归档溢出与结果状态归类
 */
@Slf4j
class ToolExecutorPostProcessor {

    private static final int ARCHIVE_POINTER_MIN_CHARS = 4_000; // 常规结果附加账本存档引用的最小长度阈值

    private final ToolRegistry tools; // 工具注册表，用于协同 ReadFileTool 读守卫
    private final SiblingHints siblingHints = new SiblingHints(); // 本轮同目录写入提示器
    private final EditOscillationTracker fallbackOscillationTracker = new EditOscillationTracker(); // 无 ReadFileTool 时的兜底编辑振荡追踪器

    private volatile LintGate lintGate = LintGate.disabled(); // 写后即时 Lint 门控
    private volatile Path lintWorkspace; // Lint 与验证失败摘要对应的工作区路径
    private volatile ToolCallJournal journal = ToolCallJournal.none(); // 工具调用幂等账本
    private volatile String journalRunId; // 当前绑定账本的运行标识
    private volatile ToolOutputSpillover spillover = ToolOutputSpillover.defaultTemp(); // 无账本时的超长输出溢出目录
    private volatile boolean spilloverWithoutJournal; // 无账本模式下是否显式启用溢出落盘

    ToolExecutorPostProcessor(ToolRegistry tools) {
        this.tools = tools;
    }

    void withLint(LintGate gate, Path workspace) {
        this.lintGate = gate == null ? LintGate.disabled() : gate;
        this.lintWorkspace = workspace;
    }

    void withJournal(String runId, ToolCallJournal journal) {
        this.journalRunId = runId == null || runId.isBlank() ? null : runId;
        this.journal = journal == null ? ToolCallJournal.none() : journal;
    }

    void withSpilloverDir(Path dir) {
        this.spillover = ToolOutputSpillover.under(dir);
        this.spilloverWithoutJournal = dir != null;
    }

    Path spilloverDir() {
        return spillover.baseDir();
    }

    /**
     * 只对写文件类工具尝试幂等重放；命令重跑属于预期行为，绝不重放
     */
    ToolCallJournal.Recorded replay(ToolCall call, Tool tool) {
        if (journalRunId == null || !(tool instanceof WritesFiles)) {
            return null;
        }
        try {
            return journal.replay(journalRunId, call).filter(ToolCallJournal.Recorded::replayable).orElse(null);
        } catch (RuntimeException e) {
            // 账本读写故障不能阻断正常工具执行，退化为不幂等
            return null;
        }
    }

    /**
     * 回放已成功的写文件调用时同步读守卫，防止续跑后再次编辑被误判为未读或外部变更
     */
    void syncReadGuardAfterReplay(Tool tool, ToolCallJournal.Recorded replayed) {
        if (replayed == null || !(tool instanceof WritesFiles)) {
            return;
        }
        if (!(tools.find(ToolNames.READ_FILE).orElse(null) instanceof ReadFileTool reader)) {
            return;
        }
        for (String changed : replayed.changedPaths()) {
            observeIfRegularFile(reader, changed);
        }
    }

    private static void observeIfRegularFile(ReadFileTool reader, String changed) {
        try {
            Path resolved = reader.resolve(changed);
            if (Files.isRegularFile(resolved, LinkOption.NOFOLLOW_LINKS)) reader.guard().observed(resolved);
        } catch (RuntimeException ignored) {
            // 可能已不在工作区内，交由后续读守卫自行判定
        }
    }

    /**
     * 写文件工具成功产生真实改动时写入幂等账本
     */
    void remember(ToolCall call, ToolCallJournal.Recorded replayed, String result, List<String> changedPaths,
        List<String> checks) {
        if (journalRunId == null || replayed != null || changedPaths.isEmpty()
            || !succeeded(result) || blocked(result)) {
            return;
        }
        try {
            journal.record(journalRunId, call, result, changedPaths, checks, true);
        } catch (RuntimeException ignored) {
            // 账本写入失败不影响本次文件修改结果
        }
    }

    /**
     * 回算命令开始时刻并从工具输出和工作区测试报告里提取结构化失败摘要
     */
    VerificationFailureExtractor.FailureDigest extractFailureDigest(String nativeCheck, String primaryResult,
        long startedAtNanos) {
        Instant commandStartedAt =
            Instant.now().minusMillis(Math.max(0L, (System.nanoTime() - startedAtNanos) / 1_000_000L));
        return VerificationFailureExtractor.extract(lintWorkspace, nativeCheck, primaryResult, commandStartedAt);
    }

    /**
     * 写后依次追加 Lint 反馈、浅检查同目录提示，并同步编辑振荡失败计数
     */
    String applyEditFeedback(ToolCall call, boolean invoked, String result, List<String> changedPaths) {
        String updated = appendEditFeedbackNotes(invoked, result, changedPaths);
        return syncEditOscillationTracker(call, updated, changedPaths);
    }

    /**
     * 真正写入成功后，把即时 Lint 诊断和同目录改动提醒拼到结果末尾
     */
    private String appendEditFeedbackNotes(boolean invoked, String result, List<String> changedPaths) {
        if (!invoked || !succeeded(result) || changedPaths.isEmpty()) return result;
        String feedback = lintGate.feedbackAfterEdit(lintWorkspace, changedPaths);
        String updated = feedback.isBlank() ? result : result + "\n\n" + feedback;
        return lintGate.shallowChecksEnabled() ? updated + siblingHints.note(lintWorkspace, changedPaths) : updated;
    }

    /**
     * 对工具观察输出执行账本归档或溢出落盘，超长结果在首次写入历史前定型为可恢复首尾视图
     */
    String archiveObservation(ToolCall call, String result, String postHookSection) {
        if (ToolNames.READ_TOOL_OUTPUT.equals(call.name())) {
            return result;
        }
        boolean archiveReader = ToolNames.COMMAND_LOGS.equals(call.name());
        if (journalRunId == null) {
            if (!spilloverWithoutJournal || !ToolOutputPresenter.shouldCompact(call.name(), result)) {
                return result;
            }
            return spillover.spillWithId("run", call.name(), call.callId(), result).map(spilled -> {
                invalidateCompactedReadView(call);
                return ToolOutputPresenter.present(call.name(), result, postHookSection,
                    ToolOutputSpillover.formatHandle(spilled), "");
            }).orElse(result);
        }

        try {
            journal.recordObservation(journalRunId, call, result);
            if (!Objects.equals(result, journal.observation(journalRunId, call.callId()).orElse(null))) {
                return archiveReader ? result : result + "\n" + ToolOutputArchiveReference.UNARCHIVED_MARKER;
            }
            String archiveRef = "\n[工具输出存档 run_id=" + journalRunId + " call_id=" + call.callId()
                + "；使用 read_tool_output 分页读取，禁止重放原操作]";
            if (ToolOutputPresenter.shouldCompact(call.name(), result)) {
                invalidateCompactedReadView(call);
                // 有账本时以账本为单一存储源，归档引用严格压在末尾供 read_tool_output 恢复
                return ToolOutputPresenter.present(call.name(), result, postHookSection, "", archiveRef);
            }
            if (!archiveReader && (result.length() >= ARCHIVE_POINTER_MIN_CHARS || result.contains("已截断")
                || result.contains("后续日志使用"))) {
                return result + archiveRef;
            }
            return result;
        } catch (RuntimeException ignored) {
            return archiveReader ? result : result + "\n" + ToolOutputArchiveReference.UNARCHIVED_MARKER;
        }
    }

    /**
     * 按输出正文特征与检查退出码把单次结果归类为成功、空、瞬态/永久失败、运行中、拒绝或跳过
     */
    static OutcomeStatus classify(String result, List<String> checks) {
        // 先筛掉空文本、结果不确定、搜索无果以及明确被跳过/拒绝/取消/仍在跑的状态
        if (result == null || result.isBlank()) {
            return OutcomeStatus.EMPTY;
        }
        String value = result.strip();
        if (ToolResults.isResultUnknown(value)) {
            return OutcomeStatus.RESULT_UNKNOWN;
        }
        if (value.contains("未找到网页结果") || value.contains("没有找到网页结果") || value.contains("无搜索结果")) {
            return OutcomeStatus.EMPTY;
        }
        if (ToolResults.isSkipped(value)) {
            return OutcomeStatus.SKIPPED;
        }
        if (ToolResults.isDenied(value)) {
            return OutcomeStatus.DENIED;
        }
        if (value.contains("状态: RUNNING") || value.contains("状态: STOPPING")) {
            return OutcomeStatus.RUNNING;
        }
        if (value.contains("状态: CANCELLED") || value.contains("状态: TIMED_OUT")) {
            return OutcomeStatus.CANCELLED;
        }

        // ERROR 正文里区分超时/限流/5xx 等可重试瞬态错与常规硬错误；正文没报错但检查行非 exit 0 也算失败
        if (ToolResults.isError(value)) {
            String lower = value.toLowerCase(Locale.ROOT);
            if (lower.contains("timeout") || lower.contains("timed out") || lower.contains("超时")
                || lower.contains("429") || lower.contains("502") || lower.contains("503") || lower.contains("504")
                || lower.contains("连接") || lower.contains("temporar")) {
                return OutcomeStatus.TRANSIENT_FAILURE;
            }
            return OutcomeStatus.PERMANENT_FAILURE;
        }
        if (checks != null && checks.stream().anyMatch(check -> !check.matches(".+ → exit 0"))) {
            return OutcomeStatus.PERMANENT_FAILURE;
        }
        return OutcomeStatus.SUCCESS;
    }

    static List<String> singleton(String value) {
        return value == null || value.isBlank() ? List.of() : List.of(value.strip());
    }

    static List<String> normalized(List<String> values) {
        return values == null ? List.of()
            : values.stream().filter(value -> value != null && !value.isBlank()).map(String::strip).distinct().toList();
    }

    static void addUnique(List<String> values, String value) {
        if (value != null && !value.isBlank() && !values.contains(value.strip())) {
            values.add(value.strip());
        }
    }

    static boolean succeeded(String result) {
        return result != null && !ToolResults.isError(result);
    }

    /**
     * 权限拒绝、用户拒绝与控制信号跳过都视为未执行，不计入改动也不计入验证记录
     */
    static boolean blocked(String result) {
        return ToolResults.isDenied(result) || ToolResults.isSkipped(result);
    }

    /**
     * 首尾定型省略 read_file 中间行时清空已交付视图，防止后续补读被误判为完整覆盖
     */
    private void invalidateCompactedReadView(ToolCall call) {
        if (!ToolNames.READ_FILE.equals(call.name()) || call.args() == null) {
            return;
        }
        Object rawPath = call.args().get("path");
        if (!(rawPath instanceof String pathText) || pathText.isBlank()) {
            return;
        }
        if (!(tools.find(ToolNames.READ_FILE).orElse(null) instanceof ReadFileTool reader)) {
            return;
        }
        try {
            reader.guard().invalidateDeliveredView(reader.resolve(pathText));
        } catch (RuntimeException ignored) {
            // 只读附件或非工作区路径未登记工作区 ReadGuard
        }
    }

    /**
     * 经 EditOscillationTracker 统一追踪编辑失败并在重读或写入成功时清零，避免与 apply_patch 内置提示重复
     */
    private String syncEditOscillationTracker(ToolCall call, String result, List<String> changedPaths) {
        String name = call.name();
        EditOscillationTracker tracker = activeOscillationTracker();
        // 成功重读文件或成功改完文件，说明模型已经拿到了最新上下文，把该文件的连续失败计数清零
        if (ToolNames.READ_FILE.equals(name) && succeeded(result)) {
            clearTrackerFailuresForCall(tracker, call);
            return result;
        }
        if (!ToolNames.EDIT_FILE.equals(name) && !ToolNames.APPLY_PATCH.equals(name)) {
            return result;
        }
        if (succeeded(result)) {
            for (String changed : changedPaths) {
                tracker.clearPatchFailures(resolveTrackerPath(changed));
            }
            clearTrackerFailuresForCall(tracker, call);
            return result;
        }

        // 缺参报错、已附过振荡警告，或非 edit_file 失败不重复累加，只在 edit_file 连续失手达阈值时给提示
        if (result != null && result.startsWith("ERROR: 缺少参数")) {
            return result;
        }
        if (result != null && result.contains(EditOscillationTracker.PATCH_FAILURE_MARKER)) {
            return result;
        }
        if (!ToolNames.EDIT_FILE.equals(name)) {
            return result;
        }
        String key = editTargetKey(call);
        Path resolved = resolveTrackerPath(key);
        int streak = tracker.recordPatchFailure(resolved);
        if (streak >= EditOscillationTracker.PATCH_FAILURE_WARN_THRESHOLD) {
            return result + "\n\n" + EditOscillationTracker.formatEditFailureWarning(key, streak,
                tools.names().contains(ToolNames.EDIT_FILE));
        }
        return result;
    }

    /**
     * 优先复用挂在 ReadFileTool.guard() 上的振荡追踪器，确保 read_file 和 edit_file 共用同一份计数
     */
    private EditOscillationTracker activeOscillationTracker() {
        if (tools.find(ToolNames.READ_FILE).orElse(null) instanceof ReadFileTool reader) {
            return EditOscillationTracker.forGuard(reader.guard());
        }
        return fallbackOscillationTracker;
    }

    /**
     * 按本次调用涉及的单文件路径或补丁文件列表逐一清零编辑失败计数
     */
    private void clearTrackerFailuresForCall(EditOscillationTracker tracker, ToolCall call) {
        if (call.args() == null) {
            return;
        }
        // 单文件工具看 path 参数，apply_patch 则从补丁文本里拆出所有目标路径逐个清
        Object rawPath = call.args().get("path");
        if (rawPath instanceof String s && !s.isBlank()) {
            tracker.clearPatchFailures(resolveTrackerPath(s.strip()));
        }
        Object rawPatch = call.args().get("patch");
        if (rawPatch instanceof String p) {
            for (String target : ToolPaths.fromPatch(p)) {
                tracker.clearPatchFailures(resolveTrackerPath(target));
            }
        }
    }

    /**
     * 把相对/原始路径归一化成绝对 Path，优先借 ReadFileTool 按工作区解析
     */
    private Path resolveTrackerPath(String rawPath) {
        if (rawPath == null || rawPath.isBlank()) return null;
        Path fromReader = resolveWithReader(rawPath);
        if (fromReader != null) return fromReader;
        if (lintWorkspace != null) return lintWorkspace.resolve(rawPath).toAbsolutePath().normalize();
        return Path.of(rawPath).toAbsolutePath().normalize();
    }

    private Path resolveWithReader(String rawPath) {
        if (!(tools.find(ToolNames.READ_FILE).orElse(null) instanceof ReadFileTool reader)) return null;
        try {
            return reader.resolve(rawPath);
        } catch (RuntimeException e) {
            log.debug("解析追踪路径失败，回退相对路径: {}", rawPath, e);
            return null;
        }
    }

    /**
     * 抽出编辑调用的主目标路径用于告警文案（优先 path，其次 patch 里的首个文件）
     */
    private static String editTargetKey(ToolCall call) {
        if (call.args() == null) return call.name();
        Object path = call.args().get("path");
        if (path instanceof String s && !s.isBlank()) return s.strip();
        Object patch = call.args().get("patch");
        if (!(patch instanceof String p)) return call.name();
        List<String> targets = ToolPaths.fromPatch(p);
        return targets.isEmpty() ? call.name() : targets.getFirst();
    }
}
