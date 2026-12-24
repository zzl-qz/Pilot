package com.pilot.kit.tool;

import com.pilot.kit.schema.Param;
import com.pilot.kit.schema.TypeMapper;
import com.pilot.kit.util.Checks;

import java.util.List;

/**
 * 工具参数标量解析小工具：配合 ArgsBinder 做整数、浮点、布尔和枚举的宽松解析，以及 min/max 范围校验或自动裁剪
 */
final class ArgsValueParser {

    private ArgsValueParser() {
    }

    /**
     * 解析整数参数（同时接受 Number 和数字字符串），再按 @Param 的 min/max 校验或裁剪
     */
    static long parseInteger(String key, Object raw, Param param) {
        long parsed = raw instanceof Number number ? parseNumericInteger(key, number) : parseStringInteger(key, raw);
        return applyLongBounds(key, parsed, param);
    }

    /**
     * 从 Number 取整数；JSON 解析有时会把整数反序列化成 Double，只要没带小数部分（如 5.0）就放行，带小数或 NaN 报错
     */
    private static long parseNumericInteger(String key, Number number) {
        if (!(number instanceof Double) && !(number instanceof Float)) return number.longValue();
        double doubleVal = number.doubleValue();
        Checks.isTrue(Double.isFinite(doubleVal) && doubleVal == number.longValue(),
                () -> new ArgsBindingException("参数 " + key + " 必须为整数"));
        return number.longValue();
    }

    /**
     * 从字符串解析整数，格式非法时转成面向模型的 ArgsBindingException
     */
    private static long parseStringInteger(String key, Object raw) {
        try {
            return Long.parseLong(raw.toString().strip());
        } catch (NumberFormatException e) {
            throw new ArgsBindingException("参数 " + key + " 必须为整数", e);
        }
    }

    /**
     * 解析浮点数参数（兼容 Number 和数字字符串），并套用 min/max 边界规则
     */
    static double parseDouble(String key, Object raw, Param param) {
        if (raw instanceof Number number) return applyDoubleBounds(key, number.doubleValue(), param);
        try {
            return applyDoubleBounds(key, Double.parseDouble(raw.toString().strip()), param);
        } catch (NumberFormatException e) {
            throw new ArgsBindingException("参数 " + key + " 必须为数值", e);
        }
    }

    /**
     * 检查整数是否落在 @Param(min, max) 范围内；配了 clamp=true 时自动钳到边界，否则报错
     */
    private static long applyLongBounds(String key, long value, Param param) {
        if (param == null) return value;
        if (param.min() != Long.MIN_VALUE && value < param.min()) {
            Checks.isTrue(param.clamp(), () -> new ArgsBindingException("参数 " + key + " 不能小于 " + param.min()));
            return param.min();
        }
        if (param.max() != Long.MAX_VALUE && value > param.max()) {
            Checks.isTrue(param.clamp(), () -> new ArgsBindingException("参数 " + key + " 不能大于 " + param.max()));
            return param.max();
        }
        return value;
    }

    /**
     * 检查浮点数是否落在 @Param(min, max) 范围内；配了 clamp=true 时自动钳到边界，否则报错
     */
    private static double applyDoubleBounds(String key, double value, Param param) {
        if (param == null) return value;
        if (param.min() != Long.MIN_VALUE && value < param.min()) {
            Checks.isTrue(param.clamp(), () -> new ArgsBindingException("参数 " + key + " 不能小于 " + param.min()));
            value = param.min();
        }
        if (param.max() != Long.MAX_VALUE && value > param.max()) {
            Checks.isTrue(param.clamp(), () -> new ArgsBindingException("参数 " + key + " 不能大于 " + param.max()));
            value = param.max();
        }
        return value;
    }

    /**
     * 解析布尔参数：默认兼容模型常传的 "true"/"false"/"1"/"0"，标了 @Param(strict=true) 时只认严格 Boolean
     */
    static boolean parseBoolean(String key, Object raw, Param param) {
        if (raw instanceof Boolean boolVal) return boolVal;
        boolean allowLooseString = param == null || !param.strict();
        if (!(raw instanceof String text) || !allowLooseString) {
            throw new ArgsBindingException("参数 " + key + " 必须为布尔值");
        }
        String stripped = text.strip();
        if ("true".equalsIgnoreCase(stripped) || "1".equals(stripped)) return true;
        if ("false".equalsIgnoreCase(stripped) || "0".equals(stripped)) return false;
        throw new ArgsBindingException("参数 " + key + " 必须为布尔值");
    }

    /**
     * 不区分大小写地匹配枚举项（同时认协议线上的 wireValue 和 Java 枚举名），匹配不到时把全部合法值提示出来
     */
    static Object parseEnum(String key, Class<?> enumClass, Object raw) {
        String text = raw.toString().strip();
        List<String> wireValues = TypeMapper.enumWireValues(enumClass);
        Object[] constants = enumClass.getEnumConstants();

        for (int i = 0; i < constants.length; i++) {
            Enum<?> constant = (Enum<?>) constants[i];
            if (wireValues.get(i).equalsIgnoreCase(text) || constant.name().equalsIgnoreCase(text)) {
                return constant;
            }
        }
        throw new ArgsBindingException("参数 " + key + " 取值无效，允许值：" + String.join(", ", wireValues));
    }

    /**
     * 核对转换后的值是否在 @Param(enumValues = ...) 显式白名单里，不在就报错并列出全部允许值
     */
    static void validateEnumValues(String key, Object converted, Param param) {
        if (param == null || param.enumValues().length == 0 || converted == null) return;
        String text = converted.toString();
        for (String allowed : param.enumValues()) {
            if (allowed.equals(text)) return;
        }
        throw new ArgsBindingException("参数 " + key + " 取值无效，允许值：" + String.join(", ", param.enumValues()));
    }
}
