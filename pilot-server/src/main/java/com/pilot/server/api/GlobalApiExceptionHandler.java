package com.pilot.server.api;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.InvalidPathException;
import java.sql.SQLException;
import java.time.DateTimeException;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.NoSuchElementException;

import jakarta.servlet.http.HttpServletResponse;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.http.converter.HttpMessageNotWritableException;
import org.springframework.web.ErrorResponse;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.MissingServletRequestParameterException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;
import org.springframework.web.context.request.async.AsyncRequestNotUsableException;
import org.springframework.web.context.request.async.AsyncRequestTimeoutException;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import org.springframework.web.multipart.MaxUploadSizeExceededException;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.resource.NoResourceFoundException;

import com.pilot.core.session.SessionService;
import com.pilot.kit.wire.ApiStatus;

/** Convert request and validation failures to stable JSON without exception details. */
@RestControllerAdvice
public class GlobalApiExceptionHandler {
    private static final Logger log = LoggerFactory.getLogger(GlobalApiExceptionHandler.class);

    @ExceptionHandler(ResponseStatusException.class)
    public ResponseEntity<Map<String, Object>> responseStatus(ResponseStatusException exception) {
        if (isEventStreamOrCommitted(currentResponse())) {
            return null;
        }
        HttpStatusCode code = exception.getStatusCode();
        HttpStatus resolved = HttpStatus.resolve(code.value());
        String error = resolved == null ? String.valueOf(code.value()) : resolved.getReasonPhrase();
        String message =
            exception.getReason() == null || exception.getReason().isBlank() ? error : exception.getReason();
        return ResponseEntity.status(code).body(Map.of("status", code.value(), "error", error, "message", message));
    }

    @ExceptionHandler(NoResourceFoundException.class)
    public ResponseEntity<Map<String, Object>> notFound(NoResourceFoundException exception) {
        return response(HttpStatus.NOT_FOUND, "请求的资源不存在");
    }

    @ExceptionHandler(MaxUploadSizeExceededException.class)
    public ResponseEntity<Map<String, Object>> payloadTooLarge(MaxUploadSizeExceededException exception) {
        return response(HttpStatus.PAYLOAD_TOO_LARGE, "上传内容超过大小限制");
    }

    @ExceptionHandler(NoSuchElementException.class)
    public ResponseEntity<Map<String, Object>> missingElement(NoSuchElementException exception) {
        if ("No value present".equals(exception.getMessage())) {
            log.error("未处理的空值访问异常", exception);
            return response(HttpStatus.INTERNAL_SERVER_ERROR, "服务器处理请求失败");
        }
        return response(HttpStatus.NOT_FOUND, fallbackMessage(exception.getMessage(), "请求的资源不存在"));
    }

    @ExceptionHandler({SessionService.HistoryChangedException.class, IllegalStateException.class})
    public ResponseEntity<Map<String, Object>> conflict(RuntimeException exception) {
        if (isEventStreamOrCommitted(currentResponse())) {
            return null;
        }
        if (exception instanceof StructuredConflict structured) {
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("status", HttpStatus.CONFLICT.value());
            body.put("error", HttpStatus.CONFLICT.getReasonPhrase());
            body.put("code", structured.code());
            body.put("message", fallbackMessage(exception.getMessage(), "数据已变化或当前状态不允许"));
            Map<String, Object> fields = structured.fields();
            if (fields != null) {
                body.putAll(fields);
            }
            return ResponseEntity.status(HttpStatus.CONFLICT).body(body);
        }
        if (hasCause(exception, SQLException.class)) {
            log.error("数据库操作异常", exception);
            return response(HttpStatus.INTERNAL_SERVER_ERROR, "服务器处理请求失败");
        }
        log.debug("接口状态冲突: {}", exception.getMessage());
        return response(HttpStatus.CONFLICT, fallbackMessage(exception.getMessage(), "数据已变化或当前状态不允许"));
    }

    @ExceptionHandler(UncheckedIOException.class)
    public ResponseEntity<Map<String, Object>> ioUnavailable(UncheckedIOException exception) {
        log.warn("接口 IO 操作失败: {}", exception.getMessage(), exception);
        String message = exception.getMessage();
        Throwable cause = exception.getCause();
        // 避免单参 new UncheckedIOException(ioe) 直接把底层异常类名与本机路径暴露给客户端
        if (cause != null && cause.toString().equals(message)) {
            message = null;
        }
        return response(HttpStatus.SERVICE_UNAVAILABLE, fallbackMessage(message, "存储或文件操作失败，请稍后重试"));
    }

    @ExceptionHandler({MethodArgumentTypeMismatchException.class, MissingServletRequestParameterException.class,
        HttpMessageNotReadableException.class, MethodArgumentNotValidException.class})
    public ResponseEntity<Map<String, Object>> malformedRequest(Exception exception) {
        for (Throwable cause = exception.getCause(); cause != null; cause = cause.getCause()) {
            if (cause instanceof ResponseStatusException statusException) {
                return responseStatus(statusException);
            }
        }
        return response(HttpStatus.BAD_REQUEST, "请求参数或请求体格式不正确");
    }

    @ExceptionHandler({IllegalArgumentException.class, InvalidPathException.class, DateTimeException.class})
    public ResponseEntity<Map<String, Object>> invalidArgument(RuntimeException exception) {
        String message = exception instanceof InvalidPathException pathException ? pathException.getReason()
            : exception.getMessage();
        return response(HttpStatus.BAD_REQUEST, fallbackMessage(message, "请求参数不合法"));
    }

    @ExceptionHandler({AsyncRequestNotUsableException.class, AsyncRequestTimeoutException.class})
    public void disconnected(Exception exception) {
        // SSE/长连接对端主动断开或异步超时，不向 text/event-stream 写 JSON 响应体也不刷异常堆栈。
    }

    @ExceptionHandler(HttpMessageNotWritableException.class)
    public ResponseEntity<Map<String, Object>> messageNotWritable(HttpMessageNotWritableException exception,
        HttpServletResponse response) {
        if (isEventStreamOrCommitted(response) || isEventStreamPresetFailure(exception)) {
            // SSE 异步连接中断触发容器 /error 分发时，响应已预设为 text/event-stream 或已提交，不可再写 JSON 错误体。
            log.debug("忽略已提交或 SSE 响应上的错误体写入失败: {}", exception.getMessage());
            return null;
        }
        log.error("响应序列化失败", exception);
        return response(HttpStatus.INTERNAL_SERVER_ERROR, "服务器处理请求失败");
    }

    @ExceptionHandler(StackOverflowError.class)
    public ResponseEntity<Map<String, Object>> stackOverflow(StackOverflowError error) {
        if (isEventStreamOrCommitted(currentResponse())) {
            log.error("SSE 或已提交响应触发栈溢出，跳过 JSON 错误输出", error);
            return null;
        }
        log.error("接口处理触发栈溢出", error);
        return response(HttpStatus.INTERNAL_SERVER_ERROR, "服务器处理请求失败");
    }

    @ExceptionHandler(Exception.class)
    public ResponseEntity<Map<String, Object>> fallback(Exception exception) {
        HttpServletResponse current = currentResponse();
        if (isEventStreamOrCommitted(current)) {
            if (hasCause(exception, IOException.class)) {
                log.debug("SSE 或已提交响应连接中断，跳过 JSON 错误输出: {}", exception.getMessage());
            } else {
                log.warn("SSE 或已提交响应发生异常，跳过 JSON 错误输出", exception);
            }
            return null;
        }
        ApiStatus declared = findApiStatus(exception);
        if (declared != null) {
            return annotatedResponse(declared, exception.getMessage());
        }
        if (exception instanceof ErrorResponse errorResponse) {
            HttpStatusCode code = errorResponse.getStatusCode();
            HttpStatus resolved = HttpStatus.resolve(code.value());
            String error = resolved == null ? String.valueOf(code.value()) : resolved.getReasonPhrase();
            String detail = errorResponse.getBody().getDetail();
            String message = detail == null || detail.isBlank() ? error : detail;
            return ResponseEntity.status(code).body(Map.of("status", code.value(), "error", error, "message", message));
        }
        log.error("未处理的接口异常", exception);
        return response(HttpStatus.INTERNAL_SERVER_ERROR, "服务器处理请求失败");
    }

    private static ApiStatus findApiStatus(Throwable exception) {
        for (Class<?> type = exception.getClass(); type != null && type != Object.class; type = type.getSuperclass()) {
            ApiStatus status = type.getAnnotation(ApiStatus.class);
            if (status != null) {
                return status;
            }
        }
        return null;
    }

    private static ResponseEntity<Map<String, Object>> annotatedResponse(ApiStatus declared, String rawMessage) {
        HttpStatus resolved = HttpStatus.resolve(declared.value());
        HttpStatusCode code = resolved != null ? resolved : HttpStatusCode.valueOf(declared.value());
        String error = resolved == null ? String.valueOf(declared.value()) : resolved.getReasonPhrase();
        String defaultFallback = declared.fallback().isBlank() ? error : declared.fallback();
        String message = fallbackMessage(rawMessage, defaultFallback);
        return ResponseEntity.status(code).body(Map.of("status", code.value(), "error", error, "message", message));
    }

    private static HttpServletResponse currentResponse() {
        var attributes = RequestContextHolder.getRequestAttributes();
        return attributes instanceof ServletRequestAttributes servlet ? servlet.getResponse() : null;
    }

    private static boolean isEventStreamOrCommitted(HttpServletResponse response) {
        if (response == null) {
            return false;
        }
        if (response.isCommitted()) {
            return true;
        }
        String contentType = response.getContentType();
        return contentType != null
            && contentType.toLowerCase(Locale.ROOT).startsWith(MediaType.TEXT_EVENT_STREAM_VALUE);
    }

    private static boolean isEventStreamPresetFailure(HttpMessageNotWritableException exception) {
        String message = exception.getMessage();
        return message != null && message.toLowerCase(Locale.ROOT).contains(MediaType.TEXT_EVENT_STREAM_VALUE);
    }

    private static boolean hasCause(Throwable error, Class<? extends Throwable> type) {
        for (Throwable current = error; current != null; current = current.getCause()) {
            if (type.isInstance(current)) {
                return true;
            }
        }
        return false;
    }

    private static String fallbackMessage(String message, String fallback) {
        return message == null || message.isBlank() ? fallback : message;
    }

    private static ResponseEntity<Map<String, Object>> response(HttpStatus status, String message) {
        if (isEventStreamOrCommitted(currentResponse())) {
            return null;
        }
        return ResponseEntity.status(status)
            .body(Map.of("status", status.value(), "error", status.getReasonPhrase(), "message", message));
    }
}
