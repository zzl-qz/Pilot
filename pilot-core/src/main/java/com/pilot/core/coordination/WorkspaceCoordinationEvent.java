package com.pilot.core.coordination;

import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.time.Instant;
import java.util.Map;

import com.pilot.kit.util.Checks;
import com.pilot.kit.util.Copies;

/**
 * 已发布的工作区协调事件（不可变只读）：仅携带定位信息与短摘要，不含文件正文或私有凭据；
 * 可见性按目录范围与项目边界共同判定
 */
public record WorkspaceCoordinationEvent(long sequence, Instant timestamp, WorkspaceEventType type, String projectId,
    String sessionId, String directory, String subject, Map<String, String> details) {

    private static final int ENVELOPE_BYTES = 96; // 事件信封自身估算基础开销

    /** 校验序号从 1 起步且必填元数据非空，并冻结详情映射 */
    public WorkspaceCoordinationEvent {
        Checks.isTrue(sequence >= 1, () -> new IllegalArgumentException("sequence 必须从 1 开始，当前值：" + sequence));
        Checks.isNotNull(timestamp, "timestamp 不能为空");
        Checks.isNotNull(type, "type 不能为空");
        Checks.isNotBlank(sessionId, "sessionId 不能为空");
        subject = Copies.text(subject);
        details = Copies.map(details);
    }

    public String wireType() {
        return type.wireName();
    }

    /**
     * 判断事件对指定协调范围是否可见：项目级事件仅对同项目可见，目录事件需落在范围内且不跨项目
     */
    public boolean visibleTo(ProjectCoordinationScope scope) {
        // 空范围或明确属于不同项目的事件直接不可见
        if (scope == null || scope.isEmpty()) {
            return false;
        }
        if (projectId != null && scope.projectId() != null && !projectId.equals(scope.projectId())) {
            return false;
        }

        // 不带具体目录的属于项目级广播，只认 projectId 精确一致；带目录的按路径归属判定
        if (directory == null) {
            return projectId != null && projectId.equals(scope.projectId());
        }
        try {
            return scope.includes(Path.of(directory));
        } catch (InvalidPathException invalid) {
            return false;
        }
    }

    /**
     * 按字符数粗略估算事件字节占用，用于有界历史缓存与单条上限控制
     */
    public int estimatedBytes() {
        long size = ENVELOPE_BYTES + textLength(sessionId) + textLength(projectId) + textLength(directory)
            + textLength(subject);
        for (Map.Entry<String, String> detail : details.entrySet()) {
            size += textLength(detail.getKey()) + textLength(detail.getValue()) + 8;
        }
        return (int) Math.min(Integer.MAX_VALUE, size);
    }

    /**
     * 截断到单条字节上限内：先丢弃细节键值并缩短摘要，仍超限时退化为项目级事件
     */
    public WorkspaceCoordinationEvent compacted(int maxBytes) {
        if (estimatedBytes() <= maxBytes) {
            return this;
        }
        String shortSubject = truncate(subject, Math.max(0, maxBytes / 8));
        WorkspaceCoordinationEvent withoutDetails = new WorkspaceCoordinationEvent(sequence, timestamp, type, projectId,
            sessionId, directory, shortSubject, Map.of());
        if (withoutDetails.estimatedBytes() <= maxBytes) {
            return withoutDetails;
        }
        return new WorkspaceCoordinationEvent(sequence, timestamp, type, projectId, sessionId, null, "", Map.of());
    }

    /** 按 Unicode 码点安全截断文本，避免把代理对或表情符号从中间切裂 */
    private static String truncate(String text, int limit) {
        if (text == null || text.length() <= limit) {
            return Copies.text(text);
        }
        if (limit <= 0) {
            return "";
        }
        int end = text.offsetByCodePoints(0, Math.min(limit, text.codePointCount(0, text.length())));
        return text.substring(0, end);
    }

    private static int textLength(String text) {
        return text == null ? 0 : text.length();
    }
}
