package com.pilot.server.run;

import java.util.List;

import com.pilot.core.event.RunFailed;
import com.pilot.core.event.RunFailureCode;
import com.pilot.core.event.RunStarted;
import com.pilot.core.message.Attachment;
import com.pilot.core.session.SessionService;
import com.pilot.kit.util.Checks;

/**
 * HTTP 与定时器共用的已占位投递工具：调用前需先 {@code claimRun}，投递异常时确保释放槽位并补发失败事件。
 */
public final class RunSubmissionService {

    private RunSubmissionService() {
    }

    public static void start(SessionService sessions, RunStarter runs, String sessionId, String runId, String input,
        List<Attachment> attachments, List<Integer> imagePositions, TaskControlService.Requirements task,
        String skill) {
        start(sessions, runs, sessionId, runId, input,
            new RunStarter.StartOptions(attachments, imagePositions, task, skill, null));
    }

    public static void start(SessionService sessions, RunStarter runs, String sessionId, String runId, String input,
        RunStarter.StartOptions options) {
        RunStarter.StartOptions opts =
            options == null ? new RunStarter.StartOptions(List.of(), List.of(), null, null, null) : options;
        submit(sessions, runs, sessionId, runId,
            new RunStarted(input, opts.attachments(), opts.imagePositions(), opts.reasoningEffort()),
            () -> runs.start(sessionId, runId, input, opts));
    }

    public static void resume(SessionService sessions, RunStarter runs, String sessionId, String runId) {
        submit(sessions, runs, sessionId, runId, new RunStarted("（继续上一次未完成的任务）"), () -> runs.resume(sessionId, runId));
    }

    private static void submit(SessionService sessions, RunStarter runs, String sessionId, String runId,
        RunStarted started, Runnable action) {
        Checks.isNotNull(sessions, "SessionService 不能为空");
        Checks.isNotNull(runs, "RunStarter 不能为空");
        try {
            sessions.publish(sessionId, runId, started);
            action.run();
        } catch (RuntimeException e) {
            runs.abandon(runId);
            reportStartFailure(sessions, sessionId, runId, e);
            throw e;
        }
    }

    private static void reportStartFailure(SessionService sessions, String sessionId, String runId,
        RuntimeException cause) {
        try {
            sessions.publish(sessionId, runId,
                new RunFailed(RunFailureCode.START_FAILED, "启动失败：" + cause.getMessage(), true));
        } catch (RuntimeException reportingFailure) {
            // 回执失败不能盖过原始投递异常，也不能丢掉第二次失败的诊断信息
            if (reportingFailure != cause) cause.addSuppressed(reportingFailure);
        }
    }
}
