package com.pilot.server.maintenance;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.locks.ReentrantLock;
import java.util.stream.Stream;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import com.pilot.core.session.SessionService;
import com.pilot.core.session.model.Session;
import com.pilot.kit.util.Checks;
import com.pilot.server.attachment.AttachmentReferences;
import com.pilot.server.attachment.AttachmentService;
import com.pilot.server.maintenance.backup.BackupService;
import com.pilot.server.run.RunRegistry;
import com.pilot.server.store.DataMaintenance;
import com.pilot.server.store.PilotDataDir;
import com.pilot.server.store.SqliteStore;
import com.pilot.server.store.StorageHealthService;
import com.pilot.server.validation.ValidationLedger;
import com.pilot.server.workspace.RunSnapshotService;

import lombok.Getter;
import lombok.extern.slf4j.Slf4j;

/**
 * 运行期数据保留与容量配额回收服务。
 * 按天清理过期的事件审计、运行快照、trace、备份、校验证据与孤儿附件，保留会话本体不删。
 */
@Component
@Slf4j
public class RetentionService {

    private static final Duration MAINTENANCE_LOCK_WAIT = Duration.ofSeconds(2); // 手动清理抢占维护锁超时
    private static final Duration SCHEDULED_LOCK_WAIT = Duration.ofMillis(100); // 定时清理抢占维护锁超时
    private static final Duration INTERRUPTED_GRACE_WINDOW = Duration.ofHours(24); // 中断检查点快照保护宽限期
    private static final long BYTES_PER_MEGABYTE = 1024L * 1024L; // 1 MB 对应字节数

    private final int retentionDays; // 事件、快照与 trace 保留天数（0 表示关闭）
    private final int backupDays; // 历史备份保留天数（0 表示关闭）
    private final int validationDays; // 校验证据保留天数（0 表示关闭）
    private final int attachmentsDays; // 孤儿附件保留天数（0 表示关闭）
    private volatile long snapshotsMaxMb; // 快照目录容量配额上限（MB，0 表示关闭）
    private final ReentrantLock snapshotQuotaLock = new ReentrantLock(); // 快照配额回收互斥锁
    private final ObjectProvider<SqliteStore> store; // SQLite 存储提供器
    private final RunSnapshotService snapshots; // 运行快照服务
    private final BackupService backups; // 数据备份服务
    private final PilotDataDir dataDir; // 数据目录定位器
    private final SessionService sessions; // 会话管理服务
    private final AttachmentService attachments; // 附件存储服务
    private final ValidationLedger validations; // 校验证据账本
    private final RunRegistry registry; // 活跃运行注册表
    private final AttachmentReferences attachmentReferences; // 附件引用扫描器
    private final StorageHealthService storageHealth; // 存储健康状态汇报服务

    /** 各类数据的保留天数分开设置，清理时还得查哪些会话和附件正在用。 */
    public RetentionService(@Value("${pilot.retention.days:0}") int retentionDays,
        @Value("${pilot.retention.backups-days:0}") int backupDays,
        @Value("${pilot.retention.validation-days:0}") int validationDays,
        @Value("${pilot.retention.attachments-days:0}") int attachmentsDays, ObjectProvider<SqliteStore> store,
        RunSnapshotService snapshots, BackupService backups, PilotDataDir dataDir, SessionService sessions,
        AttachmentService attachments, ValidationLedger validations, RunRegistry registry,
        AttachmentReferences attachmentReferences, StorageHealthService storageHealth) {
        // 事件、备份、校验记录和附件各算各的过期时间。
        this.retentionDays = retentionDays;
        this.backupDays = backupDays;
        this.validationDays = validationDays;
        this.attachmentsDays = attachmentsDays;
        this.store = Checks.isNotNull(store, "store 不能为空");
        this.snapshots = Checks.isNotNull(snapshots, "snapshots 不能为空");
        this.backups = Checks.isNotNull(backups, "backups 不能为空");
        this.dataDir = Checks.isNotNull(dataDir, "dataDir 不能为空");
        this.sessions = Checks.isNotNull(sessions, "sessions 不能为空");
        this.attachments = Checks.isNotNull(attachments, "attachments 不能为空");
        this.validations = Checks.isNotNull(validations, "validations 不能为空");
        this.registry = Checks.isNotNull(registry, "registry 不能为空");
        this.attachmentReferences = Checks.isNotNull(attachmentReferences, "attachmentReferences 不能为空");
        this.storageHealth = Checks.isNotNull(storageHealth, "storageHealth 不能为空");
    }

    @Autowired(required = false)
    public void setSnapshotsMaxMb(@Value("${pilot.retention.snapshots-max-mb:1024}") long snapshotsMaxMb) {
        this.snapshotsMaxMb = Math.max(0L, snapshotsMaxMb);
    }

    /** 有请求正在用数据时只等一小会儿，等不到就留给下一轮清理。 */
    @Scheduled(cron = "${pilot.retention.cron:0 30 3 * * *}")
    public void scheduledPurge() {
        if (!enabled()) {
            return;
        }
        try (var ignored = dataDir.maintenance().exclusive(SCHEDULED_LOCK_WAIT)) {
            log.info("保留策略已执行：{}", purge());
        } catch (DataMaintenance.Busy e) {
            log.info("暂缓清理：{}", e.getMessage());
        } catch (RuntimeException e) {
            log.warn("保留策略执行失败", e);
        }
    }

    /** 桌面用户常在夜间关闭应用，启动后延迟并每小时按容量配额温和回收旧快照。 */
    @Scheduled(initialDelayString = "${pilot.retention.startup-delay-ms:30000}",
        fixedDelayString = "${pilot.retention.quota-interval-ms:3600000}")
    public void scheduledSnapshotQuotaCheck() {
        // 配额为零表示没设上限，不能按零字节把快照全删了。
        if (snapshotsMaxMb <= 0) {
            return;
        }
        try {
            RunSnapshotService.QuotaPurgeResult result = purgeSnapshotsToQuota();
            if (result.removedRuns() > 0) {
                log.info("快照容量配额（{} MB）已自动回收 {} 次旧运行，释放 {} MB，当前剩余 {} MB", snapshotsMaxMb, result.removedRuns(),
                    result.reclaimedBytes() / BYTES_PER_MEGABYTE, result.remainingBytes() / BYTES_PER_MEGABYTE);
            }
        } catch (DataMaintenance.Busy e) {
            log.debug("暂缓快照配额检查：{}", e.getMessage());
        } catch (RuntimeException e) {
            log.warn("快照容量配额检查失败", e);
        }
    }

    /** 按配置的容量上限立即清理超额旧快照，未启用配额时直接返回空结果。 */
    public RunSnapshotService.QuotaPurgeResult purgeSnapshotsToQuota() {
        if (snapshotsMaxMb <= 0 || !snapshotQuotaLock.tryLock()) {
            return new RunSnapshotService.QuotaPurgeResult(0, 0L, 0L);
        }
        try {
            // 仅在入口与删除前短暂校验维护窗口，绝不持全局 exclusive 写锁遍历数 GB 快照目录，
            // 避免阻塞 AgentRunService 的启动、继续与取消
            DataMaintenance.Scope probe = Checks.isNotNull(dataDir.maintenance().tryActivity(),
                () -> new DataMaintenance.Busy("存储维护正在进行，暂缓快照配额回收"));
            probe.close();
            return purgeSnapshotsToQuotaNonBlocking(store.getIfAvailable(), registry.activeRuns());
        } finally {
            snapshotQuotaLock.unlock();
        }
    }

    /** 立即按配置的保留期清理一次，未开启任何策略时直接返回零统计。 */
    public PurgeReport purgeNow() {
        try (var maintenance = dataDir.maintenance().exclusive(MAINTENANCE_LOCK_WAIT)) {
            return purge();
        }
    }

    public int retentionDays() {
        return retentionDays;
    }

    public boolean enabled() {
        return retentionDays > 0 || backupDays > 0 || validationDays > 0 || attachmentsDays > 0 || snapshotsMaxMb > 0;
    }

    public long snapshotsMaxMb() {
        return snapshotsMaxMb;
    }

    public RunSnapshotService.SnapshotUsage snapshotUsage() {
        return snapshots.snapshotUsage();
    }

    public int attachmentsDays() {
        return attachmentsDays;
    }

    /** 清理期间还可能有新任务启动，删之前再看一次正在运行的列表。 */
    private RunSnapshotService.QuotaPurgeResult purgeSnapshotsToQuotaNonBlocking(SqliteStore sqlite,
        Map<String, String> running) {
        if (snapshotsMaxMb <= 0) {
            return new RunSnapshotService.QuotaPurgeResult(0, 0L, 0L);
        }
        Set<String> initialActive = protectedQuotaRuns(sqlite, running);
        return snapshots.purgeToMaxBytes(snapshotMaxBytes(),
            runId -> initialActive.contains(runId) || registry.activeRuns().containsKey(runId),
            () -> dataDir.maintenance().tryActivity());
    }

    private RunSnapshotService.QuotaPurgeResult purgeSnapshotsToQuotaLocked(SqliteStore sqlite,
        Map<String, String> running) {
        if (snapshotsMaxMb <= 0) {
            return new RunSnapshotService.QuotaPurgeResult(0, 0L, 0L);
        }
        return snapshots.purgeToMaxBytes(snapshotMaxBytes(), protectedQuotaRuns(sqlite, running));
    }

    /** 清理快照要避开正在运行的任务，也要给刚中断的任务留出恢复时间。 */
    private Set<String> protectedQuotaRuns(SqliteStore sqlite, Map<String, String> running) {
        Set<String> activeRuns = new HashSet<>(running.keySet());
        if (sqlite != null) {
            activeRuns.addAll(sqlite.activeRunIds(Instant.now().minus(INTERRUPTED_GRACE_WINDOW)));
        }
        return activeRuns;
    }

    private long snapshotMaxBytes() {
        return snapshotsMaxMb > Long.MAX_VALUE / BYTES_PER_MEGABYTE ? Long.MAX_VALUE
            : snapshotsMaxMb * BYTES_PER_MEGABYTE;
    }

    /** 一次清理共用同一个截止时间，先把仍在运行或还能继续的会话保护起来。 */
    private PurgeReport purge() {
        Instant now = Instant.now();
        SqliteStore sqlite = store.getIfAvailable();
        var running = registry.activeRuns();
        Set<String> activeSessions = new HashSet<>(running.values());
        Instant checkpointProtectCutoff = retentionDays > 0 ? now.minus(retentionDays, ChronoUnit.DAYS)
            : (validationDays > 0 ? now.minus(validationDays, ChronoUnit.DAYS) : now.minus(INTERRUPTED_GRACE_WINDOW));
        if (sqlite != null && (retentionDays > 0 || validationDays > 0)) {
            activeSessions.addAll(sqlite.activeSessionIds(checkpointProtectCutoff));
        }

        // 1. 按天回收过期事件、关联快照与 trace 日志
        RetentionCounts retainedCounts = purgeRetentionWindow(now, sqlite, running, activeSessions);
        int snapshotRuns = retainedCounts.getSnapshotRuns();

        // 2. 按容量上限追加回收超额旧快照
        if (snapshotsMaxMb > 0) snapshotRuns += purgeSnapshotsToQuotaLocked(sqlite, running).removedRuns();

        // 3. 分别回收过期备份、校验证据与孤儿附件
        int backupCount = backupDays > 0 ? backups.purgeOlderThan(now.minus(backupDays, ChronoUnit.DAYS)) : 0;
        int validationFiles = validationDays > 0
            ? validations.purgeOlderThan(now.minus(validationDays, ChronoUnit.DAYS), activeSessions) : 0;
        AttachmentService.PurgeStats attachmentStats = purgeAttachments(now);
        int attachmentFiles = attachmentStats == null ? 0 : attachmentStats.files();
        int attachmentDirs = attachmentStats == null ? 0 : attachmentStats.dirs();
        return new PurgeReport(retainedCounts.getEvents(), snapshotRuns, retainedCounts.getTraces(), retentionDays,
            backupCount, validationFiles, backupDays, validationDays, attachmentFiles, attachmentDirs);
    }

    /** 先查清哪些历史记录还要保留，再决定对应快照和日志能不能删。 */
    private RetentionCounts purgeRetentionWindow(Instant now, SqliteStore sqlite, Map<String, String> running,
        Set<String> activeSessions) {
        if (retentionDays <= 0) return new RetentionCounts(0, 0, 0);
        Instant cutoff = now.minus(retentionDays, ChronoUnit.DAYS);
        Set<String> protectedRuns = new HashSet<>(running.keySet());
        Set<String> protectedTraces = new HashSet<>(activeSessions);
        int events = sqlite != null
            ? purgeSqliteEvents(sqlite, cutoff, running, protectedRuns, protectedTraces)
            : collectFileSessionProtections(protectedRuns, protectedTraces);
        int snapshotRuns = snapshots.purgeOlderThan(cutoff, protectedRuns);
        int traces = deleteTracesBefore(dataDir.file("traces"), cutoff, protectedTraces);
        return new RetentionCounts(events, snapshotRuns, traces);
    }

    /** 清完旧事件还要反查剩余事件，避免点开历史时找不到它引用的文件。 */
    private int purgeSqliteEvents(SqliteStore sqlite, Instant cutoff, Map<String, String> running,
        Set<String> protectedRuns, Set<String> protectedTraces) {
        protectedRuns.addAll(sqlite.activeRunIds(cutoff));
        int events = sqlite.deleteEventsBefore(cutoff, Set.copyOf(running.values()));
        var retained = sqlite.retainedEventReferences();
        protectedRuns.addAll(retained.runs());
        protectedTraces.addAll(retained.sessions());
        if (events > 0) sqlite.checkpoint();
        return events;
    }

    /** 用文件存储时保留会话历史引用的快照，事件删除数记为零。 */
    private int collectFileSessionProtections(Set<String> protectedRuns, Set<String> protectedTraces) {
        for (Session session : sessions.list()) {
            var history = sessions.events(session.id());
            history.forEach(event -> protectedRuns.add(event.runId()));
            if (!history.isEmpty()) protectedTraces.add(session.id());
        }
        return 0;
    }

    /** 附件可能被其他会话引用，清理时也要保留这些附件原来所属的目录。 */
    private AttachmentService.PurgeStats purgeAttachments(Instant now) {
        if (attachmentsDays <= 0) return null;
        Set<String> retained = new HashSet<>(sessions.list().stream().map(Session::id).toList());
        retained.addAll(attachmentReferences.retainedOwners());
        return attachments.purge(now.minus(attachmentsDays, ChronoUnit.DAYS), retained);
    }

    /** 只数真正删掉的日志，读目录失败时把问题记到存储状态里。 */
    private int deleteTracesBefore(Path directory, Instant cutoff, Set<String> protectedSessions) {
        if (!Files.isDirectory(directory)) return 0;
        List<Path> files;
        // 先收集这一层的普通文件，不跟着链接清理到别的目录。
        try (Stream<Path> entries = Files.list(directory)) {
            files = entries.filter(path -> Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)).toList();
        } catch (IOException e) {
            log.warn("遍历数据目录失败: {}", directory, e);
            storageHealth.markDegraded("retention", e.getMessage());
            return 0;
        }
        int removed = 0;
        // 是否过期还得逐个看，有些老会话仍在使用。
        for (Path file : files) {
            if (deleteTraceIfExpired(file, cutoff, protectedSessions)) removed++;
        }
        return removed;
    }

    /** 一个会话可能有多份日志，原文件和带后缀的分片都要保留。 */
    private boolean deleteTraceIfExpired(Path file, Instant cutoff, Set<String> protectedSessions) {
        try {
            String name = file.getFileName().toString();
            boolean protectedFile = protectedSessions.stream()
                .anyMatch(session -> name.equals(session + ".jsonl") || name.startsWith(session + "-"));
            if (protectedFile || !Files.getLastModifiedTime(file).toInstant().isBefore(cutoff)) return false;
            return Files.deleteIfExists(file);
        } catch (IOException e) {
            log.warn("清理 {} 失败", file, e);
            storageHealth.markDegraded("retention", e.getMessage());
            return false;
        }
    }

    @Getter
    private static class RetentionCounts {

        private final int events; // 已清理事件数
        private final int snapshotRuns; // 已清理快照运行数
        private final int traces; // 已清理 trace 文件数

        private RetentionCounts(int events, int snapshotRuns, int traces) {
            this.events = events;
            this.snapshotRuns = snapshotRuns;
            this.traces = traces;
        }
    }

    public record PurgeReport(int events, int snapshotRuns, int traces, int retentionDays, int backups,
        int validationFiles, int backupDays, int validationDays, int attachments, int attachmentDirs) {
    }
}
