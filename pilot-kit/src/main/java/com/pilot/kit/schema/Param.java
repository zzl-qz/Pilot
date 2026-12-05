package com.pilot.kit.schema;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * 声明工具参数或协议 DTO 字段的单一真相元数据（P2/P4）。
 * {@link SchemaGen} 与参数绑定器共同读取此注解，消除手写 JSON Schema 与手写参数解析之间的重复键名。
 */
@Target({ElementType.RECORD_COMPONENT, ElementType.FIELD, ElementType.PARAMETER})
@Retention(RetentionPolicy.RUNTIME)
public @interface Param {
    /** 参数或字段说明，写入 JSON Schema description 与文档注释。 */
    String desc() default "";

    /** 是否必填；当字段类型为 {@code Optional<T>} 时始终视为非必填。 */
    boolean required() default true;

    /** 数值型字段的最小值约束（仅当不等于 {@code Long.MIN_VALUE} 时生效）。 */
    long min() default Long.MIN_VALUE;

    /** 数值型字段的最大值约束（仅当不等于 {@code Long.MAX_VALUE} 时生效）。 */
    long max() default Long.MAX_VALUE;

    /** 字符串或数值的显式枚举允许值（为空时若类型为 Enum 自动取枚举项）。 */
    String[] enumValues() default {};

    /** 协议线上的自定义键名（留空时沿用 Java 字段名）。 */
    String name() default "";

    /** 是否允许显式传 null（影响生成 TS 类型中的 {@code | null}）。 */
    boolean nullable() default false;

    /** 数值超出 min/max 时是否自动裁剪而非报错（兼容旧工具 clampedIntArg 语义）。 */
    boolean clamp() default false;

    /** 字符串参数是否自动去除首尾空白；标准输入等保留换行的字段设为 false。 */
    boolean strip() default true;

    /** 布尔参数是否只接受真正的 JSON 布尔值；默认 false 兼容 "true"/"1" 等宽松写法。 */
    boolean strict() default false;
}
