package com.pilot.server.run;

import java.util.List;

import com.pilot.core.event.RunFailed;
import com.pilot.core.event.RunFailureCode;
import com.pilot.core.event.RunStarted;
import com.pilot.core.message.Attachment;
import com.pilot.core.session.SessionService;
import com.pilot.kit.util.Checks;

/**
 * 网页发起和定时启动的任务都从这里提交。调用前先用 {@code claimRun} 占住会话，提交失败由这里释放。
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

    /** 用本轮实际采用的附件、图片位置和推理强度发开始消息，随后再启动执行。 */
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

    /** 先通知界面任务开始了，投递失败时释放占用，再补一条失败消息。 */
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

    /** 报告失败时也可能遇到存储异常，附在原异常上，保留真正的启动失败原因。 */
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
