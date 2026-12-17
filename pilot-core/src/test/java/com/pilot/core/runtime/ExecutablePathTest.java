package com.pilot.core.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ExecutablePathTest {
    @TempDir
    Path directory;

    @Test
    void ignoresInvalidEntriesAndPreservesDirectoryAndExtensionPriority() {
        Path first = directory.resolve("内置 工具");
        Path second = directory.resolve("system tools");
        String path = String.join(File.pathSeparator, "", first.toString(), "broken\0path", second.toString());

        var candidates = ExecutablePath.candidates(ExecutablePath.directories(path), "node.exe", "node.cmd");

        assertEquals(List.of(first.resolve("node.exe"), first.resolve("node.cmd"), second.resolve("node.exe"),
            second.resolve("node.cmd")), candidates.toList());
    }

    @Test
    void treatsUnsetAndBlankPathsAsEmpty() {
        assertTrue(ExecutablePath.directories(null).findAny().isEmpty());
        assertTrue(ExecutablePath.directories("  ").findAny().isEmpty());
    }

    @Test
    void stripsQuotedPathEntriesAndKeepsExecutableExtensionsAsProvided() {
        Path quoted = directory.resolve("Program Files");
        String path = "\"" + quoted + "\"" + File.pathSeparator + directory;
        assertEquals(List.of(quoted, directory), ExecutablePath.directories(path).toList());
        assertEquals(List.of(directory.resolve("node.exe")),
            ExecutablePath.candidates(Stream.of(directory), "node.exe").toList());
    }

    @Test
    void resolvesWindowsExecutableExtensionsInPriorityOrderWithoutUnixShims() {
        assertEquals(
            List.of(directory.resolve("tool.exe"), directory.resolve("tool.cmd"), directory.resolve("tool.bat")),
            ExecutablePath.executableCandidates(Stream.of(directory), "tool", true).toList());
        assertEquals(List.of(directory.resolve("tool.cmd")),
            ExecutablePath.executableCandidates(Stream.of(directory), "tool.cmd", true).toList());
        assertEquals(List.of(directory.resolve("tool")),
            ExecutablePath.executableCandidates(Stream.of(directory), "tool", false).toList());
    }

    @Test
    void preservesTheExistingSpellingOfTheEnvironmentKey() {
        Map<String, String> env = Map.of("Path", "system-bin");
        assertEquals("Path", ExecutablePath.key(env));
        assertEquals("system-bin", ExecutablePath.inherited(env));
        assertEquals("PATH", ExecutablePath.key(Map.of()));
        assertEquals("", ExecutablePath.inherited(Map.of()));
    }

    @Test
    void augmentsMinimalDeveloperPathAcrossUnixAndWindowsWithoutOverridingExistingOrder() throws Exception {
        Path fakeHome = Files.createDirectories(directory.resolve("dev-home"));
        Path volta = Files.createDirectories(fakeHome.resolve(".volta/bin"));
        Path cargo = Files.createDirectories(fakeHome.resolve(".cargo/bin"));
        Path goBin = Files.createDirectories(fakeHome.resolve("go/bin"));
        Path nvm20 = Files.createDirectories(fakeHome.resolve(".nvm/versions/node/v20.11.0/bin"));
        Path nvm22 = Files.createDirectories(fakeHome.resolve(".nvm/versions/node/v22.14.0/bin"));
        Files.createDirectories(fakeHome.resolve(".nvm/alias"));
        Files.writeString(fakeHome.resolve(".nvm/alias/default"), "20\n");

        String unixPath = ExecutablePath.augmentDeveloperPath("/usr/bin:/bin", fakeHome.toString(), false);
        assertTrue(unixPath.startsWith("/usr/bin:/bin"), unixPath);
        assertTrue(unixPath.contains(volta.toString()), unixPath);
        assertTrue(unixPath.contains(cargo.toString()), unixPath);
        assertTrue(unixPath.contains(goBin.toString()), unixPath);
        assertTrue(unixPath.contains(nvm20.toString()), "应优先匹配 .nvm/alias/default 指定的版本: " + unixPath);

        // 删除 alias 后回退到最高 semver 版本
        Files.delete(fakeHome.resolve(".nvm/alias/default"));
        String latestNvmPath = ExecutablePath.augmentDeveloperPath("/usr/bin", fakeHome.toString(), false);
        assertTrue(latestNvmPath.contains(nvm22.toString()), latestNvmPath);

        // Windows 形态使用分号分隔并只追加存在的用户工具目录
        String winPath = ExecutablePath.augmentDeveloperPath("C:\\Windows\\System32", fakeHome.toString(), true);
        assertTrue(winPath.startsWith("C:\\Windows\\System32;"), winPath);
        assertTrue(winPath.contains(volta.toString()), winPath);
        assertTrue(winPath.contains(cargo.toString()), winPath);
        assertTrue(winPath.contains(goBin.toString()), winPath);
    }
}
