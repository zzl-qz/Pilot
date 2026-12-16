package com.pilot.core.coordination;

import java.util.List;
import java.util.Map;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.pilot.kit.util.Copies;

/**
 * 多会话委派状态的持久化端口：负责把委派列表与主会话已通知指纹作为不可变快照原子落盘与读回。
 *
 * <p>重启后据此恢复全部活跃委派、重试/催办计数以及主会话去重指纹，避免重启引发重复派活或唤醒风暴。
 */
public interface DelegationSnapshotStore {

    /** 读取上次保存的委派快照；没有存档时返回空快照。 */
    Snapshot load();

    /** 原子替换整份快照；失败必须抛出，不能静默丢状态。 */
    void save(Snapshot snapshot);

    /** 委派持久化快照（不可变，兼容 Jackson 落盘与前向演进）。 */
    @JsonIgnoreProperties(ignoreUnknown = true)
    record Snapshot(List<SessionDelegation> delegations, Map<String, String> masterNotifiedDigests) {

        public Snapshot {
            delegations = Copies.list(delegations);
            masterNotifiedDigests = Copies.map(masterNotifiedDigests);
        }

        public static Snapshot empty() {
            return new Snapshot(List.of(), Map.of());
        }
    }

    /** 内存实现：单测与非持久化装配使用。 */
    final class InMemory implements DelegationSnapshotStore {
        private Snapshot snapshot = Snapshot.empty();

        @Override
        public synchronized Snapshot load() {
            return snapshot;
        }

        @Override
        public synchronized void save(Snapshot next) {
            this.snapshot = next == null ? Snapshot.empty() : next;
        }
    }
}
