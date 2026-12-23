package com.pilot.core.tool.file;

import com.pilot.core.tool.SnapshotSink;
import com.pilot.core.tool.ToolResult;
import com.pilot.core.tool.file.ApplyPatchPlanner.PatchException;
import com.pilot.core.tool.file.ApplyPatchPlanner.PatchPayload;
import com.pilot.core.tool.file.ApplyPatchPlanner.PlannedStep;
import com.pilot.core.tool.runtime.ReadGuard;
import com.pilot.core.util.FileTrees;
import com.pilot.core.workspace.PathValidator;
import com.pilot.kit.util.Checks;
import lombok.Getter;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * 补丁落盘与回滚事务执行器：在每步落盘前后校验外部并发修改，任一步骤失败时逆序安全回滚已提交步骤
 */
class ApplyPatchTransaction {

    private final PathValidator paths; // 工作区路径边界校验器
    private final SnapshotSink snapshots; // 写前/写后文件快照接收器
    private final ReadGuard reads; // 写后文件观察与变更同步守卫

    ApplyPatchTransaction(PathValidator paths, SnapshotSink snapshots, ReadGuard reads) {
        this.paths = paths;
        this.snapshots = snapshots;
        this.reads = reads;
    }

    CommitOutcome commit(List<PlannedStep> plan) {
        List<String> applied = new ArrayList<>();
        List<PlannedStep> committed = new ArrayList<>();
        Set<String> changed = new LinkedHashSet<>();
        try {
            for (PlannedStep step : plan) {
                write(step);
                committed.add(step);
                applied.add(step.getSummary());
                changed.addAll(step.getChanged());
            }
        } catch (IOException | RuntimeException e) {
            List<String> rollbackErrors = rollback(committed);
            if (rollbackErrors.isEmpty()) {
                return CommitOutcome.failed(new ToolResult(
                        "ERROR: 写入失败: " + e.getMessage() + "。已自动回滚本次补丁的全部已写步骤。", List.of(), List.of()));
            }
            String done = applied.isEmpty() ? "没有文件被修改" : "已写入：" + String.join("；", applied);
            return CommitOutcome.failed(new ToolResult("ERROR: 写入失败: " + e.getMessage() + "。" + done + "；部分回滚失败（"
                    + String.join("；", rollbackErrors) + "）。请 read_file 核对当前状态后再继续。", List.copyOf(changed),
                    List.of()));
        }
        return CommitOutcome.succeeded(committed, applied, List.copyOf(changed));
    }

    private void requireUnchanged(Path file, byte[] expected) throws IOException {
        String shown = paths.display(file);
        boolean samePath = paths.resolveWritable(shown).equals(file);
        boolean same = samePath && (expected == null ? Files.notExists(file, LinkOption.NOFOLLOW_LINKS)
                : Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS) && Files.size(file) == expected.length
                        && Arrays.equals(Files.readAllBytes(file), expected));
        Checks.isTrue(same, () -> new PatchException(shown + " 已被外部修改，请先 read_file 核对最新内容"));
    }

    private void write(PlannedStep step) throws IOException {
        PatchPayload payload = step.getPayload();
        switch (step.getKind()) {
            case ADD -> {
                Files.createDirectories(step.getFile().getParent());
                snapshots.beforeWrite(step.getFile());
                requireUnchanged(step.getFile(), null);
                createNewFile(step.getFile(), payload.getEncodedBytes());
                snapshots.afterWrite(step.getFile());
                reads.observed(step.getFile());
                reads.noteWrite();
            }
            case DELETE -> {
                snapshots.beforeWrite(step.getFile());
                requireUnchanged(step.getFile(), payload.getOriginalBytes());
                Files.delete(step.getFile());
                snapshots.afterWrite(step.getFile());
                reads.noteWrite();
            }
            case UPDATE -> writeUpdate(step, payload);
            default -> throw new IllegalStateException("不支持的补丁操作类型：" + step.getKind());
        }
    }

    private void writeUpdate(PlannedStep step, PatchPayload payload) throws IOException {
        if (step.getTarget() == null) {
            snapshots.beforeWrite(step.getFile());
            requireUnchanged(step.getFile(), payload.getOriginalBytes());
            FileTrees.writeAtomic(step.getFile(), payload.getEncodedBytes());
            snapshots.afterWrite(step.getFile());
            reads.observedEdit(step.getFile(), payload.getChanges());
            reads.noteWrite();
            return;
        }
        Files.createDirectories(step.getTarget().getParent());
        snapshots.beforeWrite(step.getFile());
        snapshots.beforeWrite(step.getTarget());
        requireUnchanged(step.getTarget(), null);
        createNewFile(step.getTarget(), payload.getEncodedBytes());
        try {
            requireUnchanged(step.getFile(), payload.getOriginalBytes());
            Files.delete(step.getFile());
        } catch (IOException | RuntimeException e) {
            requireUnchanged(step.getTarget(), payload.getEncodedBytes());
            Files.deleteIfExists(step.getTarget());
            throw e;
        }
        snapshots.afterWrite(step.getFile());
        snapshots.afterWrite(step.getTarget());
        reads.observed(step.getTarget());
        reads.noteWrite();
    }

    private void createNewFile(Path target, byte[] encodedBytes) throws IOException {
        boolean created = false;
        try (OutputStream out = Files.newOutputStream(target, StandardOpenOption.CREATE_NEW,
                StandardOpenOption.WRITE)) {
            created = true;
            out.write(encodedBytes);
        } catch (IOException e) {
            if (created) {
                Files.deleteIfExists(target);
            }
            throw e;
        }
    }

    private List<String> rollback(List<PlannedStep> committed) {
        List<String> errors = new ArrayList<>();
        for (int i = committed.size() - 1; i >= 0; i--) {
            PlannedStep step = committed.get(i);
            PatchPayload payload = step.getPayload();
            try {
                if (step.getTarget() != null) {
                    requireUnchanged(step.getFile(), null);
                    requireUnchanged(step.getTarget(), payload.getEncodedBytes());
                } else {
                    requireUnchanged(step.getFile(), payload.getEncodedBytes());
                }
                switch (step.getKind()) {
                    case ADD -> {
                        Files.deleteIfExists(step.getFile());
                        snapshots.afterWrite(step.getFile());
                    }
                    case DELETE -> {
                        FileTrees.writeAtomic(step.getFile(), payload.getOriginalBytes());
                        snapshots.afterWrite(step.getFile());
                        reads.observed(step.getFile());
                    }
                    case UPDATE -> {
                        FileTrees.writeAtomic(step.getFile(), payload.getOriginalBytes());
                        snapshots.afterWrite(step.getFile());
                        reads.observed(step.getFile());
                        if (step.getTarget() != null) {
                            Files.deleteIfExists(step.getTarget());
                            snapshots.afterWrite(step.getTarget());
                        }
                    }
                    default -> {
                    }
                }
            } catch (IOException | RuntimeException rollbackError) {
                errors.add(paths.display(step.getFile()) + ": " + rollbackError.getMessage());
            }
        }
        return errors;
    }

    @Getter
    static class CommitOutcome {

        private final List<PlannedStep> committed; // 已成功落盘的步骤列表
        private final List<String> applied; // 已提交步骤的摘要行
        private final List<String> changed; // 受影响的展示路径
        private final ToolResult failureResult; // 失败并处理完回滚后的错误结果，成功时为 null

        private CommitOutcome(List<PlannedStep> committed, List<String> applied, List<String> changed,
                ToolResult failureResult) {
            this.committed = committed;
            this.applied = applied;
            this.changed = changed;
            this.failureResult = failureResult;
        }

        static CommitOutcome succeeded(List<PlannedStep> committed, List<String> applied, List<String> changed) {
            return new CommitOutcome(committed, applied, changed, null);
        }

        static CommitOutcome failed(ToolResult failureResult) {
            return new CommitOutcome(List.of(), List.of(), List.of(), failureResult);
        }

        boolean isFailed() {
            return failureResult != null;
        }
    }
}
