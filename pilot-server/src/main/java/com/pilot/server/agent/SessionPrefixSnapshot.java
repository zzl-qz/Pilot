package com.pilot.server.agent;

import java.util.List;

import com.pilot.core.model.ContextComposition;
import com.pilot.core.model.ToolDefinition;

/**
 * 一次运行的会话前缀快照：上次冻结的系统提示、工具表与是否已命中缓存。
 * 手动压缩与自动压缩据此复用同一个前缀缓存键。
 */
record SessionPrefixSnapshot(String workspace, String systemPrompt, List<ContextComposition.Source> promptSources,
    List<ToolDefinition> tools, boolean cacheWarm) {
}
