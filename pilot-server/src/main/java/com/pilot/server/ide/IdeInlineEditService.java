package com.pilot.server.ide;

import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.springframework.stereotype.Service;

import com.pilot.core.message.Message;
import com.pilot.core.model.ModelClient;
import com.pilot.core.model.ModelProfile;
import com.pilot.core.model.ModelResponse;
import com.pilot.core.model.diagnostics.ModelRequestScope;
import com.pilot.core.multi.UnifiedDiff;
import com.pilot.kit.util.Checks;

/**
 * IDE 行内自然语言代码改写服务（Cmd/Ctrl+K）：在禁用工具的只读作用域内请求模型生成替换片段，
 * 不落盘、不获取工作区写锁，完成 Markdown 围栏剥离、原始缩进保持与行级 Unified Diff 计算。
 */
@Service
public class IdeInlineEditService {
    static final int MAX_CONTEXT_CHARS = 3_000;
    static final String SCOPE_PURPOSE = "ide-inline-edit";
    static final String CACHE_GROUP_PREFIX = "ide:inline-edit:";

    private static final Pattern OPENING_FENCE = Pattern.compile("^(`{3,}|~{3,})[A-Za-z0-9_.+-]*\\s*$");
    private static final Pattern HUNK_HEADER = Pattern.compile("(?m)^@@ -(\\d+)(,\\d+)? \\+(\\d+)(,\\d+)? @@");

    private static final String SYSTEM_PROMPT = """
        You are Pilot's inline code editing engine.
        Rewrite ONLY the target selection (or insert code at the cursor when empty) per the user instruction.
        Rules:
        1. Output ONLY the replacement code text. Never wrap in markdown code fences (no ```).
        2. Never add explanations, commentary, or unchanged surrounding context.
        3. Preserve exact indentation style (spaces/tabs) and base indent level of the target selection.
        4. Keep edits minimal, safe, idiomatic, and consistent with surrounding code.
        """;

    private final ModelClient modelClient;

    public IdeInlineEditService(ModelClient modelClient) {
        this.modelClient = Objects.requireNonNull(modelClient, "modelClient must not be null");
    }

    /** 校验入参：拒绝空请求体与空白改写指令。 */
    public InlineEditRequest validate(InlineEditRequest request) {
        Checks.isNotNull(request, () -> new IllegalArgumentException("缺少行内改写请求参数"));
        Checks.isNotBlank(request.instruction(), () -> new IllegalArgumentException("请输入自然语言改写指令"));
        return request;
    }

    /** 非流式执行行内代码改写并返回替换文本与 Unified Diff。 */
    public InlineEditResponse edit(String sessionId, InlineEditRequest request) {
        return streamEdit(sessionId, request, null);
    }

    /** 流式执行行内代码改写：边接收模型增量边回调 {@code onDelta}，完成后返回完整改写结果与 Diff。 */
    public InlineEditResponse streamEdit(String sessionId, InlineEditRequest request, Consumer<String> onDelta) {
        InlineEditRequest valid = validate(request);
        long startNanos = System.nanoTime();
        String safePath = normalizePath(valid.path());
        String safeSessionId = sessionId == null ? "" : sessionId.strip();
        String selection = valid.selection() == null ? "" : valid.selection();
        int startLine = valid.startLine() == null || valid.startLine() < 1 ? 1 : valid.startLine();
        List<Message> messages = buildMessages(valid, safePath, startLine);

        InvocationOutcome outcome = ModelRequestScope.within(SCOPE_PURPOSE, CACHE_GROUP_PREFIX + safePath, true,
            safeSessionId, "", "", () -> invokeModel(messages, onDelta));

        String replacement = postProcessReplacement(outcome.rawText(), selection);
        String unifiedDiff = buildUnifiedDiff(safePath, selection, replacement, startLine);
        int[] counts = UnifiedDiff.countChanges(unifiedDiff);
        long latencyMs = Math.max(0L, (System.nanoTime() - startNanos) / 1_000_000L);
        return new InlineEditResponse(replacement, unifiedDiff, counts[0], counts[1], outcome.model(), latencyMs);
    }

    private InvocationOutcome invokeModel(List<Message> messages, Consumer<String> onDelta) {
        ModelClient active = modelClient.snapshot();
        StringBuilder streamed = new StringBuilder();
        ModelResponse response =
            onDelta == null ? active.chat(messages, List.of()) : active.chat(messages, List.of(), chunk -> {
                if (chunk != null && !chunk.isEmpty()) {
                    streamed.append(chunk);
                    onDelta.accept(chunk);
                }
            });
        String rawText = response != null && response.content() != null && !response.content().isEmpty()
            ? response.content() : streamed.toString();
        ModelProfile profile = active.profile();
        return new InvocationOutcome(rawText, profile == null || profile.model() == null ? "" : profile.model());
    }

    static List<Message> buildMessages(InlineEditRequest request, String safePath, int startLine) {
        String language =
            request.language() == null || request.language().isBlank() ? "plain text" : request.language().strip();
        String selection = request.selection() == null ? "" : request.selection();
        int endLine = resolveEndLine(startLine, request.endLine(), selection);
        String before = truncateBefore(request.beforeSelection());
        String after = truncateAfter(request.afterSelection());

        StringBuilder prompt = new StringBuilder();
        prompt.append("File: ").append(safePath).append("\nLanguage: ").append(language).append('\n');
        if (selection.isEmpty()) {
            prompt.append("Mode: insert at line ").append(startLine).append('\n');
        } else {
            prompt.append("Target lines: L").append(startLine).append("-L").append(endLine).append('\n');
        }
        prompt.append("\n<instruction>\n").append(request.instruction().strip()).append("\n</instruction>\n");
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
        return List.of(Message.system(SYSTEM_PROMPT), Message.user(prompt.toString()));
    }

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
        Matcher openMatcher = OPENING_FENCE.matcher(lines[first].strip());
        if (!openMatcher.matches()) {
            return text;
        }
        String fence = openMatcher.group(1);
        int last = lines.length - 1;
        while (last > first && lines[last].isBlank()) {
            last--;
        }
        int endExclusive = last > first && isClosingFence(lines[last].strip(), fence) ? last : last + 1;
        return String.join("\n", Arrays.asList(lines).subList(first + 1, endExclusive));
    }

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

    static String buildUnifiedDiff(String path, String selection, String replacement, int startLine) {
        String diff =
            UnifiedDiff.create(path, selection == null ? "" : selection, replacement == null ? "" : replacement);
        if (diff.isEmpty() || startLine <= 1) {
            return diff;
        }
        int offset = startLine - 1;
        return HUNK_HEADER.matcher(diff).replaceAll(match -> {
            int oldStart = Integer.parseInt(match.group(1)) + offset;
            int newStart = Integer.parseInt(match.group(3)) + offset;
            String oldCount = match.group(2) == null ? "" : match.group(2);
            String newCount = match.group(4) == null ? "" : match.group(4);
            return Matcher.quoteReplacement("@@ -" + oldStart + oldCount + " +" + newStart + newCount + " @@");
        });
    }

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

    private static String normalizePath(String path) {
        if (path == null || path.isBlank()) {
            return "untitled";
        }
        String clean = path.replace('\\', '/').strip().replaceAll("^(?:\\./|/)++", "");
        return clean.isEmpty() ? "untitled" : clean;
    }

    private static int resolveEndLine(int startLine, Integer endLine, String selection) {
        if (endLine != null && endLine >= startLine) {
            return endLine;
        }
        if (selection == null || selection.isEmpty()) {
            return startLine;
        }
        return startLine + (int)normalizeNewlines(selection).chars().filter(ch -> ch == '\n').count();
    }

    private record InvocationOutcome(String rawText, String model) {
    }

    public record InlineEditRequest(String path, String language, String instruction, String beforeSelection,
        String selection, String afterSelection, Integer startLine, Integer endLine) {
    }

    public record InlineEditResponse(String replacement, String unifiedDiff, int addedLines, int removedLines,
        String model, long latencyMs) {
    }
}
