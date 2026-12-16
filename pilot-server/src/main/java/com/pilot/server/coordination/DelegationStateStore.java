package com.pilot.server.coordination;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;

import org.springframework.stereotype.Component;

import com.pilot.core.coordination.DelegationSnapshotStore;
import com.pilot.core.util.FileTrees;
import com.pilot.server.store.PilotDataDir;

import tools.jackson.databind.ObjectMapper;

/**
 * 多会话委派状态的原子落盘实现：整份快照写入 {@code coordination/delegations.json}，
 * 先写临时文件再原子替换，确保服务重启后完整恢复委派图、催办/重试计数与主会话已通知指纹。
 */
@Component
public class DelegationStateStore implements DelegationSnapshotStore {

    private final ObjectMapper mapper;
    private final PilotDataDir dataDir;

    public DelegationStateStore(ObjectMapper mapper, PilotDataDir dataDir) {
        this.mapper = mapper;
        this.dataDir = dataDir;
    }

    @Override
    public Snapshot load() {
        Path file = stateFile();
        if (!Files.isRegularFile(file)) {
            return Snapshot.empty();
        }
        try {
            Snapshot snapshot = mapper.readValue(Files.readString(file), Snapshot.class);
            return snapshot == null ? Snapshot.empty() : snapshot;
        } catch (IOException | RuntimeException failure) {
            throw new IllegalStateException("委派状态损坏，拒绝继续操作: " + file.getFileName(), failure);
        }
    }

    @Override
    public void save(Snapshot snapshot) {
        Path file = stateFile();
        try {
            Snapshot effective = snapshot == null ? Snapshot.empty() : snapshot;
            FileTrees.writeAtomic(file, mapper.writeValueAsString(effective));
        } catch (IOException failure) {
            throw new UncheckedIOException("委派状态持久化失败", failure);
        }
    }

    private Path stateFile() {
        return dataDir.file("coordination", "delegations.json");
    }
}
