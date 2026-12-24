package com.pilot.server.search;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.channels.SocketChannel;
import java.nio.file.Path;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.SmartLifecycle;
import org.springframework.stereotype.Component;

import com.pilot.kit.util.Checks;
import com.pilot.server.config.WebSearchProperties;
import com.pilot.server.runtime.BundledRuntime;
import com.pilot.server.store.PilotDataDir;

import lombok.extern.slf4j.Slf4j;

/**
 * 本机零 Python 搜索运行时：默认由进程内 Rust pilot-websearch 并发元搜索驱动（冷启动 &lt;10ms），
 * 在回环地址提供兼容 SearXNG JSON 协议的轻量网关；若用户已运行外部 SearXNG 进程则自动复用，互不冲突。
 */
@Component
@Slf4j
public class LocalSearchRuntime implements SmartLifecycle {

    public record RuntimeStatus(boolean localEnabled, boolean managed, boolean running, boolean portOpen,
        boolean settingsUpToDate, String endpoint, String settingsPath, String logPath, String message,
        boolean lazyStandby) {
    }

    private final WebSearchProperties properties; // 联网搜索默认配置
    private final PilotDataDir dataDir; // Pilot 数据目录
    private final LocalSearchGateway.SearchBackend backend; // 底层原生搜索引擎接口
    private final LegacySearxngCleanup legacySearxngCleanup; // 旧版遗留 SearXNG 进程清理器
    private final Object lifecycleLock = new Object(); // 启停与重启并发互斥锁
    private WebSearchSettings webSearchSettings; // 运行时代理配置（可选注入）
    private volatile boolean lazy; // 是否开启按需冷启动待命模式
    private volatile LocalSearchGateway gateway; // 当前运行中的本机回环网关
    private volatile boolean running; // 运行时存活标记

    @Autowired
    public LocalSearchRuntime(WebSearchProperties properties, PilotDataDir dataDir) {
        this(properties, dataDir, LocalSearchGateway.NATIVE_BACKEND);
    }

    LocalSearchRuntime(WebSearchProperties properties, PilotDataDir dataDir, LocalSearchGateway.SearchBackend backend) {
        this.properties = Checks.isNotNull(properties, "搜索默认配置不能为空");
        this.dataDir = Checks.isNotNull(dataDir, "PilotDataDir 不能为空");
        this.backend = Checks.isNotNull(backend, "搜索后端不能为空");
        this.legacySearxngCleanup = new LegacySearxngCleanup(this.properties, this.dataDir);
    }

    @Autowired(required = false)
    public void setWebSearchSettings(WebSearchSettings webSearchSettings) {
        this.webSearchSettings = webSearchSettings;
    }

    /** 保留注入签名以兼容既有 Spring 装配；零 Python 原生引擎无需外部 Python 运行时 */
    @Autowired(required = false)
    public void setBundledRuntime(BundledRuntime bundledRuntime) {
        if (bundledRuntime != null) {
            log.debug("本地搜索已切换至零 Python Rust 原生引擎，无需依赖 BundledRuntime");
        }
    }

    @Autowired(required = false)
    public void setLazy(@Value("${pilot.web-search.lazy:true}") boolean lazy) {
        this.lazy = lazy;
    }

    public boolean isLazy() {
        return lazy;
    }

    /** 服务启动时先判断搜索地址归谁管理，再决定要不要立即启动。 */
    @Override
    public void start() {
        synchronized (lifecycleLock) {
            String host = properties.managedHost();
            if (host == null) {
                return;
            }
            InetSocketAddress address = managedAddress(host);
            // 本机端口已有可复用的服务时，就不再启动第二个。
            if (reuseRunningExternalLocked(address)) {
                return;
            }
            // 按需模式把首次启动留到用户真的发起搜索时。
            if (lazy) {
                log.info("本机原生 Rust 搜索处于按需待命模式，首次联网搜索时毫秒级启动（零 Python 依赖）");
                return;
            }
            startManagedLocked();
        }
    }

    /** 首次真正需要本机搜索时按需启动；已在运行或不可托管时快速返回 */
    public boolean ensureStarted() {
        String host = properties.managedHost();
        if (host == null) {
            return false;
        }
        InetSocketAddress address = managedAddress(host);
        if (isRunning() && portOpen(address)) {
            return true;
        }
        // 两个请求可能同时触发第一次搜索，拿到锁后再看一次服务是否已经启动。
        synchronized (lifecycleLock) {
            if (isRunning() && portOpen(address)) {
                return true;
            }
            return startManagedLocked();
        }
    }

    /** 旧版由 Pilot 启动的服务尝试清理，其他正在监听的服务可以直接复用。 */
    private boolean reuseRunningExternalLocked(InetSocketAddress address) {
        if (!portOpen(address)) {
            return false;
        }
        if (legacySearxngCleanup.terminateIfPresent(address) && !portOpen(address)) {
            return false;
        }
        log.info("{} 已有外部搜索服务在监听，直接复用", properties.endpoint());
        running = true;
        return true;
    }

    /** 已经持有启动锁，先看是否有现成服务，再决定要不要绑定本机端口。 */
    private boolean startManagedLocked() {
        String host = properties.managedHost();
        if (host == null) {
            return false;
        }
        InetSocketAddress address = managedAddress(host);
        if (gateway != null && gateway.isRunning()) {
            running = true;
            return true;
        }
        // 外部服务也能满足搜索请求，只有准备自己启动时才需要本机原生库。
        if (reuseRunningExternalLocked(address)) {
            return true;
        }
        if (!backend.isAvailable()) {
            log.warn("原生 Rust 搜索引擎未加载，无法启动零 Python 本地搜索；请启用原生库或配置外部 SearXNG 地址");
            running = false;
            return false;
        }

        long startNanos = System.nanoTime();
        try {
            // 启动时传入获取代理的方法，之后用户改设置不必重启服务。
            gateway = LocalSearchGateway.start(address, backend, this::effectiveProxy);
            running = true;
            long elapsedMs = (System.nanoTime() - startNanos) / 1_000_000L;
            log.info("本机零 Python Rust 元搜索网关已启动：{}/search（冷启动 {}ms）", properties.endpoint(), elapsedMs);
            return true;
        } catch (IOException e) {
            log.warn("启动本机原生搜索网关失败（{}）：{}", properties.endpoint(), e.getMessage());
            running = false;
            return false;
        }
    }

    /** 停止自己创建的网关，外部监听的服务只检查是否是旧版遗留进程。 */
    @Override
    public void stop() {
        LocalSearchGateway active = gateway;
        gateway = null;
        if (active != null) {
            active.stop();
        }
        running = false;
        stopLegacySearxngIfPresent();
    }

    /** 只检查应用自己管理的地址，由清理程序再核对占着端口的是否为旧版搜索服务。 */
    private void stopLegacySearxngIfPresent() {
        String host = properties.managedHost();
        if (host == null) {
            return;
        }
        InetSocketAddress address = managedAddress(host);
        if (portOpen(address)) {
            legacySearxngCleanup.terminateIfPresent(address);
        }
    }

    /** 复用外部服务时没有本地网关对象，也可以处于运行状态。 */
    @Override
    public boolean isRunning() {
        LocalSearchGateway active = gateway;
        return running && (active == null || active.isRunning());
    }

    /** 给设置页说明搜索是本机启动的、复用外部服务，还是还没用到。 */
    public RuntimeStatus status() {
        String host = properties.managedHost();
        Path dataRoot = dataDir.file("websearch");
        String settingsPath = dataRoot.resolve("native-websearch").toString();
        String logPath = dataRoot.resolve("native-websearch.log").toString();
        // 用户自己配置的外部服务不归这里启停，不能按本机进程判断它是否正常。
        if (host == null) {
            String message = properties.local() ? "当前搜索地址不是本机回环 HTTP 根地址，由外部 SearXNG 服务自行管理"
                : "本机搜索自动拉起已关闭（pilot.web-search.local=false）";
            return new RuntimeStatus(properties.local(), false, isRunning(), false, true, properties.endpoint(),
                settingsPath, logPath, message, false);
        }

        InetSocketAddress address = managedAddress(host);
        boolean open = portOpen(address);
        LocalSearchGateway active = gateway;
        boolean ownedAlive = active != null && active.isRunning();
        boolean standby = false;
        String message;
        // 端口能连通不一定就是 Pilot 刚刚启动的那一个服务。
        if (ownedAlive && open) {
            message = "本机原生 Rust 元搜索引擎运行中（零 Python · 进程内托管）";
        } else if (open) {
            message = "端口已监听（外部 SearXNG 进程）";
        } else if (lazy) {
            standby = true;
            message = "本机原生 Rust 搜索按需待命（首次联网搜索或点击下方启动按钮时毫秒级启动，零 Python 依赖）";
        } else if (!backend.isAvailable()) {
            message = "原生 Rust 搜索引擎未加载，请启用原生加速库或配置外部 SearXNG 地址";
        } else {
            message = "本机原生 Rust 搜索未运行";
        }
        return new RuntimeStatus(properties.local(), true, isRunning() && open, open, true, properties.endpoint(),
            settingsPath, logPath, message, standby);
    }

    /** 重启本机原生 Rust 搜索网关；若端口被外部 SearXNG 占用则保持外部进程不变并提示 */
    public RuntimeStatus restart() {
        synchronized (lifecycleLock) {
            String host = properties.managedHost();
            if (host == null) {
                return status();
            }
            InetSocketAddress address = managedAddress(host);
            LocalSearchGateway active = gateway;
            // 有自己的网关就停止它，端口被其他服务占用时不能直接替用户重启。
            if (active != null) {
                gateway = null;
                active.stop();
                running = false;
            } else if (portOpen(address) && !legacySearxngCleanup.terminateIfPresent(address)) {
                RuntimeStatus current = status();
                String msg = "端口 " + address.getPort() + " 当前由外部 SearXNG 进程占用，请重启该外部进程或改用其他端口";
                return new RuntimeStatus(current.localEnabled(), current.managed(), current.running(), true, true,
                    current.endpoint(), current.settingsPath(), current.logPath(), msg, false);
            }
            boolean started = startManagedLocked();
            // 重新读取实际监听状态，避免只凭启动方法的返回值提示成功。
            RuntimeStatus after = status();
            String msg = started && after.portOpen() ? "已重启本机原生 Rust 元搜索网关（零 Python）" : after.message();
            return new RuntimeStatus(after.localEnabled(), after.managed(), after.running(), after.portOpen(), true,
                after.endpoint(), after.settingsPath(), after.logPath(), msg, false);
        }
    }

    @Override
    public int getPhase() {
        return Integer.MIN_VALUE + 1;
    }

    private InetSocketAddress managedAddress(String host) {
        return new InetSocketAddress(host, properties.endpointUri().getPort());
    }

    private String effectiveProxy() {
        return webSearchSettings != null ? webSearchSettings.effectiveProxy() : properties.proxy();
    }

    /** 只短暂尝试连接端口，用来判断是否有人监听。 */
    static boolean portOpen(InetSocketAddress address) {
        try (SocketChannel channel = SocketChannel.open()) {
            channel.socket().connect(address, 400);
            return true;
        } catch (IOException e) {
            log.trace("探测端口 {} 未监听：{}", address, e.getMessage());
            return false;
        }
    }
}
