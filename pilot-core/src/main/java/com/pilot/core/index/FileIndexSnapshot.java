// 已遵守 Clean Code 规范版本：v1.0
package com.pilot.core.index;

import java.util.List;
import java.util.Set;

import com.pilot.kit.util.Checks;
import com.pilot.kit.util.Copies;

/**
 * 单个源码文件的索引快照，结合修改时间、文件大小与 SHA-256 哈希跳过未变动文件的重复解析。
 */
public record FileIndexSnapshot(String relativePath, String contentSha256, long lastModifiedMillis, long fileSizeBytes,
    List<SymbolEntry> symbols, Set<String> referencedIdentifiers) {
    public FileIndexSnapshot {
        String rawPath = relativePath;
        String rawSha256 = contentSha256;
        relativePath = Checks.isNotBlank(rawPath,
            () -> new IllegalArgumentException("Relative path \"" + rawPath + "\" is invalid: expected non-blank path"))
            .replace('\\', '/');
        contentSha256 = Checks.isNotBlank(rawSha256, () -> new IllegalArgumentException(
            "Content hash \"" + rawSha256 + "\" is invalid: expected non-blank SHA-256 hex"));
        Checks.isTrue(fileSizeBytes >= 0,
            () -> new IllegalArgumentException("File size " + fileSizeBytes + " is invalid: expected >= 0"));
        symbols = Copies.list(symbols);
        referencedIdentifiers = Copies.set(referencedIdentifiers);
    }
}
