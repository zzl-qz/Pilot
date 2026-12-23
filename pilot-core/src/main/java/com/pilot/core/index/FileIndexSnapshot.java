package com.pilot.core.index;

import com.pilot.kit.util.Checks;
import com.pilot.kit.util.Copies;

import java.util.List;
import java.util.Set;

/**
 * 单个源码文件的索引快照，结合修改时间、文件大小与 SHA-256 哈希跳过未变动文件的重复解析
 */
public record FileIndexSnapshot(String relativePath, String contentSha256, long lastModifiedMillis, long fileSizeBytes,
        List<SymbolEntry> symbols, Set<String> referencedIdentifiers) {

    public FileIndexSnapshot {
        relativePath = Checks.isNotBlank(relativePath, "相对路径不能为空").replace('\\', '/');
        contentSha256 = Checks.isNotBlank(contentSha256, "内容哈希不能为空");
        Checks.isTrue(fileSizeBytes >= 0, "文件大小不能为负数");
        symbols = Copies.list(symbols);
        referencedIdentifiers = Copies.set(referencedIdentifiers);
    }
}
