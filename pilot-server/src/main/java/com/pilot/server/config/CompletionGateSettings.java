package com.pilot.server.config;

import java.util.concurrent.atomic.AtomicBoolean;

import org.springframework.stereotype.Component;

import com.pilot.core.lint.LintGate;
import com.pilot.kit.util.Checks;
import com.pilot.server.store.SettingsStore;

import lombok.extern.slf4j.Slf4j;

/**
 * 当前生效的严格收尾门禁开关（默认关闭）；优先级为库中持久化设置高于配置文件默认值，
 * Goal 独立核验与显式 Stop 钩子不受此开关关闭影响。
 */
@Slf4j
@Component
public class CompletionGateSettings {

    static final String KEY = "agent.completion-checks"; // 严格收尾门禁持久化配置键

    private final AgentProperties properties; // Agent 启动配置
    private final SettingsStore store; // 持久化设置存储
    private final AtomicBoolean enabled; // 当前生效的严格收尾门禁状态

    public CompletionGateSettings(AgentProperties properties, SettingsStore store) {
        this.properties = Checks.isNotNull(properties, "properties 不能为空");
        this.store = Checks.isNotNull(store, "store 不能为空");
        this.enabled = new AtomicBoolean(restore(this.properties.completionChecksEnabled()));
    }

    /** 返回当前是否开启严格收尾门禁 */
    public boolean enabled() {
        return enabled.get();
    }

    /** 持久化并立即应用严格收尾门禁开关，返回切换前状态 */
    public boolean update(boolean next) {
        store.save(KEY, Boolean.toString(next));
        boolean previous = enabled.getAndSet(next);
        if (previous != next) {
            log.info("严格收尾门禁开关已切换: {} -> {}", previous, next);
        }
        return previous;
    }

    /** 是否启用仓库收尾规范检查（严格收尾门禁开启或显式启用 lint 门禁时为 true） */
    public boolean lintGateEnabled() {
        return enabled() || properties.lintGateEnabledValue();
    }

    /** 按当前生效开关构造规范检查门禁，关闭时返回禁用门禁 */
    public LintGate effectiveLintGate() {
        return properties.lintGate(lintGateEnabled());
    }

    private boolean restore(boolean fallback) {
        return store.find(KEY).map(saved -> parse(saved, fallback)).orElseGet(() -> {
            log.info("严格收尾门禁使用配置文件默认值: {}", fallback);
            return fallback;
        });
    }

    /** 库里只认明确的 true 和 false，写坏的值不能把开关悄悄关掉。 */
    private static boolean parse(String saved, boolean fallback) {
        String normalized = saved == null ? "" : saved.strip();
        if ("true".equalsIgnoreCase(normalized)) {
            log.info("严格收尾门禁使用库中保存的值: true");
            return true;
        }
        if ("false".equalsIgnoreCase(normalized)) {
            log.info("严格收尾门禁使用库中保存的值: false");
            return false;
        }
        log.warn("库中的严格收尾门禁开关无法识别（{}），回退到配置文件默认值 {}", saved, fallback);
        return fallback;
    }
}
