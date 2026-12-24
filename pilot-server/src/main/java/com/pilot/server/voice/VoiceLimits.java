package com.pilot.server.voice;

import jakarta.servlet.MultipartConfigElement;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import com.pilot.kit.util.Checks;

/**
 * 录音上传限额的单一事实源，包含 multipart 请求封装预留空间。
 */
@Component
public class VoiceLimits {

    private static final int DEFAULT_MAX_BYTES = 10 * 1024 * 1024; // 默认单次录音上传上限（10MB）
    private static final int MULTIPART_OVERHEAD = 1024; // multipart 封装头预留字节

    private final Budget budget; // 生效后的录音字节与时长预算

    public record Budget(int maxBytes, int maxSeconds) {
    }

    @Autowired
    public VoiceLimits(ObjectProvider<MultipartConfigElement> multipart,
        @Value("${pilot.voice.max-recording-seconds:120}") int maxSeconds) {
        this(Checks.isNotNull(multipart, "multipart 不能为空").getIfAvailable(), maxSeconds);
    }

    VoiceLimits(MultipartConfigElement multipart, int maxSeconds) {
        long maxBytes = resolveMaxBytes(multipart);
        Checks.isTrue(maxBytes >= 1 && maxBytes <= Integer.MAX_VALUE - MULTIPART_OVERHEAD && maxSeconds >= 1,
            "录音上传限额和录音时长必须为正数，且 multipart 请求需预留 1024 字节");
        this.budget = new Budget((int)maxBytes, maxSeconds);
    }

    /** 录音既要放得进单个文件的限额，也要给整个上传请求留出表单头等开销。 */
    private static long resolveMaxBytes(MultipartConfigElement multipart) {
        if (multipart == null) return DEFAULT_MAX_BYTES;
        long file = multipart.getMaxFileSize();
        long request = multipart.getMaxRequestSize();
        long maxBytes = file >= 0 ? file : DEFAULT_MAX_BYTES;
        return request >= 0 ? Math.min(maxBytes, request - MULTIPART_OVERHEAD) : maxBytes;
    }

    public Budget budget() {
        return budget;
    }

    boolean exceedsUploadLimit(long bytes) {
        return bytes > budget.maxBytes();
    }

    String uploadLimitMessage() {
        return "录音不能超过 " + budget.maxBytes() + " 字节";
    }
}
