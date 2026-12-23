package com.pilot.core.workspace;

import com.pilot.kit.wire.ApiStatus;

/**
 * 请求的路径超出工作区安全边界异常
 */
@ApiStatus(value = 400, fallback = "文件路径超出工作区范围")
public class WorkspaceViolationException extends RuntimeException {

    public WorkspaceViolationException(String message) {
        super(message);
    }
}
