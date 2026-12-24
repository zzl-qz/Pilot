package com.pilot.core.session.repository;

import com.pilot.core.message.Message;

import java.util.List;

/**
 * 对话记忆存储：保存发给模型的消息序列，与面向用户展示的会话事件流分离
 * <p>
 * 会话事件还原为模型消息需重建 tool_call_id 与顺序且无法还原压缩后的交接摘要，长任务必须显式持久化对话记忆。
 */
public interface ConversationRepository {

    List<Message> load(String sessionId);

    /**
     * 覆盖写入该会话的全部消息（单会话消息量通常在几十到几百条量级，整表替换即可）
     */
    void save(String sessionId, List<Message> messages);

    void delete(String sessionId);

    /**
     * 不落盘的空实现，用于无需保留对话记忆的场景
     */
    static ConversationRepository noop() {
        // 读永远返回空列表，写删直接忽略，供无需落盘记忆的场景占位
        return new ConversationRepository() {
            @Override
            public List<Message> load(String sessionId) {
                return List.of();
            }

            @Override
            public void save(String sessionId, List<Message> messages) {
            }

            @Override
            public void delete(String sessionId) {
            }
        };
    }
}
