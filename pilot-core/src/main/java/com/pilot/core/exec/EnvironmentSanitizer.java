package com.pilot.core.exec;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

import com.pilot.kit.util.Copies;

/**
 * 子进程环境变量过滤：采用「默认放行 + 严格安全黑名单」模型。
 *
 * <p>保留常规开发、构建、数据库与工具链环境变量（如 {@code DATABASE_URL}、{@code REDIS_URL}、
 * {@code PYTHONPATH}、{@code RUST_LOG}、{@code GOFLAGS}、{@code CC}/{@code CXX}、{@code NODE_OPTIONS}、
 * {@code MAVEN_OPTS}、{@code GRADLE_OPTS}、{@code VIRTUAL_ENV} 等），同时严格剔除三类高危变量：
 * <ol>
 *   <li>凭据与密钥名（{@code *KEY*}、{@code *TOKEN*}、{@code *SECRET*}、{@code *PASSWORD*}、{@code *CREDENTIAL*}、{@code *AUTH*} 等）；</li>
 *   <li>Pilot 内部运行态变量（{@code PILOT_*}，仅放行明确声明的公开钩子与测试变量）；</li>
 *   <li>动态链接器与壳注入变量（{@code LD_*}、{@code DYLD_*}、{@code BASH_ENV}、{@code ENV}、{@code PROMPT_COMMAND}、{@code IFS} 等）。</li>
 * </ol>
 */
public final class EnvironmentSanitizer {
    /** 名字命中这些片段的变量一律不传给子进程。 */
    private static final Pattern SECRET_NAME = Pattern.compile(
        "(?i).*(key|token|secret|password|passwd|credential|session|cookie|auth|private|connection_string|dsn).*");
    /** 危险的动态链接器、壳启动或词法劫持环境变量（精确名黑名单）。 */
    private static final Set<String> DANGEROUS_INJECTION_VARS =
        Set.of("LD_PRELOAD", "LD_LIBRARY_PATH", "LD_AUDIT", "LD_DEBUG", "BASH_ENV", "ENV", "PROMPT_COMMAND", "IFS",
            "ZDOTDIR", "SHELLOPTS", "BASHOPTS", "PS4", "CDPATH", "FPATH");
    /** 允许透传给钩子与测试子进程的公开 {@code PILOT_*} 变量；其余内部 {@code PILOT_*} 变量一律拦截。 */
    private static final Set<String> SAFE_PILOT_VARS = Set.of("PILOT_SAFE_ENV", "PILOT_TEST_BROWSER_CHANNEL",
        "PILOT_TEST_CHROMIUM_EXECUTABLE", "PILOT_HOOK_EVENT", "PILOT_TOOL_NAME", "PILOT_TOOL_CALL_ID",
        "PILOT_TOOL_PATH", "PILOT_TOOL_ERROR", "PILOT_WORKSPACE", "PILOT_HOOK_SOURCE", "PILOT_RUN_ID");

    private final Set<String> extraAllowed;

    public EnvironmentSanitizer(Set<String> extraAllowed) {
        this.extraAllowed = Copies.set(extraAllowed);
    }

    public static EnvironmentSanitizer defaults() {
        return new EnvironmentSanitizer(Set.of());
    }

    /** 从宿主环境挑选可以继承的部分。 */
    public Map<String, String> inherit(Map<String, String> host) {
        Map<String, String> result = new LinkedHashMap<>();
        if (host == null) {
            return result;
        }
        for (Map.Entry<String, String> entry : host.entrySet()) {
            String name = entry.getKey();
            if (name == null || entry.getValue() == null) {
                continue;
            }
            if (allowed(name)) {
                result.put(name, entry.getValue());
            }
        }
        return result;
    }

    /** 调用方显式追加的变量：同样走安全黑名单过滤，避免「显式传入」变成绕过。 */
    public Map<String, String> merge(Map<String, String> host, Map<String, String> extra) {
        Map<String, String> result = new LinkedHashMap<>(inherit(host));
        if (extra != null) {
            for (Map.Entry<String, String> entry : extra.entrySet()) {
                if (entry.getKey() == null || entry.getValue() == null) {
                    continue;
                }
                if (!allowed(entry.getKey())) {
                    continue;
                }
                result.put(entry.getKey(), entry.getValue());
            }
        }
        return result;
    }

    public boolean allowed(String name) {
        if (name == null || name.isBlank()) {
            return false;
        }
        String upper = name.toUpperCase(Locale.ROOT);
        if (SECRET_NAME.matcher(upper).matches()) {
            return false;
        }
        if (isDangerousInjectionVar(upper)) {
            return false;
        }
        if (upper.startsWith("PILOT_")) {
            return SAFE_PILOT_VARS.contains(upper) || matchesExtraAllowed(name);
        }
        return true;
    }

    private boolean matchesExtraAllowed(String name) {
        for (String allowed : extraAllowed) {
            if (allowed.equalsIgnoreCase(name)) {
                return true;
            }
        }
        return false;
    }

    private static boolean isDangerousInjectionVar(String upper) {
        return DANGEROUS_INJECTION_VARS.contains(upper) || upper.startsWith("LD_") || upper.startsWith("DYLD_")
            || upper.startsWith("BASH_FUNC_");
    }

    /** 用于诊断：哪些变量被剔除了（只给名字，不给值）。 */
    public List<String> rejectedNames(Map<String, String> host) {
        if (host == null) {
            return List.of();
        }
        return host.keySet().stream().filter(name -> !allowed(name)).sorted().toList();
    }
}
