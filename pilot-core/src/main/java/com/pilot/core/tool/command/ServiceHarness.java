package com.pilot.core.tool.command;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BooleanSupplier;
import java.util.function.Predicate;
import java.util.function.Supplier;

import com.pilot.core.exec.SandboxMode;
import com.pilot.core.workspace.PathValidator;
import com.pilot.kit.util.Checks;

import lombok.EqualsAndHashCode;
import lombok.Getter;
import lombok.Setter;

/** 受管本地服务管理器：负责在安全边界内起停开发/测试服务、防端口冲突、轮询探活并在结束时收干净整棵进程树 */
public class ServiceHarness implements AutoCloseable {

    public static final int DEFAULT_MAX_SERVICES_PER_SESSION = 6; // 单会话默认活跃受管服务上限
    public static final int DEFAULT_MAX_RESTARTS_PER_RUN_NAME = 5; // 单次运行内同名服务默认防风暴重启上限
    public static final int DEFAULT_READY_TIMEOUT_SECONDS = 30; // 默认就绪探活超时秒数
    public static final int MAX_READY_TIMEOUT_SECONDS = 120; // 允许配置的最大就绪探活超时秒数
    public static final int DEFAULT_LOG_LIMIT = 8_000; // 单次日志读取默认字符上限
    public static final int MAX_LOG_LIMIT = 32_000; // 单次日志读取最大字符上限

    private static final long INITIAL_POLL_INTERVAL_MS = 150L; // 默认初始探活轮询间隔
    private static final long MAX_POLL_INTERVAL_MS = 500L; // 默认最大探活轮询间隔
    private static final long STARTUP_GRACE_MS = 200L; // 无显式探活条件时的默认启动宽限期
    private static final long STOP_WAIT_TIMEOUT_MS = 3_000L; // 停止服务时等待进程树退出的默认超时
    private static final int MAX_RETAINED_SERVICES = 64; // 内存中保留的历史服务记录上限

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

        ServiceInfo withEndpoint(Integer nextPort, String nextUrl, String nextReadyCheck) {
            return new ServiceInfo(sessionId, runId, name, taskId, command, workdir, status, pid, exitCode, nextPort,
                portEnv, nextUrl, nextReadyCheck, startedAt, detail);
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

    @Getter
    @EqualsAndHashCode
    private static class ServiceKey {
        private final String sessionId; // 会话标识
        private final String name; // 服务名

        private ServiceKey(String sessionId, String name) {
            this.sessionId = sessionId;
            this.name = name;
        }
    }

    @Getter
    @EqualsAndHashCode
    private static class RestartKey {
        private final String sessionId; // 会话标识
        private final String runId; // 运行标识
        private final String name; // 服务名

        private RestartKey(String sessionId, String runId, String name) {
            this.sessionId = sessionId;
            this.runId = runId;
            this.name = name;
        }
    }

    @Getter
    private static class SlotReservation {
        private final ManagedService previous; // 被替换的同名旧实例（无则为 null）
        private final String error; // 预留槽位失败原因（通过时为 null）

        private SlotReservation(ManagedService previous, String error) {
            this.previous = previous;
            this.error = error;
        }
    }

    @Getter
    @Setter
    static class ManagedService {
        private volatile ServiceInfo base; // 基础元数据与已采纳端点信息
        private volatile ServiceStatus status; // 当前生命周期状态
        private volatile String detail; // 最近状态说明
        private volatile boolean cancelled; // 是否已被停止、取消或覆盖替换

        ManagedService(ServiceInfo base) {
            this.base = base;
            this.status = base.status();
            this.detail = base.detail() == null ? "" : base.detail();
        }
    }

    private final CommandTaskManager taskManager; // 底层后台命令任务管理器
    private final int maxServicesPerSession; // 每会话活跃服务上限
    private final int maxRestartsPerRunName; // 单次运行内同名服务重启上限
    private final Object lock = new Object(); // 登记表与重启计数同步锁
    private final Map<ServiceKey, ManagedService> services = new ConcurrentHashMap<>(); // 活跃与历史受管服务登记表
    private final Map<RestartKey, Integer> restartCounts = new ConcurrentHashMap<>(); // 防风暴重启计数器
    private final ServiceReadinessProbe probe = new ServiceReadinessProbe(); // 共享回环就绪探活器
    private final ServiceReadinessWaiter waiter; // 有界退避探活与状态快照协作器
    private volatile boolean closed; // 服务管理器是否已关闭

    public ServiceHarness(CommandTaskManager taskManager) {
        this(taskManager, DEFAULT_MAX_SERVICES_PER_SESSION, DEFAULT_MAX_RESTARTS_PER_RUN_NAME, INITIAL_POLL_INTERVAL_MS,
            MAX_POLL_INTERVAL_MS, STARTUP_GRACE_MS, STOP_WAIT_TIMEOUT_MS);
    }

    // 初始化服务上限与探活等待器，超参非法直接失败
    ServiceHarness(CommandTaskManager taskManager, int maxServicesPerSession, int maxRestartsPerRunName,
        long initialPollMs, long maxPollMs, long startupGraceMs, long stopWaitMs) {
        this.taskManager = Checks.isNotNull(taskManager, "命令任务管理器不能为空");
        Checks.isTrue(maxServicesPerSession >= 1 && maxRestartsPerRunName >= 0, "受管服务上限参数无效");
        Checks.isTrue(initialPollMs >= 10 && maxPollMs >= initialPollMs && startupGraceMs >= 0 && stopWaitMs >= 100,
            "受管服务轮询配置参数无效");
        this.maxServicesPerSession = maxServicesPerSession;
        this.maxRestartsPerRunName = maxRestartsPerRunName;
        this.waiter = new ServiceReadinessWaiter(this.taskManager, this.probe, initialPollMs, maxPollMs, startupGraceMs,
            stopWaitMs, () -> closed,
            svc -> services.remove(new ServiceKey(svc.getBase().sessionId(), svc.getBase().name()), svc));
    }

    /** 启动受管本地服务并等到探活就绪；如果已有同名服务，先停掉旧实例再拉新的 */
    public ServiceOutcome start(StartRequest request) {
        // 先校验参数再占坑；顺序不能乱，避免无效请求白白消耗防风暴重启次数
        ServiceLaunchPlanner.ValidatedStart validated = ServiceLaunchPlanner.validateStartRequest(request);
        if (validated.getError() != null) {
            return ServiceOutcome.error(null, validated.getError(), "");
        }
        SlotReservation slot = reserveStartSlot(validated.getSessionId(), validated.getRunId(), validated.getName());
        if (slot.getError() != null) {
            return ServiceOutcome.error(null, slot.getError(), "");
        }
        if (slot.getPrevious() != null) {
            waiter.stopTaskAndWait(slot.getPrevious(), "同名服务重新启动，已替换旧实例");
        }
        return launchAndAwait(validated);
    }

    /** 查询单个受管服务的最新状态（会实时刷新底层进程是否还活着） */
    public ServiceOutcome status(String sessionId, String name) {
        // 先校验会话和服务名并从登记表捞出实例
        ServiceKey key = validKey(sessionId, name);
        if (key == null) {
            return ServiceOutcome.error(null, "会话或服务名参数无效", "");
        }
        ManagedService service = services.get(key);
        if (service == null) {
            return ServiceOutcome.error(null, "当前会话没有名为 \"" + key.getName() + "\" 的受管服务", "");
        }
        // 刷新实时状态快照并附带末尾日志，服务崩了也能一眼看到原因
        ServiceInfo info = waiter.snapshot(service);
        String tail = ServiceLaunchPlanner.readLogTail(taskManager, key.getSessionId(), service.getBase().taskId(),
            ServiceReadinessWaiter.FAILURE_TAIL_CHARS, 0);
        String msg = isActiveStatus(info.status()) ? "服务运行中"
            : (info.detail().isBlank() ? "服务已结束（" + info.status() + "）" : info.detail());
        return ServiceOutcome.ok(info, msg, tail);
    }

    /** 从指定 offset 增量读取服务日志，单次长度按上限截断防撑爆上下文 */
    public ServiceLogs logs(String sessionId, String name, long offset, int limit) {
        // 先核对参数和目标服务是否存在
        ServiceKey key = validKey(sessionId, name);
        if (key == null) {
            return ServiceLogs.error("会话或服务名参数无效");
        }
        if (offset < 0) {
            return ServiceLogs.error("日志 offset 必须非负");
        }
        ManagedService service = services.get(key);
        if (service == null) {
            return ServiceLogs.error("当前会话没有名为 \"" + key.getName() + "\" 的受管服务");
        }
        // 把读取长度限制在允许区间内，再从底层任务日志里切一段返回
        int boundedLimit = Math.max(1, Math.min(limit <= 0 ? DEFAULT_LOG_LIMIT : limit, MAX_LOG_LIMIT));
        CommandTaskManager.LogChunk chunk =
            taskManager.logs(key.getSessionId(), service.getBase().taskId(), offset, boundedLimit);
        if (chunk == null) {
            return ServiceLogs.error("找不到服务 \"" + key.getName() + "\" 对应的日志记录");
        }
        return new ServiceLogs(true, key.getName(), service.getBase().taskId(), chunk.offset(), chunk.nextOffset(),
            chunk.text(), chunk.eof(), chunk.truncated(), "");
    }

    /** 停止单个受管服务并杀干净整棵子进程树 */
    public ServiceOutcome stop(String sessionId, String name) {
        ServiceKey key = validKey(sessionId, name);
        if (key == null) {
            return ServiceOutcome.error(null, "会话或服务名参数无效", "");
        }
        // 先在锁内摘表并标 cancelled，再在锁外等进程退出，避免长时间占锁阻塞其他服务操作
        ManagedService service;
        synchronized (lock) {
            service = services.remove(key);
            if (service != null) {
                service.setCancelled(true);
            }
        }
        if (service == null) {
            return ServiceOutcome.error(null, "当前会话没有名为 \"" + key.getName() + "\" 的受管服务", "");
        }
        waiter.stopTaskAndWait(service, "已停止受管服务");
        return ServiceOutcome.ok(waiter.snapshot(service), "已停止服务 \"" + key.getName() + "\"", "");
    }

    /** 停止指定会话的全部受管服务（故意保留本 run 重启计数，防止 stop_all 绕过防风暴限制） */
    public List<ServiceInfo> stopAll(String sessionId) {
        String validSession = ServiceReadinessProbe.normalizeSession(sessionId);
        if (validSession == null) {
            return List.of();
        }
        List<ManagedService> targets = drainMatching(svc -> svc.getBase().sessionId().equals(validSession), null);
        return targets.stream().map(service -> {
            waiter.stopTaskAndWait(service, "会话批量停止受管服务");
            return waiter.snapshot(service);
        }).toList();
    }

    /** 列出指定会话里登记的服务，活着的排前面、再按启动时间倒序 */
    public List<ServiceInfo> list(String sessionId) {
        String validSession = ServiceReadinessProbe.normalizeSession(sessionId);
        if (validSession == null) {
            return List.of();
        }
        return services.values().stream().filter(s -> s.getBase().sessionId().equals(validSession))
            .map(waiter::snapshot).sorted(Comparator.comparing((ServiceInfo info) -> !isActiveStatus(info.status()))
                .thenComparing(ServiceInfo::startedAt, Comparator.reverseOrder()))
            .toList();
    }

    /** 回收指定 (sessionId, runId) 起过的全部服务，同时清掉这一轮的重启计数 */
    public int stopByRun(String sessionId, String runId) {
        String s = ServiceReadinessProbe.normalizeSession(sessionId);
        if (s == null) {
            return 0;
        }
        String run = ServiceReadinessProbe.normalizeRunId(runId);
        List<ManagedService> targets =
            drainMatching(svc -> svc.getBase().sessionId().equals(s) && svc.getBase().runId().equals(run),
                k -> k.getSessionId().equals(s) && k.getRunId().equals(run));
        targets.forEach(service -> waiter.stopTaskAndWait(service, "运行结束，自动回收受管服务"));
        return targets.size();
    }

    /** 回收指定会话的全部服务，并清掉该会话的重启计数 */
    public int stopBySession(String sessionId) {
        String s = ServiceReadinessProbe.normalizeSession(sessionId);
        if (s == null) {
            return 0;
        }
        List<ManagedService> targets =
            drainMatching(svc -> svc.getBase().sessionId().equals(s), k -> k.getSessionId().equals(s));
        targets.forEach(service -> waiter.stopTaskAndWait(service, "会话结束，自动回收受管服务"));
        return targets.size();
    }

    /** 幂等关闭管理器：锁内一次性摘出所有服务并置关闭标记，锁外逐个停进程并关探活器 */
    @Override
    public void close() {
        List<ManagedService> targets;
        // 先清空登记表，后面等进程退出时不再占着锁。
        synchronized (lock) {
            if (closed) {
                return;
            }
            closed = true;
            targets = new ArrayList<>(services.values());
            targets.forEach(s -> s.setCancelled(true));
            services.clear();
            restartCounts.clear();
        }
        targets.forEach(service -> waiter.stopTaskAndWait(service, "服务管理器关闭，自动回收受管服务"));
        probe.close();
    }

    static boolean isActiveStatus(ServiceStatus status) {
        return status == ServiceStatus.READY || status == ServiceStatus.RUNNING || status == ServiceStatus.STARTING;
    }

    // 锁内占坑：依次卡防风暴重启上限和单会话并发上限，顺手摘掉同名旧实例
    private SlotReservation reserveStartSlot(String sessionId, String runId, String name) {
        ServiceKey key = new ServiceKey(sessionId, name);
        RestartKey restartKey = new RestartKey(sessionId, runId, name);
        synchronized (lock) {
            if (closed) {
                return new SlotReservation(null, "服务管理器已关闭，无法启动新服务");
            }
            // 同一次运行里，限制同名服务的重启次数，免得它一崩溃就被反复拉起。
            int previousStarts = restartCounts.getOrDefault(restartKey, 0);
            if (previousStarts > maxRestartsPerRunName) {
                return new SlotReservation(null,
                    "服务 \"" + name + "\" 在当前运行中已重启 " + maxRestartsPerRunName + " 次，达到防风暴上限，已阻止继续重启。请先排查日志根因后再处理。");
            }
            if (countActiveServicesLocked(sessionId, name) >= maxServicesPerSession) {
                return new SlotReservation(null,
                    "当前会话运行中的受管服务已达上限（" + maxServicesPerSession + " 个）；请先停止不再需要的服务再启动新服务。");
            }
            // 先把旧实例移出登记表，等释放锁后再停它。
            ManagedService previous = services.remove(key);
            if (previous != null) {
                previous.setCancelled(true);
            }
            restartCounts.put(restartKey, previousStarts + 1);
            return new SlotReservation(previous, null);
        }
    }

    // 执行真正的启动和就绪等待：准备端口环境 -> 拉进程 -> 登记实例 -> 轮询探活并缓存配方
    private ServiceOutcome launchAndAwait(ServiceLaunchPlanner.ValidatedStart v) {
        // 1. 生成端口/环境/探活启动计划并拉起底层服务进程
        ServiceLaunchPlanner.LaunchPlan plan = ServiceLaunchPlanner.prepare(v);
        if (plan.getError() != null) {
            return ServiceOutcome.error(null, plan.getError(), "");
        }
        RunCommandTool.CommandLaunch launch =
            v.getLauncher().launchForService(v.getPrepared(), plan.getEffectiveCommand(), plan.getInjectedEnv());
        if (launch.builder() == null) {
            return ServiceOutcome.error(null, launch.label(), "");
        }
        if (closed) {
            launch.cleanup();
            return ServiceOutcome.error(null, "服务管理器已关闭，无法启动新服务", "");
        }
        CommandTaskManager.Task task;
        try {
            task = taskManager.start(v.getSessionId(), String.join(" ", v.getPrepared().displayTokens()),
                launch.builder(), true, 0L, null, false, v.getPrepared().stdinText());
        } catch (RuntimeException e) {
            launch.cleanup();
            return ServiceOutcome.error(null, "启动服务进程失败：" + RunCommandTool.redact(String.valueOf(e.getMessage())), "");
        }
        launch.cleanupOnExit(task.pid());

        // 2. 构建服务实例元数据，处理瞬时启动失败并登记存活实例
        Integer displayPort = ServiceReadinessProbe.displayPortOf(plan.getResolvedPort(), plan.getSpec().getReadyUrl(),
            plan.getSpec().getReadyPort());
        String serviceUrl = ServiceReadinessProbe.computeServiceUrl(plan.getSpec().getReadyUrl(), displayPort);
        boolean live = CommandToolSupport.running(task);
        ServiceInfo initialInfo = new ServiceInfo(v.getSessionId(), v.getRunId(), v.getName(), task.taskId(),
            task.command(), task.workdir(), live ? ServiceStatus.STARTING : ServiceStatus.FAILED, task.pid(),
            task.exitCode(), displayPort, plan.getInjectedPortEnv(), serviceUrl, plan.getSpec().describe(),
            task.startedAt(), live ? "" : task.reason());
        ManagedService service = new ManagedService(initialInfo);
        if (!live) {
            synchronized (lock) {
                if (!closed) {
                    pruneInactiveLocked();
                    services.put(new ServiceKey(v.getSessionId(), v.getName()), service);
                }
            }
            return ServiceOutcome.error(initialInfo,
                "服务 \"" + v.getName() + "\" 启动失败" + (task.reason().isBlank() ? "" : "：" + task.reason()),
                ServiceLaunchPlanner.readLogTail(taskManager, v.getSessionId(), task.taskId(),
                    ServiceReadinessWaiter.FAILURE_TAIL_CHARS, ServiceReadinessWaiter.FAILURE_TAIL_LINES));
        }
        String registerError = registerLiveService(service);
        if (registerError != null) {
            return ServiceOutcome.error(null, registerError, "");
        }

        // 3. 等待就绪探活通过并在成功时持久化验证配方
        ServiceOutcome outcome = waiter.awaitReadiness(service, plan.getSpec(), v.getReadyTimeoutSeconds());
        if (outcome.ok()) {
            ServiceRecipeSupport.persistVerifiedRecipe(v.getRequest(), outcome.service(), v.getRawReadyUrl(),
                v.getRawReadyPattern());
        }
        return outcome;
    }

    // 进程拉起后二次复核并发关闭和上限，再把活实例写进登记表；被挤掉或拒绝的旧/新实例到锁外停掉
    private String registerLiveService(ManagedService service) {
        ManagedService raced = null;
        String rejectReason = null;
        ServiceKey key = new ServiceKey(service.getBase().sessionId(), service.getBase().name());
        // 启动进程需要时间。回来登记时，管理器可能已关闭，也可能有其他服务占了最后一个名额。
        synchronized (lock) {
            if (closed) {
                service.setCancelled(true);
                rejectReason = "服务管理器已关闭，新启动的服务已回收";
            } else if (countActiveServicesLocked(key.getSessionId(), key.getName()) >= maxServicesPerSession) {
                service.setCancelled(true);
                rejectReason = "当前会话运行中的受管服务已达上限（" + maxServicesPerSession + " 个）；请先停止不再需要的服务再启动新服务。";
            } else {
                pruneInactiveLocked();
                // 两个同名服务同时启动，保留最后登记的那个，旧的在锁外停掉。
                raced = services.put(key, service);
                if (raced != null) {
                    raced.setCancelled(true);
                }
            }
        }
        if (rejectReason != null) {
            waiter.stopTaskAndWait(service, rejectReason);
            return rejectReason;
        }
        if (raced != null) {
            waiter.stopTaskAndWait(raced, "并发启动覆盖旧实例");
        }
        return null;
    }

    // 校验并规整 (sessionId, name)，任意一个不合法就返回 null
    private static ServiceKey validKey(String sessionId, String name) {
        String s = ServiceReadinessProbe.normalizeSession(sessionId);
        String n = ServiceReadinessProbe.normalizeServiceName(name);
        return s == null || n == null ? null : new ServiceKey(s, n);
    }

    // 锁内一次性把命中的服务摘出登记表并标 cancelled，按需顺手清掉对应的重启计数
    private List<ManagedService> drainMatching(Predicate<ManagedService> serviceFilter,
        Predicate<RestartKey> restartFilter) {
        List<ManagedService> targets = new ArrayList<>();
        // 锁里只收集要停的服务，等待进程退出时让其他会话照常工作。
        synchronized (lock) {
            for (var it = services.entrySet().iterator(); it.hasNext();) {
                ManagedService svc = it.next().getValue();
                if (serviceFilter.test(svc)) {
                    svc.setCancelled(true);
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

    // 统计会话里除 excludedName 外仍在跑的服务数（同名重启替换时不把自己算进上限）
    private int countActiveServicesLocked(String sessionId, String excludedName) {
        int count = 0;
        for (ManagedService svc : services.values()) {
            if (svc.getBase().sessionId().equals(sessionId) && !svc.getBase().name().equals(excludedName)
                && isActiveStatus(svc.getStatus())
                && CommandToolSupport.running(taskManager.get(sessionId, svc.getBase().taskId()))) {
                count++;
            }
        }
        return count;
    }

    // 登记表快满时按启动时间从老到新淘汰已退出的历史记录，防止内存只增不减
    private void pruneInactiveLocked() {
        if (services.size() < MAX_RETAINED_SERVICES) {
            return;
        }
        // 只清理已停止的服务。还在跑的进程得留着，后面才能找到并停止它。
        List<Map.Entry<ServiceKey, ManagedService>> inactive = services.entrySet().stream()
            .filter(entry -> !CommandToolSupport
                .running(taskManager.get(entry.getValue().getBase().sessionId(), entry.getValue().getBase().taskId())))
            .sorted(Comparator.comparing(entry -> entry.getValue().getBase().startedAt())).toList();
        for (var entry : inactive) {
            if (services.size() < MAX_RETAINED_SERVICES) {
                break;
            }
            services.remove(entry.getKey(), entry.getValue());
        }
    }
}
