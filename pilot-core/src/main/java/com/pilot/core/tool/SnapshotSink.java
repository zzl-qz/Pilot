package com.pilot.core.tool;

import com.pilot.kit.util.Copies;

import java.nio.file.Path;

/**
 * 写文件前的快照回调：工具在落盘前通知上层备份原内容以支持运行回滚，实现抛异常时中止写入（Fail-Closed）
 */
@FunctionalInterface
public interface SnapshotSink {

    void beforeWrite(Path file);

    /**
     * 写入后立即记录工具产出的指纹，以识别运行结束前发生的外部修改
     */
    default void afterWrite(Path file) {
    }

    /**
     * 登记命令行工具等外部进程修改前的原始文件状态，避免在文件变化后误把新内容当作备份
     */
    default void externalChange(Path file, FileSnapshot original) {
    }

    /**
     * 文件写前快照；existed=true 且 content=null 表示已检测到变化但原文件超出内存快照上限
     */
    record FileSnapshot(boolean existed, byte[] content, String hash) {

        public FileSnapshot {
            content = content == null ? null : content.clone();
            hash = Copies.text(hash);
        }

        @Override
        public byte[] content() {
            return content == null ? null : content.clone();
        }
    }

    /**
     * 将后台工作线程显式绑定到指定运行 ID 的快照上下文，确保非主线程共享工作区写入同样捕获写前备份
     */
    default AutoCloseable attachToRun(String runId) {
        return () -> {
        };
    }

    static SnapshotSink none() {
        return file -> {
        };
    }
}
