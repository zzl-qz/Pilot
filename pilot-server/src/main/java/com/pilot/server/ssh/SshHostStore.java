package com.pilot.server.ssh;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import com.pilot.kit.util.Checks;
import com.pilot.kit.util.Copies;
import com.pilot.kit.wire.Jsons;
import com.pilot.server.store.PilotDataDir;

import tools.jackson.databind.ObjectMapper;

import lombok.extern.slf4j.Slf4j;

/**
 * SSH 远程主机配置持久化存储：以原子写方式将主机列表保存到 Pilot 数据目录下的 {@code ssh-hosts.json}。
 */
@Component
@Slf4j
public class SshHostStore {
    public static final String STORE_FILENAME = "ssh-hosts.json";
    private static final int SCHEMA_VERSION = 1;
    private static final long MAX_STORE_BYTES = 2L * 1024 * 1024;

    private final Path storageFile;
    private final ObjectMapper mapper;
    private final Object lock = new Object();

    @Autowired
    public SshHostStore(PilotDataDir dataDir) {
        this(Checks.isNotNull(dataDir, () -> new IllegalArgumentException("PilotDataDir 不能为空")).file(STORE_FILENAME),
            Jsons.mapper());
    }

    public SshHostStore(Path storageFile) {
        this(storageFile, Jsons.mapper());
    }

    public SshHostStore(Path storageFile, ObjectMapper mapper) {
        this.storageFile =
            Checks.isNotNull(storageFile, () -> new IllegalArgumentException("存储路径不能为空")).toAbsolutePath().normalize();
        this.mapper = Checks.isNotNull(mapper, () -> new IllegalArgumentException("ObjectMapper 不能为空"));
    }

    /** 返回默认用户目录下的 {@code ~/.pilot/ssh-hosts.json} 路径（跨平台基于 {@code user.home}）。 */
    public static Path defaultUserStorePath() {
        return Path.of(System.getProperty("user.home", "."), ".pilot", STORE_FILENAME).toAbsolutePath().normalize();
    }

    /** 返回当前持久化文件绝对路径。 */
    public Path storagePath() {
        return storageFile;
    }

    /** 读取全部已配置的 SSH 主机；文件损坏时记录结构化警告并返回空列表，避免阻塞设置页打开。 */
    public List<SshHostConfig> list() {
        synchronized (lock) {
            if (!Files.exists(storageFile)) {
                return List.of();
            }
            try {
                return readFile().hosts();
            } catch (IOException | RuntimeException error) {
                log.warn("读取 SSH 主机配置失败（{}）：{}", storageFile, error.getMessage());
                return List.of();
            }
        }
    }

    /** 按 ID 查询单个 SSH 主机配置。 */
    public Optional<SshHostConfig> findById(String id) {
        String cleanId = Copies.trimmed(id);
        if (cleanId.isEmpty()) {
            return Optional.empty();
        }
        return list().stream().filter(host -> cleanId.equals(host.id())).findFirst();
    }

    /** 新增或更新 SSH 主机配置（空 ID 自动生成短 UUID），原子落盘。 */
    public SshHostConfig save(SshHostConfig config) {
        Checks.isNotNull(config, () -> new IllegalArgumentException("SSH 主机配置不能为空"));
        SshHostConfig target =
            config.id().isEmpty() ? config.withId("ssh-" + UUID.randomUUID().toString().substring(0, 8)) : config;
        synchronized (lock) {
            StoredHosts current = readStrict();
            Map<String, SshHostConfig> ordered = new LinkedHashMap<>();
            for (SshHostConfig existing : current.hosts()) {
                ordered.put(existing.id(), existing);
            }
            ordered.put(target.id(), target);
            writeAtomically(new StoredHosts(SCHEMA_VERSION, List.copyOf(ordered.values())));
        }
        log.info("已保存 SSH 主机配置 id={}, target={}, port={}", target.id(), target.target(), target.port());
        return target;
    }

    /** 按 ID 删除 SSH 主机配置；若存在并删除成功返回 {@code true}。 */
    public boolean delete(String id) {
        String cleanId = Copies.trimmed(id);
        if (cleanId.isEmpty()) {
            return false;
        }
        synchronized (lock) {
            StoredHosts current = readStrict();
            List<SshHostConfig> remaining = current.hosts().stream().filter(h -> !cleanId.equals(h.id())).toList();
            if (remaining.size() == current.hosts().size()) {
                return false;
            }
            writeAtomically(new StoredHosts(SCHEMA_VERSION, remaining));
        }
        log.info("已删除 SSH 主机配置 id={}", cleanId);
        return true;
    }

    private StoredHosts readStrict() {
        if (!Files.exists(storageFile)) {
            return StoredHosts.EMPTY;
        }
        try {
            return readFile();
        } catch (IOException | RuntimeException error) {
            throw new IllegalStateException("SSH 主机配置文件损坏，无法安全修改（" + STORE_FILENAME + "）：" + error.getMessage(), error);
        }
    }

    private StoredHosts readFile() throws IOException {
        Checks.isTrue(!Files.isSymbolicLink(storageFile) && Files.isRegularFile(storageFile),
            () -> new IOException("SSH 主机配置文件不是常规文件"));
        long size = Files.size(storageFile);
        Checks.isTrue(size <= MAX_STORE_BYTES, () -> new IOException("SSH 主机配置文件超过 2MB 上限"));
        if (size == 0L) {
            return StoredHosts.EMPTY;
        }
        StoredHosts parsed = mapper.readValue(Files.readString(storageFile, StandardCharsets.UTF_8), StoredHosts.class);
        return parsed == null ? StoredHosts.EMPTY : parsed;
    }

    private void writeAtomically(StoredHosts state) {
        try {
            Path parent = Checks.isNotNull(storageFile.getParent(), () -> new IOException("缺少存储父目录"));
            Files.createDirectories(parent);
            Checks.isTrue(!Files.isSymbolicLink(parent) && !Files.isSymbolicLink(storageFile),
                () -> new IOException("禁止向符号链接写入 SSH 主机配置"));
            String json = mapper.writerWithDefaultPrettyPrinter().writeValueAsString(state) + "\n";
            Path temp = Files.createTempFile(parent, ".ssh-hosts-", ".tmp");
            try {
                Files.writeString(temp, json, StandardCharsets.UTF_8);
                moveAtomically(temp, storageFile);
            } catch (IOException | RuntimeException error) {
                deleteTempQuietly(temp);
                throw error;
            }
        } catch (IOException error) {
            throw new UncheckedIOException("持久化 SSH 主机配置失败：" + error.getMessage(), error);
        }
    }

    private static void moveAtomically(Path temp, Path target) throws IOException {
        try {
            Files.move(temp, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } catch (AtomicMoveNotSupportedException error) {
            log.debug("文件系统不支持原子移动，回退普通替换写入：{}", error.getMessage());
            Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    private static void deleteTempQuietly(Path temp) {
        try {
            Files.deleteIfExists(temp);
        } catch (IOException error) {
            log.warn("清理 SSH 主机配置临时文件失败（{}）：{}", temp, error.getMessage());
        }
    }

    public record StoredHosts(int version, List<SshHostConfig> hosts) {
        public static final StoredHosts EMPTY = new StoredHosts(SCHEMA_VERSION, List.of());

        public StoredHosts {
            version = version <= 0 ? SCHEMA_VERSION : version;
            hosts = Copies.list(hosts);
        }
    }
}
