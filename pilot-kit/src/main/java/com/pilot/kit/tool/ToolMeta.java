package com.pilot.kit.tool;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * 声明类型化工具的元信息（名称、说明、只读与并行安全标记）。
 *
 * <p>配合 {@code BoundTool<T>} 与 {@code @Param}，消除每个工具类重复覆写
 * {@code name() / description() / readOnly()} 样板方法，并作为单源契约生成工具表的直接依据。
 */
@Documented
@Retention(RetentionPolicy.RUNTIME)
@Target(ElementType.TYPE)
public @interface ToolMeta {
    /** 工具协议名称（snake_case，例如 {@code code_symbol}）。 */
    String name();

    /** 面向模型的简明工具说明；留空则沿用默认实现。 */
    String description() default "";

    /** 是否只读（不改写工作区文件或外部状态）。 */
    boolean readOnly() default false;

    /** 是否支持同批只读并发调用（设为 true 时自动隐含只读）。 */
    boolean parallelSafe() default false;
}
