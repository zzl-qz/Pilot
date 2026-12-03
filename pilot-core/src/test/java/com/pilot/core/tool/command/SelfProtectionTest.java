package com.pilot.core.tool.command;

import static org.junit.jupiter.api.Assertions.assertNotNull;

import java.util.List;

import org.junit.jupiter.api.Test;

class SelfProtectionTest {
    @Test
    void protectsWindowsExecutableNamesWithPathAndExtension() {
        for (String command : List.of("taskkill.exe", "C:\\Windows\\System32\\TASKKILL.EXE", "kill.cmd",
            "stop-process.bat")) {
            assertNotNull(SelfProtection.check(List.of(command)), command);
        }
    }

    @Test
    void blocksSelfKillAttemptsAcrossScriptRuntimesAndNestedShells() {
        assertNotNull(SelfProtection.check(List.of("python3", "-c", "import os; os.kill(1, 9)")));
        assertNotNull(SelfProtection.check(List.of("python", "-c", "import signal, os; os.killpg(1, signal.SIGKILL)")));
        assertNotNull(SelfProtection.check(List.of("ruby", "-e", "Process.kill('KILL', 1234)")));
        assertNotNull(SelfProtection.check(List.of("php", "-r", "posix_kill(1234, 9);")));
        assertNotNull(SelfProtection.check(List.of("sh", "-c", "kill -9 1234")));
        assertNotNull(SelfProtection.check(List.of("powershell", "-Command", "Stop-Process -Id 1234 -Force")));
    }
}
