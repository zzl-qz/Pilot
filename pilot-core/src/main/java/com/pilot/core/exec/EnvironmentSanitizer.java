package com.pilot.core.exec;

import com.pilot.kit.util.Copies;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * 子进程环境变量过滤：采用「默认放行 + 严格安全黑名单」模型。
 * 保留常规开发与构建工具链变量，同时剔除凭据/密钥名、未公开的 PILOT_* 内部变量及动态链接器/壳注入变量。
 */
public class EnvironmentSanitizer {

    private static final Pattern SECRET_NAME = Pattern.compile(
            "(?i).*(key|token|secret|password|passwd|credential|session|cookie|auth|private|connection_string|dsn).*"); // 敏感凭据变量名匹配
    private static final Set<String> DANGEROUS_INJECTION_VARS = Set.of("LD_PRELOAD", "LD_LIBRARY_PATH", "LD_AUDIT",
            "LD_DEBUG", "BASH_ENV", "ENV", "PROMPT_COMMAND", "IFS", "ZDOTDIR", "SHELLOPTS", "BASHOPTS", "PS4",
            "CDPATH", "FPATH"); // 动态链接器与壳启动注入黑名单
    private static final Set<String> SAFE_PILOT_VARS = Set.of("PILOT_SAFE_ENV", "PILOT_TEST_BROWSER_CHANNEL",
            "PILOT_TEST_CHROMIUM_EXECUTABLE", "PILOT_HOOK_EVENT", "PILOT_TOOL_NAME", "PILOT_TOOL_CALL_ID",
            "PILOT_TOOL_PATH", "PILOT_TOOL_ERROR", "PILOT_WORKSPACE", "PILOT_HOOK_SOURCE", "PILOT_RUN_ID"); // 允许透传的公开 PILOT_* 变量

    private final Set<String> extraAllowed; // 调用方显式放行的额外非敏感变量名

    public EnvironmentSanitizer(Set<String> extraAllowed) {
        this.extraAllowed = Copies.set(extraAllowed);
    }

    public static EnvironmentSanitizer defaults() {
        return new EnvironmentSanitizer(Set.of());
    }

    /**
     * 从宿主环境挑选允许继承的安全变量
     */
    public Map<String, String> inherit(Map<String, String> host) {
        Map<String, String> result = new LinkedHashMap<>();
        if (host == null) {
            return result;
        }
        // 逐个过一遍白/黑名单，跳过空键值以及命中凭据或注入黑名单的变量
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

    /**
     * 合并宿主环境与调用方显式追加变量；追加变量同样经过安全黑名单校验，防止显式绕过
     */
    public Map<String, String> merge(Map<String, String> host, Map<String, String> extra) {
        Map<String, String> result = new LinkedHashMap<>(inherit(host));
        if (extra == null) return result;
        for (Map.Entry<String, String> entry : extra.entrySet()) {
            if (entry.getKey() == null || entry.getValue() == null || !allowed(entry.getKey())) continue;
            result.put(entry.getKey(), entry.getValue());
        }
        return result;
    }

    /** 判断单个变量名是否允许传给子进程：先拦凭据和注入变量，再对 PILOT_* 做白名单收口 */
    public boolean allowed(String name) {
        if (name == null || name.isBlank()) {
            return false;
        }
        String upper = name.toUpperCase(Locale.ROOT);
        if (SECRET_NAME.matcher(upper).matches() || isDangerousInjectionVar(upper)) {
            return false;
        }
        if (upper.startsWith("PILOT_")) {
            return SAFE_PILOT_VARS.contains(upper) || matchesExtraAllowed(name);
        }
        return true;
    }

    /**
     * 返回宿主环境中被剔除的变量名列表（仅含名字不含值），用于诊断展示
     */
    public List<String> rejectedNames(Map<String, String> host) {
        if (host == null) {
            return List.of();
        }
        return host.keySet().stream().filter(name -> !allowed(name)).sorted().toList();
    }

    /** 忽略大小写匹配调用方显式放行的额外变量名 */
    private boolean matchesExtraAllowed(String name) {
        for (String allowed : extraAllowed) {
            if (allowed.equalsIgnoreCase(name)) {
                return true;
            }
        }
        return false;
    }

    /** 拦截动态链接器劫持（LD_/DYLD_）与 shell 启动函数注入（BASH_FUNC_ 等） */
    private static boolean isDangerousInjectionVar(String upper) {
        return DANGEROUS_INJECTION_VARS.contains(upper)
                || upper.startsWith("LD_")
                || upper.startsWith("DYLD_")
                || upper.startsWith("BASH_FUNC_");
    }
}
