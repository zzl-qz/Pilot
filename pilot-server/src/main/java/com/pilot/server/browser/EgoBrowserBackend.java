package com.pilot.server.browser;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.function.Predicate;
import java.util.function.Supplier;

import com.pilot.core.browser.BrowserBackend;
import com.pilot.core.tool.Availability;
import com.pilot.core.util.HostOs;
import com.pilot.kit.util.Checks;
import com.pilot.kit.util.Copies;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import lombok.Getter;
import lombok.Setter;
import lombok.extern.slf4j.Slf4j;

/**
 * 可选的 Ego Lite（ego-browser）外部浏览器引擎桥接后端：默认关闭，仅当用户切换至 ego 模式时激活，
 * 通过标准输入向 ego-browser nodejs 传递结构化 JSON 载荷并保持 Pilot 的安全护栏与会话空间复用。
 */
@Slf4j
public class EgoBrowserBackend implements BrowserBackend {

    static final String RESULT_MARKER = "__PILOT_EGO_RESULT__:"; // 子进程结构化结果行前缀

    private static final Duration PROBE_TIMEOUT = Duration.ofSeconds(3); // 版本探测超时
    private static final long PROBE_CACHE_TTL_MS = 15_000L; // 探测结果缓存有效期

    /** 浏览器外网主机放行/拒绝清单（deny 优先，allow 留空时不额外收紧） */
    public record HostPolicy(String allowHosts, String denyHosts) {
        public static final HostPolicy UNRESTRICTED = new HostPolicy("", "");

        public HostPolicy {
            allowHosts = allowHosts == null ? "" : allowHosts.strip();
            denyHosts = denyHosts == null ? "" : denyHosts.strip();
        }
    }

    /** 外部命令执行抽象，便于离线单元测试注入假实现 */
    @FunctionalInterface
    interface CommandRunner {
        CommandOutput run(List<String> command, String stdin, Duration timeout)
            throws IOException, InterruptedException;
    }

    /** 外部命令标准输出与退出码 */
    @Getter
    @Setter
    static class CommandOutput {
        private int exitCode; // 进程退出码
        private String stdout; // 标准输出文本
        private String stderr; // 标准错误文本

        CommandOutput(int exitCode, String stdout, String stderr) {
            this.exitCode = exitCode;
            this.stdout = stdout;
            this.stderr = stderr;
        }
    }

    /** 本机 Ego Lite 只读探测结果 */
    public record EgoProbeResult(boolean ok, String executable, String version, String error) {
        public EgoProbeResult {
            executable = executable == null ? "" : executable;
            version = version == null ? "" : version;
            error = error == null ? "" : error;
        }
    }

    enum SpacePhase {
        ACTIVE, HANDED_OFF, RELEASED
    }

    @Getter
    @Setter
    private static class EgoSessionState {
        private String spaceName; // 可读任务空间名称
        private Object spaceId; // Ego Lite 分配的空间 ID
        private String activePageLabel; // 当前活跃标签页别名
        private String lastUrl; // 最近一次导航地址
        private SpacePhase phase; // 任务空间占有阶段
        private boolean reclaimNext; // 下次执行是否需重新接管空间

        EgoSessionState(String spaceName, Object spaceId, String activePageLabel, String lastUrl, SpacePhase phase,
            boolean reclaimNext) {
            this.spaceName = spaceName;
            this.spaceId = spaceId;
            this.activePageLabel = activePageLabel;
            this.lastUrl = lastUrl;
            this.phase = phase;
            this.reclaimNext = reclaimNext;
        }
    }

    private final ObjectMapper mapper; // JSON 编解码器
    private final CommandRunner runner; // 外部命令执行器
    private final Path explicitExecutable; // 显式指定的可执行文件路径
    private final String bridgeTemplate; // Node.js 桥接脚本模板
    private final Supplier<HostPolicy> hostPolicySupplier; // 动态主机访问策略提供者
    private final ConcurrentMap<String, EgoSessionState> sessions = new ConcurrentHashMap<>(); // 会话空间状态表
    private final ConcurrentMap<String, String> sessionLabels = new ConcurrentHashMap<>(); // 会话可读标签表
    private volatile EgoProbeResult cachedProbe; // 缓存的探测结果
    private volatile long cachedProbeAtMs; // 上次探测时间戳

    public EgoBrowserBackend(ObjectMapper mapper) {
        this(mapper, EgoBrowserProcessSupport::runProcess, EgoBrowserProcessSupport.explicitFromEnvironment(),
            () -> HostPolicy.UNRESTRICTED);
    }

    public EgoBrowserBackend(ObjectMapper mapper, Supplier<HostPolicy> hostPolicySupplier) {
        this(mapper, EgoBrowserProcessSupport::runProcess, EgoBrowserProcessSupport.explicitFromEnvironment(),
            hostPolicySupplier);
    }

    EgoBrowserBackend(ObjectMapper mapper, CommandRunner runner, Path explicitExecutable) {
        this(mapper, runner, explicitExecutable, () -> HostPolicy.UNRESTRICTED);
    }

    EgoBrowserBackend(ObjectMapper mapper, CommandRunner runner, Path explicitExecutable,
        Supplier<HostPolicy> hostPolicySupplier) {
        this.mapper = Checks.isNotNull(mapper, "ObjectMapper 不能为空");
        this.runner = Checks.isNotNull(runner, "CommandRunner 不能为空");
        this.explicitExecutable = explicitExecutable;
        this.hostPolicySupplier = hostPolicySupplier == null ? () -> HostPolicy.UNRESTRICTED : hostPolicySupplier;
        this.bridgeTemplate = EgoBrowserProcessSupport.loadTemplate();
    }

    /** 跨平台探测本机 ego-browser 版本与可用状态（只读，不修改设置也不打开窗口） */
    public EgoProbeResult probe() {
        Path bin = resolveExecutable();
        if (bin == null) {
            return cacheProbe(new EgoProbeResult(false, "", "",
                "未检测到本机 ego-browser 可执行程序，请安装 Ego Lite 或继续使用 Pilot 内置 Stealth 引擎"));
        }
        try {
            // 执行一次版本查询，把找不到命令和命令本身启动失败分开提示。
            CommandOutput out = runner.run(List.of(bin.toString(), "--version"), "", PROBE_TIMEOUT);
            if (out.getExitCode() != 0) {
                String msg = Copies.firstNonBlank(out.getStderr(), out.getStdout(), "exitCode=" + out.getExitCode());
                return cacheProbe(new EgoProbeResult(false, bin.toString(), "", "ego-browser 探测失败：" + msg));
            }
            // 有的版本把版本号写到标准错误，两个输出都要看。
            String version =
                EgoBrowserProcessSupport.extractVersionSummary(Copies.firstNonBlank(out.getStdout(), out.getStderr()));
            return cacheProbe(new EgoProbeResult(true, bin.toString(), version, ""));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return cacheProbe(new EgoProbeResult(false, bin.toString(), "", "探测 ego-browser 被中断"));
        } catch (IOException e) {
            return cacheProbe(new EgoProbeResult(false, bin.toString(), "", "无法启动 ego-browser：" + e.getMessage()));
        }
    }

    /** 读取缓存的 Ego 探测状态（15 秒 TTL），避免频繁拉起子进程 */
    public EgoProbeResult cachedProbe() {
        EgoProbeResult existing = cachedProbe;
        if (existing != null && System.currentTimeMillis() - cachedProbeAtMs < PROBE_CACHE_TTL_MS) {
            return existing;
        }
        return probe();
    }

    @Override
    public Availability availability() {
        EgoProbeResult status = cachedProbe();
        return status.ok() ? Availability.ready() : Availability.unavailable(status.error());
    }

    /** 记录可读的浏览器子任务标签，供新建 Ego Lite 任务空间时展示清晰标题而非原始哈希 */
    public void registerSessionLabel(String sessionId, String label) {
        if (sessionId == null || sessionId.isBlank() || label == null || label.isBlank()) {
            return;
        }
        String sid = sessionId.strip();
        String cleaned = EgoBrowserProcessSupport.sanitizeLabel(label);
        if (!cleaned.isEmpty()) {
            sessionLabels.put(sid, cleaned);
        }
    }

    /** 返回当前仍处于 Agent 活跃占用态且满足条件的会话 ID 列表，供运行收尾兜底释放 */
    public List<String> activeSessionsMatching(Predicate<String> filter) {
        List<String> matched = new ArrayList<>();
        sessions.forEach((sid, state) -> {
            if (state != null && state.getSpaceId() != null && state.getPhase() == SpacePhase.ACTIVE
                && (filter == null || filter.test(sid))) {
                matched.add(sid);
            }
        });
        return List.copyOf(matched);
    }

    /** 沿用上次的浏览器空间，必要时先取回控制权再执行本次操作。 */
    @Override
    public Reply execute(String sessionId, Map<String, Object> command, Duration timeout) {
        String sid = sessionId == null || sessionId.isBlank() ? "default" : sessionId.strip();
        Map<String, Object> safeCommand = command == null ? Map.of() : command;
        // 命令和目标站点都核对过，才允许调用外部工具。
        EgoBrowserGuardrails.enforceSecurityGuardrails(safeCommand);
        EgoBrowserGuardrails.enforceHostPolicy(safeCommand, hostPolicySupplier.get());

        Path bin = resolveExecutable();
        Checks.isNotNull(bin, () -> new BrowserException("未检测到本机 ego-browser 可执行程序，请在设置中切回 Pilot 内置引擎。"));

        EgoSessionState state = sessions.computeIfAbsent(sid,
            k -> new EgoSessionState(EgoBrowserProcessSupport.buildSpaceName(k, sessionLabels.get(k)), null, "p1", "",
                SpacePhase.ACTIVE, false));
        // 上轮主动释放过控制权，下一次操作要先接回原页面。
        boolean reclaim = state.getSpaceId() != null
            && (state.getPhase() == SpacePhase.RELEASED || state.isReclaimNext());
        String script = buildRunnerScript(state, safeCommand, reclaim);
        Duration effectiveTimeout = timeout == null || timeout.isNegative() ? Duration.ofSeconds(45) : timeout;

        try {
            CommandOutput out = runner.run(List.of(bin.toString(), "nodejs"), script, effectiveTimeout);
            // 工具进程有输出不代表页面操作成功，还得看回复里的结果。
            JsonNode payload = EgoBrowserProcessSupport.parseResultPayload(mapper, out);
            if (payload.path("ok").asBoolean(false)) return toReply(sid, state, safeCommand, payload);
            throw buildExecutionFailure(sid, state, payload);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new BrowserException("等待 Ego Lite 响应被中断");
        } catch (IOException e) {
            throw new BrowserException("调用 Ego Lite 失败：" + e.getMessage());
        }
    }

    /** 用户接手导致本次操作失败时，记住接管状态，别当作普通执行失败。 */
    private BrowserException buildExecutionFailure(String sid, EgoSessionState state, JsonNode payload) {
        if (payload.path("userTookOver").asBoolean(false)) {
            sessions.put(sid, new EgoSessionState(state.getSpaceName(), state.getSpaceId(),
                state.getActivePageLabel(), state.getLastUrl(), SpacePhase.HANDED_OFF, false));
        }
        return new BrowserException(payload.path("error").asString("Ego Lite 执行失败"));
    }

    @Override
    public void releaseTurnControl(String sessionId) {
        transitionActiveSession(sessionId, "release_control", SpacePhase.RELEASED, true, "释放 Ego Lite 单轮控制态失败");
    }

    @Override
    public void clearOverlay(String sessionId) {
        handOffSession(sessionId);
    }

    @Override
    public void stopControl(String sessionId) {
        handOffSession(sessionId);
    }

    /** 用户点恢复时先记下来，等下一条操作再接手页面。 */
    @Override
    public void setAgentControl(String sessionId, boolean active, String status, boolean resume) {
        if (resume) {
            markReclaimNext(sessionId);
        }
    }

    @Override
    public void invalidateRefs(String sessionId) {
        markReclaimNext(sessionId);
    }

    /** 只把已经存在的浏览器窗口带到前面。 */
    @Override
    public void focusPage(String sessionId) {
        if (sessionId == null || sessionId.isBlank()) {
            return;
        }
        // 还没创建任务空间时直接返回，不能为了置前再开新窗口。
        EgoSessionState state = sessions.get(sessionId.strip());
        if (state == null || state.getSpaceId() == null) {
            return;
        }
        Path bin = resolveExecutable();
        if (bin == null) {
            return;
        }
        try {
            String script = buildRunnerScript(state, Map.of("op", "focus"), false);
            runner.run(List.of(bin.toString(), "nodejs"), script, Duration.ofSeconds(4));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (IOException e) {
            log.debug("置前 Ego Lite 窗口失败：{}", e.getMessage());
        }
    }

    /** 关闭浏览器空间前，先把这个会话的本地记录摘掉。 */
    @Override
    public void closeSession(String sessionId) {
        if (sessionId == null || sessionId.isBlank()) {
            return;
        }
        String sid = sessionId.strip();
        sessionLabels.remove(sid);
        EgoSessionState removed = sessions.remove(sid);
        // 尚未拿到空间 ID 的会话没有外部窗口需要关闭。
        if (removed == null || removed.getSpaceId() == null) {
            return;
        }
        Path bin = resolveExecutable();
        if (bin == null) {
            return;
        }
        try {
            // 即使上轮已交还控制权，也要能重新接手并关闭这个空间。
            String script = buildRunnerScript(removed, Map.of("op", "close"), true);
            runner.run(List.of(bin.toString(), "nodejs"), script, Duration.ofSeconds(5));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (IOException e) {
            log.debug("关闭 Ego Lite 任务空间失败：{}", e.getMessage());
        }
    }

    /** 查询地址只返回上次操作记下的网址，不会重新接管页面。 */
    @Override
    public String currentUrl(String sessionId) {
        if (sessionId == null || sessionId.isBlank()) {
            return null;
        }
        EgoSessionState state = sessions.get(sessionId.strip());
        return state == null || state.getLastUrl().isEmpty() ? null : state.getLastUrl();
    }

    static Path locateExecutable(String osName, Path userHome, Map<String, String> env, Path explicit) {
        return EgoBrowserProcessSupport.locateExecutable(osName, userHome, env, explicit);
    }

    static List<Path> standardInstallCandidates(String osName, Path home, Map<String, String> env) {
        return EgoBrowserProcessSupport.standardInstallCandidates(osName, home, env);
    }

    static void enforceSecurityGuardrails(Map<String, Object> command) {
        EgoBrowserGuardrails.enforceSecurityGuardrails(command);
    }

    static void enforceHostPolicy(Map<String, Object> command, HostPolicy policy) {
        EgoBrowserGuardrails.enforceHostPolicy(command, policy);
    }

    static String buildSpaceName(String sid, String label) {
        return EgoBrowserProcessSupport.buildSpaceName(sid, label);
    }

    private void handOffSession(String sessionId) {
        transitionActiveSession(sessionId, "handoff", SpacePhase.HANDED_OFF, false, "移交 Ego Lite 控制权失败");
    }

    /** 交还页面时只处理仍由自动操作占用的空间。 */
    private void transitionActiveSession(String sessionId, String op, SpacePhase nextPhase, boolean reclaimNext,
        String failLog) {
        if (sessionId == null || sessionId.isBlank()) {
            return;
        }
        String sid = sessionId.strip();
        EgoSessionState state = sessions.get(sid);
        // 已经释放或交给用户的空间不重复处理。
        if (state == null || state.getSpaceId() == null || state.getPhase() != SpacePhase.ACTIVE) {
            return;
        }
        Path bin = resolveExecutable();
        if (bin == null) {
            return;
        }
        try {
            String script = buildRunnerScript(state, Map.of("op", op), false);
            runner.run(List.of(bin.toString(), "nodejs"), script, Duration.ofSeconds(6));
            // 保留原页面和网址，下次接手时还能继续用。
            sessions.put(sid, new EgoSessionState(state.getSpaceName(), state.getSpaceId(), state.getActivePageLabel(),
                state.getLastUrl(), nextPhase, reclaimNext));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (IOException e) {
            log.debug("{}：{}", failLog, e.getMessage());
        }
    }

    /** 只标记已经存在的会话，下次执行命令时再真正取回控制权。 */
    private void markReclaimNext(String sessionId) {
        if (sessionId == null || sessionId.isBlank()) {
            return;
        }
        sessions.computeIfPresent(sessionId.strip(),
            (k, state) -> new EgoSessionState(state.getSpaceName(), state.getSpaceId(), state.getActivePageLabel(),
                state.getLastUrl(), state.getPhase(), true));
    }

    /** 用本次操作返回的页面标识和网址更新会话，下一条命令接着操作。 */
    private Reply toReply(String sid, EgoSessionState previous, Map<String, Object> command, JsonNode payload) {
        String url = payload.path("url").asString("");
        String activeLabel = payload.path("activePageLabel").asString(previous.getActivePageLabel());
        Object spaceId = EgoBrowserProcessSupport.resolveSpaceId(payload, previous.getSpaceId());
        String op = String.valueOf(command.getOrDefault("op", "")).strip().toLowerCase(Locale.ROOT);
        boolean released = "close".equals(op) || ("task_space".equals(op)
            && "finish".equalsIgnoreCase(String.valueOf(command.getOrDefault("mode", "")).strip()));
        sessions.put(sid, new EgoSessionState(previous.getSpaceName(), spaceId, activeLabel, url,
            released ? SpacePhase.RELEASED : SpacePhase.ACTIVE, released));
        return EgoBrowserProcessSupport.buildReply(payload, spaceId);
    }

    private String buildRunnerScript(EgoSessionState state, Map<String, Object> command, boolean reclaim) {
        return EgoBrowserProcessSupport.buildRunnerScript(mapper, bridgeTemplate, state.getSpaceName(),
            state.getSpaceId(), state.getActivePageLabel(), reclaim, command);
    }

    private Path resolveExecutable() {
        return EgoBrowserProcessSupport.locateExecutable(HostOs.name(), Path.of(System.getProperty("user.home", ".")),
            System.getenv(), explicitExecutable);
    }

    private EgoProbeResult cacheProbe(EgoProbeResult result) {
        this.cachedProbe = result;
        this.cachedProbeAtMs = System.currentTimeMillis();
        return result;
    }
}
