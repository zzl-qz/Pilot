package com.pilot.core.tool.file;

import com.pilot.core.message.ToolCall;
import com.pilot.core.message.ToolNames;
import com.pilot.core.tool.BoundTool;
import com.pilot.core.tool.SnapshotSink;
import com.pilot.core.tool.ToolPaths;
import com.pilot.core.tool.ToolResult;
import com.pilot.core.tool.UnifiedDiffAdapter;
import com.pilot.core.tool.WritesFiles;
import com.pilot.core.tool.file.ApplyPatchPlanner.PatchException;
import com.pilot.core.tool.file.ApplyPatchPlanner.PlannedStep;
import com.pilot.core.tool.file.ApplyPatchTransaction.CommitOutcome;
import com.pilot.core.tool.file.PatchParser.Kind;
import com.pilot.core.tool.file.PatchParser.Operation;
import com.pilot.core.tool.runtime.EditOscillationTracker;
import com.pilot.core.tool.runtime.ReadGuard;
import com.pilot.core.workspace.PathValidator;
import com.pilot.kit.schema.Param;
import com.pilot.kit.tool.ToolMeta;
import com.pilot.kit.util.Checks;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * 跨文件补丁工具：支持 Codex V4A 与标准 Unified/Git Diff，全量内存校验通过后原子落盘并附带修改后预览与语法诊断
 */
@ToolMeta(name = ToolNames.APPLY_PATCH)
public class ApplyPatchTool extends BoundTool<ApplyPatchTool.Args> implements WritesFiles {

    public record Args(@Param(
            desc = "完整补丁文本，支持 Codex V4A（*** Begin Patch...*** End Patch）及标准 Unified/Git Diff（--- a/... +++ b/...）") String patch) {
    }

    private final PathValidator paths; // 工作区路径边界校验器
    private final PostEditDiagnostics diagnostics; // 写后增量诊断钩子
    private final EditOscillationTracker oscillationTracker; // 来回振荡与连续补丁失败追踪器
    private final ApplyPatchPlanner planner; // 补丁内存规划与校验器
    private final ApplyPatchTransaction transaction; // 补丁原子落盘与回滚执行器

    public ApplyPatchTool(PathValidator paths, SnapshotSink snapshots, ReadGuard reads) {
        this(paths, snapshots, reads, PostEditDiagnostics.none());
    }

    public ApplyPatchTool(PathValidator paths, SnapshotSink snapshots, ReadGuard reads,
            PostEditDiagnostics diagnostics) {
        this(paths, snapshots, reads, diagnostics, EditOscillationTracker.forGuard(reads));
    }

    public ApplyPatchTool(PathValidator paths, SnapshotSink snapshots, ReadGuard reads, PostEditDiagnostics diagnostics,
            EditOscillationTracker oscillationTracker) {
        super(Args.class);
        this.paths = Checks.isNotNull(paths, "路径校验器不能为空");
        SnapshotSink checkedSnapshots = Checks.isNotNull(snapshots, "快照接收器不能为空");
        ReadGuard effectiveReads = reads == null ? ReadGuard.allowAll() : reads;
        this.diagnostics = diagnostics == null ? PostEditDiagnostics.none() : diagnostics;
        this.oscillationTracker = oscillationTracker == null ? EditOscillationTracker.forGuard(reads)
                : oscillationTracker;
        this.planner = new ApplyPatchPlanner(this.paths, effectiveReads);
        this.transaction = new ApplyPatchTransaction(this.paths, checkedSnapshots, effectiveReads);
    }

    @Override
    public String execute(Args args) {
        return executeResult(args).text();
    }

    /** 工具主入口：归一化补丁 -> 全量内存规划校验 -> 采基线并原子落盘 -> 拼修改后预览、语法诊断与振荡警告 */
    @Override
    protected ToolResult executeResult(Args args) {
        String patch = args == null ? null : args.patch();
        if (patch == null || patch.isBlank()) {
            return ToolResult.text("ERROR: 缺少参数 patch");
        }

        // 1. 归一化 Unified/Git Diff 并解析为文件级补丁操作序列
        List<Operation> operations;
        try {
            operations = new PatchParser(UnifiedDiffAdapter.normalize(patch)).parse();
        } catch (IllegalArgumentException e) {
            return ToolResult.text("ERROR: 补丁格式错误：" + e.getMessage());
        }

        // 2. 在内存中完成全部路径、新鲜度与 hunk 唯一定位规划，失败零落盘
        List<PlannedStep> plan;
        try {
            plan = planner.plan(operations);
        } catch (PatchException e) {
            return ToolResult.text(formatPatchFailure(e));
        } catch (IllegalArgumentException e) {
            return ToolResult.text(formatPlanError(e.getMessage()));
        } catch (RuntimeException e) {
            return ToolResult.text("ERROR: " + e.getMessage());
        } catch (IOException e) {
            return ToolResult.text(formatPlanError("读取失败: " + e.getMessage()));
        }

        // 3. 采集写前诊断基线并执行事务落盘，失败自动回滚
        List<Path> writtenTargets = new ArrayList<>();
        List<FastSyntaxDiagnostics.FileDelta> syntaxDeltas = new ArrayList<>();
        for (PlannedStep step : plan) {
            if (step.getKind() == Kind.ADD) {
                writtenTargets.add(step.getFile());
            } else if (step.getKind() == Kind.UPDATE) {
                writtenTargets.add(step.getTarget() != null ? step.getTarget() : step.getFile());
            }
            if (step.getPayload().getSyntaxDelta() != null) {
                syntaxDeltas.add(step.getPayload().getSyntaxDelta());
            }
        }
        Object diagBaseline = PostEditDiagnostics.captureBaselineSafe(diagnostics, writtenTargets);
        CommitOutcome outcome = transaction.commit(plan);
        if (outcome.isFailed()) {
            return outcome.getFailureResult();
        }

        // 4. 汇总修改后预览、增量语法诊断与振荡告警
        String text = finalizeCommitted(outcome.getCommitted(), outcome.getApplied(), writtenTargets, syntaxDeltas,
                diagBaseline);
        return new ToolResult(text, outcome.getChanged(), List.of());
    }

    @Override
    public String changedPath(ToolCall call) {
        return null;
    }

    @Override
    public Map<String, Object> approvalBinding(Map<String, Object> args) {
        return ApprovalDiffPreview.forPatch(args);
    }

    @Override
    public List<String> writtenPaths(Map<String, Object> args) {
        Object patch = args == null ? null : args.get("patch");
        return patch instanceof String value ? ToolPaths.fromPatch(UnifiedDiffAdapter.normalize(value)) : List.of();
    }

    @Override
    public boolean confirm(Map<String, Object> args) {
        Object patch = args == null ? null : args.get("patch");
        if (!(patch instanceof String raw) || raw.isBlank()) {
            return false;
        }
        String normalized = UnifiedDiffAdapter.normalize(raw);
        if (ToolPaths.fromPatch(normalized).stream().anyMatch(path -> FileWriteTool.isSensitiveTarget(paths, path))) {
            return true;
        }
        // 同时用 PatchParser 复核归一化后的原始路径，防止超长填充路径或标准 Unified Diff 绕过审批门禁
        try {
            return hasSensitiveOperation(new PatchParser(normalized).parse());
        } catch (RuntimeException ignored) {
            return false;
        }
    }

    private boolean hasSensitiveOperation(List<Operation> ops) {
        for (Operation op : ops) {
            if (FileWriteTool.isSensitiveTarget(paths, op.path())
                    || (op.moveTo() != null && FileWriteTool.isSensitiveTarget(paths, op.moveTo()))) {
                return true;
            }
        }
        return false;
    }

    private String formatPatchFailure(PatchException e) {
        String errorText = formatPlanError(e.getMessage());
        if (e.getFailedFile() == null) return errorText;
        int failures = oscillationTracker.recordPatchFailure(e.getFailedFile());
        if (failures < EditOscillationTracker.PATCH_FAILURE_WARN_THRESHOLD) return errorText;
        return errorText + "\n"
                + EditOscillationTracker.formatPatchFailureWarning(e.getDisplayPath(), failures, e.getHintLine());
    }

    /** 汇总已落盘步骤的修改后代码预览、增量语法/LSP 诊断，以及反复来回改动的振荡告警 */
    private String finalizeCommitted(List<PlannedStep> committed, List<String> applied, List<Path> writtenTargets,
            List<FastSyntaxDiagnostics.FileDelta> syntaxDeltas, Object diagBaseline) {
        // 1. 维护每个文件的振荡追踪状态，并收集所有 UPDATE 文件的修改后预览目标
        List<ExactEditBatch.PreviewTarget> previewTargets = new ArrayList<>(committed.size());
        List<String> oscillatingPaths = new ArrayList<>();
        for (PlannedStep step : committed) {
            if (step.getKind() == Kind.DELETE || step.getKind() == Kind.ADD) {
                oscillationTracker.clear(step.getFile());
                continue;
            }
            if (step.getKind() != Kind.UPDATE) {
                continue;
            }
            FastSyntaxDiagnostics.FileDelta delta = step.getPayload().getSyntaxDelta();
            if (delta == null) {
                continue;
            }
            if (step.getTarget() != null) {
                oscillationTracker.clear(step.getFile());
            }
            Path effectiveTarget = step.getTarget() != null ? step.getTarget() : step.getFile();
            if (oscillationTracker.recordEdit(effectiveTarget, delta.beforeText(), delta.afterText())) {
                oscillatingPaths.add(delta.displayPath());
            }
            previewTargets.add(new ExactEditBatch.PreviewTarget(delta.displayPath(), delta.afterText(),
                    step.getPayload().getPostEditRanges()));
        }

        // 2. 拼接修改后行号预览、快速语法与内联诊断，最后追加振荡提醒
        String preview = ExactEditFormatter.formatMultiFilePostEditPreview(previewTargets);
        String baseText = "已应用补丁（" + committed.size() + " 个文件）：\n" + String.join("\n", applied)
                + (preview.isEmpty() ? "" : "\n" + preview);
        String text = FastSyntaxDiagnostics.appendWithPostEdit(baseText, diagnostics, writtenTargets, syntaxDeltas,
                diagBaseline);
        if (oscillatingPaths.isEmpty()) {
            return text;
        }
        StringBuilder out = new StringBuilder(text);
        for (String path : oscillatingPaths) {
            out.append('\n').append(EditOscillationTracker.formatWarning(path));
        }
        return out.toString();
    }

    private static String formatPlanError(String detail) {
        String message = detail == null ? "" : detail.strip();
        String sep = message.endsWith("。") || message.endsWith(".") ? "" : "。";
        return "ERROR: " + message + sep + "补丁未应用，文件均未修改。";
    }
}
