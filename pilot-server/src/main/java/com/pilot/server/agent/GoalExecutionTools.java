package com.pilot.server.agent;

import static com.pilot.server.agent.GoalExecutionSupport.array;
import static com.pilot.server.agent.GoalExecutionSupport.matchesFetchedSource;
import static com.pilot.server.agent.GoalExecutionSupport.object;
import static com.pilot.server.agent.GoalExecutionSupport.str;
import static com.pilot.server.agent.GoalExecutionSupport.string;
import static com.pilot.server.agent.GoalExecutionSupport.strings;

import java.net.URI;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.BooleanSupplier;

import com.pilot.core.message.ToolNames;
import com.pilot.core.prompt.PromptLibrary;
import com.pilot.core.tool.Tool;
import com.pilot.server.run.ExecutionMode;
import com.pilot.server.run.ExecutionPhase;
import com.pilot.server.run.TaskControlService;

import tools.jackson.databind.ObjectMapper;

/**
 * {@link GoalExecutionPolicy} 暴露给执行模型的内建工具工厂：包含 {@code promote_goal} 与 {@code record_research}。
 */
final class GoalExecutionTools {

    private static final Set<String> ALLOWED_RESEARCH_HOSTS =
        Set.of("github.com", "gitlab.com", "codeberg.org", "raw.githubusercontent.com");

    private GoalExecutionTools() {
    }

    /** 普通任务需要跨多轮继续时，在原有进度上补齐目标和验收条件。 */
    static Tool promotionTool(GoalExecutionStateStore store, GoalExecutionWorkspaceTracker workspace,
        BooleanSupplier researchOnlyGoal, ObjectMapper mapper, PromptLibrary prompts) {
        return new Tool() {
            @Override
            public String name() {
                return ToolNames.PROMOTE_GOAL;
            }

            @Override
            public boolean readOnly() {
                return true;
            }

            @Override
            public String description() {
                return prompts.render("tools/promote_goal", Map.of()).strip();
            }

            @Override
            public Map<String, Object> parameters() {
                return object(Map.of("reason", str(), "completion_conditions", array(str())), "reason");
            }

            @Override
            public String execute(Map<String, Object> args) {
                // 先说明为什么要继续，不能只申请更多轮次。
                String reason = string(args, "reason");
                if (reason.isBlank()) {
                    return "ERROR: 请说明为什么需要跨轮持续推进";
                }
                TaskControlService.TaskContract task = store.task();
                TaskControlService.Execution state = store.state();
                List<String> conditions = strings(args.get("completion_conditions")).stream().map(String::strip)
                    .filter(v -> !v.isBlank()).distinct().toList();
                List<TaskControlService.Criterion> criteria = conditions.stream()
                    .map(value -> new TaskControlService.Criterion(value, "用与该结果直接相关的工具输出、当前版本验证或可观察结果核验", true))
                    .toList();
                // 自动任务沿用用户原先定好的要求，模型不能在这里换一套验收条件。
                if (task.automation() != null) {
                    criteria = state.criteria();
                }
                if (criteria.isEmpty() && !task.acceptance().isEmpty()) {
                    criteria = task.acceptance().stream()
                        .map(a -> new TaskControlService.Criterion(a.text(), "用用户验收条件要求的实际结果核验", true)).toList();
                }
                // 实在没有逐项要求时，也至少要验证最初的目标。
                if (criteria.isEmpty()) {
                    criteria =
                        List.of(new TaskControlService.Criterion(task.originalGoal(), "用与原始目标直接相关的实际证据核验", true));
                }
                // 记下切换前已有的证据，下一轮要能看出新增了什么。
                String progress = GoalExecutionEvidenceGate.meaningfulProgress(mapper, state.evidence(),
                    workspace.sourceVersion(), researchOnlyGoal.getAsBoolean());
                TaskControlService.Execution promoted =
                    store.stamp(state.withMode(ExecutionMode.GOAL.name(), reason, criteria, state.unknowns())
                        .withPhase(ExecutionPhase.EXECUTING.name(), "").withReview(0, progress, "", ""));
                if (!store.commitForRequirements(task, promoted)) {
                    return "ERROR: 用户要求已更新，请重新核对后再升级";
                }
                return "Goal 已激活。只在获得新证据、后台事件或明确缺口时继续；达到完成条件立即收尾。";
            }
        };
    }

    /** 保存调研结论之前，逐个核实引用的仓库和本次实际读取的来源。 */
    static Tool researchTool(GoalExecutionStateStore store, ObjectMapper mapper) {
        return new Tool() {
            @Override
            public String name() {
                return ToolNames.RECORD_RESEARCH;
            }

            @Override
            public boolean readOnly() {
                return true;
            }

            @Override
            public String description() {
                return "记录已实际阅读的开源仓库和复用分析。sources 必须对应本任务成功 web_fetch 的 github.com、gitlab.com 或 codeberg.org 仓库链接；decision 说明复用或自研理由，license 说明许可证检查结果。";
            }

            @Override
            public Map<String, Object> parameters() {
                return object(Map.of("sources", array(str()), "decision", str(), "license", str()), "sources",
                    "decision", "license");
            }

            @Override
            public String execute(Map<String, Object> args) {
                List<String> sources = strings(args.get("sources"));
                String decision = string(args, "decision");
                String license = string(args, "license");
                // 限制来源数量和文字长度，避免整份网页被当成调研结论保存。
                if (sources.size() > 8 || sources.stream().anyMatch(url -> url.length() > 1000)
                    || decision.length() > 6000 || license.length() > 1000) {
                    return "ERROR: 最多 8 个来源，复用分析最多 6000 字，许可证说明最多 1000 字";
                }
                if (sources.isEmpty() || decision.length() < 10 || license.isBlank()) {
                    return "ERROR: 请提交仓库链接、具体复用分析和许可证检查结果";
                }
                TaskControlService.Execution state = store.state();
                for (String source : sources) {
                    URI uri;
                    try {
                        uri = URI.create(source);
                    } catch (IllegalArgumentException e) {
                        return "ERROR: 无效链接";
                    }
                    // 链接要具体到仓库或源码，只有托管站点的首页不够。
                    if (!"https".equals(uri.getScheme())
                        || !ALLOWED_RESEARCH_HOSTS.contains(Objects.toString(uri.getHost(), ""))
                        || uri.getPath() == null || uri.getPath().split("/").length < 3) {
                        return "ERROR: 请提供具体的开源仓库或源码链接";
                    }
                    // 能拼出合法网址也不够，还要能在工具记录里找到读取成功的证据。
                    if (state.evidence().stream().noneMatch(e -> matchesFetchedSource(e, source))) {
                        return "ERROR: 链接还没有成功读取，请先用 web_fetch 阅读：" + source;
                    }
                }
                // 把对应的证据编号一起保存，回头核对时不用再猜是哪一次读取。
                return mapper.writeValueAsString(
                    Map.of("sources", sources, "decision", decision, "license", license, "sourceEvidence",
                        state.evidence().stream()
                            .filter(e -> sources.stream().anyMatch(s -> matchesFetchedSource(e, s)))
                            .map(TaskControlService.Evidence::id).toList()));
            }
        };
    }
}
