package com.pilot.core.tool.code;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import com.pilot.core.util.HostOs;
import com.pilot.kit.util.Checks;

import lombok.extern.slf4j.Slf4j;

/**
 * 有上限的 LSP 管理器池：按 LRU 淘汰并主动关闭溢出实例，支持单个临时 worktree 实例显式释放，防止语言服务器进程泄漏
 */
@Slf4j
public class LspPool implements AutoCloseable {

    public static final int DEFAULT_MAX_CACHED = 16; // 默认最大缓存管理器容量

    private final int maxCached; // 缓存池与临时实例容量上限
    private final Map<String, LspManager> cachedManagers; // 按工作区路径键索引的 LRU 缓存表
    private final List<LspManager> transientManagers = new ArrayList<>(); // 临时 worktree 受追踪管理器列表
    private final Object poolLock = new Object(); // 并发访问池状态的互斥锁
    private boolean isClosed; // 池是否已关闭

    public LspPool() {
        this(DEFAULT_MAX_CACHED);
    }

    public LspPool(int maxCached) {
        Checks.isTrue(maxCached >= 1,
            () -> new IllegalArgumentException("Invalid maxCached \"%d\": expected integer >= 1".formatted(maxCached)));
        this.maxCached = maxCached;
        this.cachedManagers = new LinkedHashMap<>(16, 0.75f, true);
    }

    /**
     * 获取或创建指定工作区的缓存 LSP 管理器；超出上限时自动淘汰并关闭最久未使用的实例
     */
    public LspManager acquireCachedManager(Path workspaceRoot) {
        // 先算好跨平台规范化工作区键，锁内只做查表、新建和 LRU 淘汰，不带锁执行耗时 close
        Path normalized = requireWorkspaceRoot(workspaceRoot);
        String workspaceKey = buildWorkspaceKey(normalized);
        LspManager evicted = null;
        LspManager selected;
        synchronized (poolLock) {
            ensureOpenLocked();
            selected = cachedManagers.get(workspaceKey);
            if (selected == null) {
                selected = new LspManager(normalized);
                cachedManagers.put(workspaceKey, selected);
                evicted = evictEldestLocked();
            }
        }

        // 放到锁外关闭被淘汰实例，防止关闭子进程阻塞其他工作区获取管理器
        closeManagerQuietly(evicted, "evicted");
        return selected;
    }

    /**
     * 查询已存在的缓存 LSP 管理器，不会触发冷创建
     */
    public LspManager findCachedManager(Path workspaceRoot) {
        Path normalized = requireWorkspaceRoot(workspaceRoot);
        synchronized (poolLock) {
            return cachedManagers.get(buildWorkspaceKey(normalized));
        }
    }

    /**
     * 为临时 worktree 创建受追踪的非缓存 LSP 管理器；超出上限时自动淘汰最老临时实例
     */
    public LspManager createTransientManager(Path workspaceRoot) {
        Path normalized = requireWorkspaceRoot(workspaceRoot);
        LspManager manager = new LspManager(normalized);
        LspManager evicted = null;
        synchronized (poolLock) {
            ensureOpenLocked();
            transientManagers.add(manager);
            if (transientManagers.size() > maxCached) {
                evicted = transientManagers.removeFirst();
            }
        }
        closeManagerQuietly(evicted, "transient-overflow");
        return manager;
    }

    /**
     * 显式释放并关闭单个临时 worktree LSP 管理器，避免长驻服务内存与子进程累积
     */
    public void releaseTransientManager(LspManager manager) {
        if (manager == null) {
            return;
        }
        synchronized (poolLock) {
            transientManagers.remove(manager);
        }
        closeManagerQuietly(manager, "transient-release");
    }

    /**
     * 返回当前缓存池中的管理器数量
     */
    public int countCachedManagers() {
        synchronized (poolLock) {
            return cachedManagers.size();
        }
    }

    /**
     * 返回当前存活的临时 worktree 管理器数量
     */
    public int countTransientManagers() {
        synchronized (poolLock) {
            return transientManagers.size();
        }
    }

    /**
     * 关闭池内全部缓存及临时 LSP 管理器并禁止后续新建实例
     */
    @Override
    public void close() {
        List<LspManager> toClose = new ArrayList<>();
        synchronized (poolLock) {
            isClosed = true;
            toClose.addAll(cachedManagers.values());
            toClose.addAll(transientManagers);
            cachedManagers.clear();
            transientManagers.clear();
        }
        for (LspManager manager : toClose) {
            closeManagerQuietly(manager, "shutdown");
        }
    }

    private void ensureOpenLocked() {
        Checks.isTrue(!isClosed, () -> new IllegalStateException("LspPool 已关闭，无法继续获取管理器"));
    }

    /** 在持有 poolLock 下淘汰访问序最老的缓存项，返回给调用方在锁外安全关闭 */
    private LspManager evictEldestLocked() {
        if (cachedManagers.size() <= maxCached) {
            return null;
        }
        Iterator<Map.Entry<String, LspManager>> iterator = cachedManagers.entrySet().iterator();
        if (!iterator.hasNext()) {
            return null;
        }
        LspManager eldest = iterator.next().getValue();
        iterator.remove();
        return eldest;
    }

    private static Path requireWorkspaceRoot(Path workspaceRoot) {
        return Checks.isNotNull(workspaceRoot, "工作区根目录不能为空").toAbsolutePath().normalize();
    }

    private static String buildWorkspaceKey(Path normalizedRoot) {
        String key = normalizedRoot.toString();
        return HostOs.isWindows() ? key.toLowerCase(Locale.ROOT) : key;
    }

    private static void closeManagerQuietly(LspManager manager, String reason) {
        if (manager == null) {
            return;
        }
        try {
            manager.close();
        } catch (RuntimeException closeError) {
            log.warn("关闭 LSP 管理器失败（阶段={}）", reason, closeError);
        }
    }
}
