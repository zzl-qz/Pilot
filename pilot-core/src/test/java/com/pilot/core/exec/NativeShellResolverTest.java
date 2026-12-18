package com.pilot.core.exec;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.pilot.core.util.HostOs;

class NativeShellResolverTest {
    @TempDir
    Path tempDir;

    @Test
    void prefersPosixBashAndFallsBackToBinSh() throws Exception {
        if (!HostOs.isWindows()) {
            Path bin = Files.createDirectories(tempDir.resolve("bin"));
            Path fakeBash = bin.resolve("bash");
            Files.writeString(fakeBash, "#!/bin/sh\n");
            Files.setPosixFilePermissions(fakeBash, PosixFilePermissions.fromString("rwxr-xr-x"));

            assertEquals(fakeBash.toAbsolutePath().normalize().toString(),
                NativeShellResolver.resolvePosixBash(bin.toString(), List.of()));
            assertEquals("/bin/sh", NativeShellResolver.resolvePosixBash("", List.of()));
        }
        assertFalse(NativeShellResolver.resolvePosixBash().isBlank());
    }

    @Test
    void resolvesWindowsPowerShellWithSystemDirectoryFallbacksWhenPathIsEmpty() throws Exception {
        Path programFiles = Files.createDirectories(tempDir.resolve("Program Files"));
        Path systemRoot = Files.createDirectories(tempDir.resolve("Windows"));
        Path pwsh7 = Files.createDirectories(programFiles.resolve("PowerShell/7")).resolve("pwsh.exe");
        Path ps51 =
            Files.createDirectories(systemRoot.resolve("System32/WindowsPowerShell/v1.0")).resolve("powershell.exe");
        Files.writeString(ps51, "ps51");

        Map<String, String> env = Map.of("ProgramFiles", programFiles.toString(), "SystemRoot", systemRoot.toString());
        // 无 pwsh 且 PATH 为空时回退到 System32\WindowsPowerShell\v1.0\powershell.exe
        Optional<Path> fallback51 = NativeShellResolver.resolveWindowsPowerShell("", env);
        assertTrue(fallback51.isPresent());
        assertEquals(ps51.toAbsolutePath().normalize(), fallback51.get());

        // 安装了 PowerShell 7 后优先选中 pwsh.exe
        Files.writeString(pwsh7, "pwsh7");
        Optional<Path> foundPwsh = NativeShellResolver.resolveWindowsPowerShell("", env);
        assertTrue(foundPwsh.isPresent());
        assertEquals(pwsh7.toAbsolutePath().normalize(), foundPwsh.get());
    }

    @Test
    void resolvesWindowsGitBashAndExcludesSystem32WslStub() throws Exception {
        Path system32 = Files.createDirectories(tempDir.resolve("Windows/System32"));
        Files.writeString(system32.resolve("bash.exe"), "wsl-stub");
        assertTrue(NativeShellResolver.resolveWindowsGitBash(system32.toString(), Map.of()).isEmpty(),
            "必须排除 System32\\bash.exe 的 WSL 占位壳");

        Path programFiles = Files.createDirectories(tempDir.resolve("Program Files"));
        Path gitBash = Files.createDirectories(programFiles.resolve("Git/bin")).resolve("bash.exe");
        Files.writeString(gitBash, "git-bash");
        Optional<Path> found = NativeShellResolver.resolveWindowsGitBash(system32.toString(),
            Map.of("ProgramFiles", programFiles.toString()));
        assertTrue(found.isPresent());
        assertEquals(gitBash.toAbsolutePath().normalize(), found.get());
    }
}
