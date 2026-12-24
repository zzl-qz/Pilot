package com.pilot.server.ide.run;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import com.pilot.core.util.FileTrees;
import com.pilot.core.workspace.PathValidator;
import com.pilot.core.workspace.WorkspaceViolationException;
import com.pilot.kit.util.Checks;
import com.pilot.kit.util.Copies;
import com.pilot.kit.wire.Jsons;

import lombok.extern.slf4j.Slf4j;
import tools.jackson.databind.ObjectMapper;

/**
 * 运行配置工作区持久化仓库：将自定义、覆盖与隐藏配置原子写入工作区 {@code .pilot/run-configs.json}。
 */
@Service
@Slf4j
public class RunConfigurationStore {

    static final String STORE_RELATIVE_PATH = ".pilot/run-configs.json"; // 工作区内的运行配置存储路径
    private static final int SCHEMA_VERSION = 1; // 持久化文件结构版本号
    private static final long MAX_STORE_BYTES = 2L * 1024 * 1024; // 配置文件体积上限 2 MiB

    private final ObjectMapper mapper; // JSON 序列化器
    private final Map<Path, Object> workspaceLocks = new ConcurrentHashMap<>(); // 按规范工作区根目录隔离并发读写锁

    public RunConfigurationStore() {
        this(Jsons.mapper());
    }

    @Autowired
    public RunConfigurationStore(ObjectMapper mapper) {
        this.mapper = Checks.isNotNull(mapper, "ObjectMapper 不能为空");
    }

    /** 读取工作区自定义状态；文件损坏时记录结构化警告并回退空状态，确保自动探测仍可用。 */
    public StoredState loadLenient(Path workspace) {
        Path file = resolveStoreFile(workspace);
        synchronized (lockFor(workspace)) {
            if (!Files.exists(file)) {
                return StoredState.EMPTY;
            }
            try {
                return readStateFile(file);
            } catch (IOException | RuntimeException error) {
                log.warn("读取运行配置文件失败（{}）：{}", file, error.getMessage());
                return StoredState.EMPTY;
            }
        }
    }

    /** 合并自动探测与持久化状态：同 ID 以用户自定义覆盖，隐藏项自动过滤。 */
    public List<RunConfiguration> merge(List<RunConfiguration> detected, StoredState state) {
        List<RunConfiguration> autoList = detected == null ? List.of() : detected;
        StoredState stored = state == null ? StoredState.EMPTY : state;
        Map<String, RunConfiguration> customById = new LinkedHashMap<>();
        for (RunConfiguration custom : stored.configs()) {
            if (!custom.id().isBlank()) {
                customById.put(custom.id(), custom.withAutoDetected(false));
            }
        }
        Set<String> hiddenIds = Set.copyOf(stored.hiddenIds());
        Map<String, RunConfiguration> merged = new LinkedHashMap<>();
        // 有自定义内容时替换原位置的配置，单独新建的再追加到后面。
        for (RunConfiguration auto : autoList) {
            if (customById.containsKey(auto.id())) {
                merged.put(auto.id(), customById.get(auto.id()));
            } else if (!hiddenIds.contains(auto.id())) {
                merged.put(auto.id(), auto);
            }
        }
        for (RunConfiguration custom : customById.values()) {
            merged.putIfAbsent(custom.id(), custom);
        }

        // 自动生成的 Compound 若引用的子配置已被隐藏，则过滤掉避免产生悬空引用
        List<RunConfiguration> result = new ArrayList<>(merged.size());
        for (RunConfiguration item : merged.values()) {
            if (item.autoDetected() && item.isCompound() && !allExist(item.compoundIds(), merged.keySet())) {
                continue;
            }
            result.add(item);
        }
        return List.copyOf(result);
    }

    /** 新增或覆盖一条自定义运行配置；绝不把环境变量明文打日志。 */
    public RunConfiguration save(Path workspace, RunConfiguration config) {
        Checks.isNotNull(config, "运行配置不能为空");
        RunConfiguration custom = config.withAutoDetected(false);
        Path file = resolveStoreFile(workspace);
        // 同一工作区的读取和写回要一起加锁，否则两个窗口保存时可能互相覆盖。
        synchronized (lockFor(workspace)) {
            StoredState current = readStateStrict(file);
            Map<String, RunConfiguration> nextConfigs = new LinkedHashMap<>();
            for (RunConfiguration existing : current.configs()) {
                nextConfigs.put(existing.id(), existing.withAutoDetected(false));
            }
            nextConfigs.put(custom.id(), custom);
            // 重新保存意味着用户想继续使用这个入口，顺便撤销之前的隐藏记录。
            List<String> nextHidden =
                current.hiddenIds().stream().filter(hidden -> !hidden.equals(custom.id())).toList();
            writeStateAtomically(file, new StoredState(SCHEMA_VERSION, List.copyOf(nextConfigs.values()), nextHidden));
        }
        log.info("已保存运行配置 id={}, kind={}, envCount={}", custom.id(), custom.kind(), custom.env().size());
        return custom;
    }

    /** 删除自定义配置、重置被覆盖的自动配置，或隐藏自动探测配置。 */
    public DeleteAction deleteOrHide(Path workspace, String configId, List<RunConfiguration> detected,
        boolean forceHide) {
        String targetId = Copies.trimmed(configId);
        if (targetId.isEmpty()) {
            return DeleteAction.NOT_FOUND;
        }
        boolean isAuto = detected != null && detected.stream().anyMatch(item -> targetId.equals(item.id()));
        Path file = resolveStoreFile(workspace);
        synchronized (lockFor(workspace)) {
            StoredState current = readStateStrict(file);
            boolean existedCustom = current.configs().stream().anyMatch(item -> targetId.equals(item.id()));
            LinkedHashSet<String> hidden = new LinkedHashSet<>(current.hiddenIds());
            // 覆盖过自动配置时，默认只撤销用户的修改，要求隐藏时才连原项一起藏掉。
            if (existedCustom) {
                List<RunConfiguration> remaining =
                    current.configs().stream().filter(item -> !targetId.equals(item.id())).toList();
                if (isAuto && forceHide) {
                    hidden.add(targetId);
                    writeStateAtomically(file, new StoredState(SCHEMA_VERSION, remaining, List.copyOf(hidden)));
                    log.info("已删除自定义覆盖并隐藏自动配置 id={}", targetId);
                    return DeleteAction.HIDDEN;
                }
                writeStateAtomically(file, new StoredState(SCHEMA_VERSION, remaining, List.copyOf(hidden)));
                log.info("已删除自定义运行配置 id={}, resetToAuto={}", targetId, isAuto);
                return isAuto ? DeleteAction.RESET_TO_AUTO : DeleteAction.DELETED;
            }
            // 纯自动项下次扫描还会出现，得把它的 ID 记进隐藏列表。
            if (!isAuto || hidden.contains(targetId)) return DeleteAction.NOT_FOUND;
            hidden.add(targetId);
            writeStateAtomically(file, new StoredState(SCHEMA_VERSION, current.configs(), List.copyOf(hidden)));
            log.info("已隐藏自动探测运行配置 id={}", targetId);
            return DeleteAction.HIDDEN;
        }
    }

    /** 重置工作区全部自定义覆盖与隐藏项，恢复纯自动探测状态。 */
    public void reset(Path workspace) {
        Path file = resolveStoreFile(workspace);
        synchronized (lockFor(workspace)) {
            writeStateAtomically(file, StoredState.EMPTY);
        }
        log.info("已重置工作区运行配置存储（{}）", STORE_RELATIVE_PATH);
    }

    /** 配置里会存启动命令和环境变量，目录和文件本身都不能指向外部链接。 */
    Path resolveStoreFile(Path workspace) {
        PathValidator validator = new PathValidator(workspace);
        Path pilotDir = validator.resolve(".pilot");
        if (Files.isSymbolicLink(pilotDir)) {
            throw new WorkspaceViolationException("禁止通过符号链接访问 .pilot 目录");
        }
        Path file = validator.resolve(STORE_RELATIVE_PATH);
        if (Files.isSymbolicLink(file)) {
            throw new WorkspaceViolationException("禁止通过符号链接访问运行配置文件");
        }
        return file;
    }

    /** 同一个工作区共用一把锁，不同项目可以各自保存。 */
    private Object lockFor(Path workspace) {
        Path root = new PathValidator(workspace).root();
        return workspaceLocks.computeIfAbsent(root, key -> new Object());
    }

    /** 修改前读不懂旧文件时直接停止，不能当作空配置再覆盖回去。 */
    private StoredState readStateStrict(Path file) {
        if (!Files.exists(file)) {
            return StoredState.EMPTY;
        }
        try {
            return readStateFile(file);
        } catch (IOException | RuntimeException error) {
            throw new IllegalStateException("运行配置文件损坏，无法安全修改（" + STORE_RELATIVE_PATH + "）：" + error.getMessage(),
                error);
        }
    }

    /** 空文件按尚未配置处理，已有内容则先限制大小再解析。 */
    private StoredState readStateFile(Path file) throws IOException {
        Checks.isTrue(!Files.isSymbolicLink(file) && Files.isRegularFile(file), () -> new IOException("运行配置文件不是常规文件"));
        long size = Files.size(file);
        Checks.isTrue(size <= MAX_STORE_BYTES, () -> new IOException("运行配置文件超过大小上限（2MB）"));
        if (size == 0L) {
            return StoredState.EMPTY;
        }
        StoredState parsed = mapper.readValue(Files.readString(file, StandardCharsets.UTF_8), StoredState.class);
        return parsed == null ? StoredState.EMPTY : parsed;
    }

    /** 写入前再检查一遍文件和目录，随后把整份配置一次换上。 */
    private void writeStateAtomically(Path file, StoredState state) {
        try {
            Path parent = Checks.isNotNull(file.getParent(), () -> new IOException("缺少存储父目录"));
            Files.createDirectories(parent);
            if (Files.isSymbolicLink(parent) || Files.isSymbolicLink(file)) {
                throw new WorkspaceViolationException("禁止向符号链接写入运行配置");
            }
            String json = mapper.writerWithDefaultPrettyPrinter().writeValueAsString(state) + "\n";
            FileTrees.writeAtomic(file, json);
        } catch (IOException error) {
            throw new UncheckedIOException("持久化运行配置失败：" + error.getMessage(), error);
        }
    }

    private static boolean allExist(List<String> ids, Set<String> available) {
        for (String id : ids) {
            if (!available.contains(id)) {
                return false;
            }
        }
        return true;
    }

    public enum DeleteAction {
        DELETED("deleted"), RESET_TO_AUTO("reset"), HIDDEN("hidden"), NOT_FOUND("not_found");

        private final String wire; // HTTP 响应动作标识

        DeleteAction(String wire) {
            this.wire = wire;
        }

        public String wire() {
            return wire;
        }
    }

    public record StoredState(int version, List<RunConfiguration> configs, List<String> hiddenIds) {
        public static final StoredState EMPTY = new StoredState(SCHEMA_VERSION, List.of(), List.of());

        public StoredState {
            version = version <= 0 ? SCHEMA_VERSION : version;
            configs = Copies.list(configs);
            hiddenIds = Copies.list(hiddenIds);
        }
    }
}
