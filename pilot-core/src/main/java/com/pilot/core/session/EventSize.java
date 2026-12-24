package com.pilot.core.session;

import java.lang.reflect.RecordComponent;
import java.util.Map;

/**
 * 事件排队前先估一下要占多少字节，省得为了算大小把整条消息转成 JSON。
 */
public final class EventSize {

    private EventSize() {
    }

    /**
     * 估算任意事件或记录对象的保守字节上限（字符串按 JSON 转义最坏情况每字符 6 字节计）
     */
    public static long estimate(Object value) {
        // 一个字符转义后可能要写成反斜杠、字母 u 和四位数字，另外还得算上两端的引号
        if (value == null) {
            return 4;
        }
        if (value instanceof String text) {
            return 6L * text.length() + 2;
        }
        if (value instanceof Number || value instanceof Boolean || value instanceof Enum<?>) {
            return 64;
        }

        // 两端的括号先占两个字节，再把每一项和它后面的分隔符算进去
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

        // record 可以逐项读，其他对象就按它转成文字后的长度估算
        if (value.getClass().isRecord()) return estimateRecord(value);
        return 6L * value.toString().length() + 64;
    }

    // 例如 {"name":"Tom"}，除了值还要算上字段名、引号、冒号和逗号
    private static long estimateRecord(Object value) {
        long size = 2;
        for (RecordComponent part : value.getClass().getRecordComponents()) {
            size += part.getName().length() + 4 + estimate(readComponent(part, value));
        }
        return size;
    }

    // 读不到字段就报错，跳过它会把整条事件算小
    private static Object readComponent(RecordComponent part, Object value) {
        try {
            return part.getAccessor().invoke(value);
        } catch (ReflectiveOperationException failure) {
            throw new IllegalArgumentException("无法计算事件预算", failure);
        }
    }
}
