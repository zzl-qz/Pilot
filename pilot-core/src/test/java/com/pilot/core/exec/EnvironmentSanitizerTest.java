package com.pilot.core.exec;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.Test;

class EnvironmentSanitizerTest {

    private static Map<String, String> env() {
        Map<String, String> values = new LinkedHashMap<>();
        values.put("PATH", "/usr/bin");
        values.put("HOME", "/home/dev");
        values.put("OPENAI_API_KEY", "sk-secret-value");
        values.put("AWS_SECRET_ACCESS_KEY", "aws-secret");
        values.put("GITHUB_TOKEN", "ghp_xxx");
        values.put("DB_PASSWORD", "hunter2");
        values.put("JAVA_HOME", "/opt/jdk");
        return values;
    }

    @Test
    void inheritsOnlyNonSecretNames() {
        Map<String, String> inherited = EnvironmentSanitizer.defaults().inherit(env());

        assertTrue(inherited.containsKey("PATH"));
        assertTrue(inherited.containsKey("HOME"));
        assertTrue(inherited.containsKey("JAVA_HOME"));
        assertFalse(inherited.containsKey("OPENAI_API_KEY"));
        assertFalse(inherited.containsKey("AWS_SECRET_ACCESS_KEY"));
        assertFalse(inherited.containsKey("GITHUB_TOKEN"));
        assertFalse(inherited.containsKey("DB_PASSWORD"));
    }

    @Test
    void explicitValuesStillGoThroughTheFilter() {
        Map<String, String> merged =
            EnvironmentSanitizer.defaults().merge(env(), Map.of("MY_SECRET", "x", "PILOT_SAFE_ENV", "ok"));

        assertEquals("ok", merged.get("PILOT_SAFE_ENV"));
        assertFalse(merged.containsKey("MY_SECRET"), "显式传入不能绕过凭据过滤");
    }

    @Test
    void canExplicitlyAllowExtraNames() {
        EnvironmentSanitizer sanitizer = new EnvironmentSanitizer(Set.of("CUSTOM_FLAG"));
        assertTrue(sanitizer.allowed("CUSTOM_FLAG"));
        assertFalse(sanitizer.allowed("CUSTOM_TOKEN"));
    }

    @Test
    void reportsRejectedNamesWithoutValues() {
        assertEquals(List.of("AWS_SECRET_ACCESS_KEY", "DB_PASSWORD", "GITHUB_TOKEN", "OPENAI_API_KEY"),
            EnvironmentSanitizer.defaults().rejectedNames(env()).stream().sorted().toList());
    }

    @Test
    void keepsWindowsDirectoryVariablesNeededToLocateInstalledBrowsers() {
        Map<String, String> host = new LinkedHashMap<>();
        host.put("ProgramFiles", "C:\\Program Files");
        host.put("ProgramFiles(x86)", "C:\\Program Files (x86)");
        host.put("ProgramW6432", "C:\\Program Files");
        host.put("ProgramData", "C:\\ProgramData");
        host.put("LOCALAPPDATA", "C:\\Users\\dev\\AppData\\Local");
        host.put("APPDATA", "C:\\Users\\dev\\AppData\\Roaming");
        host.put("SystemDrive", "C:");
        host.put("PROCESSOR_ARCHITECTURE", "AMD64");

        Map<String, String> inherited = EnvironmentSanitizer.defaults().inherit(host);

        // %ProgramFiles% 缺失会让 Playwright 拼出 undefined\Program Files\... 并误报浏览器未安装。
        assertEquals("C:\\Program Files", inherited.get("ProgramFiles"));
        assertEquals("C:\\Program Files (x86)", inherited.get("ProgramFiles(x86)"));
        assertEquals("C:\\Users\\dev\\AppData\\Local", inherited.get("LOCALAPPDATA"));
        assertEquals("C:", inherited.get("SystemDrive"));
    }

    @Test
    void directoryAllowListDoesNotLetCredentialNamesThrough() {
        Map<String, String> host = new LinkedHashMap<>();
        host.put("LOCALAPPDATA", "C:\\Users\\dev\\AppData\\Local");
        host.put("APPDATA_TOKEN", "secret");
        host.put("PROGRAMDATA_PASSWORD", "secret");
        host.put("LOCALAPPDATA_CREDENTIAL", "secret");

        Map<String, String> inherited = EnvironmentSanitizer.defaults().inherit(host);

        assertTrue(inherited.containsKey("LOCALAPPDATA"));
        assertFalse(inherited.containsKey("APPDATA_TOKEN"));
        assertFalse(inherited.containsKey("PROGRAMDATA_PASSWORD"));
        assertFalse(inherited.containsKey("LOCALAPPDATA_CREDENTIAL"));
    }

    @Test
    void allowsSafeDeveloperToolchainAndServiceEnvVars() {
        Map<String, String> host = new LinkedHashMap<>();
        host.put("VOLTA_HOME", "/Users/dev/.volta");
        host.put("FNM_DIR", "/Users/dev/.fnm");
        host.put("PYENV_ROOT", "/Users/dev/.pyenv");
        host.put("SDKMAN_DIR", "/Users/dev/.sdkman");
        host.put("BUN_INSTALL", "/Users/dev/.bun");
        host.put("DENO_INSTALL", "/Users/dev/.deno");
        host.put("APP_PORT", "3456");
        host.put("SPRING_PROFILES_ACTIVE", "dev");
        host.put("NODE_ENV", "development");
        host.put("VOLTA_TOKEN", "must-stay-blocked");

        Map<String, String> inherited = EnvironmentSanitizer.defaults().inherit(host);

        assertEquals("/Users/dev/.volta", inherited.get("VOLTA_HOME"));
        assertEquals("/Users/dev/.fnm", inherited.get("FNM_DIR"));
        assertEquals("/Users/dev/.pyenv", inherited.get("PYENV_ROOT"));
        assertEquals("/Users/dev/.sdkman", inherited.get("SDKMAN_DIR"));
        assertEquals("/Users/dev/.bun", inherited.get("BUN_INSTALL"));
        assertEquals("/Users/dev/.deno", inherited.get("DENO_INSTALL"));
        assertEquals("3456", inherited.get("APP_PORT"));
        assertEquals("dev", inherited.get("SPRING_PROFILES_ACTIVE"));
        assertEquals("development", inherited.get("NODE_ENV"));
        assertFalse(inherited.containsKey("VOLTA_TOKEN"));
    }

    @Test
    void allowsCommonDeveloperProjectVarsWhileBlockingSecretsPilotInternalAndLinkerInjectionVars() {
        Map<String, String> host = new LinkedHashMap<>();
        host.put("DATABASE_URL", "postgres://localhost:5432/app");
        host.put("REDIS_URL", "redis://localhost:6379/0");
        host.put("PYTHONPATH", "src:tests");
        host.put("RUST_LOG", "debug");
        host.put("RUST_BACKTRACE", "1");
        host.put("GOFLAGS", "-mod=readonly");
        host.put("CGO_ENABLED", "1");
        host.put("CC", "clang");
        host.put("CXX", "clang++");
        host.put("PKG_CONFIG_PATH", "/opt/homebrew/lib/pkgconfig");
        host.put("VIRTUAL_ENV", "/repo/.venv");
        host.put("CONDA_PREFIX", "/opt/conda");
        host.put("UV_PYTHON", "3.12");
        host.put("PYTEST_ADDOPTS", "-q");
        host.put("JAVA_OPTS", "-Xmx2g");
        host.put("NODE_OPTIONS", "--max-old-space-size=4096");
        host.put("MAVEN_OPTS", "-Xmx2g");
        host.put("GRADLE_OPTS", "-Dorg.gradle.daemon=false");

        // 严格安全黑名单必须继续拦截
        host.put("LD_PRELOAD", "/tmp/evil.so");
        host.put("LD_LIBRARY_PATH", "/tmp/evil");
        host.put("DYLD_INSERT_LIBRARIES", "/tmp/evil.dylib");
        host.put("BASH_ENV", "/tmp/evil.sh");
        host.put("ENV", "/tmp/evil.sh");
        host.put("PROMPT_COMMAND", "evil");
        host.put("IFS", ";");
        host.put("BASH_FUNC_ls%%", "() { evil; }");
        host.put("PILOT_DATA_DIR", "/Users/dev/.pilot");
        host.put("PILOT_OS_SANDBOX", "false");
        host.put("API_SECRET_VALUE", "top-secret");
        host.put("SERVICE_AUTH_HEADER", "Bearer xxx");
        host.put("SSH_AUTH_SOCK", "/tmp/ssh.sock");

        Map<String, String> inherited = EnvironmentSanitizer.defaults().inherit(host);

        for (String kept : List.of("DATABASE_URL", "REDIS_URL", "PYTHONPATH", "RUST_LOG", "RUST_BACKTRACE", "GOFLAGS",
            "CGO_ENABLED", "CC", "CXX", "PKG_CONFIG_PATH", "VIRTUAL_ENV", "CONDA_PREFIX", "UV_PYTHON", "PYTEST_ADDOPTS",
            "JAVA_OPTS", "NODE_OPTIONS", "MAVEN_OPTS", "GRADLE_OPTS")) {
            assertEquals(host.get(kept), inherited.get(kept), "常规开发环境变量必须放行: " + kept);
        }
        for (String stripped : List.of("LD_PRELOAD", "LD_LIBRARY_PATH", "DYLD_INSERT_LIBRARIES", "BASH_ENV", "ENV",
            "PROMPT_COMMAND", "IFS", "BASH_FUNC_ls%%", "PILOT_DATA_DIR", "PILOT_OS_SANDBOX", "API_SECRET_VALUE",
            "SERVICE_AUTH_HEADER", "SSH_AUTH_SOCK")) {
            assertFalse(inherited.containsKey(stripped), "高危/敏感/内部环境变量必须剔除: " + stripped);
        }
    }
}
