package com.pilot.server.coordination;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;

import org.springframework.stereotype.Component;

import com.pilot.core.coordination.DelegationSnapshotStore;
import com.pilot.core.util.FileTrees;
import com.pilot.kit.util.Checks;
import com.pilot.server.store.PilotDataDir;

import tools.jackson.databind.ObjectMapper;

/**
 * 委派关系、已催办和重试的次数、主会话已收到的通知都记在 {@code coordination/delegations.json}。
 * 这样服务重启后能继续跟进，避免重复通知或从头计算重试次数。
 */
@Component
public class DelegationStateStore implements DelegationSnapshotStore {

    private final ObjectMapper mapper; // JSON 编解码器
    private final PilotDataDir dataDir; // 服务端数据目录

    public DelegationStateStore(ObjectMapper mapper, PilotDataDir dataDir) {
        this.mapper = Checks.isNotNull(mapper, "mapper 不能为空");
        this.dataDir = Checks.isNotNull(dataDir, "dataDir 不能为空");
    }

    /** 还没有文件时可以从空记录开始，读坏的文件却不能当作从未派过任务。 */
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

    /** 先写好新快照再替换，避免关系和重试次数只保存了一半。 */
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
