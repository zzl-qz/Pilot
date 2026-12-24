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
import java.util.regex.Pattern;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import com.pilot.core.util.FileNames;
import com.pilot.core.util.Texts;
import com.pilot.core.workspace.PathValidator;
import com.pilot.kit.util.Checks;
import com.pilot.server.ide.StackTraceFrameParser.ParsedTrace;

/**
 * JetBrains 风格多语言异常堆栈分析与 AI 诊断上下文打包服务：
 * 委托 {@link StackTraceFrameParser} 与 {@link StackTracePathResolver} 解析调用帧并映射工作区路径，
 * 自身负责归纳异常摘要与主导语言、抽取核心前 3 个项目帧上下 20 行代码并拼装 {@code aiPrompt}。
 */
@Service
public class StackTraceAnalyzer {

    private static final int MAX_INPUT_CHARS = 512 * 1024; // 单次分析允许的最大堆栈字符数
    private static final int MAX_SNIPPETS = 3; // 最多抽取的核心项目源码片段数
    private static final int CONTEXT_RADIUS_LINES = 20; // 每个源码片段上下展开行数
    private static final int MAX_RAW_PROMPT_LINES = 80; // 提示词中保留的原始堆栈最大行数
    private static final int MAX_RAW_PROMPT_CHARS = 6_000; // 提示词中保留的原始堆栈最大字符数
    private static final Pattern ANSI_ESCAPE = Pattern.compile("\\u001B\\[[0-9;?]*[A-Za-z]"); // 终端 ANSI 颜色转义序列

    private final IdeIntelligenceService ideService; // 生产环境复用的 IDE 工作区文件缓存服务
    private final WorkspaceSymbolCache fallbackCache; // 无 Spring 注入时的独立符号缓存回退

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

    /** 解析堆栈文本，映射工作区项目帧，抽取前 3 个核心源码上下文并生成一键发送给 Pilot Agent 的诊断提示词 */
    public StackTraceAnalysis analyze(Path workspace, String rawText) {
        PathValidator validator = new PathValidator(workspace);
        Checks.isNotBlank(rawText, "堆栈文本 text 不能为空");

        // 1. 截断超长文本、剥离 ANSI 转义并拆分为行
        String bounded = rawText.length() > MAX_INPUT_CHARS ? rawText.substring(0, MAX_INPUT_CHARS) : rawText;
        String cleaned = ANSI_ESCAPE.matcher(bounded).replaceAll("");
        List<String> lines = SourceLexHelper.splitLines(cleaned);

        // 2. 构建工作区路径映射器并解析多语言堆栈帧与异常链
        List<String> workspaceFiles =
            ideService != null ? ideService.listWorkspaceFiles(validator) : fallbackCache.listWorkspaceFiles(validator);
        StackTracePathResolver resolver = new StackTracePathResolver(validator, workspaceFiles);
        ParsedTrace parsed = StackTraceFrameParser.parse(lines, resolver);

        // 3. 汇总异常摘要、主导语言、核心项目源码片段与 AI 诊断提示词
        List<String> causes = parsed.getCauses();
        List<StackFrame> frames = parsed.getFrames();
        String summary = resolveSummary(lines, causes, frames);
        String dominantLang = resolveDominantLanguage(frames, causes);
        int inProjectCount = (int)frames.stream().filter(StackFrame::inProject).count();
        List<CodeSnippet> snippets = extractCoreSnippets(validator, frames);
        String aiPrompt = buildAiPrompt(dominantLang, summary, causes, frames, snippets, lines);

        return new StackTraceAnalysis(dominantLang, summary, causes, frames, inProjectCount, snippets, aiPrompt);
    }

    /** 从能在当前项目里定位到的报错行里，挑出几段源码供排查。 */
    private static List<CodeSnippet> extractCoreSnippets(PathValidator validator, List<StackFrame> frames) {
        List<StackFrame> ordered = new ArrayList<>();
        // 先给根因所在的那一段留位置，有余量再补外层调用。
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
            // 递归调用和重复包装异常可能指向同一行，只截一次。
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

    /** 截取报错行上下的代码，带上原文件行号和出错位置标记。 */
    private static CodeSnippet readFrameSnippet(PathValidator validator, StackFrame frame) {
        Path file;
        try {
            // 堆栈是外部粘贴进来的文本，读取源码前要重新检查路径。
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
        // 日志可能来自旧版本，行号超出当前文件时最多取到末尾。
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

    /** 先列能直接定位的异常和源码，最后附上原始堆栈供核对。 */
    private static String buildAiPrompt(String language, String summary, List<String> causes, List<StackFrame> frames,
        List<CodeSnippet> snippets, List<String> rawLines) {
        StringBuilder prompt = new StringBuilder();
        prompt.append("请基于以下异常堆栈与项目源码上下文定位根因，并给出最小化修复方案：\n\n");
        prompt.append("## 异常摘要\n");
        prompt.append("- 语言/工具：").append(language).append('\n');
        prompt.append("- 错误头：").append(summary).append('\n');
        appendCausesSection(prompt, causes);
        appendProjectFramesSection(prompt, frames);
        appendSnippetsSection(prompt, snippets);
        prompt.append("\n## 原始堆栈节选\n```text\n").append(clipRawTrace(rawLines)).append("\n```\n");
        return prompt.toString();
    }

    /** 摘要已经说过单个异常，确实有多层原因时才另列一节。 */
    private static void appendCausesSection(StringBuilder prompt, List<String> causes) {
        if (causes.size() <= 1) return;
        prompt.append("- 异常链：\n");
        for (String cause : causes) {
            prompt.append("  - ").append(cause).append('\n');
        }
    }

    /** 只挑能在本项目里打开的调用位置，外部库的信息留在原始堆栈中。 */
    private static void appendProjectFramesSection(StringBuilder prompt, List<StackFrame> frames) {
        List<StackFrame> projectFrames = frames.stream().filter(StackFrame::inProject).toList();
        if (projectFrames.isEmpty()) return;
        prompt.append("\n## 项目源码调用帧（共 ").append(projectFrames.size()).append(" 处）\n");
        int shown = Math.min(projectFrames.size(), 10);
        for (int i = 0; i < shown; i++) {
            StackFrame frame = projectFrames.get(i);
            prompt.append(i + 1).append(". `").append(frame.path()).append(':').append(frame.line()).append('`');
            if (!frame.symbol().isEmpty()) prompt.append(" — `").append(frame.symbol()).append('`');
            if (frame.rootCause()) prompt.append("（根因段）");
            prompt.append('\n');
        }
    }

    /** 代码片段标出实际截取范围，方便拿着提示词回到文件里核对。 */
    private static void appendSnippetsSection(StringBuilder prompt, List<CodeSnippet> snippets) {
        if (snippets.isEmpty()) return;
        prompt.append("\n## 核心源码上下文（前 ").append(snippets.size()).append(" 个项目帧，上下各 20 行）\n");
        for (CodeSnippet snippet : snippets) {
            String fence = fenceLang(snippet.path());
            prompt.append("\n### `").append(snippet.path()).append(':').append(snippet.focusLine()).append("`（L")
                .append(snippet.startLine()).append("-L").append(snippet.endLine()).append("）\n");
            prompt.append("```").append(fence).append('\n').append(snippet.code()).append("\n```\n");
        }
    }

    /** 同时限制行数和字符数，避免单行超长日志占满提问内容。 */
    private static String clipRawTrace(List<String> lines) {
        StringBuilder out = new StringBuilder();
        int count = Math.min(lines.size(), MAX_RAW_PROMPT_LINES);
        for (int i = 0; i < count; i++) {
            String line = lines.get(i);
            // 装不下的一行整行省略，别把路径或错误消息截成一半。
            if (out.length() + line.length() + 1 > MAX_RAW_PROMPT_CHARS) {
                out.append("\n...（其余堆栈已截断）");
                break;
            }
            if (i > 0) {
                out.append('\n');
            }
            out.append(line);
        }
        // 如果是先到了行数上限，还能告诉用户总共有多少行。
        if (lines.size() > MAX_RAW_PROMPT_LINES && out.length() < MAX_RAW_PROMPT_CHARS) {
            out.append("\n...（共 ").append(lines.size()).append(" 行，仅保留前 ").append(MAX_RAW_PROMPT_LINES).append(" 行）");
        }
        return out.toString();
    }

    /** 不同语言放错误摘要的位置不同，不能一律取第一行。 */
    private static String resolveSummary(List<String> lines, List<String> causes, List<StackFrame> frames) {
        if (!causes.isEmpty()) {
            String last = causes.getLast();
            String first = causes.getFirst();
            // Java 常把真正的原因放在最后一段，Python 则把异常写在 Traceback 之后。
            if (!last.equals(first) && last.startsWith("Caused by:")) {
                return Texts.oneLine(first + " -> " + last, 240);
            }
            if (!last.equals(first) && first.startsWith("Traceback")) {
                return Texts.oneLine(last, 240);
            }
            return Texts.oneLine(first, 240);
        }
        // 没有认出异常头时，至少展示粘贴内容里第一条有字的行。
        for (String line : lines) {
            String trimmed = line.strip();
            if (!trimmed.isEmpty()) {
                return Texts.oneLine(trimmed, 240);
            }
        }
        return frames.isEmpty() ? "" : Texts.oneLine(frames.getFirst().raw(), 240);
    }

    /** 混合堆栈里尽量选项目本身使用的语言。 */
    private static String resolveDominantLanguage(List<StackFrame> frames, List<String> causes) {
        if (!frames.isEmpty()) {
            Map<String, Integer> counts = new LinkedHashMap<>();
            for (StackFrame frame : frames) {
                // 项目里的调用比依赖库的调用多算几票，避免长长的库堆栈盖过业务代码。
                counts.merge(frame.language(), frame.inProject() ? 3 : 1, Integer::sum);
            }
            return counts.entrySet().stream().max(Comparator.comparingInt(Map.Entry::getValue)).map(Map.Entry::getKey)
                .orElse("unknown");
        }
        // 一个可定位的位置也没有时，再从异常头找线索。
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

    private static String fenceLang(String path) {
        return MultiLanguageSymbolExtractor.languageForExtension(FileNames.extension(path));
    }
}
