package com.pilot.server.agent;

import java.util.List;

import com.pilot.core.model.ContextComposition;
import com.pilot.core.model.ToolDefinition;

import lombok.Getter;

/**
 * 一次运行的会话前缀快照：上次冻结的系统提示、工具表与是否已命中缓存。
 * 手动压缩与自动压缩据此复用同一个前缀缓存键。
 */
@Getter
class SessionPrefixSnapshot {

    private final String workspace; // 会话工作区路径
    private final String systemPrompt; // 冻结的系统提示词正文
    private final List<ContextComposition.Source> promptSources; // 提示词分段来源
    private final List<ToolDefinition> tools; // 冻结的工具定义列表
    private final boolean cacheWarm; // 是否已观测到前缀缓存命中或写入

    /** 把提示分段和工具列表各复制一份，后续注册工具不应改掉上次请求的记录。 */
    SessionPrefixSnapshot(String workspace, String systemPrompt, List<ContextComposition.Source> promptSources,
        List<ToolDefinition> tools, boolean cacheWarm) {
        this.workspace = workspace;
        this.systemPrompt = systemPrompt == null ? "" : systemPrompt;
        this.promptSources = promptSources == null ? List.of() : List.copyOf(promptSources);
        this.tools = tools == null ? List.of() : List.copyOf(tools);
        this.cacheWarm = cacheWarm;
    }
}
