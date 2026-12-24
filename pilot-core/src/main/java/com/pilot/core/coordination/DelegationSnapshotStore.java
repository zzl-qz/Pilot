package com.pilot.core.coordination;

import java.util.List;
import java.util.Map;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.pilot.kit.util.Copies;

/**
 * 多会话委派状态的持久化端口：把委派列表与主会话已通知指纹作为不可变快照原子落盘与读回，
 * 避免进程重启后触发重复派活或唤醒风暴
 */
public interface DelegationSnapshotStore {

    /** 读取上次保存的委派快照；无存档时返回空快照 */
    Snapshot load();

    /** 原子替换整份快照；写入失败必须抛出，不得静默丢状态 */
    void save(Snapshot snapshot);

    /** 委派持久化快照（不可变，兼容 Jackson 落盘与前向演进） */
    @JsonIgnoreProperties(ignoreUnknown = true)
    record Snapshot(List<SessionDelegation> delegations, Map<String, String> masterNotifiedDigests) {

        /** 冻结委派列表和已通知指纹映射，保证持久化快照不可变 */
        public Snapshot {
            delegations = Copies.list(delegations);
            masterNotifiedDigests = Copies.map(masterNotifiedDigests);
        }

        public static Snapshot empty() {
            return new Snapshot(List.of(), Map.of());
        }
    }

    /** 内存实现：供单测与非持久化装配使用 */
    class InMemory implements DelegationSnapshotStore {

        private Snapshot snapshot = Snapshot.empty(); // 最近一次保存的委派快照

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
