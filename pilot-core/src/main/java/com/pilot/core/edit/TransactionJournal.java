package com.pilot.core.edit;

import com.pilot.kit.util.Checks;
import com.pilot.kit.util.Copies;
import lombok.EqualsAndHashCode;
import lombok.Getter;

import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;

/**
 * 跨文件原子编辑事务的不可变提交日志，显式绑定事务编号以便随时全量回滚
 */
@Getter
@EqualsAndHashCode
public class TransactionJournal {

    /**
     * 单个文件在事务写盘前的原始快照
     */
    @Getter
    @EqualsAndHashCode
    public static class FileBackup {

        private final Path filePath; // 备份对应的目标文件路径
        private final boolean hasExistedBefore; // 写入前文件是否已存在
        private final byte[] originalBytes; // 写入前文件的原始字节内容

        /**
         * 构造单文件备份快照，并对原始字节做防御性拷贝防止后续被改写
         */
        public FileBackup(Path filePath, boolean hasExistedBefore, byte[] originalBytes) {
            this.filePath = Checks.isNotNull(filePath, "filePath 不能为空");
            this.hasExistedBefore = hasExistedBefore;
            this.originalBytes = originalBytes == null ? new byte[0]
                    : Arrays.copyOf(originalBytes, originalBytes.length);
        }

        /**
         * 返回原始字节数组的防御性副本，防止外部修改污染回滚日志
         */
        public byte[] copyOriginalBytes() {
            return Arrays.copyOf(originalBytes, originalBytes.length);
        }

        public Path filePath() {
            return filePath;
        }

        public boolean hasExistedBefore() {
            return hasExistedBefore;
        }

        public byte[] originalBytes() {
            return originalBytes;
        }
    }

    private final String transactionId; // 事务唯一编号
    private final List<FileBackup> backups; // 写盘前的原始文件快照列表
    private final List<Path> modifiedFiles; // 本次事务实际修改的文件路径列表

    /**
     * 构造不可变事务提交日志，冻结备份列表和已改路径列表
     */
    public TransactionJournal(String transactionId, List<FileBackup> backups, List<Path> modifiedFiles) {
        this.transactionId = Checks.isNotBlank(transactionId, "transactionId 不能为空");
        this.backups = Copies.list(backups);
        this.modifiedFiles = Copies.list(modifiedFiles);
    }

    public String transactionId() {
        return transactionId;
    }

    public List<FileBackup> backups() {
        return backups;
    }

    public List<Path> modifiedFiles() {
        return modifiedFiles;
    }
}
