package com.pilot.core.browser;

import com.pilot.core.tool.ToolSupport;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * 浏览器命令通用参数提取、目标定位、坐标与范围校验辅助类
 */
final class BrowserCommandArgs {

    static final int MAX_OWNERSHIP_ID_CHARS = 128; // 所有权/泳道/标签 ID 最大长度
    static final Pattern REQUEST_ID_PATTERN = Pattern.compile("[A-Za-z0-9._-]{1,64}"); // 网络请求 ID 格式校验

    private BrowserCommandArgs() {
    }

    /**
     * 必须先有 ref、selector 或语义目标的动作；screenshot / inspect / scroll / paste 仅在显式指定目标时要求
     */
    static boolean needsTarget(String action, Map<String, Object> args) {
        return switch (action) {
            case "download", "fill", "type", "select", "check", "uncheck", "upload", "inspect_element" -> true;
            case "screenshot", "inspect", "scroll", "paste" -> hasTargetArg(args);
            default -> false;
        };
    }

    static boolean hasTargetArg(Map<String, Object> args) {
        return args.get("ref") != null || args.get("selector") != null || args.get("targetText") != null
                || args.get("role") != null;
    }

    static String target(Map<String, Object> args, Map<String, Object> command) {
        String ref = ToolSupport.stringArg(args, "ref");
        String selector = ToolSupport.stringArg(args, "selector");
        String targetText = ToolSupport.stringArg(args, "targetText");
        String role = ToolSupport.stringArg(args, "role");
        if (ref == null && selector == null && targetText == null && role == null) {
            return "需要 ref（来自 snapshot）或 selector（也支持 targetText / role）";
        }
        if (ref != null) {
            command.put("ref", ref);
        } else if (selector != null) {
            command.put("selector", selector);
        } else {
            if (role != null) {
                command.put("role", role);
            }
            if (targetText != null) {
                command.put("targetText", targetText);
            }
            copyFlag(args, command, "exact");
        }
        copy(args, command, "frame");
        return null;
    }

    static String targetOrCoords(Map<String, Object> args, Map<String, Object> command, String xKey, String yKey) {
        if (hasTargetArg(args)) {
            return target(args, command);
        }
        if (args.get(xKey) != null || args.get(yKey) != null) {
            return coords(args, command, xKey, yKey, "操作");
        }
        return "需要 ref（来自 snapshot）、selector 或坐标 (" + xKey + ", " + yKey + ")（也支持 targetText / role）";
    }

    static String coords(Map<String, Object> args, Map<String, Object> command, String xKey, String yKey,
            String prefix) {
        Object rx = args.get(xKey);
        Object ry = args.get(yKey);
        if (!(rx instanceof Number nx) || !(ry instanceof Number ny) || !Double.isFinite(nx.doubleValue())
                || !Double.isFinite(ny.doubleValue())) {
            return prefix + " 需要成对的数字坐标 (" + xKey + ", " + yKey + ")";
        }
        int x = Math.max(0, Math.min(4096, (int) Math.round(nx.doubleValue())));
        int y = Math.max(0, Math.min(4096, (int) Math.round(ny.doubleValue())));
        command.put(xKey, x);
        command.put(yKey, y);
        return null;
    }

    static String dimension(Map<String, Object> args, Map<String, Object> command, String key, int min, int max) {
        Integer value = intInRange(args.get(key), min, max);
        if (value == null) {
            return "resize 的 " + key + " 必须是 " + min + "–" + max + " 的整数";
        }
        command.put(key, value);
        return null;
    }

    static String copyMaxBodyChars(Map<String, Object> args, Map<String, Object> command) {
        Object rawMax = args.get("maxBodyChars");
        if (rawMax == null) {
            return null;
        }
        Integer max = intInRange(rawMax, 100, 2000);
        if (max == null) {
            return "maxBodyChars 必须是 100–2000 的整数";
        }
        command.put("maxBodyChars", max);
        return null;
    }

    static void copyWaitMs(Map<String, Object> args, Map<String, Object> command) {
        if (args.get("ms") instanceof Number ms) {
            command.put("ms", Math.max(0, Math.min(15_000, ms.longValue())));
        }
    }

    static void copy(Map<String, Object> args, Map<String, Object> command, String key) {
        String value = ToolSupport.stringArg(args, key);
        if (value != null) {
            command.put(key, value);
        }
    }

    static void copyBounded(Map<String, Object> args, Map<String, Object> command, String key, int maxChars) {
        putBounded(command, key, ToolSupport.stringArg(args, key), maxChars);
    }

    static void putBounded(Map<String, Object> command, String key, String raw, int maxChars) {
        if (raw == null || raw.isBlank()) {
            return;
        }
        String trimmed = raw.strip();
        command.put(key, trimmed.length() > maxChars ? trimmed.substring(0, maxChars) : trimmed);
    }

    static void copyFlag(Map<String, Object> args, Map<String, Object> command, String key) {
        if (Boolean.TRUE.equals(args.get(key))) {
            command.put(key, true);
        }
    }

    static List<String> strings(Object value) {
        List<String> out = new ArrayList<>();
        if (value instanceof String single) {
            if (!single.isBlank()) out.add(single.strip());
            return out;
        }
        if (!(value instanceof List<?> list)) return out;
        for (Object item : list) {
            if (item == null) continue;
            String text = String.valueOf(item);
            if (!text.isBlank()) out.add(text.strip());
        }
        return out;
    }

    static Map<String, Object> toStringKeyMap(Object raw) {
        if (!(raw instanceof Map<?, ?> rawMap)) {
            return null;
        }
        Map<String, Object> copy = new LinkedHashMap<>();
        rawMap.forEach((k, v) -> {
            if (k != null) {
                copy.put(String.valueOf(k), v);
            }
        });
        return copy;
    }

    static String normalizeOption(Object raw) {
        return raw instanceof String s ? s.strip().toLowerCase(Locale.ROOT) : "";
    }

    static Integer intInRange(Object raw, int min, int max) {
        if (!(raw instanceof Number n)) {
            return null;
        }
        double value = n.doubleValue();
        if (!Double.isFinite(value) || value != Math.rint(value) || value < min || value > max) {
            return null;
        }
        return n.intValue();
    }
}
