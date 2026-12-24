package com.pilot.core.coordination;

/**
 * 协调操作被拒绝异常：携带机器可读原因码、当前占用方与受影响资源，供上层向用户说明拒绝原因
 */
public class CoordinationRefusedException extends RuntimeException {

    public static final String NOT_FOUND = "not-found"; // 会话或协调条目不存在
    public static final String OUT_OF_SCOPE = "out-of-scope"; // 目标不在发起方的协调范围内
    public static final String DENIED = "denied"; // 缺少执行权限
    public static final String CLAIMED = "claimed"; // 路径已被其他会话占用
    public static final String CLOSED = "closed"; // 条目已进入终态，不可继续推进

    private final String code; // 机器可读拒绝原因码
    private final String ownerSessionId; // 当前占用方或相关会话标识（无则为 null）
    private final String resource; // 冲突或受限的资源路径（无则为 null）

    /** 组装结构化拒绝异常，附带机器可读原因码、冲突方会话及受影响资源 */
    public CoordinationRefusedException(String code, String ownerSessionId, String resource, String message) {
        super(message);
        this.code = code;
        this.ownerSessionId = ownerSessionId;
        this.resource = resource;
    }

    public String code() {
        return code;
    }

    public String ownerSessionId() {
        return ownerSessionId;
    }

    public String resource() {
        return resource;
    }
}
