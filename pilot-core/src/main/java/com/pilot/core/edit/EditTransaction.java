// 已遵守 Clean Code 规范版本：v1.0
package com.pilot.core.edit;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Function;

import com.pilot.core.edit.TransactionJournal.FileBackup;
import com.pilot.core.util.FileTrees;
import com.pilot.kit.util.Checks;

/**
 * 跨文件原子编辑事务：先在内存暂存并执行写前诊断校验，再按跨平台原子替换落盘；
 * 保留 POSIX 权限，并在任意文件失败时尽最大努力逆序回滚全部已修改文件。
 */
public final class EditTransaction {
    private static final byte[] EXPECT_ABSENT = new byte[0];
    private final String transactionId;
    private final Map<Path, String> stagedTexts = new LinkedHashMap<>();
    private final Map<Path, byte[]> stagedBytes = new LinkedHashMap<>();
    private final Map<Path, byte[]> baselineHashes = new LinkedHashMap<>();
    private boolean hasCommitted;

    /**
     * 创建带有自动生成编号的编辑事务。
     *
     * <p>示例：{@code EditTransaction transaction = new EditTransaction();}
     */
    public EditTransaction() {
        this("tx-" + UUID.randomUUID());
    }

    /**
     * 使用显式事务编号创建编辑事务，替代隐式 {@code ThreadLocal} 上下文。
     *
     * <p>示例：{@code EditTransaction transaction = new EditTransaction("tx-rename-1");}
     */
    public EditTransaction(String transactionId) {
        this.transactionId = Checks.isNotBlank(transactionId, () -> new IllegalArgumentException(
            "Transaction id \"" + transactionId + "\" is invalid: expected non-blank id"));
    }

    /**
     * 在内存中对指定文件暂存一组行指纹补丁操作；若锚点失配会立即抛出带冲突窗口的异常。
     *
     * <p>示例：{@code transaction.stageAnchoredPatch(file, List.of(operation));}
     */
    public EditTransaction stageAnchoredPatch(Path filePath, List<AnchoredEditOperation> operations)
        throws IOException {
        ensureMutable();
        Path normalized = normalizePath(filePath);
        String baseline = loadCurrentOrStagedContent(normalized);
        String updated = AnchoredPatch.applyToContent(normalized.getFileName().toString(), baseline, operations);
        stagedTexts.put(normalized, updated);
        stagedBytes.put(normalized, updated.getBytes(StandardCharsets.UTF_8));
        return this;
    }

    /**
     * 在内存中暂存整份 UTF-8 文件内容（支持新建或覆盖文件）。
     *
     * <p>示例：{@code transaction.stageFullContent(file, "package demo;\n");}
     */
    public EditTransaction stageFullContent(Path filePath, String newContent) {
        ensureMutable();
        Checks.isNotNull(newContent,
            () -> new IllegalArgumentException("Content null is invalid: expected non-null file content"));
        Path normalized = normalizePath(filePath);
        stagedTexts.put(normalized, newContent);
        stagedBytes.put(normalized, newContent.getBytes(StandardCharsets.UTF_8));
        return this;
    }

    /**
     * 在内存中暂存已按原始编码（含 BOM/UTF-16/GB18030）编码后的字节内容及对应文本视图。
     *
     * <p>示例：{@code transaction.stageEncodedContent(file, text, encodedBytes);}
     */
    public EditTransaction stageEncodedContent(Path filePath, String previewText, byte[] encodedBytes) {
        return stageEncodedContent(filePath, previewText, encodedBytes, null);
    }

    /**
     * 在内存中暂存已按原始编码（含 BOM/UTF-16/GB18030）编码后的字节内容，并绑定写前基线字节以防并发覆盖。
     *
     * <p>示例：{@code transaction.stageEncodedContent(file, text, encodedBytes, originalBytes);}
     */
    public EditTransaction stageEncodedContent(Path filePath, String previewText, byte[] encodedBytes,
        byte[] expectedOriginalBytes) {
        ensureMutable();
        Checks.isTrue(previewText != null && encodedBytes != null,
            () -> new IllegalArgumentException("Preview text or bytes is null: expected non-null text and bytes"));
        Path normalized = normalizePath(filePath);
        if (expectedOriginalBytes != null) {
            baselineHashes.putIfAbsent(normalized, sha256(expectedOriginalBytes));
        }
        stagedTexts.put(normalized, previewText);
        stagedBytes.put(normalized, Arrays.copyOf(encodedBytes, encodedBytes.length));
        return this;
    }

    /**
     * 在内存中暂存待新建文件的编码字节，并在提交前校验目标路径仍不存在以防并发覆盖。
     *
     * <p>示例：{@code transaction.stageNewEncodedContent(file, content, bytes);}
     */
    public EditTransaction stageNewEncodedContent(Path filePath, String previewText, byte[] encodedBytes) {
        ensureMutable();
        Checks.isTrue(previewText != null && encodedBytes != null,
            () -> new IllegalArgumentException("Preview text or bytes is null: expected non-null text and bytes"));
        Path normalized = normalizePath(filePath);
        baselineHashes.putIfAbsent(normalized, EXPECT_ABSENT);
        stagedTexts.put(normalized, previewText);
        stagedBytes.put(normalized, Arrays.copyOf(encodedBytes, encodedBytes.length));
        return this;
    }

    /**
     * 返回当前事务已暂存文件的只读文本预览映射。
     *
     * <p>示例：{@code Map<Path, String> preview = transaction.previewStagedContents();}
     */
    public Map<Path, String> previewStagedContents() {
        return Collections.unmodifiableMap(new LinkedHashMap<>(stagedTexts));
    }

    /**
     * 返回当前事务的显式唯一编号。
     *
     * <p>示例：{@code String id = transaction.getTransactionId();}
     */
    public String getTransactionId() {
        return transactionId;
    }

    /**
     * 无写前诊断拦截，直接将全部暂存文件原子提交到磁盘。
     *
     * <p>示例：{@code TransactionJournal journal = transaction.commit();}
     */
    public TransactionJournal commit() throws IOException {
        return commit(null);
    }

    /**
     * 先执行写前诊断回调，通过后再原子提交全部暂存文件；任意一步落盘失败自动回滚。
     *
     * <p>示例：{@code TransactionJournal journal = transaction.commit(staged -> List.of());}
     */
    public TransactionJournal commit(Function<Map<Path, String>, List<String>> preCommitValidator) throws IOException {
        ensureMutable();
        Checks.isTrue(!stagedBytes.isEmpty(),
            () -> new IllegalStateException("Transaction \"" + transactionId + "\" has 0 staged files: expected >= 1"));
        runPreCommitValidator(preCommitValidator);
        hasCommitted = true;
        return writeStagedFilesAtomically();
    }

    /**
     * 按提交日志逆序回滚整笔事务涉及的全部文件改动；单项失败不中断其余文件恢复。
     *
     * <p>示例：{@code EditTransaction.rollback(journal);}
     */
    public static void rollback(TransactionJournal journal) throws IOException {
        Checks.isNotNull(journal,
            () -> new IllegalArgumentException("TransactionJournal null is invalid: expected non-null journal"));
        rollbackBackups(journal.backups());
    }

    private void runPreCommitValidator(Function<Map<Path, String>, List<String>> preCommitValidator) {
        if (preCommitValidator == null) {
            return;
        }
        List<String> blockingErrors = preCommitValidator.apply(previewStagedContents());
        Checks.isTrue(blockingErrors == null || blockingErrors.isEmpty(),
            () -> new IllegalStateException("Pre-commit validation rejected transaction \"" + transactionId + "\": "
                + String.join("; ", blockingErrors)));
    }

    private TransactionJournal writeStagedFilesAtomically() throws IOException {
        verifyBaselinesUnchanged();
        List<FileBackup> appliedBackups = new ArrayList<>(stagedBytes.size());
        List<Path> modifiedPaths = new ArrayList<>(stagedBytes.size());
        try {
            for (Map.Entry<Path, byte[]> entry : stagedBytes.entrySet()) {
                Path target = entry.getKey();
                FileBackup backup = captureBackup(target);
                FileTrees.writeAtomicSync(target, entry.getValue(), true);
                appliedBackups.add(backup);
                modifiedPaths.add(target);
            }
            return new TransactionJournal(transactionId, appliedBackups, modifiedPaths);
        } catch (IOException | RuntimeException failure) {
            revertAfterCommitFailure(appliedBackups, failure);
            throw failure;
        }
    }

    private void verifyBaselinesUnchanged() throws IOException {
        for (Path target : stagedBytes.keySet()) {
            byte[] expected = baselineHashes.get(target);
            if (expected == null) {
                continue;
            }
            if (expected == EXPECT_ABSENT) {
                if (Files.exists(target)) {
                    throw new IllegalStateException(
                        "Target file \"" + target + "\" already exists on disk since staging: refuse to overwrite");
                }
                continue;
            }
            if (!Files.isRegularFile(target)) {
                throw new IllegalStateException(
                    "Target file \"" + target + "\" changed on disk since staging: no longer a regular file");
            }
            byte[] current = sha256(Files.readAllBytes(target));
            if (!MessageDigest.isEqual(expected, current)) {
                throw new IllegalStateException(
                    "Target file \"" + target + "\" changed on disk since staging: re-read before editing");
            }
        }
    }

    private static byte[] sha256(byte[] bytes) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(bytes);
        } catch (NoSuchAlgorithmException error) {
            throw new IllegalStateException("SHA-256 algorithm unavailable", error);
        }
    }

    private static void revertAfterCommitFailure(List<FileBackup> appliedBackups, Exception primaryFailure) {
        try {
            rollbackBackups(appliedBackups);
        } catch (IOException rollbackFailure) {
            primaryFailure.addSuppressed(rollbackFailure);
        }
    }

    private static void rollbackBackups(List<FileBackup> backups) throws IOException {
        IOException firstFailure = null;
        for (int i = backups.size() - 1; i >= 0; i--) {
            try {
                restoreSingleBackup(backups.get(i));
            } catch (IOException failure) {
                firstFailure = chainFailure(firstFailure, failure);
            }
        }
        if (firstFailure != null) {
            throw firstFailure;
        }
    }

    private static void restoreSingleBackup(FileBackup backup) throws IOException {
        if (backup.hasExistedBefore()) {
            FileTrees.writeAtomicSync(backup.filePath(), backup.copyOriginalBytes(), true);
        } else {
            Files.deleteIfExists(backup.filePath());
        }
    }

    private static IOException chainFailure(IOException existing, IOException incoming) {
        if (existing == null) {
            return incoming;
        }
        existing.addSuppressed(incoming);
        return existing;
    }

    private static FileBackup captureBackup(Path target) throws IOException {
        if (!Files.exists(target)) {
            return new FileBackup(target, false, new byte[0]);
        }
        return new FileBackup(target, true, Files.readAllBytes(target));
    }

    private String loadCurrentOrStagedContent(Path normalized) throws IOException {
        if (stagedTexts.containsKey(normalized)) {
            return stagedTexts.get(normalized);
        }
        Checks.isTrue(Files.isRegularFile(normalized), () -> new IllegalArgumentException(
            "Target file \"" + normalized + "\" does not exist: expected an existing regular file"));
        byte[] diskBytes = Files.readAllBytes(normalized);
        baselineHashes.putIfAbsent(normalized, sha256(diskBytes));
        return new String(diskBytes, StandardCharsets.UTF_8);
    }

    private void ensureMutable() {
        Checks.isTrue(!hasCommitted, () -> new IllegalStateException(
            "Transaction \"" + transactionId + "\" is already committed: expected a new EditTransaction"));
    }

    private static Path normalizePath(Path filePath) {
        return Checks
            .isNotNull(filePath,
                () -> new IllegalArgumentException("File path null is invalid: expected non-null Path"))
            .toAbsolutePath().normalize();
    }
}
