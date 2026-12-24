package com.pilot.core.tool.code;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.function.Function;

import com.pilot.core.exec.BuildToolEnvironment;
import com.pilot.core.runtime.ExecutablePath;
import com.pilot.core.util.FileNames;
import com.pilot.core.util.HostOs;
import com.pilot.core.util.PilotTemp;
import com.pilot.core.util.Sha256;
import com.pilot.kit.util.Copies;

/**
 * 跨平台 LSP 服务器探测与命令组装工具：负责扩展名语言映射、Monorepo 子工程根解析、本机可执行文件探测及 jdtls Lombok 参数注入
 */
final class LspServerDiscovery {

    static final List<String> SUPPORTED_LANGUAGES = List.of("typescript", "python", "go", "rust", "cpp", "java"); // 支持状态汇总的内置语言清单

    private static final boolean WINDOWS = HostOs.isWindows(); // 当前宿主是否为 Windows
    private static final Duration DEFAULT_TIMEOUT = Duration.ofSeconds(10); // 默认请求超时基准
    private static final Duration JAVA_HANDSHAKE_TIMEOUT = Duration.ofSeconds(45); // jdtls 冷启动握手超时下限
    private static final Duration RUST_HANDSHAKE_TIMEOUT = Duration.ofSeconds(35); // rust-analyzer 冷启动握手超时下限
    private static final Duration DEFAULT_HANDSHAKE_TIMEOUT = Duration.ofSeconds(15); // 通用语言服务器冷启动握手超时下限
    private static final long MAX_MANIFEST_BYTES = 256L * 1024; // 读取工程清单文件判定根路径的大小上限

    private LspServerDiscovery() {
    }

    /**
     * 区分冷启动握手超时（jdtls 45s、rust-analyzer 35s）与请求超时，避免重型语言服务器冷启动被误杀
     */
    static Duration handshakeTimeoutFor(String langKey, Duration requestTimeout) {
        Duration req = requestTimeout == null ? DEFAULT_TIMEOUT : requestTimeout;
        Duration floor = switch (langKey == null ? "" : langKey) {
            case "java" -> JAVA_HANDSHAKE_TIMEOUT;
            case "rust" -> RUST_HANDSHAKE_TIMEOUT;
            default -> DEFAULT_HANDSHAKE_TIMEOUT;
        };
        return req.compareTo(floor) > 0 ? req : floor;
    }

    /**
     * 将文件扩展名映射为 LSP 协议规定的 languageId
     */
    static String languageIdForExtension(String ext) {
        // tsx/jsx 必须映射为 *react，否则 typescript-language-server 无法正确解析 JSX 语法
        String lower = ext == null ? "" : ext.toLowerCase(Locale.ROOT);
        return switch (lower) {
            case "ts", "mts", "cts" -> "typescript";
            case "tsx" -> "typescriptreact";
            case "js", "mjs", "cjs" -> "javascript";
            case "jsx" -> "javascriptreact";
            case "py" -> "python";
            case "go" -> "go";
            case "rs" -> "rust";
            case "c", "h" -> "c";
            case "cc", "cpp", "cxx", "hpp", "hh" -> "cpp";
            case "java" -> "java";
            default -> "";
        };
    }

    /**
     * 将文件扩展名归一化为同一语言服务器实例复用的 languageKey
     */
    static String languageKeyForExtension(String ext) {
        String id = languageIdForExtension(ext);
        return switch (id) {
            case "typescript", "typescriptreact", "javascript", "javascriptreact" -> "typescript";
            case "c", "cpp" -> "cpp";
            default -> id;
        };
    }

    /**
     * 为指定文件探测对应语言服务器规格、所属子工程根目录与启动命令
     */
    static LspManager.ServerSpec detectForFile(Path workspace, Function<String, List<String>> customCommandResolver,
        Path file) {
        // 先按后缀确定语言和协议 languageId，不支持的后缀直接带提示返回
        String ext = FileNames.extension(file.getFileName().toString());
        String langKey = languageKeyForExtension(ext);
        String langId = languageIdForExtension(ext);
        if (langKey.isEmpty()) {
            return new LspManager.ServerSpec("", "", List.of(),
                "暂不支持 ." + ext + " 的 LSP 协议，请使用 code_symbol / search_text");
        }

        // 再定位所属子工程根目录，并组装启动命令（单测注入了 customCommandResolver 时优先走它）
        Path projectRoot = resolveProjectRoot(workspace, langKey, file);
        if (customCommandResolver != null) {
            return new LspManager.ServerSpec(langKey, langId, Copies.list(customCommandResolver.apply(langKey)),
                installHint(langKey), projectRoot);
        }
        return new LspManager.ServerSpec(langKey, langId,
            resolveServerCommand(workspace, langKey, file.getParent(), projectRoot), installHint(langKey), projectRoot);
    }

    /**
     * 生成跨平台规范化的 (langKey, projectRoot) 实例缓存键
     */
    static String instanceKey(Path workspace, String langKey, Path projectRoot) {
        Path root = (projectRoot == null ? workspace : projectRoot).toAbsolutePath().normalize();
        String norm = root.toString().replace('\\', '/');
        return langKey + "|" + (WINDOWS ? norm.toLowerCase(Locale.ROOT) : norm);
    }

    /**
     * 沿文件目录向上解析最近语言清单根，支持多语言 Monorepo 子工程独立 LSP 实例
     */
    static Path resolveProjectRoot(Path workspace, String langKey, Path file) {
        if (file == null) {
            return workspace;
        }
        Path normalized = file.toAbsolutePath().normalize();
        Path startDir = Files.isDirectory(normalized) ? normalized : normalized.getParent();
        if (startDir == null || !startDir.startsWith(workspace)) {
            return workspace;
        }

        // 按语言往上找对应的工程标识文件，找不到时兜底退回整个工作区根目录
        Path resolved = switch (langKey) {
            case "rust" -> findRustRoot(workspace, startDir);
            case "go" -> findAncestorManifest(workspace, startDir, List.of("go.mod"));
            case "typescript" -> {
                Path ts = findAncestorManifest(workspace, startDir, List.of("tsconfig.json"));
                yield ts != null ? ts : findAncestorManifest(workspace, startDir, List.of("package.json"));
            }
            case "python" -> findAncestorManifest(workspace, startDir,
                List.of("pyproject.toml", "pyrightconfig.json", "setup.py", "requirements.txt"));
            case "java" -> findJavaRoot(workspace, startDir);
            case "cpp" -> findAncestorManifest(workspace, startDir,
                List.of("compile_commands.json", "CMakeLists.txt", "Makefile"));
            default -> workspace;
        };
        return resolved != null ? resolved : workspace;
    }

    /**
     * 按语言解析本机 LSP 启动命令（跨平台兼容 node_modules/.bin、Python 虚拟环境与系统 PATH）
     */
    static List<String> resolveServerCommand(Path workspace, String langKey, Path nearDir, Path projectRoot) {
        // 前端优先用项目 node_modules/.bin，Python 优先用 .venv，其余语言按系统 PATH 探测
        Path root = projectRoot == null ? workspace : projectRoot;
        return switch (langKey) {
            case "typescript" -> {
                Path bin = NodeBinaries.find(nearDir, workspace, "typescript-language-server");
                Path effective = bin != null ? bin : resolveOnPath("typescript-language-server");
                yield effective != null ? wrapExecutable(effective, List.of("--stdio")) : List.of();
            }
            case "python" -> resolvePythonServerCommand(workspace, root);
            case "go" -> wrapOptional(resolveOnPath("gopls"), List.of());
            case "rust" -> wrapOptional(resolveOnPath("rust-analyzer"), List.of());
            case "cpp" -> wrapOptional(resolveOnPath("clangd"), List.of());
            case "java" -> buildJdtlsCommand(root, resolveOnPath("jdtls"));
            default -> List.of();
        };
    }

    static List<String> buildJdtlsCommand(Path projectRoot, Path jdtlsBinary) {
        return buildJdtlsCommand(projectRoot, jdtlsBinary, BuildToolEnvironment.findLombokJar(projectRoot));
    }

    /** 组装 jdtls 启动参数：按工程哈希隔离 -data 索引目录，检测到 Lombok 时自动挂 -javaagent 防 getter/log 假报错 */
    static List<String> buildJdtlsCommand(Path projectRoot, Path jdtlsBinary, Path lombokJar) {
        if (jdtlsBinary == null) {
            return List.of();
        }

        // 每个工程独立一个 -data 目录避免多个 jdtls 实例互抢索引锁，带 Lombok 时透传给底层 JVM
        List<String> args = new ArrayList<>();
        Path dataDir = jdtlsDataDir(projectRoot);
        if (dataDir != null) {
            args.add("-data");
            args.add(dataDir.toString());
        }
        if (lombokJar != null) {
            args.add("--jvm-arg=-javaagent:" + lombokJar.toAbsolutePath().normalize());
        }
        return wrapExecutable(jdtlsBinary, args);
    }

    static Path findLombokJar(Path projectRoot, Path m2Repo, Path gradleCache) {
        return BuildToolEnvironment.findLombokJar(projectRoot, m2Repo, gradleCache);
    }

    static String installHint(String langKey) {
        return switch (langKey) {
            case "typescript" ->
                "未找到 typescript-language-server；可改用 code_symbol / code_diagnostics，或安装 typescript-language-server";
            case "python" ->
                "未找到 pyright-langserver / basedpyright-langserver / pylsp；可改用 code_symbol / code_diagnostics";
            case "go" -> "未找到 gopls；可改用 code_symbol / code_diagnostics，或安装 gopls";
            case "rust" -> "未找到 rust-analyzer；可改用 code_symbol / code_diagnostics";
            case "cpp" -> "未找到 clangd；可改用 code_symbol / code_diagnostics";
            case "java" -> "未找到 jdtls；可改用 code_symbol / code_diagnostics（Maven/Gradle）";
            default -> "当前语言暂未配置本地 LSP 服务器；请改用 code_symbol / search_text";
        };
    }

    /** 按 basedpyright -> pyright -> pylsp 优先级探测可用的 Python 语言服务器 */
    private static List<String> resolvePythonServerCommand(Path workspace, Path root) {
        for (String bin : List.of("basedpyright-langserver", "pyright-langserver")) {
            Path resolved = resolvePythonServer(workspace, bin, root);
            if (resolved != null) return wrapExecutable(resolved, List.of("--stdio"));
        }
        Path pylsp = resolvePythonServer(workspace, "pylsp", root);
        return pylsp != null ? wrapExecutable(pylsp, List.of()) : List.of();
    }

    /** 查找 Rust 工程根：遇到带 [workspace] 的 Cargo.toml 优先返回整个 workspace 根，否则回退最近的 crate 根 */
    private static Path findRustRoot(Path workspace, Path startDir) {
        Path nearest = null;
        for (Path cur = startDir; cur != null && cur.startsWith(workspace); cur = parentInWorkspace(workspace, cur)) {
            Path cargo = cur.resolve("Cargo.toml");
            if (!Files.isRegularFile(cargo)) continue;
            nearest = nearest == null ? cur : nearest;
            if (readBounded(cargo).contains("[workspace]")) return cur;
        }
        return nearest;
    }

    /** 查找 Java 工程根：Maven 向上爬到最顶层含 <modules> 的聚合 POM，无 pom.xml 再退回 Gradle 根 */
    private static Path findJavaRoot(Path workspace, Path startDir) {
        Path pomDir = findAncestorManifest(workspace, startDir, List.of("pom.xml"));
        if (pomDir == null) {
            return findAncestorManifest(workspace, startDir,
                List.of("settings.gradle.kts", "settings.gradle", "build.gradle.kts", "build.gradle"));
        }
        Path root = pomDir;
        for (Path cur = parentInWorkspace(workspace, pomDir); cur != null; cur = parentInWorkspace(workspace, cur)) {
            Path pom = cur.resolve("pom.xml");
            if (Files.isRegularFile(pom) && readBounded(pom).contains("<modules>")) root = cur;
        }
        return root;
    }

    /** 在 workspace 范围内逐级向上寻找第一个包含任一清单文件的目录 */
    private static Path findAncestorManifest(Path workspace, Path startDir, List<String> manifests) {
        for (Path cur = startDir; cur != null && cur.startsWith(workspace); cur = parentInWorkspace(workspace, cur)) {
            if (hasAnyManifest(cur, manifests)) return cur;
        }
        return null;
    }

    private static boolean hasAnyManifest(Path dir, List<String> manifests) {
        for (String name : manifests) {
            if (Files.isRegularFile(dir.resolve(name))) return true;
        }
        return false;
    }

    private static Path parentInWorkspace(Path workspace, Path cur) {
        return cur == null || cur.equals(workspace) ? null : cur.getParent();
    }

    /** 按“子工程虚拟环境 -> 工作区根虚拟环境 -> 系统 PATH”顺序查找 Python LSP 二进制 */
    private static Path resolvePythonServer(Path workspace, String binary, Path projectRoot) {
        // 先拼好待查的虚拟环境 bin/Scripts 目录列表（子工程优先于工作区根）
        String binDir = WINDOWS ? "Scripts" : "bin";
        List<Path> venvDirs = new ArrayList<>();
        if (projectRoot != null && !projectRoot.equals(workspace)) {
            venvDirs.add(projectRoot.resolve(".venv").resolve(binDir));
            venvDirs.add(projectRoot.resolve("venv").resolve(binDir));
        }
        venvDirs.add(workspace.resolve(".venv").resolve(binDir));
        venvDirs.add(workspace.resolve("venv").resolve(binDir));

        // 本地虚拟环境找不到再回退全局 PATH
        Path local = ExecutablePath.executableCandidates(venvDirs.stream(), binary, WINDOWS)
            .filter(Files::isRegularFile)
            .findFirst()
            .orElse(null);
        return local != null ? local : resolveOnPath(binary);
    }

    /** 有界读取清单文本（超过 256KB 跳过），失败返回空串 */
    private static String readBounded(Path file) {
        try {
            return Files.isRegularFile(file) && Files.size(file) <= MAX_MANIFEST_BYTES
                ? Files.readString(file, StandardCharsets.UTF_8) : "";
        } catch (IOException | RuntimeException ignored) {
            return "";
        }
    }

    /** 为每个 Java 工程根分配哈希隔离的 jdtls 临时工作目录 */
    private static Path jdtlsDataDir(Path projectRoot) {
        String hash = Sha256.hex(projectRoot.toString().getBytes(StandardCharsets.UTF_8)).substring(0, 16);
        try {
            return PilotTemp.directory("jdtls/" + hash);
        } catch (RuntimeException e) {
            return null;
        }
    }

    /** 沿继承 PATH 环境变量解析本机可执行文件，跨平台自动补齐 Windows 后缀 */
    private static Path resolveOnPath(String binary) {
        String path = ExecutablePath.inherited(System.getenv());
        if (path == null || path.isBlank()) {
            return null;
        }
        return ExecutablePath.executableCandidates(ExecutablePath.directories(path), binary, WINDOWS)
            .filter(Files::isRegularFile)
            .findFirst()
            .orElse(null);
    }

    private static List<String> wrapOptional(Path executable, List<String> args) {
        return executable == null ? List.of() : wrapExecutable(executable, args);
    }

    /** 组装启动命令：Windows 下 .cmd/.bat 脚本必须套 cmd.exe /c 才能由 ProcessBuilder 拉起 */
    private static List<String> wrapExecutable(Path executable, List<String> args) {
        List<String> cmd = new ArrayList<>();
        String lower = executable.getFileName().toString().toLowerCase(Locale.ROOT);
        if (WINDOWS && (lower.endsWith(".cmd") || lower.endsWith(".bat"))) {
            cmd.add("cmd.exe");
            cmd.add("/c");
        }
        cmd.add(executable.toAbsolutePath().toString());
        cmd.addAll(args);
        return List.copyOf(cmd);
    }
}
