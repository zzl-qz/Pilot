package com.pilot.core.lint;

import com.pilot.kit.util.Copies;

import java.nio.file.Path;

/**
 * 在工作区根目录执行已拼装好的 lint 命令；正式运行走子进程，测试可注入假实现
 */
public interface LintRunner {

    /** 在指定工作区目录执行单条 lint 命令并限时返回退出码与输出 */
    LintResult run(Path workspace, String command, int timeoutSeconds);

    /**
     * lint 进程执行结果：记录退出码、裁剪后输出、是否超时及进程是否成功启动
     */
    record LintResult(int exitCode, String output, boolean timedOut, boolean started) {

        public LintResult {
            output = Copies.text(output);
        }

        /** 构造进程压根没能启动时的失败结果（started=false） */
        public static LintResult failedToStart(String message) {
            return new LintResult(-1, Copies.text(message), false, false);
        }
    }
}
