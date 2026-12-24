package com.pilot.server.permission;

import java.util.Locale;
import java.util.concurrent.atomic.AtomicReference;

import org.springframework.stereotype.Component;

import com.pilot.core.exec.OsSandbox;
import com.pilot.core.exec.SandboxMode;
import com.pilot.core.permission.PermissionMode;
import com.pilot.kit.util.Checks;
import com.pilot.server.config.AgentProperties;
import com.pilot.server.store.SettingsStore;

import lombok.extern.slf4j.Slf4j;

/**
 * 全局生效的权限档位与命令沙箱模式；优先级为「库中用户选择 > 配置文件默认值」，在线切换后立即生效并落盘。
 */
@Component
@Slf4j
public class PermissionSettings {

    private static final String KEY = "agent.permission-mode"; // 权限档位持久化键
    private static final String SANDBOX_KEY = "permission.sandbox-enabled"; // 兼容旧版的布尔沙箱开关键
    private static final String SANDBOX_MODE_KEY = "permission.sandbox-mode"; // 命令沙箱模式持久化键

    private final SettingsStore store; // 键值配置存储
    private final AtomicReference<PermissionMode> mode; // 当前生效权限档位
    private final AtomicReference<SandboxMode> sandboxMode; // 当前生效命令沙箱模式
    private final AtomicReference<PermissionMode> lastReported = new AtomicReference<>(); // 上次打印日志的档位

    /** 服务启动时恢复上次权限选择，命令沙箱也要跟着当前开关变化。 */
    public PermissionSettings(AgentProperties properties, SettingsStore store) {
        Checks.isNotNull(properties, "properties 不能为空");
        this.store = Checks.isNotNull(store, "store 不能为空");
        this.mode = new AtomicReference<>(restore(properties.permissionMode()));
        this.sandboxMode = new AtomicReference<>(restoreSandboxMode());
        OsSandbox.setModeSupplier(this::sandboxMode);
        OsSandbox.setEnabledSupplier(this::sandboxEnabled);
    }

    public PermissionMode mode() {
        PermissionMode current = mode.get();
        PermissionMode effective = current == null ? PermissionMode.AUTO : current;
        // 仅在档位变化时提示一次，避免热路径刷屏
        if (effective == lastReported.getAndSet(effective)) return effective;
        log.info("权限档位生效值: {}", effective);
        if (effective == PermissionMode.READ_ONLY) {
            log.warn("READ_ONLY 下写入与命令都会被拒绝，实现类任务无法完成；请在界面切换到「完全放行」。");
        }
        return effective;
    }

    /** 保存并立即生效；返回切换前的档位。 */
    public PermissionMode update(PermissionMode next) {
        Checks.isNotNull(next, "权限档位不能为空");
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
        Checks.isNotNull(next, "沙箱模式不能为空");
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

    /** 先读新版沙箱档位，没有记录再兼容旧开关和本机能力。 */
    private SandboxMode restoreSandboxMode() {
        String saved = store.find(SANDBOX_MODE_KEY).orElse(null);
        if (saved != null && !saved.isBlank()) {
            SandboxMode parsed = SandboxMode.parse(saved, SandboxMode.WORKSPACE_WRITE);
            log.info("命令沙箱模式使用库中保存的值: {}", parsed);
            return parsed;
        }
        // 兼容旧版布尔开关：true 视为工作区可写，false 视为完全访问
        String legacy = store.find(SANDBOX_KEY).orElse(null);
        if (legacy != null && !legacy.isBlank()) {
            return Boolean.parseBoolean(legacy.strip()) ? SandboxMode.WORKSPACE_WRITE : SandboxMode.DANGER_FULL_ACCESS;
        }
        // 未显式配置时，平台支持沙箱则默认工作区可写，否则显式回退完全访问
        return OsSandbox.sandboxAvailable() ? SandboxMode.WORKSPACE_WRITE : SandboxMode.DANGER_FULL_ACCESS;
    }

    /** 用户保存过的权限档位优先，首次使用时按默认配置。 */
    private PermissionMode restore(PermissionMode fallback) {
        return store.find(KEY).map(saved -> parse(saved, fallback)).orElseGet(() -> {
            log.info("权限档位使用配置文件默认值: {}", fallback);
            return fallback;
        });
    }

    /** 升级后遇到无法识别的旧档位，记录原因并改用配置里的默认值。 */
    private static PermissionMode parse(String saved, PermissionMode fallback) {
        try {
            PermissionMode restored = PermissionMode.valueOf(saved.strip().toUpperCase(Locale.ROOT));
            log.info("权限档位使用库中保存的值: {}", restored);
            return restored;
        } catch (IllegalArgumentException e) {
            log.warn("库中的权限档位无法识别（{}），回退到配置文件默认值 {}", saved, fallback);
            return fallback;
        }
    }
}
