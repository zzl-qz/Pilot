package com.pilot.server.permission;

import java.util.Objects;
import java.util.concurrent.atomic.AtomicReference;

import org.springframework.stereotype.Component;

import com.pilot.core.exec.OsSandbox;
import com.pilot.core.exec.SandboxMode;
import com.pilot.core.permission.PermissionMode;
import com.pilot.server.config.AgentProperties;
import com.pilot.server.store.SettingsStore;

import lombok.extern.slf4j.Slf4j;

/**
 * 当前生效的权限档位。默认与 Codex / OpenCode 一致：完全放行（{@code AUTO}）。
 *
 * <p>优先级：库中保存的用户选择 &gt; 配置文件 {@code pilot.agent.permission-mode}。
 * 通过 {@code PUT /api/settings/permission-mode} 切换后立即生效并落盘，重启后仍然保留；
 * 想回到配置文件的值，删除 {@code settings} 表里的 {@code agent.permission-mode} 行即可。
 */
@Component
@Slf4j
public class PermissionSettings {
    private static final String KEY = "agent.permission-mode";
    private static final String SANDBOX_KEY = "permission.sandbox-enabled";
    private static final String SANDBOX_MODE_KEY = "permission.sandbox-mode";

    private final SettingsStore store;
    private final AtomicReference<PermissionMode> mode;
    private final AtomicReference<SandboxMode> sandboxMode;
    private final AtomicReference<PermissionMode> lastReported = new AtomicReference<>();

    public PermissionSettings(AgentProperties properties, SettingsStore store) {
        this.store = store;
        this.mode = new AtomicReference<>(restore(properties.permissionMode()));
        this.sandboxMode = new AtomicReference<>(restoreSandboxMode());
        OsSandbox.setModeSupplier(this::sandboxMode);
        OsSandbox.setEnabledSupplier(() -> sandboxMode.get().sandboxed());
    }

    public PermissionMode mode() {
        PermissionMode current = mode.get();
        PermissionMode effective = current == null ? PermissionMode.AUTO : current;
        // 只读档位下每次写入与命令都会被拒绝，任务几乎不可能做完；档位变化时提示一次即可。
        if (effective != lastReported.getAndSet(effective)) {
            log.info("权限档位生效值: {}", effective);
            if (effective == PermissionMode.READ_ONLY) {
                log.warn("READ_ONLY 下写入与命令都会被拒绝，实现类任务无法完成；请在界面切换到「完全放行」。");
            }
        }
        return effective;
    }

    /** 保存并立即生效；返回切换前的档位。 */
    public PermissionMode update(PermissionMode next) {
        Objects.requireNonNull(next, "mode must not be null");
        store.save(KEY, next.name());
        return mode.getAndSet(next);
    }

    /** 命令沙箱模式：只读 / 工作区可写 / 完全访问。 */
    public SandboxMode sandboxMode() {
        SandboxMode current = sandboxMode.get();
        return current == null ? SandboxMode.WORKSPACE_WRITE : current;
    }

    /** 兼容旧调用方：只有「完全访问」算未启用沙箱。 */
    public boolean sandboxEnabled() {
        return sandboxMode().sandboxed();
    }

    /** 保存沙箱模式并立即生效；返回切换前的模式。 */
    public SandboxMode updateSandboxMode(SandboxMode next) {
        Objects.requireNonNull(next, "sandbox mode must not be null");
        store.save(SANDBOX_MODE_KEY, next.name());
        store.save(SANDBOX_KEY, Boolean.toString(next.sandboxed()));
        return sandboxMode.getAndSet(next);
    }

    /** 兼容旧接口：true 映射到工作区可写，false 映射到完全访问。 */
    public boolean updateSandboxEnabled(boolean enabled) {
        boolean previous = sandboxEnabled();
        updateSandboxMode(enabled ? SandboxMode.WORKSPACE_WRITE : SandboxMode.DANGER_FULL_ACCESS);
        return previous;
    }

    private SandboxMode restoreSandboxMode() {
        String saved = store.find(SANDBOX_MODE_KEY).orElse(null);
        if (saved != null && !saved.isBlank()) {
            SandboxMode parsed = SandboxMode.parse(saved, SandboxMode.WORKSPACE_WRITE);
            log.info("命令沙箱模式使用库中保存的值: {}", parsed);
            return parsed;
        }
        // 旧版本只存布尔：true 视为工作区可写，false 视为完全访问。
        String legacy = store.find(SANDBOX_KEY).orElse(null);
        if (legacy != null && !legacy.isBlank()) {
            return Boolean.parseBoolean(legacy.strip()) ? SandboxMode.WORKSPACE_WRITE : SandboxMode.DANGER_FULL_ACCESS;
        }
        // 没选过：平台能建立沙箱就默认工作区可写；建立不了则显式完全访问（有标签，不静默）。
        return OsSandbox.sandboxAvailable() ? SandboxMode.WORKSPACE_WRITE : SandboxMode.DANGER_FULL_ACCESS;
    }

    private PermissionMode restore(PermissionMode fallback) {
        return store.find(KEY).map(saved -> parse(saved, fallback)).orElseGet(() -> {
            log.info("权限档位使用配置文件默认值: {}", fallback);
            return fallback;
        });
    }

    private static PermissionMode parse(String saved, PermissionMode fallback) {
        try {
            PermissionMode restored = PermissionMode.valueOf(saved.strip().toUpperCase());
            log.info("权限档位使用库中保存的值: {}", restored);
            return restored;
        } catch (IllegalArgumentException e) {
            log.warn("库中的权限档位无法识别（{}），回退到配置文件默认值 {}", saved, fallback);
            return fallback;
        }
    }
}
