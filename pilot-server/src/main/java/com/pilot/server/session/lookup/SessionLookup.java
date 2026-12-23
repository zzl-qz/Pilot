package com.pilot.server.session.lookup;

import java.nio.file.Path;

import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

import com.pilot.core.session.SessionService;
import com.pilot.core.session.model.Session;
import com.pilot.kit.util.Checks;
import com.pilot.server.config.AgentProperties;

/**
 * 按会话 ID 解析会话与工作区路径的只读查找工具：找不到统一返回 404，保留既有的中英文对外错误文案。
 */
public final class SessionLookup {

    public static final String MISSING = "会话不存在"; // 浏览器控制、会话文件、工作区交回、文件工作台与收件箱沿用的中文 404 文案

    private SessionLookup() {
    }

    /** 按会话 ID 查找会话，不存在时抛出 404 异常 */
    public static Session require(SessionService sessions, String id) {
        Checks.isNotNull(sessions, "sessions 不能为空");
        return sessions.find(id).orElseThrow(() -> notFound(id));
    }

    /** 解析会话工作区绝对规范路径；会话或工作区未配置时回落到当前进程工作目录 */
    public static Path workspaceOf(Session session) {
        if (session == null || session.workspace() == null || session.workspace().isBlank()) {
            return Path.of(System.getProperty("user.dir", "."));
        }
        return Path.of(session.workspace()).toAbsolutePath().normalize();
    }

    /** 按会话解析工作区路径，未配置时回落到 AgentProperties 默认工作区 */
    public static Path workspace(SessionService sessions, AgentProperties agentProperties, String sessionId) {
        Checks.isNotNull(agentProperties, "agentProperties 不能为空");
        Session session = require(sessions, sessionId);
        String configured = session.workspace();
        return Path.of(configured == null || configured.isBlank() ? agentProperties.workspace() : configured);
    }

    /** 可选会话参数的工作区解析：空 sessionId 返回 null，非空则要求会话存在 */
    public static String workspaceOrNull(SessionService sessions, String sessionId) {
        if (sessionId == null || sessionId.isBlank()) {
            return null;
        }
        return require(sessions, sessionId).workspace();
    }

    /** 构造统一的会话 404 响应异常 */
    public static ResponseStatusException notFound(String id) {
        return new ResponseStatusException(HttpStatus.NOT_FOUND, "session not found: " + id);
    }
}
