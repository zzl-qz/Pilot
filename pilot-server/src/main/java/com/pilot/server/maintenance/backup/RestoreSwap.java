package com.pilot.server.maintenance.backup;

import java.io.IOException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.List;

import com.pilot.kit.util.Checks;
import com.pilot.kit.util.Copies;

import tools.jackson.databind.ObjectMapper;

import lombok.Getter;
import lombok.Setter;

/**
 * 持久化切换日志并执行可回滚目录切换，进程在任一次重命名后中断均可按记录还原。
 */
class RestoreSwap {

    @Getter
    @Setter
    static class Step {

        private String destination; // 最终目标路径
        private String staging; // 暂存新数据路径（空串表示仅备份移除旧文件）
        private String previous; // 旧数据保留路径
        private boolean existed; // 切换前目标是否已存在

        Step() {
        }

        Step(String destination, String staging, String previous, boolean existed) {
            this.destination = destination;
            this.staging = staging;
            this.previous = previous;
            this.existed = existed;
        }

        Step(Path destination, Path staging, Path previous) {
            this(destination.toString(), staging == null ? "" : staging.toString(), previous.toString(),
                exists(destination));
        }
    }

    @Getter
    @Setter
    static class Transaction {

        private List<Step> steps; // 事务包含的切换步骤

        Transaction() {
        }

        Transaction(List<Step> steps) {
            this.steps = Copies.list(steps);
        }
    }

    @FunctionalInterface
    interface Check {
        void run() throws IOException;
    }

    private final ObjectMapper mapper; // 切换日志序列化编解码器
    private final Path journal; // 切换事务日志文件路径

    RestoreSwap(Path root, ObjectMapper mapper) throws IOException {
        Checks.isNotNull(root, "root 不能为空");
        this.journal = DataDirectoryLock.control(root).resolve("restore.json");
        this.mapper = Checks.isNotNull(mapper, "mapper 不能为空");
    }

    void requireReady() throws IOException {
        Checks.isTrue(!exists(journal), () -> new IOException("上次恢复未完成，请停服执行 maintenance rollback：" + journal));
    }

    /** 全部换完并检查通过才删恢复日志，中途失败就按原来的步骤退回去。 */
    void apply(List<Step> steps, Check verify) throws IOException {
        requireReady();
        Transaction transaction = new Transaction(steps);
        // 先同步落盘切换日志，确保任意步骤中断都能被 rollback 识别
        Files.createDirectories(journal.getParent());
        Path temporary = Files.createTempFile(journal.getParent(), "restore-", ".tmp");
        try {
            Files.writeString(temporary, mapper.writeValueAsString(transaction), StandardOpenOption.WRITE,
                StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.SYNC);
            move(temporary, journal);
        } finally {
            Files.deleteIfExists(temporary);
        }
        try {
            for (Step step : steps) {
                executeStep(step);
            }
            verify.run();
            Files.delete(journal);
        } catch (IOException | RuntimeException failure) {
            try {
                rollback(transaction);
            } catch (IOException | RuntimeException rollbackFailure) {
                failure.addSuppressed(rollbackFailure);
                throw new IOException("恢复失败，回滚需重试：" + journal, failure);
            }
            throw new IOException("恢复失败，原数据已还原：" + failure.getMessage(), failure);
        }
    }

    boolean rollback() throws IOException {
        if (!exists(journal)) {
            return false;
        }
        rollback(mapper.readValue(Files.readString(journal), Transaction.class));
        return true;
    }

    /** 从最后一次目录替换往回撤，全部还原之后才能删除恢复日志。 */
    private void rollback(Transaction transaction) throws IOException {
        for (Step step : transaction.getSteps().reversed()) {
            rollbackStep(step);
        }
        Files.delete(journal);
    }

    private static void executeStep(Step step) throws IOException {
        Path target = Path.of(step.getDestination());
        if (step.isExisted()) move(target, Path.of(step.getPrevious()));
        if (!step.getStaging().isEmpty()) move(Path.of(step.getStaging()), target);
    }

    /** 区分原先没有文件和已经把旧文件挪开的情况，回滚时才知道该往哪搬。 */
    private static void rollbackStep(Step step) throws IOException {
        Path target = Path.of(step.getDestination());
        Path previous = Path.of(step.getPrevious());
        Path staging = step.getStaging().isEmpty() ? null : Path.of(step.getStaging());
        if (!exists(previous)) {
            if (!step.isExisted() && staging != null && !exists(staging) && exists(target)) move(target, staging);
            return;
        }
        if (exists(target)) {
            Checks.isTrue(staging != null && !exists(staging), () -> new IOException("恢复目标被其他文件占用：" + target));
            move(target, staging);
        }
        move(previous, target);
    }

    private static boolean exists(Path path) {
        return Files.exists(path, LinkOption.NOFOLLOW_LINKS);
    }

    /** 不覆盖已经存在的目标，尽可能一次完成移动。 */
    static void move(Path from, Path to) throws IOException {
        Checks.isTrue(!exists(to), () -> new IOException("恢复目标已存在：" + to));
        try {
            Files.move(from, to, StandardCopyOption.ATOMIC_MOVE);
        } catch (AtomicMoveNotSupportedException e) {
            Files.move(from, to);
        }
    }
}
