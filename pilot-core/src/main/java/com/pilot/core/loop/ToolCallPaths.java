package com.pilot.core.loop;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import com.pilot.core.message.ToolCall;
import com.pilot.core.message.ToolNames;

/**
 * 工具调用参数里「读了哪些文件、改了哪些文件」的集中解析。
 *
 * <p>目前参数仍是模型给的原始 map，所以这里按工具名认识参数键；调用方只依赖本类，
 * 等工具声明自己的资源后再把这段知识移回各工具。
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
            List<String> patchPaths = extractPatchPaths(patch);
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

    /** 按工具名把成功调用的参数归入读集合或写集合；未识别的工具忽略。 */
    static void collectTouched(ToolCall call, Set<String> read, Set<String> modified) {
        Map<String, Object> args = call.args();
        if (args == null) {
            return;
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
                    for (String patchPath : extractPatchPaths(patch)) {
                        addTrackedPath(modified, patchPath);
                    }
                }
            }
            default -> {
            }
        }
    }

    static boolean validTrackedPath(String path) {
        return path != null && !path.isBlank() && path.length() <= 300 && path.indexOf('\n') < 0
            && path.indexOf('\r') < 0 && path.indexOf('<') < 0 && path.indexOf('>') < 0;
    }

    private static void addTrackedPath(Set<String> target, Object value) {
        if (value instanceof String path) {
            String trimmed = path.strip();
            if (validTrackedPath(trimmed)) {
                target.add(trimmed);
            }
        }
    }

    private static List<String> extractPatchPaths(String patch) {
        if (patch == null || patch.isBlank()) {
            return List.of();
        }
        LinkedHashSet<String> paths = new LinkedHashSet<>();
        for (String line : patch.lines().toList()) {
            for (String prefix : List.of("*** Update File: ", "*** Add File: ", "*** Delete File: ", "*** Move to: ")) {
                if (line.startsWith(prefix)) {
                    String candidate = line.substring(prefix.length()).strip();
                    if (validTrackedPath(candidate)) {
                        paths.add(candidate);
                    }
                    break;
                }
            }
        }
        return List.copyOf(paths);
    }
}
