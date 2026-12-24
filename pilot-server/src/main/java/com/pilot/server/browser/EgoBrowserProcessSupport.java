package com.pilot.server.browser;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

import org.springframework.core.io.ClassPathResource;

import com.pilot.core.browser.BrowserBackend.BrowserException;
import com.pilot.core.browser.BrowserBackend.Reply;
import com.pilot.core.exec.ProcessSupport;
import com.pilot.core.util.HostOs;
import com.pilot.kit.util.Copies;
import com.pilot.server.browser.EgoBrowserBackend.CommandOutput;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * Ego Lite 子进程与桥接协议辅助：负责跨平台可执行探测、脚本模板拼装、子进程 I/O 执行与结果解析。
 */
final class EgoBrowserProcessSupport {

    private static final String TEMPLATE_RESOURCE = "browser/ego-bridge-template.mjs"; // 桥接脚本资源路径
    private static final Pattern LINE_BREAK = Pattern.compile("\\R"); // 跨平台换行切分
    private static final Pattern WHITESPACE_RUN = Pattern.compile("\\s+"); // 连续空白归一

    private EgoBrowserProcessSupport() {
    }

    /** 跨平台按优先级查找本机 ego-browser 可执行路径 */
    static Path locateExecutable(String osName, Path userHome, Map<String, String> env, Path explicit) {
        if (explicit != null && isRunnableFile(explicit)) {
            return explicit.toAbsolutePath().normalize();
        }
        // 显式指定的命令用不了时，先查 PATH，再查常见安装目录。
        List<String> names = HostOs.isWindows(osName) ? List.of("ego-browser.exe", "ego-browser.cmd", "ego-browser")
            : List.of("ego-browser");
        String pathVar = envIgnoreCase(env, "PATH");
        Path fromPath = locateInPathEnv(pathVar, osName, names);
        if (fromPath != null) return fromPath;
        Path home = userHome == null ? Path.of(".") : userHome;
        for (Path candidate : standardInstallCandidates(osName, home, env)) {
            if (isRunnableFile(candidate)) return candidate.toAbsolutePath().normalize();
        }
        return null;
    }

    /** Windows 盘符本身带冒号，拆分 PATH 要用分号。 */
    private static Path locateInPathEnv(String pathVar, String osName, List<String> names) {
        if (pathVar.isBlank()) return null;
        String sep = HostOs.isWindows(osName) ? ";" : ":";
        for (String dir : pathVar.split(sep)) {
            Path found = locateInDir(dir, names);
            if (found != null) return found;
        }
        return null;
    }

    private static Path locateInDir(String dir, List<String> names) {
        if (dir.isBlank()) return null;
        String trimmed = dir.strip();
        for (String name : names) {
            Path candidate = Path.of(trimmed, name);
            if (isRunnableFile(candidate)) return candidate.toAbsolutePath().normalize();
        }
        return null;
    }

    /** 枚举各平台默认的 ego-browser 标准安装位置 */
    static List<Path> standardInstallCandidates(String osName, Path home, Map<String, String> env) {
        List<Path> list = new ArrayList<>();
        if (HostOs.isWindows(osName)) {
            // Windows 用户可能改过本地应用目录，只有找不到环境变量才按默认位置拼。
            String localAppData = envIgnoreCase(env, "LOCALAPPDATA");
            Path base = localAppData.isBlank() ? home.resolve("AppData").resolve("Local") : Path.of(localAppData);
            list.add(base.resolve("ego").resolve("bin").resolve("ego-browser.exe"));
            list.add(base.resolve("Programs").resolve("ego").resolve("ego-browser.exe"));
            list.add(home.resolve(".local").resolve("bin").resolve("ego-browser.exe"));
            return list;
        }
        list.add(home.resolve(".local").resolve("bin").resolve("ego-browser"));
        list.add(Path.of("/opt/homebrew/bin/ego-browser"));
        list.add(Path.of("/usr/local/bin/ego-browser"));
        return list;
    }

    /** 读取环境变量或系统属性显式指定的 ego-browser 可执行路径 */
    static Path explicitFromEnvironment() {
        String env = System.getenv("PILOT_EGO_BIN");
        if (env != null && !env.isBlank()) {
            return Path.of(env.strip());
        }
        String prop = System.getProperty("pilot.browser.ego-bin", "");
        return prop.isBlank() ? null : Path.of(prop.strip());
    }

    /** 加载类路径下的 Ego Lite Node.js 桥接脚本模板 */
    static String loadTemplate() {
        ClassPathResource res = new ClassPathResource(TEMPLATE_RESOURCE);
        try (InputStream in = res.getInputStream()) {
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new IllegalStateException("无法加载 Ego Lite 桥接模板：" + TEMPLATE_RESOURCE, e);
        }
    }

    /** 序列化结构化请求载荷并拼接到桥接模板前，零 Shell 拼接 */
    static String buildRunnerScript(ObjectMapper mapper, String bridgeTemplate, String spaceName, Object spaceId,
        String activePageLabel, boolean reclaim, Map<String, Object> command) {
        Map<String, Object> req = new LinkedHashMap<>();
        req.put("spaceName", spaceName);
        req.put("spaceId", spaceId);
        req.put("pageLabel", activePageLabel);
        req.put("reclaim", reclaim);
        req.put("command", command);
        try {
            return "const __PILOT_REQ__ = " + mapper.writeValueAsString(req) + ";\n" + bridgeTemplate;
        } catch (RuntimeException e) {
            throw new BrowserException("序列化 Ego Lite 请求失败：" + e.getMessage());
        }
    }

    /** 启动外部子进程，通过 stdin 写入脚本并在超时内并行采集标准输出与错误流 */
    static CommandOutput runProcess(List<String> command, String stdin, Duration timeout)
        throws IOException, InterruptedException {
        ProcessBuilder pb = new ProcessBuilder(command);
        Process process = pb.start();
        try {
            writeStdinAndClose(process, stdin);
            StringBuilder stdout = new StringBuilder();
            StringBuilder stderr = new StringBuilder();
            // 两个输出流一起读，免得其中一个管道写满后进程卡住。
            Thread outReader = readStreamAsync(process.getInputStream(), stdout);
            Thread errReader = readStreamAsync(process.getErrorStream(), stderr);
            boolean finished = process.waitFor(Math.max(1000L, timeout.toMillis()), TimeUnit.MILLISECONDS);
            if (!finished) {
                ProcessSupport.terminate(process);
                throw new IOException("执行超时（" + timeout.toSeconds() + "s）");
            }
            // 进程退出时读线程可能还没拿到最后一行，给它们一点时间收尾。
            outReader.join(1000L);
            errReader.join(1000L);
            return new CommandOutput(process.exitValue(), stdout.toString(), stderr.toString());
        } finally {
            // 等待途中抛错或被中断，也不能把子进程留在后台。
            if (process.isAlive()) {
                ProcessSupport.terminate(process);
            }
        }
    }

    /** 从 stdout/stderr 中逆序扫描结构化结果标记并解析 JSON 载荷 */
    static JsonNode parseResultPayload(ObjectMapper mapper, CommandOutput out) {
        String stdout = Copies.text(out.getStdout());
        String stderr = Copies.text(out.getStderr());
        // 结果标记通常在标准输出里，也可能被工具写到错误流。
        JsonNode found = scanMarker(mapper, stdout);
        if (found != null) {
            return found;
        }
        found = scanMarker(mapper, stderr);
        if (found != null) {
            return found;
        }
        // 两边都没找到结果，只取一小段错误信息方便排查。
        String detail = Copies.firstNonBlank(stderr, stdout, "exitCode=" + out.getExitCode());
        if (detail.length() > 400) {
            detail = detail.substring(0, 400) + "…";
        }
        throw new BrowserException("Ego Lite 未返回结构化结果：" + detail);
    }

    /** 提取 ego-browser --version 的前 3 行有效版本摘要（跳过升级提示行） */
    static String extractVersionSummary(String stdout) {
        if (stdout == null || stdout.isBlank()) {
            return "unknown";
        }
        List<String> lines = new ArrayList<>();
        for (String line : LINE_BREAK.split(stdout)) {
            String trimmed = line.strip();
            // 过滤升级通知和空行，免得界面把提示当成版本号。
            if (!trimmed.isEmpty() && !trimmed.startsWith("[ego-browser:notice]")) {
                lines.add(trimmed);
            }
            if (lines.size() >= 3) {
                break;
            }
        }
        return lines.isEmpty() ? "unknown" : String.join(" · ", lines);
    }

    /** 提取子进程载荷中的任务空间 ID，缺失时沿用旧值 */
    static Object resolveSpaceId(JsonNode payload, Object fallbackSpaceId) {
        JsonNode spaceNode = payload.path("spaceId");
        if (spaceNode.isNumber()) {
            return spaceNode.asLong();
        }
        return spaceNode.isString() ? spaceNode.asString() : fallbackSpaceId;
    }

    /** 将 Ego Lite 响应载荷装配为标准 BrowserBackend.Reply */
    static Reply buildReply(JsonNode payload, Object spaceId) {
        String text = payload.path("text").asString("");
        String screenshot = payload.path("screenshot").isNull() ? null : payload.path("screenshot").asString(null);
        String url = payload.path("url").asString("");
        String title = payload.path("title").asString("");
        Map<String, Object> meta = new LinkedHashMap<>();
        meta.put("engine", "ego");
        // 只有确实拿到的字段才放进回复，缺少网址时别覆盖已知的页面信息。
        if (!url.isEmpty()) {
            meta.put("url", url);
        }
        if (!title.isEmpty()) {
            meta.put("title", title);
        }
        if (spaceId != null) {
            meta.put("spaceId", spaceId);
        }
        return new Reply(text, screenshot, meta);
    }

    /** 根据会话编号与可读任务标签构造 Ego Lite 任务空间名称 */
    static String buildSpaceName(String sid, String label) {
        String suffix = shortHash(sid);
        String shortSuffix = suffix.length() > 4 ? suffix.substring(0, 4) : suffix;
        String clean = sanitizeLabel(label);
        if (clean.isEmpty() || "子代理浏览器".equals(clean) || "主会话".equals(clean)) {
            return "Pilot 浏览器-" + shortSuffix;
        }
        return "Pilot · " + clean + " (" + shortSuffix + ")";
    }

    /** 清洗并截断会话标签，去除换行与多余空白 */
    static String sanitizeLabel(String label) {
        if (label == null || label.isBlank()) {
            return "";
        }
        String compact = WHITESPACE_RUN.matcher(label).replaceAll(" ").strip();
        return compact.length() > 24 ? compact.substring(0, 24) : compact;
    }

    /** 脚本写完就关闭输入流，哪怕脚本为空也得让对端知道输入结束。 */
    private static void writeStdinAndClose(Process process, String stdin) throws IOException {
        if (stdin == null || stdin.isEmpty()) {
            process.getOutputStream().close();
            return;
        }
        try (OutputStream os = process.getOutputStream()) {
            os.write(stdin.getBytes(StandardCharsets.UTF_8));
            os.flush();
        }
    }

    /** 从末尾找这次执行的结果，跳过普通日志。 */
    private static JsonNode scanMarker(ObjectMapper mapper, String stream) {
        if (stream == null || stream.isEmpty()) return null;
        String[] lines = LINE_BREAK.split(stream);
        // 同一次输出里可能有多行带标记，只取最后一行。
        for (int i = lines.length - 1; i >= 0; i--) {
            String line = lines[i].strip();
            if (!line.startsWith(EgoBrowserBackend.RESULT_MARKER)) continue;
            String json = line.substring(EgoBrowserBackend.RESULT_MARKER.length()).strip();
            try {
                return mapper.readTree(json);
            } catch (RuntimeException e) {
                throw new BrowserException("解析 Ego Lite 响应失败：" + e.getMessage());
            }
        }
        return null;
    }

    /** 把读进程输出的工作放到单独的线程，主线程还能控制超时。 */
    private static Thread readStreamAsync(InputStream stream, StringBuilder target) {
        Thread thread = new Thread(() -> {
            try (InputStream in = stream) {
                target.append(new String(in.readAllBytes(), StandardCharsets.UTF_8));
            } catch (IOException ignored) {
                // 进程终止时流可能已关闭
            }
        }, "pilot-ego-io");
        thread.setDaemon(true);
        thread.start();
        return thread;
    }

    private static boolean isRunnableFile(Path path) {
        return path != null && Files.isRegularFile(path) && Files.isExecutable(path);
    }

    /** 不同的启动方式可能把 PATH 写成 Path。 */
    private static String envIgnoreCase(Map<String, String> env, String key) {
        if (env == null || key == null) {
            return "";
        }
        String exact = env.get(key);
        if (exact != null) {
            return exact;
        }
        // 先用完全同名的键，没找到再忽略大小写。
        for (Map.Entry<String, String> entry : env.entrySet()) {
            if (key.equalsIgnoreCase(entry.getKey()) && entry.getValue() != null) {
                return entry.getValue();
            }
        }
        return "";
    }

    /** 给任务空间名加上由会话号算出的短后缀，减少同名冲突。 */
    private static String shortHash(String input) {
        int hash = 0x811c9dc5;
        for (int i = 0; i < input.length(); i++) {
            hash ^= input.charAt(i);
            hash *= 0x01000193;
        }
        return Integer.toHexString(hash);
    }
}
