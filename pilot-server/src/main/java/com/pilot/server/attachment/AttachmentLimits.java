package com.pilot.server.attachment;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import com.pilot.kit.util.Checks;

/**
 * 附件请求的边界，作为单一事实源供服务层、HTTP 过滤器与移动端能力一起消费，
 * 避免不同入口出现互相矛盾的限额。
 *
 * <p>默认：单条消息最多 64 个文件、单文件 32MB、解码后总量 64MB；
 * 带图片的 Word/PPT/PDF 很容易超过个位数 MB，2MB 的旧默认值会把正常文档挡在门外。
 * 文本附件内联超过 20000 字符时降采样压缩（保留头尾）。
 * 移动端受传输与请求回执上限约束，最多 16 个文件、单文件 2MB、总量 6MB。
 */
@Component
public class AttachmentLimits {
    private static final int DEFAULT_MAX_FILES = 64;
    private static final int DEFAULT_MAX_FILE_BYTES = 32 * 1024 * 1024;
    private static final int DEFAULT_MAX_TOTAL_BYTES = 64 * 1024 * 1024;
    private static final int DEFAULT_INLINE_MAX_CHARS = 20_000;

    private final int maxFiles;
    private final int maxFileBytes;
    private final int maxTotalBytes;
    private final int inlineMaxChars;

    public AttachmentLimits(@Value("${pilot.attachments.max-files:" + DEFAULT_MAX_FILES + "}") int maxFiles,
        @Value("${pilot.attachments.max-file-bytes:" + DEFAULT_MAX_FILE_BYTES + "}") int maxFileBytes,
        @Value("${pilot.attachments.max-total-bytes:" + DEFAULT_MAX_TOTAL_BYTES + "}") int maxTotalBytes,
        @Value("${pilot.attachments.inline-max-chars:" + DEFAULT_INLINE_MAX_CHARS + "}") int inlineMaxChars) {
        Checks.isTrue(maxFiles >= 1 && maxFileBytes >= 1 && maxTotalBytes >= 1 && inlineMaxChars >= 1,
            () -> new IllegalArgumentException("附件数量、字节和内联预算必须大于 0"));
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

    /** 内联进消息正文的单文件字符预算；超过则保留头尾、省略中段。 */
    public int inlineMaxChars() {
        return inlineMaxChars;
    }

    /** base64 会放大原始字节约 4/3；此值用于解码前的长度预检（另留 1KB 容 data URL 前缀）。 */
    public long maxEncodedFileChars() {
        return ((maxFileBytes + 2L) / 3L) * 4L + 1024L;
    }

    /** 整批附件解码前的编码字符总预算，防止在解码分配前累积超大请求体。 */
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

    public AttachmentLimits mobile() {
        return new AttachmentLimits(Math.min(maxFiles, 16), Math.min(maxFileBytes, 2 * 1024 * 1024),
            Math.min(maxTotalBytes, 6 * 1024 * 1024), inlineMaxChars);
    }

    public static AttachmentLimits defaults() {
        return new AttachmentLimits(DEFAULT_MAX_FILES, DEFAULT_MAX_FILE_BYTES, DEFAULT_MAX_TOTAL_BYTES,
            DEFAULT_INLINE_MAX_CHARS);
    }
}
