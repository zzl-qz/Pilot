package com.pilot.core.verify;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

import com.pilot.kit.util.Copies;

/**
 * 确定性构建与测试失败根因分类器（纯线性扫描，零回溯正则）：
 * 区分本机端口/已运行服务冲突、环境依赖缺口、编译语法错误、异步超时与真实代码回归，
 * 避免模型在遭遇环境端口冲突时仅跑单个无关用例而静默跳过整模块回归。
 */
public final class TestFailureClassifier {
    private static final List<String> PORT_BIND_MARKERS = List.of("address already in use", "bindexception",
        "eaddrinuse", "port already in use", "was already in use", "failed to bind", "cannot bind",
        "only one usage of each socket address", "port is already allocated", "端口已被占用", "端口冲突");
    private static final List<String> LIVE_SERVICE_ADDRESS_MARKERS = List.of("localhost:", "127.0.0.1:", "[::1]:",
        "0.0.0.0:", "port 80", ":80/", ":80 ", "gateway", "nameserver", "live server");
    private static final List<String> LIVE_SERVICE_COLLISION_MARKERS =
        List.of("expected: <false> but was: <true>", "expected: <503> but was: <200>", "expected: <502> but was: <200>",
            "expected status 503", "expected status 502", "expected connection refused", "unexpectedly reachable",
            "already listening", "service already running", "already running on port", "expected unavailable");
    private static final List<String> COMPILE_MARKERS =
        List.of("compilation error", "cannot find symbol", "error ts", "syntaxerror:", "typeerror: failed to parse",
            "failed to compile", "cannot resolve symbol", "incompatible types", "error[e0", "could not compile `",
            "aborting due to", "找不到符号", "不兼容的类型", "无法将类", "找不到合适的构造器", "语法错误");
    private static final List<String> ENV_DEP_MARKERS = List.of("could not resolve dependencies",
        "could not transfer artifact", "command not found", "enoent: missing binary", "no module named",
        "cannot find module", "permission denied", "operation not permitted", "cannot connect to the docker",
        "docker daemon is not running", "unknownhostexception", "npm err! code enotfound", "npm error code enotfound");
    private static final List<String> TIMEOUT_MARKERS = List.of("exceeded timeout of", "test timed out",
        "conditiontimeoutexception", "wait timeout", "sockettimeoutexception", "read timed out", "timed out after");
    private static final List<String> PORT_PREFIXES =
        List.of("port ", "port=", "localhost:", "127.0.0.1:", "[::1]:", "0.0.0.0:");

    public enum Category {
        PORT_OR_SERVICE_COLLISION, ENVIRONMENT_OR_DEPENDENCY, COMPILATION_OR_SYNTAX, TIMEOUT_OR_FLAKY_ASYNC,
        CODE_REGRESSION
    }

    public record Classification(Category category, String reason, String guidance, List<Integer> conflictingPorts) {
        public Classification {
            category = category == null ? Category.CODE_REGRESSION : category;
            reason = Copies.trimmed(reason);
            guidance = Copies.trimmed(guidance);
            conflictingPorts = Copies.list(conflictingPorts);
        }

        public boolean isPortCollision() {
            return category == Category.PORT_OR_SERVICE_COLLISION;
        }

        public boolean isEnvironmentConflict() {
            return category == Category.PORT_OR_SERVICE_COLLISION || category == Category.ENVIRONMENT_OR_DEPENDENCY;
        }
    }

    private TestFailureClassifier() {
    }

    public static Classification classify(String adapter, String checkSummary, String rawOutput,
        List<TestFailureDetail> failures) {
        String combined = buildCombinedText(checkSummary, rawOutput, failures);
        String lower = combined.toLowerCase(Locale.ROOT);
        if (isCompilationFailure(adapter, lower)) {
            return new Classification(Category.COMPILATION_OR_SYNTAX, "编译、类型或语法错误", "请先修复编译/类型/语法错误，再重新运行完整模块测试。",
                List.of());
        }
        if (isPortOrServiceCollision(lower)) {
            List<Integer> ports = extractPorts(lower);
            String portDesc = ports.isEmpty() ? "" : "（涉及端口：" + joinPorts(ports) + "）";
            return new Classification(Category.PORT_OR_SERVICE_COLLISION, "疑似本机端口或已运行服务冲突" + portDesc,
                "严禁仅跑单个无关用例而静默跳过整模块回归：请先确认并暂停冲突的本机服务后重跑完整模块测试，确认零代码回归后再恢复服务；"
                    + "若确属外部环境限制无法释放端口，必须在最终交付中明确列出未通过用例名与冲突端口。",
                ports);
        }
        if (isMissingExecutableFailure(lower)) {
            return new Classification(Category.ENVIRONMENT_OR_DEPENDENCY, "命令或可执行文件缺失（当前环境未安装或 PATH 未命中）",
                "该失败属于命令/工具未安装或路径缺失而非业务代码回归，请先检查工作区本地工具链（如 .venv/bin、.venv\\Scripts、node_modules/.bin、mvnw/gradlew）或改用已安装命令，勿原样重试或误改业务代码。",
                List.of());
        }
        if (containsAny(lower, ENV_DEP_MARKERS)) {
            return new Classification(Category.ENVIRONMENT_OR_DEPENDENCY, "测试环境依赖、网络或权限受阻",
                "该失败属于环境/依赖问题而非业务断言回归，请先检查依赖缓存、工具链或权限；勿盲目改动业务代码或伪造通过结论。", List.of());
        }
        if (containsAny(lower, TIMEOUT_MARKERS)) {
            return new Classification(Category.TIMEOUT_OR_FLAKY_ASYNC, "测试等待超时或异步就绪异常",
                "请排查预期事件/服务为何未在窗口内触发，修通后重跑整类与所属模块回归，勿仅调大超时掩盖问题。", List.of());
        }
        return new Classification(Category.CODE_REGRESSION, "代码断言或运行逻辑回归", "请定位根因并修复；通过单测后必须重跑所属完整模块测试，确保零未决回归。",
            List.of());
    }

    private static String buildCombinedText(String checkSummary, String rawOutput, List<TestFailureDetail> failures) {
        StringBuilder sb = new StringBuilder();
        if (checkSummary != null && !checkSummary.isBlank()) {
            sb.append(checkSummary).append('\n');
        }
        if (rawOutput != null && !rawOutput.isBlank()) {
            sb.append(rawOutput).append('\n');
        }
        if (failures != null) {
            for (TestFailureDetail item : failures) {
                if (item != null) {
                    sb.append(item.formatSummary()).append('\n');
                }
            }
        }
        return sb.toString();
    }

    private static boolean isCompilationFailure(String adapter, String lower) {
        if ("generic-compiler".equals(adapter) && containsAny(lower, COMPILE_MARKERS)) {
            return true;
        }
        return containsAny(lower, COMPILE_MARKERS);
    }

    private static boolean isPortOrServiceCollision(String lower) {
        if (containsAny(lower, PORT_BIND_MARKERS)) {
            return true;
        }
        return containsAny(lower, LIVE_SERVICE_ADDRESS_MARKERS) && containsAny(lower, LIVE_SERVICE_COLLISION_MARKERS);
    }

    private static boolean isMissingExecutableFailure(String lower) {
        if (lower.contains("command not found") || lower.contains("enoent: missing binary")
            || lower.contains("is not recognized as an internal or external command")
            || lower.contains("is not recognized as the name of a cmdlet")
            || (lower.contains("execvp()") && lower.contains("no such file"))
            || (lower.contains("spawn ") && lower.contains(" enoent"))) {
            return true;
        }
        if (lower.contains("→ exit 127") || lower.contains("exit=127") || lower.contains("退出码: 127")) {
            return true;
        }
        return (lower.contains("→ exit 71") || lower.contains("exit=71") || lower.contains("退出码: 71"))
            && (lower.contains("execvp") || lower.contains("no such file"));
    }

    private static boolean containsAny(String haystack, List<String> needles) {
        for (String needle : needles) {
            if (haystack.contains(needle)) {
                return true;
            }
        }
        return false;
    }

    /** 线性扫描提取常见端口字面量（1..65535），避免任何回溯正则。 */
    static List<Integer> extractPorts(String lowerText) {
        if (lowerText == null || lowerText.isEmpty()) {
            return List.of();
        }
        Set<Integer> ports = new LinkedHashSet<>();
        for (String prefix : PORT_PREFIXES) {
            int pos = 0;
            while (ports.size() < 6) {
                int idx = lowerText.indexOf(prefix, pos);
                if (idx < 0) {
                    break;
                }
                int start = idx + prefix.length();
                int port = parsePortAt(lowerText, start);
                if (port > 0) {
                    ports.add(port);
                }
                pos = start;
            }
        }
        return new ArrayList<>(ports);
    }

    private static int parsePortAt(String text, int start) {
        int end = start;
        while (end < text.length() && end - start < 5 && Character.isDigit(text.charAt(end))) {
            end++;
        }
        if (end == start) {
            return -1;
        }
        if (end < text.length() && Character.isLetterOrDigit(text.charAt(end))) {
            return -1;
        }
        int value = Integer.parseInt(text.substring(start, end));
        return value >= 1 && value <= 65535 ? value : -1;
    }

    private static String joinPorts(List<Integer> ports) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < ports.size(); i++) {
            if (i > 0) {
                sb.append(", ");
            }
            sb.append(':').append(ports.get(i));
        }
        return sb.toString();
    }
}
