package com.pilot.core.loop;

import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import com.pilot.core.message.ToolCall;
import com.pilot.core.message.ToolNames;
import com.pilot.core.tool.ToolResults;

import lombok.EqualsAndHashCode;
import lombok.Getter;

/**
 * 运行态外部阻塞识别与 OS 沙箱拒绝解析工具：剥离命令状态头，区分真实环境阻塞与普通测试失败，
 * 并提取 [SANDBOX_DENIED] 资源原因与换路短路文案。
 */
final class RuntimeGuidanceBlockerRules {

    private static final List<String> COMMAND_HEADER_PREFIXES =
        List.of("隔离：", "隔离:", "退出码：", "退出码:", "耗时：", "耗时:", "工作目录：", "工作目录:", "命令：", "命令:");
    private static final Pattern EXTERNAL_BLOCKER_TEXT = Pattern.compile(
        "(?i)(?:permission\\s+denied|operation\\s+not\\s+permitted|read-only\\s+file\\s+system|access\\s+is\\s+denied"
            + "|sandbox(?:[-\\s]+(?:denied|blocked|violation|rejected|error|failed)|_denied)"
            + "|seatbelt[-\\s]+(?:denied|blocked|violation|error|failed)"
            + "|sandbox-exec:[^\\n]*(?:denied|operation\\s+not\\s+permitted|not\\s+permitted|failed)"
            + "|\\b(?:eacces|eperm|erofs|econnrefused|enotfound|etimedout)\\b"
            + "|command\\s+not\\s+found|not\\s+recognized\\s+as\\s+an\\s+internal\\s+or\\s+external\\s+command"
            + "|executable\\s+file\\s+not\\s+found|connection\\s+refused|could\\s+not\\s+resolve\\s+host"
            + "|name\\s+or\\s+service\\s+not\\s+known|network\\s+is\\s+unreachable|certificate\\s+verify\\s+failed"
            + "|401\\s+unauthorized|403\\s+forbidden|权限拒绝|权限不足|用户拒绝|沙箱拒绝|沙箱限制|沙箱未能建立|严格沙箱模式"
            + "|只读文件系统|找不到命令|未安装|无网络|网络不可用|缺少凭据|缺少密钥)");
    private static final Pattern SANDBOX_DENIED_RESOURCE =
        Pattern.compile("\\[SANDBOX_DENIED\\]\\s+resource=([A-Za-z0-9._-]+)");
    private static final Pattern FRONTEND_CACHE_CMD = Pattern.compile(
        "(?i)(?:^|[\\s/\\\\\"'=:-])(?:tsc|typecheck|type-check|lint|eslint|biome|build|vite|vitest|jest)(?:$|[\\s/\\\\\"'=:-])");
    private static final Pattern NON_FRONTEND_BUILD_TOOL = Pattern.compile(
        "(?i)(?:^|[\\s/\\\\\"'=:-])(?:mvn|mvnw|gradle|gradlew|cargo|pip|pytest|poetry)(?:$|[\\s/\\\\\"'=:-])");
    private static final Pattern FRONTEND_CACHE_HEADER =
        Pattern.compile("(?i)(?:tsbuildinfo|node_modules[/\\\\]\\.(?:cache|tmp|vite|jest)|\\.eslintcache)");
    private static final String DEFAULT_FRONTEND_CACHE_HINT =
        "沙箱禁止写入外部缓存软链；请改用 --incremental false（如 ./node_modules/.bin/tsc --noEmit --incremental false）或将缓存/临时目录指向工作区内，不要重复原命令。";
    private static final String DEFAULT_GENERIC_HINT = "请改用替代参数或工作区内路径，切勿原样重试。";

    @Getter
    @EqualsAndHashCode
    static class CommandKey {

        private final String workdir; // 归一化工作目录
        private final String command; // 去除首尾空白的命令文本

        CommandKey(String workdir, String command) {
            this.workdir = workdir;
            this.command = command;
        }
    }

    @Getter
    static class DenialRecord {

        private final String resource; // 沙箱拒绝资源标签
        private final String rerouteHint; // 优先换路建议
        private final String suggestion; // 补充建议

        DenialRecord(String resource, String rerouteHint, String suggestion) {
            this.resource = resource;
            this.rerouteHint = rerouteHint;
            this.suggestion = suggestion;
        }
    }

    private RuntimeGuidanceBlockerRules() {
    }

    /** 判定单次工具执行是否遇到了真实的权限、沙箱、缺失环境或网络等外部阻塞 */
    static boolean isExternalBlocker(ToolExecutor.Outcome outcome) {
        if (outcome == null) {
            return false;
        }
        String raw = outcome.result() == null ? "" : outcome.result();
        if (outcome.status() == ToolExecutor.OutcomeStatus.DENIED || ToolResults.isDenied(raw)
            || ToolResults.isNestedSandboxFailure(raw)) {
            return true;
        }
        boolean failed = ToolResults.isError(raw) || outcome.status() == ToolExecutor.OutcomeStatus.PERMANENT_FAILURE
            || outcome.status() == ToolExecutor.OutcomeStatus.TRANSIENT_FAILURE;
        return failed && isExternalBlockerText(raw);
    }

    static boolean isExternalBlockerText(String text) {
        if (text == null || text.isBlank()) {
            return false;
        }
        String sanitized = stripCommandHeaderLines(text);
        return !sanitized.isBlank() && EXTERNAL_BLOCKER_TEXT.matcher(sanitized).find();
    }

    static CommandKey keyOf(ToolCall call) {
        if (call == null || !ToolNames.RUN_COMMAND.equals(call.name()) || call.args() == null) {
            return null;
        }
        Map<String, Object> args = call.args();
        if (Boolean.TRUE.equals(args.get("unsandboxed"))) {
            return null;
        }
        if (args.get("sandboxMode") instanceof String mode && !mode.isBlank()
            && !"sandboxed".equalsIgnoreCase(mode.strip())) {
            return null;
        }
        if (!(args.get("command") instanceof String rawCmd) || rawCmd.isBlank()) {
            return null;
        }
        return new CommandKey(normalizeWorkdir(args.get("workdir")), rawCmd.strip());
    }

    static DenialRecord extractDenial(String result, String command) {
        String header = trustedHeader(result);
        Matcher matcher = SANDBOX_DENIED_RESOURCE.matcher(header);
        if (!matcher.find()) {
            return null;
        }
        String resource = matcher.group(1);
        String rerouteHint = "";
        String suggestion = "";
        for (String line : header.lines().toList()) {
            String trimmed = line.strip();
            if (rerouteHint.isEmpty() && (trimmed.startsWith("提示：") || trimmed.startsWith("提示:"))) {
                rerouteHint = trimmed.substring(3).strip();
            } else if (suggestion.isEmpty() && (trimmed.startsWith("建议：") || trimmed.startsWith("建议:"))) {
                suggestion = trimmed.substring(3).strip();
            }
        }
        if (rerouteHint.isEmpty()) {
            rerouteHint = fallbackRerouteHint(resource, command, header);
        }
        return new DenialRecord(resource, rerouteHint, suggestion);
    }

    static String formatShortCircuit(String marker, CommandKey key, DenialRecord record) {
        StringBuilder out = new StringBuilder();
        out.append("ERROR: ").append(marker).append(" 该命令在本次运行中此前已因 [SANDBOX_DENIED] resource=")
            .append(record.getResource()).append(" 失败，已 0ms 短路拦截，未再次启动子进程。\n");
        out.append("[SANDBOX_DENIED] resource=").append(record.getResource()).append('\n');
        out.append("命令: ").append(key.getCommand()).append('\n');
        if (!key.getWorkdir().isEmpty()) {
            out.append("工作目录: ").append(key.getWorkdir()).append('\n');
        }
        out.append("换路建议：").append(record.getRerouteHint());
        if (!record.getSuggestion().isBlank() && !record.getSuggestion().equals(record.getRerouteHint())) {
            out.append("\n补充建议: ").append(record.getSuggestion());
        }
        return out.toString();
    }

    /** 剥离 Pilot 命令工具写入的结构化状态头，避免普通单测失败误触发外部阻塞 */
    private static String stripCommandHeaderLines(String text) {
        StringBuilder filtered = new StringBuilder(text.length());
        boolean inCommandOutput = false;
        int start = 0;
        while (start <= text.length()) {
            int nl = text.indexOf('\n', start);
            String line = nl < 0 ? text.substring(start) : text.substring(start, nl);
            String trimmed = line.strip();
            if (!inCommandOutput && ("输出:".equals(trimmed) || "输出：".equals(trimmed))) {
                inCommandOutput = true;
            }
            if (inCommandOutput || !isCommandHeaderLine(trimmed)) {
                if (!filtered.isEmpty()) {
                    filtered.append('\n');
                }
                filtered.append(line);
            }
            if (nl < 0) {
                break;
            }
            start = nl + 1;
        }
        return filtered.toString();
    }

    private static boolean isCommandHeaderLine(String trimmed) {
        if (trimmed.isEmpty()) {
            return false;
        }
        if ((trimmed.startsWith("隔离：") || trimmed.startsWith("隔离:"))
            && (trimmed.contains("命令未启动") || trimmed.contains("严格沙箱模式下拒绝"))) {
            return false;
        }
        for (String prefix : COMMAND_HEADER_PREFIXES) {
            if (trimmed.startsWith(prefix)) {
                return true;
            }
        }
        return false;
    }

    private static String normalizeWorkdir(Object rawWorkdir) {
        if (!(rawWorkdir instanceof String dir) || dir.isBlank()) {
            return "";
        }
        String normalized = dir.strip().replace('\\', '/');
        while (normalized.startsWith("./")) {
            normalized = normalized.substring(2);
        }
        while (normalized.endsWith("/") && normalized.length() > 1) {
            normalized = normalized.substring(0, normalized.length() - 1);
        }
        return ".".equals(normalized) ? "" : normalized;
    }

    private static String trustedHeader(String result) {
        if (result == null || result.isEmpty()) {
            return "";
        }
        int plainOut = result.indexOf("\n输出:\n");
        int sizedOut = result.indexOf("\n输出（");
        int cut = plainOut >= 0 && sizedOut >= 0 ? Math.min(plainOut, sizedOut) : Math.max(plainOut, sizedOut);
        return cut >= 0 ? result.substring(0, cut) : result;
    }

    private static String fallbackRerouteHint(String resource, String command, String header) {
        if ("host-cache".equals(resource) && (FRONTEND_CACHE_HEADER.matcher(header).find()
            || (!NON_FRONTEND_BUILD_TOOL.matcher(command).find() && FRONTEND_CACHE_CMD.matcher(command).find()))) {
            return DEFAULT_FRONTEND_CACHE_HINT;
        }
        return DEFAULT_GENERIC_HINT;
    }
}
