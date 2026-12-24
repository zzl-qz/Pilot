package com.pilot.server.settings;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import com.pilot.core.util.FileTrees;
import com.pilot.kit.util.Checks;
import com.pilot.server.store.PilotDataDir;

import tools.jackson.databind.ObjectMapper;

import lombok.extern.slf4j.Slf4j;

/**
 * 无人值守与看门狗运行时设置存储：原子落盘至 {@code <dataDir>/autonomy-settings.json}。
 *
 * <p>磁盘尚未落盘时自动继承 Spring 配置默认值（默认 {@code autoResumeGoals=true}，并受崩溃环熔断保护）；
 * 所有数值参数在读写两端均执行硬钳制，避免非法配置导致巡检死循环或失控停滞阈值。
 */
@Component
@Slf4j
public class AutonomySettingsStore {

    public static final long MIN_WATCHDOG_INTERVAL_MS = 5_000L;
    public static final long MAX_WATCHDOG_INTERVAL_MS = 300_000L;
    public static final long DEFAULT_WATCHDOG_INTERVAL_MS = 15_000L;

    public static final long MIN_STALL_TIMEOUT_SECONDS = 30L;
    public static final long MAX_STALL_TIMEOUT_SECONDS = 3_600L;
    public static final long DEFAULT_STALL_TIMEOUT_SECONDS = 180L;

    private static final String FILE_NAME = "autonomy-settings.json"; // 持久化配置文件名

    /** 与前端 {@code AutonomySettings} 精确对齐的 5 字段快照。 */
    public record AutonomySettings(boolean autoResumeGoals, boolean autoWakeMaster, boolean watchdogEnabled,
        long watchdogIntervalMs, long stallTimeoutSeconds) {

        public AutonomySettings {
            watchdogIntervalMs = clampWatchdogIntervalMs(watchdogIntervalMs);
            stallTimeoutSeconds = clampStallTimeoutSeconds(stallTimeoutSeconds);
        }
    }

    /** 支持全量或局部更新的写入请求；空字段保留当前生效值。 */
    public record AutonomySettingsUpdate(Boolean autoResumeGoals, Boolean autoWakeMaster, Boolean watchdogEnabled,
        Long watchdogIntervalMs, Long stallTimeoutSeconds) {
    }

    private final PilotDataDir dataDir; // 数据根目录
    private final ObjectMapper mapper; // JSON 序列化器
    private final AutonomySettings defaults; // 启动配置默认值
    private volatile AutonomySettings cached; // 内存缓存的当前生效设置

    @Autowired
    public AutonomySettingsStore(PilotDataDir dataDir, ObjectMapper mapper,
        @Value("${pilot.recovery.auto-resume-goals:true}") boolean defaultAutoResumeGoals,
        @Value("${pilot.coordination.auto-wake-master:true}") boolean defaultAutoWakeMaster,
        @Value("${pilot.coordination.watchdog-enabled:true}") boolean defaultWatchdogEnabled,
        @Value("${pilot.coordination.watchdog-ms:15000}") long defaultWatchdogIntervalMs,
        @Value("${pilot.coordination.stall-timeout-seconds:180}") long defaultStallTimeoutSeconds) {
        this.dataDir = Checks.isNotNull(dataDir, "PilotDataDir 不能为空");
        this.mapper = Checks.isNotNull(mapper, "ObjectMapper 不能为空");
        this.defaults = new AutonomySettings(defaultAutoResumeGoals, defaultAutoWakeMaster, defaultWatchdogEnabled,
            defaultWatchdogIntervalMs, defaultStallTimeoutSeconds);
    }

    /** 便于测试直接构造，默认 {@code autoResumeGoals=true}。 */
    public AutonomySettingsStore(PilotDataDir dataDir, ObjectMapper mapper) {
        this(dataDir, mapper, true, true, true, DEFAULT_WATCHDOG_INTERVAL_MS, DEFAULT_STALL_TIMEOUT_SECONDS);
    }

    /** 读取当前生效设置；若磁盘尚未落盘则返回 Spring 默认值。 */
    public AutonomySettings read() {
        AutonomySettings current = cached;
        if (current != null) {
            return current;
        }
        synchronized (this) {
            if (cached == null) {
                cached = loadFromDiskOrDefault();
            }
            return cached;
        }
    }

    /** 校验、硬钳制并原子持久化更新后的无人值守与看门狗设置，立即对运行时生效。 */
    public synchronized AutonomySettings update(AutonomySettingsUpdate request) {
        Checks.isNotNull(request, "请求体不能为空");
        AutonomySettings current = read();
        AutonomySettings next = new AutonomySettings(
            request.autoResumeGoals() != null ? request.autoResumeGoals() : current.autoResumeGoals(),
            request.autoWakeMaster() != null ? request.autoWakeMaster() : current.autoWakeMaster(),
            request.watchdogEnabled() != null ? request.watchdogEnabled() : current.watchdogEnabled(),
            request.watchdogIntervalMs() != null ? request.watchdogIntervalMs() : current.watchdogIntervalMs(),
            request.stallTimeoutSeconds() != null ? request.stallTimeoutSeconds() : current.stallTimeoutSeconds());
        persist(next);
        cached = next;
        return next;
    }

    public Path settingsFile() {
        return dataDir.file(FILE_NAME);
    }

    public static long clampWatchdogIntervalMs(long raw) {
        return Math.clamp(raw, MIN_WATCHDOG_INTERVAL_MS, MAX_WATCHDOG_INTERVAL_MS);
    }

    public static long clampStallTimeoutSeconds(long raw) {
        return Math.clamp(raw, MIN_STALL_TIMEOUT_SECONDS, MAX_STALL_TIMEOUT_SECONDS);
    }

    /** 兼容只保存了部分开关的旧配置，文件无法读取时用整套默认值。 */
    private AutonomySettings loadFromDiskOrDefault() {
        Path file = settingsFile();
        if (!Files.isRegularFile(file)) {
            return defaults;
        }
        try {
            String raw = Files.readString(file, StandardCharsets.UTF_8);
            AutonomySettingsUpdate persisted = mapper.readValue(raw, AutonomySettingsUpdate.class);
            if (persisted == null) {
                return defaults;
            }
            // 逐项判断有没有保存，用户明确选的 false 也要保留。
            return new AutonomySettings(
                persisted.autoResumeGoals() != null ? persisted.autoResumeGoals() : defaults.autoResumeGoals(),
                persisted.autoWakeMaster() != null ? persisted.autoWakeMaster() : defaults.autoWakeMaster(),
                persisted.watchdogEnabled() != null ? persisted.watchdogEnabled() : defaults.watchdogEnabled(),
                persisted.watchdogIntervalMs() != null ? persisted.watchdogIntervalMs() : defaults.watchdogIntervalMs(),
                persisted.stallTimeoutSeconds() != null ? persisted.stallTimeoutSeconds()
                    : defaults.stallTimeoutSeconds());
        } catch (IOException | RuntimeException e) {
            log.warn("读取无人值守设置文件 {} 失败，已安全回退默认值：{}", file.getFileName(), e.getMessage());
            return defaults;
        }
    }

    /** 整份设置一次替换，写入失败让调用方知道这次没有保存成功。 */
    private void persist(AutonomySettings settings) {
        Path file = settingsFile();
        try {
            String json = mapper.writerWithDefaultPrettyPrinter().writeValueAsString(settings) + "\n";
            FileTrees.writeAtomic(file, json);
        } catch (IOException e) {
            throw new UncheckedIOException("保存无人值守设置失败：" + file.getFileName(), e);
        }
    }
}
