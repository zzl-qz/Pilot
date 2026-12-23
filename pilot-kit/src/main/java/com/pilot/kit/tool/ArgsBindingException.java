package com.pilot.kit.tool;

/**
 * 工具参数绑定与校验失败异常（错误消息面向模型与调用方，说明缺失字段、类型不符或越界原因）
 */
public class ArgsBindingException extends RuntimeException {

    public ArgsBindingException(String message) {
        super(message);
    }

    public ArgsBindingException(String message, Throwable cause) {
        super(message, cause);
    }
}
