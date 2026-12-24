package com.pilot.server.multi;

import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.Deque;

import com.pilot.kit.util.Checks;

/**
 * 父运行期独立检出配额管理：同轮最多持有 4 个独立检出，创建失败时不提供目录且不改动父工作区。
 */
public class SubagentCheckouts {

    public static final int MAX_OPEN = 4; // 单父运行允许同时打开的最大独立检出数

    private final Opener opener; // 底层独立检出创建器
    private final Deque<Path> open = new ArrayDeque<>(); // 当前已分配且未释放的检出目录

    public SubagentCheckouts(Opener opener) {
        this.opener = Checks.isNotNull(opener, "opener 不能为空");
    }

    /** 在同一把锁里检查名额并创建目录，避免两个子任务同时占到最后一个名额。 */
    public synchronized Opened acquire(Path workspace) {
        if (open.size() >= MAX_OPEN) {
            return new Opened(null, "", "独立检出已有 " + MAX_OPEN + " 个，不能再创建");
        }
        Opened opened = opener.open(workspace);
        if (opened == null || !opened.ok()) {
            String error =
                opened == null || opened.error() == null || opened.error().isBlank() ? "无法创建独立检出" : opened.error();
            return new Opened(null, "", error + "。未修改父工作区。");
        }
        open.addLast(opened.path());
        return opened;
    }

    /** 这里只归还名额，目录里可能还有等着合入的改动。 */
    public synchronized void release(Path path) {
        open.remove(path);
    }

    public synchronized int openCount() {
        return open.size();
    }

    public record Opened(Path path, String diff, String error) {
        public boolean ok() {
            return error == null || error.isBlank();
        }
    }

    @FunctionalInterface
    public interface Opener {
        Opened open(Path workspace);
    }
}
