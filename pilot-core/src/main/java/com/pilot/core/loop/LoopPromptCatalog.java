package com.pilot.core.loop;

import java.util.Map;
import java.util.Set;

import com.pilot.core.prompt.PromptLibrary;

/**
 * Agent 循环提示词模板目录入口
 */
public final class LoopPromptCatalog {

    private LoopPromptCatalog() {
    }

    /** 生成默认无特定工作区与技能的系统提示词 */
    public static String defaultSystemPrompt() {
        PromptLibrary prompts = PromptLibrary.standard();
        return prompts.system(PromptLibrary.environment(null), Set.of());
    }

    /** 按模板名和变量表渲染内置循环提示词 */
    public static String render(String template, Map<String, String> values) {
        return PromptLibrary.standard().render(template, values);
    }
}
