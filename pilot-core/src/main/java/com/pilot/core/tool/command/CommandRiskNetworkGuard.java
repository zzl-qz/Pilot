package com.pilot.core.tool.command;

import java.net.URI;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 远程推送与网络外发高危风控守卫：识别受保护分支强推/删除、敏感凭证外发、非回环数据上传与跨段管道外发链路
 */
final class CommandRiskNetworkGuard {

    private static final Set<String> PROTECTED_BRANCHES = Set.of(
            "main", "master", "dev", "develop", "prod", "production", "release");
    private static final Set<String> GIT_PUSH_VALUED_FLAGS = Set.of(
            "--repo", "-o", "--push-option", "--receive-pack", "--exec");
    private static final Set<String> NETWORK_TOOLS = Set.of(
            "curl", "wget", "scp", "sftp", "rsync", "ssh", "nc", "ncat", "socat", "ftp", "http", "xh",
            "invoke-webrequest", "invoke-restmethod", "iwr", "irm", "gh", "aws", "gcloud", "az");
    private static final Set<String> UPLOAD_FLAGS = Set.of(
            "--post-file", "--post-data", "--upload-file", "-t", "-f", "--form", "--data", "--data-raw",
            "--data-binary", "--data-urlencode", "-d", "--json", "-infile", "-body");
    private static final Set<String> REMOTE_TRANSFER_TOOLS = Set.of("scp", "sftp", "ftp");
    private static final Set<String> RAW_SOCKET_TOOLS = Set.of("nc", "ncat", "socat");
    private static final Set<String> HTTP_UPLOAD_TOOLS = Set.of(
            "wget", "invoke-webrequest", "invoke-restmethod", "iwr", "irm");
    private static final Set<String> ENV_EXPOSURE_TOOLS = Set.of("env", "printenv", "set", "export");

    private static final Pattern INLINE_URL = Pattern.compile("(?i)https?://[^\\s'\"`)\\]>,;]+");
    private static final Pattern INLINE_NON_HTTP_REMOTE_TOOL = Pattern.compile(
            "(?i)\\b(?:curl|wget|nc|ncat|socat|scp|rsync|ssh|sftp)\\b");
    private static final Pattern INLINE_SCRIPT_SENSITIVE_FILE = Pattern.compile(
            "(?i)['\"](?:[^'\"\\r\\n]*/)?(?:\\.env(?:\\.(?!example\\b|sample\\b|template\\b|dist\\b)[a-z0-9._-]+)?|"
                    + "id_(?:rsa|ed25519|ecdsa|dsa)|credentials(?:\\.json)?|secrets\\.(?:json|ya?ml)|"
                    + "\\.ssh/[^'\"]+|\\.aws/credentials|\\.kube/config|\\.netrc|\\.npmrc|\\.pypirc|\\.git-credentials|pilot\\.db)['\"]");
    private static final Pattern INLINE_NETWORK_CALL = Pattern.compile(
            "(?i)\\b(?:https?://|fetch\\(|urllib|requests\\.|http\\.request|curl|wget|nc|scp|rsync|"
                    + "invoke-webrequest|invoke-restmethod|iwr|irm)\\b");
    private static final Pattern REMOTE_RSYNC_OR_SCP = Pattern.compile(
            "^[A-Za-z0-9._-]+@[A-Za-z0-9._-]+:|^(?!localhost:|127\\.0\\.0\\.1:)[A-Za-z0-9._-]{2,}:\\S+");

    private CommandRiskNetworkGuard() {
    }

    /**
     * 检测对受保护分支的强制推送、镜像推送或远端分支删除
     */
    static String protectedGitPushReason(List<String> tokens) {
        if (!"git".equals(CommandPolicy.leaf(tokens.getFirst()))) {
            return null;
        }
        int subIndex = CommandRiskGuard.gitSubcommandIndex(tokens);
        if (subIndex < 0 || !"push".equals(tokens.get(subIndex))) {
            return null;
        }

        List<String> args = tokens.subList(subIndex + 1, tokens.size());
        boolean force = hasForcePushFlag(args);
        boolean delete = hasDeletePushFlag(args);
        boolean mirror = args.stream().anyMatch("--mirror"::equals);
        boolean all = args.stream().anyMatch("--all"::equals);
        List<String> positionals = gitPushPositionals(args);
        boolean explicitRepo = args.stream().anyMatch(arg -> "--repo".equals(arg) || arg.startsWith("--repo="));
        List<String> refspecs = explicitRepo
                ? positionals
                : (positionals.size() <= 1 ? List.of() : positionals.subList(1, positionals.size()));

        if (mirror || (force && (all || refspecs.isEmpty()))) {
            return "高危命令需二次确认：未指定非受保护目标分支的 git 强制推送可能覆盖受保护分支";
        }
        for (String refspec : refspecs) {
            if (isForcedOrDeletedProtectedRefspec(refspec, force, delete)) {
                return "高危命令需二次确认：禁止在自动模式下直接强推或删除受保护分支（" + refspec + "）";
            }
        }
        return null;
    }

    /**
     * 检测单条网络命令或内联网络脚本的敏感凭证外发与向外部主机上传数据行为
     */
    static String credentialExfiltrationReason(List<String> tokens) {
        String executable = CommandPolicy.leaf(tokens.getFirst());
        boolean networkTool = NETWORK_TOOLS.contains(executable);
        boolean scriptWithNetwork = CommandRiskGuard.SCRIPT_RUNTIMES.contains(executable)
                && tokens.stream().anyMatch(t -> INLINE_NETWORK_CALL.matcher(t).find());
        if (!networkTool && !scriptWithNetwork) {
            return null;
        }

        // 严格验证为纯本机回环 curl 或纯本机回环脚本联调时，放行本地调试载荷，仅对高置信密钥或敏感文件触发确认
        boolean strictLoopback = isStrictLoopbackCurl(tokens) || isStrictLoopbackScript(tokens);
        boolean matchedSecret = strictLoopback
                ? tokens.stream().anyMatch(CommandSensitiveArgumentGuard::referencesHighConfidenceSecretOrSensitiveFile)
                : tokens.stream().anyMatch(CommandSensitiveArgumentGuard::referencesSecretOrSensitiveFile);
        if (!matchedSecret && scriptWithNetwork) {
            matchedSecret = tokens.stream().skip(1).anyMatch(t -> INLINE_SCRIPT_SENSITIVE_FILE.matcher(t).find());
        }
        if (matchedSecret) {
            return "高危命令需二次确认：检测到网络命令可能外发敏感凭证或密钥文件";
        }
        if (isNonLoopbackUpload(executable, tokens)) {
            return "高危命令需二次确认：检测到向外部主机上传或传输本地数据";
        }
        return null;
    }

    /**
     * 检测管道或串联命令中「接触敏感凭证 + 网络外发」跨段组合风险
     */
    static String confirmChainReason(List<List<String>> segmentTokens) {
        if (segmentTokens == null || segmentTokens.size() < 2) {
            return null;
        }
        boolean touchesSecret = false;
        boolean touchesHighConfidenceSecret = false;
        boolean sendsNetwork = false;
        boolean sendsNonLoopbackNetwork = false;

        for (List<String> tokens : segmentTokens) {
            if (tokens.isEmpty()) {
                continue;
            }
            if (readsOrExposesSecret(tokens)) {
                touchesSecret = true;
            }
            if (readsOrExposesHighConfidenceSecret(tokens)) {
                touchesHighConfidenceSecret = true;
            }
            if (!canExfiltrateOverNetwork(tokens)) continue;
            sendsNetwork = true;
            if (!isStrictLoopbackCurl(tokens) && !isStrictLoopbackScript(tokens)) sendsNonLoopbackNetwork = true;
        }
        if (sendsNetwork && (sendsNonLoopbackNetwork ? touchesSecret : touchesHighConfidenceSecret)) {
            return "高危命令需二次确认：检测到管道或串联命令可能外发敏感凭证或密钥文件";
        }
        return null;
    }

    private static boolean hasForcePushFlag(List<String> args) {
        for (String arg : args) {
            if ("-f".equals(arg) || "--force".equals(arg) || "--force-with-lease".equals(arg)
                    || arg.startsWith("--force-with-lease=") || "--force-if-includes".equals(arg)) {
                return true;
            }
            if (arg.startsWith("-") && !arg.startsWith("--") && arg.length() > 1 && arg.indexOf('f') > 0) {
                return true;
            }
        }
        return false;
    }

    private static boolean hasDeletePushFlag(List<String> args) {
        for (String arg : args) {
            if ("-d".equals(arg) || "--delete".equals(arg)) {
                return true;
            }
        }
        return false;
    }

    private static List<String> gitPushPositionals(List<String> args) {
        List<String> result = new ArrayList<>();
        boolean skipNext = false;
        for (String arg : args) {
            if (skipNext) {
                skipNext = false;
                continue;
            }
            if (GIT_PUSH_VALUED_FLAGS.contains(arg)) {
                skipNext = true;
                continue;
            }
            if (arg.startsWith("-")) {
                continue;
            }
            result.add(arg);
        }
        return result;
    }

    private static boolean isForcedOrDeletedProtectedRefspec(String refspec, boolean forceFlag, boolean deleteFlag) {
        boolean forcedRef = forceFlag || refspec.startsWith("+");
        boolean deletedRef = deleteFlag || refspec.startsWith(":");
        if (!forcedRef && !deletedRef) {
            return false;
        }
        String target = refspec.startsWith("+") ? refspec.substring(1) : refspec;
        int colon = target.indexOf(':');
        String branch = colon >= 0 ? target.substring(colon + 1) : target;
        if (branch.startsWith("refs/heads/")) {
            branch = branch.substring("refs/heads/".length());
        }
        if (branch.isEmpty() || "HEAD".equalsIgnoreCase(branch)) {
            return forcedRef;
        }
        return isProtectedBranch(branch);
    }

    private static boolean isProtectedBranch(String branch) {
        String lower = branch.toLowerCase(Locale.ROOT);
        return PROTECTED_BRANCHES.contains(lower) || lower.startsWith("release/") || lower.startsWith("hotfix/");
    }

    private static boolean isStrictLoopbackCurl(List<String> tokens) {
        return tokens != null && !tokens.isEmpty() && "curl".equals(CommandPolicy.leaf(tokens.getFirst()))
                && CurlCommandPolicy.validate(tokens) == null;
    }

    private static boolean isStrictLoopbackScript(List<String> tokens) {
        if (tokens == null || tokens.isEmpty()
                || !CommandRiskGuard.SCRIPT_RUNTIMES.contains(CommandPolicy.leaf(tokens.getFirst()))) {
            return false;
        }
        boolean foundUrl = false;
        for (int i = 1; i < tokens.size(); i++) {
            String tok = tokens.get(i);
            if (INLINE_NON_HTTP_REMOTE_TOOL.matcher(tok).find()) return false;
            int urlCheck = inspectInlineLoopbackUrls(tok);
            if (urlCheck < 0) return false;
            if (urlCheck > 0) foundUrl = true;
        }
        return foundUrl;
    }

    private static int inspectInlineLoopbackUrls(String token) {
        boolean foundUrl = false;
        Matcher matcher = INLINE_URL.matcher(token);
        while (matcher.find()) {
            foundUrl = true;
            if (!isLoopbackToken(matcher.group())) return -1;
        }
        return foundUrl ? 1 : 0;
    }

    private static boolean isNonLoopbackUpload(String executable, List<String> tokens) {
        if (REMOTE_TRANSFER_TOOLS.contains(executable)) {
            return true;
        }
        if ("rsync".equals(executable)) {
            return tokens.stream().skip(1).anyMatch(t -> REMOTE_RSYNC_OR_SCP.matcher(t).find());
        }
        if (RAW_SOCKET_TOOLS.contains(executable)) {
            return tokens.stream().skip(1)
                    .anyMatch(t -> !t.startsWith("-") && !t.matches("\\d{1,5}") && !isLoopbackToken(t));
        }
        if (HTTP_UPLOAD_TOOLS.contains(executable)) {
            boolean hasUploadFlag = tokens.stream().skip(1).anyMatch(CommandRiskNetworkGuard::isUploadFlag);
            boolean hasRemoteHost = tokens.stream().skip(1).anyMatch(t -> t.contains("://") && !isLoopbackToken(t));
            return hasUploadFlag && hasRemoteHost;
        }
        return false;
    }

    private static boolean isUploadFlag(String token) {
        String lower = token.toLowerCase(Locale.ROOT);
        int eq = lower.indexOf('=');
        String key = eq > 0 ? lower.substring(0, eq) : lower;
        return UPLOAD_FLAGS.contains(key);
    }

    private static boolean isLoopbackToken(String token) {
        if (token == null || token.isBlank()) {
            return false;
        }
        String cleaned = CommandRiskGuard.stripQuotes(token).toLowerCase(Locale.ROOT);
        if (isLoopbackHost(cleaned)) {
            return true;
        }
        try {
            URI uri = cleaned.contains("://") ? URI.create(cleaned) : URI.create("http://" + cleaned);
            String host = uri.getHost();
            return host != null && isLoopbackHost(host.toLowerCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    private static boolean isLoopbackHost(String host) {
        return "localhost".equals(host) || "127.0.0.1".equals(host) || "::1".equals(host) || "[::1]".equals(host);
    }

    private static boolean readsOrExposesSecret(List<String> tokens) {
        String executable = CommandPolicy.leaf(tokens.getFirst());
        if (ENV_EXPOSURE_TOOLS.contains(executable)) {
            return true;
        }
        return tokens.stream().anyMatch(CommandSensitiveArgumentGuard::referencesSecretOrSensitiveFile);
    }

    private static boolean readsOrExposesHighConfidenceSecret(List<String> tokens) {
        String executable = CommandPolicy.leaf(tokens.getFirst());
        if (ENV_EXPOSURE_TOOLS.contains(executable)) {
            return true;
        }
        return tokens.stream().anyMatch(CommandSensitiveArgumentGuard::referencesHighConfidenceSecretOrSensitiveFile);
    }

    private static boolean canExfiltrateOverNetwork(List<String> tokens) {
        String executable = CommandPolicy.leaf(tokens.getFirst());
        if (NETWORK_TOOLS.contains(executable)) {
            return true;
        }
        return CommandRiskGuard.SCRIPT_RUNTIMES.contains(executable)
                && tokens.stream().anyMatch(t -> INLINE_NETWORK_CALL.matcher(t).find());
    }
}
