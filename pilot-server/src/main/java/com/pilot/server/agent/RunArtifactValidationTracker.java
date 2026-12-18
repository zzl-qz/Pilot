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

/**
 * 在运行过程中实时观察文件写入与命令校验结果，并将真实通过/失败的证据按当时文件指纹记入 {@link ValidationLedger}。
 *
 * <p>使同一运行内随后调用的 {@code publish_artifact} 能立即关联到真实校验证据，同时严格记录每次写入顺序，
 * 避免“先校验、后改文件”导致过期证据被误标为通过。
 */
final class RunArtifactValidationTracker {
    private static final Pattern SUMMARY_EXIT = Pattern.compile("^(.*) → exit (-?\\d+)\\z", Pattern.DOTALL);
    private static final Pattern TASK_ID = Pattern.compile("(?m)^任务ID: ([A-Za-z0-9_-]+)$");

    private final String sessionId;
    private final String runId;
    private final Path workspace;
    private final ValidationLedger validations;
    private final RunSnapshotService snapshots;
    private final CommandTaskManager commandTasks;

    private long sequence;
    private long lastCodeWriteSeq;
    private long lastPassingCodeCheckSeq;
    private final Map<String, Long> writeSeq = new ConcurrentHashMap<>();
    private final Map<String, Long> checkSeq = new ConcurrentHashMap<>();
    private final Set<String> verifiedArtifacts = ConcurrentHashMap.newKeySet();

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
        if (call == null || outcome == null || ToolResults.isSkipped(outcome.result()) || workspace == null) {
            return;
        }
        Set<String> modifiedNow = normalizeAll(outcome.changedPaths());
        if (!modifiedNow.isEmpty()) {
            long seq = ++sequence;
            for (String path : modifiedNow) {
                writeSeq.put(path, seq);
            }
            if (VerificationCheck.touchesVerifiableCode(modifiedNow)) {
                lastCodeWriteSeq = seq;
            }
        }
        if (outcome.checks().isEmpty()) {
            return;
        }
        ResolvedCommand resolved = resolveCommand(call, outcome.result());
        for (String checkSummary : outcome.checks()) {
            processCheck(checkSummary, resolved, modifiedNow);
        }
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

        String effectiveCmd = !resolved.command().isBlank() ? resolved.command() : summaryCmd;
        String effectiveSummary = effectiveCmd + " → exit " + exitCode;
        boolean codeTouchedNow = VerificationCheck.touchesVerifiableCode(modifiedNow);
        if (exitCode == 0 && !codeTouchedNow && VerificationCheck.passingKind(effectiveSummary).qualifies()) {
            lastPassingCodeCheckSeq = ++sequence;
        }

        Set<String> candidates = collectArtifactCandidates(effectiveCmd, resolved.workdirPrefix());
        if (candidates.isEmpty()) {
            return;
        }
        long seq = ++sequence;
        for (String rel : candidates) {
            if (modifiedNow.contains(rel)) {
                continue;
            }
            if (exitCode == 0 && VerificationCheck.isPassingArtifactCheck(effectiveSummary, rel)) {
                String hash = WorkspaceFingerprint.of(workspace, List.of(rel));
                if (!hash.isBlank()) {
                    recordEvidence(rel, hash, checkSummary, ValidationEvidence.PASSED);
                    checkSeq.put(rel, seq);
                    verifiedArtifacts.add(rel);
                }
            } else if (exitCode != 0 && (VerificationCheck.isFailingArtifactCheck(effectiveCmd, exitCode, rel)
                || VerificationCheck.isFailing(effectiveSummary))) {
                String hash = WorkspaceFingerprint.of(workspace, List.of(rel));
                if (!hash.isBlank()) {
                    recordEvidence(rel, hash, checkSummary, ValidationEvidence.FAILED);
                    checkSeq.put(rel, seq);
                    verifiedArtifacts.remove(rel);
                }
            }
        }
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
            if (VerificationCheck.isArtifactDeliverable(path)) {
                candidates.add(path);
            }
        }
        if (snapshots != null) {
            RunSnapshotService.SnapshotMeta meta = snapshots.meta(runId);
            if (meta != null) {
                for (RunSnapshotService.SnapshotEntry entry : meta.files()) {
                    String rel = normalize(entry.path());
                    if (VerificationCheck.isArtifactDeliverable(rel)) {
                        candidates.add(rel);
                    }
                }
            }
        }
        for (String ref : VerificationCheck.extractReferencedPaths(command)) {
            addExistingDeliverable(candidates, resolveWorkspaceRelative(ref, workdirPrefix));
            if (!workdirPrefix.isEmpty()) {
                addExistingDeliverable(candidates, resolveWorkspaceRelative(ref, ""));
            }
        }
        if (!workdirPrefix.isEmpty()) {
            // 若命令指定了 workdir 且脚本仅写了无斜杠叶文件名，优先限定在 workdir 下同名文件，避免误匹配其他目录同名产物。
            List<String> refs = VerificationCheck.extractReferencedPaths(command);
            boolean bareRefsOnly = !refs.isEmpty() && refs.stream().noneMatch(ref -> ref.contains("/"));
            if (bareRefsOnly) {
                Set<String> inWorkdir = candidates.stream()
                    .filter(path -> path.toLowerCase(Locale.ROOT).startsWith(workdirPrefix.toLowerCase(Locale.ROOT)))
                    .collect(Collectors.toCollection(LinkedHashSet::new));
                if (!inWorkdir.isEmpty()) {
                    return inWorkdir;
                }
            }
        }
        return candidates;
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

    private record ResolvedCommand(String command, String workdirPrefix) {
    }

    private ResolvedCommand resolveCommand(ToolCall call, String result) {
        Map<String, Object> args = call.args();
        if (ToolNames.RUN_COMMAND.equals(call.name()) && args != null) {
            String command = Objects.toString(args.get("command"), "").strip();
            String workdir = normalizeWorkdirPrefix(Objects.toString(args.get("workdir"), ""));
            return new ResolvedCommand(command, workdir);
        }
        if (ToolNames.COMMAND_STATUS.equals(call.name()) && commandTasks != null) {
            String taskId = args == null ? "" : Objects.toString(args.get("taskId"), "").strip();
            if (taskId.isEmpty() && result != null) {
                Matcher matcher = TASK_ID.matcher(result);
                if (matcher.find()) {
                    taskId = matcher.group(1);
                }
            }
            if (!taskId.isEmpty()) {
                CommandTaskManager.Task task = commandTasks.get(sessionId, taskId);
                if (task != null) {
                    String prefix = "";
                    if (task.workdir() != null && !task.workdir().isBlank()) {
                        try {
                            Path taskDir = Path.of(task.workdir()).toAbsolutePath().normalize();
                            if (taskDir.startsWith(workspace) && !taskDir.equals(workspace)) {
                                prefix = normalizeWorkdirPrefix(workspace.relativize(taskDir).toString());
                            }
                        } catch (RuntimeException ignored) {
                        }
                    }
                    return new ResolvedCommand(Objects.toString(task.command(), "").strip(), prefix);
                }
            }
        }
        return new ResolvedCommand("", "");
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
