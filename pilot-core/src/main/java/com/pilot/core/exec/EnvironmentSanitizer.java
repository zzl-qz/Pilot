package com.pilot.core.exec;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

import com.pilot.kit.util.Copies;

/**
 * 子进程环境变量过滤。
 *
 * <p>模型跑的命令不需要模型密钥、云凭据和会话令牌。默认继承宿主环境会让一次
 * {@code env} / {@code printenv} 就把凭据打印进日志，再随工具结果进入模型上下文。
 * 这里做两层限制：先剔除名字像凭据的变量，再只放行名字在允许列表里的变量。
 */
public final class EnvironmentSanitizer {
    /** 名字命中这些片段的变量一律不传给子进程。 */
    private static final Pattern SECRET_NAME = Pattern.compile(
        "(?i).*(key|token|secret|password|passwd|credential|session|cookie|auth|private|" + "connection_string|dsn).*");
    /** 无凭据也必需的基础变量。 */
    private static final Set<String> BASE_ALLOWED = Set.of("PATH", "HOME", "USER", "LOGNAME", "SHELL", "TERM",
        "USERPROFILE", "TEMP", "TMP", "TMPDIR", "SYSTEMROOT", "WINDIR", "COMSPEC", "PATHEXT", "LANG", "LC_ALL", "TZ",
        // Windows 标准目录与架构变量：Playwright 用 %ProgramFiles% 定位已安装的 Chrome，
        // 缺了它会拼出 undefined\Program Files\... 并误报「未安装」。
        "SYSTEMDRIVE", "HOMEDRIVE", "HOMEPATH", "PROGRAMFILES", "PROGRAMFILES(X86)", "PROGRAMW6432", "PROGRAMDATA",
        "LOCALAPPDATA", "APPDATA", "PROCESSOR_ARCHITECTURE", "NUMBER_OF_PROCESSORS", "OS", "JAVA_HOME", "MAVEN_HOME",
        "GRADLE_HOME", "CI", "GITHUB_ACTIONS", "GITHUB_WORKSPACE", "BUILD_NUMBER", "NODE_ENV", "NODE_HOME",
        "NPM_CONFIG_CACHE", "NPM_CONFIG_PREFIX", "NPM_CONFIG_REGISTRY", "NPM_CONFIG_VERIFY_DEPS_BEFORE_RUN",
        "PNPM_CONFIG_VERIFY_DEPS_BEFORE_RUN", "PNPM_HOME", "NVM_DIR", "VOLTA_HOME", "FNM_DIR",
        "PYENV_ROOT", "SDKMAN_DIR", "BUN_INSTALL", "DENO_INSTALL", "DOCKER_HOST", "PORT", "APP_PORT", "SERVER_PORT",
        "SPRING_PROFILES_ACTIVE", "HOMEBREW_PREFIX", "HOMEBREW_CELLAR", "HOMEBREW_REPOSITORY",
        "HOMEBREW_NO_AUTO_UPDATE", "HOMEBREW_BOTTLE_DOMAIN", "HOMEBREW_API_DOMAIN", "XDG_CACHE_HOME", "XDG_CONFIG_HOME",
        "XDG_DATA_HOME", "CARGO_HOME", "RUSTUP_HOME", "GOPATH", "GOMODCACHE", "PIP_INDEX_URL", "UV_CACHE_DIR", "SCOOP",
        "CHOCOLATEYINSTALL", "HTTP_PROXY", "HTTPS_PROXY", "NO_PROXY", "http_proxy", "https_proxy", "no_proxy",
        "PYTHONIOENCODING", "PILOT_SAFE_ENV", "PILOT_TEST_BROWSER_CHANNEL", "PILOT_TEST_CHROMIUM_EXECUTABLE",
        "PILOT_HOOK_EVENT", "PILOT_TOOL_NAME", "PILOT_TOOL_CALL_ID", "PILOT_TOOL_PATH", "PILOT_TOOL_ERROR",
        "PILOT_WORKSPACE", "PILOT_HOOK_SOURCE", "PILOT_RUN_ID");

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

    /** 调用方显式追加的变量：同样走凭据过滤，避免「显式传入」变成绕过。 */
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
        if (BASE_ALLOWED.contains(upper) || BASE_ALLOWED.contains(name)) {
            return true;
        }
        for (String allowed : extraAllowed) {
            if (allowed.equalsIgnoreCase(name)) {
                return true;
            }
        }
        return false;
    }

    /** 用于诊断：哪些变量被剔除了（只给名字，不给值）。 */
    public List<String> rejectedNames(Map<String, String> host) {
        if (host == null) {
            return List.of();
        }
        return host.keySet().stream().filter(name -> !allowed(name)).sorted().toList();
    }
}
