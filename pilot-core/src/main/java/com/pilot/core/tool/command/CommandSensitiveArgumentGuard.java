package com.pilot.core.tool.command;

import java.util.List;
import java.util.Locale;
import java.util.Set;

import com.pilot.core.permission.SensitiveFileGuard;
import com.pilot.core.util.SecretScrubber;

/**
 * 单条命令参数的敏感文件访问检测：识别直接读/写/删/复制敏感凭据或私钥文件（如 {@code cat .env} / {@code jq . secrets.json}），
 * 同时避免把内联脚本代码（{@code python3 -c} / {@code node -e}）、{@code jq} 过滤表达式、{@code grep}/{@code rg} 正则或 HTTP URL 误判为本地敏感文件。
 */
final class CommandSensitiveArgumentGuard {
    private static final Set<String> SKIPPED_EXECUTABLES = Set.of("git", "ls", "stat", "echo", "printf");
    private static final Set<String> CURL_NON_PATH_FLAGS =
        Set.of("-H", "--header", "-d", "--data", "--data-raw", "--data-binary", "--data-urlencode", "--json", "-w",
            "--write-out", "-X", "--request", "-A", "--user-agent", "-e", "--referer");
    private static final Set<String> SEARCH_SKIP_FLAGS =
        Set.of("-A", "-B", "-C", "-m", "--max-count", "--after-context", "--before-context", "--context", "-g",
            "--glob", "--iglob", "-t", "--type", "-T", "--type-not");
    private static final Set<String> SECRET_ENV_NAMES = Set.of("PILOT_MODEL_API_KEY", "OPENAI_API_KEY",
        "ANTHROPIC_API_KEY", "DEEPSEEK_API_KEY", "GEMINI_API_KEY", "AWS_SECRET_ACCESS_KEY", "AWS_ACCESS_KEY_ID",
        "AWS_SESSION_TOKEN", "GITHUB_TOKEN", "GH_TOKEN", "GITLAB_TOKEN", "NPM_TOKEN", "PYPI_TOKEN", "DOCKER_PASSWORD");
    private static final Set<String> SENSITIVE_FILENAMES =
        Set.of(".env", ".npmrc", ".pypirc", ".netrc", ".git-credentials", "id_rsa", "id_ed25519", "id_ecdsa", "id_dsa",
            "credentials", "credentials.json", "secrets.json", "secrets.yaml", "secrets.yml", "pilot.db", "kubeconfig");
    private static final Set<String> SAFE_ENV_SUFFIXES = Set.of(".example", ".sample", ".template", ".dist");

    private CommandSensitiveArgumentGuard() {
    }

    /** 检测单条 shell 命令直接读/写/删/复制敏感凭据或私钥文件；命中返回二次确认原因，否则返回 null。 */
    static String reason(List<String> tokens, int inlineScriptIndex) {
        if (tokens == null || tokens.size() < 2) {
            return null;
        }
        String executable = CommandPolicy.leaf(tokens.getFirst()).toLowerCase(Locale.ROOT);
        if (SKIPPED_EXECUTABLES.contains(executable)) {
            return null;
        }
        int expressionIndex = nonPathExpressionIndex(executable, tokens);
        int skip = 0;
        for (int i = 1; i < tokens.size(); i++) {
            String token = tokens.get(i);
            if (skip > 0) {
                skip--;
                continue;
            }
            if (i == inlineScriptIndex || i == expressionIndex) {
                continue;
            }
            int flagSkip = nonPathFlagSkipCount(executable, token);
            if (flagSkip > 0) {
                skip = flagSkip;
                continue;
            }
            String raw = stripQuotes(token);
            if (isIgnoredToken(executable, tokens, i, raw)) {
                continue;
            }
            if (SensitiveFileGuard.isSensitivePath(raw)) {
                return "高危命令需二次确认：命令访问或操作疑似敏感凭据/密钥文件（" + raw + "）";
            }
        }
        return null;
    }

    private static boolean isIgnoredToken(String executable, List<String> tokens, int index, String raw) {
        if (raw.isEmpty() || raw.startsWith("-") || isHttpUrl(raw)) {
            return true;
        }
        return "curl".equals(executable) && raw.indexOf('=') >= 0 && index > 1
            && (tokens.get(index - 1).equals("-b") || tokens.get(index - 1).equals("--cookie"));
    }

    private static boolean isHttpUrl(String raw) {
        String lower = raw.toLowerCase(Locale.ROOT);
        return lower.startsWith("http://") || lower.startsWith("https://");
    }

    private static int nonPathFlagSkipCount(String executable, String token) {
        if ("grep".equals(executable) || "rg".equals(executable)) {
            return "-e".equals(token) || "--regexp".equals(token) ? 1 : 0;
        }
        if ("jq".equals(executable)) {
            if ("--arg".equals(token) || "--argjson".equals(token)) {
                return 2;
            }
            return "--indent".equals(token) ? 1 : 0;
        }
        if ("curl".equals(executable)) {
            return CURL_NON_PATH_FLAGS.contains(token) ? 1 : 0;
        }
        return 0;
    }

    private static int nonPathExpressionIndex(String executable, List<String> tokens) {
        if ("grep".equals(executable) || "rg".equals(executable)) {
            return hasExplicitSearchPattern(tokens) ? -1 : firstExpressionPositional(tokens, false);
        }
        if ("jq".equals(executable)) {
            return hasExplicitJqFilter(tokens) ? -1 : firstExpressionPositional(tokens, true);
        }
        return -1;
    }

    private static boolean hasExplicitSearchPattern(List<String> tokens) {
        return tokens.stream().anyMatch(t -> t.equals("-e") || t.equals("-f") || t.startsWith("--regexp")
            || t.startsWith("--file") || t.equals("--files"));
    }

    private static boolean hasExplicitJqFilter(List<String> tokens) {
        return tokens.stream().anyMatch(t -> t.equals("-f") || t.equals("--from-file") || t.startsWith("--from-file="));
    }

    private static int firstExpressionPositional(List<String> tokens, boolean jq) {
        int skip = 0;
        for (int i = 1; i < tokens.size(); i++) {
            String token = tokens.get(i);
            if (skip > 0) {
                skip--;
                continue;
            }
            int nextSkip = jq ? jqPositionalSkip(token) : (SEARCH_SKIP_FLAGS.contains(token) ? 1 : 0);
            if (nextSkip > 0) {
                skip = nextSkip;
                continue;
            }
            if (!token.startsWith("-")) {
                return i;
            }
        }
        return -1;
    }

    private static int jqPositionalSkip(String token) {
        if ("--arg".equals(token) || "--argjson".equals(token)) {
            return 2;
        }
        return "--indent".equals(token) || "-L".equals(token) ? 1 : 0;
    }

    static boolean referencesSecretOrSensitiveFile(String token) {
        return token != null && !token.isBlank()
            && (SecretScrubber.containsSecretPattern(token) || referencesEnvHeaderOrSensitivePath(token));
    }

    static boolean referencesHighConfidenceSecretOrSensitiveFile(String token) {
        return token != null && !token.isBlank()
            && (SecretScrubber.containsHighConfidenceSecret(token) || referencesEnvHeaderOrSensitivePath(token));
    }

    private static boolean referencesEnvHeaderOrSensitivePath(String token) {
        String upper = token.toUpperCase(Locale.ROOT);
        for (String envName : SECRET_ENV_NAMES) {
            if (upper.contains(envName)) {
                return true;
            }
        }
        if (upper.contains("AUTHORIZATION:") || upper.contains("X-API-KEY:")) {
            return true;
        }
        return looksLikeSensitivePath(token);
    }

    private static boolean looksLikeSensitivePath(String raw) {
        String cleaned = stripQuotes(raw).replace('\\', '/').toLowerCase(Locale.ROOT);
        if (cleaned.startsWith("http://") || cleaned.startsWith("https://")) {
            return false;
        }
        if (cleaned.startsWith("@")) {
            cleaned = cleaned.substring(1);
        }
        int eq = cleaned.indexOf('=');
        if (eq > 0 && cleaned.startsWith("-")) {
            cleaned = cleaned.substring(eq + 1);
        }
        if (cleaned.contains("/.ssh/") || cleaned.startsWith(".ssh/") || cleaned.contains("/.aws/credentials")
            || cleaned.endsWith("/.kube/config") || cleaned.equals(".kube/config")) {
            return true;
        }
        String leaf = cleaned.substring(cleaned.lastIndexOf('/') + 1);
        if (SENSITIVE_FILENAMES.contains(leaf)) {
            return true;
        }
        return (leaf.startsWith(".env.") && SAFE_ENV_SUFFIXES.stream().noneMatch(leaf::endsWith))
            || leaf.endsWith(".pem") || leaf.endsWith(".key") || leaf.endsWith(".p12") || leaf.endsWith(".pfx");
    }

    private static String stripQuotes(String value) {
        String s = value == null ? "" : value.strip();
        boolean quoted =
            s.length() >= 2 && ((s.startsWith("\"") && s.endsWith("\"")) || (s.startsWith("'") && s.endsWith("'")));
        return quoted ? s.substring(1, s.length() - 1).strip() : s;
    }
}
