package com.pilot.core.tool.code;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;

import com.pilot.core.tool.code.LocalCodeChecker.DiagnosticEntry;
import com.pilot.core.tool.code.LocalCodeChecker.Severity;
import com.pilot.core.tool.file.JavaSyntaxChecker;

import tools.jackson.core.JacksonException;
import tools.jackson.core.TokenStreamLocation;
import tools.jackson.core.json.JsonReadFeature;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

/**
 * 进程内快速语法校验工具：提供零子进程开销的 Java/JSON/JSONC 语法检查与共享 JSONC 解析器
 */
final class LocalCodeCheckerSyntax {

    static final long MAX_JSON_CHECK_BYTES = 2L * 1024 * 1024; // 进程内 JSON/Java 单文件最大读取字节数

    private static final ObjectMapper STRICT_JSON = JsonMapper.builder().build(); // 严格 JSON 解析器
    private static final ObjectMapper LENIENT_JSONC = JsonMapper.builder()
            .enable(JsonReadFeature.ALLOW_JAVA_COMMENTS, JsonReadFeature.ALLOW_TRAILING_COMMA).build(); // 兼容注释与尾逗号的 JSONC 解析器

    private LocalCodeCheckerSyntax() {
    }

    static ObjectMapper lenientJsonc() {
        return LENIENT_JSONC;
    }

    static boolean isJsonFile(Path file) {
        return file != null && file.getFileName() != null
                && file.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".json");
    }

    static boolean isJavaFile(Path file) {
        return file != null && file.getFileName() != null
                && file.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".java");
    }

    /**
     * 进程内快速 Java 语法解析（仅执行 javac 语法阶段，不启动构建子进程、不写盘、不做跨模块符号解析）
     */
    static List<DiagnosticEntry> checkJavaSyntax(Path file, String displayPath) {
        if (file == null) {
            return List.of();
        }
        try {
            if (!Files.isRegularFile(file) || Files.size(file) > MAX_JSON_CHECK_BYTES) {
                return List.of();
            }
            return checkJavaSyntaxContent(file, displayPath, Files.readString(file));
        } catch (IOException | RuntimeException ignored) {
            return List.of();
        }
    }

    /**
     * 校验给定 Java 源码文本的语法（委托 JavaSyntaxChecker 对齐 --release 并过滤 JEP 512 级联伪错）
     */
    static List<DiagnosticEntry> checkJavaSyntaxContent(Path file, String displayPath, String content) {
        return JavaSyntaxChecker.check(file, displayPath, content).stream()
                .map(err -> new DiagnosticEntry(err.path(), err.line(), err.column(), Severity.ERROR, err.message()))
                .toList();
    }

    /**
     * 沿源码目录向上探测最近的 Maven/Gradle 项目目标 Java 版本
     */
    static int detectProjectJavaRelease(Path javaFile) {
        return JavaSyntaxChecker.detectProjectJavaRelease(javaFile);
    }

    /**
     * 进程内 Jackson JSON 语法校验；tsconfig/jsconfig/.vscode 允许 JSONC 注释与尾逗号
     */
    static List<DiagnosticEntry> checkJsonSyntax(Path file, String displayPath) {
        try {
            // 跳过非普通文件与超过 2MB 的超大 JSON，空白文档直接报空文档错误
            if (!Files.isRegularFile(file) || Files.size(file) > MAX_JSON_CHECK_BYTES) {
                return List.of();
            }
            String text = Files.readString(file);
            if (text.isBlank()) {
                return List.of(
                        new DiagnosticEntry(displayPath, 1, 1, Severity.ERROR, "JSON syntax error: empty JSON document"));
            }

            // tsconfig/jsconfig/.vscode 按宽松 JSONC 解析，其余按严格 JSON 解析
            (isJsoncFile(file) ? LENIENT_JSONC : STRICT_JSON).readTree(text);
            return List.of();
        } catch (JacksonException e) {
            // 从 Jackson 异常里提取 1-based 行列和原始错因，兜底落到 1:1
            TokenStreamLocation loc = e.getLocation();
            int line = loc != null && loc.getLineNr() > 0 ? loc.getLineNr() : 1;
            int col = loc != null && loc.getColumnNr() > 0 ? loc.getColumnNr() : 1;
            String msg = e.getOriginalMessage();
            String summary = msg == null || msg.isBlank() ? "invalid JSON syntax" : msg.strip();
            return List.of(
                    new DiagnosticEntry(displayPath, line, col, Severity.ERROR, "JSON syntax error: " + summary));
        } catch (IOException ignored) {
            return List.of();
        }
    }

    /** 判断文件是否属于允许注释和尾逗号的 JSONC 配置文件 */
    private static boolean isJsoncFile(Path file) {
        String name = file.getFileName().toString().toLowerCase(Locale.ROOT);
        if ((name.startsWith("tsconfig") || name.startsWith("jsconfig")) && name.endsWith(".json")) {
            return true;
        }
        return file.toString().replace('\\', '/').toLowerCase(Locale.ROOT).contains("/.vscode/");
    }
}
