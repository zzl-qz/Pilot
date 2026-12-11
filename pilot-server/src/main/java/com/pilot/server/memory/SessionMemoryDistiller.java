package com.pilot.server.memory;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;

import org.springframework.stereotype.Service;

import com.pilot.core.message.Message;
import com.pilot.core.message.ToolCall;
import com.pilot.core.message.ToolNames;
import com.pilot.core.tool.ToolResults;
import com.pilot.core.util.SecretScrubber;
import com.pilot.core.util.Texts;

import lombok.extern.slf4j.Slf4j;

/**
 * 会话结束记忆自动提炼器：在运行收口后确定性提取三类高价值长期记忆并写入 {@link MemoryIndexStore}，
 * 同时驱动 {@link WorkflowSkillSynthesizer} 检测跨会话重复流程并自动生成/更新 {@code SKILL.md}。
 *
 * <ol>
 *   <li><b>踩过的坑（pitfall）</b>：本轮遇到工具/命令报错随后经修复并验证通过的错误模式与有效解法；</li>
 *   <li><b>关键决策（decision）</b>：任务目标下的架构/实现决策与用户中途纠偏约束；</li>
 *   <li><b>关键发现（finding）</b>：本轮验证通过的构建测试命令与核心变更模块摘要。</li>
 * </ol>
 */
@Service
@Slf4j
public class SessionMemoryDistiller {
    private static final Pattern NON_ZERO_EXIT_CODE = Pattern.compile("(?m)^退出码:\\s*(?!-?0\\b)-?\\d+");
    private static final Set<String> READ_ONLY_TOOLS =
        Set.of(ToolNames.READ_FILE, ToolNames.LIST_DIR, ToolNames.GLOB_FILES, ToolNames.SEARCH_TEXT,
            ToolNames.READ_SYMBOL, ToolNames.IMPACT_RADIUS, ToolNames.READ_TOOL_OUTPUT, ToolNames.USE_SKILL,
            ToolNames.SEARCH_HISTORY, ToolNames.SEARCH_MEMORY, ToolNames.UPDATE_PLAN, ToolNames.CLASSIFY_REQUEST);
    private static final Set<String> READ_ONLY_SHELL_VERBS = Set.of("ls", "dir", "pwd", "cat", "head", "tail", "less",
        "more", "echo", "printf", "grep", "rg", "find", "which", "where", "whoami", "id", "env", "printenv");
    private static final Set<String> READ_ONLY_GIT_SUBCOMMANDS =
        Set.of("status", "diff", "log", "show", "branch", "rev-parse");

    public record DistillationResult(int savedMemories, Optional<Path> synthesizedSkillPath) {
    }

    private record PendingFailure(String toolName, String summary, String fixStep) {
        PendingFailure withFix(String step) {
            return new PendingFailure(toolName, summary, step);
        }
    }

    private final MemoryIndexStore indexStore;
    private final WorkflowSkillSynthesizer skillSynthesizer;

    public SessionMemoryDistiller(MemoryIndexStore indexStore, WorkflowSkillSynthesizer skillSynthesizer) {
        this.indexStore = indexStore;
        this.skillSynthesizer = skillSynthesizer;
    }

    public DistillationResult distill(Path workspace, String sessionId, String goal, List<Message> conversation,
        List<String> changedFiles, List<String> checks) {
        if (workspace == null || conversation == null || conversation.size() < 2) {
            return new DistillationResult(0, Optional.empty());
        }
        int saved = 0;
        List<String> pitfalls = extractPitfalls(conversation);
        for (String pitfall : pitfalls) {
            indexStore.upsertMemory(workspace, sessionId, MemoryIndexStore.TYPE_PITFALL,
                "避坑记录：" + Texts.oneLine(pitfall, 60), pitfall, buildTags(goal, changedFiles, "pitfall"));
            saved++;
        }

        List<String> decisions = extractDecisions(goal, conversation, changedFiles);
        for (String decision : decisions) {
            indexStore.upsertMemory(workspace, sessionId, MemoryIndexStore.TYPE_DECISION,
                "关键决策：" + Texts.oneLine(goal == null || goal.isBlank() ? decision : goal, 60), decision,
                buildTags(goal, changedFiles, "decision"));
            saved++;
        }

        Optional<String> finding = extractFinding(goal, changedFiles, checks);
        if (finding.isPresent()) {
            indexStore.upsertMemory(workspace, sessionId, MemoryIndexStore.TYPE_FINDING,
                "仓库发现：" + Texts.oneLine(goal == null || goal.isBlank() ? finding.get() : goal, 60), finding.get(),
                buildTags(goal, changedFiles, "finding"));
            saved++;
        }

        Optional<Path> skill =
            skillSynthesizer.observeAndSynthesize(workspace, sessionId, goal, conversation, pitfalls);
        return new DistillationResult(saved, skill);
    }

    private static List<String> extractPitfalls(List<Message> conversation) {
        Map<String, ToolCall> callsById = indexToolCalls(conversation);
        List<String> pitfalls = new ArrayList<>();
        PendingFailure pending = null;
        for (Message msg : conversation) {
            if (!"tool".equals(msg.role())) {
                continue;
            }
            ToolCall call = callsById.get(msg.toolCallId());
            if (call == null) {
                continue;
            }
            String toolName = call.name();
            String body = msg.content() == null ? "" : msg.content();
            if (ToolResults.isDenied(body) || ToolResults.isSkipped(body)) {
                continue;
            }
            if (isToolFailure(toolName, body)) {
                String detail = Texts.oneLine(SecretScrubber.scrub(body), 140);
                pending = new PendingFailure(toolName, describeCall(call) + " 失败（" + detail + "）", null);
                continue;
            }
            if (pending == null || READ_ONLY_TOOLS.contains(toolName)) {
                continue;
            }
            if (isFixTool(toolName)) {
                pending = pending.withFix(describeCall(call));
                continue;
            }
            if (ToolNames.RUN_COMMAND.equals(toolName) && !isReadOnlyShellCommand(call) && pending.fixStep() != null) {
                pitfalls
                    .add(pending.summary() + " → 经 " + pending.fixStep() + " 修复并通过 " + describeCall(call) + " 恢复成功");
                pending = null;
                if (pitfalls.size() >= 3) {
                    break;
                }
            }
        }
        return List.copyOf(pitfalls);
    }

    private static Map<String, ToolCall> indexToolCalls(List<Message> conversation) {
        Map<String, ToolCall> callsById = new LinkedHashMap<>();
        for (Message msg : conversation) {
            if ("assistant".equals(msg.role()) && msg.toolCalls() != null) {
                for (ToolCall call : msg.toolCalls()) {
                    if (call.callId() != null) {
                        callsById.put(call.callId(), call);
                    }
                }
            }
        }
        return callsById;
    }

    private static boolean isToolFailure(String toolName, String body) {
        if (toolName == null || READ_ONLY_TOOLS.contains(toolName)) {
            return false;
        }
        if (ToolNames.RUN_COMMAND.equals(toolName)) {
            return ToolResults.isError(body) || NON_ZERO_EXIT_CODE.matcher(commandHeader(body)).find();
        }
        return ToolResults.isError(body);
    }

    private static String commandHeader(String body) {
        int outputIdx = body.indexOf("\n输出:\n");
        return outputIdx >= 0 ? body.substring(0, outputIdx) : body;
    }

    private static boolean isFixTool(String toolName) {
        return ToolNames.FILE_EDITS.contains(toolName) || ToolNames.PREPARE_RUNTIME.equals(toolName);
    }

    private static boolean isReadOnlyShellCommand(ToolCall call) {
        if (call.args() == null || call.args().get("command") == null) {
            return false;
        }
        String raw = String.valueOf(call.args().get("command")).strip();
        if (raw.isEmpty()) {
            return false;
        }
        String[] parts = raw.split("\\s+");
        String verb = parts[0].toLowerCase(Locale.ROOT);
        if (READ_ONLY_SHELL_VERBS.contains(verb)) {
            return true;
        }
        return "git".equals(verb) && parts.length >= 2
            && READ_ONLY_GIT_SUBCOMMANDS.contains(parts[1].toLowerCase(Locale.ROOT));
    }

    private static List<String> extractDecisions(String goal, List<Message> conversation, List<String> changedFiles) {
        List<String> out = new ArrayList<>();
        // 抽取用户中途纠偏（从第 2 条真实用户消息起视为纠偏或补充约束）
        int userTurns = 0;
        for (Message msg : conversation) {
            if ("user".equals(msg.role()) && !msg.isEphemeralRuntimeContext()
                && !msg.content().startsWith("<system-reminder>") && !msg.content().startsWith("[上下文交接摘要")) {
                userTurns++;
                if (userTurns >= 2 && msg.content().length() >= 8) {
                    out.add("用户纠偏/约束：" + Texts.oneLine(msg.content(), 240));
                    if (out.size() >= 2) {
                        break;
                    }
                }
            }
        }
        // 提取最终结论中带明确方案/改动背景的收口决策
        if (changedFiles != null && !changedFiles.isEmpty()) {
            String lastAssistant = "";
            for (int i = conversation.size() - 1; i >= 0; i--) {
                Message msg = conversation.get(i);
                if ("assistant".equals(msg.role()) && msg.content() != null && !msg.content().isBlank()) {
                    lastAssistant = msg.content();
                    break;
                }
            }
            if (!lastAssistant.isBlank()) {
                out.add("目标「" + Texts.oneLine(goal == null ? "" : goal, 80) + "」改动 "
                    + String.join(", ", changedFiles.stream().limit(6).toList()) + "；结论："
                    + Texts.oneLine(lastAssistant, 260));
            }
        }
        return List.copyOf(out);
    }

    private static Optional<String> extractFinding(String goal, List<String> changedFiles, List<String> checks) {
        boolean hasChecks = checks != null && !checks.isEmpty();
        boolean hasFiles = changedFiles != null && !changedFiles.isEmpty();
        if (!hasChecks && !hasFiles) {
            return Optional.empty();
        }
        StringBuilder sb = new StringBuilder();
        if (hasFiles) {
            sb.append("涉及文件：").append(String.join(", ", changedFiles.stream().limit(8).toList()));
        }
        if (hasChecks) {
            if (!sb.isEmpty()) {
                sb.append("；");
            }
            sb.append("验证记录：").append(String.join(" | ", checks.stream().limit(4).toList()));
        }
        return Optional.of(sb.toString());
    }

    private static String describeCall(ToolCall call) {
        if (call == null) {
            return "tool";
        }
        if (ToolNames.RUN_COMMAND.equals(call.name()) && call.args() != null && call.args().get("command") != null) {
            return "run_command(" + Texts.oneLine(String.valueOf(call.args().get("command")), 60) + ")";
        }
        if (call.args() != null && call.args().get("path") != null) {
            return call.name() + "(" + call.args().get("path") + ")";
        }
        return call.name();
    }

    private static List<String> buildTags(String goal, List<String> changedFiles, String kind) {
        LinkedHashSet<String> tags = new LinkedHashSet<>();
        tags.add(kind);
        if (changedFiles != null) {
            for (String file : changedFiles) {
                if (tags.size() >= 8) {
                    break;
                }
                int slash = file.lastIndexOf('/');
                tags.add(slash >= 0 ? file.substring(slash + 1) : file);
            }
        }
        if (goal != null && !goal.isBlank()) {
            tags.add(Texts.oneLine(goal, 30));
        }
        return List.copyOf(tags);
    }
}
