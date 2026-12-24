package com.pilot.server.workspace;

import java.io.IOException;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.function.Supplier;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import com.pilot.core.message.Message;
import com.pilot.core.plan.PlanItem;
import com.pilot.core.tool.SnapshotSink;
import com.pilot.core.tool.command.CommandChangeTracker;
import com.pilot.kit.util.Checks;
import com.pilot.kit.util.Copies;
import com.pilot.server.attachment.AttachmentReferences;
import com.pilot.server.store.PilotDataDir;
import com.pilot.server.workspace.ChangeService.RunChangeReport;

import tools.jackson.databind.ObjectMapper;

import lombok.EqualsAndHashCode;
import lombok.Getter;
import lombok.Setter;

/**
 * 运行级文件快照门面：写工具与命令落盘前备份原文件，支持按 runId 预览、回滚、撤销回退与崩溃收敛。
 *
 * <p>快照保存在 {@code .pilot/snapshots/{runId}/}，不污染用户仓库；
 * 运行上下文通过 ThreadLocal 绑定，因为工具实例按工作区缓存、跨运行复用。
 */
@Component
public class RunSnapshotService implements SnapshotSink, CommandChangeTracker, AttachmentReferences.Checkpoints {

    private final RunSnapshotStore store; // 快照目录、JSON 持久化与路径安全协作者
    private final RunSnapshotRunTracker runTracker; // 活跃运行上下文与写前后快照协作者
    private final RunSnapshotCommandFallback commandFallback; // 命令级 Shadow Git 降级核对协作者
    private final RunSnapshotCommandTracker commandTracker; // 命令前后文件基线追踪协作者
    private final RunSnapshotCheckpoints checkpoints; // 崩溃收敛与全绿检查点协作者
    private final RunSnapshotRestorer restorer; // 回退预览、执行补偿与撤销点协作者
    private final RunSnapshotRetention retention; // 按龄/配额清理与占用统计协作者

    @Autowired
    public RunSnapshotService(ObjectMapper mapper, PilotDataDir dataDir) {
        this(mapper, Checks.isNotNull(dataDir, "dataDir 不能为空").file("snapshots"),
            new ShadowGitSnapshotStore(dataDir.file("shadow-git"), dataDir.file("snapshots")));
    }

    RunSnapshotService(ObjectMapper mapper, Path root) {
        this(mapper, root, new ShadowGitSnapshotStore(
            Checks.isNotNull(root, "root 不能为空").resolve(RunSnapshotStore.INTERNAL_SHADOW_DIR), root));
    }

    /** 文件写入、命令执行和历史回退需要读写同一份快照记录。 */
    RunSnapshotService(ObjectMapper mapper, Path root, ShadowGitSnapshotStore shadowGit) {
        this.store = new RunSnapshotStore(mapper, root);
        this.runTracker = new RunSnapshotRunTracker(store, shadowGit);
        this.commandFallback = new RunSnapshotCommandFallback(store, shadowGit);
        this.commandTracker = new RunSnapshotCommandTracker(store, shadowGit, commandFallback);
        this.checkpoints = new RunSnapshotCheckpoints(store, shadowGit, commandTracker);
        this.restorer = new RunSnapshotRestorer(store, shadowGit);
        this.retention = new RunSnapshotRetention(store);
    }

    /** 仅测试使用：注入 Shadow Git 后置捕获与 git status 降级桩。 */
    RunSnapshotService withShadowFallbackOverrides(Function<Path, Optional<String>> shadowPostCapture,
        Function<Path, Optional<List<String>>> gitStatus) {
        commandFallback.setOverrides(shadowPostCapture, gitStatus);
        return this;
    }

    public record SnapshotEntry(String path, boolean existed, String originalHash, String completedHash, String root) {
        public SnapshotEntry {
            root = root == null || root.isBlank() ? null : root;
        }

        public SnapshotEntry(String path, boolean existed) {
            this(path, existed, null, null, null);
        }

        public SnapshotEntry(String path, boolean existed, String originalHash) {
            this(path, existed, originalHash, null, null);
        }

        public SnapshotEntry(String path, boolean existed, String originalHash, String completedHash) {
            this(path, existed, originalHash, completedHash, null);
        }
    }

    public record SnapshotMeta(String runId, String workspace, List<SnapshotEntry> files, boolean completed,
        List<String> conflicts, String beforeTree, String afterTree, boolean recovered) {
        public SnapshotMeta {
            conflicts = Copies.list(conflicts);
            beforeTree = beforeTree == null || beforeTree.isBlank() ? null : beforeTree;
            afterTree = afterTree == null || afterTree.isBlank() ? null : afterTree;
        }

        public SnapshotMeta(String runId, String workspace, List<SnapshotEntry> files, boolean completed,
            List<String> conflicts) {
            this(runId, workspace, files, completed, conflicts, null, null, false);
        }
    }

    /** 只保留本轮用户选择，凭证与端点始终在执行时从预设解析。 */
    public record RunSelection(String sessionId, String reasoningEffort, String modelProfileId, boolean boost) {
    }

    /** 独立保存每轮开始时的模型记忆与执行模式，压缩、重复输入和进程重启都不影响定位。 */
    public record ConversationCheckpoint(List<Message> messages, List<PlanItem> plan, String mode, String skill,
        RunSelection selection) {
        public ConversationCheckpoint(List<Message> messages, List<PlanItem> plan, String mode, String skill) {
            this(messages, plan, mode, skill, null);
        }

        public ConversationCheckpoint(List<Message> messages, List<PlanItem> plan) {
            this(messages, plan, null, null);
        }
    }

    public record RollbackReport(String runId, String workspace, List<String> restored, List<String> deleted,
        List<String> failed, List<String> conflicts) {
    }

    /** 回退预览的单文件 Unified Diff 详情（展示从「当前磁盘」回退到「目标检查点」的变化）。 */
    public record FileDiff(String path, String status, int added, int removed, String diff, String note) {
    }

    public record RestorePreview(List<String> files, List<String> conflicts, List<String> unavailable, boolean ready,
        boolean canForce, List<FileDiff> diffs) {
        public RestorePreview {
            files = Copies.list(files);
            conflicts = Copies.list(conflicts);
            unavailable = Copies.list(unavailable);
            diffs = Copies.list(diffs);
        }

        public RestorePreview(List<String> files, List<String> conflicts, List<String> unavailable) {
            this(files, conflicts, unavailable, conflicts.isEmpty() && unavailable.isEmpty(),
                !conflicts.isEmpty() && unavailable.isEmpty(), List.of());
        }

        public RestorePreview(List<String> files, List<String> conflicts, List<String> unavailable, boolean ready) {
            this(files, conflicts, unavailable, ready, !conflicts.isEmpty() && unavailable.isEmpty(), List.of());
        }
    }

    /** 回退前自动创建的撤销点：用于「撤销本次回退」。 */
    public record UndoFile(String path, byte[] beforeRestore, byte[] afterRestore, String beforeHash, String afterHash,
        String root) {
        public UndoFile {
            root = root == null || root.isBlank() ? null : root;
        }

        public UndoFile(String path, byte[] beforeRestore, byte[] afterRestore, String beforeHash, String afterHash) {
            this(path, beforeRestore, afterRestore, beforeHash, afterHash, null);
        }
    }

    public record UndoRecord(String token, String sessionId, String workspace, String preRestoreTree, String createdAt,
        List<UndoFile> files) {
        public UndoRecord {
            files = Copies.list(files);
        }
    }

    public record SnapshotUsage(long bytes, int runCount) {
    }

    public record QuotaPurgeResult(int removedRuns, long reclaimedBytes, long remainingBytes) {
    }

    @Getter
    @Setter
    @EqualsAndHashCode
    static class CommandFile {

        private String hash; // 文件内容或元数据指纹
        private boolean backedUp; // 命令前是否已写入备份副本

        public CommandFile() {
        }

        CommandFile(String hash, boolean backedUp) {
            this.hash = hash;
            this.backedUp = backedUp;
        }

        boolean metadataOnly() {
            return hash != null && hash.startsWith("stat:");
        }
    }

    static Path entryRoot(Path primaryWorkspace, SnapshotEntry entry) {
        return RunSnapshotStore.entryRoot(primaryWorkspace, entry);
    }

    static Path entryTarget(Path primaryWorkspace, SnapshotEntry entry) {
        return RunSnapshotStore.entryTarget(primaryWorkspace, entry);
    }

    static Path storagePath(Path baseDir, SnapshotEntry entry) {
        return RunSnapshotStore.storagePath(baseDir, entry);
    }

    public void saveConversation(String runId, List<Message> messages, List<PlanItem> plan) {
        saveConversation(runId, messages, plan, null, null);
    }

    public void saveConversation(String runId, List<Message> messages, List<PlanItem> plan, String mode, String skill) {
        saveConversation(runId, messages, plan, mode, skill, null);
    }

    public void saveConversation(String runId, List<Message> messages, List<PlanItem> plan, String mode, String skill,
        RunSelection selection) {
        store.saveConversation(runId, messages, plan, mode, skill, selection);
    }

    public ConversationCheckpoint conversation(String runId) {
        return store.conversation(runId);
    }

    /** 附件清理也要查到检查点里保留的消息，免得续跑时找不到附件。 */
    @Override
    public AttachmentReferences.RunCheckpoint load(String runId) {
        ConversationCheckpoint checkpoint = conversation(runId);
        return checkpoint == null ? null : new AttachmentReferences.RunCheckpoint(checkpoint.messages());
    }

    public void bind(String runId, Path workspace) {
        bind(runId, workspace, List.of());
    }

    public void bind(String runId, Path workspace, List<Path> extraRoots) {
        runTracker.bind(runId, workspace, extraRoots);
    }

    public void finish() {
        runTracker.finish(context -> commandTracker.cleanupCommandSnapshots(context.getRunId(), context.getDirectory()));
    }

    public synchronized boolean recoverInterruptedRun(String runId) {
        return checkpoints.recoverInterruptedRun(runId, runTracker::isActive);
    }

    public synchronized int recoverAllInterruptedRuns(Collection<String> runIds) {
        return checkpoints.recoverAllInterruptedRuns(runIds, runTracker::isActive);
    }

    @Override
    public AutoCloseable attachToRun(String runId) {
        return runTracker.attachToRun(runId);
    }

    public void clear() {
        runTracker.clear();
    }

    /** 仅返回本轮写前快照与当前原始字节一致的文件；缺失或越界基线不能证明还原。 */
    public Set<String> restoredPaths() {
        return runTracker.restoredPaths();
    }

    @Override
    public CommandChangeTracker.Handle begin(Path workspace) {
        return begin(workspace, RunSnapshotCommandTracker.COMMAND_BASELINE_BUDGET_NANOS);
    }

    /** 命令可能直接改文件，先等这一轮的起始快照，再给命令单独留一份对照。 */
    CommandChangeTracker.Handle begin(Path workspace, long budgetNanos) {
        runTracker.settleCurrentBaseline();
        return commandTracker.beginTracked(runTracker.currentContext(), workspace, budgetNanos,
            getClass() == RunSnapshotService.class, this::recordCommandFile);
    }

    /** 后台命令可能在另一个线程结束，要按执行时记下的任务号归还变更。 */
    @Override
    public CommandChangeTracker.Result finish(CommandChangeTracker.Handle handle) {
        RunSnapshotRunContext active = handle == null ? null : runTracker.activeContext(handle.runId());
        return commandTracker.finish(handle, active, runTracker::externalChangeForRun, this::recordCommandFile);
    }

    static Optional<List<String>> gitStatusPorcelainPaths(Path workspace, long timeoutMillis) {
        return RunSnapshotCommandFallback.gitStatusPorcelainPaths(workspace, timeoutMillis);
    }

    static List<String> parseGitStatusPorcelainZ(String raw) {
        return RunSnapshotCommandFallback.parseGitStatusPorcelainZ(raw);
    }

    static Set<String> gitIgnoredUntracked(Path workspace, List<String> relativePaths) {
        return RunSnapshotCommandFallback.gitIgnoredUntracked(workspace, relativePaths);
    }

    /** 读取单个文件的基线指纹与备份；读不了时抛出 IOException，由调用方跳过而不放弃整份基线。 */
    CommandFile recordCommandFile(Path file, BasicFileAttributes attributes, Path backupTarget, long[] backedUpBytes)
        throws IOException {
        return commandTracker.defaultRecordCommandFile(file, attributes, backupTarget, backedUpBytes);
    }

    /** 返回本轮首次写入前的文本；新建文件返回 {@code null}，快照缺失或非文本时抛异常。 */
    public String originalText(String relativePath) {
        return runTracker.originalText(relativePath);
    }

    @Override
    public void beforeWrite(Path file) {
        runTracker.beforeWrite(file);
    }

    @Override
    public void afterWrite(Path file) {
        runTracker.afterWrite(file);
    }

    @Override
    public void externalChange(Path file, SnapshotSink.FileSnapshot original) {
        runTracker.externalChangeForRun(null, file, original);
    }

    /** 读取某次运行的文件清单；旧运行或快照已清理时返回 {@code null}。 */
    public SnapshotMeta meta(String runId) {
        return store.meta(runId);
    }

    /** 按完成时的内容读取审阅补丁，旧快照没有这份记录。 */
    public RunChangeReport changes(String runId) {
        return store.changes(runId);
    }

    public synchronized RestorePreview preview(List<String> runIds) {
        return restorer.preview(runIds);
    }

    public synchronized List<HistoryFileChange> historyChanges(List<String> runIds) {
        return historyChanges(runIds, false);
    }

    public synchronized List<HistoryFileChange> historyChanges(List<String> runIds, boolean force) {
        return restorer.historyChanges(runIds, force);
    }

    public synchronized String saveUndoPoint(String sessionId, List<HistoryFileChange> appliedChanges) {
        return restorer.saveUndoPoint(sessionId, appliedChanges);
    }

    public synchronized Optional<UndoRecord> undoPoint(String sessionId) {
        return restorer.undoPoint(sessionId);
    }

    public synchronized List<HistoryFileChange> undoHistoryChanges(String sessionId, String expectedToken,
        boolean force) {
        return restorer.undoHistoryChanges(sessionId, expectedToken, force);
    }

    public synchronized void clearUndoPoint(String sessionId) {
        restorer.clearUndoPoint(sessionId);
    }

    public synchronized Optional<String> captureCheckpoint(Path workspace) {
        return checkpoints.captureCheckpoint(workspace, this::recordCommandFile);
    }

    /** 恢复检查点也是一次写入，前后都要通知本轮的快照记录。 */
    public synchronized boolean restoreCheckpoint(Path workspace, String handle) {
        return checkpoints.restoreCheckpoint(workspace, handle, this::recordCommandFile, this::beforeWrite,
            this::afterWrite);
    }

    /** 单次回退先确认快照还在，再走与多轮回退相同的冲突检查。 */
    public synchronized RollbackReport rollback(String runId) {
        Checks.isTrue(meta(runId) != null, () -> new IllegalArgumentException("没有该运行的回滚快照: " + runId));
        return rollback(List.of(runId));
    }

    public synchronized RollbackReport rollback(List<String> runIds) {
        return restorer.rollback(runIds);
    }

    public static boolean safePath(Path workspace, Path target) throws IOException {
        return RunSnapshotStore.safePath(workspace, target);
    }

    public static void writeContent(Path target, byte[] content) throws IOException {
        RunSnapshotStore.writeContent(target, content);
    }

    static String hash(byte[] content) {
        return RunSnapshotStore.hash(content);
    }

    public int deleteRuns(Collection<String> runIds) {
        return retention.deleteRuns(runIds, runTracker::isActive);
    }

    public int purgeOlderThan(Instant cutoff) {
        return purgeOlderThan(cutoff, Set.of());
    }

    public int purgeOlderThan(Instant cutoff, Set<String> protectedRunIds) {
        return retention.purgeOlderThan(cutoff, protectedRunIds);
    }

    public QuotaPurgeResult purgeToMaxBytes(long maxBytes, Set<String> protectedRunIds) {
        Set<String> protectedSet = protectedRunIds == null ? Set.of() : protectedRunIds;
        return purgeToMaxBytes(maxBytes, protectedSet::contains, () -> () -> {
        });
    }

    public QuotaPurgeResult purgeToMaxBytes(long maxBytes, Predicate<String> isProtectedRun,
        Supplier<AutoCloseable> deleteScope) {
        return retention.purgeToMaxBytes(maxBytes, isProtectedRun, deleteScope);
    }

    public SnapshotUsage snapshotUsage() {
        return retention.snapshotUsage();
    }
}
