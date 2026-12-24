package com.pilot.core.browser;

import com.pilot.core.tool.ToolSupport;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * 浏览器页面交互与表单/等待动作参数校验工具（click / hover / fill / type / paste / fill_form / select / scroll / drag / dialog / wait）
 */
final class BrowserCommandInteraction {

    private static final int MAX_FILL_FORM_FIELDS = 40; // fill_form 单次最大字段数
    private static final Set<String> SCROLL_DIRECTIONS = Set.of("up", "down", "left", "right");
    private static final Set<String> WAIT_STATES = Set.of("visible", "hidden", "attached", "detached");
    private static final Set<String> WAIT_LOAD_STATES = Set.of("domcontentloaded", "load", "networkidle");

    private BrowserCommandInteraction() {
    }

    /**
     * click / dblclick / right_click 共用 click op，支持 ref/selector 或坐标 (x, y) 与光标标签 label
     */
    static String click(String action, Map<String, Object> args, Map<String, Object> command) {
        command.put("op", "click");
        if ("dblclick".equals(action)) {
            command.put("clickCount", 2);
        } else if ("right_click".equals(action)) {
            command.put("button", "right");
        }
        BrowserCommandArgs.copy(args, command, "label");
        BrowserCommandArgs.copy(args, command, "onDialog");
        BrowserCommandArgs.copy(args, command, "dialogAction");
        BrowserCommandArgs.copy(args, command, "promptText");
        return BrowserCommandArgs.targetOrCoords(args, command, "x", "y");
    }

    static String hover(Map<String, Object> args, Map<String, Object> command) {
        BrowserCommandArgs.copy(args, command, "label");
        return BrowserCommandArgs.targetOrCoords(args, command, "x", "y");
    }

    /**
     * fill / type：text 必须是字符串，空串照收（用于清空输入框）
     */
    static String text(String action, Map<String, Object> args, Map<String, Object> command) {
        Object raw = args.get("text");
        if (!(raw instanceof String value)) {
            return action + " 需要 text";
        }
        command.put("text", value);
        BrowserCommandArgs.copyFlag(args, command, "submit");
        BrowserCommandArgs.copyFlag(args, command, "clear");
        return null;
    }

    static String paste(Map<String, Object> args, Map<String, Object> command) {
        String plain = args.get("text") instanceof String s ? s : null;
        String html = args.get("html") instanceof String s ? s : null;
        if ((plain == null || plain.isEmpty()) && (html == null || html.isEmpty())) {
            return "paste 需要 text 或 html";
        }
        if (plain != null) {
            command.put("text", plain);
        }
        if (html != null) {
            command.put("html", html);
        }
        return null;
    }

    static String fillForm(Map<String, Object> args, Map<String, Object> command) {
        Object rawFields = args.get("fields");
        if (!(rawFields instanceof List<?> list) || list.isEmpty() || list.size() > MAX_FILL_FORM_FIELDS) {
            return "fill_form 的 fields 必须是包含 1–" + MAX_FILL_FORM_FIELDS + " 项字段对象的数组";
        }
        List<Map<String, Object>> normalizedFields = new ArrayList<>();
        for (int i = 0; i < list.size(); i++) {
            Map<String, Object> fieldArgs = BrowserCommandArgs.toStringKeyMap(list.get(i));
            if (fieldArgs == null) {
                return "fill_form 第 " + (i + 1) + " 项必须是对象";
            }
            Map<String, Object> field = normalizeFormField(fieldArgs);
            if (field == null) {
                return "fill_form 第 " + (i + 1) + " 项缺少定位键（ref / selector / targetText / role / label）";
            }
            Object rawValue = fieldArgs.get("value");
            if (rawValue instanceof String || rawValue instanceof Boolean) {
                field.put("value", rawValue);
            } else if (rawValue instanceof Number n && Double.isFinite(n.doubleValue())) {
                field.put("value", String.valueOf(n));
            } else {
                return "fill_form 第 " + (i + 1) + " 项缺少有效 value（支持文本、布尔或数字）";
            }
            String kind = ToolSupport.stringArg(fieldArgs, "kind");
            if (kind != null) {
                field.put("kind", kind.toLowerCase(Locale.ROOT));
            }
            BrowserCommandArgs.copy(fieldArgs, field, "frame");
            BrowserCommandArgs.copyFlag(fieldArgs, field, "exact");
            normalizedFields.add(field);
        }
        command.put("fields", List.copyOf(normalizedFields));
        BrowserCommandArgs.copyFlag(args, command, "submit");
        BrowserCommandArgs.copy(args, command, "submitRef");
        BrowserCommandArgs.copy(args, command, "submitSelector");
        return null;
    }

    static String select(Map<String, Object> args, Map<String, Object> command) {
        List<String> values = BrowserCommandArgs.strings(args.get("values"));
        if (values.isEmpty()) {
            return "select 需要 values";
        }
        command.put("values", values);
        return null;
    }

    static String scroll(Map<String, Object> args, Map<String, Object> command) {
        String problem = copyScrollDirection(args, command);
        if (problem != null) return problem;
        problem = copyScrollAmount(args, command);
        if (problem != null) return problem;
        if (args.get("x") != null || args.get("y") != null) {
            return BrowserCommandArgs.coords(args, command, "x", "y", "scroll");
        }
        BrowserCommandArgs.copy(args, command, "frame");
        return null;
    }

    static String drag(Map<String, Object> args, Map<String, Object> command) {
        String problem = BrowserCommandArgs.targetOrCoords(args, command, "x", "y");
        if (problem != null) {
            return "drag 起点需要 ref/selector 或坐标 (x, y)";
        }
        String targetRef = ToolSupport.stringArg(args, "targetRef");
        String targetSelector = ToolSupport.stringArg(args, "targetSelector");
        if (targetRef != null) {
            command.put("targetRef", targetRef);
            BrowserCommandArgs.copy(args, command, "frame");
        } else if (targetSelector != null) {
            command.put("targetSelector", targetSelector);
            BrowserCommandArgs.copy(args, command, "frame");
        } else if (args.get("targetX") != null || args.get("targetY") != null) {
            String dstProblem = BrowserCommandArgs.coords(args, command, "targetX", "targetY", "drag 终点");
            if (dstProblem != null) {
                return dstProblem;
            }
        } else {
            return "drag 终点需要 targetRef / targetSelector 或坐标 (targetX, targetY)";
        }
        Object rawSteps = args.get("dragSteps");
        if (rawSteps == null) return null;
        Integer steps = BrowserCommandArgs.intInRange(rawSteps, 2, 40);
        if (steps == null) return "drag 的 dragSteps 必须是 2–40 的整数";
        command.put("steps", steps);
        return null;
    }

    static String dialog(Map<String, Object> args, Map<String, Object> command) {
        Object accept = args.get("accept");
        if (accept == null) return null;
        if (!(accept instanceof Boolean value)) return "dialog 的 accept 必须是布尔值 true/false";
        command.put("accept", value);
        if (args.get("promptText") instanceof String promptText) command.put("promptText", promptText);
        return null;
    }

    /**
     * wait：ms 收敛到 0–15000，支持 text / selector / url / responseUrl / loadState / frame 与 state
     */
    static String waitFor(Map<String, Object> args, Map<String, Object> command) {
        BrowserCommandArgs.copy(args, command, "text");
        BrowserCommandArgs.copy(args, command, "selector");
        BrowserCommandArgs.copy(args, command, "url");
        BrowserCommandArgs.copy(args, command, "frame");
        String problem = copyWaitResponseUrl(args, command);
        if (problem != null) return problem;
        problem = copyWaitState(args, command);
        if (problem != null) return problem;
        problem = copyWaitLoadState(args, command);
        if (problem != null) return problem;
        BrowserCommandArgs.copyWaitMs(args, command);
        return null;
    }

    private static String copyScrollDirection(Map<String, Object> args, Map<String, Object> command) {
        String direction = ToolSupport.stringArg(args, "direction");
        if (direction == null) return null;
        String normalized = direction.toLowerCase(Locale.ROOT);
        if (!SCROLL_DIRECTIONS.contains(normalized)) return "scroll 的 direction 必须是 up、down、left 或 right";
        command.put("direction", normalized);
        return null;
    }

    private static String copyScrollAmount(Map<String, Object> args, Map<String, Object> command) {
        Object rawAmount = args.get("amount");
        if (rawAmount == null) return null;
        Integer amount = BrowserCommandArgs.intInRange(rawAmount, 1, 5000);
        if (amount == null) return "scroll 的 amount 必须是 1–5000 的整数";
        command.put("amount", amount);
        return null;
    }

    private static String copyWaitResponseUrl(Map<String, Object> args, Map<String, Object> command) {
        Object rawResponseUrl = args.get("responseUrl");
        if (rawResponseUrl == null) return null;
        if (!(rawResponseUrl instanceof String raw) || raw.isBlank()) {
            return "wait 的 responseUrl 必须是非空字符串";
        }
        command.put("responseUrl", raw.strip());
        BrowserCommandArgs.copy(args, command, "method");
        return null;
    }

    private static String copyWaitState(Map<String, Object> args, Map<String, Object> command) {
        String state = ToolSupport.stringArg(args, "state");
        if (state == null) return null;
        String normalized = state.toLowerCase(Locale.ROOT);
        if (!WAIT_STATES.contains(normalized)) return "wait 的 state 必须是 visible、hidden、attached 或 detached";
        command.put("state", normalized);
        return null;
    }

    private static String copyWaitLoadState(Map<String, Object> args, Map<String, Object> command) {
        Object rawLoadState = args.get("loadState");
        if (rawLoadState == null) return null;
        String normalized = BrowserCommandArgs.normalizeOption(rawLoadState);
        if (!WAIT_LOAD_STATES.contains(normalized)) {
            return "wait 的 loadState 必须是 domcontentloaded、load 或 networkidle";
        }
        command.put("loadState", normalized);
        return null;
    }

    private static Map<String, Object> normalizeFormField(Map<String, Object> fieldArgs) {
        Map<String, Object> field = new LinkedHashMap<>();
        BrowserCommandArgs.copy(fieldArgs, field, "ref");
        BrowserCommandArgs.copy(fieldArgs, field, "selector");
        BrowserCommandArgs.copy(fieldArgs, field, "targetText");
        BrowserCommandArgs.copy(fieldArgs, field, "role");
        BrowserCommandArgs.copy(fieldArgs, field, "label");
        return field.isEmpty() ? null : field;
    }
}
