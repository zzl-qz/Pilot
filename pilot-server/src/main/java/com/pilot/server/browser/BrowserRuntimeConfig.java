package com.pilot.server.browser;

import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;

import lombok.Getter;
import lombok.extern.slf4j.Slf4j;

/**
 * 浏览器运行时配置、主机访问策略与 sidecar 进程环境变量装配。
 */
@Slf4j
class BrowserRuntimeConfig {

    private final boolean enabled; // 是否启用浏览器运行时
    private final boolean provision; // 是否允许自动安装 playwright-core 与运行时依赖
    private final boolean downloadChromium; // 缺失浏览器时是否允许自动下载内置 Chromium
    private final boolean headlessConfigured; // 配置要求的有头/无头模式（实际生效值叠加无桌面降级）
    private final boolean preferBundled; // 是否优先使用内置 Chromium
    private final String browsersDir; // 自定义 Chromium 下载目录（空表示落到运行目录下 browsers）
    private final long idleShutdownSeconds; // >=0 显式秒数；-1 自动（无头 10 分钟，有头不回收）
    private final String allowHosts; // 静态配置的外网放行主机清单
    private final String denyHosts; // 静态配置的外网拒绝主机清单

    private volatile String cdpEndpoint; // 外部 Chrome CDP 端点；留空表示仅使用内置浏览器
    private volatile boolean persistentProfile; // 内置浏览器是否启用持久化档案
    private volatile String cdpAllowHosts = ""; // 动态补充放行主机清单
    private volatile String engineMode = BrowserSettings.MODE_BUILTIN; // 当前目标引擎模式
    private volatile BrowserSettings browserSettings; // 持久化浏览器设置来源
    private volatile BrowserDomainTrustStore domainTrust; // 动态信任域名存储
    private volatile String sensitiveHosts = ""; // 敏感主机规则
    private volatile String sensitiveAllowHosts = ""; // 敏感主机白名单
    private volatile long maxDownloadBytes = 0L; // 单次下载大小上限（0 表示不限）

    private volatile boolean endpointUpdated; // 是否已通过热更新覆盖过 CDP 端点
    private volatile boolean persistentProfileUpdated; // 是否已通过热更新覆盖过持久化档案开关
    private volatile boolean cdpAllowHostsUpdated; // 是否已通过热更新覆盖过放行主机清单
    private volatile boolean engineModeUpdated; // 是否已通过热更新覆盖过引擎模式

    private volatile String appliedCdpEndpoint = ""; // 最近一次已生效的外部 CDP 端点
    private volatile boolean appliedPersistentProfile; // 最近一次已生效的持久化档案开关
    private volatile String appliedCdpAllowHosts = ""; // 最近一次已生效的补充放行主机清单
    private volatile String appliedEngineMode = BrowserSettings.MODE_BUILTIN; // 最近一次已生效的引擎模式
    private volatile String appliedTrustedDomains = ""; // 最近一次已生效的信任域名快照
    private volatile boolean lastHeadless = true; // 最近一次装配实际生效的 headless（含无桌面降级）

    BrowserRuntimeConfig(boolean enabled, boolean provision, boolean downloadChromium, boolean headless,
        boolean preferBundled, String browsersDir, long idleShutdownSeconds, String allowHosts, String denyHosts,
        String cdpEndpoint) {
        this.enabled = enabled;
        this.provision = provision;
        this.downloadChromium = downloadChromium;
        this.headlessConfigured = headless;
        this.preferBundled = preferBundled;
        this.browsersDir = browsersDir == null ? "" : browsersDir.strip();
        this.idleShutdownSeconds = idleShutdownSeconds;
        this.allowHosts = allowHosts == null ? "" : allowHosts.strip();
        this.denyHosts = denyHosts == null ? "" : denyHosts.strip();
        this.cdpEndpoint = safeNormalizeCdpEndpoint(cdpEndpoint);
    }

    boolean isEnabled() {
        return enabled;
    }

    boolean isProvision() {
        return provision;
    }

    boolean isDownloadChromium() {
        return downloadChromium;
    }

    String browsersDir() {
        return browsersDir;
    }

    String appliedCdpEndpoint() {
        return appliedCdpEndpoint;
    }

    boolean appliedPersistentProfile() {
        return appliedPersistentProfile;
    }

    String appliedCdpAllowHosts() {
        return appliedCdpAllowHosts;
    }

    void setLastHeadless(boolean headless) {
        this.lastHeadless = headless;
    }

    void setDomainTrust(BrowserDomainTrustStore domainTrust) {
        this.domainTrust = domainTrust;
    }

    /** 配置可能晚于用户操作到达，已经改过的项不能又被初始值覆盖。 */
    void setBrowserSettings(BrowserSettings browserSettings) {
        this.browserSettings = browserSettings;
        if (browserSettings == null) {
            return;
        }
        // 四项设置分别看是否有过更新，改了地址不代表也改了账号选项。
        if (!endpointUpdated) {
            this.cdpEndpoint = safeNormalizeCdpEndpoint(browserSettings.cdpEndpoint());
        }
        if (!persistentProfileUpdated) {
            this.persistentProfile = browserSettings.persistentProfile();
        }
        if (!cdpAllowHostsUpdated) {
            this.cdpAllowHosts = BrowserSettings.normalizeAllowHosts(browserSettings.cdpAllowHosts());
        }
        if (!engineModeUpdated) {
            this.engineMode = browserSettings.engineMode();
        }
    }

    void setSensitiveRules(String sensitiveHosts, String sensitiveAllowHosts, long maxDownloadBytes) {
        this.sensitiveHosts = sensitiveHosts == null ? "" : sensitiveHosts.strip();
        this.sensitiveAllowHosts = sensitiveAllowHosts == null ? "" : sensitiveAllowHosts.strip();
        this.maxDownloadBytes = Math.max(0L, maxDownloadBytes);
    }

    /** 允许用户清空原先的地址，所以要区分还没设置和设置成空。 */
    String activeCdpEndpoint() {
        String current = !endpointUpdated && browserSettings != null ? browserSettings.cdpEndpoint() : this.cdpEndpoint;
        return current == null ? "" : current;
    }

    boolean activePersistentProfile() {
        return !persistentProfileUpdated && browserSettings != null ? browserSettings.persistentProfile()
            : this.persistentProfile;
    }

    String activeCdpAllowHosts() {
        String current =
            !cdpAllowHostsUpdated && browserSettings != null ? browserSettings.cdpAllowHosts() : this.cdpAllowHosts;
        return current == null ? "" : current;
    }

    /** 旧配置没写引擎类型时，用调试地址判断是否连接外部浏览器。 */
    String activeEngineMode() {
        if (!engineModeUpdated && browserSettings != null) {
            return browserSettings.engineMode();
        }
        return engineMode == null || engineMode.isBlank()
            ? (activeCdpEndpoint().isEmpty() ? BrowserSettings.MODE_BUILTIN : BrowserSettings.MODE_CDP) : engineMode;
    }

    boolean usingExternalCdp() {
        return BrowserSettings.MODE_CDP.equals(activeEngineMode()) && !activeCdpEndpoint().isEmpty();
    }

    boolean usingEgoEngine() {
        return BrowserSettings.MODE_EGO.equals(activeEngineMode());
    }

    boolean headless() {
        return !usingExternalCdp() && !usingEgoEngine() && lastHeadless;
    }

    /** 启动时采集当前生效配置快照并标记为已应用，供启动流程直接消费。 */
    SettingsSnapshot captureForStart() {
        String effectiveMode = activeEngineMode();
        String rawEndpoint = activeCdpEndpoint();
        // 界面可以记住上次填的地址，但只有选了外部浏览器才用它连接。
        String effectiveCdp = BrowserSettings.MODE_CDP.equals(effectiveMode) ? rawEndpoint : "";
        boolean effectivePersistent = activePersistentProfile();
        String effectiveAllowHosts = activeCdpAllowHosts();
        String trusted = currentTrustedDomains();

        // 保留用户填写的值，另外记一份本次启动实际用到的值。
        this.cdpEndpoint = rawEndpoint;
        this.persistentProfile = effectivePersistent;
        this.cdpAllowHosts = effectiveAllowHosts;
        this.engineMode = effectiveMode;
        applySnapshot(effectiveCdp, effectivePersistent, effectiveAllowHosts, effectiveMode, trusted);
        return new SettingsSnapshot(effectiveCdp, effectivePersistent, effectiveAllowHosts, effectiveMode,
            effectiveMode, trusted, true);
    }

    /** 校验并记录新的运行时设置，返回变更对比结果供决定是否触发热切换。 */
    SettingsSnapshot prepareUpdate(String normalizedEndpoint, boolean nextPersistentProfile, String normalizedAllowHosts,
        String rawEngineMode) {
        String nextEndpoint = BrowserSettings.normalizeCdpEndpoint(normalizedEndpoint);
        String nextAllowHosts = BrowserSettings.normalizeAllowHosts(normalizedAllowHosts);
        String explicitMode = BrowserSettings.normalizeEngineMode(rawEngineMode);
        // 明确选了引擎就按选择走，不能因为还存着旧地址就自动切回去。
        String nextMode = explicitMode != null ? explicitMode
            : (nextEndpoint.isEmpty() ? BrowserSettings.MODE_BUILTIN : BrowserSettings.MODE_CDP);
        String effectiveEndpoint = BrowserSettings.MODE_CDP.equals(nextMode) ? nextEndpoint : "";
        String currentTrusted = currentTrustedDomains();
        // 比较的是当前浏览器实际用的值，信任站点变化也要算进去。
        boolean changed = !appliedCdpEndpoint.equals(effectiveEndpoint)
            || appliedPersistentProfile != nextPersistentProfile
            || !appliedCdpAllowHosts.equals(nextAllowHosts)
            || !appliedEngineMode.equals(nextMode)
            || !appliedTrustedDomains.equals(currentTrusted);
        String previousMode = appliedEngineMode;

        // 先记住这次选择，等启动方真正接手新设置后再标记已应用。
        this.cdpEndpoint = nextEndpoint;
        this.endpointUpdated = true;
        this.persistentProfile = nextPersistentProfile;
        this.persistentProfileUpdated = true;
        this.cdpAllowHosts = nextAllowHosts;
        this.cdpAllowHostsUpdated = true;
        this.engineMode = nextMode;
        this.engineModeUpdated = true;
        this.lastHeadless = BrowserSettings.MODE_BUILTIN.equals(nextMode) && resolveHeadless();
        return new SettingsSnapshot(effectiveEndpoint, nextPersistentProfile, nextAllowHosts, nextMode, previousMode,
            currentTrusted, changed);
    }

    void markApplied(SettingsSnapshot snapshot) {
        applySnapshot(snapshot.getEffectiveEndpoint(), snapshot.isPersistentProfile(), snapshot.getAllowHosts(),
            snapshot.getNextMode(), snapshot.getTrustedDomains());
    }

    /** 已有站点限制时才补充本次授权，免得凭空把可访问范围缩到几个站点。 */
    EgoBrowserBackend.HostPolicy currentEgoHostPolicy() {
        String effectiveAllow = allowHosts;
        if (!effectiveAllow.isEmpty()) {
            effectiveAllow = mergeAllowHosts(mergeAllowHosts(effectiveAllow, activeCdpAllowHosts()),
                currentTrustedDomains());
        }
        return new EgoBrowserBackend.HostPolicy(effectiveAllow, denyHosts);
    }

    /** 有头/无头的实际生效值：配置值叠加无桌面降级。 */
    boolean resolveHeadless() {
        if (!headlessConfigured && !BrowserRuntime.desktopAvailable()) {
            log.warn("配置为有头，但当前环境没有桌面会话（Windows 服务会话 / 无 DISPLAY），自动降级为无头运行");
            return true;
        }
        return headlessConfigured;
    }

    /** 空闲回收策略：显式秒数优先；自动模式下无头 10 分钟，有头不回收。 */
    long idleMillis(boolean headless) {
        if (idleShutdownSeconds >= 0) {
            return idleShutdownSeconds * 1000L;
        }
        return headless ? 10 * 60_000L : 0L;
    }

    /** 把这次启动要用的目录、登录状态和站点限制传给浏览器进程。 */
    Map<String, String> sidecarEnvironment(Path home, boolean headless, Path sharedNodeModules, Path sharedBrowsers,
        String targetCdpEndpoint, boolean targetPersistentProfile, String targetCdpAllowHosts) {
        Map<String, String> env = new LinkedHashMap<>();
        Path effectiveBrowsers =
            sharedBrowsers != null ? sharedBrowsers : BrowserProvisioner.browsersPath(home, browsersDir);
        env.put("PLAYWRIGHT_BROWSERS_PATH", effectiveBrowsers.toString());
        env.put("PILOT_BROWSER_HEADLESS", headless ? "true" : "false");
        if (sharedNodeModules != null) {
            env.put("NODE_PATH", sharedNodeModules.toAbsolutePath().normalize().toString());
        }
        if (!preferBundled) {
            env.put("PILOT_BROWSER_PREFER_BUNDLED", "false");
        }
        String effectiveCdp = targetCdpEndpoint == null ? "" : targetCdpEndpoint;
        // 外部浏览器沿用自己的用户目录，不要给它套用内置浏览器的登录状态。
        if (targetPersistentProfile && effectiveCdp.isEmpty()) {
            env.put("PILOT_BROWSER_PERSISTENT_PROFILE", "true");
            env.put("PILOT_BROWSER_PROFILE_DIR", home.resolve("profile").toAbsolutePath().normalize().toString());
        }
        String mergedHosts = mergeAllowHosts(mergeAllowHosts(allowHosts, targetCdpAllowHosts), currentTrustedDomains());

        // 主机清单与外部端点统一交给 sidecar 判定：留空即保持原有保守默认，写错由 sidecar 忽略
        Map<String, String> passthrough = new LinkedHashMap<>();
        passthrough.put("PILOT_BROWSER_ALLOW_HOSTS", mergedHosts);
        passthrough.put("PILOT_BROWSER_DENY_HOSTS", denyHosts);
        passthrough.put("PILOT_BROWSER_CDP", effectiveCdp);
        passthrough.put("PILOT_BROWSER_SENSITIVE_HOSTS", sensitiveHosts);
        passthrough.put("PILOT_BROWSER_SENSITIVE_ALLOW_HOSTS", sensitiveAllowHosts);
        if (maxDownloadBytes > 0) {
            passthrough.put("PILOT_BROWSER_MAX_DOWNLOAD_BYTES", Long.toString(maxDownloadBytes));
        }
        passthrough.forEach((key, value) -> {
            if (!value.isEmpty()) {
                env.put(key, value);
            }
        });
        return env;
    }

    /** 把配置文件和运行期间新增的站点合在一起。 */
    static String mergeAllowHosts(String configured, String dynamic) {
        String base = configured == null ? "" : configured.strip();
        String extra = BrowserSettings.normalizeAllowHosts(dynamic);
        if (extra.isEmpty()) {
            return base;
        }
        if (base.isEmpty()) {
            return extra;
        }
        // 同一个站点只保留第一次出现的位置，免得每次拼接顺序都变。
        Set<String> merged = new LinkedHashSet<>();
        for (String raw : new String[] {base, extra}) {
            addNormalizedHosts(merged, raw);
        }
        return String.join(",", merged);
    }

    private static void addNormalizedHosts(Set<String> merged, String raw) {
        String normalized = BrowserSettings.normalizeAllowHosts(raw);
        if (normalized.isEmpty()) return;
        for (String host : normalized.split(",")) {
            if (!host.isEmpty()) merged.add(host);
        }
    }

    /** 记下浏览器真正用上的那份配置，供下次判断是否需要重启。 */
    private void applySnapshot(String endpoint, boolean persistent, String allow, String mode, String trusted) {
        this.appliedCdpEndpoint = endpoint;
        this.appliedPersistentProfile = persistent;
        this.appliedCdpAllowHosts = allow;
        this.appliedEngineMode = mode;
        this.appliedTrustedDomains = trusted;
    }

    private String currentTrustedDomains() {
        return domainTrust == null ? "" : String.join(",", domainTrust.trustedDomains());
    }

    /** 启动时读到无效地址先忽略，用户仍能进设置页改正。 */
    private static String safeNormalizeCdpEndpoint(String raw) {
        if (raw == null || raw.isBlank()) {
            return "";
        }
        try {
            return BrowserSettings.normalizeCdpEndpoint(raw);
        } catch (IllegalArgumentException e) {
            log.warn("忽略无效的外部 CDP 端点配置（{}）：{}", raw, e.getMessage());
            return "";
        }
    }

    @Getter
    static class SettingsSnapshot {

        private final String effectiveEndpoint; // 本次实际生效的外部 CDP 端点（非 cdp 模式为空）
        private final boolean persistentProfile; // 是否开启内置持久化档案
        private final String allowHosts; // 已归一化的补充放行主机清单
        private final String nextMode; // 目标引擎模式
        private final String previousMode; // 切换前的引擎模式
        private final String trustedDomains; // 拼接后的信任域名快照
        private final boolean changed; // 相对上次已应用配置是否存在实质变化

        SettingsSnapshot(String effectiveEndpoint, boolean persistentProfile, String allowHosts, String nextMode,
            String previousMode, String trustedDomains, boolean changed) {
            this.effectiveEndpoint = effectiveEndpoint;
            this.persistentProfile = persistentProfile;
            this.allowHosts = allowHosts;
            this.nextMode = nextMode;
            this.previousMode = previousMode;
            this.trustedDomains = trustedDomains;
            this.changed = changed;
        }
    }
}
