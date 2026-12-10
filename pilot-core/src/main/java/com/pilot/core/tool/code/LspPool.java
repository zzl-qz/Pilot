// 已遵守 Clean Code 规范版本：v1.0
package com.pilot.core.tool.code;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.pilot.core.util.HostOs;
import com.pilot.kit.util.Checks;

/**
 * 有上限的 LSP 管理器池：按 LRU 淘汰并主动关闭溢出实例，支持单个临时 worktree 实例显式释放，防止语言服务器进程泄漏。
 */
public final class LspPool implements AutoCloseable {
    private static final Logger LOGGER = LoggerFactory.getLogger(LspPool.class);
    public static final int DEFAULT_MAX_CACHED = 16;

    private final int maxCached;
    private final Map<String, LspManager> cachedManagers;
    private final List<LspManager> transientManagers = new ArrayList<>();
    private final Object poolLock = new Object();
    private boolean isClosed;

    /**
     * 使用默认容量（16）创建 LSP 管理器池。
     *
     * <p>示例：
     * <pre>{@code
     * try (LspPool pool = new LspPool()) {
     *     LspManager manager = pool.acquireCachedManager(Path.of("."));
     * }
     * }</pre>
     */
    public LspPool() {
        this(DEFAULT_MAX_CACHED);
    }

    /**
     * 创建指定最大缓存容量的 LSP 管理器池。
     *
     * <p>示例：
     * <pre>{@code
     * LspPool pool = new LspPool(8);
     * }</pre>
     */
    public LspPool(int maxCached) {
        Checks.isTrue(maxCached >= 1,
            () -> new IllegalArgumentException("Invalid maxCached \"%d\": expected integer >= 1".formatted(maxCached)));
        this.maxCached = maxCached;
        this.cachedManagers = new LinkedHashMap<>(16, 0.75f, true);
    }

    /**
     * 获取或创建指定工作区的缓存 LSP 管理器；超出上限时自动淘汰并关闭最久未使用的实例。
     *
     * <p>示例：
     * <pre>{@code
     * LspManager manager = pool.acquireCachedManager(Path.of("/workspace"));
     * }</pre>
     */
    public LspManager acquireCachedManager(Path workspaceRoot) {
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
        closeManagerQuietly(evicted, "evicted");
        return selected;
    }

    /**
     * 查询已存在的缓存 LSP 管理器，不会触发冷创建。
     *
     * <p>示例：
     * <pre>{@code
     * LspManager existing = pool.findCachedManager(Path.of("/workspace"));
     * }</pre>
     */
    public LspManager findCachedManager(Path workspaceRoot) {
        Path normalized = requireWorkspaceRoot(workspaceRoot);
        synchronized (poolLock) {
            return cachedManagers.get(buildWorkspaceKey(normalized));
        }
    }

    /**
     * 为临时 worktree 创建受追踪的非缓存 LSP 管理器；超出上限时自动淘汰最老临时实例。
     *
     * <p>示例：
     * <pre>{@code
     * LspManager tempManager = pool.createTransientManager(Path.of("/tmp/worktree"));
     * }</pre>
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
     * 显式释放并关闭单个临时 worktree LSP 管理器，避免长驻服务内存与子进程累积。
     *
     * <p>示例：
     * <pre>{@code
     * pool.releaseTransientManager(tempManager);
     * }</pre>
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
     * 返回当前缓存池中的管理器数量。
     *
     * <p>示例：
     * <pre>{@code
     * int count = pool.countCachedManagers();
     * }</pre>
     */
    public int countCachedManagers() {
        synchronized (poolLock) {
            return cachedManagers.size();
        }
    }

    /**
     * 返回当前存活的临时 worktree 管理器数量。
     *
     * <p>示例：
     * <pre>{@code
     * int transientCount = pool.countTransientManagers();
     * }</pre>
     */
    public int countTransientManagers() {
        synchronized (poolLock) {
            return transientManagers.size();
        }
    }

    /**
     * 关闭池内全部缓存及临时 LSP 管理器并禁止后续新建实例。
     *
     * <p>示例：
     * <pre>{@code
     * pool.close();
     * }</pre>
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
        Checks.isTrue(!isClosed,
            () -> new IllegalStateException("LspPool is closed: expected open LspPool before acquiring managers"));
    }

    private LspManager evictEldestLocked() {
        if (cachedManagers.size() <= maxCached) {
            return null;
        }
        var iterator = cachedManagers.entrySet().iterator();
        if (!iterator.hasNext()) {
            return null;
        }
        LspManager eldest = iterator.next().getValue();
        iterator.remove();
        return eldest;
    }

    private static Path requireWorkspaceRoot(Path workspaceRoot) {
        Objects.requireNonNull(workspaceRoot,
            "Invalid workspaceRoot \"null\": expected non-null workspace directory Path");
        return workspaceRoot.toAbsolutePath().normalize();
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
            LOGGER.warn("Closing LSP manager failed during {}", reason, closeError);
        }
    }
}
