package com.pilot.server.runtime;

import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.SmartLifecycle;
import org.springframework.stereotype.Component;

import com.pilot.core.runtime.bootstrap.RuntimeEnvironment;
import com.pilot.kit.util.Checks;
import com.pilot.server.store.PilotDataDir;

import lombok.extern.slf4j.Slf4j;

/**
 * 内置运行时生命周期管理：为技能脚本与本机能力按需准备私有 Python 3.12 和 Node 22。
 * Python 落在内置运行时根目录（显式配置数据目录时为数据目录下的 runtime），Node 共用源码启动器校验缓存。
 */
@Component
@Slf4j
public class BundledRuntime implements SmartLifecycle {

    private final boolean provision; // 是否允许自动下载缺失运行时
    private final Path runtimeRoot; // 内置运行时根目录
    private final BundledRuntimeInstaller installer; // 运行时定位、下载与解压协作者
    private final AtomicReference<Thread> provisionThread = new AtomicReference<>(); // 后台下载线程引用
    private final Object nodeLock = new Object(); // 私有 Node 安装互斥锁
    private volatile boolean lazy; // 是否启用按需懒下载策略
    private volatile boolean running; // 生命周期运行标记

    public BundledRuntime(PilotDataDir dataDir, @Value("${pilot.runtime.provision:true}") boolean provision) {
        Checks.isNotNull(dataDir, "dataDir 不能为空");
        this.provision = provision;
        this.runtimeRoot = resolveRuntimeRoot(SourceLayout.workingDirectory(), dataDir.file("runtime"),
            dataDir.explicitlyConfigured());
        this.installer = new BundledRuntimeInstaller(provision);
    }

    /** 设置是否按需懒下载私有运行时 */
    @Autowired(required = false)
    public void setLazy(@Value("${pilot.runtime.lazy:true}") boolean lazy) {
        this.lazy = lazy;
    }

    /** 返回当前是否处于按需懒下载模式（避免阻塞首次冷启动） */
    public boolean isLazy() {
        return lazy;
    }

    @Override
    public void start() {
        // 启动阶段绝不阻塞主线程联网：只先发布本机已有缓存，缺失运行时按 lazy 策略决定是否异步预热
        publish(runtimeRoot);
        running = true;
        boolean needPython = BundledRuntimeInstaller.findBin(runtimeRoot.resolve("python"), "python3", "python.exe") == null;
        boolean needNode = !hasLocalNode();
        if (provision && !lazy && (needPython || needNode)) {
            launchProvisionInBackground();
        }
    }

    /** 按需同步准备私有 Node.js（供浏览器 sidecar 或技能脚本在系统缺少 Node 22 时调用） */
    public Path ensureNode() {
        Path existing = installer.localNodeExecutable(runtimeRoot);
        if (existing != null) {
            publish(runtimeRoot);
            return existing;
        }
        if (!provision) {
            return null;
        }
        synchronized (nodeLock) {
            Path rechecked = installer.localNodeExecutable(runtimeRoot);
            if (rechecked != null) {
                publish(runtimeRoot);
                return rechecked;
            }
            Path installed = installer.managedNode(true);
            if (installed != null) {
                publish(runtimeRoot);
            }
            return installed;
        }
    }

    /** 按需同步准备私有 Python（供本机技能脚本首次需要时调用） */
    public boolean ensurePython() {
        if (BundledRuntimeInstaller.findBin(runtimeRoot.resolve("python"), "python3", "python.exe") != null) {
            publish(runtimeRoot);
            return true;
        }
        if (!provision) {
            return false;
        }
        Thread active = provisionThread.get();
        if (active == null) {
            running = true;
            launchProvisionInBackground();
            active = provisionThread.get();
        }
        if (active != null && active != Thread.currentThread()) {
            try {
                active.join();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return false;
            }
        }
        return BundledRuntimeInstaller.findBin(runtimeRoot.resolve("python"), "python3", "python.exe") != null;
    }

    @Override
    public void stop() {
        running = false;
        Thread worker = provisionThread.getAndSet(null);
        if (worker != null) {
            worker.interrupt();
        }
    }

    @Override
    public boolean isRunning() {
        return running;
    }

    @Override
    public int getPhase() {
        return Integer.MIN_VALUE;
    }

    /** 返回实际生效的内置运行时根目录 */
    Path runtimeRoot() {
        return runtimeRoot;
    }

    /**
     * 解析内置运行时根目录：显式配置 pilot.data.dir / PILOT_DATA_DIR 时优先使用数据目录下的 runtime，
     * 避免在 worktree 中重复下载；否则沿用源码树仓库根或当前工作目录的 .pilot/runtime。
     */
    static Path resolveRuntimeRoot(Path workingDir, Path dataRuntime, boolean dataDirConfigured) {
        Path current = Checks.isNotNull(workingDir, "workingDir 不能为空").toAbsolutePath().normalize();
        if (dataDirConfigured) {
            return dataRuntime;
        }
        Path root = SourceLayout.serverRoot(current);
        return SourceLayout.bundledRuntime(root == null ? current : root);
    }

    static List<String> tarExtractCommand(Path parent, Path tar, Path unpack) {
        return BundledRuntimeInstaller.tarExtractCommand(parent, tar, unpack);
    }

    private void launchProvisionInBackground() {
        Thread worker = new Thread(this::provisionInBackground, "pilot-bundled-runtime");
        worker.setDaemon(true);
        if (provisionThread.compareAndSet(null, worker)) {
            worker.start();
        }
    }

    private void provisionInBackground() {
        try {
            if (!running) {
                return;
            }
            if (!hasLocalNode()) {
                synchronized (nodeLock) {
                    if (running && !hasLocalNode()) {
                        installer.managedNode(true);
                    }
                }
            }
            if (!running) {
                return;
            }
            installer.ensurePython(runtimeRoot.resolve("python"));
            if (running) {
                publish(runtimeRoot);
            }
        } catch (RuntimeException e) {
            log.warn("后台准备内置运行时失败：{}", e.toString());
        } finally {
            provisionThread.set(null);
        }
    }

    private boolean hasLocalNode() {
        return installer.localNodeExecutable(runtimeRoot) != null;
    }

    private void publish(Path root) {
        List<String> bins = installer.collectBundledBins(root);
        if (bins.isEmpty()) {
            return;
        }
        String value = RuntimeEnvironment.publishBundledBins(bins);
        log.info("技能脚本使用内置运行环境：{}", value);
    }
}
