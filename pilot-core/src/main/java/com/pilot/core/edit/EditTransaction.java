package com.pilot.core.edit;

import com.pilot.core.edit.TransactionJournal.FileBackup;
import com.pilot.core.util.FileTrees;
import com.pilot.core.util.Sha256;
import com.pilot.kit.util.Checks;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Function;

/**
 * 跨文件原子编辑事务：先在内存暂存并执行写前诊断校验，再按跨平台原子替换落盘
 * 保留 POSIX 权限，并在任意文件失败时尽最大努力逆序回滚全部已修改文件。
 */
public class EditTransaction {

    private static final byte[] EXPECT_ABSENT = new byte[0]; // 哨兵值：标记新建文件在提交前必须仍不存在

    private final String transactionId; // 事务唯一编号
    private final Map<Path, String> stagedTexts = new LinkedHashMap<>(); // 已暂存文件的文本预览映射
    private final Map<Path, byte[]> stagedBytes = new LinkedHashMap<>(); // 已暂存文件的待落盘字节映射
    private final Map<Path, byte[]> baselineHashes = new LinkedHashMap<>(); // 写前并发校验基线（SHA-256 或 EXPECT_ABSENT）
    private boolean hasCommitted; // 事务是否已提交

    public EditTransaction() {
        this("tx-" + UUID.randomUUID());
    }

    /**
     * 使用指定事务编号创建编辑事务，便于日志追踪和回滚定位
     */
    public EditTransaction(String transactionId) {
        this.transactionId = Checks.isNotBlank(transactionId, "transactionId 不能为空");
    }

    /**
     * 在内存中对指定文件暂存一组行指纹补丁操作；若锚点失配会立即抛出带冲突窗口的异常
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
     * 在内存中暂存整份 UTF-8 文件内容（支持新建或覆盖文件）
     */
    public EditTransaction stageFullContent(Path filePath, String newContent) {
        ensureMutable();
        Checks.isNotNull(newContent, "newContent 不能为空");
        Path normalized = normalizePath(filePath);
        stagedTexts.put(normalized, newContent);
        stagedBytes.put(normalized, newContent.getBytes(StandardCharsets.UTF_8));
        return this;
    }

    /**
     * 在内存中暂存已按原始编码（含 BOM/UTF-16/GB18030）编码后的字节内容及对应文本视图
     */
    public EditTransaction stageEncodedContent(Path filePath, String previewText, byte[] encodedBytes) {
        return stageEncodedContent(filePath, previewText, encodedBytes, null);
    }

    /**
     * 在内存中暂存已按原始编码编码后的字节内容，并绑定写前基线字节以防并发覆盖
     */
    public EditTransaction stageEncodedContent(Path filePath, String previewText, byte[] encodedBytes,
            byte[] expectedOriginalBytes) {
        ensureMutable();
        Checks.isNotNull(previewText, "previewText 不能为空");
        Checks.isNotNull(encodedBytes, "encodedBytes 不能为空");
        Path normalized = normalizePath(filePath);
        if (expectedOriginalBytes != null) {
            baselineHashes.putIfAbsent(normalized, sha256(expectedOriginalBytes));
        }
        stagedTexts.put(normalized, previewText);
        stagedBytes.put(normalized, Arrays.copyOf(encodedBytes, encodedBytes.length));
        return this;
    }

    /**
     * 在内存中暂存待新建文件的编码字节，并在提交前校验目标路径仍不存在以防并发覆盖
     */
    public EditTransaction stageNewEncodedContent(Path filePath, String previewText, byte[] encodedBytes) {
        ensureMutable();
        Checks.isNotNull(previewText, "previewText 不能为空");
        Checks.isNotNull(encodedBytes, "encodedBytes 不能为空");
        Path normalized = normalizePath(filePath);
        baselineHashes.putIfAbsent(normalized, EXPECT_ABSENT);
        stagedTexts.put(normalized, previewText);
        stagedBytes.put(normalized, Arrays.copyOf(encodedBytes, encodedBytes.length));
        return this;
    }

    /**
     * 返回当前事务已暂存文件的只读文本预览映射
     */
    public Map<Path, String> previewStagedContents() {
        return Collections.unmodifiableMap(new LinkedHashMap<>(stagedTexts));
    }

    public String getTransactionId() {
        return transactionId;
    }

    /**
     * 无写前诊断拦截，直接将全部暂存文件原子提交到磁盘
     */
    public TransactionJournal commit() throws IOException {
        return commit(null);
    }

    /**
     * 先执行写前诊断回调，通过后再原子提交全部暂存文件；任意一步落盘失败自动回滚
     */
    public TransactionJournal commit(Function<Map<Path, String>, List<String>> preCommitValidator) throws IOException {
        ensureMutable();
        Checks.isTrue(!stagedBytes.isEmpty(),
                () -> new IllegalStateException("事务 \"" + transactionId + "\" 没有已暂存的文件"));
        runPreCommitValidator(preCommitValidator);
        hasCommitted = true;
        return writeStagedFilesAtomically();
    }

    /**
     * 按提交日志逆序回滚整笔事务涉及的全部文件改动；单项失败不中断其余文件恢复
     */
    public static void rollback(TransactionJournal journal) throws IOException {
        Checks.isNotNull(journal, "journal 不能为空");
        rollbackBackups(journal.backups());
    }

    /**
     * 执行写前诊断回调（如语法/Lint 门禁），只要返回阻断项就拒绝落盘
     */
    private void runPreCommitValidator(Function<Map<Path, String>, List<String>> preCommitValidator) {
        if (preCommitValidator == null) {
            return;
        }
        List<String> blockingErrors = preCommitValidator.apply(previewStagedContents());
        Checks.isTrue(blockingErrors == null || blockingErrors.isEmpty(),
                () -> new IllegalStateException(
                        "写前校验拒绝提交事务 \"" + transactionId + "\"：" + String.join("; ", blockingErrors)));
    }

    /**
     * 写盘前先核对所有文件基线未漂移，再逐个备份并原子写入；中途任一失败立即逆序回滚
     */
    private TransactionJournal writeStagedFilesAtomically() throws IOException {
        verifyBaselinesUnchanged();
        List<FileBackup> appliedBackups = new ArrayList<>(stagedBytes.size());
        List<Path> modifiedPaths = new ArrayList<>(stagedBytes.size());
        try {
            // 逐文件先拍原始快照再原子落盘，任一失败由下方统一逆序回滚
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

    /**
     * 逐个校验已暂存文件在磁盘上的内容，确认从暂存到提交这段空窗期没被外部改过
     */
    private void verifyBaselinesUnchanged() throws IOException {
        for (Path target : stagedBytes.keySet()) {
            verifySingleBaseline(target, baselineHashes.get(target));
        }
    }

    /**
     * 校验单个目标文件是否仍与暂存时记录的基线一致，防止静默覆盖外部并发修改
     */
    private void verifySingleBaseline(Path target, byte[] expected) throws IOException {
        // 未登记基线的文件不拦截（比如调用方明确要求直接覆写）
        if (expected == null) return;

        // 新建文件要求落盘前磁盘上仍不存在，防止并发新建撞车
        if (expected == EXPECT_ABSENT) {
            Checks.isTrue(!Files.exists(target), () -> new IllegalStateException(
                    "Target file \"" + target + "\" already exists on disk since staging: refuse to overwrite"));
            return;
        }

        // 已有文件必须仍是普通文件且 SHA-256 与暂存前完全一致，用常量时间比对摘要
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

    /**
     * 计算字节数组的 SHA-256 摘要，用作并发写冲突基线
     */
    private static byte[] sha256(byte[] bytes) {
        return Sha256.newDigest().digest(bytes);
    }

    /**
     * 提交中途失败时触发补偿回滚；如果回滚本身也抛错，把回滚异常挂到主异常的 suppressed 上不丢现场
     */
    private static void revertAfterCommitFailure(List<FileBackup> appliedBackups, Exception primaryFailure) {
        try {
            rollbackBackups(appliedBackups);
        } catch (IOException rollbackFailure) {
            primaryFailure.addSuppressed(rollbackFailure);
        }
    }

    /**
     * 按写入的逆序逐个恢复备份，单个文件恢复失败先记下来继续还原剩下的，最后统一抛出
     */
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

    /**
     * 恢复单个文件快照：原来存在就原子写回原字节，原来是新建的就删掉
     */
    private static void restoreSingleBackup(FileBackup backup) throws IOException {
        if (backup.isHasExistedBefore()) {
            FileTrees.writeAtomicSync(backup.getFilePath(), backup.copyOriginalBytes(), true);
        } else {
            Files.deleteIfExists(backup.getFilePath());
        }
    }

    /**
     * 串联多次回滚失败的异常，保留首个主异常并把后续异常记为 suppressed
     */
    private static IOException chainFailure(IOException existing, IOException incoming) {
        if (existing == null) {
            return incoming;
        }
        existing.addSuppressed(incoming);
        return existing;
    }

    /**
     * 写盘前拍下目标文件的当前快照（不存在则记为新建标记）
     */
    private static FileBackup captureBackup(Path target) throws IOException {
        if (!Files.exists(target)) {
            return new FileBackup(target, false, new byte[0]);
        }
        return new FileBackup(target, true, Files.readAllBytes(target));
    }

    /**
     * 优先读取本事务里已经暂存的最新内容，还没暂存过就从磁盘读并顺手记下原始 SHA-256 基线
     */
    private String loadCurrentOrStagedContent(Path normalized) throws IOException {
        if (stagedTexts.containsKey(normalized)) {
            return stagedTexts.get(normalized);
        }
        Checks.isTrue(Files.isRegularFile(normalized), "目标文件不存在或不是普通文件：" + normalized);
        byte[] diskBytes = Files.readAllBytes(normalized);
        baselineHashes.putIfAbsent(normalized, sha256(diskBytes));
        return new String(diskBytes, StandardCharsets.UTF_8);
    }

    /**
     * 防守校验：事务一旦提交就封口，禁止继续往里塞新改动
     */
    private void ensureMutable() {
        Checks.isTrue(!hasCommitted,
                () -> new IllegalStateException("事务 \"" + transactionId + "\" 已提交，不能重复修改"));
    }

    /**
     * 把文件路径规整成绝对规范路径，避免相对路径或冗余符号导致同一文件在 Map 里存成两份
     */
    private static Path normalizePath(Path filePath) {
        return Checks.isNotNull(filePath, "filePath 不能为空").toAbsolutePath().normalize();
    }
}
