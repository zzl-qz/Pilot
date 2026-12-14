package com.pilot.core.tool.code;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.function.Function;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.pilot.core.runtime.ExecutablePath;
import com.pilot.core.util.FileNames;
import com.pilot.core.util.HostOs;
import com.pilot.core.util.PilotTemp;
import com.pilot.core.util.Sha256;
import com.pilot.kit.util.Checks;
import com.pilot.kit.util.Copies;

/**
 * 跨平台 LSP 语言服务器管理器：按文件扩展名发现本机语言服务器（macOS/Linux/Windows）、懒启动并复用会话。
 */
public final class LspManager implements AutoCloseable {
    private static final Logger LOGGER = LoggerFactory.getLogger(LspManager.class);
    private static final boolean WINDOWS = HostOs.isWindows();
    private static final Duration DEFAULT_TIMEOUT = Duration.ofSeconds(10);

    public record ServerSpec(String languageKey, String languageId, List<String> command, String installHint) {
    }

    private final Path workspace;
    private final Function<String, List<String>> customCommandResolver;
    private final Duration timeout;
    private final ConcurrentMap<String, LspClient> clients = new ConcurrentHashMap<>();

    public LspManager(Path workspace) {
        this(workspace, null, DEFAULT_TIMEOUT);
    }

    LspManager(Path workspace, Function<String, List<String>> customCommandResolver, Duration timeout) {
        this.workspace = Objects.requireNonNull(workspace, "workspace must not be null").toAbsolutePath().normalize();
        this.customCommandResolver = customCommandResolver;
        this.timeout = timeout == null ? DEFAULT_TIMEOUT : timeout;
    }

    /** 按文件扩展名映射到 LSP 语言标识。 */
    public static String languageIdForExtension(String ext) {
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

    public static String languageKeyForExtension(String ext) {
        String id = languageIdForExtension(ext);
        return switch (id) {
            case "typescript", "typescriptreact", "javascript", "javascriptreact" -> "typescript";
            case "c", "cpp" -> "cpp";
            default -> id;
        };
    }

    /** 探测指定文件对应的本机 LSP 服务器规格；不支持的语言或本机未安装时返回 command 为空的规格并带安装提示。 */
    public ServerSpec detectForFile(Path file) {
        String ext = FileNames.extension(file.getFileName().toString());
        String langKey = languageKeyForExtension(ext);
        String langId = languageIdForExtension(ext);
        if (langKey.isEmpty()) {
            return new ServerSpec("", "", List.of(), "暂不支持 ." + ext + " 的 LSP 协议，请使用 code_symbol / search_text");
        }
        if (customCommandResolver != null) {
            List<String> custom = customCommandResolver.apply(langKey);
            return new ServerSpec(langKey, langId, Copies.list(custom), installHint(langKey));
        }
        List<String> command = resolveServerCommand(langKey, file.getParent());
        return new ServerSpec(langKey, langId, command, installHint(langKey));
    }

    /** 返回工作区环境下各主要语言的 LSP 检测状态（是否检测到二进制、是否已在运行）。 */
    public Map<String, String> statusSummary() {
        Map<String, String> status = new LinkedHashMap<>();
        for (String lang : List.of("typescript", "python", "go", "rust", "cpp", "java")) {
            LspClient active = clients.get(lang);
            if (active != null && active.isAlive()) {
                status.put(lang, "running");
                continue;
            }
            List<String> cmd = customCommandResolver != null ? customCommandResolver.apply(lang)
                : resolveServerCommand(lang, workspace);
            status.put(lang, (cmd != null && !cmd.isEmpty()) ? "available (" + cmd.getFirst() + ")" : "not installed");
        }
        return status;
    }

    /** 非阻塞返回当前文件对应语言已热启动且存活的 LSP 客户端；未启动时直接返回 {@code null}，绝不触发冷启动。 */
    public LspClient runningClientFor(Path file) {
        if (file == null || file.getFileName() == null) {
            return null;
        }
        String langKey = languageKeyForExtension(FileNames.extension(file));
        if (langKey.isEmpty()) {
            return null;
        }
        LspClient existing = clients.get(langKey);
        return existing != null && existing.isAlive() ? existing : null;
    }

    /** 任一已热启动的客户端；用于 {@code workspace/symbol} 这类不绑定具体文件的查询。 */
    public LspClient anyRunningClient() {
        for (LspClient client : clients.values()) {
            if (client.isAlive()) {
                return client;
            }
        }
        return null;
    }

    /**
     * 写文件工具改完磁盘内容后同步生命周期通知：只通知已热启动的服务器，绝不冷启动，
     * 否则编辑器/工具会长期看到改动前的诊断与符号。
     *
     * <p>顺序遵循 LSP 3.17：已打开的文档先把磁盘内容 {@code didChange} 进去再 {@code didSave}；
     * 未打开的文档只报 {@code didChangeWatchedFiles}，删除/移动则先 {@code didClose} 再报 Deleted。
     */
    public void notifyFileChanged(Path file) {
        LspClient client = runningClientFor(file);
        if (client == null) {
            return;
        }
        try {
            if (Files.notExists(file)) {
                if (client.isDocumentOpen(file)) {
                    client.didClose(file);
                }
                client.didChangeWatchedFiles(file, LspClient.FILE_DELETED);
                return;
            }
            if (client.isDocumentOpen(file)) {
                client.syncDocument(file, detectForFile(file).languageId());
                client.didSave(file, null);
            }
            client.didChangeWatchedFiles(file, LspClient.FILE_CHANGED);
        } catch (IOException error) {
            LOGGER.debug("通知 LSP 文件变更失败 {}: {}", file, error.getMessage());
        }
    }

    public synchronized LspClient clientFor(ServerSpec spec) throws IOException {
        Checks.isTrue(spec != null && !spec.command().isEmpty(),
            () -> new IOException(spec == null ? "未知语言服务器" : spec.installHint()));
        LspClient existing = clients.get(spec.languageKey());
        if (existing != null && existing.isAlive()) {
            return existing;
        }
        if (existing != null) {
            clients.remove(spec.languageKey(), existing);
            existing.close();
        }
        LspClient started = LspClient.startProcess(workspace, spec.command(), timeout);
        clients.put(spec.languageKey(), started);
        return started;
    }

    /** 供测试注入已连接的内存管道 LspClient。 */
    void registerClientForTest(String languageKey, LspClient client) {
        clients.put(languageKey, client);
    }

    private List<String> resolveServerCommand(String langKey, Path nearDir) {
        return switch (langKey) {
            case "typescript" -> {
                Path local = NodeBinaries.find(nearDir, workspace, "typescript-language-server");
                if (local != null) {
                    yield wrapExecutable(local, List.of("--stdio"));
                }
                Path global = resolveOnPath("typescript-language-server");
                yield global != null ? wrapExecutable(global, List.of("--stdio")) : List.of();
            }
            case "python" -> {
                for (String bin : List.of("basedpyright-langserver", "pyright-langserver")) {
                    Path resolved = resolvePythonServer(bin);
                    if (resolved != null) {
                        yield wrapExecutable(resolved, List.of("--stdio"));
                    }
                }
                Path pylsp = resolvePythonServer("pylsp");
                yield pylsp != null ? wrapExecutable(pylsp, List.of()) : List.of();
            }
            case "go" -> {
                Path gopls = resolveOnPath("gopls");
                yield gopls != null ? wrapExecutable(gopls, List.of()) : List.of();
            }
            case "rust" -> {
                Path ra = resolveOnPath("rust-analyzer");
                yield ra != null ? wrapExecutable(ra, List.of()) : List.of();
            }
            case "cpp" -> {
                Path clangd = resolveOnPath("clangd");
                yield clangd != null ? wrapExecutable(clangd, List.of()) : List.of();
            }
            case "java" -> {
                Path jdtls = resolveOnPath("jdtls");
                if (jdtls == null) {
                    yield List.of();
                }
                Path dataDir = jdtlsDataDir(workspace);
                yield wrapExecutable(jdtls, dataDir == null ? List.of() : List.of("-data", dataDir.toString()));
            }
            default -> List.of();
        };
    }

    private Path resolvePythonServer(String binary) {
        List<Path> venvDirs = List.of(workspace.resolve(".venv").resolve(WINDOWS ? "Scripts" : "bin"),
            workspace.resolve("venv").resolve(WINDOWS ? "Scripts" : "bin"));
        Path local = ExecutablePath.executableCandidates(venvDirs.stream(), binary, WINDOWS)
            .filter(Files::isRegularFile).findFirst().orElse(null);
        return local != null ? local : resolveOnPath(binary);
    }

    private static Path jdtlsDataDir(Path workspaceRoot) {
        String hash = Sha256.hex(workspaceRoot.toString().getBytes(StandardCharsets.UTF_8)).substring(0, 16);
        try {
            return PilotTemp.directory("jdtls/" + hash);
        } catch (RuntimeException e) {
            return null;
        }
    }

    private static Path resolveOnPath(String binary) {
        String path = ExecutablePath.inherited(System.getenv());
        if (path == null || path.isBlank()) {
            return null;
        }
        return ExecutablePath.executableCandidates(ExecutablePath.directories(path), binary, WINDOWS)
            .filter(Files::isRegularFile).findFirst().orElse(null);
    }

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

    private static String installHint(String langKey) {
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

    @Override
    public void close() {
        List<LspClient> toClose = new ArrayList<>(clients.values());
        clients.clear();
        for (LspClient client : toClose) {
            client.close();
        }
    }
}
