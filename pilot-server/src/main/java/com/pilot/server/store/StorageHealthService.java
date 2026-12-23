package com.pilot.server.store;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import org.springframework.stereotype.Component;

import com.pilot.kit.util.Copies;

/**
 * 存储降级状态登记服务：当数据库、快照、清单或证据写入失败时记录降级原因，
 * 供诊断与运维接口对外呈现不可靠区域，而不是只在日志中静默告警
 */
@Component
public class StorageHealthService {

    /** 单个存储区域的降级条目（受 schema-types.json 协议契约保护） */
    public record Issue(String area, String reason, Instant at) {
    }

    /** 当前存储健康快照（受 schema-types.json 协议契约保护） */
    public record Snapshot(boolean healthy, List<Issue> issues, Instant checkedAt) {
        public Snapshot {
            issues = Copies.list(issues);
        }
    }

    private final Map<String, Issue> issues = new ConcurrentHashMap<>(); // 活跃降级问题表（key 为存储区域名）

    /** 登记指定存储区域的降级原因 */
    public void markDegraded(String area, String reason) {
        if (area == null || area.isBlank()) {
            return;
        }
        issues.put(area, new Issue(area, reason == null ? "未知原因" : reason, Instant.now()));
    }

    /** 清除指定存储区域的降级标记 */
    public void recovered(String area) {
        if (area != null) {
            issues.remove(area);
        }
    }

    /** 返回当前不可变健康快照 */
    public Snapshot snapshot() {
        return new Snapshot(issues.isEmpty(), List.copyOf(issues.values()), Instant.now());
    }
}
