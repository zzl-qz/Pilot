package com.pilot.server.terminal;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Optional;

import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import com.pilot.core.session.SessionService;
import com.pilot.core.session.model.Session;
import com.pilot.core.session.model.SessionStatus;
import com.pilot.server.terminal.InteractiveTerminalController.CreateTerminalRequest;
import com.pilot.server.terminal.InteractiveTerminalController.TerminalInputRequest;
import com.pilot.server.terminal.InteractiveTerminalController.TerminalResizeRequest;
import com.pilot.server.terminal.InteractiveTerminalService.TerminalInfo;

class InteractiveTerminalControllerTest {

    @Test
    void validatesConstructorDependencies() {
        InteractiveTerminalService service = mock(InteractiveTerminalService.class);
        SessionService sessions = mock(SessionService.class);
        assertThrows(IllegalArgumentException.class, () -> new InteractiveTerminalController(null, sessions));
        assertThrows(IllegalArgumentException.class, () -> new InteractiveTerminalController(service, null));
    }

    @Test
    void delegatesListCreateAndWorkspaceResolution() throws IOException {
        InteractiveTerminalService service = mock(InteractiveTerminalService.class);
        SessionService sessions = mock(SessionService.class);
        InteractiveTerminalController controller = new InteractiveTerminalController(service, sessions);

        TerminalInfo sample = new TerminalInfo("term-1", "sess-1", "/tmp/ws", "/bin/zsh", "pty",
            "shell", 100, 30, true, null, 1L, 0L);
        when(service.list("sess-1")).thenReturn(List.of(sample));
        assertEquals(List.of(sample), controller.list("sess-1"));

        // 显式 workspace 优先于会话工作区
        when(service.create(eq("sess-1"), eq(Path.of("/tmp/explicit")), eq(120), eq(40), eq("dev")))
            .thenReturn(sample);
        assertSame(sample, controller.create(new CreateTerminalRequest("sess-1", " /tmp/explicit ", 120, 40, "dev")));
        verifyNoInteractions(sessions);

        // 未传 workspace 时回退至会话关联工作区
        Session session = new Session("sess-1", "测试会话", Instant.now(), SessionStatus.CREATED, "/tmp/ws", null,
            false, false, null, Instant.now(), false, false, false, 0L, null, 0L, null, false);
        when(sessions.find("sess-1")).thenReturn(Optional.of(session));
        when(service.create(eq("sess-1"), eq(Path.of("/tmp/ws")), isNull(), isNull(), isNull())).thenReturn(sample);
        assertSame(sample, controller.create(new CreateTerminalRequest("sess-1", "   ", null, null, null)));

        // global 分组不回查会话服务
        when(service.create(eq("global"), isNull(), isNull(), isNull(), isNull())).thenReturn(sample);
        assertSame(sample, controller.create(new CreateTerminalRequest("global", null, null, null, null)));
    }

    @Test
    void handlesStreamInputResizeCloseAndErrorMappings() throws IOException {
        InteractiveTerminalService service = mock(InteractiveTerminalService.class);
        SessionService sessions = mock(SessionService.class);
        InteractiveTerminalController controller = new InteractiveTerminalController(service, sessions);

        SseEmitter emitter = new SseEmitter();
        when(service.stream("term-1", 0L)).thenReturn(emitter);
        ResponseEntity<SseEmitter> streamed = controller.stream("term-1", -5L);
        assertEquals(HttpStatus.OK, streamed.getStatusCode());
        assertEquals("no-cache", streamed.getHeaders().getFirst("Cache-Control"));
        assertEquals("no", streamed.getHeaders().getFirst("X-Accel-Buffering"));
        assertSame(emitter, streamed.getBody());

        assertThrows(IllegalArgumentException.class, () -> controller.input("term-1", null));
        assertThrows(IllegalArgumentException.class, () -> controller.input("term-1", new TerminalInputRequest(null)));
        assertEquals(Map.of("ok", true), controller.input("term-1", new TerminalInputRequest("ls\n")));
        verify(service).writeInput("term-1", "ls\n");

        assertThrows(IllegalArgumentException.class, () -> controller.resize("term-1", null));
        assertThrows(IllegalArgumentException.class, () -> controller.resize("term-1", new TerminalResizeRequest(null, 20)));
        assertThrows(IllegalArgumentException.class, () -> controller.resize("term-1", new TerminalResizeRequest(80, null)));
        TerminalInfo resized = new TerminalInfo("term-1", "sess-1", "/tmp/ws", "/bin/zsh", "pty",
            "shell", 80, 24, true, null, 1L, 0L);
        when(service.resize("term-1", 80, 24)).thenReturn(resized);
        assertSame(resized, controller.resize("term-1", new TerminalResizeRequest(80, 24)));

        when(service.close("term-1")).thenReturn(true);
        assertEquals(Map.of("id", "term-1", "closed", true), controller.close("term-1"));

        assertEquals(HttpStatus.BAD_REQUEST, controller.onBadRequest(new IllegalArgumentException("bad")).getStatusCode());
        assertEquals(HttpStatus.NOT_FOUND, controller.onNotFound(new NoSuchElementException("missing")).getStatusCode());
        assertEquals(HttpStatus.CONFLICT, controller.onConflict(new IllegalStateException("conflict")).getStatusCode());
        assertEquals(HttpStatus.INTERNAL_SERVER_ERROR, controller.onIoError(new IOException("io")).getStatusCode());
    }
}
