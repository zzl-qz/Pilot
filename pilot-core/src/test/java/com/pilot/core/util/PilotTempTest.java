package com.pilot.core.util;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Duration;
import java.time.Instant;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class PilotTempTest {
    @TempDir
    Path workspace;

    @Test
    void rootFollowsTheDataDirectoryAndHonorsTheOverride() throws Exception {
        String data = System.getProperty("pilot.data.dir");
        String temp = System.getProperty(PilotTemp.PROPERTY);
        try {
            System.clearProperty(PilotTemp.PROPERTY);
            System.setProperty("pilot.data.dir", workspace.resolve("data").toString());

            assertEquals(workspace.resolve("data/tmp").toAbsolutePath().normalize(), PilotTemp.root());
            assertTrue(Files.isDirectory(PilotTemp.root()));

            Path custom = workspace.resolve("custom-temp");
            System.setProperty(PilotTemp.PROPERTY, custom.toString());

            assertEquals(custom.toAbsolutePath().normalize(), PilotTemp.root());
            assertTrue(Files.isDirectory(custom));
        } finally {
            restore("pilot.data.dir", data);
            restore(PilotTemp.PROPERTY, temp);
        }
    }

    @Test
    void directoryStaysInsideTheTempRoot() {
        String temp = System.getProperty(PilotTemp.PROPERTY);
        try {
            System.setProperty(PilotTemp.PROPERTY, workspace.resolve("tmp").toString());

            assertTrue(PilotTemp.directory("sandbox-1").startsWith(PilotTemp.root()));
            assertThrows(IllegalArgumentException.class, () -> PilotTemp.directory("../escape"));
        } finally {
            restore(PilotTemp.PROPERTY, temp);
        }
    }

    @Test
    void cleanupRemovesOnlyExpiredSandboxAndSmokeDirectories() throws Exception {
        String temp = System.getProperty(PilotTemp.PROPERTY);
        try {
            Path root = Files.createDirectories(workspace.resolve("tmp"));
            System.setProperty(PilotTemp.PROPERTY, root.toString());
            Path expiredSandbox = Files.createDirectory(root.resolve("sandbox-old"));
            Path expiredSmoke = Files.createDirectory(root.resolve("smoke-old"));
            Path freshSandbox = Files.createDirectory(root.resolve("sandbox-new"));
            Path otherExpired = Files.createDirectory(root.resolve("jdtls"));
            FileTime old = FileTime.from(Instant.now().minus(Duration.ofDays(30)));
            Files.setLastModifiedTime(expiredSandbox, old);
            Files.setLastModifiedTime(expiredSmoke, old);
            Files.setLastModifiedTime(otherExpired, old);

            int removed = PilotTemp.cleanupOlderThan(Duration.ofDays(7));

            assertEquals(2, removed);
            assertFalse(Files.exists(expiredSandbox));
            assertFalse(Files.exists(expiredSmoke));
            assertTrue(Files.exists(freshSandbox));
            assertTrue(Files.exists(otherExpired), "前缀不匹配的目录不能被清理");
        } finally {
            restore(PilotTemp.PROPERTY, temp);
        }
    }

    private static void restore(String key, String previous) {
        if (previous == null) {
            System.clearProperty(key);
        } else {
            System.setProperty(key, previous);
        }
    }
}
