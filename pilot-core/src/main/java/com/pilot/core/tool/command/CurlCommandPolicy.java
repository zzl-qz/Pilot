package com.pilot.core.tool.command;

import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.Set;

import com.pilot.core.exec.OsSandbox;
import com.pilot.core.workspace.PathValidator;

/**
 * 本机回环 {@code curl} 命令策略校验：只允许访问本机开发服务（{@code localhost} / {@code 127.0.0.1} / {@code [::1]}），
 * 放行开发调试所需的 Cookie Jar（{@code -c}/{@code -b}，路径严格限定在工作区内或系统临时目录且排除敏感文件）、
 * 响应头转储（{@code -D}）、{@code --data-urlencode} 等常用选项，同时继续硬拦截重定向 SSRF（{@code -L}）、
 * 代理（{@code -x}/{@code --proxy}）、任意本地文件上传（{@code @file}）与非回环外发。
 */
final class CurlCommandPolicy {
    private static final Set<String> BARE_FLAGS =
        Set.of("-s", "-S", "-i", "-I", "-v", "-f", "-g", "-G", "-k", "-N", "-4", "-6", "-0", "--silent", "--show-error",
            "--include", "--head", "--verbose", "--fail", "--compressed", "--fail-with-body", "--globoff", "--get",
            "--insecure", "--no-buffer", "--ipv4", "--ipv6", "--http1.0", "--http1.1", "--http2");
    private static final String BARE_SHORT_CHARS = "sSiIvfgGkN460";
    private static final Set<String> VALUED_FLAGS = Set.of("-m", "--max-time", "--connect-timeout", "-H", "--header",
        "-X", "--request", "-w", "--write-out", "-d", "--data", "--data-raw", "--data-binary", "--data-urlencode",
        "--json", "-A", "--user-agent", "-e", "--referer", "-u", "--user", "-F", "--form");
    private static final Set<String> DATA_AT_FILE_FLAGS = Set.of("-d", "--data", "--data-binary", "--json");
    private static final Set<String> DISALLOWED_AT_FILE_FLAGS = Set.of("-H", "--header", "-w", "--write-out");
    private static final String SHORT_VALUED_CHARS = "mHXwdAeuF";
    /** 本机回环 curl -o 仅允许写入 OS 临时目录下的非敏感文本/数据调试文件，禁止落盘任意脚本或可执行文件。 */
    private static final Set<String> SAFE_TEMP_OUTPUT_EXTENSIONS =
        Set.of(".json", ".txt", ".log", ".out", ".body", ".html", ".htm", ".xml", ".csv", ".yaml", ".yml", ".ndjson",
            ".jsonl", ".tmp");

    private record OptionValue(String flag, String value, int nextIndex, String error) {
    }

    private record OptionStep(int nextIndex, String error) {
    }

    private CurlCommandPolicy() {
    }

    /** 静态校验 curl 命令（无工作区上下文时用于只读判定与单元测试）。 */
    static String validate(List<String> tokens) {
        return validate(tokens, null, null);
    }

    /** 完整校验 curl 命令（含工作区与系统临时目录路径边界校验）。 */
    static String validate(List<String> tokens, Path workdir, PathValidator paths) {
        boolean sawUrl = false;
        boolean afterDoubleDash = false;
        Set<Integer> protectedPorts = OsSandbox.protectedLocalPorts();
        for (int i = 1; i < tokens.size(); i++) {
            String token = tokens.get(i);
            if (!afterDoubleDash && "--".equals(token)) {
                afterDoubleDash = true;
                continue;
            }
            if (!afterDoubleDash && token.startsWith("-")) {
                OptionStep step = validateOption(token, tokens, i, workdir, paths);
                if (step.error() != null) {
                    return step.error();
                }
                i = step.nextIndex();
                continue;
            }
            String urlErr = CurlTargetValidator.validateLoopbackUrl(token, protectedPorts);
            if (urlErr != null) {
                return urlErr;
            }
            sawUrl = true;
        }
        return sawUrl ? null : "缺少 URL";
    }

    private static OptionStep validateOption(String token, List<String> tokens, int index, Path workdir,
        PathValidator paths) {
        if (isBareFlag(token)) {
            return new OptionStep(index, null);
        }
        if (isOutputOption(token)) {
            OptionValue opt = readOptionValue(token, tokens, index, "-o", "--output");
            if (opt.error() != null) {
                return new OptionStep(index, opt.error());
            }
            return new OptionStep(opt.nextIndex(), validateOutputArtifactPath(opt.flag(), opt.value(), workdir, paths));
        }
        if (isCookieJarOption(token) || isDumpHeaderOption(token)) {
            String shortFlag = isCookieJarOption(token) ? "-c" : "-D";
            String longFlag = isCookieJarOption(token) ? "--cookie-jar" : "--dump-header";
            OptionValue opt = readOptionValue(token, tokens, index, shortFlag, longFlag);
            if (opt.error() != null) {
                return new OptionStep(index, opt.error());
            }
            return new OptionStep(opt.nextIndex(),
                validateWritableArtifactPath(opt.flag(), opt.value(), workdir, paths));
        }
        if (isCookieOption(token)) {
            OptionValue opt = readOptionValue(token, tokens, index, "-b", "--cookie");
            if (opt.error() != null) {
                return new OptionStep(index, opt.error());
            }
            return new OptionStep(opt.nextIndex(), validateCookieSource(opt.flag(), opt.value(), workdir, paths));
        }
        OptionValue valued = tryReadValuedOption(token, tokens, index);
        if (valued != null) {
            if (valued.error() != null) {
                return new OptionStep(index, valued.error());
            }
            return new OptionStep(valued.nextIndex(),
                validateValuedOptionPayload(valued.flag(), valued.value(), workdir, paths));
        }
        return new OptionStep(index, "不支持选项 " + token + "（只开放访问本机服务所需的常用选项，不能读写任意本地文件、跟随重定向或使用代理）");
    }

    /** curl 命令是否只读：不带请求体写操作、不发非 GET/HEAD 方法、且不向文件写入 cookie/header。 */
    static boolean isReadOnly(List<String> tokens) {
        boolean afterDoubleDash = false;
        for (int i = 1; i < tokens.size(); i++) {
            String token = tokens.get(i);
            if (afterDoubleDash) {
                continue;
            }
            if ("--".equals(token)) {
                afterDoubleDash = true;
                continue;
            }
            if (isOutputOption(token)) {
                OptionValue opt = readOptionValue(token, tokens, i, "-o", "--output");
                if (opt.error() != null || !CurlTargetValidator.isNullDevice(opt.value())) {
                    return false;
                }
                i = opt.nextIndex();
                continue;
            }
            if (isCookieJarOption(token) || isDumpHeaderOption(token)) {
                String shortFlag = isCookieJarOption(token) ? "-c" : "-D";
                String longFlag = isCookieJarOption(token) ? "--cookie-jar" : "--dump-header";
                OptionValue opt = readOptionValue(token, tokens, i, shortFlag, longFlag);
                if (opt.error() != null || !CurlTargetValidator.isStdoutOrNull(opt.value())) {
                    return false;
                }
                i = opt.nextIndex();
                continue;
            }
            if (isMutatingDataFlag(token)) {
                return false;
            }
            if (isRequestMethodOption(token)) {
                OptionValue opt = readOptionValue(token, tokens, i, "-X", "--request");
                String method = opt.value() == null ? "" : opt.value().toUpperCase(Locale.ROOT);
                if (!"GET".equals(method) && !"HEAD".equals(method)) {
                    return false;
                }
                i = opt.nextIndex();
            }
        }
        return true;
    }

    private static boolean isBareFlag(String token) {
        if (BARE_FLAGS.contains(token)) {
            return true;
        }
        return token.startsWith("-") && !token.startsWith("--") && token.length() > 2
            && token.chars().skip(1).allMatch(ch -> BARE_SHORT_CHARS.indexOf(ch) >= 0);
    }

    private static boolean isOutputOption(String token) {
        return matchesShortOrLong(token, "-o", "--output");
    }

    private static boolean isCookieJarOption(String token) {
        return matchesShortOrLong(token, "-c", "--cookie-jar");
    }

    private static boolean isCookieOption(String token) {
        return matchesShortOrLong(token, "-b", "--cookie");
    }

    private static boolean isDumpHeaderOption(String token) {
        return matchesShortOrLong(token, "-D", "--dump-header");
    }

    private static boolean isRequestMethodOption(String token) {
        return matchesShortOrLong(token, "-X", "--request");
    }

    private static boolean matchesShortOrLong(String token, String shortFlag, String longFlag) {
        return token.equals(shortFlag) || token.equals(longFlag) || token.startsWith(longFlag + "=")
            || (token.startsWith(shortFlag) && token.length() > shortFlag.length());
    }

    private static boolean isMutatingDataFlag(String token) {
        return token.equals("-d") || token.startsWith("-d") || token.equals("--json") || token.startsWith("--json=")
            || token.startsWith("--data") || token.equals("-F") || token.startsWith("-F") || token.equals("--form")
            || token.startsWith("--form=");
    }

    private static OptionValue readOptionValue(String token, List<String> tokens, int index, String shortFlag,
        String longFlag) {
        if (token.equals(shortFlag) || token.equals(longFlag)) {
            if (index + 1 >= tokens.size()) {
                return new OptionValue(token, null, index, token + " 缺少参数值");
            }
            return new OptionValue(token, tokens.get(index + 1), index + 1, null);
        }
        if (token.startsWith(longFlag + "=")) {
            return new OptionValue(longFlag, token.substring(longFlag.length() + 1), index, null);
        }
        return new OptionValue(shortFlag, token.substring(shortFlag.length()), index, null);
    }

    private static OptionValue tryReadValuedOption(String token, List<String> tokens, int index) {
        if (VALUED_FLAGS.contains(token)) {
            if (index + 1 >= tokens.size()) {
                return new OptionValue(token, null, index, token + " 缺少参数值");
            }
            return new OptionValue(token, tokens.get(index + 1), index + 1, null);
        }
        if (token.startsWith("--")) {
            int eq = token.indexOf('=');
            if (eq > 2) {
                String name = token.substring(0, eq);
                if (VALUED_FLAGS.contains(name)) {
                    return new OptionValue(name, token.substring(eq + 1), index, null);
                }
            }
            return null;
        }
        if (token.startsWith("-") && token.length() > 2 && SHORT_VALUED_CHARS.indexOf(token.charAt(1)) >= 0) {
            return new OptionValue(token.substring(0, 2), token.substring(2), index, null);
        }
        return null;
    }

    private static String validateValuedOptionPayload(String flag, String value, Path workdir, PathValidator paths) {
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

    /** 校验 {@code -F/--form} 中的文件引用（如 {@code file=@payload.json} 或 {@code body=<data.txt}）。 */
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
        String spec = rhs.substring(1);
        String filePath = extractFormFilePath(spec);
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

    /** 校验 {@code -o/--output} 目标：允许空设备、工作区内非敏感可写文件，或系统临时目录下的非敏感数据文件。 */
    private static String validateOutputArtifactPath(String flag, String rawValue, Path workdir, PathValidator paths) {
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

    /** curl 的 --data-urlencode 将 @file 与 name@file 解析为读取本地文件；name=a@b 因 = 在 @ 之前属于字面值。 */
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

    private static String validateWritableArtifactPath(String flag, String value, Path workdir, PathValidator paths) {
        if (CurlTargetValidator.isStdoutOrNull(value)) {
            return null;
        }
        return validateLocalFilePath(flag, value, true, workdir, paths);
    }

    private static String validateCookieSource(String flag, String value, Path workdir, PathValidator paths) {
        if (value == null || value.isBlank()) {
            return flag + " 缺少参数值";
        }
        // curl 约定：含 '=' 视为内联 Cookie 请求头字符串（如 "SID=abc"），不读取任何本地文件。
        if (value.indexOf('=') >= 0) {
            return null;
        }
        return validateLocalFilePath(flag, value, false, workdir, paths);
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
            Path resolved = write ? paths.resolveWritable(workdir.resolve(value).toString())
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
        if (!hasSafeTempOutputExtension(value)) {
            return false;
        }
        return isSafeTempFile(value);
    }

    private static boolean hasSafeTempOutputExtension(String value) {
        String normalized = value.replace('\\', '/').toLowerCase(Locale.ROOT);
        int slash = normalized.lastIndexOf('/');
        String name = slash >= 0 ? normalized.substring(slash + 1) : normalized;
        int dot = name.lastIndexOf('.');
        return dot > 0 && SAFE_TEMP_OUTPUT_EXTENSIONS.contains(name.substring(dot));
    }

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
}
