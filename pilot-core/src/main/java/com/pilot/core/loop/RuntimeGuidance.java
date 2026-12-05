package com.pilot.core.loop;

import java.util.LinkedHashSet;

/**
 * 单次采样可见的运行时控制提示。它不进入 messages，因此不会伪装成用户意图，
 * checkpoint 与最终 conversation 也不会把它永久保存下来。
 */
final class RuntimeGuidance {
    private final LinkedHashSet<String> pending = new LinkedHashSet<>();

    void add(String value) {
        if (value != null && !value.isBlank()) {
            pending.add(value.strip());
        }
    }

    void clear() {
        pending.clear();
    }

    String render(String policyGuidance) {
        String local = pending.isEmpty() ? null : String.join("\n\n", pending);
        return merge(local, policyGuidance);
    }

    static String merge(String first, String second) {
        boolean hasFirst = first != null && !first.isBlank();
        boolean hasSecond = second != null && !second.isBlank();
        if (!hasFirst) {
            return hasSecond ? second.strip() : null;
        }
        if (!hasSecond) {
            return first.strip();
        }
        String left = first.strip();
        String right = second.strip();
        return left.equals(right) || left.contains(right) ? left : left + "\n\n" + right;
    }
}
