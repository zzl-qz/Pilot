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

    public static final int DEFAULT_PORT = 22; // 默认 SSH 端口
    public static final int MIN_PORT = 1; // 最小有效端口
    public static final int MAX_PORT = 65535; // 最大有效端口
    public static final int DEFAULT_CONNECT_TIMEOUT_SEC = 10; // 默认连接超时（秒）
    public static final int MIN_CONNECT_TIMEOUT_SEC = 1; // 最小连接超时（秒）
    public static final int MAX_CONNECT_TIMEOUT_SEC = 120; // 最大连接超时（秒）
    public static final String STRICT_ACCEPT_NEW = "accept-new"; // 首次连接自动接受并记录主机指纹
    public static final String STRICT_YES = "yes"; // 严格校验 known_hosts 主机指纹
    public static final String STRICT_NO = "no"; // 跳过主机指纹校验

    private static final int MAX_NAME_LENGTH = 120; // 显示名称最大长度
    private static final int MAX_PATH_LENGTH = 1024; // 私钥与远程路径最大长度
    private static final int MAX_NOTES_LENGTH = 1000; // 备注最大长度
    private static final Set<String> VALID_HOST_KEY_POLICIES = Set.of(STRICT_ACCEPT_NEW, STRICT_YES, STRICT_NO); // 允许的主机密钥策略集合
    private static final Pattern SAFE_ID = Pattern.compile("^[A-Za-z0-9][A-Za-z0-9._-]{0,63}$"); // 合法主机 ID 格式
    private static final Pattern SAFE_HOST =
        Pattern.compile("^(?:[A-Za-z0-9][A-Za-z0-9._-]{0,252}|[0-9A-Fa-f:]{2,64})$"); // 合法域名、IPv4 或 IPv6 地址格式
    private static final Pattern SAFE_USERNAME = Pattern.compile("^[A-Za-z0-9_][A-Za-z0-9._-]{0,63}$"); // 合法 POSIX 用户名格式
    private static final Pattern CONTROL_CHARS = Pattern.compile("[\\x00-\\x1F\\x7F]"); // ASCII 控制字符
    private static final Pattern WHITESPACE = Pattern.compile("\\s"); // 空白字符
    private static final Pattern SHELL_META = Pattern.compile("[;&|$`<>(){}\\[\\]*?!~#'\"\\\\=/@]"); // 禁止出现的 shell 元字符

    /** 创建和编辑主机共用这套检查，省略的可选项在这里补默认值。 */
    public SshHostConfig {
        id = normalizeId(id);
        host = validateHost(host);
        username = validateUsername(username);
        Checks.isTrue(port >= MIN_PORT && port <= MAX_PORT,
            "SSH 端口必须在 " + MIN_PORT + ".." + MAX_PORT + " 之间：" + port);
        // 私钥在本机，工作目录在远端，不能都按本机路径解析。
        identityFile = validateOptionalPath(identityFile, "私钥路径");
        remoteWorkspace = validateOptionalPath(remoteWorkspace, "远程工作目录");
        strictHostKeyChecking = validateHostKeyPolicy(strictHostKeyChecking);
        // 零表示没有指定超时，其他值必须在允许范围内。
        int normalizedTimeout = connectTimeoutSec == 0 ? DEFAULT_CONNECT_TIMEOUT_SEC : connectTimeoutSec;
        Checks.isTrue(normalizedTimeout >= MIN_CONNECT_TIMEOUT_SEC && normalizedTimeout <= MAX_CONNECT_TIMEOUT_SEC,
            "连接超时必须在 " + MIN_CONNECT_TIMEOUT_SEC + ".." + MAX_CONNECT_TIMEOUT_SEC + " 秒之间");
        connectTimeoutSec = normalizedTimeout;
        name = normalizeDisplayName(name, username, host);
        notes = normalizeNotes(notes);
    }

    /** 返回 username@host 连接目标 */
    public String target() {
        return username + "@" + host;
    }

    /** 返回界面展示名称 */
    public String displayName() {
        return name.isEmpty() ? target() : name;
    }

    /** 返回赋予新 ID 后的配置副本 */
    public SshHostConfig withId(String nextId) {
        return new SshHostConfig(nextId, name, host, port, username, identityFile, remoteWorkspace,
            strictHostKeyChecking, connectTimeoutSec, notes);
    }

    /** 使用当前系统 user.home 展开密钥路径中的 ~ 前缀 */
    public String resolvedIdentityFile() {
        return resolvedIdentityFile(System.getProperty("user.home", ""));
    }

    /** 使用指定 userHome 跨平台展开密钥路径中的 ~ 前缀，便于三端行为单元测试 */
    public String resolvedIdentityFile(String userHome) {
        return expandHomePath(identityFile, userHome);
    }

    /** 跨平台展开以 ~ 开头的路径，同时兼容 POSIX / 与 Windows \ 目录分隔符 */
    public static String expandHomePath(String rawPath, String userHome) {
        if (rawPath == null || rawPath.isBlank()) {
            return "";
        }
        String trimmed = rawPath.strip();
        if ("~".equals(trimmed)) {
            return requireHome(userHome);
        }
        // 根据用户主目录的写法选分隔符，粘贴过来的另一种斜杠也一并换掉。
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

    /** 校验用户输入的相对或绝对远程路径，拦截控制字符与前导 - 选项注入 */
    public static String validateRemotePath(String rawPath, String fieldLabel) {
        return validateOptionalPath(rawPath, fieldLabel);
    }

    /** 新主机还没有编号，编辑已有主机时则需要核对编号格式。 */
    private static String normalizeId(String rawId) {
        if (rawId == null || rawId.isBlank()) {
            return "";
        }
        String clean = rawId.strip();
        Checks.isTrue(SAFE_ID.matcher(clean).matches(), "SSH 主机 ID 非法：" + clean);
        return clean;
    }

    private static String validateHost(String rawHost) {
        return validateToken(rawHost, "SSH 主机地址", SAFE_HOST);
    }

    private static String validateUsername(String rawUsername) {
        return validateToken(rawUsername, "SSH 用户名", SAFE_USERNAME);
    }

    // 主机名与用户名共用的注入防护校验：统一拦截空值、前导短横线、空白、控制字符与 shell 元字符
    private static String validateToken(String raw, String label, Pattern pattern) {
        String clean = Checks.isNotBlank(raw, label + "不能为空");
        Checks.isTrue(!clean.startsWith("-"), label + "不能以 '-' 开头（禁止注入 SSH 选项）");
        Checks.isTrue(!CONTROL_CHARS.matcher(clean).find() && !WHITESPACE.matcher(clean).find(),
            label + "不能包含空白或控制字符");
        Checks.isTrue(!SHELL_META.matcher(clean).find(), label + "包含非法元字符");
        Checks.isTrue(pattern.matcher(clean).matches(), label + "格式无效：" + clean);
        return clean;
    }

    /** 可选路径允许不填，填了就要检查长度和非法字符。 */
    private static String validateOptionalPath(String rawPath, String fieldLabel) {
        if (rawPath == null || rawPath.isBlank()) {
            return "";
        }
        String clean = rawPath.strip();
        Checks.isTrue(!clean.startsWith("-"), fieldLabel + "不能以 '-' 开头");
        Checks.isTrue(!CONTROL_CHARS.matcher(clean).find(), fieldLabel + "不能包含控制字符");
        Checks.isTrue(clean.length() <= MAX_PATH_LENGTH, fieldLabel + "长度不能超过 " + MAX_PATH_LENGTH + " 个字符");
        return clean;
    }

    /** 没有指定策略时只自动接受首次见到的主机，不忽略已有指纹变化。 */
    private static String validateHostKeyPolicy(String rawPolicy) {
        if (rawPolicy == null || rawPolicy.isBlank()) {
            return STRICT_ACCEPT_NEW;
        }
        String clean = rawPolicy.strip().toLowerCase(Locale.ROOT);
        Checks.isTrue(VALID_HOST_KEY_POLICIES.contains(clean),
            "StrictHostKeyChecking 仅支持 accept-new、yes 或 no：" + rawPolicy);
        return clean;
    }

    /** 没起名字就展示用户名和主机名，方便区分同一台机器上的不同账号。 */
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
