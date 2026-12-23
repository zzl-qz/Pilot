package com.pilot.core.verify;

import com.pilot.kit.wire.Jsons;
import tools.jackson.databind.JsonNode;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;

/**
 * E2E 跨步骤变量提取引擎：支持 JSONPath 标量提取与带输入截断/回溯步数硬上限的正则提取（防 ReDoS）
 */
final class E2eVarExtractor {

    private E2eVarExtractor() {
    }

    /**
     * 从 JSON 文本按路径提取标量变量；全部校验通过后才写入上下文，否则向 failures 追加清晰诊断
     */
    static List<String> extractJsonPaths(String rawJson, Map<String, String> rules, String subject,
                                         Map<String, String> vars, List<String> failures) {
        if (rules == null || rules.isEmpty()) {
            return List.of();
        }
        JsonNode root = parseJsonForExtraction(rawJson, subject, failures);
        if (root == null) {
            return List.of();
        }

        // 先暂存全部提取结果，避免部分失败污染后续步骤上下文
        Map<String, String> staged = new LinkedHashMap<>();
        int projectedCount = vars.size();
        for (Map.Entry<String, String> entry : rules.entrySet()) {
            String varName = entry.getKey();
            String jsonPath = entry.getValue();
            if (!E2eTemplateVars.VAR_NAME_PATTERN.matcher(varName).matches()) {
                failures.add("变量提取失败：非法变量名 " + varName);
                continue;
            }
            JsonNode resolved = E2eJsonPath.evaluate(root, jsonPath);
            if (resolved == null || resolved.isMissingNode() || resolved.isNull()) {
                failures.add("变量提取失败（" + varName + "）：" + subject + "路径不存在或为空: " + jsonPath);
                continue;
            }
            if (!resolved.isValueNode()) {
                failures.add("变量提取失败（" + varName + "）：" + subject + "路径 " + jsonPath
                        + " 必须指向标量值，实际为 " + resolved.getNodeType());
                continue;
            }
            String extracted = resolved.isString() ? resolved.asString() : resolved.toString();
            projectedCount = stageExtractedVar(varName, extracted, vars, staged, projectedCount, failures);
        }
        if (!failures.isEmpty()) {
            return List.of();
        }
        vars.putAll(staged);
        return List.copyOf(staged.keySet());
    }

    /**
     * 从命令输出按正则提取变量（优先 group(1)，否则整段匹配），带输入截断与回溯步数硬上限防 ReDoS
     */
    static List<String> extractRegexes(String output, Map<String, String> rules, Map<String, String> vars,
                                       List<String> failures) {
        if (rules == null || rules.isEmpty()) {
            return List.of();
        }
        String safeOutput = output == null ? "" : output;
        String boundedInput = safeOutput.length() > E2eTemplateVars.MAX_REGEX_INPUT_CHARS
                ? safeOutput.substring(0, E2eTemplateVars.MAX_REGEX_INPUT_CHARS)
                : safeOutput;

        Map<String, String> staged = new LinkedHashMap<>();
        int projectedCount = vars.size();
        for (Map.Entry<String, String> entry : rules.entrySet()) {
            String varName = entry.getKey();
            String regex = entry.getValue();
            String extracted = matchSingleRegex(varName, regex, boundedInput, failures);
            if (extracted != null) {
                projectedCount = stageExtractedVar(varName, extracted, vars, staged, projectedCount, failures);
            }
        }
        if (!failures.isEmpty()) {
            return List.of();
        }
        vars.putAll(staged);
        return List.copyOf(staged.keySet());
    }

    private static JsonNode parseJsonForExtraction(String rawJson, String subject, List<String> failures) {
        try {
            JsonNode root = Jsons.readTree(rawJson == null ? "" : rawJson);
            if (root == null || root.isMissingNode() || root.isNull()) {
                failures.add("变量提取失败：" + subject + "内容为空，无法执行 JSON 路径提取");
                return null;
            }
            return root;
        } catch (RuntimeException e) {
            failures.add("变量提取失败：" + subject + "无法解析为有效 JSON: " + e.getMessage());
            return null;
        }
    }

    private static String matchSingleRegex(String varName, String regex, String boundedInput, List<String> failures) {
        if (!E2eTemplateVars.VAR_NAME_PATTERN.matcher(varName).matches()) {
            failures.add("变量提取失败：非法变量名 " + varName);
            return null;
        }
        if (regex == null || regex.isBlank()) {
            failures.add("变量提取失败（" + varName + "）：正则表达式不能为空");
            return null;
        }
        if (regex.length() > E2eTemplateVars.MAX_REGEX_PATTERN_LENGTH) {
            failures.add("变量提取失败（" + varName + "）：正则过长（超过 " + E2eTemplateVars.MAX_REGEX_PATTERN_LENGTH + " 字符）");
            return null;
        }

        Pattern pattern;
        try {
            pattern = Pattern.compile(regex);
        } catch (PatternSyntaxException e) {
            failures.add("变量提取失败（" + varName + "）：非法正则表达式: " + e.getDescription());
            return null;
        }

        // 通过有界步数字符序列执行匹配，防止恶意正则触发指数级回溯
        try {
            Matcher matcher = pattern.matcher(new BoundedCharSequence(boundedInput, E2eTemplateVars.MAX_REGEX_STEPS));
            if (!matcher.find()) {
                failures.add("变量提取失败（" + varName + "）：命令输出未匹配正则: " + regex);
                return null;
            }
            String value = matcher.groupCount() >= 1 ? matcher.group(1) : matcher.group(0);
            if (value == null) {
                failures.add("变量提取失败（" + varName + "）：正则捕获组 group(1) 未命中: " + regex);
                return null;
            }
            return value;
        } catch (RegexStepLimitException e) {
            failures.add("变量提取失败（" + varName + "）：正则匹配超过步数上限（防 ReDoS）: " + regex);
            return null;
        }
    }

    private static int stageExtractedVar(String varName, String value, Map<String, String> existingVars,
                                         Map<String, String> staged, int projectedCount, List<String> failures) {
        if (value.length() > E2eTemplateVars.MAX_VAR_LENGTH) {
            failures.add("变量提取失败（" + varName + "）：提取值长度超过硬上限（" + value.length()
                    + " > " + E2eTemplateVars.MAX_VAR_LENGTH + "）");
            return projectedCount;
        }
        boolean isNewKey = !existingVars.containsKey(varName) && !staged.containsKey(varName);
        int nextCount = isNewKey ? projectedCount + 1 : projectedCount;
        if (nextCount > E2eTemplateVars.MAX_VARS) {
            failures.add("变量提取失败（" + varName + "）：上下文变量总数超过硬上限（" + E2eTemplateVars.MAX_VARS + "）");
            return projectedCount;
        }
        staged.put(varName, value);
        return nextCount;
    }

    private static class RegexStepLimitException extends RuntimeException {

        private static final long serialVersionUID = 1L;
    }

    /**
     * 带访问步数计数的有界字符序列，用于阻断正则灾难性回溯（ReDoS）
     */
    private static class BoundedCharSequence implements CharSequence {

        private final CharSequence delegate; // 底层只读输入文本
        private final int start; // 当前切片起始偏移
        private final int end; // 当前切片结束偏移
        private final int[] remainingSteps; // 跨子切片共享的剩余步数计数器

        BoundedCharSequence(CharSequence delegate, int maxSteps) {
            this(delegate, 0, delegate.length(), new int[]{maxSteps});
        }

        private BoundedCharSequence(CharSequence delegate, int start, int end, int[] remainingSteps) {
            this.delegate = delegate;
            this.start = start;
            this.end = end;
            this.remainingSteps = remainingSteps;
        }

        @Override
        public int length() {
            return end - start;
        }

        @Override
        public char charAt(int index) {
            if (index < 0 || index >= length()) {
                throw new IndexOutOfBoundsException(index);
            }
            if (--remainingSteps[0] < 0) {
                throw new RegexStepLimitException();
            }
            return delegate.charAt(start + index);
        }

        @Override
        public CharSequence subSequence(int subStart, int subEnd) {
            return new BoundedCharSequence(delegate, start + subStart, start + subEnd, remainingSteps);
        }

        @Override
        public String toString() {
            return delegate.subSequence(start, end).toString();
        }
    }
}
