package com.pilot.core.permission;

import java.util.Collection;
import java.util.Locale;
import java.util.Set;

/**
 * 敏感凭据与密钥文件检测守卫。
 *
 * <p>即便用户在 {@code AUTO} 全自动模式下工作，修改、创建、删除或移动敏感凭据/私钥文件（如 {@code .env}、
 * {@code *.pem}、{@code *.key}、{@code id_rsa}、{@code *credentials*} 等）仍需显式审批确认，防止无意泄露或篡改密钥。
 */
public final class SensitiveFileGuard {
    private static final Set<String> SAFE_ENV_TEMPLATES =
        Set.of(".env.example", ".env.sample", ".env.template", ".env.dist");
    private static final Set<String> SENSITIVE_EXACT_NAMES = Set.of(".env", ".netrc", ".npmrc", ".pypirc",
        ".git-credentials", "id_rsa", "id_ed25519", "id_ecdsa", "id_dsa", "authorized_keys");
    private static final Set<String> SENSITIVE_EXTENSIONS =
        Set.of(".pem", ".key", ".p12", ".pfx", ".jks", ".keystore", ".kdbx");
    /** 普通源码与文档后缀不触发 credentials/secret 名称启发式，避免误伤 SecretScrubber.java 等业务源码。 */
    private static final Set<String> NON_SECRET_SOURCE_EXTENSIONS = Set.of(".java", ".kt", ".kts", ".groovy", ".scala",
        ".ts", ".tsx", ".mts", ".cts", ".js", ".jsx", ".mjs", ".cjs", ".py", ".go", ".rs", ".c", ".cc", ".cpp", ".h",
        ".hpp", ".cs", ".rb", ".php", ".swift", ".md", ".rst", ".adoc", ".html", ".htm", ".css", ".scss", ".less");

    private SensitiveFileGuard() {
    }

    public static boolean isSensitivePath(String rawPath) {
        if (rawPath == null || rawPath.isBlank()) {
            return false;
        }
        String normalized = rawPath.strip().replace('\\', '/').toLowerCase(Locale.ROOT);
        int slash = normalized.lastIndexOf('/');
        String name = slash >= 0 ? normalized.substring(slash + 1) : normalized;
        if (name.isEmpty() || SAFE_ENV_TEMPLATES.contains(name)) {
            return false;
        }
        if (SENSITIVE_EXACT_NAMES.contains(name) || name.startsWith(".env.")) {
            return true;
        }
        for (String ext : SENSITIVE_EXTENSIONS) {
            if (name.endsWith(ext)) {
                return true;
            }
        }
        if (normalized.contains("/.ssh/") || normalized.startsWith(".ssh/") || normalized.contains("/.aws/")
            || normalized.startsWith(".aws/") || normalized.contains("/.gnupg/") || normalized.startsWith(".gnupg/")) {
            return true;
        }
        if (isSourceOrDocExtension(name)) {
            return false;
        }
        return name.contains("credentials") || name.contains("secret");
    }

    private static boolean isSourceOrDocExtension(String lowerFileName) {
        for (String ext : NON_SECRET_SOURCE_EXTENSIONS) {
            if (lowerFileName.endsWith(ext)) {
                return true;
            }
        }
        return false;
    }

    public static boolean containsSensitivePath(Collection<String> paths) {
        if (paths == null || paths.isEmpty()) {
            return false;
        }
        for (String path : paths) {
            if (isSensitivePath(path)) {
                return true;
            }
        }
        return false;
    }
}
