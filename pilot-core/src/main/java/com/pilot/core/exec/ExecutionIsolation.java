package com.pilot.core.exec;

import java.util.Locale;

/**
 * 命令执行时的隔离级别
 */
public enum ExecutionIsolation {

    LOCAL("local"), // 与 Pilot 同用户的普通子进程，无系统级隔离边界
    CONTAINER("container"); // 容器内执行：独立文件系统、网络与资源上限

    private final String wireName; // 协议序列化名称

    ExecutionIsolation(String wireName) {
        this.wireName = wireName;
    }

    public String wireName() {
        return wireName;
    }

    /** 按配置串反查隔离级别，空值或未知值默认回退到本地执行 */
    public static ExecutionIsolation parse(String value) {
        if (value == null || value.isBlank()) {
            return LOCAL;
        }
        String normalized = value.strip().toLowerCase(Locale.ROOT);
        for (ExecutionIsolation isolation : values()) {
            if (isolation.wireName.equals(normalized)) {
                return isolation;
            }
        }
        return LOCAL;
    }
}
