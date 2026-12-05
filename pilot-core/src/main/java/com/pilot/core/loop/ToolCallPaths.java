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
 * 工具调用参数里「读了哪些文件、改了哪些文件」的集中解析。
 *
 * <p>优先使用工具自己声明的资源（{@link Tool#readPaths}/{@link Tool#writtenPaths}）；
 * 没有声明或拿不到工具实例时，回退到按工具名认识参数键。两条路径最终都经过同样的路径校验。
 */
final class ToolCallPaths {
    private ToolCallPaths() {
    }

    /** callId → 「工具名 目标」，用于占位符里告诉模型这条输出原本是什么。 */
    static String describe(ToolCall call) {
        Map<String, Object> args = call.args();
        Object target = args == null ? null : args.get("path");
        if (target == null && args != null && ToolNames.MOVE_FILE.equals(call.name())) {
            Object source = args.get("source");
            Object dest = args.get("destination");
            if (source != null || dest != null) {
                return call.name() + " " + String.valueOf(source) + " -> " + String.valueOf(dest);
            }
        }
        if (target == null && args != null && ToolNames.APPLY_PATCH.equals(call.name())
            && args.get("patch") instanceof String patch) {
            List<String> patchPaths = ToolPaths.fromPatch(patch);
            if (!patchPaths.isEmpty()) {
                return call.name() + " " + String.join(", ", patchPaths);
            }
        }
        if (target == null && args != null) {
            target = args.get("pattern");
        }
        if (target == null && args != null) {
            target = args.get("command");
        }
        return target == null ? call.name() : call.name() + " " + target;
    }

    /** 按工具声明归类；工具没有声明资源时回退到按名称解析。 */
    static void collectTouched(ToolCall call, Set<String> read, Set<String> modified, Function<String, Tool> lookup) {
        Map<String, Object> args = call.args();
        if (args == null) {
            return;
        }
        Tool tool = lookup == null ? null : lookup.apply(call.name());
        if (tool != null) {
            List<String> declaredReads = tool.readPaths(args);
            List<String> declaredWrites = tool.writtenPaths(args);
            if (!declaredReads.isEmpty() || !declaredWrites.isEmpty()) {
                addTrackedPaths(read, declaredReads);
                addTrackedPaths(modified, declaredWrites);
                return;
            }
        }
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

    private static void addTrackedPath(Set<String> target, Object value) {
        if (value instanceof String path) {
            String trimmed = path.strip();
            if (validTrackedPath(trimmed)) {
                target.add(trimmed);
            }
        }
    }
}
