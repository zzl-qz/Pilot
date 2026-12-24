package com.pilot.server.ssh;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import com.pilot.core.util.FileTrees;
import com.pilot.kit.util.Checks;
import com.pilot.kit.util.Copies;
import com.pilot.kit.wire.Jsons;
import com.pilot.server.store.PilotDataDir;

import tools.jackson.databind.ObjectMapper;

import lombok.Getter;
import lombok.Setter;
import lombok.extern.slf4j.Slf4j;

/**
 * SSH 远程主机配置持久化存储：以原子写方式将主机列表保存到 Pilot 数据目录下的 ssh-hosts.json。
 */
@Component
@Slf4j
public class SshHostStore {

    public static final String STORE_FILENAME = "ssh-hosts.json"; // 持久化文件名

    private static final int SCHEMA_VERSION = 1; // 配置文件结构版本
    private static final long MAX_STORE_BYTES = 2L * 1024 * 1024; // 配置文件体积上限（2MB）

    private final Path storageFile; // 规范化后的持久化文件路径
    private final ObjectMapper mapper; // JSON 序列化器
    private final Object lock = new Object(); // 读写互斥锁

    @Autowired
    public SshHostStore(PilotDataDir dataDir) {
        this(Checks.isNotNull(dataDir, "PilotDataDir 不能为空").file(STORE_FILENAME), Jsons.mapper());
    }

    public SshHostStore(Path storageFile) {
        this(storageFile, Jsons.mapper());
    }

    public SshHostStore(Path storageFile, ObjectMapper mapper) {
        this.storageFile = Checks.isNotNull(storageFile, "存储路径不能为空").toAbsolutePath().normalize();
        this.mapper = Checks.isNotNull(mapper, "ObjectMapper 不能为空");
    }

    /** 返回当前持久化文件绝对路径 */
    public Path storagePath() {
        return storageFile;
    }

    /** 读取全部已配置的 SSH 主机；文件损坏时记录结构化警告并返回空列表，避免阻塞设置页打开 */
    public List<SshHostConfig> list() {
        synchronized (lock) {
            if (!Files.exists(storageFile)) {
                return List.of();
            }
            try {
                return readFile().getHosts();
            } catch (IOException | RuntimeException error) {
                log.warn("读取 SSH 主机配置失败（{}）：{}", storageFile, error.getMessage());
                return List.of();
            }
        }
    }

    /** 按 ID 查询单个 SSH 主机配置 */
    public Optional<SshHostConfig> findById(String id) {
        String cleanId = Copies.trimmed(id);
        if (cleanId.isEmpty()) {
            return Optional.empty();
        }
        return list().stream().filter(host -> cleanId.equals(host.id())).findFirst();
    }

    /** 新增或更新 SSH 主机配置（空 ID 自动生成短 UUID），原子落盘 */
    public SshHostConfig save(SshHostConfig config) {
        Checks.isNotNull(config, "SSH 主机配置不能为空");
        // 只有新主机才分配编号，编辑时沿用原编号。
        SshHostConfig target =
            config.id().isEmpty() ? config.withId("ssh-" + UUID.randomUUID().toString().substring(0, 8)) : config;
        synchronized (lock) {
            StoredHosts current = readStrict();
            // 按编号替换已有记录并保留顺序，新增的主机放在最后。
            Map<String, SshHostConfig> ordered = new LinkedHashMap<>();
            for (SshHostConfig existing : current.getHosts()) {
                ordered.put(existing.id(), existing);
            }
            ordered.put(target.id(), target);
            writeAtomically(new StoredHosts(SCHEMA_VERSION, List.copyOf(ordered.values())));
        }
        log.info("已保存 SSH 主机配置 id={}, target={}, port={}", target.id(), target.target(), target.port());
        return target;
    }

    /** 按 ID 删除 SSH 主机配置；若存在并删除成功返回 true */
    public boolean delete(String id) {
        String cleanId = Copies.trimmed(id);
        if (cleanId.isEmpty()) {
            return false;
        }
        synchronized (lock) {
            // 读取、删除和写回必须一起做，免得盖掉另一个请求刚保存的主机。
            StoredHosts current = readStrict();
            List<SshHostConfig> remaining = current.getHosts().stream().filter(h -> !cleanId.equals(h.id())).toList();
            if (remaining.size() == current.getHosts().size()) {
                return false;
            }
            writeAtomically(new StoredHosts(SCHEMA_VERSION, remaining));
        }
        log.info("已删除 SSH 主机配置 id={}", cleanId);
        return true;
    }

    /** 修改前必须读到完整清单，读取失败不能拿空列表覆盖旧配置。 */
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

    /** 只读取普通配置文件，不能顺着链接去读别的内容。 */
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

    /** 先把新清单写完整，再替换当前文件，避免写到一半破坏原有配置。 */
    private void writeAtomically(StoredHosts state) {
        try {
            Path parent = Checks.isNotNull(storageFile.getParent(), () -> new IOException("缺少存储父目录"));
            Files.createDirectories(parent);
            Checks.isTrue(!Files.isSymbolicLink(parent) && !Files.isSymbolicLink(storageFile),
                () -> new IOException("禁止向符号链接写入 SSH 主机配置"));
            String json = mapper.writerWithDefaultPrettyPrinter().writeValueAsString(state) + "\n";
            FileTrees.writeAtomic(storageFile, json);
        } catch (IOException error) {
            throw new UncheckedIOException("持久化 SSH 主机配置失败：" + error.getMessage(), error);
        }
    }

    @Getter
    @Setter
    private static class StoredHosts {
        private static final StoredHosts EMPTY = new StoredHosts(SCHEMA_VERSION, List.of());

        private int version = SCHEMA_VERSION; // 配置文件结构版本
        private List<SshHostConfig> hosts = List.of(); // 已保存的 SSH 主机列表

        StoredHosts() {
        }

        StoredHosts(int version, List<SshHostConfig> hosts) {
            this.version = version <= 0 ? SCHEMA_VERSION : version;
            this.hosts = Copies.list(hosts);
        }

        public void setVersion(int version) {
            this.version = version <= 0 ? SCHEMA_VERSION : version;
        }

        public void setHosts(List<SshHostConfig> hosts) {
            this.hosts = Copies.list(hosts);
        }
    }
}
