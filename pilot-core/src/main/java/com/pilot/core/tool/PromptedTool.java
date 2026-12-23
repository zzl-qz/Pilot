package com.pilot.core.tool;

import com.pilot.kit.util.Checks;

/**
 * 使用提示词资源描述、默认具有副作用的工具基类
 */
public abstract class PromptedTool implements Tool {

    private final String name; // 工具名称

    protected PromptedTool(String name) {
        this.name = Checks.isNotBlank(name, "工具名称不能为空");
    }

    @Override
    public String name() {
        return name;
    }

    @Override
    public boolean readOnly() {
        return false;
    }
}
