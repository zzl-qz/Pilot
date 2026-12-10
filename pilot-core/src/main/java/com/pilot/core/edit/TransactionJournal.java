// 已遵守 Clean Code 规范版本：v1.0
package com.pilot.core.edit;

import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;

import com.pilot.kit.util.Checks;
import com.pilot.kit.util.Copies;

/**
 * 跨文件原子编辑事务的不可变提交日志，显式绑定事务编号以便随时全量回滚。
 */
public record TransactionJournal(String transactionId, List<FileBackup> backups, List<Path> modifiedFiles) {
    /**
     * 单个文件在事务写盘前的原始快照。
     */
    public record FileBackup(Path filePath, boolean hasExistedBefore, byte[] originalBytes) {
        public FileBackup {
            filePath = Checks.isNotNull(filePath,
                () -> new IllegalArgumentException("Backup filePath null is invalid: expected non-null Path"));
            originalBytes = originalBytes == null ? new byte[0] : Arrays.copyOf(originalBytes, originalBytes.length);
        }

        /**
         * 返回原始字节数组的防御性副本，防止外部修改污染回滚日志。
         *
         * <p>示例：{@code byte[] snapshot = backup.copyOriginalBytes();}
         */
        public byte[] copyOriginalBytes() {
            return Arrays.copyOf(originalBytes, originalBytes.length);
        }
    }

    public TransactionJournal {
        String rawId = transactionId;
        transactionId = Checks.isNotBlank(rawId,
            () -> new IllegalArgumentException("Transaction id \"" + rawId + "\" is invalid: expected non-blank id"));
        backups = Copies.list(backups);
        modifiedFiles = Copies.list(modifiedFiles);
    }
}
