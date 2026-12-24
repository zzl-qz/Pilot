package com.pilot.kit.wire;

import java.lang.reflect.Array;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * 确定性 JSON 结构整理工具：递归把所有 Map 按 key 字典序重排（避免 Map 迭代顺序飘忽打穿模型前缀缓存），
 * 数组与列表的元素顺序保持原样不动
 */
public final class CanonicalJson {

    private CanonicalJson() {
    }

    /**
     * 递归将任意对象中的 Map 转为按键名排序的 TreeMap，列表和数组仅递归整理内部元素、不改动顺序
     */
    public static Object ordered(Object value) {
        if (value instanceof Map<?, ?> map) return orderedMap(map);
        if (value instanceof Iterable<?> items) return orderedIterable(items);
        if (value != null && value.getClass().isArray()) return orderedArray(value);
        return value;
    }

    /**
     * 用 TreeMap 按字符串键字典序重排当前 Map，并递归整理每个值
     */
    private static Map<String, Object> orderedMap(Map<?, ?> map) {
        Map<String, Object> result = new TreeMap<>();
        for (Map.Entry<?, ?> entry : map.entrySet()) {
            result.put(String.valueOf(entry.getKey()), ordered(entry.getValue()));
        }
        return result;
    }

    /**
     * 保持集合原有遍历顺序，仅对其中的嵌套元素递归排序键名
     */
    private static List<Object> orderedIterable(Iterable<?> items) {
        List<Object> result = new ArrayList<>();
        for (Object item : items) {
            result.add(ordered(item));
        }
        return result;
    }

    /**
     * 通过反射兼容基本类型数组和对象数组，保持顺序转成 List 并递归整理嵌套元素
     */
    private static List<Object> orderedArray(Object array) {
        int length = Array.getLength(array);
        List<Object> result = new ArrayList<>(length);
        for (int i = 0; i < length; i++) {
            result.add(ordered(Array.get(array, i)));
        }
        return result;
    }
}
