package com.pilot.server.pipeline;

import java.io.IOException;
import java.nio.file.Path;
import java.nio.file.PathMatcher;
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

import com.pilot.core.exec.EnvironmentSanitizer;
import com.pilot.core.exec.ProcessSupport;
import com.pilot.core.util.HostOs;
import com.pilot.core.util.Sha256;
import com.pilot.kit.wire.Jsons;
import com.pilot.server.pipeline.DeterministicSelectorEngine.Candidate;
import com.pilot.server.pipeline.DeterministicSelectorEngine.SelectionResult;

import tools.jackson.databind.JsonNode;

import lombok.extern.slf4j.Slf4j;

/**
 * 外部 ast-grep（Tree-sitter）CLI 探测、JSON 结果解析与元变量回退正则转换工具。
 */
@Slf4j
final class SelectorAstGrepSupport {

    private static final int MAX_AST_GREP_OUTPUT_BYTES = 8 * 1024 * 1024; // ast-grep 标准输出最大捕获字节数
    private static final int VERSION_PROBE_MAX_BYTES = 4_096; // 版本探测最大捕获字节数
    private static final Duration VERSION_PROBE_TIMEOUT = Duration.ofSeconds(3); // 版本探测超时
    private static final Duration AST_GREP_TIMEOUT = Duration.ofSeconds(15); // ast-grep 执行超时
    private static final Pattern AST_GREP_TOKEN =
        Pattern.compile("\\s*,\\s*\\$\\$\\$(?:[A-Z_][A-Z0-9_]*)?\\s*|\\s*\\$\\$\\$(?:[A-Z_][A-Z0-9_]*)?\\s*|"
            + "\\$\\$?[A-Z_][A-Z0-9_]*|\\s+"); // 元变量与空白词法切分模式

    private SelectorAstGrepSupport() {
    }

    /**
     * 优先探测 {@code ast-grep}，再校验 {@code sg --version} 输出含 {@code ast-grep}
     * （避免误撞 Linux shadow-utils 的 {@code /usr/bin/sg}），可用时直接执行 Tree-sitter 匹配。
     */
    static SelectionResult tryAstGrepCli(Path root, SelectorDefinition selector) {
        String binary = resolveAstGrepBinary(astGrepBinaryCandidates(HostOs.isWindows()),
            SelectorAstGrepSupport::probeVersion);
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

    static SelectionResult parseAstGrepJson(Path root, String stdout, SelectorDefinition selector) {
        JsonNode array = Jsons.readTree(stdout == null || stdout.isBlank() ? "[]" : stdout);
        if (array == null || !array.isArray()) {
            return null;
        }
        List<PathMatcher> includes = SelectorFileFilter.compileMatchers(selector.includeGlobs());
        List<PathMatcher> excludes = SelectorFileFilter.compileMatchers(selector.excludeGlobs());
        List<Candidate> out = new ArrayList<>();
        Set<String> matchedFiles = new LinkedHashSet<>();
        boolean truncated = false;
        for (JsonNode item : array) {
            String file = SelectorFileFilter.normalizeRelativePath(root, item.path("file").asString(""));
            if (file == null || !SelectorFileFilter.matchesFileFilters(file, includes, excludes, selector.language())) {
                continue;
            }
            if (out.size() >= selector.maxCandidates()) {
                truncated = true;
                break;
            }
            int start = item.path("range").path("start").path("line").asInt(0) + 1;
            int end = Math.max(start, item.path("range").path("end").path("line").asInt(start - 1) + 1);
            String text = SelectorFileFilter.clip(item.path("text").asString(""));
            String hash = Sha256.hex(file + ":" + start + ":" + end + ":" + text).substring(0, 12);
            matchedFiles.add(file);
            out.add(new Candidate("cand_" + hash, file, start, end, "", "ast_grep", text, hash));
        }
        out.sort(Comparator.comparing(Candidate::file).thenComparingInt(Candidate::startLine)
            .thenComparingInt(Candidate::endLine));
        return new SelectionResult(selector.name(), selector.version(), "ast_grep", "使用本机 ast-grep（Tree-sitter）引擎",
            matchedFiles.size(), List.copyOf(out), truncated);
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
            String stripped = matcher.group().strip();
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
}
