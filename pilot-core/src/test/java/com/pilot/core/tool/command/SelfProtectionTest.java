package com.pilot.core.tool.command;

import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

import java.util.List;
import java.util.Set;

import org.junit.jupiter.api.Test;

class SelfProtectionTest {
    private static final Set<Long> PILOT_PIDS = Set.of(42424L, 10001L);

    @Test
    void blocksKillingPilotSelfParentBroadcastOrPilotProcessNamesAcrossPlatforms() {
        long selfPid = ProcessHandle.current().pid();
        assertNotNull(SelfProtection.check(List.of("kill", "-9", Long.toString(selfPid))));
        assertNotNull(SelfProtection.check(List.of("kill", "-TERM", "42424"), null, PILOT_PIDS));
        assertNotNull(SelfProtection.check(List.of("kill", "-9", "10001"), null, PILOT_PIDS));
        assertNotNull(SelfProtection.check(List.of("kill", "-9", "-1"), null, PILOT_PIDS));
        assertNotNull(SelfProtection.check(List.of("kill", "-9", "0"), null, PILOT_PIDS));
        assertNotNull(SelfProtection.check(List.of("kill", "-9", "1"), null, PILOT_PIDS));
        assertNotNull(SelfProtection.check(List.of("kill", "-9", "$PPID"), null, PILOT_PIDS));

        // Windows 进程名与路径变体（针对 Pilot / Java 宿主或 Pilot PID）
        assertNotNull(SelfProtection.check(List.of("taskkill.exe", "/F", "/IM", "java.exe"), null, PILOT_PIDS));
        assertNotNull(SelfProtection.check(List.of("C:\\Windows\\System32\\TASKKILL.EXE", "/F", "/PID", "42424"), null,
            PILOT_PIDS));
        assertNotNull(SelfProtection.check(List.of("kill.cmd", "-9", "42424"), null, PILOT_PIDS));
        assertNotNull(SelfProtection.check(List.of("stop-process.bat", "-Id", "42424", "-Force"), null, PILOT_PIDS));
        assertNotNull(SelfProtection.check(List.of("Stop-Process", "-Name", "java", "-Force"), null, PILOT_PIDS));
        assertNotNull(SelfProtection.check(List.of("pkill", "java"), null, PILOT_PIDS));
        assertNotNull(SelfProtection.check(List.of("killall", "-9", "java"), null, PILOT_PIDS));
        assertNotNull(SelfProtection.check(List.of("pkill", "-f", "pilot-server"), null, PILOT_PIDS));
        assertNotNull(SelfProtection.check(List.of("pkill", "-f", "pilot-desktop"), null, PILOT_PIDS));
    }

    @Test
    void blocksSelfKillAttemptsInsideScriptRuntimesAndNestedShells() {
        assertNotNull(SelfProtection.check(List.of("python3", "-c", "import os; os.kill(1, 9)"), null, PILOT_PIDS));
        assertNotNull(
            SelfProtection.check(List.of("python", "-c", "import signal, os; os.killpg(42424, signal.SIGKILL)"), null,
                PILOT_PIDS));
        assertNotNull(
            SelfProtection.check(List.of("python3", "-c", "import os; os.kill(os.getppid(), 9)"), null, PILOT_PIDS));
        assertNotNull(
            SelfProtection.check(List.of("python3", "-c", "import psutil; psutil.Process(42424).kill()"), null,
                PILOT_PIDS));
        assertNotNull(SelfProtection.check(List.of("node", "-e", "process.kill(42424, 'SIGKILL')"), null, PILOT_PIDS));
        assertNotNull(SelfProtection.check(List.of("node", "-e", "process.kill(process.ppid)"), null, PILOT_PIDS));
        assertNotNull(SelfProtection.check(List.of("node", "-e", "process.kill(-1, 'SIGKILL')"), null, PILOT_PIDS));
        assertNotNull(SelfProtection.check(List.of("ruby", "-e", "Process.kill('KILL', 42424)"), null, PILOT_PIDS));
        assertNotNull(SelfProtection.check(List.of("php", "-r", "posix_kill(42424, 9);"), null, PILOT_PIDS));
        assertNotNull(SelfProtection.check(List.of("perl", "-e", "kill 9, 42424;"), null, PILOT_PIDS));
        assertNotNull(SelfProtection.check(List.of("sh", "-c", "kill -9 42424"), null, PILOT_PIDS));
        assertNotNull(SelfProtection.check(List.of("sh", "-c", "pkill -f pilot-server"), null, PILOT_PIDS));
        assertNotNull(
            SelfProtection.check(List.of("powershell", "-Command", "Stop-Process -Id 42424 -Force"), null, PILOT_PIDS));
    }

    @Test
    void allowsLegitimateChildProcessSignalTestsAndNonPilotProcessManagement() {
        assertNull(SelfProtection.check(
            List.of("node", "-e", "const { execSync } = require('child_process'); console.log(execSync('echo ok'))"),
            null, PILOT_PIDS));
        assertNull(
            SelfProtection.check(List.of("node", "-e", "process.kill(child.pid, 'SIGTERM')"), null, PILOT_PIDS));
        assertNull(SelfProtection.check(
            List.of("python3", "-c", "import signal; print(signal.SIGTERM, signal.SIGKILL)"), null, PILOT_PIDS));
        assertNull(SelfProtection.check(
            List.of("python3", "-c", "import os, signal; os.kill(999999, signal.SIGTERM)"), null, PILOT_PIDS));
        assertNull(SelfProtection.check(List.of("python3", "-c", "import psutil; p = psutil.Process(999999)"), null,
            PILOT_PIDS));
        assertNull(SelfProtection.check(List.of("kill", "-15", "999999"), null, PILOT_PIDS));
        assertNull(SelfProtection.check(List.of("pkill", "-f", "vite"), null, PILOT_PIDS));
        assertNull(SelfProtection.check(List.of("killall", "node"), null, PILOT_PIDS));
        assertNull(SelfProtection.check(List.of("taskkill", "/F", "/PID", "999999"), null, PILOT_PIDS));
        assertNull(SelfProtection.check(List.of("Stop-Process", "-Id", "999999"), null, PILOT_PIDS));
        assertNull(SelfProtection.check(List.of("sh", "-c", "kill -15 999999"), null, PILOT_PIDS));
    }
}
