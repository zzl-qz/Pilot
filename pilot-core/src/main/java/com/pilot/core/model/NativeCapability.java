package com.pilot.core.model;

import java.util.Set;
import java.util.stream.Collectors;

import com.pilot.core.message.ToolNames;
import com.pilot.core.model.diagnostics.ModelRequestScope;

/** 模型服务原生执行、而非由 Pilot 工具执行的能力。 */
public enum NativeCapability {
    WEB_SEARCH(ToolNames.WEB_SEARCH), WEB_FETCH(ToolNames.WEB_FETCH);

    private final String toolName;

    NativeCapability(String toolName) {
        this.toolName = toolName;
    }

    /** 当前请求只可使用端点和各层父请求均允许的原生工具。 */
    static Set<NativeCapability> permitted(Set<NativeCapability> available) {
        var allowed = ModelRequestScope.current().nativeToolAllowed();
        return available.stream().filter(tool -> allowed.test(tool.toolName())).collect(Collectors.toUnmodifiableSet());
    }

    public String toolName() {
        return toolName;
    }
}
