package com.pilot.core.tool.file;

import com.pilot.core.util.FileNames;
import com.pilot.core.util.Texts;
import lombok.extern.slf4j.Slf4j;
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
import org.yaml.snakeyaml.nodes.Node;
import tools.jackson.core.JacksonException;
import tools.jackson.core.TokenStreamLocation;
import tools.jackson.core.json.JsonReadFeature;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilder;
import javax.xml.parsers.DocumentBuilderFactory;
import javax.xml.parsers.ParserConfigurationException;
import java.io.IOException;
import java.io.StringReader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * 快速语法增量诊断器：覆盖 Java / Python / JS / TS / JSON / YAML / XML，
 * 基于写前与写后内存文本差集，仅报告本次新引入的语法错误（Fail-Open）
 */
@Slf4j
public final class FastSyntaxDiagnostics {

    public static final String SYNTAX_DIAG_MARKER = "[语法诊断]";
    private static final int MAX_CHECK_CHARS = 2 * 1024 * 1024; // 单文件语法检查字符上限
    private static final int MAX_REPORTED_ERRORS = 5; // 单次最多展示的语法错误条数
    private static final int MAX_OUTPUT_CHARS = 1_300; // 诊断摘要字符上限
    private static final int MAX_MESSAGE_CHARS = 160; // 单条错误消息单行截断长度
    private static final int ERROR_SNIPPET_RADIUS = 3; // 首处错误前后附带的上下文行数
    private static final int MAX_SNIPPET_LINE_CHARS = 140; // 错误代码片段单行最大长度
    private static final ObjectMapper STRICT_JSON = JsonMapper.builder().build();
    private static final ObjectMapper LENIENT_JSONC = JsonMapper.builder()
            .enable(JsonReadFeature.ALLOW_JAVA_COMMENTS, JsonReadFeature.ALLOW_TRAILING_COMMA)
            .build();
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
            return column > 0
                    ? path + ":" + line + ":" + column + ": " + summary
                    : path + ":" + line + ": " + summary;
        }
    }

    private FastSyntaxDiagnostics() {
    }

    /** 先跑外部注入的编辑后诊断，再给还没被报过错的文件补跑进程内快速语法增量检查。 */
    static String appendWithPostEdit(String baseResult, PostEditDiagnostics diagnostics, List<Path> files,
                                     List<FileDelta> deltas, Object baseline) {
        String withInjected = PostEditDiagnostics.appendDiagnosticsSafe(baseResult, diagnostics, files, baseline);
        String injectedPortion = withInjected.length() > baseResult.length()
                ? withInjected.substring(baseResult.length())
                : "";
        Set<String> alreadyReported = findAlreadyReportedPaths(injectedPortion, deltas);
        String fastDiag = diagnoseNewErrors(deltas, alreadyReported);
        return fastDiag.isEmpty() ? withInjected : withInjected + "\n" + fastDiag;
    }

    /** 找出外部诊断输出里已经提到过的文件路径，避免同一文件被报两次。 */
    private static Set<String> findAlreadyReportedPaths(String injectedPortion, List<FileDelta> deltas) {
        if (injectedPortion.isBlank() || deltas == null) return Set.of();
        Set<String> alreadyReported = new HashSet<>();
        for (FileDelta delta : deltas) {
            if (delta != null && injectedPortion.contains(delta.displayPath() + ":")) {
                alreadyReported.add(delta.displayPath());
            }
        }
        return alreadyReported;
    }

    /** 对比一批改动文件改前与改后的语法检查结果，只返回本次新冒出来的错误摘要与首处代码片段。 */
    static String diagnoseNewErrors(List<FileDelta> deltas, Set<String> skipDisplayPaths) {
        if (deltas == null || deltas.isEmpty()) {
            return "";
        }
        List<SyntaxError> newlyIntroduced = new ArrayList<>();
        Map<String, String> afterByPath = new LinkedHashMap<>();

        // 逐个文件算改后与改前的差集，跳过超大文件以及已被外部诊断覆盖的路径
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
                    ? List.of()
                    : checkContent(delta.file(), delta.displayPath(), delta.beforeText());
            List<SyntaxError> added = computeDelta(beforeErrors, afterErrors);
            if (!added.isEmpty()) {
                newlyIntroduced.addAll(added);
                afterByPath.putIfAbsent(delta.displayPath(), delta.afterText());
            }
        }

        // 把净新增错误压缩成摘要，并在下方附上第一处报错附近的带行号代码
        String summary = formatSummary(newlyIntroduced);
        if (summary.isEmpty()) {
            return "";
        }
        String snippet = formatErrorContextSnippet(newlyIntroduced.getFirst(), afterByPath);
        return snippet.isEmpty() ? summary : summary + "\n" + snippet;
    }

    /** 截出首处新增报错前后各 3 行的带行号代码，方便一轮内直接定位修复。 */
    private static String formatErrorContextSnippet(SyntaxError first, Map<String, String> afterByPath) {
        if (first == null || first.line() < 1) {
            return "";
        }
        String source = afterByPath.get(first.path());
        if (source == null || source.isEmpty()) {
            return "";
        }

        // 统一换行并按报错行前后各扩 3 行，报错行用 ">" 标出，单行过长做截断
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

    /** 供跨包工具复用带编码嗅探的文本解码，保持 GBK/UTF-16 等非 UTF-8 文件兼容。 */
    public static String decodeText(byte[] bytes) {
        return EditableText.decode(bytes == null ? new byte[0] : bytes).text();
    }

    /** 读取磁盘文件执行快速语法检查（供交付前复检历史报错是否修好），读取或解析异常直接降级放行。 */
    public static List<SyntaxError> checkFile(Path file, String displayPath) {
        if (file == null || !Files.isRegularFile(file)) {
            return List.of();
        }
        // 超大文件跳过以防卡顿，IO/运行时异常静默记 debug 后返回空列表（Fail-Open）
        try {
            if (Files.size(file) > MAX_CHECK_CHARS) {
                return List.of();
            }
            String content = EditableText.decode(Files.readAllBytes(file)).text();
            return checkContent(file, displayPath, content);
        } catch (IOException | RuntimeException failure) {
            log.debug("FastSyntaxDiagnostics.checkFile skipped {}: {}", displayPath, failure.getMessage());
            return List.of();
        }
    }

    /** 按文件扩展名分发到对应的轻量语法解析器，遇到不支持的类型或解析器异常返回空列表。 */
    static List<SyntaxError> checkContent(Path file, String displayPath, String content) {
        if (file == null || content == null) {
            return List.of();
        }
        // 根据扩展名走 Java / Python / JSON(C) / YAML / XML / JS-TS 检查分支
        String ext = FileNames.extension(file).toLowerCase(Locale.ROOT);
        try {
            if ("java".equals(ext)) {
                return JavaSyntaxChecker.check(file, displayPath, content);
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
            log.debug("FastSyntaxDiagnostics skipped {}: {}", displayPath, failure.getMessage());
        }
        return List.of();
    }

    /** 校验 JSON / JSONC 语法，tsconfig、jsconfig 与 .vscode 配置放宽注释和尾逗号。 */
    private static List<SyntaxError> checkJson(String displayPath, String content, boolean lenient) {
        String body = stripBom(content);
        if (body.isBlank()) {
            return List.of(new SyntaxError(displayPath, 1, 1, "JSON syntax error: empty JSON document"));
        }
        // 解析树失败时从 Jackson 异常里提取行列号和精简报错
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

    /** 用 SafeConstructor 遍历全部 YAML 文档节点检查语法，空 YAML 视为合法。 */
    private static List<SyntaxError> checkYaml(String displayPath, String content) {
        String body = stripBom(content);
        if (body.isBlank()) {
            return List.of();
        }
        // composeAll 逐段拉完多文档 YAML，允许重复键以免业务配置里已有写法误报
        try {
            LoaderOptions options = new LoaderOptions();
            options.setAllowDuplicateKeys(true);
            Yaml yaml = new Yaml(new SafeConstructor(options));
            Iterator<Node> nodes = yaml.composeAll(new StringReader(body)).iterator();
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

    /** 用关闭外部实体与 DTD 加载的安全 DOM 解析器校验 XML 格式，防 XXE 风险。 */
    private static List<SyntaxError> checkXml(String displayPath, String content) {
        String body = stripBom(content);
        if (body.isBlank()) {
            return List.of(new SyntaxError(displayPath, 1, 1, "XML syntax error: empty XML document"));
        }
        // 显式关闭外部实体、外部 DTD 和 XInclude，再挂载静默 ErrorHandler 避免打脏 stderr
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

    /** 计算改后相对改前净新增的语法错误，按多重集抵消掉原本就存在的旧错。 */
    private static List<SyntaxError> computeDelta(List<SyntaxError> before, List<SyntaxError> after) {
        if (after.isEmpty()) {
            return List.of();
        }
        if (before.isEmpty()) {
            return after;
        }

        // 先按“行号 + 归一化消息”精确抵消，再按纯消息抵消，避免插入/删除行引发历史误报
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

    /** 对新增错误去重并按条数与字符预算拼装摘要，避免一次报错占满模型上下文。 */
    private static String formatSummary(List<SyntaxError> rawErrors) {
        if (rawErrors.isEmpty()) {
            return "";
        }
        // 按格式化文本保序去重，并提前预留标题长度以免超出字符上限
        Map<String, SyntaxError> unique = new LinkedHashMap<>();
        for (SyntaxError err : rawErrors) {
            unique.putIfAbsent(err.format(), err);
        }
        List<SyntaxError> deduped = new ArrayList<>(unique.values());
        int total = deduped.size();
        int limit = Math.min(total, MAX_REPORTED_ERRORS);
        String prefix = SYNTAX_DIAG_MARKER + " 本次新增 ";
        int reservedHeaderLen = (prefix + total + " 处语法错误（显示前 " + limit + " 条）：").length();

        // 至少保留第一条错误，后续条数在 MAX_OUTPUT_CHARS 预算内逐条追加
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
        String header = total > shown
                ? prefix + total + " 处语法错误（显示前 " + shown + " 条）："
                : prefix + total + " 处语法错误：";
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

    private static class SilentSaxErrorHandler implements ErrorHandler {

        @Override
        public void warning(SAXParseException exception) {
            log.debug("XML warning at {}:{}: {}", exception.getLineNumber(), exception.getColumnNumber(),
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
}
