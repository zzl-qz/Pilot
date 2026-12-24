package com.pilot.core.session.repository.memory;

import com.pilot.core.message.Message;
import com.pilot.core.session.repository.ConversationRepository;
import com.pilot.kit.util.Checks;
import com.pilot.kit.util.Copies;

import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;

/**
 * 进程内对话记忆实现，供 memory 模式与单元测试使用，重启后数据不保留
 */
public class InMemoryConversationRepository implements ConversationRepository {

    private final ConcurrentMap<String, List<Message>> conversations = new ConcurrentHashMap<>(); // sessionId -> 模型对话消息列表

    @Override
    public List<Message> load(String sessionId) {
        return sessionId == null ? List.of() : conversations.getOrDefault(sessionId, List.of());
    }

    // 覆盖保存会话消息的不可变副本，防止外部修改入参 List 污染内存库
    @Override
    public void save(String sessionId, List<Message> messages) {
        Checks.isNotNull(sessionId, "sessionId 不能为空");
        conversations.put(sessionId, Copies.list(messages));
    }

    // 按会话 ID 删除对话记忆，null 直接忽略
    @Override
    public void delete(String sessionId) {
        if (sessionId == null) {
            return;
        }
        conversations.remove(sessionId);
    }

    Map<String, List<Message>> snapshot() {
        return Copies.map(conversations);
    }
}
