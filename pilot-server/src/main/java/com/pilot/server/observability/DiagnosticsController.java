package com.pilot.server.observability;

import java.nio.charset.StandardCharsets;
import java.util.List;

import org.springframework.http.CacheControl;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import com.pilot.core.session.SessionService;
import com.pilot.core.session.model.Session;
import com.pilot.kit.util.Checks;
import com.pilot.server.run.RecoveryReportService;
import com.pilot.server.run.RunStateTracker;
import com.pilot.server.session.lookup.SessionLookup;
import com.pilot.server.validation.ValidationEvidence;
import com.pilot.server.validation.ValidationLedger;

/**
 * 任务诊断、校验证据与脱敏诊断包导出接口，所有外发文本均已脱敏。
 */
@RestController
@RequestMapping("/api")
public class DiagnosticsController {

    private final SessionService sessions; // 会话管理服务
    private final TaskDiagnosticsService diagnostics; // 会话诊断汇总服务
    private final DiagnosticsExportService exporter; // 脱敏诊断包导出服务
    private final RecoveryReportService recovery; // 启动恢复报告服务
    private final RunStateTracker runStates; // 运行实例与检查点追踪器

    public DiagnosticsController(SessionService sessions, TaskDiagnosticsService diagnostics,
        DiagnosticsExportService exporter, RecoveryReportService recovery, RunStateTracker runStates) {
        this.sessions = Checks.isNotNull(sessions, "sessions 不能为空");
        this.diagnostics = Checks.isNotNull(diagnostics, "diagnostics 不能为空");
        this.exporter = Checks.isNotNull(exporter, "exporter 不能为空");
        this.recovery = Checks.isNotNull(recovery, "recovery 不能为空");
        this.runStates = Checks.isNotNull(runStates, "runStates 不能为空");
    }

    /** 指定会话就先确认它存在，诊断内容只供下载，不在浏览器里缓存。 */
    @GetMapping(value = "/diagnostics/export", produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<byte[]> export(@RequestParam(required = false) String sessionId) {
        if (sessionId != null && !sessionId.isBlank()) {
            requireSession(sessionId.trim());
        }
        DiagnosticsExportService.ExportResult result = exporter.export(sessionId);
        return ResponseEntity.ok().contentType(new MediaType(MediaType.APPLICATION_JSON, StandardCharsets.UTF_8))
            .cacheControl(CacheControl.noStore()).header(HttpHeaders.CONTENT_DISPOSITION,
                ContentDisposition.attachment().filename(result.filename()).build().toString())
            .body(result.payload());
    }

    @GetMapping("/diagnostics/environment")
    public DiagnosticsExportService.RuntimeEnvironment environment() {
        return exporter.environment();
    }

    @GetMapping("/sessions/{id}/diagnostics")
    public TaskDiagnosticsService.Diagnostics diagnose(@PathVariable String id) {
        requireSession(id);
        return diagnostics.diagnose(id);
    }

    /** 查询最近一次校验证据是否仍覆盖当前产物。 */
    @GetMapping("/sessions/{id}/validation")
    public ValidationView validation(@PathVariable String id) {
        Session session = requireSession(id);
        return diagnostics.validationView(session);
    }

    @GetMapping("/recovery")
    public RecoveryReportService.Snapshot recovery() {
        RecoveryReportService.Snapshot snapshot = recovery.latest();
        return new RecoveryReportService.Snapshot(snapshot.recoveredAt(), runStates.instanceId(), snapshot.entries(),
            snapshot.note(), snapshot.completed());
    }

    public record ValidationView(ValidationLedger.Report report, List<ValidationEvidence> recent) {
    }

    private Session requireSession(String id) {
        return SessionLookup.require(sessions, id);
    }
}
