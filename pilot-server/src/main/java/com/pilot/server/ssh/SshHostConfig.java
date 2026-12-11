package com.pilot.server.ssh;

import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

import com.pilot.kit.util.Checks;

/**
 * SSH 远程 Linux 开发机配置项：严格校验主机名、用户名、端口、密钥路径与主机密钥策略，阻断 SSH 选项注入与 shell 元字符攻击。
 */
public record SshHostConfig(String id, String name, String host, int port, String username, String identityFile,
    String remoteWorkspace, String strictHostKeyChecking, int connectTimeoutSec, String notes) {

    public static final int DEFAULT_PORT = 22;
    public static final int MIN_PORT = 1;
    public static final int MAX_PORT = 65535;
    public static final int DEFAULT_CONNECT_TIMEOUT_SEC = 10;
    public static final int MIN_CONNECT_TIMEOUT_SEC = 1;
    public static final int MAX_CONNECT_TIMEOUT_SEC = 120;
    public static final String STRICT_ACCEPT_NEW = "accept-new";
    public static final String STRICT_YES = "yes";
    public static final String STRICT_NO = "no";

    private static final int MAX_NAME_LENGTH = 120;
    private static final int MAX_PATH_LENGTH = 1024;
    private static final int MAX_NOTES_LENGTH = 1000;
    private static final Set<String> VALID_HOST_KEY_POLICIES = Set.of(STRICT_ACCEPT_NEW, STRICT_YES, STRICT_NO);
    private static final Pattern SAFE_ID = Pattern.compile("^[A-Za-z0-9][A-Za-z0-9._-]{0,63}$");
    private static final Pattern SAFE_HOST =
        Pattern.compile("^(?:[A-Za-z0-9][A-Za-z0-9._-]{0,252}|[0-9A-Fa-f:]{2,64})$");
    private static final Pattern SAFE_USERNAME = Pattern.compile("^[A-Za-z0-9_][A-Za-z0-9._-]{0,63}$");
    private static final Pattern CONTROL_CHARS = Pattern.compile("[\\x00-\\x1F\\x7F]");
    private static final Pattern WHITESPACE = Pattern.compile("\\s");
    private static final Pattern SHELL_META = Pattern.compile("[;&|$`<>(){}\\[\\]*?!~#'\"\\\\=/@]");

    public SshHostConfig {
        id = normalizeId(id);
        host = validateHost(host);
        username = validateUsername(username);
        Checks.isTrue(port >= MIN_PORT && port <= MAX_PORT,
            () -> new IllegalArgumentException("SSH 端口必须在 " + MIN_PORT + ".." + MAX_PORT + " 之间：" + port));
        identityFile = validateOptionalPath(identityFile, "私钥路径");
        remoteWorkspace = validateOptionalPath(remoteWorkspace, "远程工作目录");
        strictHostKeyChecking = validateHostKeyPolicy(strictHostKeyChecking);
        int normalizedTimeout = connectTimeoutSec == 0 ? DEFAULT_CONNECT_TIMEOUT_SEC : connectTimeoutSec;
        Checks.isTrue(normalizedTimeout >= MIN_CONNECT_TIMEOUT_SEC && normalizedTimeout <= MAX_CONNECT_TIMEOUT_SEC,
            () -> new IllegalArgumentException(
                "连接超时必须在 " + MIN_CONNECT_TIMEOUT_SEC + ".." + MAX_CONNECT_TIMEOUT_SEC + " 秒之间"));
        connectTimeoutSec = normalizedTimeout;
        name = normalizeDisplayName(name, username, host);
        notes = normalizeNotes(notes);
    }

    /** 返回 {@code username@host} 连接目标。 */
    public String target() {
        return username + "@" + host;
    }

    /** 返回界面展示名称。 */
    public String displayName() {
        return name.isEmpty() ? target() : name;
    }

    /** 返回赋予新 ID 后的配置副本。 */
    public SshHostConfig withId(String nextId) {
        return new SshHostConfig(nextId, name, host, port, username, identityFile, remoteWorkspace,
            strictHostKeyChecking, connectTimeoutSec, notes);
    }

    /** 使用当前系统 {@code user.home} 展开密钥路径中的 {@code ~} 前缀。 */
    public String resolvedIdentityFile() {
        return resolvedIdentityFile(System.getProperty("user.home", ""));
    }

    /** 使用指定 {@code userHome} 跨平台展开密钥路径中的 {@code ~} 前缀，便于三端行为单元测试。 */
    public String resolvedIdentityFile(String userHome) {
        return expandHomePath(identityFile, userHome);
    }

    /** 跨平台展开以 {@code ~} 开头的路径，同时兼容 POSIX {@code /} 与 Windows {@code \} 目录分隔符。 */
    public static String expandHomePath(String rawPath, String userHome) {
        if (rawPath == null || rawPath.isBlank()) {
            return "";
        }
        String trimmed = rawPath.strip();
        if ("~".equals(trimmed)) {
            return requireHome(userHome);
        }
        if (trimmed.startsWith("~/") || trimmed.startsWith("~\\")) {
            String home = requireHome(userHome);
            boolean windowsStyle = home.contains("\\") && !home.contains("/");
            String separator = windowsStyle ? "\\" : "/";
            String base = home.endsWith("/") || home.endsWith("\\") ? home.substring(0, home.length() - 1) : home;
            String tail = trimmed.substring(2);
            String normalizedTail = windowsStyle ? tail.replace('/', '\\') : tail.replace('\\', '/');
            return base + separator + normalizedTail;
        }
        return trimmed;
    }

    /** 校验用户输入的相对或绝对远程路径，拦截控制字符与前导 {@code -} 选项注入。 */
    public static String validateRemotePath(String rawPath, String fieldLabel) {
        return validateOptionalPath(rawPath, fieldLabel);
    }

    private static String normalizeId(String rawId) {
        if (rawId == null || rawId.isBlank()) {
            return "";
        }
        String clean = rawId.strip();
        Checks.isTrue(SAFE_ID.matcher(clean).matches(), () -> new IllegalArgumentException("SSH 主机 ID 非法：" + clean));
        return clean;
    }

    private static String validateHost(String rawHost) {
        String clean = Checks.isNotBlank(rawHost, () -> new IllegalArgumentException("SSH 主机地址不能为空"));
        Checks.isTrue(!clean.startsWith("-"), () -> new IllegalArgumentException("SSH 主机地址不能以 '-' 开头（禁止注入 SSH 选项）"));
        Checks.isTrue(!CONTROL_CHARS.matcher(clean).find() && !WHITESPACE.matcher(clean).find(),
            () -> new IllegalArgumentException("SSH 主机地址不能包含空白或控制字符"));
        Checks.isTrue(!SHELL_META.matcher(clean).find(), () -> new IllegalArgumentException("SSH 主机地址包含非法元字符"));
        Checks.isTrue(SAFE_HOST.matcher(clean).matches(), () -> new IllegalArgumentException("SSH 主机地址格式无效：" + clean));
        return clean;
    }

    private static String validateUsername(String rawUsername) {
        String clean = Checks.isNotBlank(rawUsername, () -> new IllegalArgumentException("SSH 用户名不能为空"));
        Checks.isTrue(!clean.startsWith("-"), () -> new IllegalArgumentException("SSH 用户名不能以 '-' 开头（禁止注入 SSH 选项）"));
        Checks.isTrue(!CONTROL_CHARS.matcher(clean).find() && !WHITESPACE.matcher(clean).find(),
            () -> new IllegalArgumentException("SSH 用户名不能包含空白或控制字符"));
        Checks.isTrue(!SHELL_META.matcher(clean).find(), () -> new IllegalArgumentException("SSH 用户名包含非法元字符"));
        Checks.isTrue(SAFE_USERNAME.matcher(clean).matches(),
            () -> new IllegalArgumentException("SSH 用户名格式无效：" + clean));
        return clean;
    }

    private static String validateOptionalPath(String rawPath, String fieldLabel) {
        if (rawPath == null || rawPath.isBlank()) {
            return "";
        }
        String clean = rawPath.strip();
        Checks.isTrue(!clean.startsWith("-"), () -> new IllegalArgumentException(fieldLabel + "不能以 '-' 开头"));
        Checks.isTrue(!CONTROL_CHARS.matcher(clean).find(),
            () -> new IllegalArgumentException(fieldLabel + "不能包含控制字符"));
        Checks.isTrue(clean.length() <= MAX_PATH_LENGTH,
            () -> new IllegalArgumentException(fieldLabel + "长度不能超过 " + MAX_PATH_LENGTH + " 个字符"));
        return clean;
    }

    private static String validateHostKeyPolicy(String rawPolicy) {
        if (rawPolicy == null || rawPolicy.isBlank()) {
            return STRICT_ACCEPT_NEW;
        }
        String clean = rawPolicy.strip().toLowerCase(Locale.ROOT);
        Checks.isTrue(VALID_HOST_KEY_POLICIES.contains(clean),
            () -> new IllegalArgumentException("StrictHostKeyChecking 仅支持 accept-new、yes 或 no：" + rawPolicy));
        return clean;
    }

    private static String normalizeDisplayName(String rawName, String username, String host) {
        if (rawName == null || rawName.isBlank()) {
            return username + "@" + host;
        }
        String clean = CONTROL_CHARS.matcher(rawName).replaceAll("").strip();
        if (clean.isEmpty()) {
            return username + "@" + host;
        }
        return clean.length() > MAX_NAME_LENGTH ? clean.substring(0, MAX_NAME_LENGTH) : clean;
    }

    private static String normalizeNotes(String rawNotes) {
        if (rawNotes == null || rawNotes.isBlank()) {
            return "";
        }
        String clean = rawNotes.replace("\0", "").strip();
        return clean.length() > MAX_NOTES_LENGTH ? clean.substring(0, MAX_NOTES_LENGTH) : clean;
    }

    private static String requireHome(String userHome) {
        return Checks.isNotBlank(userHome, () -> new IllegalStateException("无法确定用户主目录（user.home），无法展开 '~' 路径"));
    }
}
