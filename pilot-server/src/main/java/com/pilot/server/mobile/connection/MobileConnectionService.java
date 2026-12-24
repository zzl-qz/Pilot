package com.pilot.server.mobile.connection;

import java.net.ProxySelector;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

import jakarta.annotation.PreDestroy;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.web.server.context.WebServerInitializedEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Service;

import com.pilot.core.exec.ProcessSupport;
import com.pilot.kit.util.Checks;
import com.pilot.server.mobile.connection.MobileBridgeLauncher.LaunchedBridge;
import com.pilot.server.security.SecurityProperties;
import com.pilot.server.store.DataMaintenance;
import com.pilot.server.store.PilotDataDir;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.JsonNodeFactory;

import lombok.extern.slf4j.Slf4j;

/**
 * 手机连接桥托管服务：连接桥随后台服务存活，Web 与桌面共用设备身份和授权，管理令牌绝不下发前端。
 */
@Service
@Slf4j
public class MobileConnectionService {

    private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(5); // 连接桥本地 HTTP 建连超时
    private static final Duration ADMIN_REQUEST_TIMEOUT = Duration.ofSeconds(30); // 调用连接桥管理接口的请求超时
    private static final Duration SHUTDOWN_GRACE = Duration.ofSeconds(2); // 关闭连接桥子进程的优雅等待时长

    private final Path data; // 手机连接运行数据目录
    private final DataMaintenance maintenance; // 数据维护期互斥协调器
    private final ObjectMapper mapper; // JSON 编解码器
    private final MobileBridgeLauncher launcher; // 连接桥子进程启动器
    private final HttpClient http =
        HttpClient.newBuilder().proxy(ProxySelector.of(null)).connectTimeout(CONNECT_TIMEOUT).build(); // 本地回环 HTTP 客户端
    private final ScheduledExecutorService supervisor = Executors
        .newSingleThreadScheduledExecutor(Thread.ofPlatform().daemon().name("pilot-mobile-supervisor").factory()); // 连接桥后台看护调度器
    private Process process; // 当前存活的连接桥子进程
    private URI admin; // 连接桥本地管理接口基地址
    private String token; // 当前连接桥会话管理令牌
    private volatile int port; // Pilot 后台服务监听端口
    private boolean watching; // 是否已启动后台定时看护
    private boolean closed; // 服务是否已关闭
    private long retryAfter; // 失败退避的下次允许恢复时间戳（纳秒）
    private int failures; // 连续恢复失败次数
    private MobileEnvironment environment; // 移动端运行环境管理器（可选）
    private String connectionMode = "auto"; // 连接桥联网模式（auto / direct）
    private volatile String lastStatusDiagnostic = ""; // 上次输出的状态诊断去重键

    /** 手机授权文件和其他数据共用维护锁，备份时不能各写各的。 */
    public MobileConnectionService(PilotDataDir data, SecurityProperties security, ObjectMapper mapper,
        @Value("${pilot.mobile.libraries:}") String libraries, @Value("${pilot.mobile.relay:}") String relay) {
        Checks.isNotNull(data, "data 不能为空");
        Checks.isNotNull(security, "security 不能为空");
        this.data = data.file("mobile");
        this.maintenance = data.maintenance();
        this.mapper = Checks.isNotNull(mapper, "mapper 不能为空");
        this.launcher = new MobileBridgeLauncher(this.data, libraries, relay, security);
    }

    /** 配置连接桥联网模式（仅支持 auto 或 direct） */
    @Autowired
    public void configureConnectionMode(@Value("${pilot.mobile.mode:auto}") String value) {
        Checks.isTrue(List.of("auto", "direct").contains(value),
            () -> new IllegalArgumentException("pilot.mobile.mode 只能配置 auto 或 direct"));
        connectionMode = value;
    }

    /** 注入移动端运行环境管理器 */
    @Autowired
    public void configureEnvironment(MobileEnvironment environment) {
        this.environment = environment;
    }

    /** 后台端口就绪后记录监听端口，若曾启用手机连接则自动拉起后台看护 */
    @EventListener
    public synchronized void serverReady(WebServerInitializedEvent event) {
        port = event.getWebServer().getPort();
        if (Files.exists(data.resolve("enabled"))) {
            watch();
        }
    }

    /** 向连接桥转发状态查询、配对、撤销请求或触发运行环境修复 */
    public JsonNode request(String operation, JsonNode body) {
        if ("repair".equals(operation)) {
            return repairEnvironment();
        }
        JsonNode unavailable = unavailableEnvironment(operation);
        if (unavailable != null) {
            return unavailable;
        }
        String path = operationPath(operation);
        try {
            return invokeAdmin(operation, path, body);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("连接请求已中断", e);
        } catch (IllegalStateException e) {
            if ("pair".equals(operation)) {
                log.warn("手机连接诊断：配对码申请失败：{}", e.getMessage());
            }
            throw e;
        } catch (RuntimeException e) {
            // 路径非法这类非受检异常也转成可读的 503，界面不该只看到 Internal Server Error
            throw new IllegalStateException("手机连接服务暂不可用，请重试", e);
        } catch (Exception e) {
            throw new IllegalStateException("手机连接服务暂不可用，请重试", e);
        }
    }

    /** 关闭看护调度器并优雅终止连接桥子进程 */
    @PreDestroy
    public void close() {
        Process child;
        synchronized (this) {
            closed = true;
            child = process;
            admin = null;
        }
        supervisor.shutdownNow();
        if (child != null && child.isAlive()) {
            ProcessSupport.terminateGracefully(child, SHUTDOWN_GRACE);
        }
    }

    static URI validateAdmin(String value) {
        return MobileBridgeLauncher.validateAdmin(value);
    }

    static void requirePlatform(String os, String arch) {
        MobileBridgeLauncher.requirePlatform(os, arch);
    }

    /** 向本机连接桥发管理请求，取地址和令牌时要保证它们来自同一个进程。 */
    private JsonNode invokeAdmin(String operation, String path, JsonNode body) throws Exception {
        URI targetAdmin;
        String currentToken;
        // 在锁内确认连接桥已启动，网络等待放在锁外。
        synchronized (this) {
            ensureStarted();
            targetAdmin = this.admin;
            currentToken = this.token;
        }
        Checks.isTrue(targetAdmin != null && currentToken != null, () -> new IllegalStateException("手机连接服务已关闭"));

        HttpRequest.Builder builder = HttpRequest.newBuilder(targetAdmin.resolve(path))
            .timeout(ADMIN_REQUEST_TIMEOUT).header("X-Pilot-Pairing", currentToken);
        if ("status".equals(operation)) {
            builder.GET();
        } else {
            builder.header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body == null ? "{}" : body.toString()));
        }

        HttpResponse<String> response = http.send(builder.build(), HttpResponse.BodyHandlers.ofString());
        JsonNode result = mapper.readTree(response.body());
        if (response.statusCode() != 200) {
            if ("pair".equals(operation)) {
                log.warn("手机连接诊断：配对码申请失败，桥接服务 HTTP 状态码={}", response.statusCode());
            }
            throw new IllegalStateException(result.path("message").asText("手机连接暂不可用，请重试"));
        }
        // 状态接口还要核对协议版本，避免把旧组件的响应当成新格式。
        Checks.isTrue(!"status".equals(operation) || result.path("version").asInt() == 2,
            () -> new IllegalStateException("手机连接组件版本不兼容，请更新完整安装包"));
        logResponse(operation, result);
        return result;
    }

    /** 需要时才启动连接桥，能复用就沿用当前进程。 */
    private void ensureStarted() throws Exception {
        Checks.isTrue(!closed, () -> new IllegalStateException("Pilot 已关闭，请启动后重新连接"));
        if (process != null && process.isAlive() && admin != null) {
            return;
        }
        // 丢掉旧进程留下的地址，等 Pilot 端口就绪后再启动。
        admin = null;
        Checks.isTrue(port != 0, () -> new IllegalStateException("Pilot 正在启动，请稍后重试"));

        LaunchedBridge launched = launcher.launch(port, connectionMode, environment);
        try {
            process = launched.getProcess();
            admin = launched.getAdmin();
            token = launched.getToken();
            // 记录已启用状态并监听进程退出，后续初始化失败也得停掉刚启动的进程。
            Files.writeString(data.resolve("enabled"), "true");
            watch();
        } catch (Exception e) {
            launched.getProcess().destroyForcibly();
            admin = null;
            throw e;
        }
    }

    /** 每个服务只安排一次定时检查，数据维护期间先不尝试恢复连接。 */
    private void watch() {
        if (watching || closed) {
            return;
        }
        watching = true;
        supervisor.scheduleWithFixedDelay(() -> maintenance.whenAvailable(this::recover), 0, 5, TimeUnit.SECONDS);
    }

    // 手机在外时也能恢复连接组件；失败后指数退避，关闭应用后不再启动子进程
    private synchronized void recover() {
        if (closed || (process != null && process.isAlive())
            || (retryAfter != 0 && System.nanoTime() - retryAfter < 0)) {
            return;
        }
        try {
            request("status", null);
            failures = 0;
            retryAfter = 0;
        } catch (RuntimeException e) {
            int seconds = Math.min(60, 5 << Math.min(failures++, 4));
            retryAfter = System.nanoTime() + TimeUnit.SECONDS.toNanos(seconds);
            // 异常原因可能含子进程地址或管理凭证，日志只记录固定文案
            log.warn("手机连接组件恢复失败，将在 {} 秒后重试；可在连接手机窗口查看状态", seconds);
        }
    }

    private JsonNode repairEnvironment() {
        Checks.isTrue(environment != null, () -> new IllegalStateException("当前运行方式未启用自动环境补全"));
        environment.repair();
        return environmentStatus();
    }

    /** 环境还没就绪时仍让页面查看进度，实际配对操作则给出失败原因。 */
    private JsonNode unavailableEnvironment(String operation) {
        if (environment == null) {
            return null;
        }
        environment.ensureChecked();
        MobileEnvironment.Status state = environment.status();
        if (state.ready()) {
            return null;
        }
        // 查询状态不能反过来触发配对，也不需要连接桥已经启动。
        if ("status".equals(operation)) {
            logStatusDiagnostic("environment=" + state.state(), "手机连接诊断：环境状态={}，二维码尚未生成", state.state());
            return environmentStatus();
        }
        throw new IllegalStateException(state.message());
    }

    private JsonNode environmentStatus() {
        MobileEnvironment.Status state = environment.status();
        return JsonNodeFactory.instance.objectNode().put("version", 2).put("running", false).set("environment",
            JsonNodeFactory.instance.objectNode().put("state", state.state()).put("message", state.message()));
    }

    /** 只记录有没有生成配对码和设备数量，不把配对码本身写进日志。 */
    private void logResponse(String operation, JsonNode result) {
        if ("status".equals(operation)) {
            boolean invite = !result.path("invite").isMissingNode() && !result.path("invite").isNull();
            int devices = result.path("devices").isArray() ? result.path("devices").size() : 0;
            String pairing = result.path("pairingState").asText("unknown");
            String mode = result.path("connectionMode").asText("unknown");
            String key = "pairing=" + pairing + ",invite=" + invite + ",devices=" + devices + ",mode=" + mode;
            logStatusDiagnostic(key, "手机连接诊断：配对状态={}，有效配对码={}，已配对设备数={}，连接模式={}{}", pairing, invite, devices, mode,
                !invite && devices > 0 ? "；前端将显示设备列表，选择‘添加设备’生成新码" : "");
        } else if ("pair".equals(operation)) {
            log.info("手机连接诊断：配对码申请成功，有效配对码={}，二维码图像={}", !result.path("code").asText("").isBlank(),
                !result.path("image").asText("").isBlank());
        }
    }

    /** 轮询会反复遇到同一状态，只有诊断结果发生变化时才再记一条日志。 */
    private void logStatusDiagnostic(String key, String message, Object... arguments) {
        if (!key.equals(lastStatusDiagnostic)) {
            lastStatusDiagnostic = key;
            log.info(message, arguments);
        }
    }

    /** 只转发约定好的设备操作，不能让调用方任意指定管理地址。 */
    private static String operationPath(String operation) {
        return switch (operation) {
            case "status" -> "/api/status";
            case "pair" -> "/api/pair";
            case "revoke" -> "/api/revoke";
            default -> throw new IllegalArgumentException("不支持的设备操作");
        };
    }
}
