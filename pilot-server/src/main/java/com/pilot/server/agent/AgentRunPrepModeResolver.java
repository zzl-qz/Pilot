package com.pilot.server.agent;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;

import com.pilot.core.message.Message;
import com.pilot.core.message.ToolCall;
import com.pilot.core.message.ToolNames;
import com.pilot.core.tool.Tool;
import com.pilot.core.tool.ToolRegistry;
import com.pilot.core.tool.agent.EnableToolsTool;
import com.pilot.server.agent.AgentRunPrepPromptAssembler.PromptModes;
import com.pilot.server.agent.AgentRunPreparation.PreparationInput;
import com.pilot.server.run.BoostMode;
import com.pilot.server.run.BrowserMode;
import com.pilot.server.run.GoalMode;
import com.pilot.server.run.GrillMode;
import com.pilot.server.run.PipelineMode;
import com.pilot.server.run.PlanSlashMode;
import com.pilot.server.run.ReviewMode;
import com.pilot.server.run.SwarmMode;
import com.pilot.server.run.TeamworkMode;

import lombok.Getter;

/**
 * 运行前模式与延迟工具解析工具：解析斜杠指令优先级、推导本轮应预激活的延迟工具集合与前缀稳定提示工具集合。
 */
final class AgentRunPrepModeResolver {

    private static final String READ_ATTACHMENT_TOOL = "read_attachment"; // 附件读取延迟工具名
    private static final String PUBLISH_ARTIFACT_TOOL = "publish_artifact"; // 产物发布工具名
    private static final String SAVED_ATTACHMENT_HINT = "，可用 read_attachment 读取]"; // 落盘附件正文提示后缀

    private AgentRunPrepModeResolver() {
    }

    static ResolvedModes resolveModes(PreparationInput input, boolean sideSession, boolean requestedPlanMode,
        boolean requestedBoost) {
        String rawInput = input.unattended() ? input.automationGoal() : input.input();
        String modeSource = (rawInput != null && !rawInput.isBlank()) ? rawInput
            : (input.continuation() ? input.automationGoal() : null);
        ReviewMode review = ReviewMode.parse(rawInput);
        PlanSlashMode planSlash = PlanSlashMode.parse(rawInput);
        GrillMode grillMode = GrillMode.parse(rawInput, input.requestedSkill());
        BoostMode boostMode = BoostMode.parse(modeSource);
        BrowserMode browserMode = BrowserMode.parse(modeSource, input.requestedSkill());
        TeamworkMode teamworkMode = TeamworkMode.parse(modeSource);
        SwarmMode swarmMode = SwarmMode.parse(modeSource);
        PipelineMode pipelineMode = PipelineMode.parse(rawInput);
        GoalMode parsedGoal = GoalMode.parse(modeSource);

        // 侧边旁路问答（/btw）与 /grill-me 面试阶段强锁只读，绝不越权修改文件或阻塞主工作区写锁
        boolean planMode =
            (requestedPlanMode || planSlash.active() || sideSession || grillMode.active()) && !review.active();
        boolean boostActive = (requestedBoost || boostMode.active()) && !review.active() && !sideSession;
        boolean browserModeActive = browserMode.active() && !review.active() && !planMode;
        boolean egoBrowserModeActive = browserModeActive && browserMode.preferEgo();
        boolean teamworkModeActive = teamworkMode.active() && !review.active() && !planMode;
        boolean swarmModeActive = swarmMode.active() && !review.active() && !planMode;
        boolean pipelineModeActive = pipelineMode.active() && !review.active() && !planMode;
        boolean goalModeActive = parsedGoal.active() && !review.active() && !planMode;
        GoalMode goalMode = goalModeActive ? parsedGoal : new GoalMode(false, "");
        return new ResolvedModes(rawInput, review, planMode, boostActive, browserModeActive, egoBrowserModeActive,
            teamworkModeActive, swarmModeActive, pipelineModeActive, pipelineModeActive ? pipelineMode : null,
            goalModeActive, goalMode, grillMode.active());
    }

    static List<String> resolveModeDeferredTools(PreparationInput input, ResolvedModes modes) {
        boolean reviewActive = modes.getReview().active();
        boolean swarmOrTeamworkActive = modes.isTeamworkModeActive() || modes.isSwarmModeActive();
        List<String> base =
            reviewActive ? List.of() : inheritedDeferredTools(input.deferredToolSnapshot(), input.history());
        ArrayList<String> combined = new ArrayList<>(base);
        if (modes.isBrowserModeActive()) {
            addIfAbsent(combined, ToolNames.BROWSER_AGENT);
        }
        if (swarmOrTeamworkActive || modes.isGoalModeActive() || modes.isBoostActive()) {
            addIfAbsent(combined, ToolNames.SPAWN_AGENT);
            addIfAbsent(combined, ToolNames.WAIT_AGENTS);
            addIfAbsent(combined, ToolNames.CLOSE_AGENT);
        }
        if (swarmOrTeamworkActive || modes.isGoalModeActive()) {
            addIfAbsent(combined, ToolNames.SEND_AGENT_MESSAGE);
            addIfAbsent(combined, ToolNames.MERGE_AGENT_WORKTREE);
        }
        if (swarmOrTeamworkActive) {
            addIfAbsent(combined, ToolNames.SWARM_BOARD);
        }
        if (modes.isGoalModeActive()) {
            addIfAbsent(combined, ToolNames.PROMOTE_GOAL);
        }
        if (modes.isPipelineModeActive()) {
            addIfAbsent(combined, ToolNames.RUN_PIPELINE);
        }
        if (hasAttachmentContext(input, modes.getRawInput())) {
            addIfAbsent(combined, READ_ATTACHMENT_TOOL);
        }
        return List.copyOf(combined);
    }

    /** 渲染稳定顶层 systemPrompt 的能力集合：仅保留核心能力与显式模式能力，避免延迟工具中途激活击穿前缀缓存。 */
    static Set<String> stablePromptTools(ToolRegistry base, boolean planMode, boolean browserMode,
        boolean spawnPromptActive) {
        Set<String> names = new LinkedHashSet<>();
        for (Tool tool : base.availableTools()) {
            if (!base.isDeferred(tool.name())) {
                names.add(tool.name());
            }
        }
        if (spawnPromptActive) {
            names.add(ToolNames.SPAWN_AGENT);
        }
        if (!planMode && base.find(PUBLISH_ARTIFACT_TOOL).isPresent()) {
            names.add(PUBLISH_ARTIFACT_TOOL);
        }
        if (!planMode && browserMode) {
            names.add(ToolNames.BROWSER_AGENT);
        }
        return Set.copyOf(names);
    }

    private static void addIfAbsent(List<String> list, String value) {
        if (!list.contains(value)) {
            list.add(value);
        }
    }

    private static List<String> inheritedDeferredTools(List<String> remembered, List<Message> history) {
        if (remembered != null) {
            return remembered;
        }
        List<String> called = new ArrayList<>();
        for (Message message : history) {
            for (ToolCall call : message.toolCalls()) {
                recordInheritedToolCall(called, call);
            }
        }
        return List.copyOf(called);
    }

    private static void recordInheritedToolCall(List<String> called, ToolCall call) {
        if (!EnableToolsTool.NAME.equals(call.name())) {
            addIfAbsent(called, call.name());
            return;
        }
        openedNames(call).forEach(name -> addIfAbsent(called, name));
    }

    private static List<String> openedNames(ToolCall call) {
        Object raw = call.args() == null ? null : call.args().get("names");
        if (raw instanceof List<?> values) {
            return values.stream().filter(Objects::nonNull).map(Object::toString).map(String::strip)
                .filter(name -> !name.isEmpty()).toList();
        }
        return raw == null || raw.toString().isBlank() ? List.of() : List.of(raw.toString().strip());
    }

    private static boolean hasAttachmentContext(PreparationInput input, String rawInput) {
        return input.hasCurrentAttachments() || mentionsSavedAttachment(rawInput)
            || input.history().stream().anyMatch(m -> m.hasAttachments() || mentionsSavedAttachment(m.content()));
    }

    private static boolean mentionsSavedAttachment(String text) {
        return text != null && text.contains(SAVED_ATTACHMENT_HINT);
    }

    @Getter
    static class ResolvedModes {

        private final String rawInput; // 本轮原始输入（无人值守时取自动化目标）
        private final ReviewMode review; // 独立审查模式配置
        private final boolean planMode; // 是否处于只读分析与规划模式
        private final boolean boostActive; // 是否激活 /boost 深度排障模式
        private final boolean browserModeActive; // 是否激活浏览器子代理模式
        private final boolean egoBrowserModeActive; // 是否定向路由至本机 Ego Lite 引擎
        private final boolean teamworkModeActive; // 是否激活 /teamwork 协同模式
        private final boolean swarmModeActive; // 是否激活 /swarm 蜂群模式
        private final boolean pipelineModeActive; // 是否激活 /pipeline 编排模式
        private final PipelineMode pipelineMode; // 生效的流水线模式详情
        private final boolean goalModeActive; // 是否激活 /goal 持续目标模式
        private final GoalMode goalMode; // 生效的目标模式详情
        private final boolean grillActive; // 是否处于 /grill-me 逐题追问模式

        ResolvedModes(String rawInput, ReviewMode review, boolean planMode, boolean boostActive,
            boolean browserModeActive, boolean egoBrowserModeActive, boolean teamworkModeActive,
            boolean swarmModeActive, boolean pipelineModeActive, PipelineMode pipelineMode, boolean goalModeActive,
            GoalMode goalMode, boolean grillActive) {
            this.rawInput = rawInput;
            this.review = review;
            this.planMode = planMode;
            this.boostActive = boostActive;
            this.browserModeActive = browserModeActive;
            this.egoBrowserModeActive = egoBrowserModeActive;
            this.teamworkModeActive = teamworkModeActive;
            this.swarmModeActive = swarmModeActive;
            this.pipelineModeActive = pipelineModeActive;
            this.pipelineMode = pipelineMode;
            this.goalModeActive = goalModeActive;
            this.goalMode = goalMode;
            this.grillActive = grillActive;
        }

        boolean spawnPromptActive() {
            return teamworkModeActive || swarmModeActive || boostActive || goalModeActive;
        }

        PromptModes toPromptModes(boolean sideSession) {
            return new PromptModes(review, planMode, browserModeActive, egoBrowserModeActive, goalModeActive,
                teamworkModeActive, swarmModeActive, pipelineMode, grillActive, boostActive, sideSession);
        }
    }
}
