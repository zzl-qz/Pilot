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

        /** 退出作用域时弹出当前捕获器并恢复外层句柄，避免 ThreadLocal 泄漏 */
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

    /** 开启指定断言主题的同线程原文旁路捕获，配合 try-with-resources 使用 */
    static TextCapture captureSubject(String subject) {
        TextCapture capture = new TextCapture(subject, ACTIVE_CAPTURE.get());
        ACTIVE_CAPTURE.set(capture);
        return capture;
    }

    /** 校验文本的必含/禁含规则；若当前线程正在旁路捕获同名主题，顺手把原文存下来给变量提取用 */
    static void checkTextAssertions(String text, List<String> mustContain, List<String> mustNotContain, String subject,
                                    List<String> failures) {
        // 先兜底空串并喂给旁路捕获器，避免调用方重复读响应流
        String safe = text == null ? "" : text;
        TextCapture capture = ACTIVE_CAPTURE.get();
        if (capture != null && capture.targetSubject.equals(subject)) {
            capture.captured = safe;
        }

        // 逐条检查必须出现的子串
        for (String expected : mustContain) {
            if (expected != null && !safe.contains(expected)) {
                failures.add(subject + "缺少预期文本: \"" + expected + "\"");
            }
        }

        // 逐条检查禁止出现的子串（空串跳过，防止所有文本都误判命中）
        for (String forbidden : mustNotContain) {
            if (forbidden != null && !forbidden.isEmpty() && safe.contains(forbidden)) {
                failures.add(subject + "包含禁止文本: \"" + forbidden + "\"");
            }
        }
    }

    /** 解析 JSON 并依次校验路径存在性（jsonPathExists）与精确相等断言（jsonPathEquals） */
    static void checkJsonAssertions(String rawJson, List<String> existsPaths, Map<String, Object> equalsPaths,
                                    String subject, List<String> failures) {
        if (existsPaths.isEmpty() && equalsPaths.isEmpty()) {
            return;
        }

        // 先把原文解析成 JSON 树，格式坏掉或空文档直接报失败并返回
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

        // 校验要求非空存在的路径
        for (String path : existsPaths) {
            JsonNode resolved = evaluate(root, path);
            if (resolved == null || resolved.isMissingNode() || resolved.isNull()) {
                failures.add(subject + "路径不存在或为空: " + path);
            }
        }

        // 校验要求值相等的路径（缺失和值不相等分开报，方便定位）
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

        // 跳过开头的 $ 或 $. 前缀，从根节点按段向前游标推进
        String path = rawPath.strip();
        int idx = skipRootPrefix(path);
        JsonNode current = root;
        while (idx < path.length() && current != null && !current.isMissingNode()) {
            char ch = path.charAt(idx);
            if (ch == '.') {
                idx++;
                continue;
            }
            // 方括号段既可能是数组下标 [0]，也可能是带引号的对象键 ["a.b"]
            if (ch == '[') {
                int close = path.indexOf(']', idx + 1);
                current = close < 0 ? null : stepBracketToken(current, path.substring(idx + 1, close).strip());
                idx = close < 0 ? path.length() : close + 1;
                continue;
            }
            // 普通字段名段：读到下一个 '.' 或 '[' 为止
            int end = nextFieldEnd(path, idx);
            current = current.isObject() ? current.get(path.substring(idx, end)) : null;
            idx = end;
        }
        return current;
    }

    /** 计算跳过可选根前缀 "$" 或 "$." 后的起始扫描下标 */
    private static int skipRootPrefix(String path) {
        if (!path.startsWith("$")) {
            return 0;
        }
        return path.length() > 1 && path.charAt(1) == '.' ? 2 : 1;
    }

    /** 定位当前字段名段结束的位置（遇到 '.' 或 '[' 停止） */
    private static int nextFieldEnd(String path, int start) {
        int idx = start;
        while (idx < path.length() && path.charAt(idx) != '.' && path.charAt(idx) != '[') {
            idx++;
        }
        return idx;
    }

    /** 解析方括号内部 token：带引号当对象键取属性，纯整数当数组下标防越界取值 */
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

    /** 判断 token 是否被成对的单引号或双引号包裹 */
    private static boolean isQuoted(String token) {
        return token.length() >= 2
                && ((token.startsWith("\"") && token.endsWith("\"")) || (token.startsWith("'") && token.endsWith("'")));
    }

    /** 对比 JSON 节点与期望值：数值按数学值比，布尔/字符串按类型精确比，其余转树深比 */
    private static boolean jsonValueEquals(JsonNode actual, Object expected) {
        if (expected == null) {
            return actual.isNull();
        }
        if (expected instanceof Number num && actual.isNumber()) return numberEquals(actual, num);
        if (expected instanceof Boolean bool) return actual.isBoolean() && actual.asBoolean() == bool;
        if (expected instanceof String str) return actual.isString() && str.equals(actual.asString());
        return actual.equals(Jsons.mapper().valueToTree(expected));
    }

    /** 优先用 BigDecimal 比较数值（让 1 与 1.0 相等），非十进制特殊值回退 double 比较 */
    private static boolean numberEquals(JsonNode actual, Number num) {
        try {
            return actual.decimalValue().compareTo(new BigDecimal(num.toString())) == 0;
        } catch (NumberFormatException ignored) {
            return Double.compare(actual.doubleValue(), num.doubleValue()) == 0;
        }
    }
}
