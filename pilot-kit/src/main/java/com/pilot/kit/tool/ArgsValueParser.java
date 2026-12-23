package com.pilot.kit.tool;

import com.pilot.kit.schema.Param;
import com.pilot.kit.schema.TypeMapper;
import com.pilot.kit.util.Checks;

import java.util.List;

/**
 * 工具参数标量解析与约束校验辅助类（负责整数、浮点、布尔、枚举解析及边界裁剪）
 */
final class ArgsValueParser {

    private ArgsValueParser() {
    }

    static long parseInteger(String key, Object raw, Param param) {
        long parsed;
        if (raw instanceof Number number) {
            if (raw instanceof Double || raw instanceof Float) {
                double doubleVal = number.doubleValue();
                Checks.isTrue(Double.isFinite(doubleVal) && doubleVal == number.longValue(),
                        () -> new ArgsBindingException("参数 " + key + " 必须为整数"));
            }
            parsed = number.longValue();
        } else {
            try {
                parsed = Long.parseLong(raw.toString().strip());
            } catch (NumberFormatException e) {
                throw new ArgsBindingException("参数 " + key + " 必须为整数", e);
            }
        }
        return applyLongBounds(key, parsed, param);
    }

    static double parseDouble(String key, Object raw, Param param) {
        double parsed;
        if (raw instanceof Number number) {
            parsed = number.doubleValue();
        } else {
            try {
                parsed = Double.parseDouble(raw.toString().strip());
            } catch (NumberFormatException e) {
                throw new ArgsBindingException("参数 " + key + " 必须为数值", e);
            }
        }
        return applyDoubleBounds(key, parsed, param);
    }

    private static long applyLongBounds(String key, long value, Param param) {
        if (param == null) {
            return value;
        }
        if (param.min() != Long.MIN_VALUE && value < param.min()) {
            if (param.clamp()) {
                return param.min();
            }
            throw new ArgsBindingException("参数 " + key + " 不能小于 " + param.min());
        }
        if (param.max() != Long.MAX_VALUE && value > param.max()) {
            if (param.clamp()) {
                return param.max();
            }
            throw new ArgsBindingException("参数 " + key + " 不能大于 " + param.max());
        }
        return value;
    }

    private static double applyDoubleBounds(String key, double value, Param param) {
        if (param == null) {
            return value;
        }
        if (param.min() != Long.MIN_VALUE && value < param.min()) {
            if (param.clamp()) {
                value = param.min();
            } else {
                throw new ArgsBindingException("参数 " + key + " 不能小于 " + param.min());
            }
        }
        if (param.max() != Long.MAX_VALUE && value > param.max()) {
            if (param.clamp()) {
                value = param.max();
            } else {
                throw new ArgsBindingException("参数 " + key + " 不能大于 " + param.max());
            }
        }
        return value;
    }

    static boolean parseBoolean(String key, Object raw, Param param) {
        if (raw instanceof Boolean boolVal) {
            return boolVal;
        }
        boolean allowLooseString = param == null || !param.strict();
        if (raw instanceof String text && allowLooseString) {
            String stripped = text.strip();
            if ("true".equalsIgnoreCase(stripped) || "1".equals(stripped)) {
                return true;
            }
            if ("false".equalsIgnoreCase(stripped) || "0".equals(stripped)) {
                return false;
            }
        }
        throw new ArgsBindingException("参数 " + key + " 必须为布尔值");
    }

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

    static void validateEnumValues(String key, Object converted, Param param) {
        if (param == null || param.enumValues().length == 0 || converted == null) {
            return;
        }
        String text = converted.toString();
        for (String allowed : param.enumValues()) {
            if (allowed.equals(text)) {
                return;
            }
        }
        throw new ArgsBindingException("参数 " + key + " 取值无效，允许值：" + String.join(", ", param.enumValues()));
    }
}
