package com.pilot.kit.ext;

import com.pilot.kit.util.Checks;
import com.pilot.kit.util.Copies;
import lombok.Getter;
import lombok.Setter;
import tools.jackson.databind.ObjectMapper;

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

/**
 * 跨进程扩展插件清单模型
 */
@Getter
@Setter
public class PluginManifest {

    private static final Pattern VALID_ID = Pattern.compile("^[a-z0-9][a-z0-9._-]{0,63}$");
    public static final int DEFAULT_TIMEOUT_SECONDS = 15;
    public static final int MAX_TIMEOUT_SECONDS = 120;

    private String id = ""; // 插件唯一标识
    private String version = "0.1.0"; // 插件版本号
    private List<String> command = List.of(); // 子进程启动命令及参数
    private List<String> requires = List.of(); // 所需核心契约版本列表
    private List<String> permissions = List.of(); // 声明请求的权限列表
    private Map<String, String> env = Map.of(); // 附加环境变量
    private int timeoutSeconds = DEFAULT_TIMEOUT_SECONDS; // 单次 RPC 超时秒数

    public PluginManifest() {
    }

    public PluginManifest(String id, String version, List<String> command, List<String> requires,
                          List<String> permissions, Map<String, String> env, int timeoutSeconds) {
        String cleanId = Copies.trimmed(id);
        List<String> cleanCommand = Copies.list(command);

        Checks.isTrue(VALID_ID.matcher(cleanId).matches(),
                "插件 id 非法（仅允许小写字母、数字、点、短横线、下划线）：" + cleanId);
        Checks.isTrue(!cleanCommand.isEmpty() && !cleanCommand.getFirst().isBlank(),
                "插件 " + cleanId + " 必须提供非空启动命令 command");

        this.id = cleanId;
        this.version = Copies.trimmedOr(version, "0.1.0");
        this.command = cleanCommand;
        this.requires = Copies.list(requires);
        this.permissions = Copies.list(permissions);
        this.env = Copies.map(env);
        this.timeoutSeconds = timeoutSeconds <= 0
                ? DEFAULT_TIMEOUT_SECONDS
                : Math.min(MAX_TIMEOUT_SECONDS, timeoutSeconds);
    }

    /**
     * 从 manifest.json 加载清单，替换 ${pluginDir} 占位符并适配本机解释器名称
     */
    public static PluginManifest load(ObjectMapper mapper, Path manifestPath) throws IOException {
        Checks.isTrue(Files.isRegularFile(manifestPath), () -> new IOException("插件清单不存在：" + manifestPath));

        Path pluginDir = manifestPath.toAbsolutePath().normalize().getParent();
        PluginManifest raw = mapper.readValue(Files.readString(manifestPath), PluginManifest.class);

        // 替换启动命令中的目录占位符与跨平台解释器名
        List<String> rawCommand = raw.getCommand() == null ? List.of() : raw.getCommand();
        List<String> resolvedCommand = new ArrayList<>(rawCommand.size());
        for (int i = 0; i < rawCommand.size(); i++) {
            String token = rawCommand.get(i).replace("${pluginDir}", pluginDir.toString());
            resolvedCommand.add(i == 0 ? resolveInterpreter(token) : token);
        }

        // 替换环境变量中的目录占位符
        Map<String, String> resolvedEnv = resolveEnv(raw.getEnv(), pluginDir);

        return new PluginManifest(raw.getId(), raw.getVersion(), resolvedCommand,
                raw.getRequires(), raw.getPermissions(), resolvedEnv, raw.getTimeoutSeconds());
    }

    private static Map<String, String> resolveEnv(Map<String, String> rawEnv, Path pluginDir) {
        if (rawEnv == null || rawEnv.isEmpty()) return Map.of();
        Map<String, String> resolved = new LinkedHashMap<>();
        String dirText = pluginDir.toString();
        for (Map.Entry<String, String> entry : rawEnv.entrySet()) {
            String value = entry.getValue();
            resolved.put(entry.getKey(), value == null ? "" : value.replace("${pluginDir}", dirText));
        }
        return resolved;
    }

    private static String resolveInterpreter(String token) {
        if (!"python3".equals(token)) return token;
        if (executableOnPath("python3")) return token;
        if (executableOnPath("python")) return "python";
        return "py";
    }

    private static boolean executableOnPath(String name) {
        String path = System.getenv("PATH");
        if (path == null) return false;

        boolean isWindows = System.getProperty("os.name", "").toLowerCase(Locale.ROOT).startsWith("windows");
        List<String> candidates = isWindows
                ? List.of(name, name + ".exe", name + ".cmd", name + ".bat")
                : List.of(name);

        for (String dir : path.split(File.pathSeparator)) {
            if (dir.isBlank()) continue;
            if (hasCandidateInDir(dir, candidates)) return true;
        }
        return false;
    }

    private static boolean hasCandidateInDir(String dir, List<String> candidates) {
        for (String candidate : candidates) {
            if (Files.isRegularFile(Path.of(dir, candidate))) return true;
        }
        return false;
    }
}
