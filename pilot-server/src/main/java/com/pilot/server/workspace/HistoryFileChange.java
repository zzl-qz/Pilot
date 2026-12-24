package com.pilot.server.workspace;

import java.nio.file.Path;

/**
 * 历史回退的完整文件前后像；null 表示文件不存在，保留原始字节。
 */
public record HistoryFileChange(Path root, Path target, byte[] before, byte[] after) {

    /** 前后两份内容都得自己留一份，避免调用方复用字节数组时连撤销记录也跟着变。 */
    public HistoryFileChange {
        root = root.toAbsolutePath().normalize();
        target = target.toAbsolutePath().normalize();
        before = before == null ? null : before.clone();
        after = after == null ? null : after.clone();
    }
}
