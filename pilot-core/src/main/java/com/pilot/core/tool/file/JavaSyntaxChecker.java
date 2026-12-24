package com.pilot.core.tool.file;

import com.sun.source.util.JavacTask;
import lombok.extern.slf4j.Slf4j;

import javax.tools.Diagnostic;
import javax.tools.DiagnosticCollector;
import javax.tools.JavaCompiler;
import javax.tools.JavaFileObject;
import javax.tools.SimpleJavaFileObject;
import javax.tools.StandardJavaFileManager;
import javax.tools.ToolProvider;
import java.io.IOException;
import java.io.Writer;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 进程内快速 Java 语法检查器：仅运行 {@link JavacTask#parse()}，自动对齐项目目标 {@code --release}
 * 并过滤 JDK 25 JEP 512 级联伪错；供 {@link FastSyntaxDiagnostics} 与上层 {@code LocalCodeChecker} 共用
 */
@Slf4j
public final class JavaSyntaxChecker {

    private static final long MAX_BUILD_CONFIG_BYTES = 512L * 1024; // 构建配置读取体积上限
    private static final int MIN_JAVA_RELEASE = 8; // 支持 --release 的最小 Java 版本
    private static final int JAVA_COMPACT_SOURCE_RELEASE = 25; // JDK 25 紧凑源文件特性起始版本
    private static final int MAX_JAVA_ANCESTOR_DEPTH = 24; // 向上探测构建配置的最大祖先目录层数
    private static final String COMPACT_SOURCE_PACKAGE_DIAG = "compact source file should not have package declaration";
    private static final List<String> MAVEN_JAVA_VERSION_TAGS = List.of(
            "maven.compiler.release", "java.version", "maven.compiler.source", "release", "source");
    private static final List<Pattern> GRADLE_JAVA_VERSION_PATTERNS = List.of(
            Pattern.compile("JavaLanguageVersion\\s*\\.\\s*of\\s*\\(\\s*['\"]?([0-9]+(?:\\.[0-9]+)?)['\"]?\\s*\\)"),
            Pattern.compile("\\bjvmToolchain\\s*\\(\\s*([0-9]+)\\s*\\)"),
            Pattern.compile("\\boptions\\s*\\.\\s*release(?:\\s*\\.\\s*set\\s*\\(|\\s*=\\s*)([0-9]+)"),
            Pattern.compile("\\bsourceCompatibility\\s*=\\s*(?:JavaVersion\\.VERSION_)?['\"]?([0-9]+(?:[._][0-9]+)?)['\"]?"));

    private JavaSyntaxChecker() {
    }

    /**
     * 进程内解析 Java 内存文本，返回语法级错误（Fail-Open）
     */
    public static List<FastSyntaxDiagnostics.SyntaxError> check(Path file, String displayPath, String content) {
        // 运行在纯 JRE 下没有系统 javac 时直接放行
        JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
        if (compiler == null || file == null || content == null) {
            return List.of();
        }

        // 去 BOM、包装内存源码并按项目 Java 版本只跑词法语法 parse，过滤级联伪错后返回
        try {
            String text = content.startsWith("\uFEFF") ? content.substring(1) : content;
            DiagnosticCollector<JavaFileObject> collector = new DiagnosticCollector<>();
            JavaFileObject source = new InMemoryJavaSource(file, text);
            int projectRelease = detectProjectJavaRelease(file);

            if (!parseJavaSource(compiler, collector, source, projectRelease)) return List.of();
            return filterJavaSyntaxDiagnostics(collectSyntaxErrors(collector, displayPath), projectRelease);
        } catch (IOException | RuntimeException e) {
            log.debug("JavaSyntaxChecker skipped {}: {}", displayPath, e.getMessage());
            return List.of();
        }
    }

    /** 用标准 FileManager 启动 javac 并仅执行 parse()，不触发类型解析与编译输出。 */
    private static boolean parseJavaSource(JavaCompiler compiler, DiagnosticCollector<JavaFileObject> collector,
                                           JavaFileObject source, int projectRelease) throws IOException {
        try (StandardJavaFileManager fm = compiler.getStandardFileManager(
                collector, Locale.ROOT, StandardCharsets.UTF_8)) {
            JavaCompiler.CompilationTask task = createJavaSyntaxTask(compiler, fm, collector, source, projectRelease);
            if (!(task instanceof JavacTask javacTask)) return false;
            javacTask.parse();
            return true;
        }
    }

    /** 从 javac 诊断收集器里只抽取 ERROR 级别的语法问题，忽略告警。 */
    private static List<FastSyntaxDiagnostics.SyntaxError> collectSyntaxErrors(
            DiagnosticCollector<JavaFileObject> collector, String displayPath) {
        List<FastSyntaxDiagnostics.SyntaxError> errors = new ArrayList<>();
        for (Diagnostic<? extends JavaFileObject> diag : collector.getDiagnostics()) {
            if (diag.getKind() != Diagnostic.Kind.ERROR) continue;
            int line = diag.getLineNumber() > 0 ? (int) diag.getLineNumber() : 1;
            int col = diag.getColumnNumber() > 0 ? (int) diag.getColumnNumber() : 0;
            String msg = diag.getMessage(Locale.ROOT);
            String summary = msg == null || msg.isBlank() ? "Java syntax error" : msg.replace('\n', ' ').strip();
            errors.add(new FastSyntaxDiagnostics.SyntaxError(displayPath, line, col, summary));
        }
        return errors;
    }

    /**
     * 沿源码目录向上探测最近的 Maven/Gradle 项目目标 Java 版本，供进程内 javac 传递 {@code --release}
     */
    public static int detectProjectJavaRelease(Path javaFile) {
        if (javaFile == null) {
            return 0;
        }
        Path cursor = javaFile.toAbsolutePath().normalize().getParent();
        for (int depth = 0; cursor != null && depth < MAX_JAVA_ANCESTOR_DEPTH; depth++) {
            int release = detectJavaReleaseInDirectory(cursor);
            if (release >= MIN_JAVA_RELEASE) {
                return release;
            }
            cursor = cursor.getParent();
        }
        return 0;
    }

    /** 老版本项目若因语法残缺触发 JDK 25 的紧凑源文件 package 级联报错，把它滤掉保留真正根因。 */
    private static List<FastSyntaxDiagnostics.SyntaxError> filterJavaSyntaxDiagnostics(
            List<FastSyntaxDiagnostics.SyntaxError> errors, int projectRelease) {
        if (errors.isEmpty()) return List.of();
        if (projectRelease < MIN_JAVA_RELEASE || projectRelease >= JAVA_COMPACT_SOURCE_RELEASE
                || errors.size() <= 1) {
            return List.copyOf(errors);
        }
        List<FastSyntaxDiagnostics.SyntaxError> filtered = errors.stream()
                .filter(e -> !e.message().toLowerCase(Locale.ROOT).contains(COMPACT_SOURCE_PACKAGE_DIAG))
                .toList();
        return filtered.isEmpty() ? List.copyOf(errors) : filtered;
    }

    /** 组装 javac 任务：带 -proc:none 禁注解处理器，按需附带 --release 并在 JDK 不支持时自动降级。 */
    private static JavaCompiler.CompilationTask createJavaSyntaxTask(JavaCompiler compiler, StandardJavaFileManager fm,
                                                                     DiagnosticCollector<JavaFileObject> collector,
                                                                     JavaFileObject source, int projectRelease) {
        int hostRelease = Runtime.version().feature();
        if (projectRelease < MIN_JAVA_RELEASE || projectRelease > hostRelease) {
            return compiler.getTask(Writer.nullWriter(), fm, collector, List.of("-proc:none"), null, List.of(source));
        }
        List<String> options = List.of("-proc:none", "--release", Integer.toString(projectRelease));
        try {
            return compiler.getTask(Writer.nullWriter(), fm, collector, options, null, List.of(source));
        } catch (IllegalArgumentException unsupportedRelease) {
            return compiler.getTask(Writer.nullWriter(), fm, collector, List.of("-proc:none"), null, List.of(source));
        }
    }

    private static int detectJavaReleaseInDirectory(Path dir) {
        int maven = readBuildFileRelease(dir.resolve("pom.xml"), true);
        if (maven >= MIN_JAVA_RELEASE) {
            return maven;
        }
        int gradleKts = readBuildFileRelease(dir.resolve("build.gradle.kts"), false);
        if (gradleKts >= MIN_JAVA_RELEASE) {
            return gradleKts;
        }
        return readBuildFileRelease(dir.resolve("build.gradle"), false);
    }

    private static int readBuildFileRelease(Path buildFile, boolean maven) {
        try {
            if (!Files.isRegularFile(buildFile) || Files.size(buildFile) > MAX_BUILD_CONFIG_BYTES) {
                return 0;
            }
            String content = Files.readString(buildFile);
            return maven ? extractMavenJavaRelease(content) : extractGradleJavaRelease(content);
        } catch (IOException | RuntimeException e) {
            log.debug("读取构建文件 Java 版本跳过 {}: {}", buildFile, e.getMessage());
            return 0;
        }
    }

    private static int extractMavenJavaRelease(String xml) {
        String stripped = stripXmlComments(xml);
        for (String tag : MAVEN_JAVA_VERSION_TAGS) {
            int version = findMavenTagVersion(stripped, tag);
            if (version >= MIN_JAVA_RELEASE) {
                return version;
            }
        }
        return 0;
    }

    /** 在去注释后的 pom.xml 文本中查找指定标签里的 Java 版本号，跳过属性占位符等非数字值。 */
    private static int findMavenTagVersion(String xml, String tag) {
        String open = "<" + tag + ">";
        String close = "</" + tag + ">";
        int pos = 0;

        // 逐个匹配同名标签，遇到 ${java.version} 这类占位符就继续往后找下一个
        while (pos < xml.length()) {
            int start = xml.indexOf(open, pos);
            if (start < 0) {
                return 0;
            }
            int valueStart = start + open.length();
            int end = xml.indexOf(close, valueStart);
            if (end < 0) {
                return 0;
            }
            int parsed = parseJavaReleaseVersion(xml.substring(valueStart, end));
            if (parsed >= MIN_JAVA_RELEASE) {
                return parsed;
            }
            pos = end + close.length();
        }
        return 0;
    }

    /** 线性剥离 XML 中的 <!-- ... --> 注释，避免把被注释掉的旧版本配置误当生效配置。 */
    public static String stripXmlComments(String xml) {
        int start = xml.indexOf("<!--");
        if (start < 0) {
            return xml;
        }

        // 逐段拷贝注释之外的正文，遇到未闭合的注释直接截断到注释起点
        StringBuilder out = new StringBuilder(xml.length());
        int pos = 0;
        while (start >= 0) {
            out.append(xml, pos, start);
            int end = xml.indexOf("-->", start + 4);
            if (end < 0) {
                return out.toString();
            }
            pos = end + 3;
            start = xml.indexOf("<!--", pos);
        }
        out.append(xml, pos, xml.length());
        return out.toString();
    }

    /** 从 build.gradle / build.gradle.kts 中去掉单行注释后按常见 toolchain/release 写法提取 Java 版本。 */
    private static int extractGradleJavaRelease(String gradle) {
        // 先剔除 // 开头的整行注释，防止注释里的示例版本号干扰匹配
        StringBuilder uncommented = new StringBuilder(gradle.length());
        for (String line : gradle.lines().toList()) {
            String trimmed = line.stripLeading();
            if (!trimmed.startsWith("//")) {
                uncommented.append(line).append('\n');
            }
        }

        // 按优先级逐个尝试常见 Gradle Java 版本配置正则
        String text = uncommented.toString();
        for (Pattern pattern : GRADLE_JAVA_VERSION_PATTERNS) {
            int parsed = findMatchingGradleRelease(pattern, text);
            if (parsed >= MIN_JAVA_RELEASE) return parsed;
        }
        return 0;
    }

    private static int findMatchingGradleRelease(Pattern pattern, String text) {
        Matcher matcher = pattern.matcher(text);
        while (matcher.find()) {
            int parsed = parseJavaReleaseVersion(matcher.group(1));
            if (parsed >= MIN_JAVA_RELEASE) return parsed;
        }
        return 0;
    }

    /** 把 "1.8"、"1_8"、"17"、"21" 等文本解析为合法 Java 主版本号，超出宿主机 JDK 版本返回 0。 */
    private static int parseJavaReleaseVersion(String raw) {
        if (raw == null) {
            return 0;
        }

        // 剥掉 Java 8 时代的 "1." / "1_" 前缀，校验全为数字且在 [8, 当前宿主 JDK] 范围内
        String cleaned = raw.strip();
        if (cleaned.startsWith("1.") || cleaned.startsWith("1_")) {
            cleaned = cleaned.substring(2);
        }
        if (cleaned.isEmpty() || cleaned.length() > 3) {
            return 0;
        }
        for (int i = 0; i < cleaned.length(); i++) {
            char c = cleaned.charAt(i);
            if (c < '0' || c > '9') {
                return 0;
            }
        }
        int version = Integer.parseInt(cleaned);
        return version >= MIN_JAVA_RELEASE && version <= Runtime.version().feature() ? version : 0;
    }

    private static class InMemoryJavaSource extends SimpleJavaFileObject {

        private final String code; // 内存中的 Java 源码文本

        private InMemoryJavaSource(Path file, String code) {
            super(toJavaUri(file), Kind.SOURCE);
            this.code = code;
        }

        @Override
        public CharSequence getCharContent(boolean ignoreEncodingErrors) {
            return code;
        }

        private static URI toJavaUri(Path file) {
            String name = file.getFileName() == null ? "Inline.java" : file.getFileName().toString();
            String safeName = name.endsWith(".java") ? name : name + ".java";
            return URI.create("string:///" + safeName.replaceAll("[^A-Za-z0-9._-]", "_"));
        }
    }
}
