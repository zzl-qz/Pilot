package com.pilot.core.tool.command;

import com.pilot.core.workspace.PathValidator;

import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.Locale;
import java.util.Set;

/**
 * {@link CurlCommandPolicy} 的本地文件与临时产物路径边界规则：
 * 校验 {@code -o} / {@code -c} / {@code -b} / {@code -D} / {@code -d @file} / {@code -F} 引用，
 * 严格限定在工作区或系统临时目录的非敏感文件范围内
 */
final class CurlCommandPathRules {

    private static final Set<String> DATA_AT_FILE_FLAGS = Set.of("-d", "--data", "--data-binary", "--json");
    private static final Set<String> DISALLOWED_AT_FILE_FLAGS = Set.of("-H", "--header", "-w", "--write-out");
    /** 本机回环 curl -o 仅允许写入 OS 临时目录下的非敏感文本/数据调试文件，禁止落盘脚本或可执行文件 */
    private static final Set<String> SAFE_TEMP_OUTPUT_EXTENSIONS = Set.of(
            ".json", ".txt", ".log", ".out", ".body", ".html", ".htm", ".xml", ".csv", ".yaml", ".yml", ".ndjson",
            ".jsonl", ".tmp");

    private CurlCommandPathRules() {
    }

    /**
     * 校验带值选项的载荷参数，拦截非法 @file 引用并检查允许的表单/请求体文件边界
     */
    static String validateValuedOptionPayload(String flag, String value, Path workdir, PathValidator paths) {
        // -H / -w 不支持读本地文件，防止借请求头或输出模板顺手把本机文件内容读出来
        if (DISALLOWED_AT_FILE_FLAGS.contains(flag) && value.startsWith("@")) {
            return "不允许用 @文件 作为 " + flag + " 参数值，请把内容直接写在参数里";
        }

        // -d / --data-binary / --json / --data-urlencode 传 @file 时校验文件边界（@- 表示读标准输入直接放行）
        if (DATA_AT_FILE_FLAGS.contains(flag) && value.startsWith("@")) {
            String filePath = value.substring(1);
            return "-".equals(filePath) ? null : validateLocalFilePath(flag, filePath, false, workdir, paths);
        }
        if ("--data-urlencode".equals(flag) && isDataUrlEncodeFileSyntax(value)) {
            int at = value.indexOf('@');
            String filePath = value.substring(at + 1);
            return "-".equals(filePath) ? null : validateLocalFilePath(flag, filePath, false, workdir, paths);
        }
        if ("-F".equals(flag) || "--form".equals(flag)) {
            return validateFormPayload(flag, value, workdir, paths);
        }
        return null;
    }

    /**
     * 校验 {@code -o/--output} 目标：允许空设备、工作区内非敏感可写文件或系统临时目录下的非敏感数据文件
     */
    static String validateOutputArtifactPath(String flag, String rawValue, Path workdir, PathValidator paths) {
        if (CurlTargetValidator.isNullDevice(rawValue)) {
            return null;
        }
        if (rawValue == null || rawValue.isBlank()) {
            return flag + " 缺少路径参数";
        }

        // 先拦下控制字符、~ 主目录、.. 越界与敏感凭据/密钥文件
        String value = rawValue.strip();
        if (CurlTargetValidator.hasControlOrNullChar(value) || value.startsWith("~")
                || CurlTargetValidator.hasParentTraversal(value)) {
            return "选项 " + flag + " 仅允许工作区内路径或系统临时目录（如 /tmp/*.json）下的非敏感文件：" + rawValue;
        }
        if (CurlTargetValidator.isSensitiveTarget(value)) {
            return "选项 " + flag + " 禁止写入敏感凭据或密钥文件：" + rawValue;
        }

        // 绝对路径优先认系统临时目录下的安全数据扩展名，其次要求落在工作区内
        if (CurlTargetValidator.isAbsoluteOrDrivePath(value)) {
            if (isSafeTempOutputArtifact(value)) {
                return null;
            }
            if (paths != null && workdir != null) {
                return validateWorkspacePath(flag, value, true, workdir, paths);
            }
            return "选项 " + flag + " 仅允许工作区内路径或系统临时目录（如 /tmp/*.json）下的非敏感数据文件：" + rawValue;
        }

        // 相对路径：有工作区上下文走 PathValidator 严格校验，无上下文时至少拦住 .git/.pilot 等保护目录
        if (paths != null && workdir != null) {
            return validateWorkspacePath(flag, value, true, workdir, paths);
        }
        if (CurlTargetValidator.hasProtectedRelativeSegment(value)) {
            return "选项 " + flag + " 禁止写入受保护的工作区元数据：" + rawValue;
        }
        return null;
    }

    // 校验 -c/--cookie-jar 与 -D/--dump-header 写入目标，允许 stdout（-）或空设备
    static String validateWritableArtifactPath(String flag, String value, Path workdir, PathValidator paths) {
        if (CurlTargetValidator.isStdoutOrNull(value)) {
            return null;
        }
        return validateLocalFilePath(flag, value, true, workdir, paths);
    }

    // 校验 -b/--cookie 来源：含 '=' 视为内联 Cookie 字符串，不含 '=' 则是本地文件要走路径检查
    static String validateCookieSource(String flag, String value, Path workdir, PathValidator paths) {
        if (value == null || value.isBlank()) {
            return flag + " 缺少参数值";
        }
        // curl 约定含 '=' 为内联 Cookie 请求头字符串（如 "SID=abc"），不读取本地文件
        if (value.indexOf('=') >= 0) {
            return null;
        }
        return validateLocalFilePath(flag, value, false, workdir, paths);
    }

    /**
     * 校验路径是否指向系统临时目录下的真实非敏感普通文件（防符号链接逃逸）
     */
    static boolean isSafeTempFile(String rawValue) {
        if (rawValue == null || rawValue.isBlank()) {
            return false;
        }
        String value = rawValue.strip();
        if (CurlTargetValidator.hasControlOrNullChar(value) || value.startsWith("~")
                || CurlTargetValidator.hasParentTraversal(value) || !CurlTargetValidator.isAbsoluteOrDrivePath(value)
                || CurlTargetValidator.isSensitiveTarget(value)) {
            return false;
        }

        // 归一化后解析最近已存在父目录的真实路径，避免临时目录里的软链偷偷指向 /etc 或 ~/.ssh
        Path candidate;
        try {
            candidate = Path.of(value).toAbsolutePath().normalize();
        } catch (InvalidPathException e) {
            return false;
        }
        if (Files.isDirectory(candidate)) {
            return false;
        }
        Path resolved = CurlTargetValidator.resolveNearestReal(candidate);
        if (resolved == null || Files.isDirectory(resolved)
                || CurlTargetValidator.isSensitiveTarget(resolved.toString())) {
            return false;
        }

        // 确认真实落点严格在允许的系统临时根目录之下（且不能等于临时目录本身）
        for (Path root : CurlTargetValidator.allowedTempRoots()) {
            Path realRoot = CurlTargetValidator.resolveNearestReal(root);
            if (realRoot != null && resolved.startsWith(realRoot) && !resolved.equals(realRoot)) {
                return true;
            }
        }
        return false;
    }

    // 检查 -F/--form 表单字段：等号右边以 @（上传文件）或 <（读文件内容）开头时校验本地文件路径
    private static String validateFormPayload(String flag, String value, Path workdir, PathValidator paths) {
        if (value == null || value.isBlank()) {
            return flag + " 缺少表单参数";
        }
        int eq = value.indexOf('=');
        if (eq < 0 || eq + 1 >= value.length()) {
            return null;
        }

        // 只校验读文件的语法（name=@file 或 name=<file），纯字面值字段和 stdin（-）直接放行
        String rhs = value.substring(eq + 1).strip();
        if (!rhs.startsWith("@") && !rhs.startsWith("<")) {
            return null;
        }
        String filePath = extractFormFilePath(rhs.substring(1));
        if ("-".equals(filePath)) {
            return null;
        }
        return validateLocalFilePath(flag, filePath, false, workdir, paths);
    }

    // 从 curl 表单文件写法中提取纯文件路径，去掉引号和后面的 ";type=..." / ";filename=..." 附加属性
    private static String extractFormFilePath(String spec) {
        if (spec.isEmpty()) {
            return "";
        }
        if (spec.charAt(0) == '"' || spec.charAt(0) == '\'') {
            char q = spec.charAt(0);
            int close = spec.indexOf(q, 1);
            return close > 1 ? spec.substring(1, close) : spec.substring(1);
        }
        int semi = spec.indexOf(';');
        return semi >= 0 ? spec.substring(0, semi) : spec;
    }

    /**
     * curl 的 --data-urlencode 将 @file 与 name@file 解析为读本地文件；name=a@b 因 = 在 @ 前属于字面值
     */
    private static boolean isDataUrlEncodeFileSyntax(String value) {
        if (value == null || value.isEmpty()) {
            return false;
        }
        if (value.startsWith("@")) {
            return true;
        }
        int at = value.indexOf('@');
        if (at < 0) {
            return false;
        }
        int eq = value.indexOf('=');
        return eq < 0 || at < eq;
    }

    // 通用的本地读写文件边界检查：只允许工作区内或系统临时目录下的非敏感普通文件
    private static String validateLocalFilePath(String flag, String rawValue, boolean write, Path workdir,
                                                PathValidator paths) {
        if (rawValue == null || rawValue.isBlank()) {
            return flag + " 缺少路径参数";
        }
        // 先过滤控制字符、~ 主目录、.. 越界和敏感凭据文件名
        String value = rawValue.strip();
        if (CurlTargetValidator.hasControlOrNullChar(value) || value.startsWith("~")
                || CurlTargetValidator.hasParentTraversal(value)) {
            return "选项 " + flag + " 仅允许工作区内相对路径或系统临时目录（如 /tmp/...）下的普通文件：" + rawValue;
        }
        if (CurlTargetValidator.isSensitiveTarget(value)) {
            return "选项 " + flag + " 禁止读写敏感凭据或密钥文件：" + rawValue;
        }

        // 绝对路径先看是不是安全临时文件，否则必须落进工作区
        if (CurlTargetValidator.isAbsoluteOrDrivePath(value)) {
            if (isSafeTempFile(value)) {
                return null;
            }
            if (paths != null && workdir != null) {
                return validateWorkspacePath(flag, value, write, workdir, paths);
            }
            return "选项 " + flag + " 仅允许工作区内路径或系统临时目录（如 /tmp/...）下的普通文件：" + rawValue;
        }

        // 相对路径优先交给 PathValidator 校验，无上下文时拦住受保护元数据段
        if (paths != null && workdir != null) {
            return validateWorkspacePath(flag, value, write, workdir, paths);
        }
        if (CurlTargetValidator.hasProtectedRelativeSegment(value)) {
            return "选项 " + flag + " 禁止读写受保护的工作区元数据：" + rawValue;
        }
        return null;
    }

    // 结合 PathValidator 校验工作区路径（写操作走 resolveWritable），拒绝目录和真实路径命中敏感文件的情况
    private static String validateWorkspacePath(String flag, String value, boolean write, Path workdir,
                                                PathValidator paths) {
        try {
            // 解析完真实路径后还要再查一次 isSensitiveTarget，防止通过工作区内软链绕过文件名检查
            Path resolved = write
                    ? paths.resolveWritable(workdir.resolve(value).toString())
                    : paths.resolve(workdir.resolve(value).toString());
            if (Files.isDirectory(resolved)) {
                return "选项 " + flag + " 目标不能是目录：" + value;
            }
            if (CurlTargetValidator.isSensitiveTarget(resolved.toString())) {
                return "选项 " + flag + " 禁止读写敏感凭据或密钥文件：" + value;
            }
            return null;
        } catch (RuntimeException e) {
            return "选项 " + flag + " 仅允许工作区内路径或系统临时目录（如 /tmp/...）下的普通文件：" + value;
        }
    }

    // 检查临时目录输出目标：除落在安全临时目录外，还必须使用非可执行的数据/文本扩展名
    private static boolean isSafeTempOutputArtifact(String rawValue) {
        if (rawValue == null || rawValue.isBlank()) {
            return false;
        }
        String value = rawValue.strip();
        if (CurlTargetValidator.hasControlOrNullChar(value) || value.startsWith("~")
                || CurlTargetValidator.hasParentTraversal(value) || !CurlTargetValidator.isAbsoluteOrDrivePath(value)
                || CurlTargetValidator.isSensitiveTarget(value)) {
            return false;
        }
        return hasSafeTempOutputExtension(value) && isSafeTempFile(value);
    }

    // 校验文件名后缀是否在允许的临时调试数据扩展名白名单内
    private static boolean hasSafeTempOutputExtension(String value) {
        String normalized = value.replace('\\', '/').toLowerCase(Locale.ROOT);
        int slash = normalized.lastIndexOf('/');
        String name = slash >= 0 ? normalized.substring(slash + 1) : normalized;
        int dot = name.lastIndexOf('.');
        return dot > 0 && SAFE_TEMP_OUTPUT_EXTENSIONS.contains(name.substring(dot));
    }
}
