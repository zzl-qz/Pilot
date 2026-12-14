package com.pilot.server.run;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;

import com.pilot.core.util.HostOs;

class ActiveRunAwakeGuardTest {

    private static final class FakeHandle implements ActiveRunAwakeGuard.InhibitorHandle {
        boolean alive = true;
        int releaseCount;

        @Override
        public boolean isAlive() {
            return alive;
        }

        @Override
        public void release() {
            releaseCount++;
            alive = false;
        }
    }

    @Test
    void resolvesCrossPlatformCommandsForMacLinuxWindowsAndUnknown() {
        List<String> mac = ActiveRunAwakeGuard.resolveCommand("Mac OS X", 4242L).orElseThrow();
        assertEquals(List.of("caffeinate", "-i", "-w", "4242"), mac);

        List<String> macWithoutPid = ActiveRunAwakeGuard.resolveCommand("Mac OS X", 0L).orElseThrow();
        assertEquals(List.of("caffeinate", "-i"), macWithoutPid);

        List<String> linux = ActiveRunAwakeGuard.resolveCommand("Linux", 4242L).orElseThrow();
        assertEquals("systemd-inhibit", linux.getFirst());
        assertTrue(linux.contains("--what=idle"));
        assertEquals("cat", linux.getLast());

        List<String> windows = ActiveRunAwakeGuard.resolveCommand("Windows 11", 4242L).orElseThrow();
        assertEquals("powershell.exe", windows.getFirst());
        assertTrue(windows.getLast().contains("SetThreadExecutionState"));
        assertTrue(windows.getLast().contains("2147483649"));
        assertTrue(windows.getLast().contains("2147483648"));

        assertEquals(Optional.empty(), ActiveRunAwakeGuard.resolveCommand("Plan9", 4242L));
    }

    @Test
    void acquiresOnceAcrossOverlappingRunsReleasesAtZeroAndReacquiresLater() {
        List<FakeHandle> handles = new ArrayList<>();
        List<Boolean> eofFlags = new ArrayList<>();
        ActiveRunAwakeGuard guard = new ActiveRunAwakeGuard(true, "Linux", 100L, (cmd, gracefulStdinEof) -> {
            eofFlags.add(gracefulStdinEof);
            FakeHandle handle = new FakeHandle();
            handles.add(handle);
            return handle;
        });

        guard.onActiveRunsChanged(0);
        assertEquals(0, handles.size());
        assertFalse(guard.isHolding());

        guard.onActiveRunsChanged(1);
        guard.onActiveRunsChanged(2);
        guard.onActiveRunsChanged(1);
        assertEquals(1, handles.size());
        assertEquals(List.of(true), eofFlags);
        assertTrue(guard.isHolding());

        guard.onActiveRunsChanged(0);
        assertFalse(guard.isHolding());
        assertEquals(1, handles.getFirst().releaseCount);

        guard.onActiveRunsChanged(1);
        assertEquals(2, handles.size());
        assertTrue(guard.isHolding());

        guard.close();
        assertFalse(guard.isHolding());
        assertEquals(1, handles.get(1).releaseCount);
        // 关闭后不再重新拉起
        guard.onActiveRunsChanged(1);
        assertEquals(2, handles.size());
    }

    @Test
    void recoversIfInhibitorProcessDiesUnexpectedly() {
        List<FakeHandle> handles = new ArrayList<>();
        List<Boolean> eofFlags = new ArrayList<>();
        ActiveRunAwakeGuard guard = new ActiveRunAwakeGuard(true, "Mac OS X", 99L, (cmd, gracefulStdinEof) -> {
            eofFlags.add(gracefulStdinEof);
            FakeHandle handle = new FakeHandle();
            handles.add(handle);
            return handle;
        });

        guard.onActiveRunsChanged(1);
        assertEquals(1, handles.size());
        assertEquals(List.of(false), eofFlags);
        assertTrue(guard.isHolding());

        handles.getFirst().alive = false;
        assertFalse(guard.isHolding());

        guard.onActiveRunsChanged(1);
        assertEquals(2, handles.size());
        assertEquals(1, handles.getFirst().releaseCount);
        assertTrue(guard.isHolding());
    }

    @Test
    void degradesGracefullyWithoutSpammingWhenSystemToolIsMissing() {
        AtomicInteger attempts = new AtomicInteger();
        ActiveRunAwakeGuard guard = new ActiveRunAwakeGuard(true, "Linux", 100L, (cmd, gracefulStdinEof) -> {
            attempts.incrementAndGet();
            throw new IOException("Cannot run program \"systemd-inhibit\"");
        });

        guard.onActiveRunsChanged(1);
        guard.onActiveRunsChanged(2);
        guard.onActiveRunsChanged(0);
        guard.onActiveRunsChanged(1);

        assertEquals(1, attempts.get());
        assertFalse(guard.isHolding());
    }

    @Test
    void disabledAndNoopGuardsNeverStartProcesses() {
        AtomicInteger starts = new AtomicInteger();
        ActiveRunAwakeGuard disabled = new ActiveRunAwakeGuard(false, "Mac OS X", 1L, (cmd, gracefulStdinEof) -> {
            starts.incrementAndGet();
            return new FakeHandle();
        });
        disabled.onActiveRunsChanged(1);
        assertEquals(0, starts.get());
        assertFalse(disabled.isHolding());

        ActiveRunAwakeGuard noop = ActiveRunAwakeGuard.noop();
        noop.onActiveRunsChanged(1);
        noop.onActiveRunsChanged(0);
        noop.close();
        assertFalse(noop.isHolding());
    }

    @Test
    void runRegistryDrivesAwakeGuardAcrossClaimRegisterUnregisterAndForget() {
        List<FakeHandle> handles = new ArrayList<>();
        ActiveRunAwakeGuard guard = new ActiveRunAwakeGuard(true, "Windows 11", 55L, (cmd, gracefulStdinEof) -> {
            assertTrue(gracefulStdinEof);
            FakeHandle handle = new FakeHandle();
            handles.add(handle);
            return handle;
        });
        RunRegistry registry = new RunRegistry(guard);

        assertTrue(registry.claim("run-1", "ses-1"));
        assertTrue(guard.isHolding());
        assertEquals(1, handles.size());

        // 同会话重复抢占失败不触发多余变更
        assertFalse(registry.claim("run-dup", "ses-1"));
        assertEquals(1, handles.size());

        // 自动续跑接管 + 注销旧 run 期间保持持锁
        registry.register("run-2", "ses-1");
        registry.unregister("run-1");
        assertTrue(guard.isHolding());
        assertEquals(1, handles.size());

        // 第二个会话并发进来共享同一守卫
        assertTrue(registry.claim("run-3", "ses-2"));
        assertEquals(1, handles.size());

        registry.forget("ses-1");
        assertTrue(guard.isHolding());

        registry.unregister("run-3");
        assertFalse(guard.isHolding());
        assertEquals(1, handles.getFirst().releaseCount);
    }

    @Test
    void macOsRealCaffeinateStartsAndReleasesCleanly() {
        Assumptions.assumeTrue(HostOs.isMac() && Files.isExecutable(Path.of("/usr/bin/caffeinate")));
        try (ActiveRunAwakeGuard guard = new ActiveRunAwakeGuard(true)) {
            guard.onActiveRunsChanged(1);
            assertTrue(guard.isHolding());
            guard.onActiveRunsChanged(0);
            assertFalse(guard.isHolding());
        }
    }
}
