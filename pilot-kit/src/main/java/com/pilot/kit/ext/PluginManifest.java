package com.pilot.kit.ext;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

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
        id = id == null ? "" : id.strip();
        version = version == null || version.isBlank() ? "0.1.0" : version.strip();
        command = command == null ? List.of() : List.copyOf(command);
        requires = requires == null ? List.of() : List.copyOf(requires);
        permissions = permissions == null ? List.of() : List.copyOf(permissions);
        env = env == null ? Map.of() : Map.copyOf(env);
        timeoutSeconds = timeoutSeconds <= 0 ? DEFAULT_TIMEOUT_SECONDS : Math.min(MAX_TIMEOUT_SECONDS, timeoutSeconds);
        if (!VALID_ID.matcher(id).matches()) {
            throw new IllegalArgumentException("插件 id 非法（仅允许小写字母、数字、点、短横线、下划线）：" + id);
        }
        if (command.isEmpty() || command.getFirst() == null || command.getFirst().isBlank()) {
            throw new IllegalArgumentException("插件 " + id + " 必须提供非空启动命令 command");
        }
    }

    /** 从插件目录中的 {@code manifest.json} 加载清单，并把 {@code ${pluginDir}} 占位符替换为真实目录路径。 */
    public static PluginManifest load(ObjectMapper mapper, Path manifestPath) throws IOException {
        if (!Files.isRegularFile(manifestPath)) {
            throw new IOException("插件清单不存在：" + manifestPath);
        }
        Path pluginDir = manifestPath.toAbsolutePath().normalize().getParent();
        PluginManifest raw = mapper.readValue(Files.readString(manifestPath), PluginManifest.class);
        List<String> resolvedCmd = new ArrayList<>(raw.command().size());
        for (String token : raw.command()) {
            resolvedCmd.add(token.replace("${pluginDir}", pluginDir.toString()));
        }
        Map<String, String> resolvedEnv = new LinkedHashMap<>();
        raw.env()
            .forEach((k, v) -> resolvedEnv.put(k, v == null ? "" : v.replace("${pluginDir}", pluginDir.toString())));
        return new PluginManifest(raw.id(), raw.version(), resolvedCmd, raw.requires(), raw.permissions(), resolvedEnv,
            raw.timeoutSeconds());
    }
}
