package com.pilot.kit.schema;

import java.lang.reflect.RecordComponent;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * TypeScript 类型声明生成器：把 Java record 和 enum 按固定顺序渲染成 export interface / export type，
 * 保证前后端协议类型单源同步、输出文本完全确定
 */
public final class TsEmitter {

    private TsEmitter() {
    }

    /**
     * 按传入顺序输出一组 Java record / enum 对应的 TypeScript 类型声明（直接用类简名作为 TS 类型名）
     */
    public static String emit(List<Class<?>> types) {
        Map<Class<?>, String> names = new LinkedHashMap<>();
        for (Class<?> type : types) {
            names.put(type, type.getSimpleName());
        }
        return emit(names);
    }

    /**
     * 按自定义的“Java 类 -> TS 导出名”映射生成 TypeScript 声明（常用于给重名嵌套 record 起不冲突的扁平名字）
     */
    public static String emit(Map<Class<?>, String> typeToExportName) {
        StringBuilder out = new StringBuilder();
        for (Map.Entry<Class<?>, String> entry : typeToExportName.entrySet()) {
            Class<?> type = entry.getKey();
            String tsName = entry.getValue();

            // 枚举输出成字符串字面量联合类型，record 输出成 interface，其他类型直接拒绝
            if (type.isEnum()) {
                emitEnum(out, type, tsName);
            } else if (type.isRecord()) {
                emitRecord(out, type, tsName, typeToExportName);
            } else {
                throw new IllegalArgumentException("TsEmitter 仅支持 record 或 enum：" + type.getName());
            }
            out.append('\n');
        }
        return out.toString();
    }

    /**
     * 把 Java 枚举输出成一行 export type Foo = 'a' | 'b';
     */
    private static void emitEnum(StringBuilder out, Class<?> enumType, String tsName) {
        String union = TypeMapper.formatTsStringUnion(TypeMapper.enumWireValues(enumType));
        out.append("export type ").append(tsName).append(" = ").append(union).append(";\n");
    }

    /**
     * 把 Java record 输出成 export interface，按 @Param 决定字段是否可选（?:）以及是否拼接 | null
     */
    private static void emitRecord(StringBuilder out, Class<?> recordType, String tsName,
                                   Map<Class<?>, String> knownNames) {
        out.append("export interface ").append(tsName).append(" {\n");
        for (RecordComponent component : recordType.getRecordComponents()) {
            // 读取线上字段名、必填标记与可空标记
            String fieldName = SchemaGen.wireName(component);
            Param param = component.getAnnotation(Param.class);
            boolean optional = !SchemaGen.isRequired(component);
            boolean nullable = param != null && param.nullable();

            // 算出字段的 TS 类型；标了 nullable 且尚未包含 null 时补上 | null
            String tsType = resolveFieldType(component, param, knownNames);
            if (nullable && !tsType.contains("null")) tsType = tsType + " | null";

            out.append("  ")
                    .append(fieldName)
                    .append(optional ? "?: " : ": ")
                    .append(tsType)
                    .append(";\n");
        }
        out.append("}\n");
    }

    /**
     * 解析单个字段的 TypeScript 类型：@Param 显式写了 enumValues 时优先输出字符串联合，否则交给 TypeMapper 映射
     */
    private static String resolveFieldType(RecordComponent component, Param param,
                                           Map<Class<?>, String> knownNames) {
        if (param != null && param.enumValues().length > 0) {
            return TypeMapper.formatTsStringUnion(List.of(param.enumValues()));
        }
        return TypeMapper.toTypeScript(component.getGenericType(), knownNames);
    }
}
