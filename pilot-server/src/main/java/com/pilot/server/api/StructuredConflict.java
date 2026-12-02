package com.pilot.server.api;

import java.util.Map;

/**
 * 可由业务异常实现的结构化 409 冲突载荷接口：让 {@link GlobalApiExceptionHandler} 在不反向依赖上层业务包的前提下，
 * 输出稳定的结构化冲突 JSON。
 */
public interface StructuredConflict {
    String code();

    Map<String, Object> fields();
}
