package com.pilot.core.loop;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import com.pilot.core.ledger.RunLedger;
import com.pilot.core.tool.command.ServiceHarness;
import com.pilot.core.util.Texts;

import tools.jackson.databind.JsonNode;

/**
 * 长链路上下文压缩的结构化工作态快照（{@code <state_snapshot>}），
 * 确定性保留已确认目标、计划路径、非目标与约束、已修改文件、运行中受管服务及最新验证失败指纹
 */
public record CompactionStateSnapshot(String objective, String planPath, List<String> nonGoals,
    List<String> modifiedFiles, List<ActiveService> activeServices, VerificationSummary latestVerification,
    List<String> recentFailures) {

    public static final String START_TAG = "<state_snapshot>"; // 快照起止 XML 标签
    public static final String END_TAG = "</state_snapshot>";

    private static final int MAX_OBJECTIVE_CHARS = 240; // 目标文本上限
    private static final int MAX_PLAN_PATH_CHARS = 160; // 计划路径上限
    private static final int MAX_NON_GOALS = 6; // 非目标与约束条数上限
    private static final int MAX_NON_GOAL_CHARS = 140; // 单条非目标文本上限
    private static final int MAX_MODIFIED_FILES = 40; // 已改文件清单上限
    private static final int MAX_ACTIVE_SERVICES = 8; // 活跃受管服务上限
    private static final int MAX_FAILURE_CHARS = 140; // 单条失败摘要上限
    private static final int MAX_COMMAND_CHARS = 160; // 验证命令上限
    private static final int MAX_FINGERPRINT_CHARS = 180; // 验证失败指纹上限
    private static final int MAX_RENDERED_CHARS = 2_400; // 渲染后整块最大字符数

    private static final Pattern PIN_CHECK_PATTERN =
        Pattern.compile("^(?:(STALE)_)?(PASS|FAIL|INCOMPLETE)\\s+\\[([A-Z_]+)]\\s+(.+?)\\s+→\\s+(.+)$");

    public CompactionStateSnapshot(String objective, String planPath, List<String> nonGoals,
        List<String> modifiedFiles, List<ActiveService> activeServices, VerificationSummary latestVerification) {
        this(objective, planPath, nonGoals, modifiedFiles, activeServices, latestVerification, List.of());
    }

    public CompactionStateSnapshot {
        objective = sanitizeInline(objective, MAX_OBJECTIVE_CHARS);
        planPath = sanitizeInline(planPath, MAX_PLAN_PATH_CHARS);
        nonGoals = boundStrings(nonGoals, MAX_NON_GOALS, MAX_NON_GOAL_CHARS);
        modifiedFiles = boundPaths(modifiedFiles, MAX_MODIFIED_FILES);
        activeServices = activeServices == null ? List.of()
            : activeServices.stream().filter(s -> s != null && !s.name().isBlank()).limit(MAX_ACTIVE_SERVICES).toList();
        latestVerification = latestVerification != null && latestVerification.hasContent() ? latestVerification : null;
        recentFailures = boundStrings(recentFailures, CompactionStateExtractor.MAX_RECENT_FAILURES, MAX_FAILURE_CHARS);
    }

    /** 运行中受管服务快照（来自 ServiceHarness 实时状态） */
    public record ActiveService(String name, Long pid, Integer port, String url, String status) {
        public ActiveService {
            name = sanitizeInline(name, 64);
            url = sanitizeInline(url, 160);
            status = sanitizeInline(status, 24);
        }

        public static List<ActiveService> fromServiceInfos(List<ServiceHarness.ServiceInfo> infos) {
            if (infos == null || infos.isEmpty()) {
                return List.of();
            }
            List<ActiveService> active = new ArrayList<>();
            for (ServiceHarness.ServiceInfo info : infos) {
                if (info == null || !isActive(info.status())) {
                    continue;
                }
                active.add(new ActiveService(info.name(), info.pid(), info.port(), info.url(), info.status().name()));
            }
            return List.copyOf(active);
        }

        private static boolean isActive(ServiceHarness.ServiceStatus status) {
            return status == ServiceHarness.ServiceStatus.READY || status == ServiceHarness.ServiceStatus.RUNNING
                || status == ServiceHarness.ServiceStatus.STARTING;
        }

        String formatLine() {
            StringBuilder line = new StringBuilder("- name=").append(name);
            if (!status.isBlank()) {
                line.append(" status=").append(status);
            }
            if (pid != null && pid > 0L) {
                line.append(" pid=").append(pid);
            }
            if (port != null && port > 0) {
                line.append(" port=").append(port);
            }
            if (!url.isBlank()) {
                line.append(" url=").append(url);
            }
            return line.toString();
        }
    }

    /** 最新验证命令与失败指纹 */
    public record VerificationSummary(String command, String status, String failureFingerprint) {
        public VerificationSummary {
            command = sanitizeInline(command, MAX_COMMAND_CHARS);
            status = sanitizeInline(status, 48);
            failureFingerprint = sanitizeInline(failureFingerprint, MAX_FINGERPRINT_CHARS);
        }

        public boolean hasContent() {
            return !command.isBlank() || !status.isBlank() || !failureFingerprint.isBlank();
        }

        static VerificationSummary fromPinCheck(String rawCheck) {
            if (rawCheck == null || rawCheck.isBlank()) {
                return null;
            }
            Matcher m = PIN_CHECK_PATTERN.matcher(rawCheck.strip());
            if (!m.matches()) {
                return new VerificationSummary(rawCheck.strip(), "", "");
            }
            String stale = m.group(1);
            String verdict = m.group(2);
            String kind = m.group(3);
            String command = m.group(4).strip();
            String outcome = m.group(5).strip();
            String status = (stale != null ? "STALE_" : "") + verdict + " [" + kind + "]";
            String fingerprint = "FAIL".equals(verdict) || "INCOMPLETE".equals(verdict) ? outcome : "";
            return new VerificationSummary(command, status, fingerprint);
        }
    }

    public static CompactionStateSnapshot empty() {
        return new CompactionStateSnapshot("", "", List.of(), List.of(), List.of(), null, List.of());
    }

    public boolean hasContent() {
        return !objective.isBlank() || !planPath.isBlank() || !nonGoals.isEmpty() || !modifiedFiles.isEmpty()
            || !activeServices.isEmpty() || latestVerification != null || !recentFailures.isEmpty();
    }

    /** 合并实时运行态快照与历史回退快照；活跃服务严格只采信实时状态不从旧文本复活 */
    public CompactionStateSnapshot merge(CompactionStateSnapshot fallback) {
        if (fallback == null || !fallback.hasContent()) {
            return this;
        }
        String mergedObjective = !objective.isBlank() ? objective : fallback.objective;
        String mergedPlanPath = !planPath.isBlank() ? planPath : fallback.planPath;
        Set<String> mergedNonGoals = new LinkedHashSet<>(nonGoals);
        mergedNonGoals.addAll(fallback.nonGoals);
        Set<String> mergedFiles = new LinkedHashSet<>(modifiedFiles);
        mergedFiles.addAll(fallback.modifiedFiles);
        List<ActiveService> mergedServices = !activeServices.isEmpty() ? activeServices : fallback.activeServices;
        VerificationSummary mergedVerification = mergeVerification(latestVerification, fallback.latestVerification);
        Set<String> mergedFailures = new LinkedHashSet<>(recentFailures);
        mergedFailures.addAll(fallback.recentFailures);
        return new CompactionStateSnapshot(mergedObjective, mergedPlanPath, List.copyOf(mergedNonGoals),
            List.copyOf(mergedFiles), mergedServices, mergedVerification, List.copyOf(mergedFailures));
    }

    public static CompactionStateSnapshot fromLedger(String activeGoal, RunLedger ledger,
        VerificationSummary activeFailure) {
        return CompactionStateExtractor.fromLedger(activeGoal, ledger, activeFailure);
    }

    static CompactionStateSnapshot fromPinsJson(JsonNode metadata, Collection<String> historyModified,
        String inheritedPlanPath) {
        return CompactionStateExtractor.fromPinsJson(metadata, historyModified, inheritedPlanPath);
    }

    static void inheritFromHandoff(String handoffText, Set<String> modifiedTarget, String[] planPathHolder) {
        CompactionStateExtractor.inheritFromHandoff(handoffText, modifiedTarget, planPathHolder);
    }

    /** 渲染紧凑、有界、防标签注入的 <state_snapshot> 块；全空时返回空串 */
    public String renderXml() {
        if (!hasContent()) {
            return "";
        }
        StringBuilder out = new StringBuilder(START_TAG).append('\n');
        out.append("goal:\n");
        out.append("  objective: ").append(objective.isBlank() ? "none" : objective).append('\n');
        if (!planPath.isBlank()) {
            out.append("  plan_path: ").append(planPath).append('\n');
        }
        if (!nonGoals.isEmpty()) {
            out.append("  non_goals:\n");
            for (String item : nonGoals) {
                out.append("  - ").append(item).append('\n');
            }
        }
        appendModifiedFiles(out);
        appendActiveServices(out);
        appendVerification(out);
        appendRecentFailures(out);
        if (out.length() + END_TAG.length() > MAX_RENDERED_CHARS) {
            int keep = Math.max(START_TAG.length() + 1, MAX_RENDERED_CHARS - END_TAG.length() - 24);
            out.setLength(keep);
            int lastNewline = out.lastIndexOf("\n");
            if (lastNewline > START_TAG.length()) {
                out.setLength(lastNewline + 1);
            }
            out.append("... (truncated)\n");
        }
        out.append(END_TAG);
        return out.toString();
    }

    private static VerificationSummary mergeVerification(VerificationSummary primary, VerificationSummary fallback) {
        if (primary == null) {
            return fallback;
        }
        if (fallback == null) {
            return primary;
        }
        String cmd = !primary.command().isBlank() ? primary.command() : fallback.command();
        String status = !primary.status().isBlank() ? primary.status() : fallback.status();
        String fingerprint =
            !primary.failureFingerprint().isBlank() ? primary.failureFingerprint() : fallback.failureFingerprint();
        return new VerificationSummary(cmd, status, fingerprint);
    }

    private void appendModifiedFiles(StringBuilder out) {
        if (modifiedFiles.isEmpty()) {
            out.append("modified_files: none\n");
            return;
        }
        out.append("modified_files:\n");
        for (String path : modifiedFiles) {
            out.append("- ").append(path).append('\n');
        }
    }

    private void appendActiveServices(StringBuilder out) {
        if (activeServices.isEmpty()) {
            out.append("active_services: none\n");
            return;
        }
        out.append("active_services:\n");
        for (ActiveService svc : activeServices) {
            out.append(svc.formatLine()).append('\n');
        }
    }

    private void appendVerification(StringBuilder out) {
        if (latestVerification == null) {
            out.append("latest_verification: none\n");
            return;
        }
        out.append("latest_verification:\n");
        if (!latestVerification.command().isBlank()) {
            out.append("  command: ").append(latestVerification.command()).append('\n');
        }
        if (!latestVerification.status().isBlank()) {
            out.append("  status: ").append(latestVerification.status()).append('\n');
        }
        if (!latestVerification.failureFingerprint().isBlank()) {
            out.append("  failure_fingerprint: ").append(latestVerification.failureFingerprint()).append('\n');
        }
    }

    private void appendRecentFailures(StringBuilder out) {
        if (recentFailures.isEmpty()) {
            return;
        }
        out.append("recent_failures:\n");
        for (String item : recentFailures) {
            out.append("- ").append(item).append('\n');
        }
    }

    private static List<String> boundStrings(List<String> values, int maxCount, int maxChars) {
        if (values == null || values.isEmpty()) {
            return List.of();
        }
        Set<String> clean = new LinkedHashSet<>();
        for (String value : values) {
            String safe = sanitizeInline(value, maxChars);
            if (!safe.isEmpty()) {
                clean.add(safe);
                if (clean.size() >= maxCount) {
                    break;
                }
            }
        }
        return clean.isEmpty() ? List.of() : List.copyOf(clean);
    }

    private static List<String> boundPaths(List<String> values, int maxCount) {
        if (values == null || values.isEmpty()) {
            return List.of();
        }
        Set<String> clean = new LinkedHashSet<>();
        for (String value : values) {
            if (value == null) {
                continue;
            }
            String trimmed = value.strip();
            if (ToolCallPaths.validTrackedPath(trimmed)) {
                clean.add(escapeAngles(trimmed));
                if (clean.size() >= maxCount) {
                    break;
                }
            }
        }
        return clean.isEmpty() ? List.of() : List.copyOf(clean);
    }

    private static String sanitizeInline(String raw, int maxChars) {
        if (raw == null || raw.isBlank()) {
            return "";
        }
        return escapeAngles(Texts.oneLine(raw, maxChars));
    }

    private static String escapeAngles(String text) {
        return text.replace("<", "&lt;").replace(">", "&gt;");
    }
}
