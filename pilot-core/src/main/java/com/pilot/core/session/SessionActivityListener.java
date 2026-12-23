package com.pilot.core.session;

import com.pilot.core.session.model.Session;

/**
 * 会话开停通知端口：会话服务仅在生命周期节点发出通知，实现方不得反过来修改会话状态或阻塞创建与归档
 */
public interface SessionActivityListener {

    /**
     * 不关心会话开停时使用的空实现
     */
    SessionActivityListener NONE = new SessionActivityListener() {
        @Override
        public void started(Session session) {
        }

        @Override
        public void stopped(Session session) {
        }
    };

    /**
     * 会话刚被创建或从归档恢复
     */
    void started(Session session);

    /**
     * 会话被归档，不再参与实时协作
     */
    void stopped(Session session);
}
