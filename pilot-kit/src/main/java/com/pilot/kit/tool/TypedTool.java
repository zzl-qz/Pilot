package com.pilot.kit.tool;

import com.pilot.kit.schema.SchemaGen;

import java.util.Map;

/**
 * 类型化工具接口：通过参数 record 与 {@code @Param} 注解同时声明 Schema 与强类型入参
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
