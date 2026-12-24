package com.pilot.server.config;

import java.time.Duration;
import java.util.Objects;

import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;

import org.springframework.stereotype.Component;

import com.pilot.core.util.PilotTemp;
import com.pilot.kit.util.Checks;
import com.pilot.server.store.PilotDataDir;

import lombok.extern.slf4j.Slf4j;

/**
 * 将临时根目录收敛到数据目录下的 tmp/ 并清理过期残留；显式配置 pilot.temp.dir 或 PILOT_TEMP_DIR 时不覆盖。
 */
@Slf4j
@Component
public class TempInitializer {

    static final String DATA_DIR_PROPERTY = "pilot.data.dir"; // 数据目录系统属性键
    private static final Duration RETENTION = Duration.ofDays(7); // 临时目录默认保留周期（7 天）

    private final PilotDataDir dataDir; // 服务端持久化数据目录
    private String previousDataDir; // 初始化前原有的数据目录系统属性值
    private String appliedDataDir; // 本实例写入的数据目录系统属性值
    private String previousTempDir; // 初始化前原有的临时目录系统属性值
    private String appliedTempDir; // 本实例写入的临时目录系统属性值

    public TempInitializer(PilotDataDir dataDir) {
        this.dataDir = Checks.isNotNull(dataDir, "dataDir 不能为空");
    }

    /** 没指定临时目录时，统一写到 Pilot 数据目录下，启动时顺手清掉过期内容。 */
    @PostConstruct
    void prepare() {
        // 将 Spring 解析的数据目录同步到系统属性，供 core 路径解析保持一致
        previousDataDir = System.getProperty(DATA_DIR_PROPERTY);
        appliedDataDir = dataDir.root().toString();
        System.setProperty(DATA_DIR_PROPERTY, appliedDataDir);

        boolean configured = !System.getProperty(PilotTemp.PROPERTY, "").isBlank()
            || (System.getenv(PilotTemp.ENV) != null && !System.getenv(PilotTemp.ENV).isBlank());
        if (!configured) {
            previousTempDir = System.getProperty(PilotTemp.PROPERTY);
            appliedTempDir = dataDir.file("tmp").toString();
            System.setProperty(PilotTemp.PROPERTY, appliedTempDir);
        }

        int removed = PilotTemp.cleanupOlderThan(RETENTION);
        if (removed > 0) {
            log.info("清理了 {} 个过期的临时目录（保留 {} 天）", removed, RETENTION.toDays());
        }
    }

    @PreDestroy
    void restore() {
        restoreProperty(DATA_DIR_PROPERTY, appliedDataDir, previousDataDir);
        restoreProperty(PilotTemp.PROPERTY, appliedTempDir, previousTempDir);
    }

    /** 只撤回自己设过且还没被别人改掉的值，避免把后来的设置覆盖掉。 */
    private static void restoreProperty(String key, String applied, String previous) {
        if (applied == null || !Objects.equals(System.getProperty(key), applied)) {
            return;
        }
        if (previous == null) {
            System.clearProperty(key);
        } else {
            System.setProperty(key, previous);
        }
    }
}
