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

    // 判断参数里是否传了任意一种元素定位键（ref / selector / targetText / role）
    static boolean hasTargetArg(Map<String, Object> args) {
        return args.get("ref") != null || args.get("selector") != null || args.get("targetText") != null
                || args.get("role") != null;
    }

    // 元素可能在子页面里，传编号或选择器时也要带上它所在的 iframe
    static String target(Map<String, Object> args, Map<String, Object> command) {
        String ref = ToolSupport.stringArg(args, "ref");
        String selector = ToolSupport.stringArg(args, "selector");
        String targetText = ToolSupport.stringArg(args, "targetText");
        String role = ToolSupport.stringArg(args, "role");
        if (ref == null && selector == null && targetText == null && role == null) {
            return "需要 ref（来自 snapshot）或 selector（也支持 targetText / role）";
        }

        // 有快照编号就优先用，找不到编号再看选择器，最后用角色或文字定位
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

    // 优先按元素定位，没有元素定位键时退回成对像素坐标 (x, y)
    static String targetOrCoords(Map<String, Object> args, Map<String, Object> command, String xKey, String yKey) {
        if (hasTargetArg(args)) {
            return target(args, command);
        }
        if (args.get(xKey) != null || args.get(yKey) != null) {
            return coords(args, command, xKey, yKey, "操作");
        }
        return "需要 ref（来自 snapshot）、selector 或坐标 (" + xKey + ", " + yKey + ")（也支持 targetText / role）";
    }

    // 横纵坐标必须成对传入，取整后把每个值限制在 0 到 4096 之间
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

    // 校验 resize 的宽高整数范围并写入命令
    static String dimension(Map<String, Object> args, Map<String, Object> command, String key, int min, int max) {
        Integer value = intInRange(args.get(key), min, max);
        if (value == null) {
            return "resize 的 " + key + " 必须是 " + min + "–" + max + " 的整数";
        }
        command.put(key, value);
        return null;
    }

    // 校验网络响应体截取上限 maxBodyChars（100..2000）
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

    // 一次等待最多 15 秒，负数按不等待处理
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

    // 去掉两端空白后再截取，避免空格挤掉有用内容
    static void putBounded(Map<String, Object> command, String key, String raw, int maxChars) {
        if (raw == null || raw.isBlank()) {
            return;
        }
        String trimmed = raw.strip();
        command.put(key, trimmed.length() > maxChars ? trimmed.substring(0, maxChars) : trimmed);
    }

    // 只有明确打开的开关才写入，没传时让浏览器用自己的默认值
    static void copyFlag(Map<String, Object> args, Map<String, Object> command, String key) {
        if (Boolean.TRUE.equals(args.get(key))) {
            command.put(key, true);
        }
    }

    // 兼容“单字符串”或“字符串数组”两种入参形态，过滤空白项并去首尾空格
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

    // 传过来的键不一定是字符串，转成文字时保留原顺序，跳过空键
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

    // 严格校验是否为有限整数且落在 [min, max] 闭区间（拒绝小数、NaN、无穷大）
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
