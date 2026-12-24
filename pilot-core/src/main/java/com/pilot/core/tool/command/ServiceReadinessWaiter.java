package com.pilot.core.tool.command;

import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

import com.pilot.core.tool.command.ServiceHarness.ManagedService;
import com.pilot.core.tool.command.ServiceHarness.ServiceInfo;
import com.pilot.core.tool.command.ServiceHarness.ServiceOutcome;
import com.pilot.core.tool.command.ServiceHarness.ServiceStatus;

import lombok.extern.slf4j.Slf4j;

/**
 * 受管服务运行态轮询与快照协作器：负责有界指数退避就绪探活、进程早退快返、日志实际端口采纳、终止回收与实时状态快照
 */
@Slf4j
class ServiceReadinessWaiter {

    static final int FAILURE_TAIL_CHARS = 4_000; // 失败或查询状态时读取的日志尾部字符上限
    static final int FAILURE_TAIL_LINES = 15; // 早退或超时失败时保留的日志尾部行数上限

    private final CommandTaskManager taskManager; // 底层后台命令任务管理器
    private final ServiceReadinessProbe probe; // 回环 HTTP/TCP/日志就绪探活器
    private final long initialPollMs; // 首次轮询退避间隔毫秒数
    private final long maxPollMs; // 最大轮询退避间隔毫秒数
    private final long startupGraceMs; // 无探活条件时的启动宽限期毫秒数
    private final long stopWaitMs; // 停止服务后等待进程退出的最长时间
    private final BooleanSupplier closedSupplier; // 服务管理器是否已关闭的查询回调
    private final Consumer<ManagedService> onCancelledRemove; // 服务因中断终止时移除登记表的回调

    ServiceReadinessWaiter(CommandTaskManager taskManager, ServiceReadinessProbe probe, long initialPollMs,
        long maxPollMs, long startupGraceMs, long stopWaitMs, BooleanSupplier closedSupplier,
        Consumer<ManagedService> onCancelledRemove) {
        this.taskManager = taskManager;
        this.probe = probe;
        this.initialPollMs = initialPollMs;
        this.maxPollMs = maxPollMs;
        this.startupGraceMs = startupGraceMs;
        this.stopWaitMs = stopWaitMs;
        this.closedSupplier = closedSupplier;
        this.onCancelledRemove = onCancelledRemove;
    }

    // 按指数退避轮询等待服务就绪；遇到线程中断、服务被取消/替换、进程早退或超时，立刻收尾返回
    ServiceOutcome awaitReadiness(ManagedService service, ServiceReadinessProbe.ProbeSpec spec, int timeoutSeconds) {
        // 无探活条件时只等短暂的启动宽限期确认进程没秒退，否则按完整就绪超时计时
        long timeoutMs = spec.hasAny() ? TimeUnit.SECONDS.toMillis(timeoutSeconds) : startupGraceMs;
        long deadlineNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs);
        long pollMs = initialPollMs;
        int maxIterations = (int)Math.max(2L, (timeoutMs / Math.max(1L, initialPollMs)) + 16L);
        var patternTracker = new ServiceReadinessProbe.PatternTracker(spec.getReadyPattern());
        String[] lastProbeReason = {""};

        // 每次迭代按顺序检查：线程中断 -> 取消/关闭 -> 进程早退 -> 本轮探活 -> 退避休眠
        for (int iteration = 0; iteration < maxIterations; iteration++) {
            if (Thread.currentThread().isInterrupted()) {
                Thread.currentThread().interrupt();
                return terminateAndFail(service, ServiceStatus.STOPPED, "就绪等待被中断，已终止服务", "等待服务就绪时被中断，已终止服务");
            }
            if (service.isCancelled() || closedSupplier.getAsBoolean()) {
                return ServiceOutcome.error(snapshot(service), "服务在就绪前已被取消或替换", "");
            }
            ServiceOutcome exited = checkEarlyExit(service);
            if (exited != null) {
                return exited;
            }

            // 执行一轮探活（通过则直接返回 READY），未就绪且未超时则按 1.5 倍退避睡一觉
            long remainingMs = TimeUnit.NANOSECONDS.toMillis(deadlineNanos - System.nanoTime());
            ServiceOutcome stepOutcome =
                evaluateReadinessStep(service, spec, patternTracker, remainingMs, lastProbeReason);
            if (stepOutcome != null) {
                return stepOutcome;
            }
            if (remainingMs <= 0L) {
                break;
            }
            if (!ServiceReadinessProbe.sleepBounded(Math.min(pollMs, Math.max(1L, remainingMs)))) {
                Thread.currentThread().interrupt();
                return terminateAndFail(service, ServiceStatus.STOPPED, "就绪等待被中断，已终止服务", "等待服务就绪时被中断，已终止服务");
            }
            pollMs = Math.min(maxPollMs, (long)Math.ceil(pollMs * 1.5));
        }

        // 超时仍未就绪：主动杀掉整棵进程树，避免留下半死不活的僵尸监听服务
        String probeNote = lastProbeReason[0].isBlank() ? "" : "（" + lastProbeReason[0] + "）";
        String reason = "就绪探活超时（" + timeoutSeconds + " 秒）" + probeNote + "，已自动终止进程树";
        return terminateAndFail(service, ServiceStatus.TIMED_OUT, reason,
            "服务 \"" + service.getBase().name() + "\" " + reason);
    }

    // 停止底层后台任务并等待进程退出；若此前已是 FAILED / TIMED_OUT 终态则保留原失败原因不覆盖
    void stopTaskAndWait(ManagedService service, String reason) {
        if (service == null) {
            return;
        }
        ServiceReadinessProbe.stopTaskAndWait(taskManager, service.getBase().sessionId(), service.getBase().taskId(),
            stopWaitMs);
        if (service.getStatus() != ServiceStatus.FAILED && service.getStatus() != ServiceStatus.TIMED_OUT) {
            service.setStatus(ServiceStatus.STOPPED);
            service.setDetail(reason == null ? "已停止" : reason);
        }
    }

    // 读取服务当前实时快照；如果原本登记为活跃态但底层进程已悄悄退出，在这里同步修正为 STOPPED 或 FAILED
    ServiceInfo snapshot(ManagedService service) {
        CommandTaskManager.Task task = null;
        try {
            task = taskManager.get(service.getBase().sessionId(), service.getBase().taskId());
        } catch (RuntimeException e) {
            log.debug("读取受管服务 {} 快照失败：{}", service.getBase().taskId(), e.getMessage());
        }
        ServiceStatus currentStatus = service.getStatus();
        String detail = service.getDetail();
        Long pid = task == null ? null : task.pid();
        Integer exitCode = task == null ? null : task.exitCode();

        // 进程还在跑、记录查不到或本身已处终态时直接返回，无需改写状态
        if (task == null || CommandToolSupport.running(task) || !ServiceHarness.isActiveStatus(currentStatus)) {
            return service.getBase().withRuntime(currentStatus, pid, exitCode, detail);
        }
        currentStatus =
            CommandTaskStatus.CANCELLED.is(task.status()) || CommandTaskStatus.INTERRUPTED.is(task.status())
                ? ServiceStatus.STOPPED : ServiceStatus.FAILED;
        detail = task.reason().isBlank() ? "进程已退出（退出码: " + task.exitCode() + "）" : task.reason();
        service.setStatus(currentStatus);
        service.setDetail(detail);
        return service.getBase().withRuntime(currentStatus, pid, exitCode, detail);
    }

    // 检查服务进程是否在就绪前提前退出，退出则立刻标为 FAILED 并捞取最近 15 行尾日志返回
    private ServiceOutcome checkEarlyExit(ManagedService service) {
        CommandTaskManager.Task task = taskManager.get(service.getBase().sessionId(), service.getBase().taskId());
        if (task != null && CommandToolSupport.running(task)) {
            return null;
        }
        service.setStatus(ServiceStatus.FAILED);
        String exitDetail = task == null ? "进程记录不存在"
            : "进程在就绪前提前退出（退出码: " + task.exitCode() + (task.reason().isBlank() ? "" : "，" + task.reason()) + "）";
        service.setDetail(exitDetail);
        return ServiceOutcome.error(snapshot(service), "服务 \"" + service.getBase().name() + "\" " + exitDetail,
            ServiceLaunchPlanner.readLogTail(taskManager, service.getBase().sessionId(), service.getBase().taskId(),
                FAILURE_TAIL_CHARS, FAILURE_TAIL_LINES));
    }

    // 执行单轮探活判定：无探活条件走宽限期后判 RUNNING；有探活条件时兼顾日志实际端口采纳与 SSRF 拦截
    private ServiceOutcome evaluateReadinessStep(ManagedService service, ServiceReadinessProbe.ProbeSpec spec,
        ServiceReadinessProbe.PatternTracker patternTracker, long remainingMs, String[] lastProbeReason) {
        // 未配置端口/URL/日志匹配条件：只要稳过启动宽限期没崩溃就算 RUNNING
        if (!spec.hasAny()) {
            if (remainingMs > 0L) {
                return null;
            }
            service.setStatus(ServiceStatus.RUNNING);
            service.setDetail("进程已启动并运行中");
            return ServiceOutcome.ok(snapshot(service), "服务 \"" + service.getBase().name() + "\" 已启动",
                ServiceLaunchPlanner.readLogTail(taskManager, service.getBase().sessionId(), service.getBase().taskId(),
                    FAILURE_TAIL_CHARS, 0));
        }

        // 调用探活并顺便从日志识别服务自行换绑的实际端口（例如 Vite/Spring 遇到冲突自动跳口）
        ServiceLaunchPlanner.AdoptedPort step = ServiceLaunchPlanner.evaluateWithActualPort(probe, taskManager,
            service.getBase().sessionId(), service.getBase().taskId(), spec, patternTracker, remainingMs);
        ServiceReadinessProbe.ProbeResult result = step.getResult();
        if (result.getState() == ServiceReadinessProbe.ProbeState.SSRF_REJECTED) {
            return terminateAndFail(service, ServiceStatus.FAILED, result.getReason(), result.getReason());
        }
        if (result.getState() == ServiceReadinessProbe.ProbeState.READY) {
            boolean adopted = step.getPort() > 0;
            if (adopted) {
                service.setBase(service.getBase().withEndpoint(step.getPort(), step.getUrl(), step.getReadyCheck()));
            }
            service.setStatus(ServiceStatus.READY);
            service.setDetail(adopted ? "就绪探活通过（已从日志识别实际监听端口 " + step.getPort() + "）" : "就绪探活通过");
            String okMsg = adopted ? "服务 \"" + service.getBase().name() + "\" 已就绪（实际端口 " + step.getPort() + "）"
                : "服务 \"" + service.getBase().name() + "\" 已就绪";
            return ServiceOutcome.ok(snapshot(service), okMsg, "");
        }
        if (!result.getReason().isBlank()) {
            lastProbeReason[0] = result.getReason();
        }
        return null;
    }

    // 统一收尾失败/超时/中断场景：置取消标志、停进程树、回写终态并附带失败尾日志
    private ServiceOutcome terminateAndFail(ManagedService service, ServiceStatus terminalStatus, String reason,
        String message) {
        service.setCancelled(true);
        stopTaskAndWait(service, reason);
        service.setStatus(terminalStatus);
        service.setDetail(reason);
        if (terminalStatus != ServiceStatus.TIMED_OUT && terminalStatus != ServiceStatus.FAILED) {
            onCancelledRemove.accept(service);
        }
        return ServiceOutcome.error(snapshot(service), message, ServiceLaunchPlanner.readLogTail(taskManager,
            service.getBase().sessionId(), service.getBase().taskId(), FAILURE_TAIL_CHARS, FAILURE_TAIL_LINES));
    }
}
