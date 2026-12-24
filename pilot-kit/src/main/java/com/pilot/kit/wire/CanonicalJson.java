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
        if (value instanceof Map<?, ?> map) return orderedMap(map);
        if (value instanceof Iterable<?> items) return orderedIterable(items);
        if (value != null && value.getClass().isArray()) return orderedArray(value);
        return value;
    }

    private static Map<String, Object> orderedMap(Map<?, ?> map) {
        Map<String, Object> result = new TreeMap<>();
        for (Map.Entry<?, ?> entry : map.entrySet()) {
            result.put(String.valueOf(entry.getKey()), ordered(entry.getValue()));
        }
        return result;
    }

    private static List<Object> orderedIterable(Iterable<?> items) {
        List<Object> result = new ArrayList<>();
        for (Object item : items) {
            result.add(ordered(item));
        }
        return result;
    }

    private static List<Object> orderedArray(Object array) {
        int length = Array.getLength(array);
        List<Object> result = new ArrayList<>(length);
        for (int i = 0; i < length; i++) {
            result.add(ordered(Array.get(array, i)));
        }
        return result;
    }
}
