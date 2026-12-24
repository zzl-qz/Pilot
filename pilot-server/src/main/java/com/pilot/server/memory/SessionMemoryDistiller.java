package com.pilot.server.memory;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;

import org.springframework.stereotype.Service;

import com.pilot.core.loop.ContextCompactor;
import com.pilot.core.message.Message;
import com.pilot.core.message.ToolCall;
import com.pilot.core.message.ToolNames;
import com.pilot.core.quality.VerificationCheck;
import com.pilot.core.tool.ToolResults;
import com.pilot.core.util.SecretScrubber;
import com.pilot.core.util.Texts;
import com.pilot.core.verify.VerifyCoordinator;
import com.pilot.kit.util.Checks;

import lombok.Getter;

/**
 * 会话结束记忆自动提炼器：在运行收口后确定性提取三类高价值长期记忆（避坑记录、用户显式决策、验证通过的仓库发现）
 * 并写入 {@link MemoryIndexStore}，同时驱动 {@link WorkflowSkillSynthesizer} 检测跨会话重复流程并自动沉淀技能。
 */
@Service
public class SessionMemoryDistiller {

    private static final int MAX_PITFALLS_PER_RUN = 3; // 单次会话最多提炼的避坑条数
    private static final int MAX_TAGS = 8; // 单条记忆最多附带的检索标签数

    private static final Pattern NON_ZERO_EXIT_CODE = Pattern.compile("(?m)^退出码:\\s*(?!-?0\\b)-?\\d+"); // 非零退出码头部匹配
    private static final Pattern ZERO_EXIT_CODE = Pattern.compile("(?m)^退出码:\\h*0(?:\\h|$)"); // 零退出码头部匹配
    private static final Pattern UNFINISHED = Pattern.compile("(?m)^状态:\\h*(?!COMPLETED\\b)[A-Z_]+"); // 未完成命令状态匹配
    private static final Pattern TEMPORARY = Pattern.compile("(?i)EADDRINUSE|address already in use|端口.{0,12}(?:占用|冲突)"
        + "|command not found|不是内部或外部命令|CommandNotFoundException|连接超时|ECONNREFUSED|ETIMEDOUT"); // 临时环境故障过滤
    private static final Pattern EXPLICIT_DECISION = Pattern.compile("(?i)必须|务必|禁止|不得|只允许|不要|统一使用|改用|改为|更正|纠正"
        + "|项目约定|仓库约定|以后|始终|请记住|\\b(?:must|never|always|do not|instead|remember)\\b"); // 用户显式纠偏与约束信号
    private static final Pattern ONE_OFF = Pattern.compile(
        "(?i)本轮|本次|仅这次|这次|暂时|临时|今天|[？?]$|\\b(?:this time|for now|temporarily|today)\\b"); // 一次性诉求过滤
    private static final Set<String> READ_ONLY_TOOLS = Set.of(ToolNames.READ_FILE, ToolNames.LIST_DIR,
        ToolNames.GLOB_FILES, ToolNames.SEARCH_TEXT, ToolNames.READ_SYMBOL, ToolNames.IMPACT_RADIUS,
        ToolNames.READ_TOOL_OUTPUT, ToolNames.USE_SKILL, ToolNames.SEARCH_HISTORY, ToolNames.SEARCH_MEMORY,
        ToolNames.UPDATE_PLAN, ToolNames.CLASSIFY_REQUEST);

    public record DistillationResult(int savedMemories, Optional<Path> synthesizedSkillPath) {
    }

    @Getter
    private static class PendingFailure {
        private final String target; // 失败命令归一化标识与工作目录
        private final String summary; // 失败调用摘要
        private final String fixStep; // 已记录的修复动作描述

        PendingFailure(String target, String summary, String fixStep) {
            this.target = target;
            this.summary = summary;
            this.fixStep = fixStep;
        }

        PendingFailure withFix(String step) {
            return new PendingFailure(target, summary, step);
        }
    }

    private final MemoryIndexStore indexStore; // 持久化记忆索引仓库
    private final WorkflowSkillSynthesizer skillSynthesizer; // 重复流程自动技能沉淀器

    public SessionMemoryDistiller(MemoryIndexStore indexStore, WorkflowSkillSynthesizer skillSynthesizer) {
        this.indexStore = Checks.isNotNull(indexStore, "MemoryIndexStore 不能为空");
        this.skillSynthesizer = Checks.isNotNull(skillSynthesizer, "WorkflowSkillSynthesizer 不能为空");
    }

    /** 提炼本轮会话的避坑记录、用户决策与验证发现，并触发跨会话重复流程检测。 */
    public DistillationResult distill(Path workspace, String sessionId, String goal, List<Message> conversation,
        List<String> changedFiles, List<String> checks) {
        if (workspace == null || conversation == null || conversation.size() < 2) {
            return new DistillationResult(0, Optional.empty());
        }

        // 1. 截取标题、标签和命令样例前统一脱敏，避免截断后的凭据片段无法识别
        String safeGoal = SecretScrubber.scrub(goal);
        List<String> safeFiles = changedFiles == null ? null : changedFiles.stream().map(SecretScrubber::scrub).toList();
        List<String> safeChecks = checks == null ? null : checks.stream().map(SecretScrubber::scrub).toList();
        int saved = 0;

        // 2. 提炼经真实修复并复测通过的避坑记录
        List<String> pitfalls = extractPitfalls(conversation);
        for (String pitfall : pitfalls) {
            indexStore.upsertMemory(workspace, sessionId, MemoryIndexStore.TYPE_PITFALL,
                "避坑记录：" + Texts.oneLine(pitfall, 60), pitfall, buildTags(safeGoal, safeFiles, "pitfall"));
            saved++;
        }

        // 3. 提炼用户最后一次明确纠偏或长期约定
        Optional<String> decision = latestUserDecision(conversation);
        if (decision.isPresent()) {
            indexStore.upsertMemory(workspace, sessionId, MemoryIndexStore.TYPE_DECISION,
                "关键决策：" + Texts.oneLine(safeGoal.isBlank() ? decision.get() : safeGoal, 60), decision.get(),
                buildTags(safeGoal, safeFiles, "decision"));
            saved++;
        }

        // 4. 仅在存在真实通过验证记录时沉淀仓库发现
        Optional<String> finding = extractFinding(safeFiles, safeChecks);
        if (finding.isPresent()) {
            indexStore.upsertMemory(workspace, sessionId, MemoryIndexStore.TYPE_FINDING,
                "仓库发现：" + Texts.oneLine(safeGoal.isBlank() ? finding.get() : safeGoal, 60), finding.get(),
                buildTags(safeGoal, safeFiles, "finding"));
            saved++;
        }

        // 5. 统计跨会话重复流程并在达到阈值后自动生成/更新技能
        Optional<Path> skill =
            skillSynthesizer.observeAndSynthesize(workspace, sessionId, safeGoal, conversation, pitfalls);
        return new DistillationResult(saved, skill);
    }

    /** 只有能串起失败、修复和复验通过三步，才把这次经历记为踩坑记录。 */
    private static List<String> extractPitfalls(List<Message> conversation) {
        Map<String, ToolCall> callsById = new LinkedHashMap<>();
        List<String> pitfalls = new ArrayList<>();
        PendingFailure pending = null;

        for (Message msg : conversation) {
            // 文本协议每轮都会从 text_call_1 重新编号，结果只与前序调用配对
            if ("assistant".equals(msg.role())) {
                recordAssistantCalls(msg, callsById);
                continue;
            }
            if (!"tool".equals(msg.role())) continue;
            ToolCall call = callsById.remove(msg.toolCallId());
            if (call == null) continue;
            String toolName = call.name();
            String body = msg.content() == null ? "" : msg.content();
            // 用户拒绝或跳过的操作没有实际执行，不能把它当作待修复的问题。
            if (ToolResults.isDenied(body) || ToolResults.isSkipped(body)) continue;
            String command = ToolNames.RUN_COMMAND.equals(toolName) && call.args() != null
                && call.args().get("command") instanceof String text ? text : "";
            // 同一条命令换个目录可能检查的是另一个项目，后面核对复验结果时要一起比。
            String target = command.isBlank() ? ""
                : VerificationCheck.commandKey(command) + "\n" + call.args().getOrDefault("workdir", ".");

            if (isToolFailure(toolName, body)) {
                pending = recordToolFailure(call, target, body);
                continue;
            }
            // 读文件只能帮助定位，先等到实际修复动作，再找后面的复验结果。
            if (pending == null || READ_ONLY_TOOLS.contains(toolName)) continue;
            if (isFixTool(toolName)) {
                pending = pending.withFix(describeCall(call));
                continue;
            }
            if (command.isBlank() || pending.getFixStep() == null
                || (!pending.getTarget().isEmpty() && !pending.getTarget().equals(target))) {
                continue;
            }
            // 命令刚启动、还没跑完或在内层环境出错时，外层返回成功也不算修好了。
            String header = commandHeader(body);
            if (!ZERO_EXIT_CODE.matcher(header).find() || UNFINISHED.matcher(header).find()
                || ToolResults.isNestedSandboxFailure(body) || body.contains("这次不把结果算作验证")) {
                continue;
            }
            VerificationCheck.Kind kind = VerificationCheck.classifyCommand(command);
            if (!isQualifyingRecovery(kind, command, body)) continue;
            pitfalls.add(
                pending.getSummary() + " → 经 " + pending.getFixStep() + " 修复并通过 " + describeCall(call) + " 恢复成功");
            pending = null;
            if (pitfalls.size() >= MAX_PITFALLS_PER_RUN) break;
        }
        return List.copyOf(pitfalls);
    }

    private static void recordAssistantCalls(Message msg, Map<String, ToolCall> callsById) {
        for (ToolCall call : msg.toolCalls()) {
            callsById.put(call.callId(), call);
        }
    }

    /** 临时故障和结果未知的命令先放过，不能把它们当成项目本身的问题。 */
    private static PendingFailure recordToolFailure(ToolCall call, String target, String body) {
        if (TEMPORARY.matcher(body).find() || ToolResults.isResultUnknown(body)
            || ToolResults.isNestedSandboxFailure(body)) {
            return null;
        }
        String detail = Texts.oneLine(SecretScrubber.scrub(body), 140);
        return new PendingFailure(target, describeCall(call) + " 失败（" + detail + "）", null);
    }

    private static boolean isQualifyingRecovery(VerificationCheck.Kind kind, String command, String body) {
        if (!kind.qualifies()) return false;
        return kind != VerificationCheck.Kind.TEST
            || VerificationCheck.passingKind(VerifyCoordinator.testCheck(command, 0, body)).qualifies();
    }

    /** 只读工具失败不记作待修复问题，命令还要单独看退出码。 */
    private static boolean isToolFailure(String toolName, String body) {
        if (toolName == null || READ_ONLY_TOOLS.contains(toolName)) {
            return false;
        }
        if (ToolNames.RUN_COMMAND.equals(toolName)) {
            return ToolResults.isError(body) || NON_ZERO_EXIT_CODE.matcher(commandHeader(body)).find();
        }
        return ToolResults.isError(body);
    }

    /** 只在结果开头找退出状态，防止命令打印的示例文字干扰判断。 */
    private static String commandHeader(String body) {
        String normalized = body.replace("\r\n", "\n").replace('\r', '\n');
        int outputIdx = normalized.indexOf("\n输出:");
        int compactIdx = normalized.indexOf("\n输出（");
        if (compactIdx >= 0 && (outputIdx < 0 || compactIdx < outputIdx)) {
            outputIdx = compactIdx;
        }
        return outputIdx >= 0 ? normalized.substring(0, outputIdx) : normalized;
    }

    private static boolean isFixTool(String toolName) {
        return ToolNames.FILE_EDITS.contains(toolName) || ToolNames.PREPARE_RUNTIME.equals(toolName);
    }

    /** 同一目标仅保留用户最后一次明确纠偏或约束，过滤模型猜测、召回回声与临时问题。 */
    private static Optional<String> latestUserDecision(List<Message> conversation) {
        String latest = null;
        boolean hasGoal = false;
        for (Message message : conversation) {
            if (!message.isRealUserTurn()) {
                continue;
            }
            String text = message.content().strip();
            if (text.isBlank() || text.startsWith("## 仓库现状")) {
                continue;
            }
            // 第一条是这次要做的事，后续用户主动补充的要求才可能是纠偏。
            boolean followup = hasGoal;
            hasGoal = true;
            if (!followup || text.contains(ContextCompactor.CONTINUATION_NOTICE) || text.startsWith("[上下文交接摘要")
                || text.contains("<pilot_context_metadata>") || text.contains("## 任务前持久记忆召回")) {
                continue;
            }
            // 排除只对本次有效的要求，遇到多次纠正时以最后一次为准。
            if (EXPLICIT_DECISION.matcher(text).find() && !ONE_OFF.matcher(text).find()
                && !TEMPORARY.matcher(text).find()) {
                latest = "用户纠偏/约束：" + Texts.oneLine(SecretScrubber.scrub(text), 240);
            }
        }
        return Optional.ofNullable(latest);
    }

    /** 只提炼有检查记录的发现，附上相关文件方便回看。 */
    private static Optional<String> extractFinding(List<String> changedFiles, List<String> checks) {
        // 仅当存在真实通过的构建/测试验证记录时才沉淀仓库发现；过滤纯文件改动流水账，防止记忆库被低价值噪音撑满
        boolean hasChecks = checks != null && checks.stream().anyMatch(c -> c != null && !c.isBlank());
        if (!hasChecks) {
            return Optional.empty();
        }
        boolean hasFiles = changedFiles != null && !changedFiles.isEmpty();
        StringBuilder sb = new StringBuilder();
        if (hasFiles) {
            sb.append("涉及文件：").append(String.join(", ", changedFiles.stream().limit(8).toList())).append("；");
        }
        sb.append("验证记录：")
            .append(String.join(" | ", checks.stream().filter(c -> c != null && !c.isBlank()).limit(4).toList()));
        return Optional.of(sb.toString());
    }

    /** 留下能识别这一步的命令或路径，写进记忆前先遮掉敏感内容。 */
    private static String describeCall(ToolCall call) {
        if (call == null) {
            return "tool";
        }
        if (ToolNames.RUN_COMMAND.equals(call.name()) && call.args() != null && call.args().get("command") != null) {
            return "run_command(" + Texts.oneLine(SecretScrubber.scrub(String.valueOf(call.args().get("command"))), 60)
                + ")";
        }
        if (call.args() != null && call.args().get("path") != null) {
            return call.name() + "(" + SecretScrubber.scrub(String.valueOf(call.args().get("path"))) + ")";
        }
        return call.name();
    }

    private static List<String> buildTags(String goal, List<String> changedFiles, String kind) {
        LinkedHashSet<String> tags = new LinkedHashSet<>();
        tags.add(kind);
        addFileTags(changedFiles, tags);
        if (goal != null && !goal.isBlank()) tags.add(Texts.oneLine(goal, 30));
        return List.copyOf(tags);
    }

    /** 标签只保留文件名，两种系统的目录分隔符都要认。 */
    private static void addFileTags(List<String> changedFiles, LinkedHashSet<String> tags) {
        if (changedFiles == null) return;
        for (String file : changedFiles) {
            if (tags.size() >= MAX_TAGS) break;
            int slash = Math.max(file.lastIndexOf('/'), file.lastIndexOf('\\'));
            tags.add(slash >= 0 ? file.substring(slash + 1) : file);
        }
    }
}
