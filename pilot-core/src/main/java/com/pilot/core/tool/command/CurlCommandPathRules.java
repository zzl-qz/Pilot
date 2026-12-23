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
        if (DISALLOWED_AT_FILE_FLAGS.contains(flag) && value.startsWith("@")) {
            return "不允许用 @文件 作为 " + flag + " 参数值，请把内容直接写在参数里";
        }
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
        String value = rawValue.strip();
        if (CurlTargetValidator.hasControlOrNullChar(value) || value.startsWith("~")
                || CurlTargetValidator.hasParentTraversal(value)) {
            return "选项 " + flag + " 仅允许工作区内路径或系统临时目录（如 /tmp/*.json）下的非敏感文件：" + rawValue;
        }
        if (CurlTargetValidator.isSensitiveTarget(value)) {
            return "选项 " + flag + " 禁止写入敏感凭据或密钥文件：" + rawValue;
        }
        if (CurlTargetValidator.isAbsoluteOrDrivePath(value)) {
            if (isSafeTempOutputArtifact(value)) {
                return null;
            }
            if (paths != null && workdir != null) {
                return validateWorkspacePath(flag, value, true, workdir, paths);
            }
            return "选项 " + flag + " 仅允许工作区内路径或系统临时目录（如 /tmp/*.json）下的非敏感数据文件：" + rawValue;
        }
        if (paths != null && workdir != null) {
            return validateWorkspacePath(flag, value, true, workdir, paths);
        }
        if (CurlTargetValidator.hasProtectedRelativeSegment(value)) {
            return "选项 " + flag + " 禁止写入受保护的工作区元数据：" + rawValue;
        }
        return null;
    }

    static String validateWritableArtifactPath(String flag, String value, Path workdir, PathValidator paths) {
        if (CurlTargetValidator.isStdoutOrNull(value)) {
            return null;
        }
        return validateLocalFilePath(flag, value, true, workdir, paths);
    }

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
        for (Path root : CurlTargetValidator.allowedTempRoots()) {
            Path realRoot = CurlTargetValidator.resolveNearestReal(root);
            if (realRoot != null && resolved.startsWith(realRoot) && !resolved.equals(realRoot)) {
                return true;
            }
        }
        return false;
    }

    private static String validateFormPayload(String flag, String value, Path workdir, PathValidator paths) {
        if (value == null || value.isBlank()) {
            return flag + " 缺少表单参数";
        }
        int eq = value.indexOf('=');
        if (eq < 0 || eq + 1 >= value.length()) {
            return null;
        }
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

    private static String validateLocalFilePath(String flag, String rawValue, boolean write, Path workdir,
                                                PathValidator paths) {
        if (rawValue == null || rawValue.isBlank()) {
            return flag + " 缺少路径参数";
        }
        String value = rawValue.strip();
        if (CurlTargetValidator.hasControlOrNullChar(value) || value.startsWith("~")
                || CurlTargetValidator.hasParentTraversal(value)) {
            return "选项 " + flag + " 仅允许工作区内相对路径或系统临时目录（如 /tmp/...）下的普通文件：" + rawValue;
        }
        if (CurlTargetValidator.isSensitiveTarget(value)) {
            return "选项 " + flag + " 禁止读写敏感凭据或密钥文件：" + rawValue;
        }
        if (CurlTargetValidator.isAbsoluteOrDrivePath(value)) {
            if (isSafeTempFile(value)) {
                return null;
            }
            if (paths != null && workdir != null) {
                return validateWorkspacePath(flag, value, write, workdir, paths);
            }
            return "选项 " + flag + " 仅允许工作区内路径或系统临时目录（如 /tmp/...）下的普通文件：" + rawValue;
        }
        if (paths != null && workdir != null) {
            return validateWorkspacePath(flag, value, write, workdir, paths);
        }
        if (CurlTargetValidator.hasProtectedRelativeSegment(value)) {
            return "选项 " + flag + " 禁止读写受保护的工作区元数据：" + rawValue;
        }
        return null;
    }

    private static String validateWorkspacePath(String flag, String value, boolean write, Path workdir,
                                                PathValidator paths) {
        try {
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

    private static boolean hasSafeTempOutputExtension(String value) {
        String normalized = value.replace('\\', '/').toLowerCase(Locale.ROOT);
        int slash = normalized.lastIndexOf('/');
        String name = slash >= 0 ? normalized.substring(slash + 1) : normalized;
        int dot = name.lastIndexOf('.');
        return dot > 0 && SAFE_TEMP_OUTPUT_EXTENSIONS.contains(name.substring(dot));
    }
}
