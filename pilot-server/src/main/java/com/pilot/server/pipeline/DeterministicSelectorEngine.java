package com.pilot.server.pipeline;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileSystems;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.PathMatcher;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.springframework.stereotype.Service;

import com.pilot.core.index.JavaSymbolExtractor;
import com.pilot.core.index.LanguageSymbolExtractor;
import com.pilot.core.index.PythonSymbolExtractor;
import com.pilot.core.index.SymbolEntry;
import com.pilot.core.index.TypeScriptSymbolExtractor;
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
                "未检测到本机 ast-grep/sg（Tree-sitter）CLI，已显式回退至内置结构化符号/正则确定性选择器。");
        }
        return runBuiltIn(root, selector, selector.kind(), "");
    }

    private SelectionResult runBuiltIn(Path root, SelectorDefinition selector, String effectiveKind, String note) {
        Pattern pattern = Pattern.compile(selector.pattern(), Pattern.MULTILINE);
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
            List<Candidate> found = SelectorDefinition.KIND_SYMBOL.equals(effectiveKind)
                ? matchSymbols(file, rel, lines, pattern, selector) : matchRegex(rel, lines, pattern, selector);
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

    /** 若宿主机已安装 ast-grep（sg），调用其原生 Tree-sitter 结构化匹配并解析 JSON 结果。 */
    private SelectionResult tryAstGrepCli(Path root, SelectorDefinition selector) {
        String binary = System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win") ? "sg.exe" : "sg";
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
            Process proc = new ProcessBuilder(cmd).directory(root.toFile()).redirectErrorStream(false).start();
            String stdout = new String(proc.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            boolean finished = proc.waitFor(15, TimeUnit.SECONDS);
            if (!finished) {
                proc.destroyForcibly();
                return null;
            }
            if (proc.exitValue() != 0 && stdout.isBlank()) {
                return null;
            }
            JsonNode array = Jsons.readTree(stdout.isBlank() ? "[]" : stdout);
            if (array == null || !array.isArray()) {
                return null;
            }
            List<Candidate> out = new ArrayList<>();
            boolean truncated = false;
            for (JsonNode item : array) {
                if (out.size() >= selector.maxCandidates()) {
                    truncated = true;
                    break;
                }
                String file = item.path("file").asString("").replace('\\', '/');
                int start = item.path("range").path("start").path("line").asInt(0) + 1;
                int end = Math.max(start, item.path("range").path("end").path("line").asInt(start - 1) + 1);
                String text = clip(item.path("text").asString(""));
                String hash = Sha256.hex(file + ":" + start + ":" + end + ":" + text).substring(0, 12);
                out.add(new Candidate("cand_" + hash, file, start, end, "", "ast_grep", text, hash));
            }
            out.sort(Comparator.comparing(Candidate::file).thenComparingInt(Candidate::startLine));
            return new SelectionResult(selector.name(), selector.version(), "ast_grep", "使用本机 ast-grep（Tree-sitter）引擎",
                out.size(), List.copyOf(out), truncated);
        } catch (IOException | InterruptedException | RuntimeException e) {
            if (e instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
            log.debug("本机 ast-grep CLI 不可用，将回退内置选择器: {}", e.getMessage());
            return null;
        }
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
                    Path relPath = Path.of(rel);
                    if (!matchesLanguage(rel, language)) {
                        return FileVisitResult.CONTINUE;
                    }
                    if (!includes.isEmpty() && includes.stream().noneMatch(m -> m.matches(relPath))) {
                        return FileVisitResult.CONTINUE;
                    }
                    if (excludes.stream().anyMatch(m -> m.matches(relPath))) {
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
            if (glob != null && !glob.isBlank()) {
                String clean = glob.strip().replace('\\', '/');
                out.add(FileSystems.getDefault().getPathMatcher("glob:" + clean));
                if (clean.startsWith("**/")) {
                    out.add(FileSystems.getDefault().getPathMatcher("glob:" + clean.substring(3)));
                }
            }
        }
        return out;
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
