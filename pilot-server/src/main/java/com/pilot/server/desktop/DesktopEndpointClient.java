package com.pilot.server.desktop;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.Locale;
import java.util.Optional;
import java.util.function.LongFunction;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import com.pilot.server.security.LocalControlGuard;

import lombok.Getter;
import lombok.extern.slf4j.Slf4j;

/**
 * 桌面窗口端点探测与本地控制面同步协作者：负责校验残留端点进程身份（防 PID 复用）、清理失效端点文件，
 * 以及通过 Tauri 本地控制端口同步控制令牌或聚焦已打开窗口。
 */
@Slf4j
final class DesktopEndpointClient {

    private static final Pattern PID = Pattern.compile("\"pid\"\\s*:\\s*(\\d+)");
    private static final Pattern CONTROL_PORT = Pattern.compile("\"controlPort\"\\s*:\\s*(\\d+)");
    private static final Pattern TOKEN = Pattern.compile("\"token\"\\s*:\\s*\"([^\"]+)\"");
    private static final Pattern START_MILLIS = Pattern.compile("\"startMillis\"\\s*:\\s*(\\d+)");
    private static final Pattern WORKBENCH_ORIGIN = Pattern.compile("\"workbenchOrigin\"\\s*:\\s*\"([^\"]*)\"");
    private static final long START_TOLERANCE_MILLIS = 10_000L; // 允许两个进程间墙钟存在少量偏差，同时识别 PID 复用
    private static final Duration HTTP_TIMEOUT = Duration.ofSeconds(2); // 本地控制端点请求超时

    private DesktopEndpointClient() {
    }

    enum SyncOutcome {
        SYNCED, ORIGIN_MISMATCH, FAILED
    }

    @Getter
    static class RunningEndpoint {
        private final int controlPort; // Tauri 本地控制 HTTP 端口
        private final String token; // 控制端点访问令牌
        private final String workbenchOrigin; // 桌面壳当前绑定的工作台源地址

        RunningEndpoint(int controlPort, String token, String workbenchOrigin) {
            this.controlPort = controlPort;
            this.token = token;
            this.workbenchOrigin = workbenchOrigin;
        }
    }

    static boolean alreadyOpen(Path file) {
        return alreadyOpen(file, pid -> ProcessHandle.of(pid).filter(ProcessHandle::isAlive)
            .flatMap(handle -> handle.info().command()).orElse(null));
    }

    /**
     * 校验桌面窗口是否已在运行：端点文件必须完整、对应 PID 存活且属于桌面壳进程，
     * 且启动时间戳偏差在容忍范围内，防止 Windows 等系统复用 PID 导致误判。
     */
    static boolean alreadyOpen(Path file, LongFunction<String> commandOf) {
        if (file == null || !Files.isRegularFile(file)) {
            return false;
        }
        try {
            String json = Files.readString(file);
            Matcher matcher = PID.matcher(json);
            if (!matcher.find()) {
                return discardAndFalse(file);
            }
            // 窗口异常退出时文件可能还在，先确认进程还活着。
            long pid = Long.parseLong(matcher.group(1));
            Optional<ProcessHandle> handle = ProcessHandle.of(pid);
            if (handle.isEmpty() || !handle.get().isAlive()) {
                return discardAndFalse(file);
            }
            // 系统可能把旧进程号分给了别的程序，再核对启动命令和启动时间。
            String command = commandOf.apply(pid);
            if (command != null && !isDesktopShell(command)) {
                return discardAndFalse(file);
            }
            if (!CONTROL_PORT.matcher(json).find() || !TOKEN.matcher(json).find()) return discardAndFalse(file);
            if (!isStartTimeMatched(handle.get(), json)) return discardAndFalse(file);
            return true;
        } catch (IOException | NumberFormatException e) {
            return false;
        }
    }

    /** 进程号可能被复用，有启动时间可比时再核对一次，旧记录缺时间时仍允许继续检查。 */
    private static boolean isStartTimeMatched(ProcessHandle handle, String json) {
        Matcher start = START_MILLIS.matcher(json);
        if (!start.find()) return true;
        Optional<Instant> actual = handle.info().startInstant();
        if (actual.isEmpty()) return true;
        return Math.abs(actual.get().toEpochMilli() - Long.parseLong(start.group(1))) <= START_TOLERANCE_MILLIS;
    }

    /** 统一按路径分隔符归一，兼容 Windows / macOS / Linux 的 Tauri 桌面壳可执行文件路径。 */
    static boolean isDesktopShell(String command) {
        if (command == null) {
            return false;
        }
        String name = command.toLowerCase(Locale.ROOT).replace('\\', '/');
        return name.contains("pilot-desktop-tauri") || name.contains("pilot.app") || name.endsWith("/pilot")
            || name.contains("pilot.exe");
    }

    /** 向运行中的桌面壳推送最新本地控制令牌或请求聚焦窗口；跨端口运行时跳过同步以防覆盖其他实例会话。 */
    static SyncOutcome syncRunningWindow(Path endpointFile, String webUrl, LocalControlGuard localControlGuard) {
        Optional<RunningEndpoint> endpoint = readRunningEndpoint(endpointFile);
        if (endpoint.isEmpty()) {
            return SyncOutcome.FAILED;
        }
        RunningEndpoint target = endpoint.get();

        // 源地址不一致时跳过推送，避免覆盖绑定在其他端口上的桌面窗口会话
        String expectedOrigin = normalizeOrigin(webUrl);
        if (target.getWorkbenchOrigin() != null && !target.getWorkbenchOrigin().isBlank()
            && !normalizeOrigin(target.getWorkbenchOrigin()).equals(expectedOrigin)) {
            log.warn("运行中的 Tauri 桌面窗口绑定在 {}，与当前服务 {} 不一致，跳过令牌同步以免覆盖其会话", target.getWorkbenchOrigin(),
                expectedOrigin);
            return SyncOutcome.ORIGIN_MISMATCH;
        }

        boolean hasGuard = localControlGuard != null && localControlGuard.enabled() && localControlGuard.token() != null
            && !localControlGuard.token().isBlank();
        String route = hasGuard ? "/sync-control-token" : "/focus";
        String body =
            hasGuard ? "{\"controlToken\":\"" + escapeJson(localControlGuard.token()) + "\",\"focus\":true}" : "{}";

        try (HttpClient client = HttpClient.newBuilder().connectTimeout(HTTP_TIMEOUT).build()) {
            HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create("http://127.0.0.1:" + target.getControlPort() + route)).timeout(HTTP_TIMEOUT)
                .header("X-Pilot-Token", target.getToken()).header("Content-Type", "application/json; charset=utf-8")
                .POST(HttpRequest.BodyPublishers.ofString(body)).build();
            HttpResponse<String> response = client.send(request, HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() >= 200 && response.statusCode() < 300) {
                log.info("已向运行中的 Tauri 桌面窗口同步工作台控制令牌（端口={}）", target.getControlPort());
                return SyncOutcome.SYNCED;
            }
            log.warn("向运行中的 Tauri 桌面窗口同步控制令牌失败（HTTP {}）", response.statusCode());
        } catch (Exception e) {
            log.warn("向运行中的 Tauri 桌面窗口同步控制令牌异常：{}", e.getMessage());
        }
        return SyncOutcome.FAILED;
    }

    /** 读取窗口留下的控制地址，文件只写了一半时先放弃这次连接。 */
    static Optional<RunningEndpoint> readRunningEndpoint(Path file) {
        if (file == null || !Files.isRegularFile(file)) {
            return Optional.empty();
        }
        try {
            String json = Files.readString(file);
            Matcher portMatcher = CONTROL_PORT.matcher(json);
            Matcher tokenMatcher = TOKEN.matcher(json);
            if (!portMatcher.find() || !tokenMatcher.find()) {
                return Optional.empty();
            }
            // 控制端口和令牌必须成对有效，不能拿着空令牌去联系窗口。
            int port = Integer.parseInt(portMatcher.group(1));
            String token = tokenMatcher.group(1);
            if (port <= 0 || port > 65535 || token.isBlank()) {
                return Optional.empty();
            }
            // 老版本可能没记工作台地址，留给调用方判断能否同步。
            Matcher originMatcher = WORKBENCH_ORIGIN.matcher(json);
            String origin = originMatcher.find() ? originMatcher.group(1) : "";
            return Optional.of(new RunningEndpoint(port, token, origin));
        } catch (IOException | NumberFormatException e) {
            return Optional.empty();
        }
    }

    private static String normalizeOrigin(String value) {
        String trimmed = value == null ? "" : value.strip().toLowerCase(Locale.ROOT);
        while (trimmed.endsWith("/")) {
            trimmed = trimmed.substring(0, trimmed.length() - 1);
        }
        return trimmed;
    }

    private static String escapeJson(String value) {
        return value.replace("\\", "\\\\").replace("\"", "\\\"");
    }

    /** 删不掉旧文件也不能把它算作窗口还开着。 */
    private static boolean discardAndFalse(Path file) {
        try {
            Files.deleteIfExists(file);
        } catch (IOException ignored) {
            // 只读或并发写入时保留即可，下次启动会再校验一次
        }
        return false;
    }
}
