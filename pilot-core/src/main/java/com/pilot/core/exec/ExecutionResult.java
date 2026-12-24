package com.pilot.core.exec;

/**
 * 受控命令的执行结果：记录退出码（无法启动时为 -1）、合并输出、超时/截断标记、后端与隔离级别及错误信息。
 */
public record ExecutionResult(int exitCode, String output, boolean timedOut, boolean truncated, String backend,
        ExecutionIsolation isolation, String error) {

    /** 兜底把空字符串字段规整为非空，避免调用方判空踩坑 */
    public ExecutionResult {
        output = output == null ? "" : output;
        backend = backend == null ? "" : backend;
        isolation = isolation == null ? ExecutionIsolation.LOCAL : isolation;
        error = error == null ? "" : error;
    }

    /** 无启动错误、未超时且退出码为 0 才算执行成功 */
    public boolean ok() {
        return error.isEmpty() && !timedOut && exitCode == 0;
    }

    /** 构造进程启动前就失败的结果（退出码统一记为 -1） */
    public static ExecutionResult failure(String backend, ExecutionIsolation isolation, String error) {
        return new ExecutionResult(-1, "", false, false, backend, isolation, error);
    }
}
