package com.pilot.kit.ext;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;

import com.pilot.kit.util.Checks;
import com.pilot.kit.util.Copies;

import tools.jackson.databind.ObjectMapper;

/**
 * 跨进程扩展插件清单（P6）：声明插件标识、启动命令、所需核心契约（{@code id@major}）与权限边界。
 */
public record PluginManifest(String id, String version, List<String> command, List<String> requires,
    List<String> permissions, Map<String, String> env, int timeoutSeconds) {
    private static final Pattern VALID_ID = Pattern.compile("^[a-z0-9][a-z0-9._-]{0,63}$");
    public static final int DEFAULT_TIMEOUT_SECONDS = 15;
    public static final int MAX_TIMEOUT_SECONDS = 120;

    public PluginManifest {
        id = Copies.trimmed(id);
        version = Copies.trimmedOr(version, "0.1.0");
        command = Copies.list(command);
        requires = Copies.list(requires);
        permissions = Copies.list(permissions);
        env = Copies.map(env);
        timeoutSeconds = timeoutSeconds <= 0 ? DEFAULT_TIMEOUT_SECONDS : Math.min(MAX_TIMEOUT_SECONDS, timeoutSeconds);
        String idForMessage = id;
        Checks.isTrue(VALID_ID.matcher(id).matches(),
            () -> new IllegalArgumentException("插件 id 非法（仅允许小写字母、数字、点、短横线、下划线）：" + idForMessage));
        Checks.isTrue(!command.isEmpty() && !command.getFirst().isBlank(),
            () -> new IllegalArgumentException("插件 " + idForMessage + " 必须提供非空启动命令 command"));
    }

    /**
     * 从插件目录中的 {@code manifest.json} 加载清单，并把 {@code ${pluginDir}} 占位符替换为真实目录路径。
     * 启动命令里的 {@code python3} 在 Windows 上通常不存在，这里统一按本机可执行名改写。
     */
    public static PluginManifest load(ObjectMapper mapper, Path manifestPath) throws IOException {
        Checks.isTrue(Files.isRegularFile(manifestPath), () -> new IOException("插件清单不存在：" + manifestPath));
        Path pluginDir = manifestPath.toAbsolutePath().normalize().getParent();
        PluginManifest raw = mapper.readValue(Files.readString(manifestPath), PluginManifest.class);
        List<String> resolvedCmd = new ArrayList<>(raw.command().size());
        for (int i = 0; i < raw.command().size(); i++) {
            String token = raw.command().get(i).replace("${pluginDir}", pluginDir.toString());
            resolvedCmd.add(i == 0 ? resolveInterpreter(token) : token);
        }
        Map<String, String> resolvedEnv = new LinkedHashMap<>();
        raw.env()
            .forEach((k, v) -> resolvedEnv.put(k, v == null ? "" : v.replace("${pluginDir}", pluginDir.toString())));
        return new PluginManifest(raw.id(), raw.version(), resolvedCmd, raw.requires(), raw.permissions(), resolvedEnv,
            raw.timeoutSeconds());
    }

    /** 插件清单写的是跨平台的通用解释器名，落到具体机器上时换成真实存在的那个。 */
    private static String resolveInterpreter(String token) {
        if (!"python3".equals(token)) {
            return token;
        }
        return executableOnPath("python3") ? token : executableOnPath("python") ? "python" : "py";
    }

    private static boolean executableOnPath(String name) {
        String path = System.getenv("PATH");
        if (path == null) {
            return false;
        }
        List<String> candidates = System.getProperty("os.name", "").toLowerCase(Locale.ROOT).startsWith("windows")
            ? List.of(name, name + ".exe", name + ".cmd", name + ".bat") : List.of(name);
        for (String dir : path.split(File.pathSeparator)) {
            if (dir.isBlank()) {
                continue;
            }
            for (String candidate : candidates) {
                if (Files.isRegularFile(Path.of(dir, candidate))) {
                    return true;
                }
            }
        }
        return false;
    }
}
