package com.pilot.core.coordination;

import java.util.LinkedHashMap;
import java.util.Map;

import com.pilot.kit.util.Checks;
import com.pilot.kit.util.Copies;

/**
 * 待发布的工作区事件草稿（不含序号与时间戳）：仅携带短摘要与少量键值细节，严禁写入文件正文或凭据
 */
public record WorkspaceEventDraft(WorkspaceEventType type, String projectId, String sessionId, String directory,
    String subject, Map<String, String> details) {

    /** 校验事件类型与来源会话非空，并冻结详情映射 */
    public WorkspaceEventDraft {
        Checks.isNotNull(type, "type 不能为空");
        Checks.isNotBlank(sessionId, "sessionId 不能为空");
        details = Copies.map(details);
    }

    public static WorkspaceEventDraft of(WorkspaceEventType type, String sessionId, String directory, String subject) {
        return new WorkspaceEventDraft(type, null, sessionId, directory, subject, Map.of());
    }

    public WorkspaceEventDraft withProject(String projectId) {
        return new WorkspaceEventDraft(type, projectId, sessionId, directory, subject, details);
    }

    public WorkspaceEventDraft withDirectory(String directory) {
        return new WorkspaceEventDraft(type, projectId, sessionId, directory, subject, details);
    }

    public WorkspaceEventDraft withSubject(String subject) {
        return new WorkspaceEventDraft(type, projectId, sessionId, directory, subject, details);
    }

    /** 追加或覆盖一条键值细节（值为 null 时删除对应键），返回新草稿副本 */
    public WorkspaceEventDraft withDetail(String key, String value) {
        Map<String, String> merged = new LinkedHashMap<>(details);
        if (value == null) {
            merged.remove(key);
        } else {
            merged.put(key, value);
        }
        return new WorkspaceEventDraft(type, projectId, sessionId, directory, subject, merged);
    }
}
