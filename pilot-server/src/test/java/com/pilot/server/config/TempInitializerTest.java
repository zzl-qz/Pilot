package com.pilot.server.config;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import java.nio.file.Path;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.pilot.core.util.PilotTemp;
import com.pilot.server.store.PilotDataDir;

/** 验证 {@link TempInitializer} 销毁时还原系统属性，且不误伤被后续上下文覆盖的新值。 */
class TempInitializerTest {

    @TempDir
    Path root;

    @Test
    void restoreClearsOrRevertsOnlyPropertiesAppliedByThisInstance() {
        String originalDataDir = System.getProperty(TempInitializer.DATA_DIR_PROPERTY);
        String originalTempDir = System.getProperty(PilotTemp.PROPERTY);
        try {
            System.clearProperty(TempInitializer.DATA_DIR_PROPERTY);
            System.clearProperty(PilotTemp.PROPERTY);

            Path first = root.resolve("first-data");
            TempInitializer initializer = new TempInitializer(new PilotDataDir(first.toString()));
            initializer.prepare();
            assertEquals(first.toAbsolutePath().normalize().toString(),
                System.getProperty(TempInitializer.DATA_DIR_PROPERTY));

            initializer.restore();
            assertNull(System.getProperty(TempInitializer.DATA_DIR_PROPERTY), "原未设置时应清空 pilot.data.dir");
            if (System.getenv(PilotTemp.ENV) == null || System.getenv(PilotTemp.ENV).isBlank()) {
                assertNull(System.getProperty(PilotTemp.PROPERTY), "原未设置时应清空 pilot.temp.dir");
            }

            // 已被后续实例覆盖的值不应被旧实例回滚破坏
            Path second = root.resolve("second-data");
            Path third = root.resolve("third-data");
            TempInitializer older = new TempInitializer(new PilotDataDir(second.toString()));
            older.prepare();
            System.setProperty(TempInitializer.DATA_DIR_PROPERTY, third.toString());
            older.restore();
            assertEquals(third.toString(), System.getProperty(TempInitializer.DATA_DIR_PROPERTY));
        } finally {
            restoreRaw(TempInitializer.DATA_DIR_PROPERTY, originalDataDir);
            restoreRaw(PilotTemp.PROPERTY, originalTempDir);
        }
    }

    private static void restoreRaw(String key, String value) {
        if (value == null) {
            System.clearProperty(key);
        } else {
            System.setProperty(key, value);
        }
    }
}
