package com.pilot.core.session.model;

/**
 * 进程重启时被判定为中断的运行记录（附带 sessionId 供启动收敛逻辑补发 run.failed 事件）
 */
public record InterruptedRun(String runId, String sessionId) {
}
