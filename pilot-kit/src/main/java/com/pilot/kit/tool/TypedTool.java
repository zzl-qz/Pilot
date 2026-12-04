package com.pilot.kit.tool;

import java.util.Map;

import com.pilot.kit.schema.SchemaGen;

/**
 * 类型化工具接口（P4）：通过 Java record + {@code @Param} 一次性声明参数 Schema 与强类型入参，
 * 默认由 {@link SchemaGen} 自动生成 JSON Schema，消除 {@code parameters()} 与 {@code execute()} 两套字符串键名。
 *
 * @param <T> 参数 record 类型
 */
public interface TypedTool<T> {
    String name();

    Class<T> argsType();

    default Map<String, Object> parameters() {
        return SchemaGen.of(argsType());
    }

    String execute(T args);
}
