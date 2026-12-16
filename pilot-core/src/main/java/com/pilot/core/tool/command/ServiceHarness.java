package com.pilot.core.tool.command;

import java.io.IOException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.function.Predicate;
import java.util.function.Supplier;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.pilot.core.exec.SandboxMode;
import com.pilot.core.workspace.PathValidator;
import com.pilot.kit.util.Checks;

/**
 * 受管本地服务生命周期引擎：负责在安全边界内启动本地开发/测试服务、分配防冲突回环端口、
 * 执行有界退避就绪探活、早退快返，以及按会话/运行自动回收整棵进程树。
 */
public final class ServiceHarness implements AutoCloseable {
    private static final Logger LOGGER = LoggerFactory.getLogger(ServiceHarness.class);

    public static final int DEFAULT_MAX_SERVICES_PER_SESSION = 6;
    public static final int DEFAULT_MAX_RESTARTS_PER_RUN_NAME = 5;
    public static final int DEFAULT_READY_TIMEOUT_SECONDS = 30;
    public static final int MAX_READY_TIMEOUT_SECONDS = 120;
    public static final int DEFAULT_LOG_LIMIT = 8_000;
    public static final int MAX_LOG_LIMIT = 32_000;

    private static final long INITIAL_POLL_INTERVAL_MS = 150L;
    private static final long MAX_POLL_INTERVAL_MS = 500L;
    private static final long STARTUP_GRACE_MS = 200L;
    private static final long STOP_WAIT_TIMEOUT_MS = 3_000L;
    private static final int FAILURE_TAIL_CHARS = 4_000;
    private static final int MAX_RETAINED_SERVICES = 64;

    public enum ServiceStatus {
        STARTING, READY, RUNNING, STOPPED, FAILED, TIMED_OUT
    }

    public record StartRequest(String sessionId, String runId, String name, String command, PathValidator paths,
        String workdir, Integer port, boolean autoPort, String portEnv, Map<String, String> env, String readyUrl,
        Integer readyPort, String readyPattern, Integer readyTimeoutSeconds, BooleanSupplier sandboxEnabled,
        Supplier<SandboxMode> sandboxMode) {
        public StartRequest {
            env = env == null ? Map.of() : Map.copyOf(env);
        }
    }

    public record ServiceInfo(String sessionId, String runId, String name, String taskId, String command,
        String workdir, ServiceStatus status, Long pid, Integer exitCode, Integer port, String portEnv, String url,
        String readyCheck, Instant startedAt, String detail) {
        ServiceInfo withRuntime(ServiceStatus nextStatus, Long nextPid, Integer nextExit, String nextDetail) {
            return new ServiceInfo(sessionId, runId, name, taskId, command, workdir, nextStatus, nextPid, nextExit,
                port, portEnv, url, readyCheck, startedAt, nextDetail);
        }
    }

    public record ServiceOutcome(boolean ok, ServiceInfo service, String message, String logTail) {
        static ServiceOutcome ok(ServiceInfo service, String message, String logTail) {
            return new ServiceOutcome(true, service, message == null ? "" : message, logTail == null ? "" : logTail);
        }

        static ServiceOutcome error(ServiceInfo service, String message, String logTail) {
            return new ServiceOutcome(false, service, message == null ? "服务操作失败" : message,
                logTail == null ? "" : logTail);
        }
    }

    public record ServiceLogs(boolean ok, String name, String taskId, long offset, long nextOffset, String text,
        boolean eof, boolean truncated, String error) {
        static ServiceLogs error(String message) {
            return new ServiceLogs(false, "", "", 0L, 0L, "", true, false, message);
        }
    }

    private record ServiceKey(String sessionId, String name) {
    }

    private record RestartKey(String sessionId, String runId, String name) {
    }

    private record SlotReservation(ManagedService previous, String error) {
    }

    private static final class ManagedService {
        private final ServiceInfo base;
        private volatile ServiceStatus status;
        private volatile String detail;
        private volatile boolean cancelled;

        private ManagedService(ServiceInfo base) {
            this.base = base;
            this.status = base.status();
            this.detail = base.detail() == null ? "" : base.detail();
        }
    }

    private final CommandTaskManager taskManager;
    private final int maxServicesPerSession;
    private final int maxRestartsPerRunName;
    private final long initialPollMs;
    private final long maxPollMs;
    private final long startupGraceMs;
    private final long stopWaitMs;
    private final Object lock = new Object();
    private final Map<ServiceKey, ManagedService> services = new ConcurrentHashMap<>();
    private final Map<RestartKey, Integer> restartCounts = new ConcurrentHashMap<>();
    private final ServiceReadinessProbe probe = new ServiceReadinessProbe();
    private volatile boolean closed;

    public ServiceHarness(CommandTaskManager taskManager) {
        this(taskManager, DEFAULT_MAX_SERVICES_PER_SESSION, DEFAULT_MAX_RESTARTS_PER_RUN_NAME, INITIAL_POLL_INTERVAL_MS,
            MAX_POLL_INTERVAL_MS, STARTUP_GRACE_MS, STOP_WAIT_TIMEOUT_MS);
    }

    ServiceHarness(CommandTaskManager taskManager, int maxServicesPerSession, int maxRestartsPerRunName,
        long initialPollMs, long maxPollMs, long startupGraceMs, long stopWaitMs) {
        this.taskManager = Objects.requireNonNull(taskManager, "taskManager must not be null");
        Checks.isTrue(maxServicesPerSession >= 1 && maxRestartsPerRunName >= 0,
            () -> new IllegalArgumentException("Invalid service harness limits"));
        Checks.isTrue(initialPollMs >= 10 && maxPollMs >= initialPollMs && startupGraceMs >= 0 && stopWaitMs >= 100,
            () -> new IllegalArgumentException("Invalid service harness polling settings"));
        this.maxServicesPerSession = maxServicesPerSession;
        this.maxRestartsPerRunName = maxRestartsPerRunName;
        this.initialPollMs = initialPollMs;
        this.maxPollMs = maxPollMs;
        this.startupGraceMs = startupGraceMs;
        this.stopWaitMs = stopWaitMs;
    }

    /** 启动受管本地服务并执行有界就绪探活。同名服务先停旧实例（幂等替换）。 */
    public ServiceOutcome start(StartRequest request) {
        ServiceReadinessProbe.ValidatedStart validated = ServiceReadinessProbe.validateStartRequest(request);
        if (validated.error() != null) {
            return ServiceOutcome.error(null, validated.error(), "");
        }
        SlotReservation slot = reserveStartSlot(validated.sessionId(), validated.runId(), validated.name());
        if (slot.error() != null) {
            return ServiceOutcome.error(null, slot.error(), "");
        }
        if (slot.previous() != null) {
            stopTaskAndWait(slot.previous(), "同名服务重新启动，已替换旧实例");
        }
        return launchAndAwait(validated);
    }

    private SlotReservation reserveStartSlot(String sessionId, String runId, String name) {
        ServiceKey key = new ServiceKey(sessionId, name);
        RestartKey restartKey = new RestartKey(sessionId, runId, name);
        synchronized (lock) {
            if (closed) {
                return new SlotReservation(null, "服务管理器已关闭，无法启动新服务");
            }
            int previousStarts = restartCounts.getOrDefault(restartKey, 0);
            if (previousStarts > maxRestartsPerRunName) {
                return new SlotReservation(null,
                    "服务 \"" + name + "\" 在当前运行中已重启 " + maxRestartsPerRunName + " 次，达到防风暴上限，已阻止继续重启。请先排查日志根因后再处理。");
            }
            if (countActiveServicesLocked(sessionId, name) >= maxServicesPerSession) {
                return new SlotReservation(null,
                    "当前会话运行中的受管服务已达上限（" + maxServicesPerSession + " 个）；请先停止不再需要的服务再启动新服务。");
            }
            ManagedService previous = services.remove(key);
            if (previous != null) {
                previous.cancelled = true;
            }
            restartCounts.put(restartKey, previousStarts + 1);
            return new SlotReservation(previous, null);
        }
    }

    private ServiceOutcome launchAndAwait(ServiceReadinessProbe.ValidatedStart v) {
        Integer resolvedPort;
        try {
            resolvedPort = ServiceReadinessProbe.resolveServicePort(v.request().port(), v.request().autoPort());
        } catch (IOException | IllegalStateException e) {
            return ServiceOutcome.error(null, e.getMessage(), "");
        }
        ServiceReadinessProbe.ValidatedReadyUrl validatedReadyUrl;
        try {
            validatedReadyUrl =
                ServiceReadinessProbe.resolveRuntimeReadyUrl(v.rawReadyUrl(), v.portEnv(), resolvedPort);
        } catch (IllegalArgumentException e) {
            return ServiceOutcome.error(null, e.getMessage(), "");
        }
        Integer effectiveReadyPort = v.request().readyPort();
        if (effectiveReadyPort == null && validatedReadyUrl == null && v.readyPattern() == null
            && resolvedPort != null) {
            effectiveReadyPort = resolvedPort;
        }
        var spec = new ServiceReadinessProbe.ProbeSpec(validatedReadyUrl, effectiveReadyPort, v.readyPattern(),
            v.rawReadyPattern());

        Map<String, String> injectedEnv = new LinkedHashMap<>(v.request().env());
        String injectedPortEnv = resolvedPort == null ? null : v.portEnv();
        if (resolvedPort != null) {
            injectedEnv.put(v.portEnv(), String.valueOf(resolvedPort));
        }
        RunCommandTool.CommandLaunch launch = v.launcher().launchForService(v.prepared(), injectedEnv);
        if (launch.builder() == null) {
            return ServiceOutcome.error(null, launch.label(), "");
        }
        if (closed) {
            return ServiceOutcome.error(null, "服务管理器已关闭，无法启动新服务", "");
        }
        CommandTaskManager.Task task;
        try {
            task = taskManager.start(v.sessionId(), String.join(" ", v.prepared().displayTokens()), launch.builder(),
                true, 0L, null, false, v.prepared().stdinText());
        } catch (RuntimeException e) {
            return ServiceOutcome.error(null, "启动服务进程失败：" + RunCommandTool.redact(String.valueOf(e.getMessage())), "");
        }
        Integer displayPort = ServiceReadinessProbe.displayPortOf(resolvedPort, validatedReadyUrl, effectiveReadyPort);
        String serviceUrl = ServiceReadinessProbe.computeServiceUrl(validatedReadyUrl, displayPort);
        boolean live = CommandToolSupport.running(task);
        ServiceInfo initialInfo = new ServiceInfo(v.sessionId(), v.runId(), v.name(), task.taskId(), task.command(),
            task.workdir(), live ? ServiceStatus.STARTING : ServiceStatus.FAILED, task.pid(), task.exitCode(),
            displayPort, injectedPortEnv, serviceUrl, spec.describe(), task.startedAt(), live ? "" : task.reason());
        if (!live) {
            return ServiceOutcome.error(initialInfo,
                "服务 \"" + v.name() + "\" 启动失败" + (task.reason().isBlank() ? "" : "：" + task.reason()),
                readTail(v.sessionId(), task.taskId(), FAILURE_TAIL_CHARS));
        }
        ManagedService service = new ManagedService(initialInfo);
        String registerError = registerLiveService(service);
        if (registerError != null) {
            return ServiceOutcome.error(null, registerError, "");
        }
        return awaitReadiness(service, spec, v.readyTimeoutSeconds());
    }

    private String registerLiveService(ManagedService service) {
        ManagedService raced = null;
        String rejectReason = null;
        ServiceKey key = new ServiceKey(service.base.sessionId(), service.base.name());
        synchronized (lock) {
            if (closed) {
                service.cancelled = true;
                rejectReason = "服务管理器已关闭，新启动的服务已回收";
            } else if (countActiveServicesLocked(key.sessionId(), key.name()) >= maxServicesPerSession) {
                service.cancelled = true;
                rejectReason = "当前会话运行中的受管服务已达上限（" + maxServicesPerSession + " 个）；请先停止不再需要的服务再启动新服务。";
            } else {
                pruneInactiveLocked();
                raced = services.put(key, service);
                if (raced != null) {
                    raced.cancelled = true;
                }
            }
        }
        if (rejectReason != null) {
            stopTaskAndWait(service, rejectReason);
            return rejectReason;
        }
        if (raced != null) {
            stopTaskAndWait(raced, "并发启动覆盖旧实例");
        }
        return null;
    }

    /** 查询单个受管服务的实时状态（刷新底层进程存活态，崩溃即刻可见）。 */
    public ServiceOutcome status(String sessionId, String name) {
        ServiceKey key = validKey(sessionId, name);
        if (key == null) {
            return ServiceOutcome.error(null, "会话或服务名参数无效", "");
        }
        ManagedService service = services.get(key);
        if (service == null) {
            return ServiceOutcome.error(null, "当前会话没有名为 \"" + key.name() + "\" 的受管服务", "");
        }
        ServiceInfo info = snapshot(service);
        String tail = readTail(key.sessionId(), service.base.taskId(), FAILURE_TAIL_CHARS);
        String msg = isActiveStatus(info.status()) ? "服务运行中"
            : (info.detail().isBlank() ? "服务已结束（" + info.status() + "）" : info.detail());
        return ServiceOutcome.ok(info, msg, tail);
    }

    /** 读取指定受管服务的增量脱敏日志。 */
    public ServiceLogs logs(String sessionId, String name, long offset, int limit) {
        ServiceKey key = validKey(sessionId, name);
        if (key == null) {
            return ServiceLogs.error("会话或服务名参数无效");
        }
        if (offset < 0) {
            return ServiceLogs.error("日志 offset 必须非负");
        }
        ManagedService service = services.get(key);
        if (service == null) {
            return ServiceLogs.error("当前会话没有名为 \"" + key.name() + "\" 的受管服务");
        }
        int boundedLimit = Math.max(1, Math.min(limit <= 0 ? DEFAULT_LOG_LIMIT : limit, MAX_LOG_LIMIT));
        CommandTaskManager.LogChunk chunk =
            taskManager.logs(key.sessionId(), service.base.taskId(), offset, boundedLimit);
        if (chunk == null) {
            return ServiceLogs.error("找不到服务 \"" + key.name() + "\" 对应的日志记录");
        }
        return new ServiceLogs(true, key.name(), service.base.taskId(), chunk.offset(), chunk.nextOffset(),
            chunk.text(), chunk.eof(), chunk.truncated(), "");
    }

    /** 停止单个受管服务及其整棵进程树。 */
    public ServiceOutcome stop(String sessionId, String name) {
        ServiceKey key = validKey(sessionId, name);
        if (key == null) {
            return ServiceOutcome.error(null, "会话或服务名参数无效", "");
        }
        ManagedService service;
        synchronized (lock) {
            service = services.remove(key);
            if (service != null) {
                service.cancelled = true;
            }
        }
        if (service == null) {
            return ServiceOutcome.error(null, "当前会话没有名为 \"" + key.name() + "\" 的受管服务", "");
        }
        stopTaskAndWait(service, "已停止受管服务");
        return ServiceOutcome.ok(snapshot(service), "已停止服务 \"" + key.name() + "\"", "");
    }

    /** 停止指定会话下的全部受管服务（不清除本 run 重启计数，防止 stop_all 绕过防风暴上限）。 */
    public List<ServiceInfo> stopAll(String sessionId) {
        String validSession = ServiceReadinessProbe.normalizeSession(sessionId);
        if (validSession == null) {
            return List.of();
        }
        List<ManagedService> targets = drainMatching(svc -> svc.base.sessionId().equals(validSession), null);
        return targets.stream().map(service -> {
            stopTaskAndWait(service, "会话批量停止受管服务");
            return snapshot(service);
        }).toList();
    }

    /** 列出指定会话内登记的受管服务，按运行中优先、启动时间倒序排列。 */
    public List<ServiceInfo> list(String sessionId) {
        String validSession = ServiceReadinessProbe.normalizeSession(sessionId);
        if (validSession == null) {
            return List.of();
        }
        return services.values().stream().filter(s -> s.base.sessionId().equals(validSession)).map(this::snapshot)
            .sorted(Comparator.comparing((ServiceInfo info) -> !isActiveStatus(info.status()))
                .thenComparing(ServiceInfo::startedAt, Comparator.reverseOrder()))
            .toList();
    }

    /** 回收指定 (sessionId, runId) 启动的全部受管服务，并重置该 run 的重启计数。 */
    public int stopByRun(String sessionId, String runId) {
        String s = ServiceReadinessProbe.normalizeSession(sessionId);
        if (s == null) {
            return 0;
        }
        String run = ServiceReadinessProbe.normalizeRunId(runId);
        List<ManagedService> targets =
            drainMatching(svc -> svc.base.sessionId().equals(s) && svc.base.runId().equals(run),
                k -> k.sessionId().equals(s) && k.runId().equals(run));
        targets.forEach(service -> stopTaskAndWait(service, "运行结束，自动回收受管服务"));
        return targets.size();
    }

    /** 回收指定会话的全部受管服务，并清理该会话的重启计数。 */
    public int stopBySession(String sessionId) {
        String s = ServiceReadinessProbe.normalizeSession(sessionId);
        if (s == null) {
            return 0;
        }
        List<ManagedService> targets =
            drainMatching(svc -> svc.base.sessionId().equals(s), k -> k.sessionId().equals(s));
        targets.forEach(service -> stopTaskAndWait(service, "会话结束，自动回收受管服务"));
        return targets.size();
    }

    @Override
    public void close() {
        List<ManagedService> targets;
        synchronized (lock) {
            if (closed) {
                return;
            }
            closed = true;
            targets = new ArrayList<>(services.values());
            targets.forEach(s -> s.cancelled = true);
            services.clear();
            restartCounts.clear();
        }
        targets.forEach(service -> stopTaskAndWait(service, "服务管理器关闭，自动回收受管服务"));
        probe.close();
    }

    private static ServiceKey validKey(String sessionId, String name) {
        String s = ServiceReadinessProbe.normalizeSession(sessionId);
        String n = ServiceReadinessProbe.normalizeServiceName(name);
        return s == null || n == null ? null : new ServiceKey(s, n);
    }

    private List<ManagedService> drainMatching(Predicate<ManagedService> serviceFilter,
        Predicate<RestartKey> restartFilter) {
        List<ManagedService> targets = new ArrayList<>();
        synchronized (lock) {
            for (var it = services.entrySet().iterator(); it.hasNext();) {
                ManagedService svc = it.next().getValue();
                if (serviceFilter.test(svc)) {
                    svc.cancelled = true;
                    targets.add(svc);
                    it.remove();
                }
            }
            if (restartFilter != null) {
                restartCounts.keySet().removeIf(restartFilter);
            }
        }
        return targets;
    }

    private ServiceOutcome awaitReadiness(ManagedService service, ServiceReadinessProbe.ProbeSpec spec,
        int timeoutSeconds) {
        long timeoutMs = spec.hasAny() ? TimeUnit.SECONDS.toMillis(timeoutSeconds) : startupGraceMs;
        long deadlineNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs);
        long pollMs = initialPollMs;
        int maxIterations = (int)Math.max(2L, (timeoutMs / Math.max(1L, initialPollMs)) + 16L);
        var patternTracker = new ServiceReadinessProbe.PatternTracker(spec.readyPattern());

        for (int iteration = 0; iteration < maxIterations; iteration++) {
            if (Thread.currentThread().isInterrupted()) {
                Thread.currentThread().interrupt();
                return terminateAndFail(service, ServiceStatus.STOPPED, "就绪等待被中断，已终止服务", "等待服务就绪时被中断，已终止服务");
            }
            if (service.cancelled || closed) {
                return ServiceOutcome.error(snapshot(service), "服务在就绪前已被取消或替换", "");
            }
            ServiceOutcome exited = checkEarlyExit(service);
            if (exited != null) {
                return exited;
            }
            long remainingMs = TimeUnit.NANOSECONDS.toMillis(deadlineNanos - System.nanoTime());
            ServiceOutcome stepOutcome = evaluateReadinessStep(service, spec, patternTracker, remainingMs);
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
        String reason = "就绪探活超时（" + timeoutSeconds + " 秒），已自动终止进程树";
        return terminateAndFail(service, ServiceStatus.TIMED_OUT, reason,
            "服务 \"" + service.base.name() + "\" " + reason);
    }

    private ServiceOutcome checkEarlyExit(ManagedService service) {
        CommandTaskManager.Task task = taskManager.get(service.base.sessionId(), service.base.taskId());
        if (task != null && CommandToolSupport.running(task)) {
            return null;
        }
        service.status = ServiceStatus.FAILED;
        String exitDetail = task == null ? "进程记录不存在"
            : "进程在就绪前提前退出（退出码: " + task.exitCode() + (task.reason().isBlank() ? "" : "，" + task.reason()) + "）";
        service.detail = exitDetail;
        return ServiceOutcome.error(snapshot(service), "服务 \"" + service.base.name() + "\" " + exitDetail,
            readTail(service.base.sessionId(), service.base.taskId(), FAILURE_TAIL_CHARS));
    }

    private ServiceOutcome evaluateReadinessStep(ManagedService service, ServiceReadinessProbe.ProbeSpec spec,
        ServiceReadinessProbe.PatternTracker patternTracker, long remainingMs) {
        if (!spec.hasAny()) {
            if (remainingMs > 0L) {
                return null;
            }
            service.status = ServiceStatus.RUNNING;
            service.detail = "进程已启动并运行中";
            return ServiceOutcome.ok(snapshot(service), "服务 \"" + service.base.name() + "\" 已启动",
                readTail(service.base.sessionId(), service.base.taskId(), FAILURE_TAIL_CHARS));
        }
        ServiceReadinessProbe.ProbeResult result = probe.evaluateOnce(taskManager, service.base.sessionId(),
            service.base.taskId(), spec, patternTracker, remainingMs);
        if (result.state() == ServiceReadinessProbe.ProbeState.SSRF_REJECTED) {
            return terminateAndFail(service, ServiceStatus.FAILED, result.reason(), result.reason());
        }
        if (result.state() == ServiceReadinessProbe.ProbeState.READY) {
            service.status = ServiceStatus.READY;
            service.detail = "就绪探活通过";
            return ServiceOutcome.ok(snapshot(service), "服务 \"" + service.base.name() + "\" 已就绪", "");
        }
        return null;
    }

    private ServiceOutcome terminateAndFail(ManagedService service, ServiceStatus terminalStatus, String reason,
        String message) {
        service.cancelled = true;
        stopTaskAndWait(service, reason);
        service.status = terminalStatus;
        service.detail = reason;
        services.remove(new ServiceKey(service.base.sessionId(), service.base.name()), service);
        return ServiceOutcome.error(snapshot(service), message,
            readTail(service.base.sessionId(), service.base.taskId(), FAILURE_TAIL_CHARS));
    }

    private void stopTaskAndWait(ManagedService service, String reason) {
        if (service == null) {
            return;
        }
        try {
            taskManager.stop(service.base.sessionId(), service.base.taskId());
        } catch (RuntimeException e) {
            LOGGER.debug("停止受管服务任务 {} 时出现状态偏差：{}", service.base.taskId(), e.getMessage());
        }
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(stopWaitMs);
        while (System.nanoTime() < deadline) {
            CommandTaskManager.Task task;
            try {
                task = taskManager.get(service.base.sessionId(), service.base.taskId());
            } catch (RuntimeException e) {
                LOGGER.debug("等待服务停止时读取任务 {} 失败：{}", service.base.taskId(), e.getMessage());
                break;
            }
            if (task == null || !CommandToolSupport.running(task) || !ServiceReadinessProbe.sleepBounded(25L)) {
                break;
            }
        }
        if (service.status != ServiceStatus.FAILED && service.status != ServiceStatus.TIMED_OUT) {
            service.status = ServiceStatus.STOPPED;
            service.detail = reason == null ? "已停止" : reason;
        }
    }

    private ServiceInfo snapshot(ManagedService service) {
        CommandTaskManager.Task task = null;
        try {
            task = taskManager.get(service.base.sessionId(), service.base.taskId());
        } catch (RuntimeException e) {
            LOGGER.debug("读取受管服务 {} 快照失败：{}", service.base.taskId(), e.getMessage());
        }
        ServiceStatus currentStatus = service.status;
        String detail = service.detail;
        Long pid = task == null ? null : task.pid();
        Integer exitCode = task == null ? null : task.exitCode();
        if (task != null && !CommandToolSupport.running(task) && isActiveStatus(currentStatus)) {
            currentStatus =
                CommandTaskStatus.CANCELLED.is(task.status()) || CommandTaskStatus.INTERRUPTED.is(task.status())
                    ? ServiceStatus.STOPPED : ServiceStatus.FAILED;
            detail = task.reason().isBlank() ? "进程已退出（退出码: " + task.exitCode() + "）" : task.reason();
            service.status = currentStatus;
            service.detail = detail;
        }
        return service.base.withRuntime(currentStatus, pid, exitCode, detail);
    }

    private int countActiveServicesLocked(String sessionId, String excludedName) {
        int count = 0;
        for (ManagedService svc : services.values()) {
            if (svc.base.sessionId().equals(sessionId) && !svc.base.name().equals(excludedName)
                && CommandToolSupport.running(taskManager.get(sessionId, svc.base.taskId()))) {
                count++;
            }
        }
        return count;
    }

    private void pruneInactiveLocked() {
        if (services.size() < MAX_RETAINED_SERVICES) {
            return;
        }
        List<Map.Entry<ServiceKey, ManagedService>> inactive = services.entrySet().stream()
            .filter(entry -> !CommandToolSupport
                .running(taskManager.get(entry.getValue().base.sessionId(), entry.getValue().base.taskId())))
            .sorted(Comparator.comparing(entry -> entry.getValue().base.startedAt())).toList();
        for (var entry : inactive) {
            if (services.size() < MAX_RETAINED_SERVICES) {
                break;
            }
            services.remove(entry.getKey(), entry.getValue());
        }
    }

    private String readTail(String sessionId, String taskId, int limit) {
        try {
            CommandTaskManager.LogChunk tail = taskManager.tail(sessionId, taskId, limit, null);
            return tail == null || tail.text() == null ? "" : tail.text().strip();
        } catch (RuntimeException e) {
            LOGGER.debug("读取受管服务日志尾部 {} 失败：{}", taskId, e.getMessage());
            return "";
        }
    }

    private static boolean isActiveStatus(ServiceStatus status) {
        return status == ServiceStatus.READY || status == ServiceStatus.RUNNING || status == ServiceStatus.STARTING;
    }
}
