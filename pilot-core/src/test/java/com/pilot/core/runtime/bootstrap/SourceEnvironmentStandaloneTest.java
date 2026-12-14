package com.pilot.core.runtime.bootstrap;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

import javax.tools.Diagnostic;
import javax.tools.DiagnosticCollector;
import javax.tools.JavaCompiler;
import javax.tools.JavaFileObject;
import javax.tools.StandardJavaFileManager;
import javax.tools.ToolProvider;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.pilot.core.util.HostOs;

/** 防止启动引导源码重新引入 pilot-kit 等跨模块依赖，确保 start.sh / start.ps1 多文件源码直启（JEP 458）在三平台均可用。 */
class SourceEnvironmentStandaloneTest {

    @TempDir
    Path temp;

    @Test
    void bootstrapSourcesCompileWithoutExternalModules() throws IOException {
        Path sourceRoot = locateCoreSourceRoot();
        Path bootstrapDir = sourceRoot.resolve("com/pilot/core/runtime/bootstrap");
        List<Path> sources;
        try (var stream = Files.list(bootstrapDir)) {
            sources = stream.filter(path -> path.getFileName().toString().endsWith(".java")).sorted().toList();
        }
        assertTrue(!sources.isEmpty(), "未找到 bootstrap 源码目录：" + bootstrapDir);

        JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
        assertNotNull(compiler, "当前测试运行在非 JDK 环境下，缺少 javac");

        Path emptyClasspath = Files.createDirectories(temp.resolve("empty-cp"));
        Path outputDir = Files.createDirectories(temp.resolve("classes"));
        DiagnosticCollector<JavaFileObject> diagnostics = new DiagnosticCollector<>();
        try (StandardJavaFileManager fileManager =
            compiler.getStandardFileManager(diagnostics, Locale.ROOT, StandardCharsets.UTF_8)) {
            Iterable<? extends JavaFileObject> units = fileManager.getJavaFileObjectsFromPaths(sources);
            List<String> options = List.of("-classpath", emptyClasspath.toString(), "-sourcepath",
                sourceRoot.toString(), "-d", outputDir.toString());
            boolean ok =
                Boolean.TRUE.equals(compiler.getTask(null, fileManager, diagnostics, options, null, units).call());
            String details = diagnostics.getDiagnostics().stream().filter(d -> d.getKind() == Diagnostic.Kind.ERROR)
                .map(d -> d.getMessage(Locale.ROOT)).collect(Collectors.joining("\n"));
            assertTrue(ok, "bootstrap 源码不得依赖 pilot-kit 或外部 jar，编译失败：\n" + details);
        }
    }

    @Test
    void sourceEnvironmentLaunchesDirectlyViaJep458WithoutClasspath() throws Exception {
        Path sourceRoot = locateCoreSourceRoot();
        Path entry = sourceRoot.resolve("com/pilot/core/runtime/bootstrap/SourceEnvironment.java");
        Path javaBin = Path.of(System.getProperty("java.home"), "bin", HostOs.isWindows() ? "java.exe" : "java");
        assertTrue(Files.isRegularFile(javaBin), "找不到当前 JDK 的 java 可执行文件：" + javaBin);

        ProcessBuilder builder =
            new ProcessBuilder(javaBin.toString(), "-Dfile.encoding=UTF-8", "-Dstdout.encoding=UTF-8",
                "-Dstderr.encoding=UTF-8", "--enable-native-access=ALL-UNNAMED", entry.toString())
                .redirectErrorStream(true);
        builder.environment().remove("CLASSPATH");
        Process process = builder.start();
        String output;
        try {
            process.getOutputStream().close();
            output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            assertTrue(process.waitFor(30, TimeUnit.SECONDS), "源码直启验证超时");
        } finally {
            process.destroyForcibly();
        }
        assertNotEquals(0, process.exitValue(), "缺参调用应返回非零退出码");
        assertTrue(output.contains("用法：SourceEnvironment.java"), "源码直启应通过 JEP 458 编译并进入 main 参数校验，实际输出：\n" + output);
        assertEquals(-1, output.indexOf("错误: 编译失败"), "源码直启不应在编译阶段失败：\n" + output);
    }

    private static Path locateCoreSourceRoot() {
        Path current = Path.of(System.getProperty("user.dir", ".")).toAbsolutePath().normalize();
        List<Path> candidates = new ArrayList<>();
        for (int i = 0; i < 4 && current != null; i++, current = current.getParent()) {
            candidates.add(current.resolve("src/main/java"));
            candidates.add(current.resolve("pilot-core/src/main/java"));
        }
        for (Path candidate : candidates) {
            if (Files.isRegularFile(candidate.resolve("com/pilot/core/runtime/bootstrap/SourceEnvironment.java"))) {
                return candidate;
            }
        }
        throw new IllegalStateException("找不到 pilot-core/src/main/java");
    }
}
