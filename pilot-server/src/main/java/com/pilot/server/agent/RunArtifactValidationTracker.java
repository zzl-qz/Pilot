package com.pilot.server.agent;

import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.time.Instant;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import com.pilot.core.loop.ToolExecutor;
import com.pilot.core.message.ToolCall;
import com.pilot.core.message.ToolNames;
import com.pilot.core.quality.VerificationCheck;
import com.pilot.core.tool.ToolResults;
import com.pilot.core.tool.command.CommandTaskManager;
import com.pilot.server.validation.ValidationEvidence;
import com.pilot.server.validation.ValidationLedger;
import com.pilot.server.validation.WorkspaceFingerprint;
import com.pilot.server.workspace.RunSnapshotService;

import lombok.Getter;

/**
 * 在运行过程中实时观察文件写入与命令校验结果，并将真实通过/失败的证据按当时文件指纹记入 {@link ValidationLedger}。
 *
 * <p>使同一运行内随后调用的 {@code publish_artifact} 能立即关联到真实校验证据，同时严格记录每次写入顺序，
 * 避免“先校验、后改文件”导致过期证据被误标为通过。
 */
class RunArtifactValidationTracker {

    private static final Pattern SUMMARY_EXIT = Pattern.compile("^(.*) → exit (-?\\d+)\\z", Pattern.DOTALL);
    private static final Pattern TASK_ID = Pattern.compile("(?m)^任务ID: ([A-Za-z0-9_-]+)$");

    private final String sessionId; // 会话标识
    private final String runId; // 运行标识
    private final Path workspace; // 规范化工作区根目录
    private final ValidationLedger validations; // 校验证据账本
    private final RunSnapshotService snapshots; // 运行产物快照服务
    private final CommandTaskManager commandTasks; // 后台命令任务管理器

    private long sequence; // 写操作与校验事件的单调逻辑序号
    private long lastCodeWriteSeq; // 最近一次可校验源码写入序号
    private long lastPassingCodeCheckSeq; // 最近一次有效代码校验通过序号
    private final Map<String, Long> writeSeq = new ConcurrentHashMap<>(); // 各相对路径最近写入序号
    private final Map<String, Long> checkSeq = new ConcurrentHashMap<>(); // 各相对路径最近校验序号
    private final Set<String> verifiedArtifacts = ConcurrentHashMap.newKeySet(); // 已获通过校验的产物路径集合

    RunArtifactValidationTracker(String sessionId, String runId, Path workspace, ValidationLedger validations,
        RunSnapshotService snapshots, CommandTaskManager commandTasks) {
        this.sessionId = sessionId;
        this.runId = runId;
        this.workspace = workspace == null ? null : workspace.toAbsolutePath().normalize();
        this.validations = validations;
        this.snapshots = snapshots;
        this.commandTasks = commandTasks;
    }

    synchronized void onToolOutcome(ToolCall call, ToolExecutor.Outcome outcome) {
        if (call == null || outcome == null || ToolResults.isSkipped(outcome.result()) || workspace == null) return;
        Set<String> modifiedNow = normalizeAll(outcome.changedPaths());
        recordWrites(modifiedNow);
        if (outcome.checks().isEmpty()) return;
        ResolvedCommand resolved = resolveCommand(call, outcome.result());
        for (String checkSummary : outcome.checks()) {
            processCheck(checkSummary, resolved, modifiedNow);
        }
    }

    private void recordWrites(Set<String> modifiedNow) {
        if (modifiedNow.isEmpty()) return;
        long seq = ++sequence;
        for (String path : modifiedNow) {
            writeSeq.put(path, seq);
        }
        if (VerificationCheck.touchesVerifiableCode(modifiedNow)) lastCodeWriteSeq = seq;
    }

    synchronized boolean isCodeDirtySincePassingCheck() {
        return lastPassingCodeCheckSeq > 0 && lastCodeWriteSeq > lastPassingCodeCheckSeq;
    }

    synchronized boolean hasDirtySinceCheck(Collection<String> files) {
        if (files == null || files.isEmpty()) {
            return false;
        }
        for (String raw : files) {
            String rel = normalize(raw);
            if (rel.isEmpty()) {
                continue;
            }
            long checkedAt = checkSeq.getOrDefault(rel, 0L);
            if (checkedAt > 0 && writeSeq.getOrDefault(rel, 0L) > checkedAt) {
                return true;
            }
        }
        return false;
    }

    synchronized boolean isArtifactCleanlyVerified(String rawPath) {
        String rel = normalize(rawPath);
        return !rel.isEmpty() && verifiedArtifacts.contains(rel)
            && checkSeq.getOrDefault(rel, 0L) >= writeSeq.getOrDefault(rel, 0L);
    }

    synchronized boolean recordedAllCleanly(Collection<String> files) {
        if (files == null || files.isEmpty()) {
            return false;
        }
        for (String raw : files) {
            if (!isArtifactCleanlyVerified(raw)) {
                return false;
            }
        }
        return true;
    }

    private void processCheck(String checkSummary, ResolvedCommand resolved, Set<String> modifiedNow) {
        if (checkSummary == null || checkSummary.isBlank() || checkSummary.endsWith("→ RUNNING")) {
            return;
        }
        Matcher matcher = SUMMARY_EXIT.matcher(checkSummary.strip());
        String summaryCmd;
        int exitCode;
        if (matcher.matches()) {
            summaryCmd = matcher.group(1);
            try {
                exitCode = Integer.parseInt(matcher.group(2));
            } catch (NumberFormatException e) {
                return;
            }
        } else {
            int arrow = checkSummary.lastIndexOf(" → ");
            if (arrow <= 0) {
                return;
            }
            summaryCmd = checkSummary.substring(0, arrow);
            exitCode = 1;
        }

        String effectiveCmd = !resolved.getCommand().isBlank() ? resolved.getCommand() : summaryCmd;
        String effectiveSummary = effectiveCmd + " → exit " + exitCode;
        boolean codeTouchedNow = VerificationCheck.touchesVerifiableCode(modifiedNow);
        if (exitCode == 0 && !codeTouchedNow && VerificationCheck.passingKind(effectiveSummary).qualifies()) {
            lastPassingCodeCheckSeq = ++sequence;
        }

        Set<String> candidates = collectArtifactCandidates(effectiveCmd, resolved.getWorkdirPrefix());
        if (candidates.isEmpty()) {
            return;
        }
        long seq = ++sequence;
        for (String rel : candidates) {
            if (modifiedNow.contains(rel)) continue;
            evaluateArtifactCandidate(rel, effectiveCmd, effectiveSummary, exitCode, checkSummary, seq);
        }
    }

    private void evaluateArtifactCandidate(String rel, String effectiveCmd, String effectiveSummary, int exitCode,
        String checkSummary, long seq) {
        if (exitCode == 0 && VerificationCheck.isPassingArtifactCheck(effectiveSummary, rel)) {
            String hash = WorkspaceFingerprint.of(workspace, List.of(rel));
            if (hash.isBlank()) return;
            recordEvidence(rel, hash, checkSummary, ValidationEvidence.PASSED);
            checkSeq.put(rel, seq);
            verifiedArtifacts.add(rel);
            return;
        }
        if (exitCode == 0) return;
        if (!VerificationCheck.isFailingArtifactCheck(effectiveCmd, exitCode, rel)
            && !VerificationCheck.isFailing(effectiveSummary)) {
            return;
        }
        String hash = WorkspaceFingerprint.of(workspace, List.of(rel));
        if (hash.isBlank()) return;
        recordEvidence(rel, hash, checkSummary, ValidationEvidence.FAILED);
        checkSeq.put(rel, seq);
        verifiedArtifacts.remove(rel);
    }

    private void recordEvidence(String relativePath, String hash, String checkSummary, String status) {
        if (validations == null) {
            return;
        }
        validations.record(
            new ValidationEvidence("val_" + UUID.randomUUID(), sessionId, runId, hash, List.of(relativePath),
                List.of(checkSummary), status, WorkspaceFingerprint.environmentFingerprint(workspace), "run",
                Instant.now()));
    }

    private Set<String> collectArtifactCandidates(String command, String workdirPrefix) {
        Set<String> candidates = new LinkedHashSet<>();
        for (String path : writeSeq.keySet()) {
            if (VerificationCheck.isArtifactDeliverable(path)) candidates.add(path);
        }
        addSnapshotDeliverables(candidates);
        for (String ref : VerificationCheck.extractReferencedPaths(command)) {
            addExistingDeliverable(candidates, resolveWorkspaceRelative(ref, workdirPrefix));
            if (!workdirPrefix.isEmpty()) addExistingDeliverable(candidates, resolveWorkspaceRelative(ref, ""));
        }
        return narrowToWorkdir(candidates, command, workdirPrefix);
    }

    private void addSnapshotDeliverables(Set<String> candidates) {
        if (snapshots == null) return;
        RunSnapshotService.SnapshotMeta meta = snapshots.meta(runId);
        if (meta == null) return;
        for (RunSnapshotService.SnapshotEntry entry : meta.files()) {
            String rel = normalize(entry.path());
            if (VerificationCheck.isArtifactDeliverable(rel)) candidates.add(rel);
        }
    }

    // 若命令指定了 workdir 且脚本仅写了无斜杠叶文件名，优先限定在 workdir 下同名文件，避免误匹配其他目录同名产物
    private static Set<String> narrowToWorkdir(Set<String> candidates, String command, String workdirPrefix) {
        if (workdirPrefix.isEmpty()) return candidates;
        List<String> refs = VerificationCheck.extractReferencedPaths(command);
        boolean bareRefsOnly = !refs.isEmpty() && refs.stream().noneMatch(ref -> ref.contains("/"));
        if (!bareRefsOnly) return candidates;
        Set<String> inWorkdir = candidates.stream()
            .filter(path -> path.toLowerCase(Locale.ROOT).startsWith(workdirPrefix.toLowerCase(Locale.ROOT)))
            .collect(Collectors.toCollection(LinkedHashSet::new));
        return inWorkdir.isEmpty() ? candidates : inWorkdir;
    }

    private void addExistingDeliverable(Set<String> target, String rel) {
        if (rel == null || rel.isBlank() || !VerificationCheck.isArtifactDeliverable(rel)) {
            return;
        }
        try {
            Path resolved = workspace.resolve(rel).normalize();
            if (resolved.startsWith(workspace) && Files.isRegularFile(resolved, LinkOption.NOFOLLOW_LINKS)) {
                target.add(workspace.relativize(resolved).toString().replace('\\', '/'));
            }
        } catch (RuntimeException ignored) {
            // 非法路径忽略，不阻断正常校验跟踪
        }
    }

    private String resolveWorkspaceRelative(String ref, String workdirPrefix) {
        String clean = normalize(ref);
        if (clean.isEmpty()) {
            return "";
        }
        return workdirPrefix.isEmpty() ? clean : workdirPrefix + clean;
    }

    @Getter
    private static class ResolvedCommand {

        private final String command; // 还原后的原始命令文本
        private final String workdirPrefix; // 相对工作区根目录的子目录前缀

        ResolvedCommand(String command, String workdirPrefix) {
            this.command = command;
            this.workdirPrefix = workdirPrefix;
        }
    }

    private ResolvedCommand resolveCommand(ToolCall call, String result) {
        Map<String, Object> args = call.args();
        if (ToolNames.RUN_COMMAND.equals(call.name()) && args != null) {
            String command = Objects.toString(args.get("command"), "").strip();
            String workdir = normalizeWorkdirPrefix(Objects.toString(args.get("workdir"), ""));
            return new ResolvedCommand(command, workdir);
        }
        if (!ToolNames.COMMAND_STATUS.equals(call.name()) || commandTasks == null) return new ResolvedCommand("", "");
        return resolveCommandStatus(args, result);
    }

    private ResolvedCommand resolveCommandStatus(Map<String, Object> args, String result) {
        String taskId = args == null ? "" : Objects.toString(args.get("taskId"), "").strip();
        if (taskId.isEmpty() && result != null) {
            Matcher matcher = TASK_ID.matcher(result);
            if (matcher.find()) taskId = matcher.group(1);
        }
        if (taskId.isEmpty()) return new ResolvedCommand("", "");
        CommandTaskManager.Task task = commandTasks.get(sessionId, taskId);
        if (task == null) return new ResolvedCommand("", "");
        return new ResolvedCommand(Objects.toString(task.command(), "").strip(), resolveTaskWorkdirPrefix(task));
    }

    private String resolveTaskWorkdirPrefix(CommandTaskManager.Task task) {
        if (task.workdir() == null || task.workdir().isBlank()) return "";
        try {
            Path taskDir = Path.of(task.workdir()).toAbsolutePath().normalize();
            if (!taskDir.startsWith(workspace) || taskDir.equals(workspace)) return "";
            return normalizeWorkdirPrefix(workspace.relativize(taskDir).toString());
        } catch (RuntimeException ignored) {
            // 无法相对化的目录保持空前缀
            return "";
        }
    }

    private String normalizeWorkdirPrefix(String rawWorkdir) {
        String cleaned = normalize(rawWorkdir);
        if (cleaned.isEmpty() || ".".equals(cleaned)) {
            return "";
        }
        return cleaned.endsWith("/") ? cleaned : cleaned + "/";
    }

    private static Set<String> normalizeAll(Collection<String> paths) {
        Set<String> normalized = new LinkedHashSet<>();
        if (paths == null) {
            return normalized;
        }
        for (String raw : paths) {
            String value = normalize(raw);
            if (!value.isEmpty()) {
                normalized.add(value);
            }
        }
        return normalized;
    }

    private static String normalize(String raw) {
        if (raw == null) {
            return "";
        }
        String value = raw.strip().replace('\\', '/');
        while (value.startsWith("./")) {
            value = value.substring(2);
        }
        return value;
    }
}
