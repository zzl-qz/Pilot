package com.pilot.core.model;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 同一模型、协议、地址与凭证的可选参数拒绝记录：仅追踪并裁剪调用方已实际发送的可选字段
 */
public class ModelParameterState {

    private static final List<String> OPTIONAL = List.of("thinking", "output_config", "reasoning", "include",
            "reasoning_effort", "enable_thinking", "reasoning_split", "reasoning_format", "include_reasoning",
            "preserve_thinking", "tool_choice", "stream_options", "tool_stream", "prompt_cache_key");
    private static final List<String> NESTED = List.of("thinking.clear_thinking", "output_config.effort",
            "reasoning.enabled", "reasoning.effort", "reasoning.summary");

    // 同步调用的错误只与本线程刚发出的字段有关，不保留提示、工具参数或凭证
    private final ThreadLocal<Set<String>> sent = new ThreadLocal<>();
    private final Set<String> rejected = ConcurrentHashMap.newKeySet(); // 已确认被端点拒绝的字段集合

    public boolean disabled(String field) {
        return rejected.contains(field);
    }

    public boolean reject(String field) {
        return rejected.add(field);
    }

    public Set<String> rejected() {
        return Collections.unmodifiableSet(new TreeSet<>(rejected));
    }

    void project(Map<String, Object> body, boolean toolsDisabled, boolean explicitCache) {
        project(body, toolsDisabled, explicitCache, false);
    }

    void project(Map<String, Object> body, boolean toolsDisabled, boolean explicitCache, boolean requiredEffort) {
        Set<String> excluded = Set.copyOf(rejected);
        Set<String> fields = new TreeSet<>();
        if (explicitCache && !excluded.contains("cache_control") && hasCacheMarker(body)) {
            fields.add("cache_control");
        }
        for (String field : OPTIONAL) {
            if (excluded.contains(field) && !(requiredEffort && "reasoning_effort".equals(field))) {
                body.remove(field);
            }
        }
        if (toolsDisabled && !body.containsKey("tool_choice")) {
            body.remove("tools");
            body.remove("tool_stream");
        }
        for (String field : NESTED) {
            int dot = field.indexOf('.');
            String parent = field.substring(0, dot);
            String key = field.substring(dot + 1);
            if (!(body.get(parent) instanceof Map<?, ?> value) || !value.containsKey(key)) {
                continue;
            }
            if (!excluded.contains(field)) {
                fields.add(field);
                continue;
            }
            Map<Object, Object> remaining = new LinkedHashMap<>(value);
            remaining.remove(key);
            if (remaining.isEmpty()) {
                body.remove(parent);
            } else {
                body.put(parent, remaining);
            }
        }
        for (String field : OPTIONAL) {
            if (body.containsKey(field)) {
                fields.add(field);
            }
        }
        if (body.get("include") instanceof List<?> include && include.contains("reasoning.encrypted_content")) {
            fields.add("reasoning.encrypted_content");
        }
        if (requiredEffort) {
            fields.remove("reasoning_effort");
        }
        sent.set(fields);
    }

    boolean rejectSent(Throwable failure) {
        Set<String> fields = sent.get();
        sent.remove();
        if (fields == null) {
            return false;
        }
        List<String> matches = fields.stream()
                .filter(field -> ModelHttp.rejectsParameter(failure, field))
                .map(field -> "reasoning.encrypted_content".equals(field) ? "include" : field)
                .distinct()
                .toList();
        return matches.size() == 1 && reject(matches.getFirst());
    }

    private static boolean hasCacheMarker(Object value) {
        if (value instanceof List<?> list) {
            return list.stream().anyMatch(ModelParameterState::hasCacheMarker);
        }
        if (!(value instanceof Map<?, ?> map)) {
            return false;
        }
        return map.containsKey("cache_control") || hasCacheMarker(map.get("messages"))
                || hasCacheMarker(map.get("system")) || hasCacheMarker(map.get("content"))
                || hasCacheMarker(map.get("tools"));
    }
}
