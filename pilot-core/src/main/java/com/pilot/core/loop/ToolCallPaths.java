package com.pilot.core.loop;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;

import com.pilot.core.message.ToolCall;
import com.pilot.core.message.ToolNames;
import com.pilot.core.tool.Tool;
import com.pilot.core.tool.ToolPaths;

/**
 * 工具调用读写路径与目标描述解析工具：优先采信工具自声明资源，缺省时按工具名参数约定回退并统一校验路径形状
 */
final class ToolCallPaths {

    private ToolCallPaths() {
    }

    /**
     * 生成「工具名 目标」短描述，供压缩占位符与上下文钉子还原原调用语义
     */
    static String describe(ToolCall call) {
        Map<String, Object> args = call.args();
        if (args == null) return call.name();
        Object target = args.get("path");
        if (target != null) return call.name() + " " + target;
        String special = describeMoveOrPatch(call.name(), args);
        if (special != null) return special;
        target = args.get("pattern");
        if (target == null) target = args.get("command");
        return target == null ? call.name() : call.name() + " " + target;
    }

    /**
     * 专门拼 move_file（源 -> 目标）和 apply_patch（从补丁头抽出文件清单）的短描述
     */
    private static String describeMoveOrPatch(String toolName, Map<String, Object> args) {
        if (ToolNames.MOVE_FILE.equals(toolName)) {
            Object source = args.get("source");
            Object dest = args.get("destination");
            return source != null || dest != null ? toolName + " " + source + " -> " + dest : null;
        }
        if (ToolNames.APPLY_PATCH.equals(toolName) && args.get("patch") instanceof String patch) {
            List<String> patchPaths = ToolPaths.fromPatch(patch);
            return patchPaths.isEmpty() ? null : toolName + " " + String.join(", ", patchPaths);
        }
        return null;
    }

    /**
     * 按工具声明归集读写路径；工具未声明或查不到实例时回退到按工具名解析
     */
    static void collectTouched(ToolCall call, Set<String> read, Set<String> modified, Function<String, Tool> lookup) {
        Map<String, Object> args = call.args();
        if (args == null) return;

        // 优先信工具自己通过 readPaths/writtenPaths 声明的路径，最准
        Tool tool = lookup == null ? null : lookup.apply(call.name());
        if (collectDeclaredPaths(tool, args, read, modified)) return;

        // 拿不到工具实例或没声明时，按常见文件类工具的参数名兜底抽取
        switch (call.name()) {
            case ToolNames.READ_FILE -> addTrackedPath(read, args.get("path"));
            case ToolNames.EDIT_FILE, ToolNames.CREATE_FILE, ToolNames.DELETE_FILE ->
                addTrackedPath(modified, args.get("path"));
            case ToolNames.MOVE_FILE -> {
                addTrackedPath(modified, args.get("source"));
                addTrackedPath(modified, args.get("destination"));
            }
            case ToolNames.APPLY_PATCH -> {
                if (args.get("patch") instanceof String patch) {
                    addTrackedPaths(modified, ToolPaths.fromPatch(patch));
                }
            }
            default -> {
            }
        }
    }

    static void collectTouched(ToolCall call, Set<String> read, Set<String> modified) {
        collectTouched(call, read, modified, name -> null);
    }

    static boolean validTrackedPath(String path) {
        return ToolPaths.valid(path);
    }

    private static void addTrackedPaths(Set<String> target, List<String> values) {
        for (String value : values) {
            addTrackedPath(target, value);
        }
    }

    /**
     * 从工具实例读取显式声明的读写路径；两者都空返回 false 让上层走兜底分支
     */
    private static boolean collectDeclaredPaths(Tool tool, Map<String, Object> args, Set<String> read,
        Set<String> modified) {
        if (tool == null) return false;
        List<String> declaredReads = tool.readPaths(args);
        List<String> declaredWrites = tool.writtenPaths(args);
        if (declaredReads.isEmpty() && declaredWrites.isEmpty()) return false;
        addTrackedPaths(read, declaredReads);
        addTrackedPaths(modified, declaredWrites);
        return true;
    }

    /**
     * 过滤掉非法路径形状（如含换行或空串），合法才记入追踪集合
     */
    private static void addTrackedPath(Set<String> target, Object value) {
        if (!(value instanceof String path)) return;
        String trimmed = path.strip();
        if (validTrackedPath(trimmed)) target.add(trimmed);
    }
}
