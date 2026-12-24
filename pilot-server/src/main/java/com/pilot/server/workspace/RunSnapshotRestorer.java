package com.pilot.server.workspace;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import com.pilot.core.multi.UnifiedDiff;
import com.pilot.core.util.Texts;
import com.pilot.kit.util.Checks;
import com.pilot.server.workspace.RunSnapshotService.FileDiff;
import com.pilot.server.workspace.RunSnapshotService.RestorePreview;
import com.pilot.server.workspace.RunSnapshotService.RollbackReport;
import com.pilot.server.workspace.RunSnapshotService.SnapshotEntry;
import com.pilot.server.workspace.RunSnapshotService.SnapshotMeta;
import com.pilot.server.workspace.RunSnapshotService.UndoFile;
import com.pilot.server.workspace.RunSnapshotService.UndoRecord;

import lombok.Getter;
import lombok.Setter;
import lombok.extern.slf4j.Slf4j;

/**
 * 回退计划、预览 Diff 生成、带补偿回滚执行与撤销点管理协作者。
 */
@Slf4j
class RunSnapshotRestorer {

    private static final int MAX_PREVIEW_DIFF_CHARS = 64 * 1024;
    private static final int MAX_PREVIEW_DIFF_FILES = 40;

    private final RunSnapshotStore store; // 快照存储与路径辅助
    private final ShadowGitSnapshotStore shadowGit; // Shadow Git 对象仓

    RunSnapshotRestorer(RunSnapshotStore store, ShadowGitSnapshotStore shadowGit) {
        this.store = Checks.isNotNull(store, "store 不能为空");
        this.shadowGit = shadowGit;
    }

    /** runIds 按时间升序：先合成最终恢复目标，再统一校验整条历史链。 */
    RestorePreview preview(List<String> runIds) {
        RestorePlan plan = prepare(runIds);
        boolean ready = plan.getConflicts().isEmpty() && plan.getUnavailable().isEmpty();
        boolean canForce = !plan.getConflicts().isEmpty() && plan.getUnavailable().isEmpty()
            && plan.getUnsafePaths().isEmpty() && !plan.getActions().isEmpty();
        List<FileDiff> diffs = buildPreviewDiffs(plan.getActions().values());
        return new RestorePreview(List.copyOf(plan.getActions().keySet()), List.copyOf(plan.getConflicts()),
            List.copyOf(plan.getUnavailable()), ready, canForce, diffs);
    }

    /** 给历史回退准备每个文件的现状和目标内容，实际写入留给调用方。 */
    List<HistoryFileChange> historyChanges(List<String> runIds, boolean force) {
        RestorePlan plan = prepare(runIds);
        Checks.isTrue(plan.getUnavailable().isEmpty() && plan.getUnsafePaths().isEmpty(),
            () -> new IllegalStateException("检查点文件不可用或路径不安全，无法回退，请重新预览"));
        Checks.isTrue(force || plan.getConflicts().isEmpty(),
            () -> new IllegalStateException("检查点文件已变化或不可用，请重新预览"));
        return plan.getActions().values().stream()
            .map(action -> new HistoryFileChange(action.getWorkspace(), action.getTarget(), action.getPrevious(),
                action.getContent()))
            .toList();
    }

    /** 一次回退可能跨多轮修改，先把所有文件检查一遍再动手。 */
    RollbackReport rollback(List<String> runIds) {
        RestorePlan plan = prepare(runIds);
        String runId = runIds.isEmpty() ? null : runIds.getFirst();
        List<String> restored = new ArrayList<>();
        List<String> deleted = new ArrayList<>();
        List<String> failed = new ArrayList<>(plan.getUnavailable());
        // 事先发现冲突或备份缺失，整批都不写。
        if (!plan.getConflicts().isEmpty() || !failed.isEmpty()) {
            return new RollbackReport(runId, plan.getWorkspace(), restored, deleted, failed,
                List.copyOf(plan.getConflicts()));
        }
        List<RestoreAction> applied = new ArrayList<>();
        for (RestoreAction action : plan.getActions().values()) {
            if (!applyRestoreAction(action, plan, applied, restored, deleted, failed)) break;
        }
        if (!plan.getConflicts().isEmpty() || !failed.isEmpty()) {
            // 中途遇到问题，按相反顺序尽量还原已经写过的文件。
            compensateApplied(applied, failed);
            restored.clear();
            deleted.clear();
        }
        return new RollbackReport(runId, plan.getWorkspace(), restored, deleted, failed,
            List.copyOf(plan.getConflicts()));
    }

    /** 成功写入或删除的文件要单独记下，下一步出错时才能逐个还原。 */
    private static boolean applyRestoreAction(RestoreAction action, RestorePlan plan, List<RestoreAction> applied,
        List<String> restored, List<String> deleted, List<String> failed) {
        try {
            // 从预览到点击确认之间文件可能又改了，动手前再对一次路径和内容。
            if (!RunSnapshotStore.safePath(action.getWorkspace(), action.getTarget())
                || !Objects.equals(RunSnapshotStore.hashIfRegularFile(action.getTarget()),
                    action.getCurrentHash())) {
                plan.getConflicts().add(action.getPath());
                return false;
            }
            RunSnapshotStore.writeContent(action.getTarget(), action.getContent());
            applied.add(action);
            (action.getContent() == null ? deleted : restored).add(action.getPath());
            return true;
        } catch (IOException e) {
            log.warn("回滚 {} 失败", action.getPath(), e);
            failed.add(action.getPath());
            return false;
        }
    }

    /** 给这次回退存一份反向操作，用户后悔时还能找回回退前的内容。 */
    String saveUndoPoint(String sessionId, List<HistoryFileChange> appliedChanges) {
        if (sessionId == null || sessionId.isBlank() || appliedChanges == null || appliedChanges.isEmpty()) {
            return null;
        }
        Path workspace = appliedChanges.getFirst().root().toAbsolutePath().normalize();
        String preRestoreTree =
            shadowGit != null && shadowGit.isAvailable() ? shadowGit.captureTree(workspace).orElse(null) : null;
        String token = "undo_" + UUID.randomUUID().toString().substring(0, 12);
        List<UndoFile> files = new ArrayList<>(appliedChanges.size());
        for (HistoryFileChange change : appliedChanges) {
            // 各文件可能来自不同工作目录，主目录以外的文件要额外记下根路径。
            Path entryRoot = change.root().toAbsolutePath().normalize();
            String rel = entryRoot.relativize(change.target()).toString().replace('\\', '/');
            String rootValue = entryRoot.equals(workspace) ? null : entryRoot.toString();
            files.add(new UndoFile(rel, change.before(), change.after(), RunSnapshotStore.hash(change.before()),
                RunSnapshotStore.hash(change.after()), rootValue));
        }
        UndoRecord record =
            new UndoRecord(token, sessionId, workspace.toString(), preRestoreTree, Instant.now().toString(), files);
        try {
            // 只有撤销记录写入成功，才能把本次编号交给界面使用。
            RunSnapshotStore.writeContent(store.undoFile(sessionId), store.getMapper().writeValueAsBytes(record));
            return token;
        } catch (IOException e) {
            log.warn("保存回退撤销点失败 {}", sessionId, e);
            return null;
        }
    }

    /** 取当前会话最后一次回退留下的撤销记录。 */
    Optional<UndoRecord> undoPoint(String sessionId) {
        if (sessionId == null || sessionId.isBlank()) {
            return Optional.empty();
        }
        Path file = store.undoFile(sessionId);
        // 不跟随链接，找不到可用记录就按没有撤销点处理。
        if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) {
            return Optional.empty();
        }
        try {
            return Optional.of(store.getMapper().readValue(Files.readString(file), UndoRecord.class));
        } catch (IOException e) {
            log.warn("读取回退撤销点失败 {}", sessionId, e);
            return Optional.empty();
        }
    }

    /** 撤销回退时，目标是恢复到用户点击回退之前。 */
    List<HistoryFileChange> undoHistoryChanges(String sessionId, String expectedToken, boolean force) {
        UndoRecord record = undoPoint(sessionId).orElseThrow(() -> new IllegalStateException("没有可撤销的代码回退记录"));
        // 用户可能在另一个窗口又回退了一次，旧按钮不能误撤新操作。
        Checks.isTrue(expectedToken == null || expectedToken.isBlank() || expectedToken.equals(record.token()),
            () -> new IllegalStateException("撤销点已过期，请刷新后重试"));
        Path workspace = Path.of(record.workspace()).toAbsolutePath().normalize();
        List<HistoryFileChange> changes = new ArrayList<>(record.files().size());
        for (UndoFile file : record.files()) {
            Path entryRoot = file.root() == null ? workspace : Path.of(file.root()).toAbsolutePath().normalize();
            Path target = entryRoot.resolve(file.path()).normalize();
            try {
                Checks.isTrue(RunSnapshotStore.safePath(entryRoot, target),
                    () -> new IllegalStateException("撤销目标路径不安全：" + file.path()));
                // 除非明确强制覆盖，回退之后又编辑过的文件要先让用户确认。
                String currentHash = RunSnapshotStore.hashIfRegularFile(target);
                Checks.isTrue(force || Objects.equals(currentHash, file.afterHash()),
                    () -> new IllegalStateException("文件 " + file.path() + " 在回退后已被再次修改，拒绝自动覆盖"));
                // 把现在的内容也传出去，后续写到一半失败时还可以还原。
                byte[] currentBytes = currentHash == null ? null : Files.readAllBytes(target);
                changes.add(new HistoryFileChange(entryRoot, target, currentBytes, file.beforeRestore()));
            } catch (IOException e) {
                throw new UncheckedIOException("准备撤销回退文件失败: " + file.path(), e);
            }
        }
        return List.copyOf(changes);
    }

    void clearUndoPoint(String sessionId) {
        if (sessionId == null || sessionId.isBlank()) {
            return;
        }
        try {
            Files.deleteIfExists(store.undoFile(sessionId));
        } catch (IOException e) {
            log.warn("清理回退撤销点失败 {}", sessionId, e);
        }
    }

    /** 把多轮快照合成一次回退，先记录要写什么，暂不改文件。 */
    private RestorePlan prepare(List<String> runIds) {
        RestorePlan plan = new RestorePlan();
        Map<String, String> lastHash = new LinkedHashMap<>();
        Path workspace = null;
        for (String runId : runIds) {
            // 快照缺失、还没写完或中途换过工作区，都不能放心地一起还原。
            SnapshotMeta meta = store.meta(runId);
            if (meta == null || !meta.completed()) {
                plan.getUnavailable().add("检查点不完整或已过期: " + runId);
                continue;
            }
            plan.getConflicts().addAll(meta.conflicts());
            Path runWorkspace = Path.of(meta.workspace()).toAbsolutePath().normalize();
            if (workspace == null) {
                workspace = runWorkspace;
                plan.setWorkspace(workspace.toString());
            } else if (!workspace.equals(runWorkspace)) {
                plan.getUnavailable().add("所选消息之后切换过工作区，无法一起回退代码");
                continue;
            }
            collectRunRestoreActions(runId, workspace, meta, lastHash, plan);
        }
        // 文件要能和最后一轮结束时对上，否则之后可能又有人动过。
        for (RestoreAction action : plan.getActions().values()) {
            if (!Objects.equals(action.getCurrentHash(), lastHash.get(action.getPath()))) {
                plan.getConflicts().add(action.getPath());
            }
        }
        return plan;
    }

    private void collectRunRestoreActions(String runId, Path workspace, SnapshotMeta meta, Map<String, String> lastHash,
        RestorePlan plan) {
        Path backupRoot = store.runDirectory(runId).resolve(RunSnapshotStore.FILES_DIR);
        for (SnapshotEntry entry : meta.files()) {
            collectEntryRestoreAction(workspace, backupRoot, entry, lastHash, plan);
        }
    }

    /** 同一个文件只恢复到第一轮之前，但每一轮的前后内容都要接得上。 */
    private static void collectEntryRestoreAction(Path workspace, Path backupRoot, SnapshotEntry entry,
        Map<String, String> lastHash, RestorePlan plan) {
        Path entryRoot = RunSnapshotStore.entryRoot(workspace, entry);
        Path target = RunSnapshotStore.entryTarget(workspace, entry);
        try {
            if (!RunSnapshotStore.safePath(entryRoot, target)) {
                plan.getConflicts().add(entry.path());
                plan.getUnsafePaths().add(entry.path());
                return;
            }
            if (lastHash.containsKey(entry.path())
                && !Objects.equals(lastHash.get(entry.path()), entry.originalHash())) {
                // 两轮之间有人改过同一文件，恢复首轮快照会覆盖这些修改
                plan.getConflicts().add(entry.path());
            }
            lastHash.put(entry.path(), entry.completedHash());
            if (plan.getActions().containsKey(entry.path())) return;
            registerRestoreAction(backupRoot, entryRoot, target, entry, plan);
        } catch (IOException e) {
            plan.getUnavailable().add(entry.path());
        }
    }

    /** 先验证旧备份，再留一份当前内容，以便写入失败时撤回。 */
    private static void registerRestoreAction(Path backupRoot, Path entryRoot, Path target, SnapshotEntry entry,
        RestorePlan plan) throws IOException {
        Path backup = RunSnapshotStore.storagePath(backupRoot, entry);
        byte[] content = entry.existed() && Files.isRegularFile(backup) ? Files.readAllBytes(backup) : null;
        // 原来存在的文件必须能取回对应版本，备份缺失不能当成要删除。
        if (entry.existed()
            && (content == null || !Objects.equals(RunSnapshotStore.hash(content), entry.originalHash()))) {
            plan.getUnavailable().add(entry.path());
            return;
        }
        if (Files.exists(target) && Files.size(target) > RunSnapshotStore.MAX_SNAPSHOT_BYTES) {
            plan.getUnavailable().add(entry.path() + "（当前文件超过 8MB）");
            return;
        }
        // 保留当前指纹供写前复查，同时保存原始字节供失败时还原。
        String currentHash = RunSnapshotStore.hashIfRegularFile(target);
        byte[] previous = currentHash == null ? null : Files.readAllBytes(target);
        plan.getActions().put(entry.path(),
            new RestoreAction(entry.path(), entryRoot, target, content, currentHash, previous));
    }

    /** 中途失败时反向补偿已写入文件，但绝不覆盖期间被其他编辑器改动的内容。 */
    private static void compensateApplied(List<RestoreAction> applied, List<String> failed) {
        for (RestoreAction action : applied.reversed()) {
            compensateSingle(action, failed);
        }
    }

    /** 只有文件仍是刚才写入的版本时，才可以覆盖回旧内容。 */
    private static void compensateSingle(RestoreAction action, List<String> failed) {
        try {
            boolean unchanged = RunSnapshotStore.safePath(action.getWorkspace(), action.getTarget())
                && Objects.equals(RunSnapshotStore.hashIfRegularFile(action.getTarget()),
                    RunSnapshotStore.hash(action.getContent()));
            if (!unchanged) {
                failed.add(action.getPath());
                return;
            }
            RunSnapshotStore.writeContent(action.getTarget(), action.getPrevious());
        } catch (IOException e) {
            failed.add(action.getPath());
        }
    }

    /** 预览按“当前内容变成目标内容”的方向生成，和原始改动方向相反。 */
    private static List<FileDiff> buildPreviewDiffs(Collection<RestoreAction> actions) {
        if (actions == null || actions.isEmpty()) {
            return List.of();
        }
        List<FileDiff> diffs = new ArrayList<>();
        int remainingChars = MAX_PREVIEW_DIFF_CHARS;
        for (RestoreAction action : actions) {
            if (diffs.size() >= MAX_PREVIEW_DIFF_FILES) {
                break;
            }
            // 旧版不存在就要删除，当前不存在则要重建。
            String status = action.getContent() == null ? "delete"
                : action.getPrevious() == null ? "recreate" : "restore";
            String currentText = decodePreviewText(action.getPrevious());
            String targetText = decodePreviewText(action.getContent());
            boolean currentBinary = action.getPrevious() != null && currentText == null;
            boolean targetBinary = action.getContent() != null && targetText == null;
            // 任一侧无法按文本读取都只显示说明，别把它误画成整份新增或删除。
            if (currentBinary || targetBinary) {
                diffs.add(new FileDiff(action.getPath(), status, 0, 0, "", "二进制或超出预览上限文件"));
                continue;
            }
            String patch = action.getContent() == null ? UnifiedDiff.deleteFile(action.getPath(), currentText)
                : UnifiedDiff.create(action.getPath(), currentText, targetText);
            if (patch.isEmpty()) {
                diffs.add(new FileDiff(action.getPath(), status, 0, 0, "", "内容与检查点一致"));
                continue;
            }
            // 先算真实增删行数，剩余的展示空间只影响能看到多少补丁。
            int[] stats = UnifiedDiff.countChanges(patch);
            String note = null;
            if (patch.length() <= remainingChars) {
                remainingChars -= patch.length();
            } else if (remainingChars > 256) {
                patch = patch.substring(0, remainingChars) + "\n...（差异过长已截断）";
                remainingChars = 0;
                note = "预览差异已截断";
            } else {
                // 只剩一点空间时不再截出零碎的补丁，仍保留文件名和统计。
                patch = "";
                note = "预览总长度已达上限，省略逐行补丁";
            }
            diffs.add(new FileDiff(action.getPath(), status, stats[0], stats[1], patch, note));
        }
        return List.copyOf(diffs);
    }

    /** 太大、不是文本或不能完整解码的文件都改用说明代替逐行预览。 */
    private static String decodePreviewText(byte[] bytes) {
        if (bytes == null || bytes.length > ChangeService.MAX_TEXT_PREVIEW_BYTES || Texts.isBinary(bytes)) {
            return null;
        }
        try {
            return StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString();
        } catch (CharacterCodingException e) {
            return null;
        }
    }

    @Getter
    private static class RestoreAction {

        private final String path; // 条目展示路径
        private final Path workspace; // 所属根目录
        private final Path target; // 目标文件绝对路径
        private final byte[] content; // 目标检查点字节（null 表示删除）
        private final String currentHash; // 计划阶段读到的磁盘哈希
        private final byte[] previous; // 计划阶段读到的当前磁盘字节

        RestoreAction(String path, Path workspace, Path target, byte[] content, String currentHash, byte[] previous) {
            this.path = path;
            this.workspace = workspace;
            this.target = target;
            this.content = content;
            this.currentHash = currentHash;
            this.previous = previous;
        }
    }

    @Getter
    @Setter
    private static class RestorePlan {

        private String workspace; // 主工作区路径
        private final Map<String, RestoreAction> actions = new LinkedHashMap<>(); // 待恢复动作表
        private final Set<String> conflicts = new LinkedHashSet<>(); // 冲突文件集合
        private final Set<String> unavailable = new LinkedHashSet<>(); // 不可用检查点或文件集合
        private final Set<String> unsafePaths = new LinkedHashSet<>(); // 越界或符号链接路径集合
    }
}
