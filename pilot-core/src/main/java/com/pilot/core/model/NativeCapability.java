package com.pilot.core.model;

import com.pilot.core.message.ToolNames;
import com.pilot.core.model.diagnostics.ModelRequestScope;

import java.util.Set;
import java.util.function.Predicate;
import java.util.stream.Collectors;

/**
 * 模型服务原生执行、而非由 Pilot 本地工具执行的能力枚举
 */
public enum NativeCapability {

    WEB_SEARCH(ToolNames.WEB_SEARCH),
    WEB_FETCH(ToolNames.WEB_FETCH);

    private final String toolName; // 对应的本地工具名

    NativeCapability(String toolName) {
        this.toolName = toolName;
    }

    /**
     * 当前请求只可使用端点和各层父请求均允许的原生工具
     */
    static Set<NativeCapability> permitted(Set<NativeCapability> available) {
        Predicate<String> allowed = ModelRequestScope.current().nativeToolAllowed();
        return available.stream()
                .filter(tool -> allowed.test(tool.toolName()))
                .collect(Collectors.toUnmodifiableSet());
    }

    public String toolName() {
        return toolName;
    }
}
