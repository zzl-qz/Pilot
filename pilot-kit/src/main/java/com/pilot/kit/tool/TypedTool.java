package com.pilot.kit.tool;

import com.pilot.kit.schema.SchemaGen;

import java.util.Map;

/**
 * 强类型工具接口：用参数 record 搭配 {@code @Param} 注解，一份定义同时生成给模型看的 JSON Schema 和执行时的强类型入参
 */
public interface TypedTool<T> {

    /** 工具注册名（发给模型的函数名） */
    String name();

    /** 声明该工具的入参 record 类型 */
    Class<T> argsType();

    /** 默认直接根据 argsType 反射生成 JSON Schema */
    default Map<String, Object> parameters() {
        return SchemaGen.of(argsType());
    }

    /** 用绑定好的强类型入参执行工具逻辑并返回给模型的文本结果 */
    String execute(T args);
}
