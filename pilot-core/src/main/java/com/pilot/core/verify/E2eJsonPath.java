package com.pilot.core.verify;

import com.pilot.kit.wire.Jsons;
import tools.jackson.databind.JsonNode;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;

/**
 * 轻量确定性 JSON 路径求值与文本/JSON 断言辅助类，供 E2eSpecRunner、E2eScenarioExecutors 与 E2eLoopbackHttp 复用
 */
final class E2eJsonPath {

    private static final ThreadLocal<TextCapture> ACTIVE_CAPTURE = new ThreadLocal<>(); // 当前线程的断言原文捕获栈顶

    /**
     * 同线程文本断言旁路捕获句柄，供 HTTP 场景在不重复读取流的前提下提取 JSONPath 变量
     */
    static class TextCapture implements AutoCloseable {

        private final String targetSubject; // 需捕获的断言主题名
        private final TextCapture previous; // 外层嵌套捕获句柄
        private String captured; // 捕获到的文本快照

        private TextCapture(String targetSubject, TextCapture previous) {
            this.targetSubject = targetSubject;
            this.previous = previous;
        }

        String capturedText() {
            return captured;
        }

        @Override
        public void close() {
            if (previous == null) {
                ACTIVE_CAPTURE.remove();
            } else {
                ACTIVE_CAPTURE.set(previous);
            }
        }
    }

    private E2eJsonPath() {
    }

    static TextCapture captureSubject(String subject) {
        TextCapture capture = new TextCapture(subject, ACTIVE_CAPTURE.get());
        ACTIVE_CAPTURE.set(capture);
        return capture;
    }

    static void checkTextAssertions(String text, List<String> mustContain, List<String> mustNotContain, String subject,
                                    List<String> failures) {
        String safe = text == null ? "" : text;
        TextCapture capture = ACTIVE_CAPTURE.get();
        if (capture != null && capture.targetSubject.equals(subject)) {
            capture.captured = safe;
        }
        for (String expected : mustContain) {
            if (expected != null && !safe.contains(expected)) {
                failures.add(subject + "缺少预期文本: \"" + expected + "\"");
            }
        }
        for (String forbidden : mustNotContain) {
            if (forbidden != null && !forbidden.isEmpty() && safe.contains(forbidden)) {
                failures.add(subject + "包含禁止文本: \"" + forbidden + "\"");
            }
        }
    }

    static void checkJsonAssertions(String rawJson, List<String> existsPaths, Map<String, Object> equalsPaths,
                                    String subject, List<String> failures) {
        if (existsPaths.isEmpty() && equalsPaths.isEmpty()) {
            return;
        }
        JsonNode root;
        try {
            root = Jsons.readTree(rawJson == null ? "" : rawJson);
        } catch (RuntimeException e) {
            failures.add(subject + "无法解析为有效 JSON: " + e.getMessage());
            return;
        }
        if (root == null || root.isMissingNode()) {
            failures.add(subject + "内容为空，无法执行 JSON 路径断言");
            return;
        }
        for (String path : existsPaths) {
            JsonNode resolved = evaluate(root, path);
            if (resolved == null || resolved.isMissingNode() || resolved.isNull()) {
                failures.add(subject + "路径不存在或为空: " + path);
            }
        }
        for (Map.Entry<String, Object> entry : equalsPaths.entrySet()) {
            JsonNode resolved = evaluate(root, entry.getKey());
            if (resolved == null || resolved.isMissingNode()) {
                failures.add(subject + "路径不存在: " + entry.getKey());
            } else if (!jsonValueEquals(resolved, entry.getValue())) {
                failures.add(subject + "路径 " + entry.getKey() + " 期望值 " + entry.getValue() + "，实际值 " + resolved);
            }
        }
    }

    /**
     * 轻量确定性 JSON 路径求值器：支持 $.a.b[0].c、a.b、$["x.y"][1]
     */
    static JsonNode evaluate(JsonNode root, String rawPath) {
        if (root == null || rawPath == null || rawPath.isBlank()) {
            return null;
        }
        String path = rawPath.strip();
        int idx = skipRootPrefix(path);
        JsonNode current = root;
        while (idx < path.length() && current != null && !current.isMissingNode()) {
            char ch = path.charAt(idx);
            if (ch == '.') {
                idx++;
                continue;
            }
            if (ch == '[') {
                int close = path.indexOf(']', idx + 1);
                if (close < 0) {
                    return null;
                }
                current = stepBracketToken(current, path.substring(idx + 1, close).strip());
                idx = close + 1;
                continue;
            }
            int end = nextFieldEnd(path, idx);
            current = current.isObject() ? current.get(path.substring(idx, end)) : null;
            idx = end;
        }
        return current;
    }

    private static int skipRootPrefix(String path) {
        if (!path.startsWith("$")) {
            return 0;
        }
        return path.length() > 1 && path.charAt(1) == '.' ? 2 : 1;
    }

    private static int nextFieldEnd(String path, int start) {
        int idx = start;
        while (idx < path.length() && path.charAt(idx) != '.' && path.charAt(idx) != '[') {
            idx++;
        }
        return idx;
    }

    private static JsonNode stepBracketToken(JsonNode current, String token) {
        if (isQuoted(token)) {
            String key = token.substring(1, token.length() - 1);
            return current.isObject() ? current.get(key) : null;
        }
        try {
            int arrayIndex = Integer.parseInt(token);
            return current.isArray() && arrayIndex >= 0 && arrayIndex < current.size() ? current.get(arrayIndex) : null;
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static boolean isQuoted(String token) {
        return token.length() >= 2
                && ((token.startsWith("\"") && token.endsWith("\"")) || (token.startsWith("'") && token.endsWith("'")));
    }

    private static boolean jsonValueEquals(JsonNode actual, Object expected) {
        if (expected == null) {
            return actual.isNull();
        }
        if (expected instanceof Number num && actual.isNumber()) {
            try {
                return actual.decimalValue().compareTo(new BigDecimal(num.toString())) == 0;
            } catch (NumberFormatException ignored) {
                return Double.compare(actual.doubleValue(), num.doubleValue()) == 0;
            }
        }
        if (expected instanceof Boolean bool) {
            return actual.isBoolean() && actual.asBoolean() == bool;
        }
        if (expected instanceof String str) {
            return actual.isString() && str.equals(actual.asString());
        }
        return actual.equals(Jsons.mapper().valueToTree(expected));
    }
}
