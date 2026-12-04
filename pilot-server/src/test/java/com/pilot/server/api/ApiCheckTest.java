package com.pilot.server.api;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

class ApiCheckTest {
    @Test
    void positiveAndNegativeGuardsAreLazyOnHappyPath() {
        AtomicInteger calls = new AtomicInteger();
        ApiCheck.arg(true, () -> {
            calls.incrementAndGet();
            return "unused";
        });
        ApiCheck.state(true, () -> {
            calls.incrementAndGet();
            return "unused";
        });
        ApiCheck.badRequestIf(false, () -> {
            calls.incrementAndGet();
            return "unused";
        });
        ApiCheck.conflictIf(false, () -> {
            calls.incrementAndGet();
            return "unused";
        });
        ApiCheck.notFoundIf(false, () -> {
            calls.incrementAndGet();
            return "unused";
        });
        assertEquals(0, calls.get());
    }

    @Test
    void guardsThrowExpectedHttpStatusAndReason() {
        ResponseStatusException badReq = assertThrows(ResponseStatusException.class, () -> ApiCheck.arg(false, "参数无效"));
        assertEquals(HttpStatus.BAD_REQUEST, badReq.getStatusCode());
        assertEquals("参数无效", badReq.getReason());

        ResponseStatusException badReqIf =
            assertThrows(ResponseStatusException.class, () -> ApiCheck.badRequestIf(true, () -> "格式不对"));
        assertEquals(HttpStatus.BAD_REQUEST, badReqIf.getStatusCode());
        assertEquals("格式不对", badReqIf.getReason());

        ResponseStatusException conflict =
            assertThrows(ResponseStatusException.class, () -> ApiCheck.state(false, "不可读"));
        assertEquals(HttpStatus.CONFLICT, conflict.getStatusCode());
        assertEquals("不可读", conflict.getReason());

        ResponseStatusException conflictIf =
            assertThrows(ResponseStatusException.class, () -> ApiCheck.conflictIf(true, () -> "同名冲突"));
        assertEquals(HttpStatus.CONFLICT, conflictIf.getStatusCode());
        assertEquals("同名冲突", conflictIf.getReason());

        ResponseStatusException notFound =
            assertThrows(ResponseStatusException.class, () -> ApiCheck.notFoundIf(true, () -> "不存在"));
        assertEquals(HttpStatus.NOT_FOUND, notFound.getStatusCode());
        assertEquals("不存在", notFound.getReason());
    }

    @Test
    void valueGuardsReturnValuesOrThrowExpectedStatus() {
        Object payload = new Object();
        assertSame(payload, ApiCheck.body(payload));
        assertSame(payload, ApiCheck.notNull(payload, HttpStatus.SERVICE_UNAVAILABLE, "不可用"));
        assertEquals("abc", ApiCheck.notBlank(" abc ", "不能为空"));
        assertEquals("item", ApiCheck.found("item", "缺失"));
        assertEquals("opt", ApiCheck.found(Optional.of("opt"), () -> "缺失"));

        Object absent = null;
        ResponseStatusException emptyBody = assertThrows(ResponseStatusException.class, () -> ApiCheck.body(absent));
        assertEquals(HttpStatus.BAD_REQUEST, emptyBody.getStatusCode());
        assertEquals("请求体不能为空", emptyBody.getReason());

        ResponseStatusException unavailable = assertThrows(ResponseStatusException.class,
            () -> ApiCheck.notNull(absent, HttpStatus.SERVICE_UNAVAILABLE, "MCP 未启用"));
        assertEquals(HttpStatus.SERVICE_UNAVAILABLE, unavailable.getStatusCode());
        assertEquals("MCP 未启用", unavailable.getReason());

        ResponseStatusException blank =
            assertThrows(ResponseStatusException.class, () -> ApiCheck.notBlank("  ", "必填"));
        assertEquals(HttpStatus.BAD_REQUEST, blank.getStatusCode());
        assertEquals("必填", blank.getReason());

        ResponseStatusException missingVal =
            assertThrows(ResponseStatusException.class, () -> ApiCheck.found(absent, () -> "未找到"));
        assertEquals(HttpStatus.NOT_FOUND, missingVal.getStatusCode());
        assertEquals("未找到", missingVal.getReason());

        ResponseStatusException missingOpt =
            assertThrows(ResponseStatusException.class, () -> ApiCheck.found(Optional.empty(), "无记录"));
        assertEquals(HttpStatus.NOT_FOUND, missingOpt.getStatusCode());
        assertEquals("无记录", missingOpt.getReason());
    }
}
