package com.pilot.core.prompt;

import com.pilot.kit.util.Copies;
import lombok.EqualsAndHashCode;
import lombok.Getter;

import java.util.Set;

/**
 * 系统提示词组装段落定义：name 对应 prompts/&lt;name&gt;.md，order 稀疏分配拼接顺序，requiresTools 声明依赖工具
 * <p>
 * 越靠后的段落允许越频繁变化，以保护前端 KV 前缀缓存；代码声明的 requiresTools 优先于 md 头部 frontmatter。
 */
@Getter
@EqualsAndHashCode
public class SystemSection {

    private final String name; // 模板名（不含 .md），如 system/base
    private final int order; // 拼接顺序（稀疏分配，新增段落取区间空隙值）
    private final Set<String> requiresTools; // 依赖的可用工具集；为空表示无条件注入

    /**
     * 构造系统提示词段落定义，依赖工具集自动拷贝为不可变集合
     */
    public SystemSection(String name, int order, Set<String> requiresTools) {
        this.name = name;
        this.order = order;
        this.requiresTools = Copies.set(requiresTools);
    }

    public SystemSection(String name, int order) {
        this(name, order, Set.of());
    }

    public String name() {
        return name;
    }

    public int order() {
        return order;
    }

    public Set<String> requiresTools() {
        return requiresTools;
    }
}
