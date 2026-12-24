package com.pilot.server.session.history;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import java.util.function.Consumer;
import java.util.regex.Pattern;
import java.util.stream.IntStream;
import java.util.stream.Stream;

import jakarta.annotation.PostConstruct;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import com.pilot.core.util.HostOs;
import com.pilot.core.util.Sha256;
import com.pilot.kit.util.Checks;
import com.pilot.server.store.DataMaintenance;
import com.pilot.server.store.PilotDataDir;
import com.pilot.server.store.SqliteStore;
import com.pilot.server.workspace.HistoryFileChange;
import com.pilot.server.workspace.RunSnapshotService;

import tools.jackson.databind.ObjectMapper;

import lombok.Getter;
import lombok.Setter;
import lombok.extern.slf4j.Slf4j;

/**
 * 历史编辑原子协调器：文件前后像先落盘，数据库提交标记决定崩溃后的前滚补齐或回滚撤销，不覆盖恢复期间的外部修改。
 */
@Slf4j
@Component
public class HistoryEditCoordinator {

    private static final int JOURNAL_VERSION = 1; // 预写日志格式版本号
    private static final int LOCK_STRIPES = 256; // 会话读写锁分段数量
    private static final int MAX_FILES = 10_000; // 单次历史操作允许修改的文件数上限
    private static final long MAX_BYTES = 128L * 1024 * 1024; // 单次历史操作允许缓存的前后像总字节上限
    private static final String PENDING_SUFFIX = ".pending.json"; // 未决预写日志文件名后缀
    private static final String COMMITTED_SUFFIX = ".committed"; // 内存模式提交标记文件名后缀
    private static final Pattern OPERATION_ID_PATTERN = Pattern.compile("[a-zA-Z0-9_-]{16,100}"); // 合法操作标识格式

    private final Path directory; // 预写日志落盘目录
    private final ObjectMapper mapper; // 日志与提交结果的 JSON 编解码器
    private final SqliteStore store; // 可选 SQLite 持久存储（内存模式下为空）
    private final DataMaintenance maintenance; // 数据目录维护门禁与故障阻断器
    private final Consumer<String> faults; // 测试用故障注入钩子
    private final ReentrantReadWriteLock[] access = IntStream.range(0, LOCK_STRIPES)
        .mapToObj(i -> new ReentrantReadWriteLock(true)).toArray(ReentrantReadWriteLock[]::new); // 按会话分段的公平读写锁

    @Autowired
    public HistoryEditCoordinator(PilotDataDir data, ObjectMapper mapper, ObjectProvider<SqliteStore> stores) {
        this(data, mapper, Checks.isNotNull(stores, "stores 不能为空").getIfAvailable(), point -> {
        });
    }

    HistoryEditCoordinator(PilotDataDir data, ObjectMapper mapper, SqliteStore store, Consumer<String> faults) {
        Checks.isNotNull(data, "data 不能为空");
        this.directory = data.file("history-edits");
        this.maintenance = data.maintenance();
        this.mapper = Checks.isNotNull(mapper, "mapper 不能为空");
        this.store = store;
        this.faults = Checks.isNotNull(faults, "faults 不能为空");
    }

    /** 尝试获取指定会话的读门禁；正在执行写回退时立即返回 null。 */
    public DataMaintenance.Scope tryRead(String sessionId) {
        Checks.isNotNull(sessionId, "sessionId 不能为空");
        ReentrantReadWriteLock.ReadLock lock = lockFor(sessionId).readLock();
        return lock.tryLock() ? lock::unlock : null;
    }

    /** 校验或生成合法的历史操作幂等标识。 */
    public static String operationId(String supplied) {
        String id = supplied == null ? UUID.randomUUID().toString() : supplied;
        Checks.isTrue(OPERATION_ID_PATTERN.matcher(id).matches(), "历史操作标识无效");
        return id;
    }

    /** 查询指定幂等标识是否已完成提交，并返回原结果。 */
    public <T> Optional<T> completed(String id, String key, Class<T> type) {
        Checks.isNotNull(type, "type 不能为空");
        if (id == null) {
            return Optional.empty();
        }
        operationId(id);
        return committed(id).map(value -> {
            Checks.isTrue(Objects.equals(key, value.getKey()), "操作标识已用于不同的历史修改");
            return mapper.readValue(value.getResult(), type);
        });
    }

    /** 执行带崩溃恢复保证的历史文件与数据库原子修改；commit 必须把提交标记与历史修改放入同一事务。 */
    public synchronized void execute(String id, String key, List<HistoryFileChange> changes, Object result,
        Consumer<Runnable> commit) {
        operationId(id);
        Checks.isNotBlank(key, "key 不能为空");
        Checks.isNotNull(changes, "changes 不能为空");
        Checks.isNotNull(commit, "commit 不能为空");
        try (DataMaintenance.Scope activity = maintenance.activity(); DataMaintenance.Scope guard = writeAccess(key)) {
            Checks.isTrue(committed(id).isEmpty(), () -> new IllegalStateException("历史操作已完成，请读取原结果"));
            Path pendingFile = pendingFile(id);
            Checks.isTrue(!Files.exists(pendingFile), () -> new IllegalStateException("历史操作尚待恢复，请重启后重试"));

            // 1. 校验目标路径、大小预算与当前文件哈希，构造完整前后像预写日志
            List<JournalEntry> entries = buildJournalEntries(changes);
            PendingJournal pending = new PendingJournal(JOURNAL_VERSION, id, key, List.copyOf(entries));

            // 2. 先落盘预写日志，再应用文件改动并提交数据库事务，失败时按提交标记自动恢复
            try {
                writeJournal(pendingFile, mapper.writeValueAsBytes(pending));
                faults.accept("prepared");
                apply(pending, true);
                faults.accept("files-applied");
                commitTransaction(id, key, result, commit);
                Checks.isTrue(committed(id).isPresent(), () -> new IllegalStateException("历史事务缺少提交标记"));
                faults.accept("committed");
                Files.delete(pendingFile);
                forceDirectory(directory);
            } catch (RuntimeException | IOException failure) {
                recoverAfterFailure(id, pendingFile, failure);
                throw failure;
            }
        } catch (IOException failure) {
            throw new UncheckedIOException("历史文件操作失败", failure);
        }
    }

    /** 出错后先按日志尝试恢复，恢复也失败时暂停其他写入，保留现场供处理。 */
    private void recoverAfterFailure(String id, Path pendingFile, Exception failure) {
        try {
            recoverOne(pendingFile);
        } catch (RuntimeException | IOException recovery) {
            failure.addSuppressed(recovery);
            log.warn("历史回退恢复失败，已锁定数据目录，operationId={}", id, recovery);
            maintenance.block("历史回退未恢复完成，请处理文件冲突并重启：" + id);
        }
    }

    /** 仅代码回退操作也需要持久提交标记，以便重启时区分已完成提交与中途失败。 */
    public void commitCodeOnly(Runnable mark) {
        Checks.isNotNull(mark, "mark 不能为空");
        if (store == null) {
            mark.run();
        } else {
            store.transaction(() -> {
                mark.run();
                return null;
            });
        }
    }

    /** 启动时扫描并重放未决预写日志，按提交标记决定补齐或回滚。 */
    @PostConstruct
    public synchronized void recover() {
        if (!Files.exists(directory)) {
            return;
        }
        try (Stream<Path> files = Files.list(directory)) {
            for (Path file : files.filter(path -> path.getFileName().toString().endsWith(PENDING_SUFFIX)).toList()) {
                recoverOne(file);
            }
        } catch (IOException | RuntimeException failure) {
            log.warn("启动恢复未决历史操作失败，已锁定数据目录", failure);
            maintenance.block("历史回退恢复失败，停止服务以保留现场：" + failure.getMessage());
            throw new IllegalStateException("历史回退恢复失败，请处理冲突后重新启动", failure);
        }
    }

    private ReentrantReadWriteLock lockFor(String sessionId) {
        return access[(sessionId.hashCode() & Integer.MAX_VALUE) % access.length];
    }

    /** 同一会话的历史修改要串行，自己还在读时不能直接等写锁。 */
    private DataMaintenance.Scope writeAccess(String key) {
        int separator = key.indexOf(':');
        Checks.isTrue(separator > 0, "历史操作键格式无效");
        String sessionId = key.substring(0, separator);
        ReentrantReadWriteLock rw = lockFor(sessionId);
        Checks.isTrue(rw.getReadHoldCount() == 0,
            () -> new IllegalStateException("同一线程持有会话读锁时禁止升级写锁（防自死锁）：" + sessionId));
        ReentrantReadWriteLock.WriteLock lock = rw.writeLock();
        lock.lock();
        return lock::unlock;
    }

    /** 写回退日志前核对每个目标，保存前后两份内容和能读到的权限。 */
    private List<JournalEntry> buildJournalEntries(List<HistoryFileChange> changes) throws IOException {
        List<JournalEntry> entries = new ArrayList<>(changes.size());
        long bytes = 0;
        Set<Path> targets = new HashSet<>();
        for (HistoryFileChange change : changes) {
            Checks.isTrue(targets.add(change.target()) && RunSnapshotService.safePath(change.root(), change.target()),
                () -> new IOException("恢复目标不安全或重复：" + change.target()));
            // 操作大小要把回退前后的两份文件都算进去。
            bytes += (change.before() == null ? 0L : change.before().length)
                + (change.after() == null ? 0L : change.after().length);
            Checks.isTrue(bytes <= MAX_BYTES && entries.size() < MAX_FILES, () -> new IOException("恢复文件超过单次操作预算"));
            // 准备清单时用户还可能继续编辑，落日志前再核对原内容。
            Checks.isTrue(Objects.equals(currentHash(change.target()), hash(change.before())),
                () -> new IOException("文件在准备期间已变化：" + change.target()));
            String permissions = readPosixPermissions(change.target());
            entries.add(new JournalEntry(change.root().toString(), change.target().toString(), change.before(),
                change.after(), hash(change.before()), hash(change.after()), permissions));
        }
        return entries;
    }

    /** 提交标记决定重启后往哪边恢复，有数据库时与历史修改一起提交。 */
    private void commitTransaction(String id, String key, Object result, Consumer<Runnable> commit) {
        String value = mapper.writeValueAsString(new CommittedRecord(key, mapper.writeValueAsString(result)));
        AtomicBoolean memoryMarked = new AtomicBoolean();
        commit.accept(() -> {
            if (store != null) {
                store.commitHistoryOperation(id, value);
            } else {
                memoryMarked.set(true);
            }
        });
        if (store == null && memoryMarked.get()) {
            writeJournal(directory.resolve(id + COMMITTED_SUFFIX), value.getBytes(StandardCharsets.UTF_8));
        }
    }

    /** 处理一份中断的历史操作，已提交的补做完，没提交的退回原样。 */
    private void recoverOne(Path file) throws IOException {
        if (!Files.exists(file)) {
            return;
        }
        Checks.isTrue(Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS) && Files.size(file) <= MAX_BYTES * 2,
            () -> new IOException("历史操作日志无效"));
        PendingJournal pending = mapper.readValue(Files.readAllBytes(file), PendingJournal.class);
        // 日志里的操作编号要和文件名一致，还要确认是能读的版本。
        Checks.isTrue(pending.getVersion() == JOURNAL_VERSION
            && file.equals(pendingFile(operationId(pending.getOperationId()))) && pending.getFiles() != null
            && pending.getFiles().size() <= MAX_FILES, () -> new IOException("历史操作日志格式无效"));
        // 提交标记必须属于同一次操作，不能凭同名文件决定恢复方向。
        Optional<CommittedRecord> committed = committed(pending.getOperationId());
        Checks.isTrue(committed.isEmpty() || Objects.equals(committed.get().getKey(), pending.getKey()),
            () -> new IOException("历史提交标记不匹配"));
        apply(pending, committed.isPresent());
        Files.delete(file);
        forceDirectory(directory);
    }

    /** 继续执行按原顺序写，撤销时从最后一步往回退。 */
    private void apply(PendingJournal pending, boolean forward) throws IOException {
        List<JournalEntry> entries = forward ? pending.getFiles() : pending.getFiles().reversed();
        for (int i = 0; i < entries.size(); i++) {
            JournalEntry entry = entries.get(i);
            Path root = Path.of(entry.getRoot()).toAbsolutePath().normalize();
            Path target = Path.of(entry.getTarget()).toAbsolutePath().normalize();
            Checks.isTrue(Objects.equals(hash(entry.getBefore()), entry.getBeforeHash())
                && Objects.equals(hash(entry.getAfter()), entry.getAfterHash())
                && RunSnapshotService.safePath(root, target), () -> new IOException("历史文件记录校验失败：" + target));

            // 上次可能已经处理过这个文件，内容正确就不用再动。
            String current = currentHash(target);
            String desired = forward ? entry.getAfterHash() : entry.getBeforeHash();
            if (Objects.equals(current, desired)) {
                continue;
            }
            // 如果前后的内容都对不上，说明有人另外改过，不能覆盖。
            Checks.isTrue(Objects.equals(current, forward ? entry.getBeforeHash() : entry.getAfterHash()),
                () -> new IOException("恢复期间文件被外部修改：" + target));

            RunSnapshotService.writeContent(target, forward ? entry.getAfter() : entry.getBefore());
            restorePosixPermissions(target, entry.getPermissions());
            forceDirectory(target.getParent());
            faults.accept("file-" + i);
        }
    }

    /** 有持久化数据库就查提交记录，否则从操作目录读完成标记。 */
    private Optional<CommittedRecord> committed(String id) {
        if (store != null) {
            return store.historyCommit(id).map(value -> mapper.readValue(value, CommittedRecord.class));
        }
        Path marker = directory.resolve(id + COMMITTED_SUFFIX);
        try {
            return Files.exists(marker)
                ? Optional.of(mapper.readValue(Files.readAllBytes(marker), CommittedRecord.class))
                : Optional.empty();
        } catch (IOException failure) {
            throw new UncheckedIOException(failure);
        }
    }

    private Path pendingFile(String id) {
        return directory.resolve(id + PENDING_SUFFIX);
    }

    /** 写入日志后同步所在目录，重启恢复时才能找到这份文件。 */
    private void writeJournal(Path file, byte[] bytes) {
        try {
            RunSnapshotService.writeContent(file, bytes);
            faults.accept("journal-written");
            forceDirectory(file.getParent());
        } catch (IOException failure) {
            throw new UncheckedIOException(failure);
        }
    }

    /** 原文件存在且系统支持 POSIX 权限时，连同执行位一起记下来。 */
    private static String readPosixPermissions(Path target) throws IOException {
        if (!Files.exists(target)) {
            return null;
        }
        try {
            return PosixFilePermissions.toString(Files.getPosixFilePermissions(target));
        } catch (UnsupportedOperationException e) {
            log.debug("当前文件系统不支持 POSIX 权限，跳过读取: {}", target);
            return null;
        }
    }

    /** 恢复文件内容后再恢复原来的权限，文件已删除时无需处理。 */
    private static void restorePosixPermissions(Path target, String permissions) throws IOException {
        if (!Files.exists(target) || permissions == null) {
            return;
        }
        try {
            Files.setPosixFilePermissions(target, PosixFilePermissions.fromString(permissions));
        } catch (UnsupportedOperationException e) {
            log.debug("当前文件系统不支持 POSIX 权限，跳过恢复: {}", target);
        }
    }

    /** 文件原来不存在用空值表示，和内容为空的文件区分开。 */
    private static String currentHash(Path path) throws IOException {
        if (!Files.exists(path, LinkOption.NOFOLLOW_LINKS)) {
            return null;
        }
        Checks.isTrue(Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS) && Files.size(path) <= MAX_BYTES,
            () -> new IOException("文件类型或大小不支持恢复：" + path));
        return hash(Files.readAllBytes(path));
    }

    private static String hash(byte[] bytes) {
        return bytes == null ? null : Sha256.hex(bytes);
    }

    /** 把新增或移除的目录项同步到磁盘，避免只存下文件内容。 */
    private static void forceDirectory(Path directory) throws IOException {
        // Windows 不允许打开目录 FileChannel；原子文件替换仍依赖标准 NIO 语义
        if (HostOs.isWindows()) {
            return;
        }
        try (FileChannel channel = FileChannel.open(directory, StandardOpenOption.READ)) {
            channel.force(true);
        }
    }

    @Getter
    @Setter
    private static class JournalEntry {
        private String root; // 工作区或任务根目录路径
        private String target; // 目标文件绝对路径
        private byte[] before; // 修改前字节快照（不存在时为 null）
        private byte[] after; // 修改后字节快照（删除时为 null）
        private String beforeHash; // 修改前 SHA-256 摘要
        private String afterHash; // 修改后 SHA-256 摘要
        private String permissions; // POSIX 权限字符串（非 POSIX 平台为 null）

        JournalEntry() {
        }

        JournalEntry(String root, String target, byte[] before, byte[] after, String beforeHash, String afterHash,
            String permissions) {
            this.root = root;
            this.target = target;
            this.before = before;
            this.after = after;
            this.beforeHash = beforeHash;
            this.afterHash = afterHash;
            this.permissions = permissions;
        }
    }

    @Getter
    @Setter
    private static class PendingJournal {
        private int version; // 日志格式版本号
        private String operationId; // 幂等操作标识
        private String key; // 操作语义键（用于校验幂等重试是否匹配）
        private List<JournalEntry> files; // 本次操作涵盖的文件前后像列表

        PendingJournal() {
        }

        PendingJournal(int version, String operationId, String key, List<JournalEntry> files) {
            this.version = version;
            this.operationId = operationId;
            this.key = key;
            this.files = files;
        }
    }

    @Getter
    @Setter
    private static class CommittedRecord {
        private String key; // 操作语义键
        private String result; // 序列化后的原接口返回值 JSON

        CommittedRecord() {
        }

        CommittedRecord(String key, String result) {
            this.key = key;
            this.result = result;
        }
    }
}
