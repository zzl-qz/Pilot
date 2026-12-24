package com.pilot.server.maintenance.backup;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.channels.OverlappingFileLockException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

import com.pilot.core.util.HostOs;
import com.pilot.core.util.Sha256;
import com.pilot.kit.util.Checks;

/**
 * 服务器和离线维护共用的进程间目录锁，锁文件存放在待切换目录之外。
 */
public class DataDirectoryLock implements AutoCloseable {

    private final List<FileChannel> channels = new ArrayList<>(); // 按顺序持有的底层文件锁通道

    private DataDirectoryLock() {
    }

    /** 数据目录之外的数据库和附件也要各自上锁，免得两套服务同时改同一处数据。 */
    public static DataDirectoryLock acquire(Path data, Path database, Path attachments) throws IOException {
        Checks.isNotNull(data, "data 不能为空");
        Path root = canonical(data);
        List<Path> targets = new ArrayList<>();
        targets.add(root);
        for (Path path : new Path[] {database, attachments}) {
            if (path == null) continue;
            Path target = canonical(path);
            if (!target.startsWith(root)) targets.add(target);
        }
        DataDirectoryLock lock = new DataDirectoryLock();
        try {
            // 统一按路径排序加锁，避免多目标并发维护时出现死锁
            for (Path target : targets.stream().distinct().sorted().toList()) {
                Path directory = BackupManifest.privateDirectories(control(target));
                FileChannel channel =
                    FileChannel.open(directory.resolve("lock"), StandardOpenOption.CREATE, StandardOpenOption.WRITE);
                lock.channels.add(channel);
                var acquired = channel.tryLock();
                Checks.isNotNull(acquired, () -> new IOException("数据正被其他 Pilot 进程使用，请先退出服务：" + target));
            }
            return lock;
        } catch (IOException | RuntimeException e) {
            try {
                lock.close();
            } catch (IOException cleanup) {
                e.addSuppressed(cleanup);
            }
            Checks.isTrue(!(e instanceof OverlappingFileLockException),
                () -> new IOException("数据正被其他 Pilot 实例使用，请先退出服务", e));
            throw e;
        }
    }

    /** 目标还没创建时先找出父目录的真实路径，再逐层拼回缺的部分。 */
    static Path canonical(Path path) throws IOException {
        Path absolute = path.toAbsolutePath().normalize();
        if (Files.exists(absolute)) {
            return absolute.toRealPath();
        }
        Path parent = absolute.getParent();
        return parent == null ? absolute : canonical(parent).resolve(absolute.getFileName());
    }

    /** 锁放在目标旁边，恢复时即使把整个目录换掉，锁也还在原处。 */
    static Path control(Path target) throws IOException {
        Path canonical = canonical(target);
        Checks.isNotNull(canonical.getParent(), () -> new IOException("文件系统根目录不能用作维护目标"));
        String identity = canonical.toString();
        if (HostOs.isWindows()) {
            identity = identity.toLowerCase(Locale.ROOT);
        }
        return canonical.getParent().resolve(".pilot-maintenance").resolve(Sha256.hex(identity));
    }

    /** 按相反顺序释放锁，一处关闭失败也得继续释放剩余的锁。 */
    @Override
    public void close() throws IOException {
        IOException failure = null;
        for (FileChannel channel : channels.reversed()) {
            try {
                channel.close();
            } catch (IOException e) {
                failure = recordCloseFailure(failure, e);
            }
        }
        if (failure != null) throw failure;
    }

    private static IOException recordCloseFailure(IOException existing, IOException next) {
        if (existing == null) return next;
        existing.addSuppressed(next);
        return existing;
    }
}
