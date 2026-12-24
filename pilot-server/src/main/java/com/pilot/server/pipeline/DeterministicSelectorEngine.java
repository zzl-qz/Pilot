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
 * 按指定规则找出值得复查的代码，把文件、行号和片段一起交给预览页或分批检查任务。
 * 想知道哪些文件会被跳过，先看 {@link SelectorFileFilter}。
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

    /** 用户指定 ast-grep 却用不了时改查符号，并在结果里说明这次用了什么规则。 */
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

    /** 先按范围找文件，再从文件中截出真正需要复核的代码。 */
    private SelectionResult runBuiltIn(Path root, SelectorDefinition selector, String effectiveKind, String note,
        boolean astGrepFallback) {
        Pattern pattern = compilePattern(selector.pattern(), astGrepFallback);
        List<PathMatcher> includes = SelectorFileFilter.compileMatchers(selector.includeGlobs());
        List<PathMatcher> excludes = SelectorFileFilter.compileMatchers(selector.excludeGlobs());
        List<Path> files = SelectorFileFilter.collectFiles(root, includes, excludes, selector.language());
        List<Candidate> candidates = new ArrayList<>();
        boolean truncated = false;
        int scanned = 0;
        // 逐个文件读，单个文件打不开或是二进制，就接着看下一个。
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
        // 按文件名和行号固定顺序，下一步按这个顺序分批。
        candidates.sort(Comparator.comparing(Candidate::file).thenComparingInt(Candidate::startLine)
            .thenComparingInt(Candidate::endLine));
        return new SelectionResult(selector.name(), selector.version(), effectiveKind, note, scanned,
            List.copyOf(candidates), truncated);
    }

    /** 只有确实还有一条装不下时才算截断，恰好装满不算。 */
    private static boolean appendUpToLimit(List<Candidate> target, List<Candidate> found, int maxCandidates) {
        for (Candidate item : found) {
            if (target.size() >= maxCandidates) return true;
            target.add(item);
        }
        return false;
    }

    /** 从 ast-grep 退回查符号时，若没限定符号类型，还可以直接查正文。 */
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

    /** 命中方法名、签名或方法体任意一处，就把整段定义作为候选。 */
    private List<Candidate> matchSymbols(Path file, String rel, List<String> lines, Pattern pattern,
        SelectorDefinition selector) {
        LanguageSymbolExtractor extractor =
            symbolExtractors.stream().filter(ex -> ex.canExtractFile(file)).findFirst().orElse(null);
        // 暂时不认识这种语言时，仍能按正则查找。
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
            // 先用原片段算标识再缩短展示内容，末尾改动也能区分出来。
            String hash =
                Sha256.hex(rel + ":" + sym.startLine() + ":" + sym.endLine() + ":" + snippet).substring(0, 12);
            out.add(new Candidate("cand_" + hash, rel, sym.startLine(), sym.endLine(), sym.name(),
                sym.kind().name().toLowerCase(Locale.ROOT), SelectorFileFilter.clip(snippet), hash));
        }
        return out;
    }

    /** 按匹配起点所在行取上下文，保留原文件行号。 */
    private static List<Candidate> matchRegex(String rel, List<String> lines, Pattern pattern,
        SelectorDefinition selector) {
        String joined = String.join("\n", lines);
        Matcher matcher = pattern.matcher(joined);
        List<Candidate> out = new ArrayList<>();
        int lastMatchedLine = -1;
        while (matcher.find()) {
            int matchLine = Texts.lineNumberAt(joined, matcher.start());
            // 同一行重复出现多次也只取一段，避免模型反复读相同的代码。
            if (matchLine == lastMatchedLine) {
                continue;
            }
            lastMatchedLine = matchLine;
            // 第一行和最后一行附近的命中只能向文件内取上下文。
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

    /** 保留末尾空行，减少截取上下文时与原文件的差异。 */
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

    /** 传给模型的片段从原文件行号开始编号，方便直接定位。 */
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
