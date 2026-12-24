package com.pilot.core.flow;

import com.pilot.core.flow.WorkflowGuard.RequestCategory;
import com.pilot.core.plan.PlanItem;
import com.pilot.core.util.FileTrees;
import com.pilot.core.verify.CompletionVerificationChecklist;
import com.pilot.core.verify.TestFailureClassifier;
import com.pilot.kit.wire.Jsons;
import lombok.extern.slf4j.Slf4j;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * 工作区可追溯流程记录存储：将计划文档、独立验证报告与阶段快照持久化到 {@code <workspace>/.pilot/workflows/<sessionId>/}
 */
@Slf4j
public final class WorkflowRecordStore {

    private static final DateTimeFormatter TIME_FMT =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss z").withZone(ZoneId.systemDefault()); // 记录时间戳格式

    public record PlanDocument(String sessionId, String goal, RequestCategory category, String categoryReason,
                               String summary, String testStrategy, List<PlanItem> plan, String approvalStatus,
                               String approvalFeedback) {
    }

    public record VerificationAttempt(int attempt, String command, int exitCode, boolean passed,
                                      String failureFingerprint, String summary, String outputExcerpt) {
    }

    public record VerificationDocument(String sessionId, String goal, String ecosystem, String detectedCommand,
                                       boolean hasExistingTests, List<String> changedFiles,
                                       List<VerificationAttempt> attempts, String finalStatus) {
    }

    /**
     * 持久化到工作区的阶段状态快照，用于跨续跑与服务重启后恢复已审批实施态
     */
    public record WorkflowState(String sessionId, String phase, String category, String categoryReason, String summary,
                                String testStrategy, String approvalFeedback, String persistedPlanPath,
                                String updatedAt) {
    }

    private WorkflowRecordStore() {
    }

    public static Path workflowDir(Path workspace, String sessionId) {
        return FileTrees.workflowDir(workspace, sessionId);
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

    /**
     * 原子落盘工作流状态快照
     */
    public static void saveState(Path workspace, WorkflowState state) {
        if (workspace == null || state == null) {
            return;
        }
        try {
            String json = Jsons.mapper().writeValueAsString(state);
            writeUtf8(statePath(workspace, state.sessionId()), json);
        } catch (RuntimeException e) {
            log.warn("序列化工作流状态失败 ({}): {}", state.sessionId(), e.getMessage());
        }
    }

    /**
     * 读取最近一次持久化的工作流状态快照；文件不存在或损坏时返回空
     */
    public static Optional<WorkflowState> loadState(Path workspace, String sessionId) {
        if (workspace == null || sessionId == null || sessionId.isBlank()) {
            return Optional.empty();
        }

        // 文件不存在说明是全新会话，直接返回空而不是抛异常
        Path target = statePath(workspace, sessionId);
        if (!Files.isRegularFile(target)) {
            return Optional.empty();
        }

        // 反序列化损坏的旧文件时兜底降级为空，避免单个坏 JSON 把整个续跑卡死
        try {
            WorkflowState state =
                    Jsons.mapper().readValue(Files.readString(target, StandardCharsets.UTF_8), WorkflowState.class);
            return Optional.ofNullable(state);
        } catch (IOException | RuntimeException e) {
            log.debug("读取工作流状态失败 ({}): {}", target, e.getMessage());
            return Optional.empty();
        }
    }

    /**
     * 开启全新任务时清理旧会话的工作流状态，避免旧审批态串到新任务
     */
    public static void clearState(Path workspace, String sessionId) {
        if (workspace == null || sessionId == null || sessionId.isBlank()) {
            return;
        }
        try {
            Files.deleteIfExists(statePath(workspace, sessionId));
        } catch (IOException e) {
            log.debug("清理旧工作流状态失败 ({}): {}", sessionId, e.getMessage());
        }
    }

    /**
     * 持久化编码前实施计划（含任务分解、每步验证方式与审批状态），返回相对工作区路径
     */
    public static String savePlan(Path workspace, PlanDocument document) {
        if (workspace == null || document == null) {
            return "";
        }
        Path target = planPath(workspace, document.sessionId());
        writeUtf8(target, renderPlanMarkdown(document));
        return relativePath(workspace, target);
    }

    /**
     * 持久化独立验证记录（真实测试命令、退出码、失败指纹与终态），返回相对工作区路径
     */
    public static String saveVerification(Path workspace, VerificationDocument document) {
        if (workspace == null || document == null) {
            return "";
        }
        Path target = verificationPath(workspace, document.sessionId());
        writeUtf8(target, renderVerificationMarkdown(document));
        return relativePath(workspace, target);
    }

    /**
     * 把实施计划对象渲染成可读的 Markdown 文档，供落盘和界面计划面板共用
     */
    public static String renderPlanMarkdown(PlanDocument doc) {
        // 先拼文档元信息和审批状态头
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

        // 输出带验证方式与备注的任务分解表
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

    /**
     * 渲染独立验证报告 Markdown（自动根据文档里的验证记录推算交付清单）
     */
    public static String renderVerificationMarkdown(VerificationDocument doc) {
        return renderVerificationMarkdown(doc, buildChecklistFromDocument(doc));
    }

    /**
     * 渲染独立验证报告 Markdown，拼出项目生态、交付清单、变更文件和每轮测试轨迹
     */
    public static String renderVerificationMarkdown(VerificationDocument doc,
                                                    CompletionVerificationChecklist.Result checklist) {
        // 先写报告头、生态识别结果、交付清单与变更文件清单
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
        appendChangedFiles(out, doc.changedFiles());

        // 逐轮输出验证命令执行结果与失败摘要
        out.append("\n## 验证执行轨迹\n\n");
        List<VerificationAttempt> attempts = doc.attempts() == null ? List.of() : doc.attempts();
        if (attempts.isEmpty()) {
            out.append("_尚未执行测试命令。_\n");
            return out.toString();
        }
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
        return out.toString();
    }

    /**
     * 把变更文件列表追加到验证报告末尾，列表为空时整节省略
     */
    private static void appendChangedFiles(StringBuilder out, List<String> changedFiles) {
        if (changedFiles == null || changedFiles.isEmpty()) return;
        out.append("\n## 变更文件\n\n");
        for (String path : changedFiles) {
            out.append("- `").append(path).append("`\n");
        }
    }

    /**
     * 根据验证文档里的逐轮尝试记录，反推出交付前验证清单评估结果
     */
    private static CompletionVerificationChecklist.Result buildChecklistFromDocument(VerificationDocument doc) {
        if (doc == null) return null;

        // 逐轮汇总验证命令和最近一次失败分类，特别处理“退出码为 0 但测试报告判失败”的隐蔽情况
        List<String> checks = new ArrayList<>();
        TestFailureClassifier.Classification latestFailure = null;
        List<VerificationAttempt> attempts = doc.attempts() == null ? List.of() : doc.attempts();
        for (VerificationAttempt attempt : attempts) {
            String cmd = safe(attempt.command());
            String check = !attempt.passed() && attempt.exitCode() == 0
                    ? cmd + " → TEST_REPORT_FAILED（" + safe(attempt.summary()) + "）"
                    : cmd + " → exit " + attempt.exitCode();
            checks.add(check);
            if (attempt.passed()) continue;
            latestFailure = TestFailureClassifier.classify("", check,
                    safe(attempt.summary()) + "\n" + safe(attempt.outputExcerpt()), List.of());
        }

        // 把汇总后的改动文件和检查记录交给统一清单评估器打分
        return CompletionVerificationChecklist.evaluate(CompletionVerificationChecklist.Input.builder()
                .changedFiles(doc.changedFiles())
                .verificationChecks(checks)
                .latestFailure(latestFailure)
                .build());
    }

    /**
     * 原子写入 UTF-8 追溯文件，写失败只打告警不中断主流程
     */
    private static void writeUtf8(Path target, String content) {
        try {
            FileTrees.writeAtomic(target, content);
        } catch (IOException e) {
            log.warn("写入工作流追溯文件失败 ({}): {}", target, e.getMessage());
        }
    }

    /**
     * 计算目标文件相对工作区的正斜杠路径；跨盘符无法相对化时退回原路径
     */
    private static String relativePath(Path workspace, Path target) {
        try {
            return workspace.toAbsolutePath().normalize()
                    .relativize(target.toAbsolutePath().normalize())
                    .toString()
                    .replace('\\', '/');
        } catch (IllegalArgumentException e) {
            log.debug("无法计算相对路径 ({}): {}", target, e.getMessage());
            return target.toString().replace('\\', '/');
        }
    }

    private static String safe(String value) {
        return value == null ? "" : value.strip();
    }

    private static String escapeCell(String value) {
        return safe(value).replace("|", "\\|").replace("\r\n", " ").replace('\n', ' ');
    }
}
