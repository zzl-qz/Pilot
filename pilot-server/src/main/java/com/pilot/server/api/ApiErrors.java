package com.pilot.server.api;

import java.util.Map;

import org.springframework.http.HttpStatusCode;
import org.springframework.http.ResponseEntity;

/**
 * 接口错误响应的统一构造工具，固定输出 {"message": "提示语"} 结构。
 * 状态码由各控制器自行声明，此处仅负责组装响应体与兜底文案。
 */
public final class ApiErrors {

    public static final String MESSAGE = "message"; // 提示语字段名，前端按此键读取，不可变更
    public static final String FALLBACK = "请求失败"; // 异常未携带提示语时的兜底文案

    private ApiErrors() {
    }

    /** 按调用方声明的状态码构造统一错误响应，提示语为 null 时回落至 {@link #FALLBACK} */
    public static ResponseEntity<Map<String, String>> message(HttpStatusCode status, String message) {
        return ResponseEntity.status(status).body(Map.of(MESSAGE, text(message)));
    }

    private static String text(String message) {
        return message == null ? FALLBACK : message;
    }
}
