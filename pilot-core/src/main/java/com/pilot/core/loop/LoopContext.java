package com.pilot.core.loop;

import java.util.List;
import java.util.Set;
import java.util.function.Consumer;

import com.pilot.core.event.SessionEvent;
import com.pilot.core.message.Message;

/**
 * 单轮运行共享的会话、检查结果与输出入口；每次循环都重新创建（与同包 ToolTurn 共享契约）
 */
record LoopContext(List<Message> messages, Consumer<SessionEvent> events, Consumer<List<Message>> checkpoint,
    Set<String> changedFiles, List<String> checks, RuntimeGuidance runtimeGuidance, Set<String> inheritedPaths) {
}
