package com.pilot.core.coordination;

/**
 * 协调状态的持久化端口：仅负责把不可变协调快照落盘与读回，在线状态不进入快照
 */
public interface CoordinationSnapshotStore {

    /** 读取上次保存的协调状态；无存档时返回空快照 */
    CoordinationSnapshot load();

    /** 原子替换整份协调状态；写入失败必须抛出，不得静默丢状态 */
    void save(CoordinationSnapshot snapshot);

    /** 内存实现：供测试与非持久化装配使用 */
    class InMemory implements CoordinationSnapshotStore {

        private CoordinationSnapshot snapshot = CoordinationSnapshot.empty(); // 最近一次保存的协调快照

        @Override
        public synchronized CoordinationSnapshot load() {
            return snapshot;
        }

        @Override
        public synchronized void save(CoordinationSnapshot next) {
            this.snapshot = next == null ? CoordinationSnapshot.empty() : next;
        }
    }
}
