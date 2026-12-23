package com.pilot.core.verify;

import com.pilot.kit.util.Checks;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * E2E 契约跨步骤变量校验与安全单遍模板插值引擎：单遍非递归防模板炸弹、硬上限控制与未定义占位符立即 fail-fast
 */
public final class E2eTemplateVars {

    public static final int MAX_VARS = 64; // 上下文变量数硬上限
    public static final int MAX_VAR_LENGTH = 4096; // 单变量值长度硬上限
    public static final int MAX_INTERPOLATED_LENGTH = 256 * 1024; // 单次插值展开结果长度上限
    public static final int MAX_REGEX_PATTERN_LENGTH = 512; // 正则提取表达式最大长度
    public static final int MAX_REGEX_INPUT_CHARS = 128 * 1024; // 正则提取输入文本截断上限
    public static final int MAX_REGEX_STEPS = 200_000; // 正则匹配字符访问步数上限（防 ReDoS）
    public static final Pattern VAR_NAME_PATTERN = Pattern.compile("^[a-zA-Z_][a-zA-Z0-9_.-]{0,63}$"); // 合法模板变量名

    private E2eTemplateVars() {
    }

    /**
     * 校验并拷贝字符串映射（保留声明顺序，拒绝 null 键或 null 值）
     */
    static Map<String, String> copyStringMap(Map<String, String> raw, String fieldName) {
        if (raw == null || raw.isEmpty()) {
            return Map.of();
        }
        Map<String, String> copy = new LinkedHashMap<>(raw.size());
        for (Map.Entry<String, String> entry : raw.entrySet()) {
            String key = Checks.isNotBlank(entry.getKey(), fieldName + " 包含空变量名");
            String value = Checks.isNotNull(entry.getValue(), fieldName + " 中键 " + key + " 的值不能为 null");
            copy.put(key, value);
        }
        return Collections.unmodifiableMap(copy);
    }

    /**
     * 校验单个变量名是否符合安全命名规范
     */
    public static void validateVarName(String name, String fieldName) {
        Checks.isTrue(name != null && VAR_NAME_PATTERN.matcher(name).matches(),
                fieldName + " 变量名非法（需匹配 [a-zA-Z_][a-zA-Z0-9_.-]{0,63}）: " + name);
    }

    /**
     * 校验变量表的规模上限、键名合法性与单值长度上限
     */
    public static void validateVarMap(Map<String, String> vars, String fieldName) {
        if (vars == null || vars.isEmpty()) {
            return;
        }
        Checks.isTrue(vars.size() <= MAX_VARS,
                fieldName + " 变量总数超过硬上限（" + vars.size() + " > " + MAX_VARS + "）");
        for (Map.Entry<String, String> entry : vars.entrySet()) {
            String key = entry.getKey();
            validateVarName(key, fieldName);
            String value = Checks.isNotNull(entry.getValue(), fieldName + " 中变量 " + key + " 的值不能为 null");
            Checks.isTrue(value.length() <= MAX_VAR_LENGTH,
                    fieldName + " 中变量 " + key + " 的值长度超过硬上限（" + value.length() + " > " + MAX_VAR_LENGTH + "）");
        }
    }

    /**
     * 校验变量提取配置表（键为合法变量名，值为非空表达式）
     */
    static void validateExtractionMap(Map<String, String> rules, String fieldName, boolean isRegex) {
        if (rules == null || rules.isEmpty()) {
            return;
        }
        Checks.isTrue(rules.size() <= MAX_VARS,
                fieldName + " 提取规则数超过硬上限（" + rules.size() + " > " + MAX_VARS + "）");
        for (Map.Entry<String, String> entry : rules.entrySet()) {
            String varName = entry.getKey();
            validateVarName(varName, fieldName);
            String expr = Checks.isNotBlank(entry.getValue(), fieldName + " 中变量 " + varName + " 的提取表达式不能为空");
            if (isRegex) {
                Checks.isTrue(expr.length() <= MAX_REGEX_PATTERN_LENGTH,
                        fieldName + " 中变量 " + varName + " 的正则过长（超过 " + MAX_REGEX_PATTERN_LENGTH + " 字符）");
            }
        }
    }

    /**
     * 合并契约内置变量与运行时覆盖变量（运行时优先），返回本次执行专属的可变上下文表
     */
    public static Map<String, String> initialContext(Map<String, String> specVars, Map<String, String> runtimeVars) {
        validateVarMap(specVars, "spec.vars");
        validateVarMap(runtimeVars, "runtime vars");
        Map<String, String> merged = new LinkedHashMap<>();
        if (specVars != null) {
            merged.putAll(specVars);
        }
        if (runtimeVars != null) {
            merged.putAll(runtimeVars);
        }
        Checks.isTrue(merged.size() <= MAX_VARS,
                "合并后的变量总数超过硬上限（" + merged.size() + " > " + MAX_VARS + "）");
        return merged;
    }

    /**
     * 严格单遍非递归模板插值：仅扫描输入模板中的 {{varName}} 占位符并替换，绝不对变量值二次展开；异常占位符立即 fail-fast
     */
    public static String interpolate(String template, Map<String, String> vars) {
        if (template == null || template.isEmpty() || !template.contains("{{")) {
            return template;
        }
        Map<String, String> safeVars = vars == null ? Map.of() : vars;
        StringBuilder out = new StringBuilder(template.length());
        int cursor = 0;
        while (cursor < template.length()) {
            int open = template.indexOf("{{", cursor);
            if (open < 0) {
                appendBounded(out, template, cursor, template.length());
                break;
            }
            appendBounded(out, template, cursor, open);
            int close = template.indexOf("}}", open + 2);
            if (close < 0) {
                throw new IllegalArgumentException("模板占位符未闭合（缺少 '}}'）: " + snippet(template, open));
            }
            String rawKey = template.substring(open + 2, close).strip();
            if (!VAR_NAME_PATTERN.matcher(rawKey).matches()) {
                throw new IllegalArgumentException("非法模板变量占位符: {{" + rawKey + "}}");
            }
            if (!safeVars.containsKey(rawKey)) {
                throw new IllegalArgumentException("未定义的模板变量: {{" + rawKey + "}}");
            }
            String replacement = safeVars.get(rawKey);
            if (replacement != null) {
                appendBounded(out, replacement, 0, replacement.length());
            }
            cursor = close + 2;
        }
        return out.toString();
    }

    static List<String> interpolateList(List<String> items, Map<String, String> vars) {
        if (items == null || items.isEmpty()) {
            return List.of();
        }
        List<String> resolved = new ArrayList<>(items.size());
        for (String item : items) {
            resolved.add(interpolate(item, vars));
        }
        return resolved;
    }

    static Map<String, String> interpolateStringMap(Map<String, String> entries, Map<String, String> vars,
                                                    boolean interpolateKeys) {
        if (entries == null || entries.isEmpty()) {
            return Map.of();
        }
        Map<String, String> resolved = new LinkedHashMap<>(entries.size());
        for (Map.Entry<String, String> entry : entries.entrySet()) {
            String key = interpolateKeys ? interpolate(entry.getKey(), vars) : entry.getKey();
            String value = interpolate(entry.getValue(), vars);
            resolved.put(key, value);
        }
        return resolved;
    }

    static Map<String, Object> interpolateObjectMap(Map<String, Object> entries, Map<String, String> vars) {
        if (entries == null || entries.isEmpty()) {
            return Map.of();
        }
        Map<String, Object> resolved = new LinkedHashMap<>(entries.size());
        for (Map.Entry<String, Object> entry : entries.entrySet()) {
            String key = interpolate(entry.getKey(), vars);
            resolved.put(key, interpolateJsonValue(entry.getValue(), vars));
        }
        return resolved;
    }

    static E2eAcceptanceSpec.HttpCheck interpolateHttp(E2eAcceptanceSpec.HttpCheck check, Map<String, String> vars) {
        return new E2eAcceptanceSpec.HttpCheck(
                interpolate(check.url(), vars), check.method(),
                interpolateStringMap(check.headers(), vars, true), interpolate(check.body(), vars),
                check.expectStatus(), check.expectStatusMin(), check.expectStatusMax(),
                interpolateList(check.expectBodyContains(), vars),
                interpolateList(check.expectBodyNotContains(), vars),
                interpolateObjectMap(check.expectJsonPathEquals(), vars),
                interpolateList(check.expectJsonPathExists(), vars), check.followRedirects(),
                interpolateStringMap(check.extractJsonPath(), vars, false));
    }

    static E2eAcceptanceSpec.CommandCheck interpolateCommand(E2eAcceptanceSpec.CommandCheck check,
                                                             Map<String, String> vars) {
        return new E2eAcceptanceSpec.CommandCheck(
                interpolateList(check.argv(), vars), interpolate(check.workingDir(), vars), check.expectExitCode(),
                interpolateList(check.expectStdoutContains(), vars),
                interpolateList(check.expectStdoutNotContains(), vars), check.extractRegex());
    }

    static E2eAcceptanceSpec.FilePersistenceCheck interpolateFilePersistence(
            E2eAcceptanceSpec.FilePersistenceCheck check, Map<String, String> vars) {
        return new E2eAcceptanceSpec.FilePersistenceCheck(
                interpolate(check.path(), vars), check.expectExists(),
                interpolateList(check.expectContains(), vars), interpolateList(check.expectNotContains(), vars),
                interpolateObjectMap(check.expectJsonPathEquals(), vars),
                interpolateList(check.expectJsonPathExists(), vars),
                interpolateStringMap(check.extractJsonPath(), vars, false));
    }

    static E2eAcceptanceSpec.BrowserAssertionCheck interpolateBrowserAssertion(
            E2eAcceptanceSpec.BrowserAssertionCheck check, Map<String, String> vars) {
        List<E2eAcceptanceSpec.BrowserAction> resolvedActions = new ArrayList<>(check.actions().size());
        for (E2eAcceptanceSpec.BrowserAction act : check.actions()) {
            resolvedActions.add(interpolateBrowserAction(act, vars));
        }
        return new E2eAcceptanceSpec.BrowserAssertionCheck(
                interpolate(check.url(), vars),
                interpolateList(check.expectVisibleText(), vars), interpolateList(check.expectAbsentText(), vars),
                check.requireZeroConsoleErrors(), check.requireZeroPageErrors(), check.requireZeroFailedRequests(),
                check.requireLayoutPassed(), check.verifyReloadPersistence(), resolvedActions);
    }

    static List<String> extractJsonPaths(String rawJson, Map<String, String> rules, String subject,
                                         Map<String, String> vars, List<String> failures) {
        return E2eVarExtractor.extractJsonPaths(rawJson, rules, subject, vars, failures);
    }

    static List<String> extractRegexes(String output, Map<String, String> rules, Map<String, String> vars,
                                       List<String> failures) {
        return E2eVarExtractor.extractRegexes(output, rules, vars, failures);
    }

    private static Object interpolateJsonValue(Object value, Map<String, String> vars) {
        if (value instanceof String str) {
            return interpolate(str, vars);
        }
        if (value instanceof List<?> list) {
            List<Object> copy = new ArrayList<>(list.size());
            for (Object item : list) {
                copy.add(interpolateJsonValue(item, vars));
            }
            return copy;
        }
        if (value instanceof Map<?, ?> map) {
            Map<String, Object> copy = new LinkedHashMap<>(map.size());
            for (Map.Entry<?, ?> entry : map.entrySet()) {
                String k = entry.getKey() == null ? "" : interpolate(String.valueOf(entry.getKey()), vars);
                copy.put(k, interpolateJsonValue(entry.getValue(), vars));
            }
            return copy;
        }
        return value;
    }

    private static E2eAcceptanceSpec.BrowserAction interpolateBrowserAction(E2eAcceptanceSpec.BrowserAction act,
                                                                            Map<String, String> vars) {
        if (act == null) {
            return null;
        }
        List<String> resolvedValues = act.values() == null ? null : interpolateList(act.values(), vars);
        return new E2eAcceptanceSpec.BrowserAction(
                act.action(), interpolate(act.selector(), vars), interpolate(act.targetText(), vars),
                interpolate(act.role(), vars), act.exact(), interpolate(act.text(), vars),
                interpolate(act.key(), vars), resolvedValues, interpolate(act.url(), vars),
                interpolate(act.state(), vars), act.ms());
    }

    private static void appendBounded(StringBuilder out, String source, int start, int end) {
        int addLen = end - start;
        if (out.length() + addLen > MAX_INTERPOLATED_LENGTH) {
            throw new IllegalArgumentException("模板插值结果超过安全长度上限（" + MAX_INTERPOLATED_LENGTH + " 字符）");
        }
        out.append(source, start, end);
    }

    private static String snippet(String text, int offset) {
        int end = Math.min(text.length(), offset + 40);
        return text.substring(offset, end);
    }
}
