package com.pilot.server.ide;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import com.pilot.core.util.FileNames;
import com.pilot.core.util.Texts;
import com.pilot.core.workspace.PathValidator;
import com.pilot.kit.util.Checks;

/**
 * JetBrains 风格多语言异常堆栈解析与 AI 诊断上下文打包器：
 * 支持 Java、Node.js/TypeScript/Vite、Python、Go、Rust、Maven 与 {@code tsc} 报错解析，
 * 自动映射工作区源码路径、区分项目帧与第三方帧，并抽取核心前 3 个项目帧上下 20 行带行号代码生成 {@code aiPrompt}。
 */
@Service
public class StackTraceAnalyzer {
    private static final int MAX_INPUT_CHARS = 512 * 1024;
    private static final int MAX_SNIPPETS = 3;
    private static final int CONTEXT_RADIUS_LINES = 20;
    private static final int MAX_RAW_PROMPT_LINES = 80;
    private static final int MAX_RAW_PROMPT_CHARS = 6_000;

    private static final Pattern ANSI_ESCAPE = Pattern.compile("\\u001B\\[[0-9;?]*[A-Za-z]");
    private static final Pattern NODE_PAREN_FRAME =
        Pattern.compile("^\\s*at\\s+(?:async\\s+)?(.+?)\\s+\\((.+?):(\\d+)(?::(\\d+))?\\)\\s*$");
    private static final Pattern NODE_BARE_FRAME = Pattern.compile(
        "^\\s*at\\s+(?:async\\s+)?((?:file://|https?://|/|[A-Za-z]:[\\\\/]|\\./|\\.\\./|[^\\s()]+[\\\\/]).+?):(\\d+)(?::(\\d+))?\\s*$");
    private static final Pattern JAVA_FRAME =
        Pattern.compile("^\\s*at\\s+([A-Za-z0-9_$.@/\\-]+)\\(([^():]+)(?::(\\d+))?\\)\\s*$");
    private static final Pattern PYTHON_FRAME =
        Pattern.compile("^\\s*File\\s+\"([^\"]+)\",\\s*line\\s+(\\d+)(?:,\\s*in\\s+(.+?))?\\s*$");
    private static final Pattern GO_LOCATION_FRAME =
        Pattern.compile("^\\s+(.+?\\.go):(\\d+)(?:\\s+\\+0x[0-9a-fA-F]+)?\\s*$");
    private static final Pattern GO_COMPILER_LINE =
        Pattern.compile("^([^\\s:][^:]*\\.go):(\\d+)(?::(\\d+))?:\\s*(.+)$");
    private static final Pattern RUST_BACKTRACE_AT = Pattern.compile("^\\s+at\\s+(.+?\\.rs):(\\d+)(?::(\\d+))?\\s*$");
    private static final Pattern RUST_BACKTRACE_SYM =
        Pattern.compile("^\\s*\\d+:\\s*(?:0x[0-9a-fA-F]+\\s+-\\s+)?(.+)$");
    private static final Pattern RUST_PANIC_NEW =
        Pattern.compile("^thread\\s+'[^']+'\\s+panicked\\s+at\\s+(.+?\\.rs):(\\d+):(\\d+):?\\s*(.*)$");
    private static final Pattern RUST_PANIC_OLD =
        Pattern.compile("^thread\\s+'[^']+'\\s+panicked\\s+at\\s+'([^']*)',\\s*(.+?\\.rs):(\\d+):(\\d+)\\s*$");
    private static final Pattern RUST_ARROW_LOC = Pattern.compile("^\\s*-->\\s+(.+?\\.rs):(\\d+):(\\d+)\\s*$");
    private static final Pattern MAVEN_ERROR = Pattern.compile("^\\[ERROR]\\s+(.+?):\\[(\\d+),(\\d+)]\\s*(.+)$");
    private static final Pattern TSC_PAREN =
        Pattern.compile("^(.+?)\\((\\d+),(\\d+)\\):\\s*(?:error|warning)\\s+(TS\\d+):\\s*(.+)$");
    private static final Pattern TSC_COLON =
        Pattern.compile("^(.+?):(\\d+):(\\d+)\\s+-\\s+(?:error|warning)\\s+(TS\\d+):\\s*(.+)$");
    private static final Pattern EXCEPTION_HEADER =
        Pattern.compile("^(?:Caused by:\\s*|Suppressed:\\s*|Exception in thread \"[^\"]+\"\\s+)?"
            + "(?:[A-Za-z0-9_$.]+(?:Exception|Error|Throwable|Failure)|panic:|fatal error:|Traceback\\s+\\().*");

    private final IdeIntelligenceService ideService;
    private final WorkspaceSymbolCache fallbackCache;

    @Autowired
    public StackTraceAnalyzer(IdeIntelligenceService ideService) {
        this.ideService = ideService;
        this.fallbackCache = null;
    }

    public StackTraceAnalyzer() {
        this.ideService = null;
        this.fallbackCache = new WorkspaceSymbolCache(new MultiLanguageSymbolExtractor());
    }

    public record StackFrame(String raw, String language, String symbol, String fileName, String path, int line,
        int column, boolean inProject, boolean rootCause) {
    }

    public record CodeSnippet(String path, int focusLine, int startLine, int endLine, String symbol, String code) {
    }

    public record StackTraceAnalysis(String language, String summary, List<String> causes, List<StackFrame> frames,
        int inProjectCount, List<CodeSnippet> snippets, String aiPrompt) {
    }

    /** 解析堆栈文本，映射工作区项目帧，抽取前 3 个核心源码上下文并生成一键发送给 Pilot Agent 的诊断提示词。 */
    public StackTraceAnalysis analyze(Path workspace, String rawText) {
        PathValidator validator = new PathValidator(workspace);
        Checks.isNotBlank(rawText, () -> new IllegalArgumentException("堆栈文本 text 不能为空"));
        String bounded = rawText.length() > MAX_INPUT_CHARS ? rawText.substring(0, MAX_INPUT_CHARS) : rawText;
        String cleaned = ANSI_ESCAPE.matcher(bounded).replaceAll("");
        List<String> lines = SourceLexHelper.splitLines(cleaned);

        List<String> workspaceFiles =
            ideService != null ? ideService.listWorkspaceFiles(validator) : fallbackCache.listWorkspaceFiles(validator);
        StackTracePathResolver resolver = new StackTracePathResolver(validator, workspaceFiles);

        ParseAccumulator acc = new ParseAccumulator(resolver);
        for (int i = 0; i < lines.size(); i++) {
            parseLine(lines, i, acc);
        }

        List<StackFrame> frames = finalizeRootCauseFlags(acc);
        String summary = resolveSummary(lines, acc.causes, frames);
        String dominantLang = resolveDominantLanguage(frames, acc.causes);
        int inProjectCount = (int)frames.stream().filter(StackFrame::inProject).count();
        List<CodeSnippet> snippets = extractCoreSnippets(validator, frames);
        String aiPrompt = buildAiPrompt(dominantLang, summary, acc.causes, frames, snippets, lines);

        return new StackTraceAnalysis(dominantLang, summary, List.copyOf(acc.causes), frames, inProjectCount, snippets,
            aiPrompt);
    }

    private static void parseLine(List<String> lines, int index, ParseAccumulator acc) {
        String raw = lines.get(index);
        String trimmed = raw.strip();
        if (trimmed.isEmpty()) {
            return;
        }
        if (trimmed.startsWith("Caused by:")) {
            acc.causeSection++;
            acc.causes.add(trimmed);
            return;
        }
        if (tryMatchCompilerLine(raw, trimmed, acc)) {
            return;
        }
        if (tryMatchRustLine(lines, index, raw, trimmed, acc)) {
            return;
        }
        if (tryMatchNodeAndJava(raw, trimmed, acc)) {
            return;
        }
        if (tryMatchPythonAndGo(lines, index, raw, trimmed, acc)) {
            return;
        }
        if (EXCEPTION_HEADER.matcher(trimmed).matches()) {
            acc.causes.add(trimmed);
        }
    }

    private static boolean tryMatchCompilerLine(String raw, String trimmed, ParseAccumulator acc) {
        Matcher maven = MAVEN_ERROR.matcher(trimmed);
        if (maven.matches()) {
            String rawPath = maven.group(1).strip();
            int line = parseIntOrZero(maven.group(2));
            int col = parseIntOrZero(maven.group(3));
            String msg = maven.group(4).strip();
            acc.addFileFrame(raw, "maven", msg, rawPath, line, col);
            acc.causes.add("Maven 编译错误: " + msg);
            return true;
        }
        Matcher tsc = TSC_PAREN.matcher(trimmed);
        if (!tsc.matches()) {
            tsc = TSC_COLON.matcher(trimmed);
        }
        if (tsc.matches()) {
            String rawPath = tsc.group(1).strip();
            int line = parseIntOrZero(tsc.group(2));
            int col = parseIntOrZero(tsc.group(3));
            String code = tsc.group(4);
            String msg = tsc.group(5).strip();
            acc.addFileFrame(raw, "tsc", code + ": " + msg, rawPath, line, col);
            acc.causes.add(code + ": " + msg);
            return true;
        }
        return false;
    }

    private static boolean tryMatchRustLine(List<String> lines, int index, String raw, String trimmed,
        ParseAccumulator acc) {
        Matcher panicNew = RUST_PANIC_NEW.matcher(trimmed);
        if (panicNew.matches()) {
            acc.causes.add(trimmed);
            acc.addFileFrame(raw, "rust", "panic", panicNew.group(1), parseIntOrZero(panicNew.group(2)),
                parseIntOrZero(panicNew.group(3)));
            return true;
        }
        Matcher panicOld = RUST_PANIC_OLD.matcher(trimmed);
        if (panicOld.matches()) {
            acc.causes.add(trimmed);
            acc.addFileFrame(raw, "rust", panicOld.group(1), panicOld.group(2), parseIntOrZero(panicOld.group(3)),
                parseIntOrZero(panicOld.group(4)));
            return true;
        }
        Matcher btAt = RUST_BACKTRACE_AT.matcher(raw);
        if (btAt.matches()) {
            String symbol = lookBehindRustSymbol(lines, index);
            acc.addFileFrame(raw, "rust", symbol, btAt.group(1), parseIntOrZero(btAt.group(2)),
                parseIntOrZero(btAt.group(3)));
            return true;
        }
        Matcher arrow = RUST_ARROW_LOC.matcher(raw);
        if (arrow.matches()) {
            acc.addFileFrame(raw, "rust", "", arrow.group(1), parseIntOrZero(arrow.group(2)),
                parseIntOrZero(arrow.group(3)));
            return true;
        }
        return false;
    }

    private static boolean tryMatchNodeAndJava(String raw, String trimmed, ParseAccumulator acc) {
        Matcher nodeParen = NODE_PAREN_FRAME.matcher(raw);
        if (nodeParen.matches()) {
            String location = nodeParen.group(2);
            if (looksLikeJsLocation(location, nodeParen.group(4))) {
                String lang = inferJsOrTsLang(location);
                acc.addFileFrame(raw, lang, nodeParen.group(1).strip(), location, parseIntOrZero(nodeParen.group(3)),
                    parseIntOrZero(nodeParen.group(4)));
                return true;
            }
        }
        Matcher nodeBare = NODE_BARE_FRAME.matcher(raw);
        if (nodeBare.matches()) {
            String location = nodeBare.group(1);
            String lang = inferJsOrTsLang(location);
            acc.addFileFrame(raw, lang, "<anonymous>", location, parseIntOrZero(nodeBare.group(2)),
                parseIntOrZero(nodeBare.group(3)));
            return true;
        }
        Matcher java = JAVA_FRAME.matcher(trimmed);
        if (java.matches()) {
            String symbol = java.group(1);
            String fileName = java.group(2).strip();
            int line = parseIntOrZero(java.group(3));
            StackTracePathResolver.ResolvedPath resolved = acc.resolver.resolveJavaFrame(symbol, fileName);
            acc.frames.add(new RawFrame(new StackFrame(trimmed, "java", symbol, fileName, resolved.path(), line, 1,
                resolved.inProject(), false), acc.causeSection));
            return true;
        }
        return false;
    }

    private static boolean tryMatchPythonAndGo(List<String> lines, int index, String raw, String trimmed,
        ParseAccumulator acc) {
        Matcher py = PYTHON_FRAME.matcher(raw);
        if (py.matches()) {
            String symbol = py.group(3) == null ? "" : py.group(3).strip();
            acc.addFileFrame(raw, "python", symbol, py.group(1), parseIntOrZero(py.group(2)), 1);
            return true;
        }
        Matcher goLoc = GO_LOCATION_FRAME.matcher(raw);
        if (goLoc.matches()) {
            String symbol = lookBehindGoSymbol(lines, index);
            acc.addFileFrame(raw, "go", symbol, goLoc.group(1), parseIntOrZero(goLoc.group(2)), 1);
            return true;
        }
        Matcher goCompile = GO_COMPILER_LINE.matcher(trimmed);
        if (goCompile.matches()) {
            acc.addFileFrame(raw, "go", goCompile.group(4).strip(), goCompile.group(1),
                parseIntOrZero(goCompile.group(2)), parseIntOrZero(goCompile.group(3)));
            acc.causes.add("Go 编译错误: " + goCompile.group(4).strip());
            return true;
        }
        return false;
    }

    private static List<StackFrame> finalizeRootCauseFlags(ParseAccumulator acc) {
        if (acc.frames.isEmpty()) {
            return List.of();
        }
        int deepestProjectSection = -1;
        for (RawFrame rf : acc.frames) {
            if (rf.frame().inProject() && rf.causeSection() > deepestProjectSection) {
                deepestProjectSection = rf.causeSection();
            }
        }
        int rootSection = deepestProjectSection >= 0 ? deepestProjectSection : acc.causeSection;
        List<StackFrame> result = new ArrayList<>(acc.frames.size());
        for (RawFrame rf : acc.frames) {
            StackFrame f = rf.frame();
            boolean isRoot = rf.causeSection() == rootSection && acc.causeSection > 0;
            result.add(new StackFrame(f.raw(), f.language(), f.symbol(), f.fileName(), f.path(), f.line(), f.column(),
                f.inProject(), isRoot));
        }
        return List.copyOf(result);
    }

    private static List<CodeSnippet> extractCoreSnippets(PathValidator validator, List<StackFrame> frames) {
        List<StackFrame> ordered = new ArrayList<>();
        for (StackFrame frame : frames) {
            if (frame.inProject() && frame.rootCause() && frame.line() > 0) {
                ordered.add(frame);
            }
        }
        for (StackFrame frame : frames) {
            if (frame.inProject() && !frame.rootCause() && frame.line() > 0) {
                ordered.add(frame);
            }
        }
        Set<String> seenKeys = new LinkedHashSet<>();
        List<CodeSnippet> snippets = new ArrayList<>();
        for (StackFrame frame : ordered) {
            if (snippets.size() >= MAX_SNIPPETS) {
                break;
            }
            String key = frame.path() + ":" + frame.line();
            if (!seenKeys.add(key)) {
                continue;
            }
            CodeSnippet snippet = readFrameSnippet(validator, frame);
            if (snippet != null) {
                snippets.add(snippet);
            }
        }
        return List.copyOf(snippets);
    }

    private static CodeSnippet readFrameSnippet(PathValidator validator, StackFrame frame) {
        Path file;
        try {
            file = validator.resolve(frame.path());
            IdeIntelligenceService.rejectProtectedPilotPath(validator.root(), file);
        } catch (RuntimeException e) {
            return null;
        }
        String content = SourceLexHelper.readUtf8Bounded(file, WorkspaceSymbolCache.MAX_SYMBOL_FILE_BYTES);
        if (content == null) {
            return null;
        }
        List<String> lines = SourceLexHelper.splitLines(content);
        if (lines.isEmpty()) {
            return null;
        }
        int focus = Math.clamp(frame.line(), 1, lines.size());
        int start = Math.max(1, focus - CONTEXT_RADIUS_LINES);
        int end = Math.min(lines.size(), focus + CONTEXT_RADIUS_LINES);
        int width = Integer.toString(end).length();
        StringBuilder code = new StringBuilder();
        for (int ln = start; ln <= end; ln++) {
            String marker = ln == focus ? ">>> " : "    ";
            String num = String.format("%" + width + "d", ln);
            if (ln > start) {
                code.append('\n');
            }
            code.append(marker).append(num).append(" | ").append(lines.get(ln - 1));
        }
        return new CodeSnippet(frame.path(), focus, start, end, frame.symbol(), code.toString());
    }

    private static String buildAiPrompt(String language, String summary, List<String> causes, List<StackFrame> frames,
        List<CodeSnippet> snippets, List<String> rawLines) {
        StringBuilder prompt = new StringBuilder();
        prompt.append("请基于以下异常堆栈与项目源码上下文定位根因，并给出最小化修复方案：\n\n");
        prompt.append("## 异常摘要\n");
        prompt.append("- 语言/工具：").append(language).append('\n');
        prompt.append("- 错误头：").append(summary).append('\n');
        if (causes.size() > 1) {
            prompt.append("- 异常链：\n");
            for (String cause : causes) {
                prompt.append("  - ").append(cause).append('\n');
            }
        }

        List<StackFrame> projectFrames = frames.stream().filter(StackFrame::inProject).toList();
        if (!projectFrames.isEmpty()) {
            prompt.append("\n## 项目源码调用帧（共 ").append(projectFrames.size()).append(" 处）\n");
            int shown = Math.min(projectFrames.size(), 10);
            for (int i = 0; i < shown; i++) {
                StackFrame frame = projectFrames.get(i);
                prompt.append(i + 1).append(". `").append(frame.path()).append(':').append(frame.line()).append('`');
                if (!frame.symbol().isEmpty()) {
                    prompt.append(" — `").append(frame.symbol()).append('`');
                }
                if (frame.rootCause()) {
                    prompt.append("（根因段）");
                }
                prompt.append('\n');
            }
        }

        if (!snippets.isEmpty()) {
            prompt.append("\n## 核心源码上下文（前 ").append(snippets.size()).append(" 个项目帧，上下各 20 行）\n");
            for (CodeSnippet snippet : snippets) {
                String fence = fenceLang(snippet.path());
                prompt.append("\n### `").append(snippet.path()).append(':').append(snippet.focusLine()).append("`（L")
                    .append(snippet.startLine()).append("-L").append(snippet.endLine()).append("）\n");
                prompt.append("```").append(fence).append('\n').append(snippet.code()).append("\n```\n");
            }
        }

        prompt.append("\n## 原始堆栈节选\n```text\n").append(clipRawTrace(rawLines)).append("\n```\n");
        return prompt.toString();
    }

    private static String clipRawTrace(List<String> lines) {
        StringBuilder out = new StringBuilder();
        int count = Math.min(lines.size(), MAX_RAW_PROMPT_LINES);
        for (int i = 0; i < count; i++) {
            String line = lines.get(i);
            if (out.length() + line.length() + 1 > MAX_RAW_PROMPT_CHARS) {
                out.append("\n...（其余堆栈已截断）");
                break;
            }
            if (i > 0) {
                out.append('\n');
            }
            out.append(line);
        }
        if (lines.size() > MAX_RAW_PROMPT_LINES && out.length() < MAX_RAW_PROMPT_CHARS) {
            out.append("\n...（共 ").append(lines.size()).append(" 行，仅保留前 ").append(MAX_RAW_PROMPT_LINES).append(" 行）");
        }
        return out.toString();
    }

    private static String resolveSummary(List<String> lines, List<String> causes, List<StackFrame> frames) {
        if (!causes.isEmpty()) {
            String last = causes.getLast();
            String first = causes.getFirst();
            if (!last.equals(first) && last.startsWith("Caused by:")) {
                return Texts.oneLine(first + " -> " + last, 240);
            }
            if (!last.equals(first) && first.startsWith("Traceback")) {
                return Texts.oneLine(last, 240);
            }
            return Texts.oneLine(first, 240);
        }
        for (String line : lines) {
            String trimmed = line.strip();
            if (!trimmed.isEmpty()) {
                return Texts.oneLine(trimmed, 240);
            }
        }
        return frames.isEmpty() ? "" : Texts.oneLine(frames.getFirst().raw(), 240);
    }

    private static String resolveDominantLanguage(List<StackFrame> frames, List<String> causes) {
        if (!frames.isEmpty()) {
            Map<String, Integer> counts = new LinkedHashMap<>();
            for (StackFrame frame : frames) {
                counts.merge(frame.language(), frame.inProject() ? 3 : 1, Integer::sum);
            }
            return counts.entrySet().stream().max(Comparator.comparingInt(Map.Entry::getValue)).map(Map.Entry::getKey)
                .orElse("unknown");
        }
        for (String cause : causes) {
            String lower = cause.toLowerCase(Locale.ROOT);
            if (lower.startsWith("traceback")) {
                return "python";
            }
            if (lower.startsWith("panic:")) {
                return "go";
            }
            if (lower.contains("exception")) {
                return "java";
            }
        }
        return "unknown";
    }

    private static boolean looksLikeJsLocation(String location, String colGroup) {
        return colGroup != null || location.contains("/") || location.contains("\\") || location.startsWith("file://")
            || location.startsWith("http://") || location.startsWith("https://") || location.startsWith("node:");
    }

    private static String inferJsOrTsLang(String location) {
        String cleaned = StackTracePathResolver.cleanRawLocation(location).toLowerCase(Locale.ROOT);
        if (cleaned.endsWith(".ts") || cleaned.endsWith(".tsx") || cleaned.endsWith(".mts")
            || cleaned.endsWith(".cts")) {
            return "typescript";
        }
        return "javascript";
    }

    private static String lookBehindGoSymbol(List<String> lines, int index) {
        if (index <= 0) {
            return "";
        }
        String prev = lines.get(index - 1).strip();
        int paren = prev.indexOf('(');
        return paren > 0 ? prev.substring(0, paren) : prev;
    }

    private static String lookBehindRustSymbol(List<String> lines, int index) {
        if (index <= 0) {
            return "";
        }
        Matcher matcher = RUST_BACKTRACE_SYM.matcher(lines.get(index - 1));
        return matcher.matches() ? matcher.group(1).strip() : "";
    }

    private static String extractFileName(String path) {
        if (path == null || path.isEmpty()) {
            return "";
        }
        String slash = path.replace('\\', '/');
        int idx = slash.lastIndexOf('/');
        return idx >= 0 ? slash.substring(idx + 1) : slash;
    }

    private static String fenceLang(String path) {
        return MultiLanguageSymbolExtractor.languageForExtension(FileNames.extension(path));
    }

    private static int parseIntOrZero(String digits) {
        if (digits == null || digits.isBlank() || digits.length() > 9) {
            return 0;
        }
        return Math.max(0, Integer.parseInt(digits.strip()));
    }

    private record RawFrame(StackFrame frame, int causeSection) {
    }

    private static final class ParseAccumulator {
        final StackTracePathResolver resolver;
        final List<String> causes = new ArrayList<>();
        final List<RawFrame> frames = new ArrayList<>();
        int causeSection;

        ParseAccumulator(StackTracePathResolver resolver) {
            this.resolver = resolver;
        }

        void addFileFrame(String raw, String lang, String symbol, String rawLocation, int line, int col) {
            StackTracePathResolver.ResolvedPath resolved = resolver.resolveFileLocation(rawLocation);
            String cleaned = StackTracePathResolver.cleanRawLocation(rawLocation);
            String fileName = extractFileName(resolved.path().isEmpty() ? cleaned : resolved.path());
            int safeCol = col > 0 ? col : 1;
            frames.add(new RawFrame(new StackFrame(raw.strip(), lang, symbol == null ? "" : symbol, fileName,
                resolved.path(), line, safeCol, resolved.inProject(), false), causeSection));
        }
    }
}
