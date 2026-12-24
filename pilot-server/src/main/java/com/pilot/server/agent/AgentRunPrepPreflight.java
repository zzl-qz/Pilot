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
 * 运行前预定位、计划推进重定位与历史读守卫预热协作者。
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
        Map<String, String> toolResults = new LinkedHashMap<>();
        for (Message msg : history) {
            if ("tool".equals(msg.role()) && msg.toolCallId() != null) {
                toolResults.put(msg.toolCallId(), msg.content() == null ? "" : msg.content());
            }
        }
        for (Message msg : history) {
            if (!"assistant".equals(msg.role()) || msg.toolCalls() == null) {
                continue;
            }
            for (ToolCall call : msg.toolCalls()) {
                warmReadGuardForCall(readGuard, validator, checkpointUpdatedAt, toolResults, call);
            }
        }
    }

    PreFlightLocator.Result configurePreflight(AgentLoop loop, PreparedRun prepared, String input, boolean continuation,
        String recalledMemory) {
        boolean preflightEnabled = properties != null && properties.preflightLocalizationEnabledValue();
        PreFlightLocator.Result preflight = null;
        if (!continuation && preflightEnabled) {
            preflight =
                preFlightLocator.locate(prepared.resolvedWorkspace(), prepared.workspaceValidator(), input, Set.of());
        }
        String preflightBlock = preflight != null && preflight.hasCandidates() ? preflight.renderBlock() : "";
        String memoryBlock = recalledMemory == null ? "" : recalledMemory.strip();
        String combinedHint = preflightBlock.isEmpty() ? memoryBlock
            : (memoryBlock.isEmpty() ? preflightBlock : preflightBlock + "\n\n" + memoryBlock);
        if (!combinedHint.isEmpty()) {
            Set<String> candidates =
                preflight != null && preflight.hasCandidates() ? preflight.candidatePaths() : Set.of();
            loop.withInitialPhaseHint(combinedHint, candidates);
        }
        if (!continuation && preflightEnabled) {
            loop.withSteeringHintProvider(text -> {
                if (text == null || text.isBlank()) {
                    return "";
                }
                PreFlightLocator.Result steering = preFlightLocator.locate(prepared.resolvedWorkspace(),
                    prepared.workspaceValidator(), text, loop.observedPathsSnapshot());
                return steering.hasCandidates() ? steering.renderBlock() : "";
            });
        }
        return preflight;
    }

    void refreshPlanPhaseHint(AgentLoop activeLoop, Path workspaceRoot, PathValidator validator, List<PlanItem> before,
        List<PlanItem> after) {
        if (activeLoop == null || properties == null || !properties.preflightLocalizationEnabledValue() || after == null
            || after.isEmpty()) {
            return;
        }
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
        PreFlightLocator.Result next =
            preFlightLocator.locate(workspaceRoot, validator, afterActive, activeLoop.observedPathsSnapshot());
        if (next.hasCandidates()) {
            activeLoop.refreshPhaseHint(next.renderBlock(), next.candidatePaths());
        }
    }

    void logPreflightTelemetry(String runId, PreFlightLocator.Result preflight, Set<String> observedPaths,
        List<String> changedFiles) {
        if (preflight == null) {
            return;
        }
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
