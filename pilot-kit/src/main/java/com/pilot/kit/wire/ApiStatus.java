package com.pilot.kit.wire;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Inherited;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * 声明领域异常对应的 HTTP 状态码与空消息兜底文案，供全局异常处理器统一转换为标准 JSON 响应
 */
@Documented
@Inherited
@Retention(RetentionPolicy.RUNTIME)
@Target(ElementType.TYPE)
public @interface ApiStatus {

    /**
     * HTTP 状态码（例如 400、404、409、413、502）
     */
    int value();

    /**
     * 异常自身消息为空白时的兜底文案（留空则使用状态短语）
     */
    String fallback() default "";
}
