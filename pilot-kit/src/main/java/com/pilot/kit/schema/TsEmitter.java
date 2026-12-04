package com.pilot.kit.schema;

import java.lang.reflect.RecordComponent;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 将 Java record 与 enum 渲染为确定性 TypeScript 声明的发射器（P2）。
 */
public final class TsEmitter {
    private TsEmitter() {
    }

    /** 按传入顺序输出一组 Java record / enum 对应的 TypeScript 类型声明。 */
    public static String emit(List<Class<?>> types) {
        Map<Class<?>, String> names = new LinkedHashMap<>();
        for (Class<?> type : types) {
            names.put(type, type.getSimpleName());
        }
        return emit(names);
    }

    /** 使用自定义导出名映射输出 TypeScript 声明，便于展平内部嵌套 record 名称。 */
    public static String emit(Map<Class<?>, String> typeToExportName) {
        StringBuilder out = new StringBuilder();
        for (Map.Entry<Class<?>, String> entry : typeToExportName.entrySet()) {
            Class<?> type = entry.getKey();
            String tsName = entry.getValue();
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

    private static void emitEnum(StringBuilder out, Class<?> enumType, String tsName) {
        List<String> values = TypeMapper.enumWireValues(enumType);
        String union = values.isEmpty() ? "string"
            : String.join(" | ", values.stream().map(v -> "'" + v.replace("'", "\\'") + "'").toList());
        out.append("export type ").append(tsName).append(" = ").append(union).append(";\n");
    }

    private static void emitRecord(StringBuilder out, Class<?> recordType, String tsName,
        Map<Class<?>, String> knownNames) {
        out.append("export interface ").append(tsName).append(" {\n");
        for (RecordComponent component : recordType.getRecordComponents()) {
            String fieldName = SchemaGen.wireName(component);
            Param param = component.getAnnotation(Param.class);
            boolean optional = !SchemaGen.isRequired(component);
            boolean nullable = param != null && param.nullable();
            String tsType = resolveFieldType(component, param, knownNames);
            if (nullable && !tsType.contains("null")) {
                tsType = tsType + " | null";
            }
            out.append("  ").append(fieldName).append(optional ? "?: " : ": ").append(tsType).append(";\n");
        }
        out.append("}\n");
    }

    private static String resolveFieldType(RecordComponent component, Param param, Map<Class<?>, String> knownNames) {
        if (param != null && param.enumValues().length > 0) {
            return String.join(" | ",
                List.of(param.enumValues()).stream().map(v -> "'" + v.replace("'", "\\'") + "'").toList());
        }
        return TypeMapper.toTypeScript(component.getGenericType(), knownNames);
    }
}
