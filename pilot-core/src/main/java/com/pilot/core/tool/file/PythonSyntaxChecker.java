package com.pilot.core.tool.file;

import lombok.extern.slf4j.Slf4j;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

/**
 * 跨平台 Python 轻量语法诊断器：优先使用工作区 {@code .venv}/{@code venv} 中的解释器，
 * 回退本机 PATH 上的 {@code python3}/{@code python}，经 stdin 与内联 {@code ast.parse} 快速检测语法错误（Fail-Open）
 */
@Slf4j
final class PythonSyntaxChecker {

    static final long DEFAULT_TIMEOUT_MS = 2_000L; // 单次 ast.parse 超时阈值（毫秒）
    private static final int MAX_VENV_SEARCH_DEPTH = 12; // 向上探测虚拟环境的最大目录深度
    private static final int MAX_OUTPUT_BYTES = 16_384; // 子进程标准输出读取上限
    private static final List<String> VENV_DIR_NAMES = List.of(".venv", "venv");
    private static final ObjectMapper JSON = JsonMapper.builder().build();
    private static final String INLINE_AST_PARSE_SCRIPT = """
            import ast, json, sys
            src = sys.stdin.read()
            try:
                ast.parse(src, filename=sys.argv[1] if len(sys.argv) > 1 else '<string>')
            except SyntaxError as exc:
                print(json.dumps({
                    'type': type(exc).__name__,
                    'line': exc.lineno or 1,
                    'col': exc.offset or 0,
                    'msg': exc.msg or str(exc),
                }, ensure_ascii=False))
            """;

    private static volatile String cachedSystemPython; // 缓存的本机 PATH Python 可执行路径
    private static volatile boolean systemPythonLookedUp; // 是否已探测过本机 PATH

    private PythonSyntaxChecker() {
    }

    /** 用自动探测到的 Python 解释器检查内存源码语法，找不到解释器时直接放行返回空列表。 */
    static List<FastSyntaxDiagnostics.SyntaxError> check(Path file, String displayPath, String content) {
        if (file == null || content == null || content.isBlank()) {
            return List.of();
        }
        String executable = resolveExecutable(file);
        if (executable == null) {
            return List.of();
        }
        return runAstParse(executable, displayPath, content, DEFAULT_TIMEOUT_MS);
    }

    /** 使用显式指定的 Python 可执行文件与超时检查语法（供单测注入自定义解释器）。 */
    static List<FastSyntaxDiagnostics.SyntaxError> checkWithExecutable(String executable, String displayPath,
                                                                       String content, long timeoutMs) {
        if (executable == null || executable.isBlank() || content == null || content.isBlank()) {
            return List.of();
        }
        return runAstParse(executable, displayPath, content, Math.max(100L, timeoutMs));
    }

    /** 优先找源码祖先目录里的虚拟环境解释器，找不到再回落到本机 PATH 上的 python。 */
    static String resolveExecutable(Path file) {
        String venvPython = findWorkspaceVenvPython(file, isWindows());
        if (venvPython != null) {
            return venvPython;
        }
        return findSystemPython();
    }

    /** 沿源码目录向上最多查 12 层，寻找 .venv 或 venv 中的可用 Python 解释器。 */
    static String findWorkspaceVenvPython(Path file, boolean windows) {
        if (file == null) {
            return null;
        }
        Path dir = file.toAbsolutePath().normalize().getParent();
        for (int depth = 0; depth < MAX_VENV_SEARCH_DEPTH && dir != null; depth++) {
            String found = findVenvPythonInDir(dir, windows);
            if (found != null) return found;
            dir = dir.getParent();
        }
        return null;
    }

    private static String findVenvPythonInDir(Path dir, boolean windows) {
        for (String venvName : VENV_DIR_NAMES) {
            Path venvDir = dir.resolve(venvName);
            if (!Files.isDirectory(venvDir)) continue;
            String candidate = findVenvCandidate(venvDir, windows);
            if (candidate != null) return candidate;
        }
        return null;
    }

    private static String findVenvCandidate(Path venvDir, boolean windows) {
        for (String rel : venvCandidates(windows)) {
            Path candidate = venvDir.resolve(rel);
            if (isUsableExecutable(candidate, windows)) return candidate.toString();
        }
        return null;
    }

    private static List<String> venvCandidates(boolean windows) {
        return windows
                ? List.of("Scripts/python.exe", "Scripts/python", "bin/python3", "bin/python")
                : List.of("bin/python3", "bin/python", "Scripts/python.exe");
    }

    private static String findSystemPython() {
        if (systemPythonLookedUp) {
            return cachedSystemPython;
        }
        String resolved = findPythonOnPath(System.getenv("PATH"), isWindows());
        cachedSystemPython = resolved;
        systemPythonLookedUp = true;
        return resolved;
    }

    /** 扫描 PATH 查找 Python 解释器，Windows 下避开会弹商店窗口的 WindowsApps 占位别名。 */
    static String findPythonOnPath(String pathEnv, boolean windows) {
        if (pathEnv == null || pathEnv.isBlank()) {
            return null;
        }
        List<String> names = windows
                ? List.of("python.exe", "python3.exe", "python", "python3")
                : List.of("python3", "python");
        String separator = windows ? ";" : File.pathSeparator;
        List<String> dirs = new ArrayList<>();
        for (String entry : pathEnv.split(Pattern.quote(separator))) {
            String trimmed = entry.strip();
            if (!trimmed.isEmpty()) {
                dirs.add(trimmed);
            }
        }

        // Windows 下优先真实解释器，将 Microsoft Store 占位别名延后为兜底候选
        String[] windowsStoreFallback = {null};
        for (String name : names) {
            String found = findPythonByName(name, dirs, windows, windowsStoreFallback);
            if (found != null) return found;
        }
        return windowsStoreFallback[0];
    }

    private static String findPythonByName(String name, List<String> dirs, boolean windows, String[] fallback) {
        for (String dir : dirs) {
            Path candidate = resolvePathSafely(dir, name);
            if (candidate == null || !isUsableExecutable(candidate, windows)) continue;
            if (!windows || !isWindowsStoreAlias(candidate)) return candidate.toString();
            if (fallback[0] == null) fallback[0] = candidate.toString();
        }
        return null;
    }

    private static Path resolvePathSafely(String dir, String name) {
        try {
            return Path.of(dir, name);
        } catch (InvalidPathException ignored) {
            return null;
        }
    }

    private static boolean isUsableExecutable(Path candidate, boolean windows) {
        if (!Files.isRegularFile(candidate)) {
            return false;
        }
        return windows || Files.isExecutable(candidate);
    }

    private static boolean isWindowsStoreAlias(Path candidate) {
        String normalized = candidate.toString().replace('\\', '/').toLowerCase(Locale.ROOT);
        return normalized.contains("/microsoft/windowsapps/");
    }

    private static boolean isWindows() {
        String os = System.getProperty("os.name", "");
        return os.toLowerCase(Locale.ROOT).contains("win");
    }

    /** 起短时 Python 子进程经 stdin 跑 ast.parse，超时或退出异常时静默跳过并在 finally 强杀残留进程。 */
    private static List<FastSyntaxDiagnostics.SyntaxError> runAstParse(String executable, String displayPath,
                                                                       String content, long timeoutMs) {
        // 强制子进程启用 UTF-8 编码并丢弃 stderr，避免 Windows 默认 GBK 乱码或管道阻塞
        String label = displayPath == null || displayPath.isBlank() ? "<string>" : displayPath;
        ProcessBuilder pb = new ProcessBuilder(executable, "-c", INLINE_AST_PARSE_SCRIPT, label);
        pb.environment().put("PYTHONIOENCODING", "utf-8");
        pb.environment().put("PYTHONUTF8", "1");
        pb.redirectError(ProcessBuilder.Redirect.DISCARD);

        // 把源码写进 stdin 后立刻关流通知 EOF，限时等待进程结束再读有界 stdout
        Process process = null;
        try {
            process = pb.start();
            try (OutputStream stdin = process.getOutputStream()) {
                stdin.write(content.getBytes(StandardCharsets.UTF_8));
                stdin.flush();
            } catch (IOException writeFailure) {
                log.debug("Python stdin write interrupted for {}: {}", label, writeFailure.getMessage());
            }
            boolean finished = process.waitFor(timeoutMs, TimeUnit.MILLISECONDS);
            if (!finished) {
                log.debug("Python fast syntax check timed out after {}ms for {}", timeoutMs, label);
                return List.of();
            }
            if (process.exitValue() != 0) {
                log.debug("Python fast syntax check exited {} for {}", process.exitValue(), label);
                return List.of();
            }
            String stdout = readBoundedStdout(process.getInputStream());
            return parseDiagnosticJson(label, stdout);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return List.of();
        } catch (IOException | RuntimeException failure) {
            log.debug("Python fast syntax check skipped for {}: {}", label, failure.getMessage());
            return List.of();
        } finally {
            // 超时或中断时必须强杀子进程，防止孤儿 Python 进程堆积
            if (process != null && process.isAlive()) {
                process.destroyForcibly();
            }
        }
    }

    private static String readBoundedStdout(InputStream in) throws IOException {
        try (InputStream stream = in) {
            byte[] bytes = stream.readNBytes(MAX_OUTPUT_BYTES);
            return new String(bytes, StandardCharsets.UTF_8).strip();
        }
    }

    /** 解析内联 Python 脚本打印的 JSON 语法错误对象；无输出或输出异常时返回空列表。 */
    static List<FastSyntaxDiagnostics.SyntaxError> parseDiagnosticJson(String displayPath, String stdout) {
        if (stdout == null || stdout.isBlank()) {
            return List.of();
        }

        // 校验必需字段并把异常类名与报错信息拼成统一格式
        try {
            JsonNode node = JSON.readTree(stdout);
            if (node == null || !node.isObject() || !node.has("msg")) {
                return List.of();
            }
            String type = node.path("type").asString("SyntaxError").strip();
            int line = Math.max(1, node.path("line").asInt(1));
            int col = Math.max(0, node.path("col").asInt(0));
            String msg = node.path("msg").asString("invalid syntax").strip();
            String combined = type.isEmpty() ? msg : type + ": " + msg;
            return List.of(new FastSyntaxDiagnostics.SyntaxError(displayPath, line, col, combined));
        } catch (JacksonException failure) {
            log.debug("Python fast syntax check returned non-JSON output for {}: {}", displayPath, failure.getMessage());
            return List.of();
        }
    }
}
