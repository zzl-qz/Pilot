package com.pilot.server.pipeline;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileSystems;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.nio.file.PathMatcher;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeoutException;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.springframework.stereotype.Service;

import com.pilot.core.exec.EnvironmentSanitizer;
import com.pilot.core.exec.ProcessSupport;
import com.pilot.core.index.JavaSymbolExtractor;
import com.pilot.core.index.LanguageSymbolExtractor;
import com.pilot.core.index.PythonSymbolExtractor;
import com.pilot.core.index.SymbolEntry;
import com.pilot.core.index.TypeScriptSymbolExtractor;
import com.pilot.core.util.HostOs;
import com.pilot.core.util.Sha256;
import com.pilot.core.util.Texts;
import com.pilot.kit.util.Checks;
import com.pilot.kit.wire.Jsons;

import tools.jackson.databind.JsonNode;

import lombok.extern.slf4j.Slf4j;

/**
 * 确定性代码选择器执行引擎：在工作区上按版本化 {@link SelectorDefinition} 产出有限、有序、带行号与内容指纹的候选集。
 *
 * <p>支持 {@code regex}、内置多语言结构化 {@code symbol}（复用 {@code CodeIndex} 提取器），以及可选外部
 * {@code ast-grep}/{@code sg}（Tree-sitter）CLI 加速；当外部 CLI 缺失时显式记录回退说明并无缝切换至内置确定性匹配。
 */
@Service
@Slf4j
public class DeterministicSelectorEngine {
    private static final int MAX_SCAN_FILES = 6_000;
    private static final long MAX_FILE_BYTES = 1024L * 1024L;
    private static final int MAX_SNIPPET_CHARS = 1_200;
    private static final int MAX_AST_GREP_OUTPUT_BYTES = 8 * 1024 * 1024;
    private static final int VERSION_PROBE_MAX_BYTES = 4_096;
    private static final Duration VERSION_PROBE_TIMEOUT = Duration.ofSeconds(3);
    private static final Duration AST_GREP_TIMEOUT = Duration.ofSeconds(15);
    private static final Pattern AST_GREP_TOKEN =
        Pattern.compile("\\s*,\\s*\\$\\$\\$(?:[A-Z_][A-Z0-9_]*)?\\s*|\\s*\\$\\$\\$(?:[A-Z_][A-Z0-9_]*)?\\s*|"
            + "\\$\\$?[A-Z_][A-Z0-9_]*|\\s+");
    private static final Set<String> SKIPPED_DIRS = Set.of(".git", "node_modules", "target", "build", "dist", ".gradle",
        ".idea", ".vscode", ".pilot", "__pycache__");

    private final List<LanguageSymbolExtractor> symbolExtractors =
        List.of(new JavaSymbolExtractor(), new TypeScriptSymbolExtractor(), new PythonSymbolExtractor());

    public record Candidate(String id, String file, int startLine, int endLine, String symbol, String nodeType,
        String snippet, String contentSha256) {
        public String location() {
            return startLine == endLine ? file + ":" + startLine : file + ":" + startLine + "-" + endLine;
        }
    }

    public record SelectionResult(String selectorName, String selectorVersion, String engineUsed, String engineNote,
        int scannedFiles, List<Candidate> candidates, boolean truncated) {
    }

    public SelectionResult select(Path workspace, SelectorDefinition selector) {
        Checks.isTrue(workspace != null && Files.isDirectory(workspace),
            () -> new IllegalArgumentException("工作区目录不存在：" + workspace));
        Checks.isNotNull(selector, () -> new IllegalArgumentException("selector 不能为空"));
        Path root = workspace.toAbsolutePath().normalize();

        if (SelectorDefinition.KIND_AST_GREP.equals(selector.kind())) {
            SelectionResult external = tryAstGrepCli(root, selector);
            if (external != null) {
                return external;
            }
            return runBuiltIn(root, selector, SelectorDefinition.KIND_SYMBOL,
                "未检测到本机 ast-grep（Tree-sitter）CLI，已显式回退至内置结构化符号/正则确定性选择器。", true);
        }
        return runBuiltIn(root, selector, selector.kind(), "", false);
    }

    private SelectionResult runBuiltIn(Path root, SelectorDefinition selector, String effectiveKind, String note,
        boolean astGrepFallback) {
        Pattern pattern = compilePattern(selector.pattern(), astGrepFallback);
        List<PathMatcher> includes = compileMatchers(selector.includeGlobs());
        List<PathMatcher> excludes = compileMatchers(selector.excludeGlobs());
        List<Path> files = collectFiles(root, includes, excludes, selector.language());

        List<Candidate> candidates = new ArrayList<>();
        boolean truncated = false;
        int scanned = 0;
        for (Path file : files) {
            scanned++;
            String rel = root.relativize(file).toString().replace('\\', '/');
            List<String> lines = readLinesSafely(file);
            if (lines == null) {
                continue;
            }
            List<Candidate> found =
                selectCandidatesInFile(file, rel, lines, pattern, selector, effectiveKind, astGrepFallback);
            for (Candidate item : found) {
                if (candidates.size() >= selector.maxCandidates()) {
                    truncated = true;
                    break;
                }
                candidates.add(item);
            }
            if (truncated) {
                break;
            }
        }
        candidates.sort(Comparator.comparing(Candidate::file).thenComparingInt(Candidate::startLine)
            .thenComparingInt(Candidate::endLine));
        return new SelectionResult(selector.name(), selector.version(), effectiveKind, note, scanned,
            List.copyOf(candidates), truncated);
    }

    private List<Candidate> selectCandidatesInFile(Path file, String rel, List<String> lines, Pattern pattern,
        SelectorDefinition selector, String effectiveKind, boolean astGrepFallback) {
        if (!SelectorDefinition.KIND_SYMBOL.equals(effectiveKind)) {
            return matchRegex(rel, lines, pattern, selector);
        }
        List<Candidate> symbols = matchSymbols(file, rel, lines, pattern, selector);
        if (symbols.isEmpty() && astGrepFallback && selector.symbolKind().isEmpty()) {
            return matchRegex(rel, lines, pattern, selector);
        }
        return symbols;
    }

    private static Pattern compilePattern(String rawPattern, boolean astGrepFallback) {
        String regex = astGrepFallback ? astGrepPatternToRegex(rawPattern) : rawPattern;
        return Pattern.compile(regex, Pattern.MULTILINE);
    }

    /**
     * 将 ast-grep 模式（含 {@code $VAR}、{@code $$OP}、{@code $$$ARGS} 等元变量及字面量代码符号）安全转换为有界正则，
     * 避免原样传入 {@link Pattern#compile} 导致 {@code $} 被误解析为行尾锚点、语法异常或回溯爆炸。
     */
    static String astGrepPatternToRegex(String raw) {
        String input = raw == null ? "" : raw.strip();
        StringBuilder regex = new StringBuilder(input.length() * 2);
        Matcher matcher = AST_GREP_TOKEN.matcher(input);
        int cursor = 0;
        while (matcher.find()) {
            if (matcher.start() > cursor) {
                regex.append(Pattern.quote(input.substring(cursor, matcher.start())));
            }
            String token = matcher.group();
            String stripped = token.strip();
            if (stripped.startsWith(",")) {
                regex.append("(?:\\s*,\\s*[\\s\\S]{0,200}?)?\\s*");
            } else if (stripped.startsWith("$$$")) {
                regex.append("\\s*[\\s\\S]{0,200}?\\s*");
            } else if (stripped.startsWith("$")) {
                regex.append("[^;\\n]{1,160}?");
            } else {
                regex.append(whitespaceReplacement(input, matcher.start(), matcher.end()));
            }
            cursor = matcher.end();
        }
        if (cursor < input.length()) {
            regex.append(Pattern.quote(input.substring(cursor)));
        }
        return regex.toString();
    }

    private static String whitespaceReplacement(String input, int start, int end) {
        char prev = start > 0 ? input.charAt(start - 1) : 0;
        char next = end < input.length() ? input.charAt(end) : 0;
        if (isWordChar(prev) && isWordChar(next)) {
            return "\\s+";
        }
        if (isWordChar(prev) && next == '$') {
            return "\\b\\s*";
        }
        return "\\s*";
    }

    private static boolean isWordChar(char c) {
        return Character.isLetterOrDigit(c) || c == '_';
    }

    private List<Candidate> matchSymbols(Path file, String rel, List<String> lines, Pattern pattern,
        SelectorDefinition selector) {
        LanguageSymbolExtractor extractor =
            symbolExtractors.stream().filter(ex -> ex.canExtractFile(file)).findFirst().orElse(null);
        if (extractor == null) {
            return matchRegex(rel, lines, pattern, selector);
        }
        List<SymbolEntry> symbols = extractor.extractSymbols(rel, lines);
        List<Candidate> out = new ArrayList<>();
        for (SymbolEntry sym : symbols) {
            if (!selector.symbolKind().isEmpty() && !sym.kind().name().equalsIgnoreCase(selector.symbolKind())) {
                continue;
            }
            String snippet = sliceLines(lines, sym.startLine(), sym.endLine());
            boolean matched = pattern.matcher(sym.name()).find() || pattern.matcher(sym.signature()).find()
                || pattern.matcher(snippet).find();
            if (!matched) {
                continue;
            }
            String hash =
                Sha256.hex(rel + ":" + sym.startLine() + ":" + sym.endLine() + ":" + snippet).substring(0, 12);
            out.add(new Candidate("cand_" + hash, rel, sym.startLine(), sym.endLine(), sym.name(),
                sym.kind().name().toLowerCase(Locale.ROOT), clip(snippet), hash));
        }
        return out;
    }

    private static List<Candidate> matchRegex(String rel, List<String> lines, Pattern pattern,
        SelectorDefinition selector) {
        String joined = String.join("\n", lines);
        Matcher matcher = pattern.matcher(joined);
        List<Candidate> out = new ArrayList<>();
        int lastMatchedLine = -1;
        while (matcher.find()) {
            int matchLine = lineNumberAt(joined, matcher.start());
            if (matchLine == lastMatchedLine) {
                continue;
            }
            lastMatchedLine = matchLine;
            int start = Math.max(1, matchLine - selector.contextLines());
            int end = Math.min(lines.size(), matchLine + selector.contextLines());
            String snippet = sliceLines(lines, start, end);
            String hash = Sha256.hex(rel + ":" + start + ":" + end + ":" + snippet).substring(0, 12);
            out.add(new Candidate("cand_" + hash, rel, start, end, "", "regex_match", clip(snippet), hash));
        }
        return out;
    }

    /**
     * 若宿主机已安装 ast-grep（优先探测 {@code ast-grep}，再校验 {@code sg --version} 输出含 {@code ast-grep}，
     * 避免误撞 Linux {@code shadow-utils} 的 {@code /usr/bin/sg}），调用其原生 Tree-sitter 结构化匹配并解析 JSON 结果。
     */
    private SelectionResult tryAstGrepCli(Path root, SelectorDefinition selector) {
        String binary = resolveAstGrepBinary(astGrepBinaryCandidates(HostOs.isWindows()),
            DeterministicSelectorEngine::probeVersion);
        if (binary == null) {
            return null;
        }
        List<String> cmd = new ArrayList<>();
        cmd.add(binary);
        cmd.add("run");
        cmd.add("--pattern");
        cmd.add(selector.pattern());
        if (!selector.language().isEmpty()) {
            cmd.add("--lang");
            cmd.add(selector.language());
        }
        cmd.add("--json");
        cmd.add(".");
        try {
            ProcessBuilder pb = new ProcessBuilder(cmd).directory(root.toFile());
            sanitizeProcessEnv(pb);
            ProcessSupport.CapturedOutput captured =
                ProcessSupport.captureStdoutUtf8(pb, AST_GREP_TIMEOUT, MAX_AST_GREP_OUTPUT_BYTES);
            String stdout = captured.output();
            if (captured.exitCode() != 0 && stdout.isBlank()) {
                return null;
            }
            return parseAstGrepJson(root, stdout, selector);
        } catch (IOException | TimeoutException | RuntimeException e) {
            log.debug("本机 ast-grep CLI 不可用或执行失败，将回退内置选择器: {}", e.getMessage());
            return null;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            log.debug("ast-grep CLI 执行被中断，将回退内置选择器: {}", e.getMessage());
            return null;
        }
    }

    static List<String> astGrepBinaryCandidates(boolean windows) {
        return windows ? List.of("ast-grep.exe", "ast-grep", "sg.exe", "sg") : List.of("ast-grep", "sg");
    }

    static String resolveAstGrepBinary(List<String> candidates,
        Function<String, ProcessSupport.CapturedOutput> versionProber) {
        for (String candidate : candidates) {
            ProcessSupport.CapturedOutput probed = versionProber.apply(candidate);
            if (probed != null && isAstGrepVersionOutput(probed.exitCode(), probed.output())) {
                return candidate;
            }
        }
        return null;
    }

    static boolean isAstGrepVersionOutput(int exitCode, String output) {
        return exitCode == 0 && output != null && output.toLowerCase(Locale.ROOT).contains("ast-grep");
    }

    private static ProcessSupport.CapturedOutput probeVersion(String binary) {
        try {
            ProcessBuilder pb = new ProcessBuilder(binary, "--version");
            sanitizeProcessEnv(pb);
            return ProcessSupport.captureUtf8(pb, VERSION_PROBE_TIMEOUT, VERSION_PROBE_MAX_BYTES);
        } catch (IOException | TimeoutException | RuntimeException e) {
            log.trace("探测 {} --version 失败: {}", binary, e.getMessage());
            return null;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return null;
        }
    }

    private static void sanitizeProcessEnv(ProcessBuilder pb) {
        Map<String, String> clean = EnvironmentSanitizer.defaults().inherit(System.getenv());
        Map<String, String> env = pb.environment();
        env.clear();
        env.putAll(clean);
    }

    static SelectionResult parseAstGrepJson(Path root, String stdout, SelectorDefinition selector) {
        JsonNode array = Jsons.readTree(stdout == null || stdout.isBlank() ? "[]" : stdout);
        if (array == null || !array.isArray()) {
            return null;
        }
        List<PathMatcher> includes = compileMatchers(selector.includeGlobs());
        List<PathMatcher> excludes = compileMatchers(selector.excludeGlobs());
        List<Candidate> out = new ArrayList<>();
        Set<String> matchedFiles = new LinkedHashSet<>();
        boolean truncated = false;
        for (JsonNode item : array) {
            String file = normalizeRelativePath(root, item.path("file").asString(""));
            if (file == null || !matchesFileFilters(file, includes, excludes, selector.language())) {
                continue;
            }
            if (out.size() >= selector.maxCandidates()) {
                truncated = true;
                break;
            }
            int start = item.path("range").path("start").path("line").asInt(0) + 1;
            int end = Math.max(start, item.path("range").path("end").path("line").asInt(start - 1) + 1);
            String text = clip(item.path("text").asString(""));
            String hash = Sha256.hex(file + ":" + start + ":" + end + ":" + text).substring(0, 12);
            matchedFiles.add(file);
            out.add(new Candidate("cand_" + hash, file, start, end, "", "ast_grep", text, hash));
        }
        out.sort(Comparator.comparing(Candidate::file).thenComparingInt(Candidate::startLine)
            .thenComparingInt(Candidate::endLine));
        return new SelectionResult(selector.name(), selector.version(), "ast_grep", "使用本机 ast-grep（Tree-sitter）引擎",
            matchedFiles.size(), List.copyOf(out), truncated);
    }

    static String normalizeRelativePath(Path root, String rawPath) {
        if (rawPath == null || rawPath.isBlank()) {
            return null;
        }
        String normalized = rawPath.strip().replace('\\', '/');
        while (normalized.startsWith("./")) {
            normalized = normalized.substring(2);
        }
        if (root != null) {
            String rootSlash = root.toAbsolutePath().normalize().toString().replace('\\', '/');
            if (!rootSlash.endsWith("/")) {
                rootSlash = rootSlash + "/";
            }
            if (normalized.regionMatches(HostOs.isWindows(), 0, rootSlash, 0, rootSlash.length())) {
                normalized = normalized.substring(rootSlash.length());
            } else if (normalized.startsWith("/") || normalized.matches("^[A-Za-z]:/.*")) {
                return null;
            }
        }
        if (normalized.isEmpty()) {
            return null;
        }
        String[] segments = normalized.split("/");
        for (int i = 0; i < segments.length; i++) {
            String seg = segments[i];
            if (seg.isEmpty() || ".".equals(seg) || "..".equals(seg)) {
                return null;
            }
            if (i < segments.length - 1 && SKIPPED_DIRS.contains(seg)) {
                return null;
            }
        }
        return normalized;
    }

    private static boolean matchesFileFilters(String rel, List<PathMatcher> includes, List<PathMatcher> excludes,
        String language) {
        if (!matchesLanguage(rel, language)) {
            return false;
        }
        Path relPath;
        try {
            relPath = Path.of(rel);
        } catch (InvalidPathException e) {
            log.debug("忽略非法候选路径 {}: {}", rel, e.getMessage());
            return false;
        }
        if (!includes.isEmpty() && includes.stream().noneMatch(m -> m.matches(relPath))) {
            return false;
        }
        return excludes.stream().noneMatch(m -> m.matches(relPath));
    }

    private static List<Path> collectFiles(Path root, List<PathMatcher> includes, List<PathMatcher> excludes,
        String language) {
        List<Path> found = new ArrayList<>();
        try {
            Files.walkFileTree(root, new SimpleFileVisitor<>() {
                @Override
                public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) {
                    if (!dir.equals(root) && SKIPPED_DIRS.contains(dir.getFileName().toString())) {
                        return FileVisitResult.SKIP_SUBTREE;
                    }
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) {
                    if (found.size() >= MAX_SCAN_FILES) {
                        return FileVisitResult.TERMINATE;
                    }
                    if (!attrs.isRegularFile() || attrs.size() > MAX_FILE_BYTES) {
                        return FileVisitResult.CONTINUE;
                    }
                    String rel = root.relativize(file).toString().replace('\\', '/');
                    if (!matchesFileFilters(rel, includes, excludes, language)) {
                        return FileVisitResult.CONTINUE;
                    }
                    found.add(file);
                    return FileVisitResult.CONTINUE;
                }
            });
        } catch (IOException e) {
            log.warn("遍历工作区 {} 收集候选文件失败: {}", root, e.getMessage());
        }
        found.sort(Comparator.comparing(p -> root.relativize(p).toString().replace('\\', '/')));
        return found;
    }

    private static boolean matchesLanguage(String rel, String language) {
        if (language == null || language.isBlank()) {
            return true;
        }
        String lower = rel.toLowerCase(Locale.ROOT);
        return switch (language.toLowerCase(Locale.ROOT)) {
            case "java" -> lower.endsWith(".java");
            case "ts", "typescript" -> lower.endsWith(".ts") || lower.endsWith(".tsx");
            case "js", "javascript" -> lower.endsWith(".js") || lower.endsWith(".jsx") || lower.endsWith(".mjs");
            case "py", "python" -> lower.endsWith(".py");
            case "go" -> lower.endsWith(".go");
            case "rs", "rust" -> lower.endsWith(".rs");
            default -> lower.endsWith("." + language.toLowerCase(Locale.ROOT));
        };
    }

    private static List<PathMatcher> compileMatchers(List<String> globs) {
        List<PathMatcher> out = new ArrayList<>();
        for (String glob : globs) {
            if (glob == null || glob.isBlank()) {
                continue;
            }
            String clean = glob.strip().replace('\\', '/');
            while (clean.startsWith("./")) {
                clean = clean.substring(2);
            }
            if (clean.isEmpty()) {
                continue;
            }
            addGlobMatcher(out, clean);
            if (clean.startsWith("**/")) {
                addGlobMatcher(out, clean.substring(3));
            }
            if (clean.contains("/**/")) {
                addGlobMatcher(out, clean.replace("/**/", "/"));
            }
        }
        return out;
    }

    private static void addGlobMatcher(List<PathMatcher> target, String glob) {
        try {
            target.add(FileSystems.getDefault().getPathMatcher("glob:" + glob));
        } catch (IllegalArgumentException e) {
            log.warn("忽略非法 glob 表达式 `{}`: {}", glob, e.getMessage());
        }
    }

    private static List<String> readLinesSafely(Path file) {
        try {
            byte[] bytes = Files.readAllBytes(file);
            if (Texts.isBinary(bytes)) {
                return null;
            }
            return List.of(new String(bytes, StandardCharsets.UTF_8).split("\\R", -1));
        } catch (IOException e) {
            log.debug("读取候选文件 {} 失败: {}", file, e.getMessage());
            return null;
        }
    }

    private static String sliceLines(List<String> lines, int startLine, int endLine) {
        StringBuilder out = new StringBuilder();
        int from = Math.max(1, startLine);
        int to = Math.min(lines.size(), endLine);
        for (int line = from; line <= to; line++) {
            out.append(line).append(": ").append(lines.get(line - 1));
            if (line < to) {
                out.append('\n');
            }
        }
        return out.toString();
    }

    private static int lineNumberAt(String text, int offset) {
        int line = 1;
        for (int i = 0; i < offset && i < text.length(); i++) {
            if (text.charAt(i) == '\n') {
                line++;
            }
        }
        return line;
    }

    private static String clip(String snippet) {
        String clean = snippet == null ? "" : snippet.strip();
        return clean.length() <= MAX_SNIPPET_CHARS ? clean : clean.substring(0, MAX_SNIPPET_CHARS) + "\n…";
    }
}
