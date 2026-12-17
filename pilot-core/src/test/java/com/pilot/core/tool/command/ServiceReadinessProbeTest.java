package com.pilot.core.tool.command;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.net.BindException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.SocketException;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

import org.junit.jupiter.api.Test;

import com.pilot.core.exec.OsSandbox;

class ServiceReadinessProbeTest {

    @Test
    void fallsBackToWildcardBindWhenLoopbackBindReturnsPermissionDenied() {
        AtomicBoolean wildcardCalled = new AtomicBoolean(false);
        boolean free = ServiceReadinessProbe.isLoopbackPortFree(80, p -> false, p -> {
            throw new SocketException("Permission denied");
        }, p -> wildcardCalled.set(true));

        assertTrue(free, "127.0.0.1 报 EACCES 但 0.0.0.0 试绑成功时，端口应判定为空闲");
        assertTrue(wildcardCalled.get());
    }

    @Test
    void reportsOccupiedWhenListeningOrAddressInUseOrWildcardDenied() {
        AtomicBoolean bindCalled = new AtomicBoolean(false);
        assertFalse(ServiceReadinessProbe.isLoopbackPortFree(80, p -> true, p -> bindCalled.set(true),
            p -> bindCalled.set(true)));
        assertFalse(bindCalled.get(), "TCP 已监听时应直接判定已占用，不再试绑");

        AtomicBoolean wildcardCalled = new AtomicBoolean(false);
        assertFalse(ServiceReadinessProbe.isLoopbackPortFree(8080, p -> false, p -> {
            throw new BindException("Address already in use");
        }, p -> wildcardCalled.set(true)));
        assertFalse(wildcardCalled.get(), "Address already in use 不应降级通配试绑");

        assertFalse(ServiceReadinessProbe.isLoopbackPortFree(80, p -> false, p -> {
            throw new SocketException("Permission denied");
        }, p -> {
            throw new BindException("Address already in use");
        }));

        assertFalse(ServiceReadinessProbe.isLoopbackPortFree(80, p -> false, p -> {
            throw new SocketException("Permission denied");
        }, p -> {
            throw new SocketException("Permission denied");
        }));
    }

    @Test
    void verifiesRealLoopbackPortAvailabilityAndProtectedPorts() throws IOException {
        int protectedPort = 54_322;
        OsSandbox.protectLocalPort(protectedPort);
        try {
            assertFalse(ServiceReadinessProbe.isLoopbackPortFree(protectedPort));
        } finally {
            OsSandbox.unprotectLocalPort(protectedPort);
        }

        int freePort;
        try (ServerSocket occupied = new ServerSocket()) {
            occupied.setReuseAddress(false);
            occupied.bind(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0));
            freePort = occupied.getLocalPort();
            assertFalse(ServiceReadinessProbe.isLoopbackPortFree(freePort));
        }
        assertTrue(ServiceReadinessProbe.isLoopbackPortFree(freePort));
    }

    @Test
    void extractsActualBoundPortsFromCommonServerLogsAndSkipsProtectedPorts() {
        int protectedPort = 54_323;
        OsSandbox.protectLocalPort(protectedPort);
        try {
            String logs = """
                2026-12-17 INFO Rover Gateway HTTP server listening on 0.0.0.0:80
                2026-12-17 INFO Control server listening on http://127.0.0.1:%d
                2026-12-17 INFO Tomcat started on port(s): 8082 (http) with context path ''
                2026-12-17 INFO Netty started on port 9091
                2026-12-17 INFO Custom service started on ports: 7070
                2026-12-17 INFO IPv6 server listening on [::]:8443
                """.formatted(protectedPort);

            List<Integer> ports = ServiceLaunchPlanner.extractBoundPorts(logs);
            assertEquals(List.of(80, 8443, 8082, 9091, 7070), ports);
        } finally {
            OsSandbox.unprotectLocalPort(protectedPort);
        }
    }

    @Test
    void rewritesReadyUrlPortPreservingPathQueryAndLoopbackSafety() {
        ServiceReadinessProbe.ValidatedReadyUrl orig =
            ServiceReadinessProbe.validateLoopbackReadyUrl("http://127.0.0.1:60783/_manage/health?detail=1");
        ServiceReadinessProbe.ValidatedReadyUrl rewritten = ServiceLaunchPlanner.rewriteReadyUrlPort(orig, 80);
        assertNotNull(rewritten);
        assertEquals(80, rewritten.port());
        assertEquals("http://127.0.0.1:80/_manage/health?detail=1", rewritten.uri().toString());

        ServiceReadinessProbe.ValidatedReadyUrl ipv6 =
            ServiceReadinessProbe.validateLoopbackReadyUrl("http://[::1]:60783/health");
        ServiceReadinessProbe.ValidatedReadyUrl rewrittenV6 = ServiceLaunchPlanner.rewriteReadyUrlPort(ipv6, 8080);
        assertNotNull(rewrittenV6);
        assertEquals("http://[::1]:8080/health", rewrittenV6.uri().toString());

        assertNull(ServiceLaunchPlanner.rewriteReadyUrlPort(orig, 0));
    }
}
