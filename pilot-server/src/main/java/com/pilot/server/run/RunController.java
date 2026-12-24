package com.pilot.server.run;

import java.nio.file.Path;
import java.util.List;
import java.util.UUID;

import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import com.pilot.kit.util.Checks;
import com.pilot.server.workspace.ChangeService;
import com.pilot.server.workspace.RunSnapshotService;

/**
 * 运行控制接口：取消执行、暂停任务、查看本轮文件改动与按快照回滚。
 */
@RestController
@RequestMapping("/api/runs")
public class RunController {

    private final RunStarter runStarter; // 运行控制与工作区锁入口
    private final RunSnapshotService snapshots; // 运行前后文件快照服务
    private final ChangeService changes; // 实时工作区差异计算服务

    public RunController(RunStarter runStarter, RunSnapshotService snapshots, ChangeService changes) {
        this.runStarter = Checks.isNotNull(runStarter, "RunStarter 不能为空");
        this.snapshots = Checks.isNotNull(snapshots, "RunSnapshotService 不能为空");
        this.changes = Checks.isNotNull(changes, "ChangeService 不能为空");
    }

    @PostMapping("/{runId}/cancel")
    public CancelResponse cancel(@PathVariable String runId) {
        boolean cancelled = runStarter.cancel(runId);
        Checks.isTrue(cancelled,
            () -> new ResponseStatusException(HttpStatus.NOT_FOUND, "run not found or already finished: " + runId));
        return new CancelResponse(runId, true);
    }

    @PostMapping("/{runId}/pause")
    public CancelResponse pause(@PathVariable String runId) {
        Checks.isTrue(runStarter.pause(runId), () -> new ResponseStatusException(HttpStatus.CONFLICT, "任务已结束或正在暂停"));
        return new CancelResponse(runId, true);
    }

    /** 优先读取运行结束时保存的逐行差异；运行尚未结束时回退读取当前快照元信息。 */
    @GetMapping("/{runId}/changes")
    public ChangeService.RunChangeReport changes(@PathVariable String runId,
        @RequestParam(name = "summary", defaultValue = "false") boolean summary) {
        try {
            ChangeService.RunChangeReport report = resolveRunChangeReport(runId);
            if (!summary) return report;
            List<ChangeService.RunFileChange> files = report.files().stream()
                .map(file -> file.diff() == null || file.diff().isEmpty() ? file : new ChangeService.RunFileChange(
                    file.path(), file.status(), file.added(), file.removed(), null, file.note(), file.countsKnown()))
                .toList();
            return new ChangeService.RunChangeReport(report.runId(), report.workspace(), report.gitRepository(), files,
                report.added(), report.removed(), report.truncated(), report.error(), report.snapshot());
        } catch (RuntimeException e) {
            throw new ResponseStatusException(HttpStatus.INTERNAL_SERVER_ERROR, e.getMessage());
        }
    }

    /** 把该次运行改过的文件还原成运行前的内容，并删除本次新建的文件。 */
    @PostMapping("/{runId}/rollback")
    public RunSnapshotService.RollbackReport rollback(@PathVariable String runId) {
        RunSnapshotService.SnapshotMeta meta = Checks.isNotNull(snapshots.meta(runId),
            () -> new ResponseStatusException(HttpStatus.NOT_FOUND, "没有该运行的回滚快照: " + runId));
        String operationId = "restore_" + UUID.randomUUID();
        Path workspace = Path.of(meta.workspace());
        Checks.isTrue(runStarter.lockWorkspace(operationId, workspace),
            () -> new ResponseStatusException(HttpStatus.CONFLICT, "工作区仍有任务在运行，请结束后再回滚"
                + runStarter.workspaceOccupant(workspace).map(name -> "；占用方：" + name).orElse("")));
        try {
            return snapshots.rollback(runId);
        } catch (IllegalArgumentException e) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, e.getMessage());
        } catch (RuntimeException e) {
            throw new ResponseStatusException(HttpStatus.INTERNAL_SERVER_ERROR, e.getMessage());
        } finally {
            runStarter.abandon(operationId);
        }
    }

    private ChangeService.RunChangeReport resolveRunChangeReport(String runId) {
        ChangeService.RunChangeReport report = snapshots.changes(runId);
        if (report != null) return report;
        RunSnapshotService.SnapshotMeta meta = snapshots.meta(runId);
        if (meta == null || !runId.equals(meta.runId())) {
            return new ChangeService.RunChangeReport(runId, null, false, List.of(), 0, 0, false);
        }
        return changes.inspectRun(runId, Path.of(meta.workspace()),
            meta.files().stream().map(RunSnapshotService.SnapshotEntry::path).toList());
    }

    public record CancelResponse(String runId, boolean accepted) {
    }
}
