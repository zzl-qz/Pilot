package com.pilot.server.store;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.AccessDeniedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.pilot.core.event.EventEnvelope;
import com.pilot.core.event.RunStarted;
import com.pilot.core.session.model.NoSuchSessionException;
import com.pilot.core.session.model.SessionStatus;
import com.pilot.core.util.HostOs;

import tools.jackson.databind.json.JsonMapper;

/** SQLite 存储健壮性、并发写、崩溃损坏隔离自愈与跨平台路径测试。 */
class SqliteStoreReliabilityTest {
    @TempDir
    Path tempDir;

    @Test
    void enforcesConsistentPragmasAndForeignKeysOnEveryConnection() throws Exception {
        Path db = tempDir.resolve("pragmas.db");
        SqliteStore store = new SqliteStore(db);

        for (int i = 0; i < 2; i++) {
            try (Connection connection = store.open(); Statement statement = connection.createStatement()) {
                assertEquals("wal", singleString(statement, "PRAGMA journal_mode").toLowerCase());
                assertEquals(4000, singleInt(statement, "PRAGMA busy_timeout"));
                assertEquals(1, singleInt(statement, "PRAGMA foreign_keys"));
                assertEquals(1, singleInt(statement, "PRAGMA synchronous"));
                assertEquals(2, singleInt(statement, "PRAGMA temp_store"));
                assertEquals(1000, singleInt(statement, "PRAGMA wal_autocheckpoint"));
            }
        }
        // 验证外键约束真实生效（不仅是 PRAGMA 返回 1）
        try (Connection connection = store.open(); Statement statement = connection.createStatement()) {
            statement.execute("CREATE TABLE fk_parent (id TEXT PRIMARY KEY)");
            statement.execute(
                "CREATE TABLE fk_child (id TEXT PRIMARY KEY, parent_id TEXT NOT NULL REFERENCES fk_parent(id))");
            assertThrows(SQLException.class,
                () -> statement.execute("INSERT INTO fk_child(id, parent_id) VALUES ('c1', 'missing')"));
        }
    }

    @Test
    void openOrRecoverQuarantinesCorruptDbAndSidecarsWithoutDataLossOrOverwrite() throws Exception {
        Path db = tempDir.resolve("pilot.db");
        Files.writeString(db, "corrupt-main-payload-v1");
        Files.writeString(Path.of(db + "-wal"), "corrupt-wal-v1");
        Files.writeString(Path.of(db + "-shm"), "corrupt-shm-v1");
        Files.writeString(Path.of(db + "-journal"), "corrupt-journal-v1");

        // 严格构造器必须维持 fail-fast 契约，不静默移动文件
        assertThrows(IllegalStateException.class, () -> new SqliteStore(db));
        assertEquals("corrupt-main-payload-v1", Files.readString(db));

        StorageHealthService health = new StorageHealthService();
        SqliteStore recovered = SqliteStore.openOrRecover(db, health);
        assertTrue(recovered.quickCheck());
        recovered.update("INSERT INTO settings(key, value) VALUES ('after', 'ok')", "write");
        assertEquals("ok", recovered.queryOne("SELECT value FROM settings WHERE key = 'after'", s -> {
        }, r -> r.getString(1), "read").orElseThrow());

        StorageHealthService.Snapshot snapshot = health.snapshot();
        assertFalse(snapshot.healthy());
        assertEquals(1, snapshot.issues().size());
        assertEquals("database", snapshot.issues().getFirst().area());
        assertTrue(snapshot.issues().getFirst().reason().contains(".corrupt."), snapshot.issues().getFirst().reason());

        List<Path> backups = corruptBackups(tempDir, "pilot.db");
        assertEquals(1, backups.size(), "主库备份应唯一存在");
        Path firstBackup = backups.getFirst();
        assertEquals("corrupt-main-payload-v1", Files.readString(firstBackup));
        assertEquals("corrupt-wal-v1", Files.readString(Path.of(firstBackup + "-wal")));
        assertEquals("corrupt-shm-v1", Files.readString(Path.of(firstBackup + "-shm")));
        assertEquals("corrupt-journal-v1", Files.readString(Path.of(firstBackup + "-journal")));

        // 模拟再次损坏（0 字节主库 + 非空 WAL 残留）-> 必须生成新的独立隔离备份，绝不覆写第一次备份
        Files.write(db, new byte[0]);
        Files.writeString(Path.of(db + "-wal"), "orphaned-wal-v2");
        SqliteStore recoveredAgain = SqliteStore.openOrRecover(db, health);
        assertTrue(recoveredAgain.quickCheck());
        List<Path> backupsAfterSecond = corruptBackups(tempDir, "pilot.db");
        assertEquals(2, backupsAfterSecond.size(), "连续损坏必须保留全部历史隔离备份");
        assertEquals("corrupt-main-payload-v1", Files.readString(firstBackup));

        // 模拟合法 SQLite 页头但内部数据页损坏（通过页头预检、由 PRAGMA quick_check(1) 捕获）
        recoveredAgain.update("INSERT INTO settings(key, value) VALUES ('payload', '" + "x".repeat(4096) + "')",
            "seed");
        recoveredAgain.checkpoint();
        byte[] dbBytes = Files.readAllBytes(db);
        assertTrue(dbBytes.length > 4096);
        for (int i = 4096; i < Math.min(dbBytes.length, 4608); i++) {
            dbBytes[i] = (byte)0xFF;
        }
        Files.write(db, dbBytes);
        SqliteStore recoveredBtree = SqliteStore.openOrRecover(db, health);
        assertTrue(recoveredBtree.quickCheck());
        assertEquals(3, corruptBackups(tempDir, "pilot.db").size(), "内部页损坏同样应安全隔离自愈");
    }

    @Test
    void openOrRecoverNeverQuarantinesHealthyDatabaseOnLockContentionOrPermissionErrors() throws Exception {
        Path db = tempDir.resolve("busy.db");
        SqliteStore initial = new SqliteStore(db);
        initial.update("INSERT INTO settings(key, value) VALUES ('keep', 'precious')", "seed");
        initial.checkpoint();

        // 验证扩展错误码与权限/磁盘错误判定
        assertTrue(SqliteStore.isBusy(new SQLException("SQLITE_BUSY_RECOVERY", "HY000", 261)));
        assertTrue(SqliteStore.isBusy(new SQLException("SQLITE_BUSY_SNAPSHOT", "HY000", 517)));
        assertTrue(SqliteStore.isBusy(new SQLException("SQLITE_LOCKED_SHAREDCACHE", "HY000", 262)));
        assertFalse(SqliteStore.isRecoverableCorruption(db,
            new IllegalStateException("denied", new AccessDeniedException(db.toString()))));
        assertFalse(SqliteStore.isRecoverableCorruption(db,
            new IllegalStateException("ro", new SQLException("SQLITE_READONLY", "HY000", 8))));
        assertFalse(SqliteStore.isRecoverableCorruption(db,
            new IllegalStateException("full", new SQLException("SQLITE_FULL", "HY000", 13))));
        assertFalse(SqliteStore.isRecoverableCorruption(db,
            new IllegalStateException("ioerr-write", new SQLException("SQLITE_IOERR_WRITE", "HY000", 778))));
        assertFalse(SqliteStore.isRecoverableCorruption(db,
            new IllegalStateException("ioerr-read", new SQLException("SQLITE_IOERR_READ", "HY000", 266))));

        // 另一条连接持有 EXCLUSIVE 锁导致初始化遇 SQLITE_BUSY：绝不能误判为损坏而隔离备份
        CountDownLatch locked = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        Thread holder = Thread.ofPlatform().start(() -> {
            try (Connection conn = DriverManager.getConnection(SqliteStore.jdbcUrl(db));
                Statement stmt = conn.createStatement()) {
                stmt.execute("BEGIN EXCLUSIVE");
                locked.countDown();
                release.await(15, TimeUnit.SECONDS);
                stmt.execute("ROLLBACK");
            } catch (Exception ignored) {
            }
        });
        assertTrue(locked.await(2, TimeUnit.SECONDS));
        StorageHealthService health = new StorageHealthService();
        try {
            assertThrows(IllegalStateException.class, () -> SqliteStore.openOrRecover(db, health));
        } finally {
            release.countDown();
            holder.join(3000);
        }

        assertTrue(health.snapshot().healthy(), "锁冲突绝不能触发损坏自愈告警");
        assertTrue(corruptBackups(tempDir, "busy.db").isEmpty(), "锁冲突绝不能隔离或覆盖健康数据库");
        assertEquals("precious", initial.queryOne("SELECT value FROM settings WHERE key = 'keep'", s -> {
        }, r -> r.getString(1), "verify").orElseThrow());
    }

    @Test
    void concurrentWritersAndCheckpointsPreserveStrictOrderAndAtomicity() throws Exception {
        Path db = tempDir.resolve("concurrent.db");
        SqliteStore store = new SqliteStore(db);
        JdbcSessionRepository sessions = new JdbcSessionRepository(store, new EventCodec(JsonMapper.builder().build()));
        JdbcSettingsStore settings = new JdbcSettingsStore(store);
        JdbcRunRepository runs = new JdbcRunRepository(store);
        Instant base = Instant.parse("2026-06-01T00:00:00Z");
        sessions.create("ses_concurrent", "并发压测", tempDir.toString(), base);

        int workerCount = 6;
        int eventsPerWorker = 15;
        ExecutorService pool = Executors.newFixedThreadPool(workerCount + 2);
        try {
            List<Callable<Void>> tasks = new ArrayList<>();
            for (int w = 0; w < workerCount; w++) {
                int worker = w;
                tasks.add(() -> {
                    for (int i = 0; i < eventsPerWorker; i++) {
                        sessions.append("ses_concurrent", "run_" + worker, base.plusMillis(worker * 100L + i),
                            new RunStarted("w" + worker + "-" + i), SessionStatus.RUNNING);
                    }
                    return null;
                });
            }
            tasks.add(() -> {
                for (int i = 0; i < 15; i++) {
                    settings.saveAll(Map.of("k." + (i % 4), "v" + i, "k.last", String.valueOf(i)));
                    runs.started("r_" + i, "ses_concurrent", base.plusSeconds(i));
                }
                return null;
            });
            tasks.add(() -> {
                for (int i = 0; i < 10; i++) {
                    sessions.events("ses_concurrent");
                    store.checkpoint();
                }
                return null;
            });

            List<Future<Void>> futures = pool.invokeAll(tasks);
            for (Future<Void> future : futures) {
                future.get(30, TimeUnit.SECONDS);
            }
        } finally {
            pool.shutdownNow();
            pool.awaitTermination(5, TimeUnit.SECONDS);
        }

        List<EventEnvelope> allEvents = sessions.events("ses_concurrent");
        assertEquals(workerCount * eventsPerWorker, allEvents.size());
        for (int i = 0; i < allEvents.size(); i++) {
            assertEquals(i + 1L, allEvents.get(i).sequence(), "并发写入后事件序号必须严格连续无跳号");
        }
        assertEquals(15, runs.markInterrupted(base.plusSeconds(100)).size());
        assertTrue(runs.markInterrupted(base.plusSeconds(101)).isEmpty());

        // 不存在的会话在事务化 append 中仍精准抛出 NoSuchSessionException（不被包装或双回滚吞掉）
        assertThrows(NoSuchSessionException.class,
            () -> sessions.append("missing_session", "r", base, new RunStarted("x"), SessionStatus.RUNNING));
    }

    @Test
    void supportsCrossPlatformSpecialDirectoryPathsAndMaintenanceNullGuards() throws Exception {
        String specialDir = HostOs.isWindows() ? "目录 空格 #hash" : "目录 空格 ?query#hash";
        Path db = tempDir.resolve(specialDir).resolve("pilot.db");
        StorageHealthService health = new StorageHealthService();
        SqliteStore store = SqliteStore.openOrRecover(db, health);
        assertTrue(store.quickCheck());
        store.update("INSERT INTO settings(key, value) VALUES ('path', 'ok')", "write");
        assertEquals("ok", store.queryOne("SELECT value FROM settings WHERE key = 'path'", s -> {
        }, r -> r.getString(1), "read").orElseThrow());

        // DataMaintenance 防御 null/空白原因与 null 超时
        DataMaintenance maintenance = new DataMaintenance();
        try (var scope = maintenance.exclusive(null)) {
            assertTrue(scope != null);
        }
        maintenance.block(null);
        assertThrows(DataMaintenance.Busy.class, maintenance::requireHealthy);
        maintenance.block("   ");
        assertThrows(DataMaintenance.Busy.class, maintenance::requireHealthy);
    }

    private static String singleString(Statement statement, String pragma) throws SQLException {
        try (ResultSet rows = statement.executeQuery(pragma)) {
            assertTrue(rows.next());
            return rows.getString(1);
        }
    }

    private static int singleInt(Statement statement, String pragma) throws SQLException {
        try (ResultSet rows = statement.executeQuery(pragma)) {
            assertTrue(rows.next());
            return rows.getInt(1);
        }
    }

    private static List<Path> corruptBackups(Path dir, String dbName) throws Exception {
        String prefix = dbName + ".corrupt.";
        try (Stream<Path> files = Files.list(dir)) {
            return files.filter(file -> {
                String name = file.getFileName().toString();
                return name.startsWith(prefix) && !name.endsWith("-wal") && !name.endsWith("-shm")
                    && !name.endsWith("-journal");
            }).sorted().toList();
        }
    }
}
