package com.pilot.core.flow;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Optional;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.pilot.core.plan.PlanItem;
import com.pilot.core.util.FileTrees;
import com.pilot.core.verify.CompletionVerificationChecklist;
import com.pilot.core.verify.TestFailureClassifier;
import com.pilot.kit.wire.Jsons;

/**
 * 工作区可追溯流程记录存储：把计划文档与独立验证记录持久化到 {@code <workspace>/.pilot/workflows/<sessionId>/}，
 * 既与业务源码隔离又可随工作区直接查阅、复核与追溯。
 */
public final class WorkflowRecordStore {
    private static final Logger LOG = LoggerFactory.getLogger(WorkflowRecordStore.class);
    private static final DateTimeFormatter TIME_FMT =
        DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss z").withZone(ZoneId.systemDefault());

    public record PlanDocument(String sessionId, String goal, WorkflowGuard.RequestCategory category,
        String categoryReason, String summary, String testStrategy, List<PlanItem> plan, String approvalStatus,
        String approvalFeedback) {
    }

    public record VerificationAttempt(int attempt, String command, int exitCode, boolean passed,
        String failureFingerprint, String summary, String outputExcerpt) {
    }

    public record VerificationDocument(String sessionId, String goal, String ecosystem, String detectedCommand,
        boolean hasExistingTests, List<String> changedFiles, List<VerificationAttempt> attempts, String finalStatus) {
    }

    /** 持久化到工作区的阶段状态快照，用于跨续跑（MAX_STEPS / /goal / PAUSED / 重启）恢复已审批态。 */
    public record WorkflowState(String sessionId, String phase, String category, String categoryReason, String summary,
        String testStrategy, String approvalFeedback, String persistedPlanPath, String updatedAt) {
    }

    private WorkflowRecordStore() {
    }

    public static Path workflowDir(Path workspace, String sessionId) {
        return workspace.toAbsolutePath().normalize().resolve(".pilot").resolve("workflows")
            .resolve(sanitizeSessionId(sessionId));
    }

    public static Path planPath(Path workspace, String sessionId) {
        return workflowDir(workspace, sessionId).resolve("plan.md");
    }

    public static Path verificationPath(Path workspace, String sessionId) {
        return workflowDir(workspace, sessionId).resolve("verification.md");
    }

    public static Path statePath(Path workspace, String sessionId) {
        return workflowDir(workspace, sessionId).resolve("state.json");
    }

    /** 原子落盘工作流状态，供续跑与服务重启后恢复已获批实施阶段。 */
    public static void saveState(Path workspace, WorkflowState state) {
        if (workspace == null || state == null) {
            return;
        }
        try {
            String json = Jsons.mapper().writeValueAsString(state);
            writeUtf8(statePath(workspace, state.sessionId()), json);
        } catch (RuntimeException e) {
            LOG.warn("序列化工作流状态失败 ({}): {}", state.sessionId(), e.getMessage());
        }
    }

    /** 读取最近一次持久化的工作流状态快照；文件不存在或损坏时返回空。 */
    public static Optional<WorkflowState> loadState(Path workspace, String sessionId) {
        if (workspace == null || sessionId == null || sessionId.isBlank()) {
            return Optional.empty();
        }
        Path target = statePath(workspace, sessionId);
        if (!Files.isRegularFile(target)) {
            return Optional.empty();
        }
        try {
            WorkflowState state =
                Jsons.mapper().readValue(Files.readString(target, StandardCharsets.UTF_8), WorkflowState.class);
            return Optional.ofNullable(state);
        } catch (IOException | RuntimeException e) {
            LOG.debug("读取工作流状态失败 ({}): {}", target, e.getMessage());
            return Optional.empty();
        }
    }

    /** 开启全新任务时清理旧会话的工作流状态，避免旧审批态串到新任务。 */
    public static void clearState(Path workspace, String sessionId) {
        if (workspace == null || sessionId == null || sessionId.isBlank()) {
            return;
        }
        try {
            Files.deleteIfExists(statePath(workspace, sessionId));
        } catch (IOException e) {
            LOG.debug("清理旧工作流状态失败 ({}): {}", sessionId, e.getMessage());
        }
    }

    /** 持久化编码前实施计划（含任务分解、每步验证方式与用户审批状态），返回相对工作区路径。 */
    public static String savePlan(Path workspace, PlanDocument document) {
        if (workspace == null || document == null) {
            return "";
        }
        Path target = planPath(workspace, document.sessionId());
        String markdown = renderPlanMarkdown(document);
        writeUtf8(target, markdown);
        return relativePath(workspace, target);
    }

    /** 持久化独立验证记录（真实测试命令、每轮尝试退出码、失败指纹、输出摘要与终态），返回相对工作区路径。 */
    public static String saveVerification(Path workspace, VerificationDocument document) {
        if (workspace == null || document == null) {
            return "";
        }
        Path target = verificationPath(workspace, document.sessionId());
        String markdown = renderVerificationMarkdown(document);
        writeUtf8(target, markdown);
        return relativePath(workspace, target);
    }

    public static String renderPlanMarkdown(PlanDocument doc) {
        StringBuilder out = new StringBuilder();
        out.append("# 实施计划（Implementation Plan）\n\n");
        out.append("- 会话 ID：`").append(safe(doc.sessionId())).append("`\n");
        out.append("- 更新时间：").append(TIME_FMT.format(Instant.now())).append('\n');
        out.append("- 请求分类：`").append(doc.category() == null ? "UNKNOWN" : doc.category().name()).append("`");
        if (!safe(doc.categoryReason()).isBlank()) {
            out.append("（").append(safe(doc.categoryReason())).append("）");
        }
        out.append('\n');
        out.append("- 审批状态：**").append(safe(doc.approvalStatus())).append("**\n");
        if (!safe(doc.approvalFeedback()).isBlank()) {
            out.append("- 用户审批意见：").append(safe(doc.approvalFeedback())).append('\n');
        }
        if (!safe(doc.goal()).isBlank()) {
            out.append("\n## 任务目标\n\n").append(safe(doc.goal())).append('\n');
        }
        if (!safe(doc.summary()).isBlank()) {
            out.append("\n## 方案摘要\n\n").append(safe(doc.summary())).append('\n');
        }
        out.append("\n## 任务分解与每步验证方式\n\n");
        out.append("| # | 状态 | 步骤 | 验证方式 | 备注 |\n");
        out.append("|---|---|---|---|---|\n");
        List<PlanItem> items = doc.plan() == null ? List.of() : doc.plan();
        for (int i = 0; i < items.size(); i++) {
            PlanItem item = items.get(i);
            out.append("| ").append(i + 1).append(" | `").append(item.status()).append("` | ")
                .append(escapeCell(item.step())).append(" | ").append(escapeCell(item.verification())).append(" | ")
                .append(escapeCell(item.note())).append(" |\n");
        }
        if (!safe(doc.testStrategy()).isBlank()) {
            out.append("\n## 整体验证策略\n\n").append(safe(doc.testStrategy())).append('\n');
        }
        return out.toString();
    }

    public static String renderVerificationMarkdown(VerificationDocument doc) {
        return renderVerificationMarkdown(doc, buildChecklistFromDocument(doc));
    }

    public static String renderVerificationMarkdown(VerificationDocument doc,
        CompletionVerificationChecklist.Result checklist) {
        StringBuilder out = new StringBuilder();
        out.append("# 独立验证记录（Verification Report）\n\n");
        out.append("- 会话 ID：`").append(safe(doc.sessionId())).append("`\n");
        out.append("- 记录时间：").append(TIME_FMT.format(Instant.now())).append('\n');
        out.append("- 最终状态：**").append(safe(doc.finalStatus())).append("**\n");
        out.append("- 项目生态：`").append(safe(doc.ecosystem())).append("`\n");
        out.append("- 识别测试命令：`").append(safe(doc.detectedCommand())).append("`\n");
        out.append("- 仓库已有测试：").append(doc.hasExistingTests() ? "是" : "否（需先补测）").append('\n');
        if (checklist != null) {
            out.append('\n').append(checklist.formatMarkdown()).append('\n');
        }
        if (doc.changedFiles() != null && !doc.changedFiles().isEmpty()) {
            out.append("\n## 变更文件\n\n");
            for (String path : doc.changedFiles()) {
                out.append("- `").append(path).append("`\n");
            }
        }
        out.append("\n## 验证执行轨迹\n\n");
        List<VerificationAttempt> attempts = doc.attempts() == null ? List.of() : doc.attempts();
        if (attempts.isEmpty()) {
            out.append("_尚未执行测试命令。_\n");
        } else {
            for (VerificationAttempt attempt : attempts) {
                out.append("### 第 ").append(attempt.attempt()).append(" 轮：`").append(safe(attempt.command()))
                    .append("` → exit ").append(attempt.exitCode()).append(attempt.passed() ? "（通过）" : "（失败）")
                    .append("\n\n");
                if (!safe(attempt.failureFingerprint()).isBlank()) {
                    out.append("- 失败指纹：`").append(attempt.failureFingerprint()).append("`\n");
                }
                if (!safe(attempt.summary()).isBlank()) {
                    out.append("- 摘要：").append(attempt.summary()).append('\n');
                }
                if (!safe(attempt.outputExcerpt()).isBlank()) {
                    out.append("\n```text\n").append(attempt.outputExcerpt().strip()).append("\n```\n\n");
                }
            }
        }
        return out.toString();
    }

    private static CompletionVerificationChecklist.Result buildChecklistFromDocument(VerificationDocument doc) {
        if (doc == null) {
            return null;
        }
        List<String> checks = new ArrayList<>();
        TestFailureClassifier.Classification latestFailure = null;
        if (doc.attempts() != null) {
            for (VerificationAttempt attempt : doc.attempts()) {
                String cmd = safe(attempt.command());
                String check = cmd + " → exit " + attempt.exitCode();
                if (!attempt.passed() && attempt.exitCode() == 0) {
                    check = cmd + " → TEST_REPORT_FAILED（" + safe(attempt.summary()) + "）";
                }
                checks.add(check);
                if (!attempt.passed()) {
                    latestFailure = TestFailureClassifier.classify("", check,
                        safe(attempt.summary()) + "\n" + safe(attempt.outputExcerpt()), List.of());
                }
            }
        }
        return CompletionVerificationChecklist.evaluate(CompletionVerificationChecklist.Input.builder()
            .changedFiles(doc.changedFiles()).verificationChecks(checks).latestFailure(latestFailure).build());
    }

    private static void writeUtf8(Path target, String content) {
        try {
            FileTrees.writeAtomic(target, content);
        } catch (IOException e) {
            LOG.warn("写入工作流追溯文件失败 ({}): {}", target, e.getMessage());
        }
    }

    private static String relativePath(Path workspace, Path target) {
        try {
            return workspace.toAbsolutePath().normalize().relativize(target.toAbsolutePath().normalize()).toString()
                .replace('\\', '/');
        } catch (IllegalArgumentException e) {
            LOG.debug("无法计算相对路径 ({}): {}", target, e.getMessage());
            return target.toString().replace('\\', '/');
        }
    }

    private static String sanitizeSessionId(String sessionId) {
        if (sessionId == null || sessionId.isBlank()) {
            return "default";
        }
        String cleaned = sessionId.strip().replaceAll("[^a-zA-Z0-9._-]", "_");
        if (cleaned.isEmpty() || ".".equals(cleaned) || "..".equals(cleaned)) {
            return "default";
        }
        return cleaned.toLowerCase(Locale.ROOT);
    }

    private static String safe(String value) {
        return value == null ? "" : value.strip();
    }

    private static String escapeCell(String value) {
        return safe(value).replace("|", "\\|").replace("\r\n", " ").replace('\n', ' ');
    }
}
