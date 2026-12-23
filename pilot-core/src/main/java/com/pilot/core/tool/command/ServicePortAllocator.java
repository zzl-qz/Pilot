package com.pilot.core.tool.command;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.function.IntPredicate;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import com.pilot.core.exec.OsSandbox;
import com.pilot.core.util.HostOs;
import com.pilot.core.util.Texts;

import lombok.extern.slf4j.Slf4j;

/**
 * 本机回环端口分配与跨平台端口占用诊断工具：负责空闲端口校验、防受保护端口冲突分配及 Windows/macOS/Linux 占用进程识别
 */
@Slf4j
final class ServicePortAllocator {

    private static final int PORT_CHECK_TIMEOUT_MS = 100; // 单次回环端口监听嗅探超时毫秒数
    private static final long PORT_OWNER_DIAG_TIMEOUT_MS = 1_200L; // 端口占用诊断命令超时毫秒数
    private static final int PORT_OWNER_MAX_OUTPUT_BYTES = 64 * 1024; // 端口占用诊断输出最大读取字节数
    private static final int MAX_PORT_ALLOC_ATTEMPTS = 16; // 随机分配回环端口的最大重试次数
    private static final Pattern SS_USER_PATTERN = Pattern.compile("\"([^\"]+)\",pid=(\\d+)"); // Linux ss 输出进程信息匹配模式
    private static final Pattern NETSTAT_LINE_PATTERN =
        Pattern.compile("(?i)^\\s*TCP\\s+\\S+:(\\d{1,5})\\s+\\S+\\s+LISTENING\\s+(\\d+)\\s*$"); // Windows netstat 监听行匹配模式

    private ServicePortAllocator() {
    }

    static Integer resolveServicePort(Integer requestedPort, boolean autoPort) throws IOException {
        if (requestedPort == null || (autoPort && !isLoopbackPortFree(requestedPort))) {
            return autoPort ? allocateLoopbackPort() : null;
        }
        if (isLoopbackPortFree(requestedPort)) {
            return requestedPort;
        }
        String owner = diagnosePortOwner(requestedPort);
        String note = owner.isEmpty() ? "" : "（占用进程：" + owner + "）";
        throw new IllegalStateException("端口 " + requestedPort + " 已被占用" + note + "；可改传 autoPort=true 自动分配空闲回环端口");
    }

    static String diagnosePortOwner(int port) {
        if (port < 1 || port > 65535) {
            return "";
        }
        try {
            Map<Long, String> owners = HostOs.isWindows()
                ? parseNetstatOutput(runDiagnosticCommand(List.of("netstat", "-ano", "-p", "TCP")), port)
                : parseLsofOutput(
                    runDiagnosticCommand(List.of("lsof", "-nP", "-iTCP:" + port, "-sTCP:LISTEN", "-F", "pcn")));
            if (!HostOs.isWindows() && owners.isEmpty()) {
                owners = parseSsOutput(runDiagnosticCommand(List.of("ss", "-ltnp", "sport", "=", ":" + port)));
            }
            return formatPortOwners(owners);
        } catch (RuntimeException e) {
            log.debug("诊断端口 {} 占用进程失败：{}", port, e.getMessage());
            return "";
        }
    }

    static Map<Long, String> parseLsofOutput(String output) {
        Map<Long, String> owners = new LinkedHashMap<>();
        Long currentPid = null;
        for (String line : output == null || output.isBlank() ? new String[0] : output.split("\\R")) {
            if (line.length() < 2) {
                continue;
            }
            String value = line.substring(1).strip();
            if (line.charAt(0) == 'p') {
                currentPid = parsePositiveLong(value);
                if (currentPid != null) {
                    owners.putIfAbsent(currentPid, "");
                }
            } else if (line.charAt(0) == 'c' && currentPid != null && !value.isEmpty()) {
                owners.put(currentPid, value);
            }
        }
        return owners;
    }

    static Map<Long, String> parseSsOutput(String output) {
        Map<Long, String> owners = new LinkedHashMap<>();
        Matcher m = output == null || output.isBlank() ? null : SS_USER_PATTERN.matcher(output);
        while (m != null && m.find()) {
            Long pid = parsePositiveLong(m.group(2));
            if (pid != null) {
                owners.putIfAbsent(pid, m.group(1));
            }
        }
        return owners;
    }

    static Map<Long, String> parseNetstatOutput(String output, int port) {
        Map<Long, String> owners = new LinkedHashMap<>();
        for (String line : output == null || output.isBlank() ? new String[0] : output.split("\\R")) {
            Matcher m = NETSTAT_LINE_PATTERN.matcher(line);
            if (m.matches()) {
                Long foundPort = parsePositiveLong(m.group(1));
                Long pid = parsePositiveLong(m.group(2));
                if (foundPort != null && foundPort.intValue() == port && pid != null) {
                    owners.putIfAbsent(pid, "");
                }
            }
        }
        return owners;
    }

    static String formatPortOwners(Map<Long, String> owners) {
        if (owners == null || owners.isEmpty()) {
            return "";
        }
        return owners.entrySet().stream().limit(3).map(entry -> {
            long pid = entry.getKey();
            String fallback = entry.getValue() == null ? "" : entry.getValue().strip();
            String resolved =
                ProcessHandle.of(pid).map(h -> h.info().commandLine().orElse(h.info().command().orElse(""))).orElse("");
            String display = !resolved.isBlank() ? Texts.oneLine(resolved, 96) : fallback;
            return display.isEmpty() ? "PID " + pid : "PID " + pid + " (" + display + ")";
        }).reduce((a, b) -> a + ", " + b).orElse("");
    }

    static boolean isLoopbackPortFree(int port) {
        return isLoopbackPortFree(port, ServicePortAllocator::isPortListening,
            p -> tryBind(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), p)),
            p -> tryBind(new InetSocketAddress(p)));
    }

    static boolean isLoopbackPortFree(int port, IntPredicate listeningCheck, ServiceReadinessProbe.PortBinder loopbackBind,
        ServiceReadinessProbe.PortBinder wildcardBind) {
        if (port < 1 || port > 65535 || OsSandbox.protectedLocalPorts().contains(port) || listeningCheck.test(port)) {
            return false;
        }
        try {
            loopbackBind.bind(port);
            return true;
        } catch (IOException e) {
            if (!isPermissionDenied(e)) {
                log.debug("回环端口 {} 试绑失败，判定为已占用：{}", port, e.getMessage());
                return false;
            }
            // 部分平台低端口试绑 127.0.0.1 报 EACCES 时降级通配地址二次验证
            try {
                wildcardBind.bind(port);
                return true;
            } catch (IOException wildcardError) {
                log.debug("通配端口 {} 试绑失败，判定为不可用：{}", port, wildcardError.getMessage());
                return false;
            }
        }
    }

    static boolean isPermissionDenied(IOException e) {
        String msg = e == null || e.getMessage() == null ? "" : e.getMessage().toLowerCase(Locale.ROOT);
        return !msg.contains("address already in use") && !msg.contains("in use") && (msg.contains("permission denied")
            || msg.contains("access is denied") || msg.contains("eacces") || msg.contains("operation not permitted"));
    }

    static int allocateLoopbackPort() throws IOException {
        Set<Integer> protectedPorts = OsSandbox.protectedLocalPorts();
        InetAddress loopback = InetAddress.getByName("127.0.0.1");
        for (int attempt = 0; attempt < MAX_PORT_ALLOC_ATTEMPTS; attempt++) {
            try (ServerSocket socket = new ServerSocket()) {
                socket.setReuseAddress(false);
                socket.bind(new InetSocketAddress(loopback, 0));
                if (socket.getLocalPort() > 0 && !protectedPorts.contains(socket.getLocalPort())) {
                    return socket.getLocalPort();
                }
            }
        }
        throw new IOException("无法分配空闲本机回环端口");
    }

    static boolean tryTcpConnect(String host, int port, int timeoutMs) {
        try (Socket socket = new Socket()) {
            socket.connect(new InetSocketAddress(InetAddress.getByName(host), port), timeoutMs);
            return true;
        } catch (IOException | RuntimeException e) {
            return false;
        }
    }

    private static boolean isPortListening(int port) {
        return tryTcpConnect("127.0.0.1", port, PORT_CHECK_TIMEOUT_MS)
            || tryTcpConnect("::1", port, PORT_CHECK_TIMEOUT_MS);
    }

    private static void tryBind(InetSocketAddress address) throws IOException {
        try (ServerSocket socket = new ServerSocket()) {
            socket.setReuseAddress(true);
            socket.bind(address);
        }
    }

    private static Long parsePositiveLong(String raw) {
        try {
            long value = Long.parseLong(raw);
            return value > 0 ? value : null;
        } catch (NumberFormatException e) {
            log.debug("忽略无法解析的端口诊断数字：{}", raw);
            return null;
        }
    }

    private static String runDiagnosticCommand(List<String> command) {
        Process proc = null;
        try {
            proc = new ProcessBuilder(command).redirectErrorStream(true).start();
            byte[] buf = proc.getInputStream().readNBytes(PORT_OWNER_MAX_OUTPUT_BYTES);
            if (!proc.waitFor(PORT_OWNER_DIAG_TIMEOUT_MS, TimeUnit.MILLISECONDS)) {
                proc.destroyForcibly();
                return "";
            }
            return new String(buf, StandardCharsets.UTF_8);
        } catch (IOException | InterruptedException e) {
            if (e instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
            if (proc != null) {
                proc.destroyForcibly();
            }
            return "";
        }
    }
}
