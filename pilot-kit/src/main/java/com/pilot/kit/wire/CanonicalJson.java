package com.pilot.kit.wire;

import java.lang.reflect.Array;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * 确定性 JSON 结构整理工具：仅对对象键按键名排序，绝不改变数组与列表的元素顺序
 */
public final class CanonicalJson {

    private CanonicalJson() {
    }

    /**
     * 递归将 Map 键转为按键排序的 TreeMap，列表和数组保持原顺序
     */
    public static Object ordered(Object value) {
        if (value instanceof Map<?, ?> map) {
            Map<String, Object> result = new TreeMap<>();
            for (Map.Entry<?, ?> entry : map.entrySet()) {
                result.put(String.valueOf(entry.getKey()), ordered(entry.getValue()));
            }
            return result;
        }

        if (value instanceof Iterable<?> items) {
            List<Object> result = new ArrayList<>();
            for (Object item : items) {
                result.add(ordered(item));
            }
            return result;
        }

        if (value != null && value.getClass().isArray()) {
            int length = Array.getLength(value);
            List<Object> result = new ArrayList<>(length);
            for (int i = 0; i < length; i++) {
                result.add(ordered(Array.get(value, i)));
            }
            return result;
        }

        return value;
    }
}
