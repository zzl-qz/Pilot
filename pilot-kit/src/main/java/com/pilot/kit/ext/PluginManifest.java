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
 * 插件清单（对应 manifest.json）：描述插件的标识、启动命令、所需版本、权限和单次调用超时
 */
@Getter
@Setter
public class PluginManifest {

    private static final Pattern VALID_ID = Pattern.compile("^[a-z0-9][a-z0-9._-]{0,63}$"); // 插件 id 白名单格式，防止带路径符号或奇怪字符
    public static final int DEFAULT_TIMEOUT_SECONDS = 15; // 未配置或配置非正数时的默认超时（秒）
    public static final int MAX_TIMEOUT_SECONDS = 120; // 超时上限（秒），避免单个插件长期卡死调用方

    private String id = ""; // 插件唯一标识
    private String version = "0.1.0"; // 插件版本号
    private List<String> command = List.of(); // 子进程启动命令及参数
    private List<String> requires = List.of(); // 所需核心契约版本列表
    private List<String> permissions = List.of(); // 声明请求的权限列表
    private Map<String, String> env = Map.of(); // 附加环境变量
    private int timeoutSeconds = DEFAULT_TIMEOUT_SECONDS; // 单次 RPC 超时秒数

    public PluginManifest() {
    }

    /**
     * 构造并校验插件清单，同时完成去空白、集合防御拷贝和超时封顶
     */
    public PluginManifest(String id, String version, List<String> command, List<String> requires,
                          List<String> permissions, Map<String, String> env, int timeoutSeconds) {
        // 先清洗再校验，id 格式不对或启动命令为空直接拒绝
        String cleanId = Copies.trimmed(id);
        List<String> cleanCommand = Copies.list(command);

        Checks.isTrue(VALID_ID.matcher(cleanId).matches(),
                "插件 id 非法（仅允许小写字母、数字、点、短横线、下划线）：" + cleanId);
        Checks.isTrue(!cleanCommand.isEmpty() && !cleanCommand.getFirst().isBlank(),
                "插件 " + cleanId + " 必须提供非空启动命令 command");

        // 集合字段统一做不可变拷贝，超时限制在 1..MAX_TIMEOUT_SECONDS 之间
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
     * 从磁盘 manifest.json 读取清单，把 ${pluginDir} 展开成真实目录并顺手适配本机 Python 命令名
     */
    public static PluginManifest load(ObjectMapper mapper, Path manifestPath) throws IOException {
        // 先确认文件存在，并拿它所在的目录作为 ${pluginDir} 替换基准
        Checks.isTrue(Files.isRegularFile(manifestPath), () -> new IOException("插件清单不存在：" + manifestPath));

        Path pluginDir = manifestPath.toAbsolutePath().normalize().getParent();
        PluginManifest raw = mapper.readValue(Files.readString(manifestPath), PluginManifest.class);

        // 逐项替换启动命令里的 ${pluginDir}；第 0 项是可执行程序，额外做一次跨平台解释器适配
        List<String> rawCommand = raw.getCommand() == null ? List.of() : raw.getCommand();
        List<String> resolvedCommand = new ArrayList<>(rawCommand.size());
        for (int i = 0; i < rawCommand.size(); i++) {
            String token = rawCommand.get(i).replace("${pluginDir}", pluginDir.toString());
            resolvedCommand.add(i == 0 ? resolveInterpreter(token) : token);
        }

        // 替换环境变量中的目录占位符，最后走全参构造器完成统一校验
        Map<String, String> resolvedEnv = resolveEnv(raw.getEnv(), pluginDir);

        return new PluginManifest(raw.getId(), raw.getVersion(), resolvedCommand,
                raw.getRequires(), raw.getPermissions(), resolvedEnv, raw.getTimeoutSeconds());
    }

    /**
     * 把环境变量值里的 ${pluginDir} 替换成真实插件目录，null 值统一转成空串
     */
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

    /**
     * 兼容 Windows 没装 python3 别名的情况：清单写了 python3 但 PATH 找不到时，依次回退到 python 和 py
     */
    private static String resolveInterpreter(String token) {
        if (!"python3".equals(token)) return token;
        if (executableOnPath("python3")) return token;
        if (executableOnPath("python")) return "python";
        return "py";
    }

    /**
     * 沿系统 PATH 逐个目录查找可执行文件是否存在（Windows 下顺带尝试 .exe/.cmd/.bat 后缀）
     */
    private static boolean executableOnPath(String name) {
        String path = System.getenv("PATH");
        if (path == null) return false;

        // Windows 上不带后缀经常匹配不到真实可执行文件，把常见扩展名一起列出来试
        boolean isWindows = System.getProperty("os.name", "").toLowerCase(Locale.ROOT).startsWith("windows");
        List<String> candidates = isWindows
                ? List.of(name, name + ".exe", name + ".cmd", name + ".bat")
                : List.of(name);

        // 沿 PATH 拆出来的目录逐个检查，任意目录命中就算找到
        for (String dir : path.split(File.pathSeparator)) {
            if (dir.isBlank()) continue;
            if (hasCandidateInDir(dir, candidates)) return true;
        }
        return false;
    }

    /**
     * 检查指定目录下是否存在任意一个候选可执行文件
     */
    private static boolean hasCandidateInDir(String dir, List<String> candidates) {
        for (String candidate : candidates) {
            if (Files.isRegularFile(Path.of(dir, candidate))) return true;
        }
        return false;
    }
}
