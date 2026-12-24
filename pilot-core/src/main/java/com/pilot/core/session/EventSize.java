package com.pilot.core.session;

import java.lang.reflect.RecordComponent;
import java.util.Map;

/**
 * 事件载荷的 UTF-8 编码保守字节预算工具，不依赖传输层或完整 JSON 序列化
 */
public final class EventSize {

    private EventSize() {
    }

    /**
     * 估算任意事件或记录对象的保守字节上限（字符串按 JSON 转义最坏情况每字符 6 字节计）
     */
    public static long estimate(Object value) {
        if (value == null) {
            return 4;
        }
        if (value instanceof String text) {
            return 6L * text.length() + 2;
        }
        if (value instanceof Number || value instanceof Boolean || value instanceof Enum<?>) {
            return 64;
        }
        if (value instanceof Iterable<?> items) {
            long size = 2;
            for (Object item : items) {
                size += estimate(item) + 1;
            }
            return size;
        }
        if (value instanceof Map<?, ?> map) {
            long size = 2;
            for (Map.Entry<?, ?> entry : map.entrySet()) {
                size += estimate(entry.getKey()) + estimate(entry.getValue()) + 2;
            }
            return size;
        }
        if (value.getClass().isRecord()) return estimateRecord(value);
        return 6L * value.toString().length() + 64;
    }

    private static long estimateRecord(Object value) {
        long size = 2;
        for (RecordComponent part : value.getClass().getRecordComponents()) {
            size += part.getName().length() + 4 + estimate(readComponent(part, value));
        }
        return size;
    }

    private static Object readComponent(RecordComponent part, Object value) {
        try {
            return part.getAccessor().invoke(value);
        } catch (ReflectiveOperationException failure) {
            throw new IllegalArgumentException("无法计算事件预算", failure);
        }
    }
}
