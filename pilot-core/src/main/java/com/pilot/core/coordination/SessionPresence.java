package com.pilot.core.coordination;

/**
 * 会话在线状态的只读端口：在线状态仅反映当前进程订阅连接，重启后归零且不持久化
 */
public interface SessionPresence {

    SessionPresence NONE = sessionId -> false; // 默认空实现：一律视为离线

    boolean isOnline(String sessionId);
}
