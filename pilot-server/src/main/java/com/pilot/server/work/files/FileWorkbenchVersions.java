package com.pilot.server.work.files;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.IntStream;

import com.pilot.core.util.FileTrees;
import com.pilot.core.util.Sha256;
import com.pilot.kit.util.Checks;
import com.pilot.kit.util.Copies;
import com.pilot.server.store.AutomationStore;
import com.pilot.server.store.PilotDataDir;

import tools.jackson.databind.ObjectMapper;

import lombok.extern.slf4j.Slf4j;

/**
 * 为工作区文件保存历史版本，用户回退时把指定版本的内容恢复到原路径。
 */
@Slf4j
class FileWorkbenchVersions {

    static final String VERSION_KIND = "file-version"; // 版本快照在 AutomationStore 中的类别名

    private static final int LOCK_STRIPES = 64; // 有界分段锁数量，避免为历史文件保留永久锁对象

    @FunctionalInterface
    interface FileResolver {
        Path resolve(String sessionId, String id) throws IOException;
    }

    private final Object[] versionLocks = IntStream.range(0, LOCK_STRIPES).mapToObj(i -> new Object()).toArray(); // 回退与快照共用分段锁
    private final AutomationStore store; // 版本与批注元数据持久化存储
    private final ObjectMapper mapper; // 元数据 JSON 序列化器
    private final PilotDataDir dataDir; // 运行期版本快照根目录

    FileWorkbenchVersions(AutomationStore store, ObjectMapper mapper, PilotDataDir dataDir) {
        this.store = Checks.isNotNull(store, "AutomationStore 不能为空");
        this.mapper = Checks.isNotNull(mapper, "ObjectMapper 不能为空");
        this.dataDir = Checks.isNotNull(dataDir, "PilotDataDir 不能为空");
    }

    /** 按版本号从小到大排，调用方会用最后一条来分配下一个版本号。 */
    List<FileWorkbenchService.Version> list(String sessionId, String id) {
        return readMetadata(VERSION_KIND, key(sessionId, id, ""), FileWorkbenchService.Version.class).values().stream()
            .sorted(Comparator.comparingLong(FileWorkbenchService.Version::version)).toList();
    }

    /** 列表时一次批量读取当前会话全部版本元数据，避免每个文件重复查询历史。 */
    Map<String, FileWorkbenchService.Version> latestByFile(String sessionId) {
        Map<String, FileWorkbenchService.Version> latest = new HashMap<>();
        String prefix = sessionId + ":";
        readMetadata(VERSION_KIND, prefix, FileWorkbenchService.Version.class).forEach((entryKey, version) -> {
            int end = entryKey.lastIndexOf(':');
            if (end >= prefix.length()) {
                String fileId = entryKey.substring(prefix.length(), end);
                latest.merge(fileId, version, (left, right) -> left.version() > right.version() ? left : right);
            }
        });
        return latest;
    }

    /** 同一文件的快照和回退要排队执行，免得同时分到相同的版本号。 */
    FileWorkbenchService.Version snapshot(String sessionId, String id, String label, FileResolver resolver)
        throws IOException {
        synchronized (versionLock(sessionId, id)) {
            Path file = resolver.resolve(sessionId, id);
            List<FileWorkbenchService.Version> existing = list(sessionId, id);
            return writeSnapshot(sessionId, id, file, label, nextVersion(existing));
        }
    }

    /**
     * 回退会留下两条新记录，一条保留现在的文件，另一条保存要恢复的内容。
     * 两份快照都准备好才替换工作区文件，替换失败时再撤销这两条记录。
     */
    FileWorkbenchService.Version revert(String sessionId, String id, long version, FileResolver resolver)
        throws IOException {
        synchronized (versionLock(sessionId, id)) {
            Path file = resolver.resolve(sessionId, id);
            Path saved = snapshotPath(sessionId, id, version, file);
            List<FileWorkbenchService.Version> existing = list(sessionId, id);
            Checks.isTrue(
                Files.isRegularFile(saved, LinkOption.NOFOLLOW_LINKS)
                    && existing.stream().anyMatch(item -> item.version() == version),
                "快照 v" + version + " 不存在，无法回退");
            long next = nextVersion(existing);
            // 先把回退前的当前现场另存一份，失败时也能保住原内容
            FileWorkbenchService.Version backup = writeSnapshot(sessionId, id, file, "回退前的当前版本", next);
            FileWorkbenchService.Version target;
            try {
                // 直接从目标版本快照登记回退结果，不依赖覆盖后的工作区文件
                target = writeSnapshot(sessionId, id, saved, "回退到 v" + version, next + 1);
            } catch (IOException | RuntimeException failure) {
                discardVersion(sessionId, id, backup, file);
                throw failure;
            }
            try {
                replaceFile(saved, file);
            } catch (IOException failure) {
                discardVersion(sessionId, id, target, file);
                discardVersion(sessionId, id, backup, file);
                throw failure;
            }
            return target;
        }
    }

    /** 清理指定会话下的版本元数据与运行期快照目录。 */
    void deleteBySession(String sessionId) {
        for (AutomationStore.Document document : store.list(VERSION_KIND, sessionId + ":")) {
            store.delete(VERSION_KIND, document.id(), document.version());
        }
        Path versionDir = dataDir.file("file-versions", sessionId);
        if (Files.exists(versionDir)) {
            FileTrees.deleteBestEffort(versionDir);
        }
    }

    /** 用同一套编号前缀筛出对话或文件下的记录，保留完整编号方便按文件归类。 */
    <T> Map<String, T> readMetadata(String kind, String prefix, Class<T> type) {
        Map<String, T> result = new LinkedHashMap<>();
        for (AutomationStore.Document document : store.list(kind, prefix)) {
            T value = parseMetadataOrNull(kind, document, type);
            if (value == null) continue;
            result.put(document.id(), value);
        }
        return result;
    }

    private <T> T parseMetadataOrNull(String kind, AutomationStore.Document document, Class<T> type) {
        try {
            return mapper.readValue(document.payload(), type);
        } catch (RuntimeException ex) {
            // 单条损坏的元数据不影响其他记录及工作区文件
            log.debug("跳过无法解析的文件工作台元数据：kind={}, id={}", kind, document.id(), ex);
            return null;
        }
    }

    String write(Object value) {
        return mapper.writeValueAsString(value);
    }

    static String key(String sessionId, String id, String suffix) {
        return sessionId + ":" + id + ":" + suffix;
    }

    /** 先把内容复制出来，再根据副本计算摘要。版本没能登记成功就删掉这次的副本。 */
    private FileWorkbenchService.Version writeSnapshot(String sessionId, String id, Path file, String label, long next)
        throws IOException {
        Path saved = snapshotPath(sessionId, id, next, file);
        Files.createDirectories(saved.getParent());
        // CREATE_NEW 同时保护磁盘上未登记的旧快照，任何冲突都明确失败
        OutputStream output = Files.newOutputStream(saved, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE);
        boolean committed = false;
        try {
            try (output; InputStream input = Files.newInputStream(file, LinkOption.NOFOLLOW_LINKS)) {
                input.transferTo(output);
            }
            FileWorkbenchService.Version version =
                new FileWorkbenchService.Version(next, Sha256.hex(saved, LinkOption.NOFOLLOW_LINKS),
                    Instant.now().toString(), Copies.trimmedOr(label, "快照 " + next));
            Checks.isTrue(store.put(VERSION_KIND, key(sessionId, id, String.valueOf(next)), 0, write(version)),
                () -> new IOException("快照版本冲突，请刷新后重试：v" + next));
            committed = true;
            return version;
        } finally {
            if (!committed) {
                Files.deleteIfExists(saved);
            }
        }
    }

    /** 撤销已登记但未能兑现的快照记录与磁盘文件。 */
    private void discardVersion(String sessionId, String id, FileWorkbenchService.Version version, Path file) {
        String entryKey = key(sessionId, id, String.valueOf(version.version()));
        store.get(VERSION_KIND, entryKey).ifPresent(row -> store.delete(VERSION_KIND, entryKey, row.version()));
        try {
            Files.deleteIfExists(snapshotPath(sessionId, id, version.version(), file));
        } catch (IOException ex) {
            // 快照文件删不掉不影响索引一致性，下次回退会因 CREATE_NEW 冲突而明确失败
            log.debug("回滚快照文件清理失败：version={}", version.version(), ex);
        }
    }

    /** 快照文件名保留原扩展名大小写，兼容大小写敏感文件系统（如 Linux）上已有历史快照。 */
    private Path snapshotPath(String sessionId, String id, long version, Path file) {
        String name = file == null || file.getFileName() == null ? "" : file.getFileName().toString();
        int dot = name.lastIndexOf('.');
        String suffix = dot < 0 ? "" : name.substring(dot);
        return dataDir.file("file-versions", sessionId, id).resolve("v" + version + suffix);
    }

    private Object versionLock(String sessionId, String id) {
        return versionLocks[Math.floorMod(key(sessionId, id, "").hashCode(), versionLocks.length)];
    }

    private static long nextVersion(List<FileWorkbenchService.Version> versions) {
        return versions.isEmpty() ? 1L : versions.getLast().version() + 1;
    }

    /** 先把快照完整复制到同目录的临时文件，避免复制中断时只剩半份原稿。 */
    private static void replaceFile(Path source, Path target) throws IOException {
        Path temp = Files.createTempFile(target.getParent(), ".revert-", ".tmp");
        try {
            Files.copy(source, temp, StandardCopyOption.REPLACE_EXISTING);
            Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING);
        } finally {
            Files.deleteIfExists(temp);
        }
    }
}
