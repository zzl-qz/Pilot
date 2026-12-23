package com.pilot.server.mobile.connection;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Path;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.pilot.core.runtime.bootstrap.SourceEnvironment;
import com.pilot.server.security.SecurityProperties;
import com.pilot.server.store.PilotDataDir;

/**
 * 覆盖拆分后的 {@link MobileBridgeLauncher} 与 {@link MobileEnvironment} 独立生命周期，不依赖 Windows JDK HttpClient 回环初始化。
 */
class MobileBridgeLauncherTest {

    @TempDir
    Path directory;

    @Test
    void validatesAdminUriAndSupportedPlatforms() {
        String key = "a".repeat(43);
        assertEquals(4321, MobileBridgeLauncher.validateAdmin("http://127.0.0.1:4321/#" + key).getPort());
        for (String invalid : new String[] {"https://127.0.0.1:4321/#" + key, "http://localhost:4321/#" + key,
            "http://user@127.0.0.1:4321/#" + key, "http://127.0.0.1:4321/?x=1#" + key,
            "http://127.0.0.1:4321/api#" + key, "http://127.0.0.1:4321/#short"}) {
            assertThrows(IllegalArgumentException.class, () -> MobileBridgeLauncher.validateAdmin(invalid));
        }

        MobileBridgeLauncher.requirePlatform("Mac OS X", "aarch64");
        MobileBridgeLauncher.requirePlatform("Windows 11", "amd64");
        MobileBridgeLauncher.requirePlatform("Linux", "x86_64");
        MobileBridgeLauncher.requirePlatform("Linux", "aarch64");
        assertThrows(IllegalStateException.class, () -> MobileBridgeLauncher.requirePlatform("Mac OS X", "x86_64"));
        assertThrows(IllegalStateException.class, () -> MobileBridgeLauncher.requirePlatform("Windows 11", "aarch64"));
    }

    @Test
    void rejectsMissingLibrariesAndDirectModeWithRelay() {
        SecurityProperties security = new SecurityProperties(null, null, null, null, null);
        MobileBridgeLauncher missing =
            new MobileBridgeLauncher(directory.resolve("mobile"), directory.resolve("missing").toString(), "", security);
        IllegalStateException missingError =
            assertThrows(IllegalStateException.class, () -> missing.launch(9999, "auto", null));
        assertTrue(missingError.getMessage().contains("pilot.mobile.libraries"));

        MobileBridgeLauncher conflict =
            new MobileBridgeLauncher(directory.resolve("mobile"), directory.toString(), "https://relay.example", security);
        IllegalStateException conflictError =
            assertThrows(IllegalStateException.class, () -> conflict.launch(9999, "direct", null));
        assertTrue(conflictError.getMessage().contains("direct"));
    }

    @Test
    void classifiesMissingClasspathFromRealChildProcess() {
        SecurityProperties security = new SecurityProperties(null, null, null, null, null);
        MobileBridgeLauncher launcher =
            new MobileBridgeLauncher(directory.resolve("mobile"), directory.toString(), "", security);
        IllegalStateException error =
            assertThrows(IllegalStateException.class, () -> launcher.launch(9999, "auto", null));
        assertTrue(error.getMessage().contains("缺少依赖"), error.getMessage());
        assertTrue(error.getMessage().contains("node scripts/mobile.mjs build"));
    }

    @Test
    void mobileEnvironmentTransitionsFromUncheckedToReadyAndFailedSafely() throws Exception {
        CountDownLatch entered = new CountDownLatch(1);
        MobileEnvironment readyEnv = new MobileEnvironment(new PilotDataDir(directory.toString()), true, "",
            (root, cache, libraries, progress) -> {
                entered.countDown();
                progress.accept("正在校验组件");
                return new SourceEnvironment.Mobile(directory, directory, true, "已就绪");
            });
        try {
            assertEquals("unchecked", readyEnv.status().state());
            readyEnv.ensureChecked();
            assertTrue(entered.await(2, TimeUnit.SECONDS));
            awaitState(readyEnv, "ready");
            assertTrue(readyEnv.status().ready());
            assertEquals(directory, readyEnv.prepared().libraries());
        } finally {
            readyEnv.close();
        }

        MobileEnvironment failedEnv = new MobileEnvironment(new PilotDataDir(directory.toString()), true, "",
            (root, cache, libraries, progress) -> {
                throw new IOException("https://user:top-secret@proxy.invalid/archive");
            });
        try {
            failedEnv.repair();
            awaitState(failedEnv, "failed");
            assertFalse(failedEnv.status().ready());
            assertFalse(failedEnv.status().message().contains("top-secret"));
        } finally {
            failedEnv.close();
        }
    }

    private static void awaitState(MobileEnvironment environment, String expected) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
        while (!expected.equals(environment.status().state()) && System.nanoTime() < deadline) {
            Thread.sleep(10);
        }
        assertEquals(expected, environment.status().state());
    }
}
