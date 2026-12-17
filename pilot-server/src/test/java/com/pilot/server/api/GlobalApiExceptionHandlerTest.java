package com.pilot.server.api;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.InvalidPathException;
import java.sql.SQLException;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.NoSuchElementException;

import jakarta.servlet.http.HttpServletResponse;

import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotWritableException;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.mvc.method.annotation.ExceptionHandlerExceptionResolver;

import com.pilot.core.model.ModelClientException;
import com.pilot.core.session.EventTooLargeException;
import com.pilot.core.session.model.NoSuchSessionException;
import com.pilot.core.workspace.WorkspaceViolationException;
import com.pilot.server.model.ModelProfileStore;
import com.pilot.server.skill.SkillInstallService;
import com.pilot.server.voice.VoiceService;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;

class GlobalApiExceptionHandlerTest {
    private final GlobalApiExceptionHandler handler = new GlobalApiExceptionHandler();

    @Test
    void responseStatusPreservesStatusAndChineseReasonWithoutStackTrace() {
        for (HttpStatus status : new HttpStatus[] {HttpStatus.BAD_REQUEST, HttpStatus.NOT_FOUND}) {
            var response = handler.responseStatus(new ResponseStatusException(status, "请求资源不存在"));
            assertEquals(status.value(), response.getStatusCode().value());
            assertBody(response.getBody(), status, "请求资源不存在");
        }
    }

    @Test
    void invalidPathReturnsChineseBadRequestWithoutStackTrace() {
        var response = handler.invalidArgument(new InvalidPathException("../bad", "路径非法"));
        assertEquals(400, response.getStatusCode().value());
        assertBody(response.getBody(), HttpStatus.BAD_REQUEST, "路径非法");
    }

    @Test
    void databaseIllegalStateAndOptionalNoSuchElementReturnInternalServerError() {
        var dbResponse = handler.conflict(new IllegalStateException("sqlite failed", new SQLException("SQLITE_BUSY")));
        assertEquals(500, dbResponse.getStatusCode().value());
        assertBody(dbResponse.getBody(), HttpStatus.INTERNAL_SERVER_ERROR, "服务器处理请求失败");

        var optResponse = handler.missingElement(new NoSuchElementException("No value present"));
        assertEquals(500, optResponse.getStatusCode().value());
        assertBody(optResponse.getBody(), HttpStatus.INTERNAL_SERVER_ERROR, "服务器处理请求失败");

        var domainConflict = handler.conflict(new IllegalStateException("会话当前正在运行"));
        assertEquals(409, domainConflict.getStatusCode().value());
        assertBody(domainConflict.getBody(), HttpStatus.CONFLICT, "会话当前正在运行");
    }

    @Test
    void uncheckedIoHidesRawSingleArgCauseDetailsButKeepsUserMessage() {
        var rawIo = handler.ioUnavailable(new UncheckedIOException(new IOException("/etc/secret/path denied")));
        assertEquals(503, rawIo.getStatusCode().value());
        assertBody(rawIo.getBody(), HttpStatus.SERVICE_UNAVAILABLE, "存储或文件操作失败，请稍后重试");
        assertFalse(String.valueOf(rawIo.getBody().get("message")).contains("/etc/secret"));

        var domainIo = handler.ioUnavailable(new UncheckedIOException("多 Agent 状态持久化失败", new IOException("disk full")));
        assertEquals(503, domainIo.getStatusCode().value());
        assertBody(domainIo.getBody(), HttpStatus.SERVICE_UNAVAILABLE, "多 Agent 状态持久化失败");
    }

    @Test
    void suppressesJsonBodyWhenEventStreamResponseFailsToWriteMap() {
        var sseResponse = new MockHttpServletResponse();
        sseResponse.setContentType("text/event-stream;charset=UTF-8");
        var notWritable = new HttpMessageNotWritableException(
            "No converter for [class java.util.LinkedHashMap] with preset Content-Type 'text/event-stream;charset=UTF-8'");

        assertNull(handler.messageNotWritable(notWritable, sseResponse));

        var normalResponse = new MockHttpServletResponse();
        normalResponse.setContentType("application/json");
        var jsonFailure = handler.messageNotWritable(new HttpMessageNotWritableException("boom"), normalResponse);
        assertEquals(500, jsonFailure.getStatusCode().value());
        assertBody(jsonFailure.getBody(), HttpStatus.INTERNAL_SERVER_ERROR, "服务器处理请求失败");
    }

    @Test
    void fallbackSkipsJsonBodyWhenResponseIsCommittedOrEventStream() {
        var request = new MockHttpServletRequest();
        var sseResponse = new MockHttpServletResponse();
        sseResponse.setContentType("text/event-stream;charset=UTF-8");
        RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(request, sseResponse));
        try {
            assertNull(handler.fallback(new IOException("Broken pipe")));
            assertNull(handler.responseStatus(new ResponseStatusException(HttpStatus.NOT_FOUND, "不存在")));
        } finally {
            RequestContextHolder.resetRequestAttributes();
        }
    }

    @Test
    void mockMvcHandlesPresetEventStreamErrorDispatchWithoutSecondaryException() throws Exception {
        Logger handlerLog = (Logger)LoggerFactory.getLogger(GlobalApiExceptionHandler.class);
        Logger resolverLog = (Logger)LoggerFactory.getLogger(ExceptionHandlerExceptionResolver.class);
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        handlerLog.addAppender(appender);
        resolverLog.addAppender(appender);
        try {
            MockMvc mvc =
                MockMvcBuilders.standaloneSetup(new PresetSseErrorController()).setControllerAdvice(handler).build();
            var result = mvc.perform(get("/test/sse-error-dispatch")).andExpect(content().string("")).andReturn();
            assertInstanceOf(HttpMessageNotWritableException.class, result.getResolvedException());
            boolean hasWarnOrError =
                appender.list.stream().anyMatch(event -> event.getLevel().isGreaterOrEqual(Level.WARN));
            assertFalse(hasWarnOrError, "SSE 预设 Content-Type 写入失败不应刷出 WARN/ERROR 或二次异常");
        } finally {
            handlerLog.detachAppender(appender);
            resolverLog.detachAppender(appender);
            appender.stop();
        }
    }

    @Test
    void apiStatusAnnotationMapsDomainExceptionsWithoutErrorLogSpam() throws Exception {
        var workspaceErr = handler.fallback(new WorkspaceViolationException("不允许访问工作区外路径"));
        assertEquals(400, workspaceErr.getStatusCode().value());
        assertBody(workspaceErr.getBody(), HttpStatus.BAD_REQUEST, "不允许访问工作区外路径");

        var blankWorkspaceErr = handler.fallback(new WorkspaceViolationException("   "));
        assertEquals(400, blankWorkspaceErr.getStatusCode().value());
        assertBody(blankWorkspaceErr.getBody(), HttpStatus.BAD_REQUEST, "文件路径超出工作区范围");

        var missingSession = handler.fallback(new NoSuchSessionException("s-missing"));
        assertEquals(404, missingSession.getStatusCode().value());
        assertEquals("session not found: s-missing", missingSession.getBody().get("message"));

        var tooLarge = handler.fallback(new EventTooLargeException());
        assertEquals(413, tooLarge.getStatusCode().value());
        assertBody(tooLarge.getBody(), HttpStatus.CONTENT_TOO_LARGE, "单条历史事件超过 8 MiB，无法自动恢复，请检查事件数据");

        var upstream = handler.fallback(new ModelClientException("上游模型超时"));
        assertEquals(502, upstream.getStatusCode().value());
        assertBody(upstream.getBody(), HttpStatus.BAD_GATEWAY, "上游模型超时");

        var voiceErr = handler.fallback(new VoiceService.VoiceException("语音服务不可达"));
        assertEquals(502, voiceErr.getStatusCode().value());
        assertBody(voiceErr.getBody(), HttpStatus.BAD_GATEWAY, "语音服务不可达");

        var installErr = handler.fallback(new SkillInstallService.InstallException(""));
        assertEquals(400, installErr.getStatusCode().value());
        assertBody(installErr.getBody(), HttpStatus.BAD_REQUEST, "安装失败");

        MockMvc mvc =
            MockMvcBuilders.standaloneSetup(new AnnotatedExceptionController()).setControllerAdvice(handler).build();
        mvc.perform(get("/test/profile-missing")).andExpect(status().isNotFound())
            .andExpect(jsonPath("$.status").value(404)).andExpect(jsonPath("$.message").value("未找到指定的模型预设: p-1"));
    }

    @Test
    void stackOverflowErrorReturnsStructured500JsonInsteadOfRawServletCrash() {
        var response = handler.stackOverflow(new StackOverflowError("deep recursion"));
        assertEquals(500, response.getStatusCode().value());
        assertBody(response.getBody(), HttpStatus.INTERNAL_SERVER_ERROR, "服务器处理请求失败");
    }

    @RestController
    private static final class AnnotatedExceptionController {
        @GetMapping("/test/profile-missing")
        String missingProfile() {
            throw new ModelProfileStore.NotFoundException("未找到指定的模型预设: p-1");
        }
    }

    @RestController
    private static final class PresetSseErrorController {
        @GetMapping("/test/sse-error-dispatch")
        ResponseEntity<Map<String, Object>> simulateBasicErrorInclude(HttpServletResponse response) {
            response.setContentType("text/event-stream;charset=UTF-8");
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("status", 500);
            body.put("error", "Internal Server Error");
            return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR).body(body);
        }
    }

    private static void assertBody(Map<String, Object> body, HttpStatus status, String message) {
        assertEquals(status.value(), body.get("status"));
        assertEquals(status.getReasonPhrase(), body.get("error"));
        assertEquals(message, body.get("message"));
        assertTrue(String.valueOf(body.get("message")).matches(".*[\\p{IsHan}].*"));
        assertFalse(body.containsKey("stackTrace"));
    }
}
