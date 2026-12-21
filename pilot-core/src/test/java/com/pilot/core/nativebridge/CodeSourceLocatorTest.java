package com.pilot.core.nativebridge;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.Optional;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.pilot.core.util.HostOs;

/**
 * 覆盖 fat JAR {@code jar:nested:} URI 解包、严格架构匹配、dev target 探测、classpath 释放、
 * {@code findExecBinary} 缓存及 {@code PilotExecClient.probe} stderr 分离与瞬态超时重试。
 */
class CodeSourceLocatorTest {
    @TempDir
    Path tempDir;

    @Test
    void unpacksFileJarFileNestedAndJarNestedUrisAcrossUnixAndWindows() {
        assertEquals("/opt/pilot/app", CodeSourceLocator.resolveDirectoryString(
            "jar:nested:/opt/pilot/app/pilot-server.jar/!BOOT-INF/lib/pilot-core-0.0.1.jar!/", false));
        assertEquals("/opt/pilot/app", CodeSourceLocator
            .resolveDirectoryString("nested:/opt/pilot/app/pilot-server.jar/!BOOT-INF/lib/pilot-core.jar", false));
        assertEquals("/opt/pilot/app", CodeSourceLocator
            .resolveDirectoryString("jar:file:/opt/pilot/app/pilot-server.jar!/BOOT-INF/classes!/", false));
        assertEquals("/Users/alice/my app/c++",
            CodeSourceLocator.resolveDirectoryString("file:/Users/alice/my%20app/c++/pilot-server.jar", false));
        assertEquals("/Users/alice/pilot/target/classes",
            CodeSourceLocator.resolveDirectoryString("file:///Users/alice/pilot/target/classes/", false));

        // Windows 盘符修正与空格路径（含 Spring Boot 3.2+/4.x jar:nested:）
        assertEquals("C:\\Users\\John Doe\\AppData\\Local\\Pilot\\app", CodeSourceLocator.resolveDirectoryString(
            "jar:nested:/C:/Users/John%20Doe/AppData/Local/Pilot/app/pilot-server.jar/!BOOT-INF/lib/pilot-core.jar!/",
            true));
        assertEquals("D:\\Program Files\\Pilot+Dev\\app", CodeSourceLocator
            .resolveDirectoryString("file:///D:/Program%20Files/Pilot+Dev/app/pilot-server.jar", true));
        assertEquals("\\\\fileserver\\share\\Pilot\\app",
            CodeSourceLocator.resolveDirectoryString("file://fileserver/share/Pilot/app/pilot-server.jar", true));
        assertNull(CodeSourceLocator.resolveDirectoryString("https://example.com/pilot.jar", false));
        assertNull(CodeSourceLocator.resolveDirectoryString("", false));
    }

    @Test
    void platformTripleMatchesKnownArchStrictlyAndMarksUnknownUnsupported() {
        assertEquals("darwin-arm64", PilotNativeLocator.platformTriple(false, true, "aarch64"));
        assertEquals("darwin-arm64", PilotNativeLocator.platformTriple(false, true, "arm64"));
        assertEquals("linux-x64", PilotNativeLocator.platformTriple(false, false, "amd64"));
        assertEquals("linux-x64", PilotNativeLocator.platformTriple(false, false, "x86_64"));
        assertEquals("win32-x64", PilotNativeLocator.platformTriple(true, false, "x64"));

        String riscv = PilotNativeLocator.platformTriple(false, false, "riscv64");
        String ppc = PilotNativeLocator.platformTriple(false, false, "ppc64le");
        String s390 = PilotNativeLocator.platformTriple(false, false, "s390x");
        assertTrue(riscv.contains("unsupported") && !riscv.endsWith("-x64"), riscv);
        assertTrue(ppc.contains("unsupported") && !ppc.endsWith("-x64"), ppc);
        assertTrue(s390.contains("unsupported") && !s390.endsWith("-x64"), s390);
        assertFalse(PilotNativeLocator.isSupportedTriple(riscv));
        assertTrue(PilotNativeLocator.isSupportedTriple("linux-x64"));
    }

    @Test
    void devBuildDirectoryRecognizesTargetWithSiblingPomXmlAndRejectsBareTarget() throws Exception {
        Path withPom = Files.createDirectories(tempDir.resolve("pilot-server/target"));
        Files.writeString(tempDir.resolve("pilot-server/pom.xml"), "<project/>");
        assertTrue(PilotNativeLocator.isDevBuildClassesDirectory(withPom));

        Path bareTarget = Files.createDirectories(tempDir.resolve("untrusted/target"));
        assertFalse(PilotNativeLocator.isDevBuildClassesDirectory(bareTarget));
    }

    @Test
    void extractsClasspathResourceIntoContentAddressedCacheWithPosix0755() throws Exception {
        byte[] payload = "#!/bin/sh\necho ok\n".getBytes(StandardCharsets.UTF_8);
        Path cacheRoot = tempDir.resolve("native-cache");
        Optional<Path> first = PilotNativeLocator.extractFromResource(new ByteArrayInputStream(payload), "darwin-arm64",
            "pilot-exec", cacheRoot, !HostOs.isWindows());
        assertTrue(first.isPresent());
        Path extracted = first.get();
        assertTrue(extracted.getParent().getFileName().toString().startsWith("darwin-arm64-"));
        assertEquals("pilot-exec", extracted.getFileName().toString());
        if (!HostOs.isWindows() && extracted.getFileSystem().supportedFileAttributeViews().contains("posix")) {
            assertEquals("rwxr-xr-x", PosixFilePermissions.toString(Files.getPosixFilePermissions(extracted)));
        }
        // 二次释放命中同一路径且内容一致
        Optional<Path> second = PilotNativeLocator.extractFromResource(new ByteArrayInputStream(payload),
            "darwin-arm64", "pilot-exec", cacheRoot, !HostOs.isWindows());
        assertEquals(first, second);
    }

    @Test
    void findExecBinaryCachesHitAndInvalidatesWhenRemoved() throws Exception {
        Assumptions.assumeFalse(HostOs.isWindows(), "使用 POSIX 可执行桩脚本测试缓存");
        Path dir = Files.createDirectories(tempDir.resolve("bin-dir"));
        Path exec = dir.resolve(PilotNativeLocator.execBinaryFileName());
        Files.writeString(exec, "#!/bin/sh\nexit 0\n");
        Files.setPosixFilePermissions(exec, PosixFilePermissions.fromString("rwxr-xr-x"));

        Path normalizedExec = exec.toAbsolutePath().normalize();
        String prevDir = System.getProperty(PilotNativeLocator.PROP_NATIVE_DIR);
        String prevExec = System.getProperty(PilotNativeLocator.PROP_NATIVE_EXEC);
        System.setProperty(PilotNativeLocator.PROP_NATIVE_DIR, dir.toString());
        System.clearProperty(PilotNativeLocator.PROP_NATIVE_EXEC);
        PilotNativeLocator.resetForTests();
        try {
            assertEquals(Optional.of(normalizedExec), PilotNativeLocator.findExecBinary());
            assertEquals(Optional.of(normalizedExec), PilotNativeLocator.findExecBinary());
            Files.delete(exec);
            assertFalse(Optional.of(normalizedExec).equals(PilotNativeLocator.findExecBinary()),
                "删除缓存中的 pilot-exec 后必须自动失效而非返回已删路径");

            // 显式指定 PROP_NATIVE_EXEC 时删除后应立即返回空
            Files.writeString(exec, "#!/bin/sh\nexit 0\n");
            Files.setPosixFilePermissions(exec, PosixFilePermissions.fromString("rwxr-xr-x"));
            System.setProperty(PilotNativeLocator.PROP_NATIVE_EXEC, exec.toString());
            PilotNativeLocator.resetForTests();
            assertEquals(Optional.of(normalizedExec), PilotNativeLocator.findExecBinary());
            Files.delete(exec);
            assertTrue(PilotNativeLocator.findExecBinary().isEmpty());
        } finally {
            restoreProperty(PilotNativeLocator.PROP_NATIVE_DIR, prevDir);
            restoreProperty(PilotNativeLocator.PROP_NATIVE_EXEC, prevExec);
            PilotNativeLocator.resetForTests();
        }
    }

    @Test
    void pilotExecProbeSeparatesStderrAndRetriesAfterTransientTimeout() throws Exception {
        Assumptions.assumeFalse(HostOs.isWindows(), "使用 POSIX shell 模拟 stderr 告警与瞬态超时恢复");
        Path counter = tempDir.resolve("probe-count");
        Path fakeExec = tempDir.resolve("fake-pilot-exec");
        // 首次超时（sleep 3），第二次输出 stderr 告警 + 合法 JSON stdout
        Files.writeString(fakeExec,
            """
                #!/bin/sh
                if [ ! -f "%s" ]; then
                  echo 1 > "%s"
                  sleep 3
                  exit 0
                fi
                echo "dyld[123]: noisy warning on stderr" >&2
                printf '{"version":"0.9.0","os":"macos","arch":"arm64","pty_supported":true,"sandbox_backend":"seatbelt","sandbox_available":true}\\n'
                """
                .formatted(counter, counter));
        Files.setPosixFilePermissions(fakeExec, PosixFilePermissions.fromString("rwxr-xr-x"));

        String prevExec = System.getProperty(PilotNativeLocator.PROP_NATIVE_EXEC);
        System.setProperty(PilotNativeLocator.PROP_NATIVE_EXEC, fakeExec.toString());
        PilotExecClient.resetForTests();
        PilotExecClient.setTransientBackoffNanosForTests(TimeUnit.MILLISECONDS.toNanos(20));
        try {
            // 首次触发 1s 超时（瞬态失败，不永久负缓存）
            assertTrue(PilotExecClient.probeWithTimeout(1L).isEmpty());
            Thread.sleep(40);
            // 退避期过后再次探测成功，且 stderr 告警不污染 JSON 解析
            PilotExecClient.ProbeInfo info = PilotExecClient.probeWithTimeout(5L).orElseThrow();
            assertEquals("0.9.0", info.version());
            assertEquals("macos", info.os());
            assertTrue(info.ptySupported());
            assertTrue(info.sandboxAvailable());
        } finally {
            restoreProperty(PilotNativeLocator.PROP_NATIVE_EXEC, prevExec);
            PilotExecClient.resetForTests();
        }
    }

    private static void restoreProperty(String key, String previous) {
        if (previous == null) {
            System.clearProperty(key);
        } else {
            System.setProperty(key, previous);
        }
    }
}
