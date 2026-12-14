package com.pilot.server.config;

import java.time.Duration;
import java.util.Objects;

import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;

import org.springframework.stereotype.Component;

import com.pilot.core.util.PilotTemp;
import com.pilot.server.store.PilotDataDir;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

/**
 * 把临时根目录钉在数据目录下的 {@code tmp/}，并清掉 7 天前的沙箱/冒烟残留。
 *
 * <p>这样只要 {@code pilot.data.dir} / {@code PILOT_DATA_DIR} 指到别的盘，沙箱私有临时目录、LSP 数据
 * 就不会再散落到系统临时目录（Windows 上通常在 C 盘）。显式配了 {@code pilot.temp.dir} /
 * {@code PILOT_TEMP_DIR} 时不覆盖。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class TempInitializer {
    static final String DATA_DIR_PROPERTY = "pilot.data.dir";
    private static final Duration RETENTION = Duration.ofDays(7);

    private final PilotDataDir dataDir;

    private String previousDataDir;
    private String appliedDataDir;
    private String previousTempDir;
    private String appliedTempDir;

    @PostConstruct
    void prepare() {
        // 让 core 里的路径解析和 Spring 解析出来的数据目录保持一致（application.yaml 里的默认值不进系统属性）。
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
