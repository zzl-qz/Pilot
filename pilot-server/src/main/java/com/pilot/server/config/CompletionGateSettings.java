package com.pilot.server.config;

import java.util.concurrent.atomic.AtomicBoolean;

import org.springframework.stereotype.Component;

import com.pilot.core.lint.LintGate;
import com.pilot.server.store.SettingsStore;

import lombok.extern.slf4j.Slf4j;

/**
 * 当前生效的严格收尾门禁开关。默认关闭（普通对话直接交付，不撤回流式草稿）。
 *
 * <p>优先级：库中保存的用户开关 &gt; 配置文件 {@code pilot.agent.completion-checks}（默认 {@code false}）。
 * 通过 {@code PUT /api/settings/completion-checks} 切换后立即生效并落盘，重启后仍然保留；
 * Goal 模式独立核验与用户显式配置的 Stop 钩子始终生效，不受此开关关闭影响。
 */
@Component
@Slf4j
public class CompletionGateSettings {
    static final String KEY = "agent.completion-checks";

    private final AgentProperties properties;
    private final SettingsStore store;
    private final AtomicBoolean enabled;

    public CompletionGateSettings(AgentProperties properties, SettingsStore store) {
        this.properties = properties;
        this.store = store;
        this.enabled = new AtomicBoolean(restore(properties.completionChecksEnabled()));
    }

    public boolean enabled() {
        return enabled.get();
    }

    /** 保存并立即生效；返回切换前的状态。 */
    public boolean update(boolean next) {
        store.save(KEY, Boolean.toString(next));
        boolean previous = enabled.getAndSet(next);
        if (previous != next) {
            log.info("严格收尾门禁开关已切换: {} -> {}", previous, next);
        }
        return previous;
    }

    /** 是否启用仓库收尾规范检查：开启严格收尾门禁或显式配置 lint-gate-enabled=true 时启用。 */
    public boolean lintGateEnabled() {
        return enabled() || properties.lintGateEnabledValue();
    }

    /** 按当前生效开关构造规范检查门禁；关闭时返回 {@link LintGate#disabled()}。 */
    public LintGate effectiveLintGate() {
        return properties.lintGate(lintGateEnabled());
    }

    private boolean restore(boolean fallback) {
        return store.find(KEY).map(saved -> parse(saved, fallback)).orElseGet(() -> {
            log.info("严格收尾门禁使用配置文件默认值: {}", fallback);
            return fallback;
        });
    }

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
