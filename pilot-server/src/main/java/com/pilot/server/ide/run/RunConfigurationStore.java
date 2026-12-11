package com.pilot.server.ide.run;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import com.pilot.core.workspace.PathValidator;
import com.pilot.core.workspace.WorkspaceViolationException;
import com.pilot.kit.util.Checks;
import com.pilot.kit.util.Copies;
import com.pilot.kit.wire.Jsons;

import tools.jackson.databind.ObjectMapper;

import lombok.extern.slf4j.Slf4j;

/**
 * 运行配置工作区持久化仓库：将自定义、覆盖与隐藏配置原子写入工作区 {@code .pilot/run-configs.json}。
 */
@Service
@Slf4j
public class RunConfigurationStore {
    static final String STORE_RELATIVE_PATH = ".pilot/run-configs.json";
    private static final int SCHEMA_VERSION = 1;
    private static final long MAX_STORE_BYTES = 2L * 1024 * 1024;

    private final ObjectMapper mapper;
    private final Map<Path, Object> workspaceLocks = new ConcurrentHashMap<>();

    public RunConfigurationStore() {
        this(Jsons.mapper());
    }

    @Autowired
    public RunConfigurationStore(ObjectMapper mapper) {
        this.mapper = Checks.isNotNull(mapper, () -> new IllegalArgumentException("ObjectMapper 不能为空"));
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
        // 自动生成的 Compound 若引用的子配置已被隐藏，则过滤掉避免产生悬空引用。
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
        Checks.isNotNull(config, () -> new IllegalArgumentException("运行配置不能为空"));
        RunConfiguration custom = config.withAutoDetected(false);
        Path file = resolveStoreFile(workspace);
        synchronized (lockFor(workspace)) {
            StoredState current = readStateStrict(file);
            Map<String, RunConfiguration> nextConfigs = new LinkedHashMap<>();
            for (RunConfiguration existing : current.configs()) {
                nextConfigs.put(existing.id(), existing.withAutoDetected(false));
            }
            nextConfigs.put(custom.id(), custom);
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
            if (isAuto && !hidden.contains(targetId)) {
                hidden.add(targetId);
                writeStateAtomically(file, new StoredState(SCHEMA_VERSION, current.configs(), List.copyOf(hidden)));
                log.info("已隐藏自动探测运行配置 id={}", targetId);
                return DeleteAction.HIDDEN;
            }
            return DeleteAction.NOT_FOUND;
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

    private Object lockFor(Path workspace) {
        Path root = new PathValidator(workspace).root();
        return workspaceLocks.computeIfAbsent(root, key -> new Object());
    }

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

    private void writeStateAtomically(Path file, StoredState state) {
        try {
            Path parent = Checks.isNotNull(file.getParent(), () -> new IOException("缺少存储父目录"));
            Files.createDirectories(parent);
            if (Files.isSymbolicLink(parent) || Files.isSymbolicLink(file)) {
                throw new WorkspaceViolationException("禁止向符号链接写入运行配置");
            }
            String json = mapper.writerWithDefaultPrettyPrinter().writeValueAsString(state) + "\n";
            Path temp = Files.createTempFile(parent, ".run-configs-", ".tmp");
            try {
                Files.writeString(temp, json, StandardCharsets.UTF_8);
                moveAtomically(temp, file);
            } catch (IOException | RuntimeException error) {
                deleteTempQuietly(temp);
                throw error;
            }
        } catch (IOException error) {
            throw new UncheckedIOException("持久化运行配置失败：" + error.getMessage(), error);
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
            log.warn("清理运行配置临时文件失败（{}）：{}", temp, error.getMessage());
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

        private final String wire;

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
