package com.pilot.server.pipeline;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.PathMatcher;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.springframework.stereotype.Service;

import com.pilot.core.exec.ProcessSupport;
import com.pilot.core.index.JavaSymbolExtractor;
import com.pilot.core.index.LanguageSymbolExtractor;
import com.pilot.core.index.PythonSymbolExtractor;
import com.pilot.core.index.SymbolEntry;
import com.pilot.core.index.TypeScriptSymbolExtractor;
import com.pilot.core.util.Sha256;
import com.pilot.core.util.Texts;
import com.pilot.kit.util.Checks;

import lombok.extern.slf4j.Slf4j;

/**
 * 确定性代码选择器执行引擎：在工作区上按版本化 {@link SelectorDefinition} 产出有限、有序、带行号与内容指纹的候选集。
 * 外部 ast-grep 探测与解析委托给 {@link SelectorAstGrepSupport}，文件遍历与过滤委托给 {@link SelectorFileFilter}。
 */
@Service
@Slf4j
public class DeterministicSelectorEngine {

    private final List<LanguageSymbolExtractor> symbolExtractors =
        List.of(new JavaSymbolExtractor(), new TypeScriptSymbolExtractor(), new PythonSymbolExtractor()); // 内置多语言符号提取器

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
        Checks.isTrue(workspace != null && Files.isDirectory(workspace), "工作区目录不存在：" + workspace);
        Checks.isNotNull(selector, "selector 不能为空");
        Path root = workspace.toAbsolutePath().normalize();
        if (!SelectorDefinition.KIND_AST_GREP.equals(selector.kind())) {
            return runBuiltIn(root, selector, selector.kind(), "", false);
        }
        SelectionResult external = SelectorAstGrepSupport.tryAstGrepCli(root, selector);
        if (external != null) return external;
        return runBuiltIn(root, selector, SelectorDefinition.KIND_SYMBOL,
            "未检测到本机 ast-grep（Tree-sitter）CLI，已显式回退至内置结构化符号/正则确定性选择器。", true);
    }

    private SelectionResult runBuiltIn(Path root, SelectorDefinition selector, String effectiveKind, String note,
        boolean astGrepFallback) {
        Pattern pattern = compilePattern(selector.pattern(), astGrepFallback);
        List<PathMatcher> includes = SelectorFileFilter.compileMatchers(selector.includeGlobs());
        List<PathMatcher> excludes = SelectorFileFilter.compileMatchers(selector.excludeGlobs());
        List<Path> files = SelectorFileFilter.collectFiles(root, includes, excludes, selector.language());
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
            if (appendUpToLimit(candidates, found, selector.maxCandidates())) {
                truncated = true;
                break;
            }
        }
        candidates.sort(Comparator.comparing(Candidate::file).thenComparingInt(Candidate::startLine)
            .thenComparingInt(Candidate::endLine));
        return new SelectionResult(selector.name(), selector.version(), effectiveKind, note, scanned,
            List.copyOf(candidates), truncated);
    }

    private static boolean appendUpToLimit(List<Candidate> target, List<Candidate> found, int maxCandidates) {
        for (Candidate item : found) {
            if (target.size() >= maxCandidates) return true;
            target.add(item);
        }
        return false;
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
                sym.kind().name().toLowerCase(Locale.ROOT), SelectorFileFilter.clip(snippet), hash));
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
            int matchLine = Texts.lineNumberAt(joined, matcher.start());
            if (matchLine == lastMatchedLine) {
                continue;
            }
            lastMatchedLine = matchLine;
            int start = Math.max(1, matchLine - selector.contextLines());
            int end = Math.min(lines.size(), matchLine + selector.contextLines());
            String snippet = sliceLines(lines, start, end);
            String hash = Sha256.hex(rel + ":" + start + ":" + end + ":" + snippet).substring(0, 12);
            out.add(new Candidate("cand_" + hash, rel, start, end, "", "regex_match", SelectorFileFilter.clip(snippet),
                hash));
        }
        return out;
    }

    private static Pattern compilePattern(String rawPattern, boolean astGrepFallback) {
        String regex = astGrepFallback ? astGrepPatternToRegex(rawPattern) : rawPattern;
        return Pattern.compile(regex, Pattern.MULTILINE);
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

    static String astGrepPatternToRegex(String raw) {
        return SelectorAstGrepSupport.astGrepPatternToRegex(raw);
    }

    static List<String> astGrepBinaryCandidates(boolean windows) {
        return SelectorAstGrepSupport.astGrepBinaryCandidates(windows);
    }

    static String resolveAstGrepBinary(List<String> candidates,
        Function<String, ProcessSupport.CapturedOutput> versionProber) {
        return SelectorAstGrepSupport.resolveAstGrepBinary(candidates, versionProber);
    }

    static boolean isAstGrepVersionOutput(int exitCode, String output) {
        return SelectorAstGrepSupport.isAstGrepVersionOutput(exitCode, output);
    }

    static SelectionResult parseAstGrepJson(Path root, String stdout, SelectorDefinition selector) {
        return SelectorAstGrepSupport.parseAstGrepJson(root, stdout, selector);
    }

    static String normalizeRelativePath(Path root, String rawPath) {
        return SelectorFileFilter.normalizeRelativePath(root, rawPath);
    }
}
