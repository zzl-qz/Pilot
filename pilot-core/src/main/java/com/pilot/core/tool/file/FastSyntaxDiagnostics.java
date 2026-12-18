package com.pilot.core.tool.file;

import java.io.IOException;
import java.io.StringReader;
import java.io.Writer;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

import javax.tools.Diagnostic;
import javax.tools.DiagnosticCollector;
import javax.tools.JavaCompiler;
import javax.tools.JavaFileObject;
import javax.tools.SimpleJavaFileObject;
import javax.tools.StandardJavaFileManager;
import javax.tools.ToolProvider;
import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilder;
import javax.xml.parsers.DocumentBuilderFactory;
import javax.xml.parsers.ParserConfigurationException;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.xml.sax.ErrorHandler;
import org.xml.sax.InputSource;
import org.xml.sax.SAXException;
import org.xml.sax.SAXParseException;
import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.SafeConstructor;
import org.yaml.snakeyaml.error.Mark;
import org.yaml.snakeyaml.error.MarkedYAMLException;
import org.yaml.snakeyaml.error.YAMLException;

import com.pilot.core.util.FileNames;
import com.pilot.core.util.Texts;
import com.sun.source.util.JavacTask;

import tools.jackson.core.JacksonException;
import tools.jackson.core.TokenStreamLocation;
import tools.jackson.core.json.JsonReadFeature;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

/**
 * 快速语法增量诊断器：覆盖 Java / Python / JS / TS / JSON / YAML / XML，
 * 基于写前与写后内存文本差集，仅报告本次新引入的语法错误（Fail-Open）。
 */
public final class FastSyntaxDiagnostics {
    public static final String SYNTAX_DIAG_MARKER = "[语法诊断]";
    private static final Logger LOGGER = LoggerFactory.getLogger(FastSyntaxDiagnostics.class);
    private static final int MAX_CHECK_CHARS = 2 * 1024 * 1024;
    private static final int MAX_REPORTED_ERRORS = 5;
    private static final int MAX_OUTPUT_CHARS = 1_300;
    private static final int MAX_MESSAGE_CHARS = 160;
    private static final int ERROR_SNIPPET_RADIUS = 3;
    private static final int MAX_SNIPPET_LINE_CHARS = 140;
    private static final ObjectMapper STRICT_JSON = JsonMapper.builder().build();
    private static final ObjectMapper LENIENT_JSONC =
        JsonMapper.builder().enable(JsonReadFeature.ALLOW_JAVA_COMMENTS, JsonReadFeature.ALLOW_TRAILING_COMMA).build();
    private static final Set<String> PYTHON_EXTS = Set.of("py", "pyi");
    private static final Set<String> JS_STRICT_EXTS = Set.of("js", "mjs", "cjs", "ts", "mts", "cts");
    private static final Set<String> JSX_EXTS = Set.of("jsx", "tsx");
    private static final Set<String> YAML_EXTS = Set.of("yaml", "yml");
    private static final Set<String> XML_EXTS = Set.of("xml", "pom", "xhtml", "svg", "xsd", "xsl");

    record FileDelta(Path file, String displayPath, String beforeText, String afterText) {
    }

    public record SyntaxError(String path, int line, int column, String message) {
        public String format() {
            String summary = Texts.oneLine(message, MAX_MESSAGE_CHARS);
            return column > 0 ? path + ":" + line + ":" + column + ": " + summary : path + ":" + line + ": " + summary;
        }
    }

    private FastSyntaxDiagnostics() {
    }

    /** 先执行注入的 PostEditDiagnostics，再对未覆盖文件追加进程内快速语法增量诊断（零重复报告）。 */
    static String appendWithPostEdit(String baseResult, PostEditDiagnostics diagnostics, List<Path> files,
        List<FileDelta> deltas, Object baseline) {
        String withInjected = PostEditDiagnostics.appendDiagnosticsSafe(baseResult, diagnostics, files, baseline);
        String injectedPortion =
            withInjected.length() > baseResult.length() ? withInjected.substring(baseResult.length()) : "";
        Set<String> alreadyReported = new HashSet<>();
        if (!injectedPortion.isBlank() && deltas != null) {
            for (FileDelta delta : deltas) {
                if (delta != null && injectedPortion.contains(delta.displayPath() + ":")) {
                    alreadyReported.add(delta.displayPath());
                }
            }
        }
        String fastDiag = diagnoseNewErrors(deltas, alreadyReported);
        return fastDiag.isEmpty() ? withInjected : withInjected + "\n" + fastDiag;
    }

    /** 检查一批改动文件，仅返回本次净新增的语法错误摘要；无新增错误返回空串。 */
    static String diagnoseNewErrors(List<FileDelta> deltas, Set<String> skipDisplayPaths) {
        if (deltas == null || deltas.isEmpty()) {
            return "";
        }
        List<SyntaxError> newlyIntroduced = new ArrayList<>();
        Map<String, String> afterByPath = new LinkedHashMap<>();
        for (FileDelta delta : deltas) {
            if (delta == null || delta.afterText() == null || delta.afterText().length() > MAX_CHECK_CHARS) {
                continue;
            }
            if (skipDisplayPaths != null && skipDisplayPaths.contains(delta.displayPath())) {
                continue;
            }
            List<SyntaxError> afterErrors = checkContent(delta.file(), delta.displayPath(), delta.afterText());
            if (afterErrors.isEmpty()) {
                continue;
            }
            List<SyntaxError> beforeErrors = delta.beforeText() == null || delta.beforeText().length() > MAX_CHECK_CHARS
                ? List.of() : checkContent(delta.file(), delta.displayPath(), delta.beforeText());
            List<SyntaxError> added = computeDelta(beforeErrors, afterErrors);
            if (!added.isEmpty()) {
                newlyIntroduced.addAll(added);
                afterByPath.putIfAbsent(delta.displayPath(), delta.afterText());
            }
        }
        String summary = formatSummary(newlyIntroduced);
        if (summary.isEmpty()) {
            return "";
        }
        String snippet = formatErrorContextSnippet(newlyIntroduced.getFirst(), afterByPath);
        return snippet.isEmpty() ? summary : summary + "\n" + snippet;
    }

    /** 围绕首处新增语法错误附带前后各 3 行带行号上下文，让模型无需额外 read_file 即可一轮修复。 */
    private static String formatErrorContextSnippet(SyntaxError first, Map<String, String> afterByPath) {
        if (first == null || first.line() < 1) {
            return "";
        }
        String source = afterByPath.get(first.path());
        if (source == null || source.isEmpty()) {
            return "";
        }
        String[] lines = stripBom(source).replace("\r\n", "\n").replace('\r', '\n').split("\n", -1);
        if (lines.length == 0) {
            return "";
        }
        int target = Math.min(first.line(), lines.length);
        int lo = Math.max(1, target - ERROR_SNIPPET_RADIUS);
        int hi = Math.min(lines.length, target + ERROR_SNIPPET_RADIUS);
        StringBuilder out = new StringBuilder();
        out.append("错误附近代码（").append(first.path()).append(" L").append(lo).append("-L").append(hi).append("）：");
        for (int ln = lo; ln <= hi; ln++) {
            String marker = ln == target ? "> " : "  ";
            String content = lines[ln - 1];
            if (content.length() > MAX_SNIPPET_LINE_CHARS) {
                content = content.substring(0, MAX_SNIPPET_LINE_CHARS) + "…";
            }
            out.append('\n').append(marker).append(ln).append(": ").append(content);
        }
        return out.toString();
    }

    /** 读取磁盘文件并执行快速语法检查（供交付门禁复检已记录的语法报错文件是否已修复；Fail-Open）。 */
    public static List<SyntaxError> checkFile(Path file, String displayPath) {
        if (file == null || !Files.isRegularFile(file)) {
            return List.of();
        }
        try {
            if (Files.size(file) > MAX_CHECK_CHARS) {
                return List.of();
            }
            String content = Files.readString(file, StandardCharsets.UTF_8);
            return checkContent(file, displayPath, content);
        } catch (IOException | RuntimeException failure) {
            LOGGER.debug("FastSyntaxDiagnostics.checkFile skipped {}: {}", displayPath, failure.getMessage());
            return List.of();
        }
    }

    static List<SyntaxError> checkContent(Path file, String displayPath, String content) {
        if (file == null || content == null) {
            return List.of();
        }
        String ext = FileNames.extension(file).toLowerCase(Locale.ROOT);
        try {
            if ("java".equals(ext)) {
                return checkJava(file, displayPath, content);
            }
            if (PYTHON_EXTS.contains(ext)) {
                return PythonSyntaxChecker.check(file, displayPath, stripBom(content));
            }
            if ("json".equals(ext) || "jsonc".equals(ext)) {
                return checkJson(displayPath, content, "jsonc".equals(ext) || isJsoncFile(file));
            }
            if (YAML_EXTS.contains(ext)) {
                return checkYaml(displayPath, content);
            }
            if (XML_EXTS.contains(ext)) {
                return checkXml(displayPath, content);
            }
            if (JS_STRICT_EXTS.contains(ext)) {
                return JsTsSyntaxScanner.scan(displayPath, stripBom(content), false);
            }
            if (JSX_EXTS.contains(ext)) {
                return JsTsSyntaxScanner.scan(displayPath, stripBom(content), true);
            }
        } catch (RuntimeException failure) {
            LOGGER.debug("FastSyntaxDiagnostics skipped {}: {}", displayPath, failure.getMessage());
        }
        return List.of();
    }

    private static List<SyntaxError> checkJava(Path file, String displayPath, String content) {
        JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
        if (compiler == null) {
            return List.of();
        }
        DiagnosticCollector<JavaFileObject> collector = new DiagnosticCollector<>();
        JavaFileObject source = new MemoryJavaSource(file, stripBom(content));
        try (StandardJavaFileManager fm =
            compiler.getStandardFileManager(collector, Locale.ROOT, StandardCharsets.UTF_8)) {
            JavaCompiler.CompilationTask task =
                compiler.getTask(Writer.nullWriter(), fm, collector, List.of("-proc:none"), null, List.of(source));
            if (!(task instanceof JavacTask javacTask)) {
                return List.of();
            }
            javacTask.parse();
        } catch (IOException failure) {
            LOGGER.debug("Java syntax parse failed for {}: {}", displayPath, failure.getMessage());
            return List.of();
        }
        List<SyntaxError> errors = new ArrayList<>();
        for (Diagnostic<? extends JavaFileObject> diag : collector.getDiagnostics()) {
            if (diag.getKind() != Diagnostic.Kind.ERROR) {
                continue;
            }
            int line = diag.getLineNumber() > 0 ? (int)diag.getLineNumber() : 1;
            int col = diag.getColumnNumber() > 0 ? (int)diag.getColumnNumber() : 0;
            String msg = diag.getMessage(Locale.ROOT);
            String summary = msg == null || msg.isBlank() ? "Java syntax error" : msg.replace('\n', ' ').strip();
            errors.add(new SyntaxError(displayPath, line, col, summary));
        }
        return errors;
    }

    private static List<SyntaxError> checkJson(String displayPath, String content, boolean lenient) {
        String body = stripBom(content);
        if (body.isBlank()) {
            return List.of(new SyntaxError(displayPath, 1, 1, "JSON syntax error: empty JSON document"));
        }
        try {
            (lenient ? LENIENT_JSONC : STRICT_JSON).readTree(body);
            return List.of();
        } catch (JacksonException error) {
            TokenStreamLocation loc = error.getLocation();
            int line = loc != null && loc.getLineNr() > 0 ? loc.getLineNr() : 1;
            int col = loc != null && loc.getColumnNr() > 0 ? loc.getColumnNr() : 1;
            String msg = error.getOriginalMessage();
            String summary = msg == null || msg.isBlank() ? "invalid JSON syntax" : msg.strip();
            return List.of(new SyntaxError(displayPath, line, col, "JSON syntax error: " + summary));
        }
    }

    private static List<SyntaxError> checkYaml(String displayPath, String content) {
        String body = stripBom(content);
        if (body.isBlank()) {
            return List.of();
        }
        try {
            LoaderOptions options = new LoaderOptions();
            options.setAllowDuplicateKeys(true);
            Yaml yaml = new Yaml(new SafeConstructor(options));
            var nodes = yaml.composeAll(new StringReader(body)).iterator();
            while (nodes.hasNext()) {
                nodes.next();
            }
            return List.of();
        } catch (MarkedYAMLException error) {
            Mark mark = error.getProblemMark() != null ? error.getProblemMark() : error.getContextMark();
            int line = mark != null ? mark.getLine() + 1 : 1;
            int col = mark != null ? mark.getColumn() + 1 : 1;
            String msg = error.getProblem() != null ? error.getProblem() : error.getMessage();
            return List.of(new SyntaxError(displayPath, line, col, "YAML syntax error: " + safeMsg(msg)));
        } catch (YAMLException error) {
            return List.of(new SyntaxError(displayPath, 1, 1, "YAML syntax error: " + safeMsg(error.getMessage())));
        }
    }

    private static List<SyntaxError> checkXml(String displayPath, String content) {
        String body = stripBom(content);
        if (body.isBlank()) {
            return List.of(new SyntaxError(displayPath, 1, 1, "XML syntax error: empty XML document"));
        }
        try {
            DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
            factory.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true);
            factory.setFeature("http://xml.org/sax/features/external-general-entities", false);
            factory.setFeature("http://xml.org/sax/features/external-parameter-entities", false);
            factory.setFeature("http://apache.org/xml/features/nonvalidating/load-external-dtd", false);
            factory.setXIncludeAware(false);
            factory.setExpandEntityReferences(false);
            factory.setNamespaceAware(false);
            DocumentBuilder builder = factory.newDocumentBuilder();
            builder.setErrorHandler(new SilentSaxErrorHandler());
            builder.parse(new InputSource(new StringReader(body)));
            return List.of();
        } catch (SAXParseException error) {
            int line = Math.max(1, error.getLineNumber());
            int col = Math.max(1, error.getColumnNumber());
            return List.of(new SyntaxError(displayPath, line, col, "XML syntax error: " + safeMsg(error.getMessage())));
        } catch (SAXException | ParserConfigurationException | IOException error) {
            return List.of(new SyntaxError(displayPath, 1, 1, "XML syntax error: " + safeMsg(error.getMessage())));
        }
    }

    private static List<SyntaxError> computeDelta(List<SyntaxError> before, List<SyntaxError> after) {
        if (after.isEmpty()) {
            return List.of();
        }
        if (before.isEmpty()) {
            return after;
        }
        Map<String, Integer> exactBefore = new HashMap<>();
        Map<String, Integer> messageBefore = new HashMap<>();
        for (SyntaxError err : before) {
            String norm = normalizeMessage(err.message());
            exactBefore.merge(err.line() + "|" + norm, 1, Integer::sum);
            messageBefore.merge(norm, 1, Integer::sum);
        }
        List<SyntaxError> unmatched = new ArrayList<>();
        for (SyntaxError err : after) {
            String norm = normalizeMessage(err.message());
            String exactKey = err.line() + "|" + norm;
            Integer count = exactBefore.get(exactKey);
            if (count != null && count > 0) {
                exactBefore.put(exactKey, count - 1);
                decrement(messageBefore, norm);
            } else {
                unmatched.add(err);
            }
        }
        List<SyntaxError> added = new ArrayList<>();
        for (SyntaxError err : unmatched) {
            String norm = normalizeMessage(err.message());
            Integer count = messageBefore.get(norm);
            if (count != null && count > 0) {
                messageBefore.put(norm, count - 1);
            } else {
                added.add(err);
            }
        }
        return added;
    }

    private static String formatSummary(List<SyntaxError> rawErrors) {
        if (rawErrors.isEmpty()) {
            return "";
        }
        Map<String, SyntaxError> unique = new LinkedHashMap<>();
        for (SyntaxError err : rawErrors) {
            unique.putIfAbsent(err.format(), err);
        }
        List<SyntaxError> deduped = new ArrayList<>(unique.values());
        int total = deduped.size();
        int limit = Math.min(total, MAX_REPORTED_ERRORS);
        String prefix = SYNTAX_DIAG_MARKER + " 本次新增 ";
        int reservedHeaderLen = (prefix + total + " 处语法错误（显示前 " + limit + " 条）：").length();
        StringBuilder body = new StringBuilder();
        int shown = 0;
        for (int i = 0; i < limit; i++) {
            String line = "\n" + deduped.get(i).format();
            if (shown > 0 && reservedHeaderLen + body.length() + line.length() > MAX_OUTPUT_CHARS) {
                break;
            }
            body.append(line);
            shown++;
        }
        String header = total > shown ? prefix + total + " 处语法错误（显示前 " + shown + " 条）：" : prefix + total + " 处语法错误：";
        return header + body;
    }

    private static void decrement(Map<String, Integer> counts, String key) {
        Integer current = counts.get(key);
        if (current != null && current > 0) {
            counts.put(key, current - 1);
        }
    }

    private static String normalizeMessage(String message) {
        return message == null ? "" : Texts.oneLine(message, MAX_MESSAGE_CHARS);
    }

    private static String safeMsg(String message) {
        return message == null || message.isBlank() ? "invalid syntax" : message.replace('\n', ' ').strip();
    }

    private static String stripBom(String content) {
        return content.startsWith("\uFEFF") ? content.substring(1) : content;
    }

    private static boolean isJsoncFile(Path file) {
        String name = file.getFileName().toString().toLowerCase(Locale.ROOT);
        if ((name.startsWith("tsconfig") || name.startsWith("jsconfig")) && name.endsWith(".json")) {
            return true;
        }
        return file.toString().replace('\\', '/').toLowerCase(Locale.ROOT).contains("/.vscode/");
    }

    private static final class SilentSaxErrorHandler implements ErrorHandler {
        @Override
        public void warning(SAXParseException exception) {
            LOGGER.debug("XML warning at {}:{}: {}", exception.getLineNumber(), exception.getColumnNumber(),
                exception.getMessage());
        }

        @Override
        public void error(SAXParseException exception) throws SAXException {
            throw exception;
        }

        @Override
        public void fatalError(SAXParseException exception) throws SAXException {
            throw exception;
        }
    }

    private static final class MemoryJavaSource extends SimpleJavaFileObject {
        private final String code;

        private MemoryJavaSource(Path file, String code) {
            super(URI.create("string:///" + file.getFileName().toString().replace(' ', '_')), Kind.SOURCE);
            this.code = code;
        }

        @Override
        public CharSequence getCharContent(boolean ignoreEncodingErrors) {
            return code;
        }
    }
}
