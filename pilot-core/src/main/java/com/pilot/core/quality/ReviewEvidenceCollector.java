package com.pilot.core.quality;

import com.pilot.core.message.Message;
import com.pilot.core.message.ToolCall;
import com.pilot.core.message.ToolNames;
import com.pilot.core.quality.IndependentCodeReviewer.CommandObservation;
import com.pilot.core.quality.IndependentCodeReviewer.ReviewEvidence;
import com.pilot.core.tool.ToolResults;
import com.pilot.core.tool.runtime.ToolOutputArchiveReference;
import com.pilot.core.util.SecretScrubber;
import com.pilot.core.util.Texts;
import com.pilot.kit.wire.Jsons;
import tools.jackson.databind.JsonNode;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 独立代码审查客观证据萃取器：
 * 确定性抽取用户原话约束、变更文件边界、验证命令摘要与实测命令输出，彻底隔离 assistant 正文与推理内容
 */
final class ReviewEvidenceCollector {

    private static final int MAX_USER_CONSTRAINTS = 6; // 保留用户约束的最大条数
    private static final int MAX_VERIFICATION_CHECKS = 8; // 保留验证命令摘要的最大条数
    private static final int MAX_COMMAND_OBSERVATIONS = 3; // 保留实测命令输出的最大条数
    private static final int MAX_OBSERVATION_OUTPUT_CHARS = 700; // 单条命令输出摘录上限
    private static final int MAX_OBSERVATION_HIGHLIGHT_CHARS = 300; // 关键诊断行高亮摘录上限
    private static final String HANDOFF_PREFIX = "[上下文交接摘要"; // 交接摘要消息前缀
    private static final String DROPPED_PREFIX = "[更早的 "; // 折叠历史消息前缀
    private static final String REPO_SNAPSHOT_PREFIX = "## 仓库现状"; // 自动注入的仓库快照前缀
    private static final String PRUNED_PREFIX = "[旧工具输出已清理"; // 已清理的旧工具输出前缀
    private static final String CACHED_NOOP_PREFIX = "与上次相同，未再执行"; // 缓存未重跑输出前缀
    private static final String METADATA_START = "<pilot_context_metadata>"; // 钉住的上下文元数据开始标记
    private static final String METADATA_END = "</pilot_context_metadata>"; // 钉住的上下文元数据结束标记
    private static final Pattern EXIT_CODE_LINE = Pattern.compile("(?m)^退出码:\\s*(-?\\d+)\\s*$"); // 工具输出退出码行
    private static final Pattern STATUS_LINE = Pattern.compile("(?m)^状态:\\s*([A-Z_]+)\\s*$"); // 工具输出状态行

    private ReviewEvidenceCollector() {
    }

    /**
     * 从运行历史、全量变更文件与检查摘要中确定性萃取客观证据
     */
    static ReviewEvidence collect(List<Message> messages, Set<String> changedFiles, List<String> checks) {
        List<String> constraints = extractUserConstraints(messages);
        Set<String> normalizedFiles = normalizePaths(changedFiles);
        List<String> qualifiedChecks = filterVerificationChecks(checks);
        List<CommandObservation> observations = extractCommandObservations(messages);
        return new ReviewEvidence(true, constraints, normalizedFiles, qualifiedChecks, observations);
    }

    static String normalizeLineKey(String text) {
        return text.replaceAll("\\s+", " ").strip();
    }

    private static List<String> extractUserConstraints(List<Message> messages) {
        if (messages == null || messages.isEmpty()) {
            return List.of();
        }
        LinkedHashMap<String, String> pinnedHardConstraints = new LinkedHashMap<>();
        LinkedHashMap<String, String> userTurns = new LinkedHashMap<>();
        for (Message message : messages) {
            if (message == null || !"user".equals(message.role())) {
                continue;
            }
            String content = message.content();
            if (content == null || content.isBlank()) {
                continue;
            }
            String trimmed = content.stripLeading();
            if (trimmed.startsWith(HANDOFF_PREFIX) || trimmed.startsWith(DROPPED_PREFIX)) {
                extractPinnedUserItems(content, pinnedHardConstraints, userTurns);
                continue;
            }
            if (message.isInternalUserMessage() || trimmed.startsWith(REPO_SNAPSHOT_PREFIX)) {
                continue;
            }
            addUserItem(content.strip(), userTurns);
        }

        LinkedHashMap<String, String> merged = new LinkedHashMap<>();
        for (Map.Entry<String, String> entry : pinnedHardConstraints.entrySet()) {
            if (merged.size() >= MAX_USER_CONSTRAINTS) {
                break;
            }
            merged.put(entry.getKey(), entry.getValue());
        }
        List<String> turns = new ArrayList<>(userTurns.values());
        int remaining = MAX_USER_CONSTRAINTS - merged.size();
        if (remaining > 0 && !turns.isEmpty()) {
            List<String> selectedTurns = turns.size() <= remaining ? turns : selectHeadAndTail(turns, remaining);
            for (String turn : selectedTurns) {
                addUserItem(turn, merged);
                if (merged.size() >= MAX_USER_CONSTRAINTS) {
                    break;
                }
            }
        }
        return List.copyOf(merged.values());
    }

    private static List<String> selectHeadAndTail(List<String> items, int max) {
        if (max <= 1) {
            return List.of(items.getLast());
        }
        List<String> bounded = new ArrayList<>(max);
        bounded.add(items.getFirst());
        bounded.addAll(items.subList(items.size() - (max - 1), items.size()));
        return bounded;
    }

    /**
     * 仅从锚定在交接消息末尾且位于行首的 `<pilot_context_metadata>` 提取程序钉住的用户原话/硬约束，绝不读取模型摘要正文
     */
    private static void extractPinnedUserItems(String content, LinkedHashMap<String, String> hardConstraints,
            LinkedHashMap<String, String> userTurns) {
        String trimmedEnd = content.stripTrailing();
        if (!trimmedEnd.endsWith(METADATA_END)) {
            return;
        }
        int end = trimmedEnd.length() - METADATA_END.length();
        int start = trimmedEnd.lastIndexOf(METADATA_START, end);
        if (start < 0 || (start > 0 && trimmedEnd.charAt(start - 1) != '\n')) {
            return;
        }
        try {
            JsonNode metadata = Jsons.readTree(trimmedEnd.substring(start + METADATA_START.length(), end));
            if (!metadata.isObject() || !metadata.path("user_requests").isArray()) {
                return;
            }
            collectPinnedArray(metadata.path("user_constraints"), hardConstraints);
            collectPinnedArray(metadata.path("user_requests"), userTurns);
        } catch (RuntimeException ignored) {
            // 元数据损坏或非真实元数据块时静默跳过，绝不回退读取摘要正文
        }
    }

    private static void collectPinnedArray(JsonNode node, LinkedHashMap<String, String> target) {
        if (!node.isArray()) {
            return;
        }
        for (JsonNode item : node) {
            String text = item.asString("").strip();
            if (!text.isEmpty() && !Message.isInternalUserText(text)
                    && !text.stripLeading().startsWith(REPO_SNAPSHOT_PREFIX)) {
                addUserItem(text, target);
            }
        }
    }

    private static void addUserItem(String text, LinkedHashMap<String, String> target) {
        String key = normalizeLineKey(text);
        if (!key.isEmpty()) {
            target.putIfAbsent(key, text);
        }
    }

    private static Set<String> normalizePaths(Set<String> paths) {
        if (paths == null || paths.isEmpty()) {
            return Set.of();
        }
        TreeSet<String> out = new TreeSet<>();
        for (String path : paths) {
            String normalized = ReviewDiffBudgeter.normalizePath(path);
            if (!normalized.isEmpty()) {
                out.add(normalized);
            }
        }
        return Set.copyOf(out);
    }

    /**
     * 按规范化命令键以最新结果覆盖同命令旧结果，消除失败修复重跑后的旧失败噪声，同时保留异命令真实失败
     */
    private static List<String> filterVerificationChecks(List<String> checks) {
        if (checks == null || checks.isEmpty()) {
            return List.of();
        }
        LinkedHashMap<String, String> latestByCmd = new LinkedHashMap<>();
        for (String raw : checks) {
            if (raw == null || raw.isBlank()) {
                continue;
            }
            String trimmed = raw.strip();
            int arrow = trimmed.lastIndexOf(" → ");
            String cmdPart = arrow > 0 ? trimmed.substring(0, arrow).strip() : trimmed;
            if (!VerificationCheck.classifyCommand(cmdPart).qualifies()) {
                continue;
            }
            String key = normalizeCommandKey(cmdPart);
            String clean = Texts.oneLine(SecretScrubber.scrub(trimmed), 220);
            latestByCmd.remove(key);
            latestByCmd.put(key, clean);
        }
        List<String> all = new ArrayList<>(latestByCmd.values());
        if (all.size() <= MAX_VERIFICATION_CHECKS) {
            return List.copyOf(all);
        }
        return List.copyOf(all.subList(all.size() - MAX_VERIFICATION_CHECKS, all.size()));
    }

    /**
     * 仅从绑定到真实 `run_command` / `command_status` 的 `tool` 结果提取实测输出，同命令保留最新一次结果
     */
    private static List<CommandObservation> extractCommandObservations(List<Message> messages) {
        if (messages == null || messages.isEmpty()) {
            return List.of();
        }
        Map<String, ToolCall> commandCalls = new HashMap<>();
        LinkedHashMap<String, CommandObservation> latestByCmd = new LinkedHashMap<>();
        for (Message message : messages) {
            if (message == null) {
                continue;
            }
            if (message.hasToolCalls()) {
                for (ToolCall call : message.toolCalls()) {
                    if (ToolNames.RUN_COMMAND.equals(call.name()) || ToolNames.COMMAND_STATUS.equals(call.name())) {
                        commandCalls.put(call.callId(), call);
                    }
                }
            }
            if (!"tool".equals(message.role())) {
                continue;
            }
            ToolCall call = commandCalls.get(message.toolCallId());
            if (call == null) {
                continue;
            }
            CommandObservation obs = parseCommandObservation(call, message.content());
            if (obs != null) {
                String key = normalizeCommandKey(obs.command());
                latestByCmd.remove(key);
                latestByCmd.put(key, obs);
            }
        }
        List<CommandObservation> collected = new ArrayList<>(latestByCmd.values());
        if (collected.size() <= MAX_COMMAND_OBSERVATIONS) {
            return List.copyOf(collected);
        }
        return List.copyOf(collected.subList(collected.size() - MAX_COMMAND_OBSERVATIONS, collected.size()));
    }

    private static CommandObservation parseCommandObservation(ToolCall call, String rawResult) {
        if (rawResult == null || rawResult.isBlank() || ToolResults.isSkipped(rawResult)
                || ToolResults.isDenied(rawResult) || rawResult.startsWith(PRUNED_PREFIX)
                || rawResult.startsWith(CACHED_NOOP_PREFIX)) {
            return null;
        }
        String normalized = ReviewDiffBudgeter.normalizeLineEndings(rawResult);
        int outputMarker = findOutputSectionStart(normalized);
        String header = outputMarker >= 0 ? normalized.substring(0, outputMarker) : normalized;
        String statusLine = extractStatus(header);
        if ("RUNNING".equals(statusLine) || "STOPPING".equals(statusLine)) {
            return null;
        }
        String command = extractCommandHeader(header);
        if (command.isEmpty() && ToolNames.RUN_COMMAND.equals(call.name()) && call.args() != null
                && call.args().get("command") instanceof String rawCmd) {
            command = Texts.oneLine(rawCmd, 200);
        }
        if (command.isEmpty() || !VerificationCheck.classifyCommand(command).qualifies()) {
            return null;
        }
        String status = resolveObjectiveStatus(rawResult, header, statusLine);
        String body = outputMarker >= 0 ? stripOutputHeaderLine(normalized.substring(outputMarker + 1))
                : ToolResults.isError(rawResult) ? normalized : "";
        String tail = body.isBlank() ? "" : buildOutputSnippet(SecretScrubber.scrub(stripInternalFooter(body)));
        return new CommandObservation(SecretScrubber.scrub(command), status, tail);
    }

    private static int findOutputSectionStart(String text) {
        int plain = text.indexOf("\n输出:\n");
        int compact = text.indexOf("\n输出（");
        if (plain >= 0 && compact >= 0) {
            return Math.min(plain, compact);
        }
        return Math.max(plain, compact);
    }

    private static String stripOutputHeaderLine(String section) {
        int nl = section.indexOf('\n');
        return nl >= 0 ? section.substring(nl + 1) : "";
    }

    private static String extractCommandHeader(String header) {
        for (String line : header.split("\n", -1)) {
            if (line.startsWith("命令: ")) {
                return Texts.oneLine(line.substring("命令: ".length()), 200);
            }
        }
        return "";
    }

    private static String extractStatus(String header) {
        Matcher matcher = STATUS_LINE.matcher(header);
        return matcher.find() ? matcher.group(1) : null;
    }

    private static String resolveObjectiveStatus(String rawResult, String header, String statusLine) {
        if (ToolResults.isChangeTrackingIncomplete(rawResult)) {
            return "CHANGE_TRACKING_INCOMPLETE";
        }
        if (rawResult.startsWith("ERROR: 命令超时")) {
            return "TIMED_OUT";
        }
        if (statusLine != null && !"COMPLETED".equals(statusLine) && !"FAILED".equals(statusLine)) {
            return statusLine;
        }
        Matcher exit = EXIT_CODE_LINE.matcher(header);
        if (exit.find()) {
            return "exit " + exit.group(1);
        }
        if (statusLine != null) {
            return statusLine;
        }
        return ToolResults.isError(rawResult) ? "ERROR" : "UNKNOWN";
    }

    /**
     * 仅从尾部剥离运行时附加的归档标记与 Shell 尾注，避免误截测试日志正文里碰巧出现的同类文本
     */
    private static String stripInternalFooter(String body) {
        String cleaned = body.stripTrailing();
        int shellIdx = cleaned.lastIndexOf("\nShell: ");
        if (shellIdx >= 0 && cleaned.indexOf('\n', shellIdx + 1) < 0) {
            cleaned = cleaned.substring(0, shellIdx).stripTrailing();
        }
        String trailingRef = ToolOutputArchiveReference.trailingReference(cleaned);
        if (trailingRef != null && cleaned.endsWith(trailingRef)) {
            cleaned = cleaned.substring(0, cleaned.length() - trailingRef.length()).stripTrailing();
        }
        if (cleaned.endsWith(ToolOutputArchiveReference.UNARCHIVED_MARKER)) {
            cleaned = cleaned.substring(0, cleaned.length() - ToolOutputArchiveReference.UNARCHIVED_MARKER.length())
                    .stripTrailing();
        }
        shellIdx = cleaned.lastIndexOf("\nShell: ");
        if (shellIdx >= 0 && cleaned.indexOf('\n', shellIdx + 1) < 0) {
            cleaned = cleaned.substring(0, shellIdx).stripTrailing();
        }
        return cleaned.strip();
    }

    private static String buildOutputSnippet(String body) {
        if (body.isBlank()) {
            return "";
        }
        if (body.length() <= MAX_OBSERVATION_OUTPUT_CHARS) {
            return body;
        }
        LinkedHashSet<String> highlights = new LinkedHashSet<>();
        int highlightChars = 0;
        for (String rawLine : body.split("\n", -1)) {
            String line = rawLine.strip();
            if (line.length() < 4 || !isVerificationHighlight(line)) {
                continue;
            }
            String clipped = Texts.oneLine(line, 160);
            if (highlights.contains(clipped)) {
                continue;
            }
            int add = clipped.length() + (highlights.isEmpty() ? 0 : 1);
            if (highlightChars + add > MAX_OBSERVATION_HIGHLIGHT_CHARS) {
                break;
            }
            highlights.add(clipped);
            highlightChars += add;
        }
        int tailBudget = Math.max(200, MAX_OBSERVATION_OUTPUT_CHARS - highlightChars - 20);
        String tail = tailSlice(body, tailBudget);
        if (highlights.isEmpty()) {
            return tail;
        }
        String highlightText = String.join("\n", highlights);
        return tail.contains(highlightText) ? tail : highlightText + "\n…\n" + tail;
    }

    private static boolean isVerificationHighlight(String line) {
        String lower = line.toLowerCase(Locale.ROOT);
        return line.contains("Tests run:") || line.contains("BUILD SUCCESS") || line.contains("BUILD FAILURE")
                || line.contains("<<< FAILURE") || line.contains("<<< ERROR") || line.startsWith("[ERROR]")
                || lower.startsWith("fail ") || lower.startsWith("pass ") || lower.contains("tests passed")
                || lower.contains("tests failed") || lower.contains("assertionfailederror")
                || lower.contains("assertionerror") || lower.contains("compilation error")
                || lower.contains("exception");
    }

    private static String tailSlice(String text, int maxChars) {
        if (text.length() <= maxChars) {
            return text;
        }
        int start = text.length() - maxChars;
        int newline = text.indexOf('\n', start);
        if (newline >= 0 && newline < start + maxChars / 3) {
            start = newline + 1;
        }
        if (start < text.length() && Character.isLowSurrogate(text.charAt(start))) {
            start++;
        }
        return "…" + text.substring(start).stripLeading();
    }

    private static String normalizeCommandKey(String raw) {
        return raw == null || raw.isBlank() ? ""
                : raw.replace('\\', '/').replaceAll("\\s+", " ").strip().toLowerCase(Locale.ROOT);
    }
}
