package com.pilot.core.tool.command;

import com.pilot.core.exec.OsSandbox;
import com.pilot.core.workspace.PathValidator;
import lombok.Getter;

import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * 本机回环 {@code curl} 命令策略校验：仅放行访问本机开发服务（localhost / 127.0.0.1 / [::1]）的常用调试选项，
 * 硬拦截重定向 SSRF（-L）、代理（-x/--proxy）、任意本地文件上传与非回环外发
 */
final class CurlCommandPolicy {

    private static final Set<String> BARE_FLAGS = Set.of(
            "-s", "-S", "-i", "-I", "-v", "-f", "-g", "-G", "-k", "-N", "-4", "-6", "-0", "--silent", "--show-error",
            "--include", "--head", "--verbose", "--fail", "--compressed", "--fail-with-body", "--globoff", "--get",
            "--insecure", "--no-buffer", "--ipv4", "--ipv6", "--http1.0", "--http1.1", "--http2");
    private static final String BARE_SHORT_CHARS = "sSiIvfgGkN460";
    private static final Set<String> VALUED_FLAGS = Set.of(
            "-m", "--max-time", "--connect-timeout", "-H", "--header", "-X", "--request", "-w", "--write-out", "-d",
            "--data", "--data-raw", "--data-binary", "--data-urlencode", "--json", "-A", "--user-agent", "-e",
            "--referer", "-u", "--user", "-F", "--form");
    private static final String SHORT_VALUED_CHARS = "mHXwdAeuF";

    @Getter
    private static class OptionValue {

        private final String flag; // 归一化后的选项名
        private final String value; // 提取到的选项值
        private final int nextIndex; // 消费选项后在参数列表中的最新索引
        private final String error; // 缺少参数值时的错误提示

        private OptionValue(String flag, String value, int nextIndex, String error) {
            this.flag = flag;
            this.value = value;
            this.nextIndex = nextIndex;
            this.error = error;
        }
    }

    @Getter
    private static class OptionStep {

        private final int nextIndex; // 处理完当前选项后的最新索引
        private final String error; // 校验拒绝原因（合法时为 null）

        private OptionStep(int nextIndex, String error) {
            this.nextIndex = nextIndex;
            this.error = error;
        }
    }

    private CurlCommandPolicy() {
    }

    /**
     * 静态校验 curl 命令（无工作区上下文时用于只读判定与单元测试）
     */
    static String validate(List<String> tokens) {
        return validate(tokens, null, null);
    }

    /**
     * 完整校验 curl 命令（含本机回环地址、受保护控制端口、工作区与临时目录路径边界校验）
     */
    static String validate(List<String> tokens, Path workdir, PathValidator paths) {
        boolean sawUrl = false;
        boolean afterDoubleDash = false;
        Set<Integer> protectedPorts = OsSandbox.protectedLocalPorts();

        // 逐个检查参数：-- 之前以 '-' 开头的按白名单选项校验，其余全按目标 URL 走本机回环校验
        for (int i = 1; i < tokens.size(); i++) {
            String token = tokens.get(i);
            if (!afterDoubleDash && "--".equals(token)) {
                afterDoubleDash = true;
                continue;
            }
            OptionStep step = !afterDoubleDash && token.startsWith("-")
                    ? validateOption(token, tokens, i, workdir, paths)
                    : new OptionStep(i, CurlTargetValidator.validateLoopbackUrl(token, protectedPorts));
            if (step.getError() != null) return step.getError();
            if (afterDoubleDash || !token.startsWith("-")) sawUrl = true;
            i = step.getNextIndex();
        }
        return sawUrl ? null : "缺少 URL";
    }

    /**
     * 判断 curl 命令是否只读：不带请求体写操作、不发非 GET/HEAD 方法、且不向文件写入输出/Cookie/响应头
     */
    static boolean isReadOnly(List<String> tokens) {
        for (int i = 1; i < tokens.size(); i++) {
            String token = tokens.get(i);
            if ("--".equals(token)) return true;
            int next = advanceReadOnlyOption(token, tokens, i);
            if (next < 0) return false;
            i = next;
        }
        return true;
    }

    // 检查单个 curl 选项是否破坏只读性，返回消费后的最新索引；若存在写入或非 GET/HEAD 请求返回 -1
    private static int advanceReadOnlyOption(String token, List<String> tokens, int index) {
        // -o 只有丢到空设备才算只读；-c / -D 只有写到 stdout(-) 或空设备才算只读
        if (isOutputOption(token)) {
            OptionValue opt = readOptionValue(token, tokens, index, "-o", "--output");
            return opt.getError() == null && CurlTargetValidator.isNullDevice(opt.getValue()) ? opt.getNextIndex() : -1;
        }
        if (isCookieJarOption(token) || isDumpHeaderOption(token)) {
            String shortFlag = isCookieJarOption(token) ? "-c" : "-D";
            String longFlag = isCookieJarOption(token) ? "--cookie-jar" : "--dump-header";
            OptionValue opt = readOptionValue(token, tokens, index, shortFlag, longFlag);
            return opt.getError() == null && CurlTargetValidator.isStdoutOrNull(opt.getValue())
                    ? opt.getNextIndex() : -1;
        }

        // 带请求体参数或显式指定 POST/PUT/DELETE 等非 GET/HEAD 方法一律不算只读
        if (isMutatingDataFlag(token)) return -1;
        if (isRequestMethodOption(token)) {
            OptionValue opt = readOptionValue(token, tokens, index, "-X", "--request");
            String method = opt.getValue() == null ? "" : opt.getValue().toUpperCase(Locale.ROOT);
            return "GET".equals(method) || "HEAD".equals(method) ? opt.getNextIndex() : -1;
        }
        return index;
    }

    /**
     * 校验路径是否为系统临时目录下的非敏感普通文件（同时供命令重定向与路径守卫复用）
     */
    static boolean isSafeTempFile(String rawValue) {
        return CurlCommandPathRules.isSafeTempFile(rawValue);
    }

    // 校验单个 curl 选项是否在白名单内，并把涉及文件读写的选项值转交给 CurlCommandPathRules 检查
    private static OptionStep validateOption(String token, List<String> tokens, int index, Path workdir,
                                             PathValidator paths) {
        if (isBareFlag(token)) {
            return new OptionStep(index, null);
        }

        // 文件输出与 Cookie 读写选项（-o / -c / -D / -b）分别走对应的本地路径边界规则
        if (isOutputOption(token)) {
            OptionValue opt = readOptionValue(token, tokens, index, "-o", "--output");
            if (opt.getError() != null) {
                return new OptionStep(index, opt.getError());
            }
            return new OptionStep(opt.getNextIndex(),
                    CurlCommandPathRules.validateOutputArtifactPath(opt.getFlag(), opt.getValue(), workdir, paths));
        }
        if (isCookieJarOption(token) || isDumpHeaderOption(token)) {
            String shortFlag = isCookieJarOption(token) ? "-c" : "-D";
            String longFlag = isCookieJarOption(token) ? "--cookie-jar" : "--dump-header";
            OptionValue opt = readOptionValue(token, tokens, index, shortFlag, longFlag);
            if (opt.getError() != null) {
                return new OptionStep(index, opt.getError());
            }
            return new OptionStep(opt.getNextIndex(),
                    CurlCommandPathRules.validateWritableArtifactPath(opt.getFlag(), opt.getValue(), workdir, paths));
        }
        if (isCookieOption(token)) {
            OptionValue opt = readOptionValue(token, tokens, index, "-b", "--cookie");
            if (opt.getError() != null) {
                return new OptionStep(index, opt.getError());
            }
            return new OptionStep(opt.getNextIndex(),
                    CurlCommandPathRules.validateCookieSource(opt.getFlag(), opt.getValue(), workdir, paths));
        }

        // 其余常规带值选项走白名单匹配，不在白名单（如 -L 重定向、-x 代理、-T 上传）直接拒绝
        OptionValue valued = tryReadValuedOption(token, tokens, index);
        if (valued == null) {
            return new OptionStep(index, "不支持选项 " + token + "（只开放访问本机服务所需的常用选项，不能读写任意本地文件、跟随重定向或使用代理）");
        }
        if (valued.getError() != null) return new OptionStep(index, valued.getError());
        return new OptionStep(valued.getNextIndex(),
                CurlCommandPathRules.validateValuedOptionPayload(
                        valued.getFlag(), valued.getValue(), workdir, paths));
    }

    // 判断是否为无值开关（支持 -sS / -fsSL 这类多短选项合并写法，逐字符核对白名单）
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
        return "-d".equals(token) || token.startsWith("-d") || "--json".equals(token) || token.startsWith("--json=")
                || token.startsWith("--data") || "-F".equals(token) || token.startsWith("-F")
                || "--form".equals(token) || token.startsWith("--form=");
    }

    // 读取指定短/长选项的参数值，兼容 "-o file"、"--output=file"、"-ofile" 三种写法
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

    // 尝试按白名单解析通用带值选项（如 -H/-d/-X/-F），支持分离值、--flag=val 和短选项紧贴值
    private static OptionValue tryReadValuedOption(String token, List<String> tokens, int index) {
        if (VALUED_FLAGS.contains(token)) {
            if (index + 1 >= tokens.size()) {
                return new OptionValue(token, null, index, token + " 缺少参数值");
            }
            return new OptionValue(token, tokens.get(index + 1), index + 1, null);
        }

        // 长选项带等号或短选项紧贴参数值时，核对选项名是否在白名单里
        if (token.startsWith("--")) {
            int eq = token.indexOf('=');
            String name = eq > 2 ? token.substring(0, eq) : "";
            return VALUED_FLAGS.contains(name) ? new OptionValue(name, token.substring(eq + 1), index, null) : null;
        }
        if (token.startsWith("-") && token.length() > 2 && SHORT_VALUED_CHARS.indexOf(token.charAt(1)) >= 0) {
            return new OptionValue(token.substring(0, 2), token.substring(2), index, null);
        }
        return null;
    }
}
