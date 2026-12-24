package com.pilot.server.ide.run;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import org.junit.jupiter.api.Test;

class PortConflictResolverTest {

    @Test
    void detectsPortConflictAcrossSpringBootViteAndNodeLogs() {
        assertEquals(Optional.of(8080),
            PortConflictResolver.detectConflictingPort("Web server failed to start. Port 8080 was already in use."));
        assertEquals(Optional.of(5173),
            PortConflictResolver.detectConflictingPort("Error: Port 5173 is already in use"));
        assertEquals(Optional.of(3000),
            PortConflictResolver.detectConflictingPort("Error: listen EADDRINUSE: address already in use :::3000"));
        assertEquals(Optional.empty(), PortConflictResolver.detectConflictingPort("Started Application in 1.2s"));
        assertEquals(Optional.empty(), PortConflictResolver.detectConflictingPort("Port 80 was already in use"));
    }

    @Test
    void inspectsAndSafelyReleasesPosixPortWhileProtectingSelfPid() {
        List<List<String>> executed = new ArrayList<>();
        PortConflictResolver resolver = new PortConflictResolver(cmd -> {
            executed.add(cmd);
            if ("lsof".equals(cmd.get(0))) {
                return new PortConflictResolver.CommandOutput(0, "p4242\ncjava\n");
            }
            return new PortConflictResolver.CommandOutput(0, "");
        }, false, 9999L);

        Optional<PortConflictResolver.PortOccupant> occupant = resolver.inspectPort(8080);
        assertTrue(occupant.isPresent());
        assertEquals(4242L, occupant.get().pid());
        assertEquals("java", occupant.get().processName());
        assertFalse(occupant.get().selfProcess());

        PortConflictResolver.PortReleaseResult released = resolver.releasePort(8080);
        assertTrue(released.released());
        assertEquals(4242L, released.pid());
        assertTrue(executed.stream().anyMatch(c -> c.equals(List.of("kill", "-TERM", "4242"))));

        // 自保护：若占用者正是 Pilot 自身进程，严禁终止
        PortConflictResolver selfGuard =
            new PortConflictResolver(cmd -> new PortConflictResolver.CommandOutput(0, "p9999\ncjava\n"), false, 9999L);
        PortConflictResolver.PortReleaseResult refused = selfGuard.releasePort(8080);
        assertFalse(refused.released());
        assertTrue(refused.message().contains("受保护进程"));
    }

    @Test
    void inspectsAndReleasesWindowsPortViaNetstatAndTaskkill() {
        List<List<String>> executed = new ArrayList<>();
        PortConflictResolver winResolver = new PortConflictResolver(cmd -> {
            executed.add(cmd);
            if ("netstat".equals(cmd.get(0))) {
                return new PortConflictResolver.CommandOutput(0, """
                      Proto  Local Address          Foreign Address        State           PID
                      TCP    0.0.0.0:8080           0.0.0.0:0              LISTENING       15420
                    """);
            }
            if ("tasklist".equals(cmd.get(0))) {
                return new PortConflictResolver.CommandOutput(0,
                    "\"java.exe\",\"15420\",\"Console\",\"1\",\"120,000 K\"");
            }
            return new PortConflictResolver.CommandOutput(0, "SUCCESS");
        }, true, 1000L);

        PortConflictResolver.PortReleaseResult res = winResolver.releasePort(8080);
        assertTrue(res.released());
        assertEquals(15420L, res.pid());
        assertEquals("java.exe", res.processName());
        assertTrue(executed.stream().anyMatch(c -> c.equals(List.of("taskkill", "/PID", "15420", "/T", "/F"))));
        assertThrows(IllegalArgumentException.class, () -> winResolver.releasePort(80));
    }

    @Test
    void linuxFallsBackToSsWhenLsofIsUnavailableOrEmpty() {
        List<List<String>> executed = new ArrayList<>();
        // 精简 Linux 容器缺少 lsof 抛出 IOException 时，应自动降级到 ss -ltnp
        PortConflictResolver missingLsof = new PortConflictResolver(cmd -> {
            executed.add(cmd);
            if ("lsof".equals(cmd.get(0))) {
                throw new IOException("Cannot run program \"lsof\": No such file or directory");
            }
            if ("ss".equals(cmd.get(0))) {
                return new PortConflictResolver.CommandOutput(0, """
                    State   Recv-Q Send-Q Local Address:Port Peer Address:Port Process
                    LISTEN  0      128    0.0.0.0:8080       0.0.0.0:*         users:(("java",pid=5310,fd=14))
                    """);
            }
            return new PortConflictResolver.CommandOutput(0, "");
        }, false, true, 9999L);

        Optional<PortConflictResolver.PortOccupant> occupant = missingLsof.inspectPort(8080);
        assertTrue(occupant.isPresent());
        assertEquals(5310L, occupant.get().pid());
        assertEquals("java", occupant.get().processName());
        assertFalse(occupant.get().selfProcess());
        assertTrue(executed.contains(List.of("ss", "-ltnp", "sport", "=", ":8080")));

        // lsof 退出非零时，Linux 仍应降级到 ss 并兼容 IPv6 监听与自身 PID 保护
        PortConflictResolver emptyLsof = new PortConflictResolver(cmd -> {
            if ("lsof".equals(cmd.get(0))) {
                return new PortConflictResolver.CommandOutput(1, "");
            }
            return new PortConflictResolver.CommandOutput(0,
                "LISTEN 0 128 [::]:3000 [::]:* users:((\"node\",pid=9999,fd=21))\n");
        }, false, true, 9999L);

        PortConflictResolver.PortReleaseResult refused = emptyLsof.releasePort(3000);
        assertFalse(refused.released());
        assertEquals(9999L, refused.pid());
        assertEquals("node", refused.processName());
        assertTrue(refused.message().contains("受保护进程"));

        // 非 Linux（如 macOS）lsof 未查到监听时不额外调用 ss
        List<List<String>> macCommands = new ArrayList<>();
        PortConflictResolver macResolver = new PortConflictResolver(cmd -> {
            macCommands.add(cmd);
            return new PortConflictResolver.CommandOutput(1, "");
        }, false, false, 9999L);
        assertEquals(Optional.empty(), macResolver.inspectPort(8080));
        assertTrue(macCommands.stream().noneMatch(c -> "ss".equals(c.get(0))));
    }
}
