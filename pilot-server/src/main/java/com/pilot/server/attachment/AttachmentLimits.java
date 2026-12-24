package com.pilot.server.attachment;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import com.pilot.kit.util.Checks;

/**
 * 附件请求限额的单一事实源，供服务层、HTTP 过滤器与移动端能力共同消费。
 * 默认单条消息最多 64 个文件、单文件 32MB、解码总量 64MB、文本内联 20000 字符；
 * 移动端受传输与回执约束收紧至最多 16 个文件、单文件 2MB、总量 6MB。
 */
@Component
public class AttachmentLimits {

    private static final int DEFAULT_MAX_FILES = 64; // 默认单条消息最大附件数
    private static final int DEFAULT_MAX_FILE_BYTES = 32 * 1024 * 1024; // 默认单文件解码后字节上限（32MB）
    private static final int DEFAULT_MAX_TOTAL_BYTES = 64 * 1024 * 1024; // 默认单条消息解码总字节上限（64MB）
    private static final int DEFAULT_INLINE_MAX_CHARS = 20_000; // 默认单文本附件内联字符预算
    private static final int MOBILE_MAX_FILES = 16; // 移动端单条消息最大附件数
    private static final int MOBILE_MAX_FILE_BYTES = 2 * 1024 * 1024; // 移动端单文件上限（2MB）
    private static final int MOBILE_MAX_TOTAL_BYTES = 6 * 1024 * 1024; // 移动端总字节上限（6MB）

    private final int maxFiles; // 单条消息最大文件数
    private final int maxFileBytes; // 单文件最大解码字节数
    private final int maxTotalBytes; // 单条消息最大解码总字节数
    private final int inlineMaxChars; // 单文本附件内联最大字符数

    public AttachmentLimits(@Value("${pilot.attachments.max-files:" + DEFAULT_MAX_FILES + "}") int maxFiles,
        @Value("${pilot.attachments.max-file-bytes:" + DEFAULT_MAX_FILE_BYTES + "}") int maxFileBytes,
        @Value("${pilot.attachments.max-total-bytes:" + DEFAULT_MAX_TOTAL_BYTES + "}") int maxTotalBytes,
        @Value("${pilot.attachments.inline-max-chars:" + DEFAULT_INLINE_MAX_CHARS + "}") int inlineMaxChars) {
        Checks.isTrue(maxFiles >= 1 && maxFileBytes >= 1 && maxTotalBytes >= 1 && inlineMaxChars >= 1,
            "附件数量、字节和内联预算必须大于 0");
        this.maxFiles = maxFiles;
        this.maxFileBytes = maxFileBytes;
        this.maxTotalBytes = maxTotalBytes;
        this.inlineMaxChars = inlineMaxChars;
    }

    public int maxFiles() {
        return maxFiles;
    }

    public int maxFileBytes() {
        return maxFileBytes;
    }

    public int maxTotalBytes() {
        return maxTotalBytes;
    }

    /** 内联进消息正文的单文件字符预算；超过则保留头尾、省略中段 */
    public int inlineMaxChars() {
        return inlineMaxChars;
    }

    /** base64 会放大原始字节约 4/3；用于解码前的单文件长度预检（另留 1KB 容 data URL 前缀） */
    public long maxEncodedFileChars() {
        return ((maxFileBytes + 2L) / 3L) * 4L + 1024L;
    }

    /** 整批附件解码前的编码字符总预算，防止在解码分配前累积超大请求体 */
    public long maxTotalEncodedChars(int fileCount) {
        int count = Math.max(1, Math.min(fileCount, maxFiles));
        return ((maxTotalBytes + 2L) / 3L) * 4L + count * 1024L;
    }

    public long maxRequestBytes() {
        return ((maxTotalBytes + 2L) / 3L) * 4L + maxFiles * 1024L + 2_000_000L;
    }

    public record Budget(int maxFiles, int maxFileBytes, int maxTotalBytes, long maxRequestBytes) {
    }

    public Budget budget() {
        return new Budget(maxFiles, maxFileBytes, maxTotalBytes, maxRequestBytes());
    }

    /** 手机端另有限制，服务端已经设得更严的项不能反过来放宽。 */
    public AttachmentLimits mobile() {
        return new AttachmentLimits(Math.min(maxFiles, MOBILE_MAX_FILES), Math.min(maxFileBytes, MOBILE_MAX_FILE_BYTES),
            Math.min(maxTotalBytes, MOBILE_MAX_TOTAL_BYTES), inlineMaxChars);
    }

    public static AttachmentLimits defaults() {
        return new AttachmentLimits(DEFAULT_MAX_FILES, DEFAULT_MAX_FILE_BYTES, DEFAULT_MAX_TOTAL_BYTES,
            DEFAULT_INLINE_MAX_CHARS);
    }
}
