package com.pilot.server.maintenance;

import java.util.List;
import java.util.Map;

import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import com.pilot.core.contract.Contracts;
import com.pilot.core.contract.Contracts.Contract;
import com.pilot.core.exec.ExecutionBackends;
import com.pilot.kit.util.Checks;
import com.pilot.server.compat.PluginCompatService;
import com.pilot.server.maintenance.backup.BackupService;
import com.pilot.server.store.DataMaintenance;
import com.pilot.server.store.StorageHealthService;

/**
 * 运维接口：暴露备份、保留策略、存储健康、执行隔离状态与插件兼容体检，不涉及会话内容本身。
 */
@RestController
@RequestMapping("/api/maintenance")
public class MaintenanceController {

    private final BackupService backups; // 数据备份与核验服务
    private final RetentionService retention; // 数据保留与配额清理服务
    private final ExecutionBackends.Selection execution; // 当前执行后端隔离状态
    private final PluginCompatService plugins; // 插件升级兼容性检查服务
    private final StorageHealthService storageHealth; // 存储健康状态快照服务

    public MaintenanceController(BackupService backups, RetentionService retention,
        ExecutionBackends.Selection execution, PluginCompatService plugins, StorageHealthService storageHealth) {
        this.backups = backups;
        this.retention = retention;
        this.execution = execution;
        this.plugins = Checks.isNotNull(plugins, "plugins 不能为空");
        this.storageHealth = Checks.isNotNull(storageHealth, "storageHealth 不能为空");
    }

    @GetMapping("/status")
    public Status status() {
        BackupService.Status status = backups.status();
        var usage = retention.snapshotUsage();
        return new Status(status, retention.retentionDays(), retention.attachmentsDays(), retention.snapshotsMaxMb(),
            usage.bytes(), usage.runCount(), storageHealth.snapshot(), execution.describe(), execution.isolated(),
            execution.degraded(), execution.reason());
    }

    /** 升级前只读体检：列出本次变化影响的插件与 Markdown 报告，不启动 MCP 服务或修改配置。 */
    @GetMapping("/plugin-compat")
    public PluginCompatService.Report pluginCompat(@RequestParam(name = "session", required = false) String session) {
        return plugins.inspect(session);
    }

    /** 暴露核心当前发布的契约表，便于插件核对自身声明的契约版本。 */
    @GetMapping("/contracts")
    public ContractCatalogue contracts() {
        return new ContractCatalogue(Contracts.publishedContracts(), Contracts.catalogue());
    }

    public record ContractCatalogue(List<Contract> contracts, Map<String, String> catalogue) {
    }

    @PostMapping("/backup")
    public BackupService.BackupReport backup() {
        return backups.backup();
    }

    @PostMapping("/backup/verify")
    public BackupService.VerificationReport verifyBackup() {
        return backups.verifyLatestBackup();
    }

    /** 已有维护操作在运行时返回冲突，防止同时清理同一批数据。 */
    @PostMapping("/purge")
    public RetentionService.PurgeReport purge() {
        try {
            return retention.purgeNow();
        } catch (DataMaintenance.Busy e) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, e.getMessage());
        }
    }

    public record Status(BackupService.Status backup, int retentionDays, int attachmentsDays, long snapshotsMaxMb,
        long snapshotBytes, int snapshotRuns, StorageHealthService.Snapshot storage, String executionIsolation,
        boolean isolated, boolean degraded, String degradedReason) {
    }
}
