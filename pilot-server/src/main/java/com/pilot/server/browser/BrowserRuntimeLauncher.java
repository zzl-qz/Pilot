package com.pilot.server.browser;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

import com.pilot.core.browser.BrowserEventListener;
import com.pilot.core.browser.PlaywrightBackend;
import com.pilot.core.tool.Availability;
import com.pilot.kit.util.Checks;
import com.pilot.server.runtime.BundledRuntime;
import com.pilot.server.runtime.SourceLayout;

import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import lombok.Getter;
import lombok.extern.slf4j.Slf4j;

/**
 * 浏览器运行时后台装配、懒加载按需触发、热切换代际仲裁与 sidecar 生命周期管理。
 */
@Slf4j
class BrowserRuntimeLauncher {

    private final BrowserRuntime runtime; // 所属运行时（复用其可覆盖的依赖装配与后端创建钩子）
    private final BrowserHome browserHome; // 浏览器运行目录配置
    private final ObjectMapper mapper; // JSON 编解码器
    private final BrowserRuntimeConfig config; // 运行时配置与环境变量装配
    private final BrowserRuntimeSessionRegistry sessions; // 会话状态与镜像订阅表
    private final Object prepareLock = new Object(); // 串行化后台准备流程，避免并发写目录或拉起多个 sidecar

    private long prepareGeneration; // 准备代际号：热切换或停机时自增以丢弃陈旧探测结果
    private volatile PlaywrightBackend backend; // 当前就绪的 Playwright sidecar 后端
    private volatile String pendingReason = "浏览器运行时尚未启动"; // 后端未就绪时的原因说明
    private volatile BundledRuntime bundledRuntime; // 可选的内置 Node.js 按需准备服务
    private volatile boolean lazy; // 是否开启按需懒下载模式
    private volatile boolean lazyDeferred; // 当前是否处于按需待命态
    private volatile boolean running; // SmartLifecycle 运行态标记
    private volatile Thread worker; // 当前后台准备线程
    private volatile BrowserEventListener eventListener; // 镜像订阅方监听者，后端重建时自动转移

    BrowserRuntimeLauncher(BrowserRuntime runtime, BrowserHome browserHome, ObjectMapper mapper,
        BrowserRuntimeConfig config, BrowserRuntimeSessionRegistry sessions) {
        this.runtime = Checks.isNotNull(runtime, "runtime 不能为空");
        this.browserHome = Checks.isNotNull(browserHome, "browserHome 不能为空");
        this.mapper = Checks.isNotNull(mapper, "mapper 不能为空");
        this.config = Checks.isNotNull(config, "config 不能为空");
        this.sessions = Checks.isNotNull(sessions, "sessions 不能为空");
    }

    PlaywrightBackend backend() {
        return backend;
    }

    String pendingReason() {
        return pendingReason;
    }

    void setBundledRuntime(BundledRuntime bundledRuntime) {
        this.bundledRuntime = bundledRuntime;
    }

    void setLazy(boolean lazy) {
        this.lazy = lazy;
    }

    boolean isLazy() {
        return lazy;
    }

    boolean isLazyDeferred() {
        return lazyDeferred;
    }

    boolean isRunning() {
        return running;
    }

    boolean mirrorCapable() {
        PlaywrightBackend current = backend;
        return current != null && current.mirrorCapable();
    }

    boolean supportsProcessRecording() {
        PlaywrightBackend current = backend;
        return current != null && current.supportsProcessRecording();
    }

    /** 浏览器还没准备好时先存下监听器，已经启动的则要立即换上。 */
    void setEventListener(BrowserEventListener listener) {
        synchronized (runtime) {
            this.eventListener = listener;
            PlaywrightBackend current = backend;
            if (current != null) {
                current.setEventListener(listener);
            }
        }
    }

    /** 必须在持有 runtime 监视器锁时调用。 */
    void startLocked() {
        running = true;
        if (!config.isEnabled()) {
            return;
        }
        BrowserRuntimeConfig.SettingsSnapshot snapshot = config.captureForStart();
        // 外部工具自己管理进程，这里不用准备内置浏览器。
        if (BrowserSettings.MODE_EGO.equals(snapshot.getNextMode())) {
            lazyDeferred = false;
            pendingReason = "";
            log.info("浏览器运行时以 Ego Lite 外部桥接模式启动");
            return;
        }
        // 需要下载且用户没用到浏览器时，先把下载推迟到第一次操作。
        if (lazy && !runtime.isLocallyReadyWithoutDownload(snapshot.getEffectiveEndpoint())) {
            lazyDeferred = true;
            pendingReason = "内置浏览器处于按需待命状态（点击「立即启用」或首次发起 /browser 任务时自动下载并启动）";
            log.info("内置浏览器处于按需懒下载模式，尚未下载 Chromium；首次使用时自动启用");
            return;
        }
        lazyDeferred = false;
        pendingReason = "浏览器运行时正在准备（首次使用需要安装依赖，请稍后再试）";
        launchPrepareLocked(snapshot.getEffectiveEndpoint(), snapshot.isPersistentProfile(), snapshot.getAllowHosts(),
            false);
    }

    /** 必须在持有 runtime 监视器锁时调用。 */
    void ensurePreparedLocked() {
        if (!running || !config.isEnabled() || config.usingEgoEngine() || backend != null || !lazyDeferred) {
            return;
        }
        lazyDeferred = false;
        pendingReason = "浏览器运行时正在准备（首次使用需要安装依赖，请稍后再试）";
        launchPrepareLocked(config.appliedCdpEndpoint(), config.appliedPersistentProfile(), config.appliedCdpAllowHosts(),
            false);
    }

    /** 必须在持有 runtime 监视器锁时调用。 */
    void applyHotSwitchLocked(BrowserRuntimeConfig.SettingsSnapshot snapshot) {
        if (!running || !config.isEnabled() || !snapshot.isChanged()) {
            return;
        }
        config.markApplied(snapshot);
        this.lazyDeferred = false;

        // 先撤下旧浏览器，不能让后续命令继续用已经过期的配置。
        PlaywrightBackend previous = backend;
        backend = null;
        sessions.clearTransientState();
        closeBackendQuietly(previous);

        // 切到 Ego 只用确认工具能不能连上，其他模式还要异步准备。
        if (BrowserSettings.MODE_EGO.equals(snapshot.getNextMode())) {
            EgoBrowserBackend.EgoProbeResult probe = runtime.egoBackend().probe();
            pendingReason = probe.ok() ? "" : probe.error();
            log.info("浏览器运行时已热切换至 Ego Lite 桥接引擎（ok={}，version={}）", probe.ok(), probe.version());
            return;
        }
        pendingReason = switch (snapshot.getNextMode()) {
            case BrowserSettings.MODE_CDP -> "正在连接外部 Chrome（" + snapshot.getEffectiveEndpoint() + "），请稍候…";
            default -> !BrowserSettings.MODE_BUILTIN.equals(snapshot.getPreviousMode())
                ? "正在切回内置 Stealth 浏览器，请稍候…" : "正在重新加载浏览器配置，请稍候…";
        };
        long generation = launchPrepareLocked(snapshot.getEffectiveEndpoint(), snapshot.isPersistentProfile(),
            snapshot.getAllowHosts(), true);
        log.info("浏览器运行时已触发热切换（generation={}，mode={}，persistentProfile={}）", generation, snapshot.getNextMode(),
            snapshot.isPersistentProfile());
    }

    /** 停机时先让正在进行的启动失效，再中断线程并关掉浏览器。 */
    void stop() {
        PlaywrightBackend current;
        Thread currentWorker;
        synchronized (runtime) {
            running = false;
            lazyDeferred = false;
            // 即使准备线程来不及响应中断，完成后也不能再把浏览器挂回来。
            prepareGeneration++;
            current = backend;
            backend = null;
            currentWorker = worker;
            worker = null;
            sessions.clearTransientState();
        }
        // 中断和关闭都放到锁外，避免等着旧线程时又挡住它退出。
        if (currentWorker != null && currentWorker != Thread.currentThread()) {
            currentWorker.interrupt();
        }
        closeBackendQuietly(current);
    }

    /** 判断启动是否还需要下载，决定能不能现在就开始。 */
    boolean isLocallyReadyWithoutDownload(String effectiveCdp) {
        // 连接外部浏览器时，本机不必另装 Chromium。
        if (effectiveCdp != null && !effectiveCdp.isBlank()) {
            return true;
        }
        Path home = browserHome.directory();
        Path sharedRuntime = runtime.sharedRepositoryRuntime(home, SourceLayout.workingDirectory());
        boolean hasPlaywright =
            Files.isDirectory(home.resolve("node_modules").resolve("playwright-core")) || sharedRuntime != null;
        if (!hasPlaywright) {
            return false;
        }
        // 依次查指定位置、当前目录和可复用的仓库目录。
        String browsersDir = config.browsersDir();
        if (!browsersDir.isEmpty() && BrowserProvisioner.hasChromium(Path.of(browsersDir))) {
            return true;
        }
        if (BrowserProvisioner.hasChromium(home.resolve("browsers"))) {
            return true;
        }
        return sharedRuntime != null && BrowserProvisioner.hasChromium(sharedRuntime.resolve("browsers"));
    }

    /** 每次准备都有自己的编号，旧线程即便晚结束也不能覆盖这次启动。 */
    private long launchPrepareLocked(String targetCdp, boolean targetPersistentProfile, String targetCdpAllowHosts,
        boolean switched) {
        long generation = ++prepareGeneration;
        Thread previousWorker = worker;
        if (previousWorker != null && previousWorker != Thread.currentThread() && previousWorker.isAlive()) {
            previousWorker.interrupt();
        }
        Thread thread =
            new Thread(() -> prepare(generation, targetCdp, targetPersistentProfile, targetCdpAllowHosts, switched),
                "pilot-browser-provision");
        thread.setDaemon(true);
        worker = thread;
        thread.start();
        return generation;
    }

    /** 准备过程要串行，同一时间只能有一份安装任务写入运行目录。 */
    private void prepare(long targetGeneration, String targetCdp, boolean targetPersistentProfile,
        String targetCdpAllowHosts, boolean switched) {
        if (switched) {
            notifyBrowserSwitched();
        }
        synchronized (prepareLock) {
            if (!isCurrentGeneration(targetGeneration)) {
                return;
            }
            try {
                // 1. 初始化运行目录并释放最新 sidecar 脚本与 package.json
                Path home = browserHome.directory();
                Files.createDirectories(home);
                Path script = home.resolve(BrowserProvisioner.SCRIPT_NAME);
                BrowserProvisioner.writeSidecarScripts(script);
                BrowserProvisioner.writePackageJson(home);

                // 2. 定位或按需准备 Node.js 运行时
                Path node = ensureNodeExecutable(targetGeneration);
                if (node == null) {
                    return;
                }

                // 3. 解析或安装 playwright-core 依赖（隔离目录允许只读复用仓库共享运行时）
                ResolvedRuntime resolved = resolvePlaywrightRuntime(targetGeneration, home, node);
                if (resolved == null || !isCurrentGeneration(targetGeneration)) {
                    return;
                }

                // 4. 启动候选 sidecar 并握手探测；缺少本地浏览器时按配置下载内置 Chromium 后重试
                boolean headless = targetCdp.isEmpty() && config.resolveHeadless();
                Map<String, String> environment = runtime.sidecarEnvironment(home, headless,
                    resolved.getSharedNodeModules(), resolved.getSharedBrowsers(), targetCdp, targetPersistentProfile,
                    targetCdpAllowHosts);
                PlaywrightBackend candidate =
                    runtime.createBackend(node, script, home, config.idleMillis(headless), environment);
                candidate.setEventListener(eventListener);
                Availability result = candidate.probe();
                if (!result.available() && targetCdp.isEmpty() && config.isProvision() && config.isDownloadChromium()
                    && resolved.getSharedBrowsers() == null && result.reason().contains("没有找到可用的")
                    && isCurrentGeneration(targetGeneration) && runtime.installChromium(home, node)) {
                    candidate.probe();
                }

                // 5. 校验代际后发布新后端（即使探测失败也保留，待外部浏览器就绪后自动重测）
                commitCandidateBackend(targetGeneration, headless, candidate);
            } catch (IOException | RuntimeException e) {
                String reason = "浏览器运行时准备失败：" + e.getMessage();
                updatePendingReason(targetGeneration, reason);
                log.warn(reason, e);
            }
        }
    }

    /** 先找现成的 Node，没找到且允许自动准备时再安装。 */
    private Path ensureNodeExecutable(long targetGeneration) {
        Path node = runtime.resolveNodeExecutable();
        if (node == null && bundledRuntime != null && config.isProvision()) {
            updatePendingReason(targetGeneration, "正在按需准备内置 Node.js 运行时，请稍候…");
            bundledRuntime.ensureNode();
            node = runtime.resolveNodeExecutable();
        }
        if (node == null) {
            String reason = "没有找到 Node.js（浏览器验证需要 Node 22）。安装 Node，或开启内置运行时自动准备后重试。";
            updatePendingReason(targetGeneration, reason);
            log.warn(reason);
        }
        return node;
    }

    /** 优先用当前目录的依赖，能复用仓库里的安装就不重复下载。 */
    private ResolvedRuntime resolvePlaywrightRuntime(long targetGeneration, Path home, Path node) {
        Path playwright = home.resolve("node_modules").resolve("playwright-core");
        if (Files.isDirectory(playwright)) {
            return new ResolvedRuntime(null, null);
        }
        Path sharedRuntime = runtime.sharedRepositoryRuntime(home, SourceLayout.workingDirectory());
        if (sharedRuntime != null) {
            Path sharedNodeModules = sharedRuntime.resolve("node_modules");
            Path sharedBrowsers = null;
            // 可以只借用依赖，只有本地也没浏览器时才借用仓库里的 Chromium。
            if (config.browsersDir().isEmpty() && !BrowserProvisioner.hasChromium(home.resolve("browsers"))
                && BrowserProvisioner.hasChromium(sharedRuntime.resolve("browsers"))) {
                sharedBrowsers = sharedRuntime.resolve("browsers");
            }
            log.info("隔离目录 {} 未安装 playwright-core，只读复用主仓库共享运行时 {}（日志与会话端点仍保持隔离）", home, sharedRuntime);
            return new ResolvedRuntime(sharedNodeModules, sharedBrowsers);
        }
        // 找过所有可复用位置后，再根据用户设置决定是否安装。
        if (!config.isProvision()) {
            updatePendingReason(targetGeneration, "浏览器依赖 playwright-core 尚未安装（目录：" + home
                + "），且自动安装已关闭（pilot.browser.provision=false）。可开启自动安装，或通过 --pilot.browser.home 指向已准备的浏览器运行时目录。");
            return null;
        }
        if (!runtime.install(home, node)) {
            updatePendingReason(targetGeneration,
                "安装 playwright-core 失败（目录：" + home + "，需要能访问 npm 源）。日志：" + home.resolve("install.log"));
            return null;
        }
        return new ResolvedRuntime(null, null);
    }

    /** 浏览器准备期间用户可能已改过配置，过期的结果不能接管后续操作。 */
    private void commitCandidateBackend(long targetGeneration, boolean headless, PlaywrightBackend candidate) {
        boolean accepted;
        synchronized (runtime) {
            // 检查启动编号和换上新浏览器必须在同一把锁下完成。
            accepted = running && targetGeneration == prepareGeneration;
            if (accepted) {
                config.setLastHeadless(headless);
                candidate.setEventListener(eventListener);
                backend = candidate;
            }
        }
        // 锁外关掉过期进程，只有真正接手的浏览器才需要恢复画面订阅。
        if (!accepted) {
            closeBackendQuietly(candidate);
        } else {
            sessions.replayMirrorSubscriptions(candidate);
        }
    }

    private boolean isCurrentGeneration(long targetGeneration) {
        synchronized (runtime) {
            return running && targetGeneration == prepareGeneration;
        }
    }

    /** 旧线程迟到的报错不能盖掉新一轮的准备进度。 */
    private void updatePendingReason(long targetGeneration, String reason) {
        synchronized (runtime) {
            if (targetGeneration == prepareGeneration) {
                this.pendingReason = reason;
            }
        }
    }

    /** 切换时让前端按浏览器关闭处理，清掉旧页面的画面和地址。 */
    private void notifyBrowserSwitched() {
        BrowserEventListener listener = eventListener;
        if (listener == null) {
            return;
        }
        try {
            ObjectNode payload = mapper.createObjectNode();
            payload.put("event", "browser-closed");
            payload.put("reason", "cdp-switched");
            listener.onEvent("", "browser-closed", payload);
        } catch (RuntimeException e) {
            log.debug("通知浏览器热切换事件失败：{}", e.getMessage());
        }
    }

    private static void closeBackendQuietly(PlaywrightBackend target) {
        if (target == null) {
            return;
        }
        try {
            target.close();
        } catch (RuntimeException e) {
            log.warn("关闭旧浏览器后端时发生异常：{}", e.getMessage());
        }
    }

    @Getter
    private static class ResolvedRuntime {

        private final Path sharedNodeModules; // 只读复用的主仓库 node_modules 目录
        private final Path sharedBrowsers; // 只读复用的主仓库 browsers 目录

        private ResolvedRuntime(Path sharedNodeModules, Path sharedBrowsers) {
            this.sharedNodeModules = sharedNodeModules;
            this.sharedBrowsers = sharedBrowsers;
        }
    }
}
