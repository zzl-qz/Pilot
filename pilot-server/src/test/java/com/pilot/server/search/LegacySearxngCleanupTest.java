package com.pilot.server.search;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.URISyntaxException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Set;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class LegacySearxngCleanupTest {
    @TempDir
    Path tempDir;

    @Test
    void matchesOnlyCommandsFromManagedSearxngSource() {
        Path source = tempDir.resolve("managed").resolve("src");
        Path otherSource = tempDir.resolve("other-src");

        assertTrue(LegacySearxngCleanup.matchesCommand(
            "python.exe \"" + source.resolve(".venv").resolve("Scripts").resolve("searxng-run.exe") + "\"", source));
        assertTrue(LegacySearxngCleanup
            .matchesCommand("python -m searx.webapp --settings " + source.resolve("settings.yml"), source));
        assertFalse(LegacySearxngCleanup.matchesCommand("python.exe \"" + otherSource.resolve("searxng-run.exe") + "\"",
            source));
        assertFalse(
            LegacySearxngCleanup.matchesCommand("python.exe \"" + source.resolve("unrelated.py") + "\"", source));
        assertFalse(LegacySearxngCleanup.matchesCommand(
            "python.exe \"" + tempDir.resolve("managed").resolve("src-backup").resolve("searxng-run.exe") + "\"",
            source));
    }

    @Test
    void stopsManagedLegacyProcessButLeavesOtherSearxngProcessAlive() throws Exception {
        Path managedRoot = tempDir.resolve("managed");
        Path managedSource = managedRoot.resolve("src");
        Path otherSource = tempDir.resolve("other-src");
        Files.createDirectories(managedSource);
        Files.createDirectories(otherSource);
        Files.writeString(managedRoot.resolve("searxng.pid"), "1234:8888");
        Process managed = launchDormantProcess(managedSource);
        Process other = launchDormantProcess(otherSource);
        try {
            assertTrue(managed.isAlive());
            assertTrue(other.isAlive());
            var cleanup = new LegacySearxngCleanup(Set.of(managedRoot), Set.of(managedSource));

            boolean cleaned =
                cleanup.terminateIfPresent(new InetSocketAddress(InetAddress.getLoopbackAddress(), allocateFreePort()));

            assertTrue(cleaned);
            assertTrue(managed.waitFor(5, TimeUnit.SECONDS), "旧版 Pilot 托管进程应被结束");
            assertTrue(other.isAlive(), "其他 SearXNG 进程不应被误杀");
            assertFalse(Files.exists(managedRoot.resolve("searxng.pid")));
        } finally {
            managed.destroyForcibly();
            other.destroyForcibly();
        }
    }

    private static Process launchDormantProcess(Path source) throws IOException, URISyntaxException {
        Path java = Path.of(System.getProperty("java.home"), "bin",
            System.getProperty("os.name", "").toLowerCase().contains("win") ? "java.exe" : "java");
        String classpath =
            Path.of(LegacySearchDormantProcess.class.getProtectionDomain().getCodeSource().getLocation().toURI())
                .toString();
        return new ProcessBuilder(java.toString(), "-cp", classpath, LegacySearchDormantProcess.class.getName(),
            source.toString(), "searxng-run").redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD)
            .start();
    }

    private static int allocateFreePort() throws IOException {
        try (ServerSocket socket = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            return socket.getLocalPort();
        }
    }
}
