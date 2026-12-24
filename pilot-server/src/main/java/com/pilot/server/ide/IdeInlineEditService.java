package com.pilot.server.ide;

import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import com.pilot.core.message.Message;
import com.pilot.core.model.ModelClient;
import com.pilot.core.model.ModelProfile;
import com.pilot.core.model.ModelResponse;
import com.pilot.core.model.diagnostics.ModelRequestScope;
import com.pilot.core.multi.UnifiedDiff;
import com.pilot.core.prompt.PromptLibrary;
import com.pilot.kit.util.Checks;

import lombok.Getter;

/**
 * IDE 行内自然语言代码改写服务（Cmd/Ctrl+K）：在禁用工具的只读作用域内请求模型生成替换片段，
 * 不落盘、不获取工作区写锁，完成 Markdown 围栏剥离、原始缩进保持与行级 Unified Diff 计算。
 */
@Service
public class IdeInlineEditService {

    static final int MAX_CONTEXT_CHARS = 3_000; // 前后文上下文各自最大字符预算
    static final String SCOPE_PURPOSE = "ide-inline-edit"; // 模型请求作用域用途标识
    static final String CACHE_GROUP_PREFIX = "ide:inline-edit:"; // 提示词缓存分组前缀

    private static final Pattern OPENING_FENCE = Pattern.compile("^(`{3,}|~{3,})[A-Za-z0-9_.+-]*\\s*$"); // 开头代码围栏
    private static final Pattern HUNK_HEADER = Pattern.compile("(?m)^@@ -(\\d+)(,\\d+)? \\+(\\d+)(,\\d+)? @@"); // Unified Diff 块头
    private static final Pattern LEADING_PATH_PREFIX = Pattern.compile("^(?:\\./|/)++"); // 路径前导斜杠与 ./

    private static final String INLINE_EDIT_PROMPT = "ide/inline-edit"; // 行内改写系统提示词模板名

    private final ModelClient modelClient; // 行内改写使用的模型客户端
    private final PromptLibrary prompts; // 提示词模板库

    @Autowired
    public IdeInlineEditService(ModelClient modelClient) {
        this(modelClient, PromptLibrary.standard());
    }

    IdeInlineEditService(ModelClient modelClient, PromptLibrary prompts) {
        this.modelClient = Checks.isNotNull(modelClient, "modelClient 不能为空");
        this.prompts = prompts == null ? PromptLibrary.standard() : prompts;
    }

    /** 校验入参：拒绝空请求体与空白改写指令 */
    public InlineEditRequest validate(InlineEditRequest request) {
        Checks.isNotNull(request, "缺少行内改写请求参数");
        Checks.isNotBlank(request.instruction(), "请输入自然语言改写指令");
        return request;
    }

    /** 非流式执行行内代码改写并返回替换文本与 Unified Diff */
    public InlineEditResponse edit(String sessionId, InlineEditRequest request) {
        return streamEdit(sessionId, request, null);
    }

    /** 流式执行行内代码改写：边接收模型增量边回调 onDelta，完成后返回完整改写结果与 Diff */
    public InlineEditResponse streamEdit(String sessionId, InlineEditRequest request, Consumer<String> onDelta) {
        // 1. 校验请求并组装禁用工具的提示词消息
        InlineEditRequest valid = validate(request);
        long startNanos = System.nanoTime();
        String safePath = normalizePath(valid.path());
        String safeSessionId = sessionId == null ? "" : sessionId.strip();
        String selection = valid.selection() == null ? "" : valid.selection();
        int startLine = valid.startLine() == null || valid.startLine() < 1 ? 1 : valid.startLine();
        List<Message> messages = buildMessages(valid, safePath, startLine, prompts);

        // 2. 在只读请求作用域内调用模型（支持增量流式回调）
        InvocationOutcome outcome = ModelRequestScope.within(SCOPE_PURPOSE, CACHE_GROUP_PREFIX + safePath, true,
            safeSessionId, "", "", () -> invokeModel(messages, onDelta));

        // 3. 后处理替换片段（去围栏、保缩进与换行风格）并生成偏移后的 Unified Diff
        String replacement = postProcessReplacement(outcome.getRawText(), selection);
        String unifiedDiff = buildUnifiedDiff(safePath, selection, replacement, startLine);
        int[] counts = UnifiedDiff.countChanges(unifiedDiff);
        long latencyMs = Math.max(0L, (System.nanoTime() - startNanos) / 1_000_000L);
        return new InlineEditResponse(replacement, unifiedDiff, counts[0], counts[1], outcome.getModel(), latencyMs);
    }

    /** 同一轮固定用一个模型，有没有预览回调只影响回复的接收方式。 */
    private InvocationOutcome invokeModel(List<Message> messages, Consumer<String> onDelta) {
        ModelClient active = modelClient.snapshot();
        StringBuilder streamed = new StringBuilder();
        ModelResponse response =
            onDelta == null ? active.chat(messages, List.of()) : active.chat(messages, List.of(), chunk -> {
                if (chunk != null && !chunk.isEmpty()) {
                    // 一边给编辑器看，一边留下完整副本，部分模型只会返回这些增量。
                    streamed.append(chunk);
                    onDelta.accept(chunk);
                }
            });
        // 最后有完整答案就直接用，不能再把前面的增量拼上去。
        String rawText = response != null && response.content() != null && !response.content().isEmpty()
            ? response.content() : streamed.toString();
        ModelProfile profile = active.profile();
        return new InvocationOutcome(rawText, profile == null || profile.model() == null ? "" : profile.model());
    }

    /** 把用户要改的选区和只供参考的前后文分开标明。 */
    static List<Message> buildMessages(InlineEditRequest request, String safePath, int startLine) {
        return buildMessages(request, safePath, startLine, PromptLibrary.standard());
    }

    static List<Message> buildMessages(InlineEditRequest request, String safePath, int startLine,
        PromptLibrary prompts) {
        PromptLibrary activePrompts = prompts == null ? PromptLibrary.standard() : prompts;
        String language =
            request.language() == null || request.language().isBlank() ? "plain text" : request.language().strip();
        String selection = request.selection() == null ? "" : request.selection();
        int endLine = resolveEndLine(startLine, request.endLine(), selection);
        String before = truncateBefore(request.beforeSelection());
        String after = truncateAfter(request.afterSelection());

        StringBuilder prompt = new StringBuilder();
        prompt.append("File: ").append(safePath).append("\nLanguage: ").append(language).append('\n');
        // 没选中文字代表在光标处插入，不能替换光标所在的整行。
        if (selection.isEmpty()) {
            prompt.append("Mode: insert at line ").append(startLine).append('\n');
        } else {
            prompt.append("Target lines: L").append(startLine).append("-L").append(endLine).append('\n');
        }
        prompt.append("\n<instruction>\n").append(request.instruction().strip()).append("\n</instruction>\n");
        // 按文件里的顺序摆放上下文，方便模型看清前后两段怎么接。
        if (!before.isEmpty()) {
            prompt.append("\n<before_context>\n").append(before).append("\n</before_context>\n");
        }
        if (selection.isEmpty()) {
            prompt.append("\n<selection />\n");
        } else {
            prompt.append("\n<selection>\n").append(selection).append("\n</selection>\n");
        }
        if (!after.isEmpty()) {
            prompt.append("\n<after_context>\n").append(after).append("\n</after_context>\n");
        }
        String systemPrompt = activePrompts.render(INLINE_EDIT_PROMPT, Map.of()).strip();
        return List.of(Message.system(systemPrompt), Message.user(prompt.toString()));
    }

    /** 选区前面的内容保留离光标最近的末尾，尽量从完整的一行开始。 */
    static String truncateBefore(String text) {
        if (text == null || text.isEmpty()) {
            return "";
        }
        if (text.length() <= MAX_CONTEXT_CHARS) {
            return text;
        }
        String tail = text.substring(text.length() - MAX_CONTEXT_CHARS);
        int nl = tail.indexOf('\n');
        if (nl >= 0 && nl < tail.length() - 1 && nl < MAX_CONTEXT_CHARS / 2) {
            return tail.substring(nl + 1);
        }
        return tail;
    }

    /** 选区后面则保留开头，能在换行处收尾就不留半行。 */
    static String truncateAfter(String text) {
        if (text == null || text.isEmpty()) {
            return "";
        }
        if (text.length() <= MAX_CONTEXT_CHARS) {
            return text;
        }
        String head = text.substring(0, MAX_CONTEXT_CHARS);
        int nl = head.lastIndexOf('\n');
        return nl > MAX_CONTEXT_CHARS / 2 ? head.substring(0, nl) : head;
    }

    /** 先统一换行符再处理缩进，原选区全用 CRLF 时最后换回去。 */
    static String postProcessReplacement(String rawOutput, String originalSelection) {
        String raw = rawOutput == null ? "" : rawOutput;
        String orig = originalSelection == null ? "" : originalSelection;
        boolean useCrlf = orig.contains("\r\n") && !orig.replace("\r\n", "").contains("\n");
        String normOrig = normalizeNewlines(orig);
        String unfenced = stripCodeFences(normalizeNewlines(raw));
        String aligned = alignTrailingNewline(unfenced, normOrig);
        String indented = preserveIndentation(aligned, normOrig);
        return useCrlf ? indented.replace("\n", "\r\n") : indented;
    }

    /** 模型有时会把替换文本包进代码块，只剥最外层的标记。 */
    static String stripCodeFences(String text) {
        if (text == null || text.isEmpty()) {
            return "";
        }
        String[] lines = text.split("\n", -1);
        int first = 0;
        while (first < lines.length && lines[first].isBlank()) {
            first++;
        }
        if (first >= lines.length) {
            return text;
        }
        // 看第一条非空行，不能因为正文中间出现代码块就把整段拆掉。
        Matcher openMatcher = OPENING_FENCE.matcher(lines[first].strip());
        if (!openMatcher.matches()) {
            return text;
        }
        String fence = openMatcher.group(1);
        int last = lines.length - 1;
        while (last > first && lines[last].isBlank()) {
            last--;
        }
        // 结尾没有对应围栏时，最后一行可能仍是代码，要留着。
        int endExclusive = last > first && isClosingFence(lines[last].strip(), fence) ? last : last + 1;
        return String.join("\n", Arrays.asList(lines).subList(first + 1, endExclusive));
    }

    /** 只给整体丢了缩进的答案补上选区的公共前缀，模型已经缩进过就不再叠加。 */
    static String preserveIndentation(String replacement, String selection) {
        if (replacement == null || replacement.isEmpty() || selection == null || selection.isEmpty()) {
            return replacement == null ? "" : replacement;
        }
        String baseIndent = commonLeadingWhitespace(selection);
        if (baseIndent.isEmpty() || !commonLeadingWhitespace(replacement).isEmpty()) {
            return replacement;
        }
        String[] lines = replacement.split("\n", -1);
        for (int i = 0; i < lines.length; i++) {
            lines[i] = lines[i].isBlank() ? "" : baseIndent + lines[i];
        }
        return String.join("\n", lines);
    }

    /** 比较的是两个片段，但差异里的行号要能直接跳回原文件。 */
    static String buildUnifiedDiff(String path, String selection, String replacement, int startLine) {
        String diff =
            UnifiedDiff.create(path, selection == null ? "" : selection, replacement == null ? "" : replacement);
        if (diff.isEmpty() || startLine <= 1) {
            return diff;
        }
        // 片段第一行对应原文件的 startLine，新旧起点一起平移，行数不变。
        int offset = startLine - 1;
        return HUNK_HEADER.matcher(diff).replaceAll(match -> {
            int oldStart = Integer.parseInt(match.group(1)) + offset;
            int newStart = Integer.parseInt(match.group(3)) + offset;
            String oldCount = match.group(2) == null ? "" : match.group(2);
            String newCount = match.group(4) == null ? "" : match.group(4);
            return Matcher.quoteReplacement("@@ -" + oldStart + oldCount + " +" + newStart + newCount + " @@");
        });
    }

    /** 选区包含的末尾换行决定替换后要不要换行，避免和下一行粘住或多出空行。 */
    private static String alignTrailingNewline(String output, String selection) {
        if (selection.isEmpty()) {
            return output;
        }
        if (!selection.endsWith("\n") && output.endsWith("\n")) {
            return output.substring(0, output.length() - 1);
        }
        if (selection.endsWith("\n") && !output.isEmpty() && !output.endsWith("\n")) {
            return output + "\n";
        }
        return output;
    }

    /** 从所有非空行里找完全相同的缩进，制表符和空格分别比较。 */
    private static String commonLeadingWhitespace(String text) {
        String common = null;
        for (String line : text.split("\n", -1)) {
            if (line.isBlank()) {
                continue;
            }
            String indent = leadingWhitespace(line);
            common = common == null ? indent : commonPrefix(common, indent);
            if (common.isEmpty()) {
                return "";
            }
        }
        return common == null ? "" : common;
    }

    private static String leadingWhitespace(String line) {
        int i = 0;
        while (i < line.length() && (line.charAt(i) == ' ' || line.charAt(i) == '\t')) {
            i++;
        }
        return line.substring(0, i);
    }

    private static String commonPrefix(String a, String b) {
        int limit = Math.min(a.length(), b.length());
        int i = 0;
        while (i < limit && a.charAt(i) == b.charAt(i)) {
            i++;
        }
        return a.substring(0, i);
    }

    private static boolean isClosingFence(String trimmedLine, String openFence) {
        return trimmedLine.length() >= openFence.length()
            && trimmedLine.equals(String.valueOf(openFence.charAt(0)).repeat(trimmedLine.length()));
    }

    private static String normalizeNewlines(String text) {
        return text.replace("\r\n", "\n").replace('\r', '\n');
    }

    /** 草稿可能还没文件名，给提示词和差异预览用同一个占位名。 */
    private static String normalizePath(String path) {
        if (path == null || path.isBlank()) {
            return "untitled";
        }
        String clean = LEADING_PATH_PREFIX.matcher(path.replace('\\', '/').strip()).replaceAll("");
        return clean.isEmpty() ? "untitled" : clean;
    }

    /** 请求没带有效结束行时，从选区实际跨过的行数推算。 */
    private static int resolveEndLine(int startLine, Integer endLine, String selection) {
        if (endLine != null && endLine >= startLine) {
            return endLine;
        }
        if (selection == null || selection.isEmpty()) {
            return startLine;
        }
        return startLine + (int)normalizeNewlines(selection).chars().filter(ch -> ch == '\n').count();
    }

    @Getter
    private static class InvocationOutcome {
        private final String rawText; // 模型返回的原始文本
        private final String model; // 实际执行请求的模型名

        InvocationOutcome(String rawText, String model) {
            this.rawText = rawText;
            this.model = model;
        }
    }

    public record InlineEditRequest(String path, String language, String instruction, String beforeSelection,
        String selection, String afterSelection, Integer startLine, Integer endLine) {
    }

    public record InlineEditResponse(String replacement, String unifiedDiff, int addedLines, int removedLines,
        String model, long latencyMs) {
    }
}
