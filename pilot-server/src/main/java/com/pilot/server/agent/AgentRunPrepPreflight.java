package com.pilot.server.agent;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;

import com.pilot.core.loop.AgentLoop;
import com.pilot.core.message.Message;
import com.pilot.core.message.ToolCall;
import com.pilot.core.message.ToolNames;
import com.pilot.core.plan.PlanItem;
import com.pilot.core.tool.runtime.ReadGuard;
import com.pilot.core.workspace.PathValidator;
import com.pilot.server.agent.AgentRunPreparation.PreparedRun;
import com.pilot.server.config.AgentProperties;

import lombok.extern.slf4j.Slf4j;

/**
 * 新任务先给出可能要看的文件。续跑则从历史里找回仍然有效的读文件记录。
 */
@Slf4j
class AgentRunPrepPreflight {

    private final AgentProperties properties; // 全局预定位开关配置
    private final PreFlightLocator preFlightLocator = new PreFlightLocator(); // 工作区候选文件预定位器

    AgentRunPrepPreflight(AgentProperties properties) {
        this.properties = properties;
    }

    /** 续跑/重启恢复时按历史成功的 read_file 预热 ReadGuard：仅登记检查点后未被外部修改的文件，避免盲写陈旧内容。 */
    void warmReadGuardFromHistory(ReadGuard readGuard, PathValidator validator, List<Message> history,
        Instant checkpointUpdatedAt) {
        if (readGuard == null || validator == null || history == null || history.isEmpty()
            || checkpointUpdatedAt == null) {
            return;
        }
        // 一条消息可以发起多次读文件，先按调用编号把各自的结果收好。
        Map<String, String> toolResults = new LinkedHashMap<>();
        for (Message msg : history) {
            if ("tool".equals(msg.role()) && msg.toolCallId() != null) {
                toolResults.put(msg.toolCallId(), msg.content() == null ? "" : msg.content());
            }
        }
        // 再从调用参数里取路径，和刚才的结果逐个配对。
        for (Message msg : history) {
            if (!"assistant".equals(msg.role()) || msg.toolCalls() == null) {
                continue;
            }
            for (ToolCall call : msg.toolCalls()) {
                warmReadGuardForCall(readGuard, validator, checkpointUpdatedAt, toolResults, call);
            }
        }
    }

    /** 第一轮把可能相关的文件和项目记忆放在一起，用户中途改要求时再找一遍文件。 */
    PreFlightLocator.Result configurePreflight(AgentLoop loop, PreparedRun prepared, String input, boolean continuation,
        String recalledMemory) {
        boolean preflightEnabled = properties != null && properties.preflightLocalizationEnabledValue();
        PreFlightLocator.Result preflight = null;
        // 续跑沿用原对话已经看过的文件，不重做开场搜索。
        if (!continuation && preflightEnabled) {
            preflight =
                preFlightLocator.locate(prepared.resolvedWorkspace(), prepared.workspaceValidator(), input, Set.of());
        }
        String preflightBlock = preflight != null && preflight.hasCandidates() ? preflight.renderBlock() : "";
        String memoryBlock = recalledMemory == null ? "" : recalledMemory.strip();
        String combinedHint = preflightBlock.isEmpty() ? memoryBlock
            : (memoryBlock.isEmpty() ? preflightBlock : preflightBlock + "\n\n" + memoryBlock);
        // 提示可能只有项目记忆，这时不能凭空记上一批候选文件。
        if (!combinedHint.isEmpty()) {
            Set<String> candidates =
                preflight != null && preflight.hasCandidates() ? preflight.candidatePaths() : Set.of();
            loop.withInitialPhaseHint(combinedHint, candidates);
        }
        if (continuation || !preflightEnabled) return preflight;
        // 补充要求只找新线索，已经看过的路径交给定位器排除。
        loop.withSteeringHintProvider(text -> {
            if (text == null || text.isBlank()) return "";
            PreFlightLocator.Result steering = preFlightLocator.locate(prepared.resolvedWorkspace(),
                prepared.workspaceValidator(), text, loop.observedPathsSnapshot());
            return steering.hasCandidates() ? steering.renderBlock() : "";
        });
        return preflight;
    }

    /** 只有完成了一步又切到新步骤时，才替换之前推荐的文件。 */
    void refreshPlanPhaseHint(AgentLoop activeLoop, Path workspaceRoot, PathValidator validator, List<PlanItem> before,
        List<PlanItem> after) {
        if (activeLoop == null || properties == null || !properties.preflightLocalizationEnabledValue() || after == null
            || after.isEmpty()) {
            return;
        }
        // 单纯改计划措辞不会增加完成数，没必要再搜。
        long beforeDone = before == null ? 0 : before.stream().filter(PlanItem::done).count();
        long afterDone = after.stream().filter(PlanItem::done).count();
        if (afterDone <= beforeDone) {
            return;
        }
        String beforeActive = activeStepOf(before);
        String afterActive = activeStepOf(after);
        if (afterActive.isBlank() || afterActive.equals(beforeActive)) {
            return;
        }
        // 用下一步的内容找文件，找不到就保留原来的提示。
        PreFlightLocator.Result next =
            preFlightLocator.locate(workspaceRoot, validator, afterActive, activeLoop.observedPathsSnapshot());
        if (next.hasCandidates()) {
            activeLoop.refreshPhaseHint(next.renderBlock(), next.candidatePaths());
        }
    }

    /** 把开头推荐的路径同实际读过、改过的文件对照，看看猜中了多少。 */
    void logPreflightTelemetry(String runId, PreFlightLocator.Result preflight, Set<String> observedPaths,
        List<String> changedFiles) {
        if (preflight == null) {
            return;
        }
        // 没给出候选时区分常见的短输入和其他跳过原因。
        if (!preflight.hasCandidates()) {
            String reason = preflight.skipReason();
            if (PreFlightLocator.SKIP_TRIVIAL_INPUT.equals(reason)
                || PreFlightLocator.SKIP_INVALID_WORKSPACE.equals(reason)) {
                log.debug("Pre-flight localization skipped run={}: elapsedMs={}, anchors={}, timedOut={}, reason={}",
                    runId, preflight.elapsedMs(), preflight.anchorCount(), preflight.timedOut(), reason);
            } else {
                log.info("Pre-flight localization skipped run={}: reason={}, anchors={}, elapsedMs={}", runId, reason,
                    preflight.anchorCount(), preflight.elapsedMs());
            }
            return;
        }
        // Windows 路径可能带反斜杠，双方先换成同一种分隔符再比较。
        Set<String> normalizedObserved = (observedPaths == null ? Set.<String>of() : observedPaths).stream()
            .filter(Objects::nonNull).map(path -> path.strip().replace('\\', '/')).collect(Collectors.toSet());
        Set<String> normalizedChanged = (changedFiles == null ? List.<String>of() : changedFiles).stream()
            .filter(Objects::nonNull).map(path -> path.strip().replace('\\', '/')).collect(Collectors.toSet());
        Set<String> candidates = preflight.candidatePaths();
        long hitRead = candidates.stream().filter(normalizedObserved::contains).count();
        long hitEdit = candidates.stream().filter(normalizedChanged::contains).count();
        log.info(
            "Pre-flight localization run={}: elapsedMs={}, anchors={}, candidates={}, hitRead={}, hitEdit={}, timedOut={}",
            runId, preflight.elapsedMs(), preflight.anchorCount(), candidates.size(), hitRead, hitEdit,
            preflight.timedOut());
    }

    /** 只恢复确实读成功的文件。检查点之后被改过的还得重新读。 */
    private static void warmReadGuardForCall(ReadGuard readGuard, PathValidator validator, Instant checkpointUpdatedAt,
        Map<String, String> toolResults, ToolCall call) {
        if (!ToolNames.READ_FILE.equals(call.name()) || call.args() == null) {
            return;
        }
        String result = toolResults.get(call.callId());
        if (result == null || result.startsWith("ERROR")) {
            return;
        }
        Object rawPath = call.args().get("path");
        if (!(rawPath instanceof String pathText) || pathText.isBlank()) {
            return;
        }
        try {
            Path resolved = validator.resolve(pathText.strip());
            if (!Files.isRegularFile(resolved)) {
                return;
            }
            Instant modified = Files.getLastModifiedTime(resolved).toInstant();
            if (!modified.isAfter(checkpointUpdatedAt)) {
                readGuard.observed(resolved);
            }
        } catch (IOException | RuntimeException ignored) {
            // 历史文件已删除、越界或读取修改时间失败时跳过预热，留待实际写入前重读
        }
    }

    private static String activeStepOf(List<PlanItem> items) {
        if (items == null) {
            return "";
        }
        return items.stream().filter(item -> PlanItem.IN_PROGRESS.equals(item.status())).map(PlanItem::step).findFirst()
            .orElse("");
    }
}
