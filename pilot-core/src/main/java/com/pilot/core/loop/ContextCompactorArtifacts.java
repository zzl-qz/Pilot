package com.pilot.core.loop;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import com.pilot.core.message.Attachment;
import com.pilot.core.message.Message;
import com.pilot.core.message.ToolCall;
import com.pilot.core.tool.Tool;
import com.pilot.core.tool.ToolResults;
import com.pilot.core.tool.runtime.ToolCallJournal;
import com.pilot.core.util.Sha256;
import com.pilot.core.util.Texts;

import lombok.Getter;
import lombok.extern.slf4j.Slf4j;

/**
 * 压缩交接确定性产物工具：负责对话摘录渲染、失败命令片段提取、读写文件清单继承、
 * 运行态状态快照拼接、用户技术线索保留、源消息指纹与用户附件有界钉住
 */
@Slf4j
final class ContextCompactorArtifacts {

    static final int SUMMARY_INPUT_CHARS = 60_000; // 短摘录输入字符上限
    static final int TOOL_SNIPPET_CHARS = 800; // 短摘录单条工具输出片段上限
    static final String READ_FILES_START = "<read_files>"; // 已读文件清单起始标签
    static final String READ_FILES_END = "</read_files>"; // 已读文件清单结束标签
    static final String MODIFIED_FILES_START = "<modified_files>"; // 已改文件清单起始标签
    static final String MODIFIED_FILES_END = "</modified_files>"; // 已改文件清单结束标签

    private static final int FAILED_TOOL_HIGHLIGHT_CHARS = 400; // 失败命令高亮错误行预算
    private static final int FAILED_TOOL_TAIL_CHARS = 400; // 失败命令尾部输出预算
    private static final int FILE_LIST_MAX_CHARS = 5_000; // 文件清单总字符预算
    private static final Pattern HANDOFF_TAG =
        Pattern.compile("<(/?(?:read_files|modified_files|state_snapshot|pilot_context_metadata))>");
    private static final Pattern USER_CLUE_TECHNICAL_PATTERN =
        Pattern.compile("`[^`\\n]{2,80}`|(?<![A-Za-z0-9_])/(?:api|v\\d+|admin|auth|graphql|rpc)/[A-Za-z0-9_./:-]+"
            + "|(?<![A-Za-z0-9_])[A-Za-z0-9_.-]+/[A-Za-z0-9_./-]+\\.[A-Za-z]{1,6}\\b"
            + "|\\b(?:ERR_[A-Z0-9_]+|E[A-Z]{2,}_?[A-Z0-9_]*|HTTP\\s*[45]\\d{2}|[45]\\d{2}\\s*(?:error|错误|报错)|[A-Z]{2,}_[A-Z0-9_]{2,})\\b");

    /** 折叠或硬裁剪后保留的用户原图附件及省略提示 */
    @Getter
    static class PinnedAttachments {
        private final List<Attachment> kept; // 保留内联的用户原图附件
        private final String omittedNote; // 更早用户原图转路径引用时的说明文本

        PinnedAttachments(List<Attachment> kept, String omittedNote) {
            this.kept = kept;
            this.omittedNote = omittedNote;
        }
    }

    private ContextCompactorArtifacts() {
    }

    /** 只有程序追加的文件清单和元数据可被后续压缩继承，工具报错和模型摘录里的同名标签须转义为纯文本 */
    static String escapeHandoffTags(String text) {
        return HANDOFF_TAG.matcher(text).replaceAll("&lt;$1&gt;");
    }

    // 转义并按摘要上限截断文本，防止单份摘要失控膨胀
    static String boundedSummary(String summary) {
        String text = escapeHandoffTags(summary);
        return text.length() <= ContextCompactorLocalSummary.MAX_SUMMARY_CHARS ? text
            : text.substring(0, ContextCompactorLocalSummary.MAX_SUMMARY_CHARS) + "\n…（摘要过长已截断）";
    }

    /** 从最新往最旧拼接紧凑摘录，超出预算就丢弃更早的部分并标记省略 */
    static String transcript(List<Message> messages, int from, int to) {
        // 倒序装入，预算吃满时保住最新上下文、只丢最老的记录
        List<String> parts = new ArrayList<>();
        int total = 0;
        for (int i = to - 1; i >= from; i--) {
            String part = render(messages.get(i));
            if (total + part.length() > SUMMARY_INPUT_CHARS) {
                parts.add("...(更早的记录已省略)");
                break;
            }
            parts.add(part);
            total += part.length();
        }

        // 再翻转回正常时间顺序拼成文本
        StringBuilder builder = new StringBuilder();
        for (int i = parts.size() - 1; i >= 0; i--) {
            builder.append(parts.get(i)).append('\n');
        }
        return builder.toString().strip();
    }

    // 把单条消息渲染成 "[角色] (调用工具: ...) 正文" 的紧凑摘要行
    static String render(Message message) {
        String content = message.content();
        if ("tool".equals(message.role()) && content.length() > TOOL_SNIPPET_CHARS) {
            content = renderToolSnippet(content);
        }
        if (!message.hasToolCalls()) return "[" + message.role() + "] " + content;
        List<String> calls = message.toolCalls().stream().map(call -> {
            String target = ToolCallPaths.describe(call).replace('\n', ' ').replace('\r', ' ');
            return target.length() > 240 ? target.substring(0, 240) + "…" : target;
        }).toList();
        return "[" + message.role() + "] (调用工具: " + String.join(", ", calls) + ") " + content;
    }

    /** 失败命令在短摘录里优先保留高亮报错行与尾部 400 字，防止硬截前 800 字切掉构建/测试真实报错 */
    static String renderToolSnippet(String content) {
        if (content == null || content.length() <= TOOL_SNIPPET_CHARS) {
            return content == null ? "" : content;
        }
        // 成功输出直接截前段即可，只有失败输出才需要精挑报错行和尾部
        if (!looksLikeFailedToolOutput(content)) {
            return content.substring(0, TOOL_SNIPPET_CHARS) + "…";
        }

        // 先抽报错高亮行和最后 400 字；抽不出高亮行就退化成头尾拼接
        String normalized = ToolOutputPresenter.normalizeLineEndings(content);
        String highlights = ToolOutputPresenter.extractHighlights(normalized, true, FAILED_TOOL_HIGHLIGHT_CHARS);
        int tailStart = Math.max(0, normalized.length() - FAILED_TOOL_TAIL_CHARS);
        String tail = normalized.substring(tailStart).stripLeading();
        if (highlights.isEmpty()) {
            int headBudget = Math.max(120, TOOL_SNIPPET_CHARS - FAILED_TOOL_TAIL_CHARS - 8);
            String head = normalized.substring(0, Math.min(headBudget, tailStart)).stripTrailing();
            return head + "\n…\n" + tail;
        }
        if (tail.contains(highlights)) {
            return tail;
        }
        return highlights + "\n…\n" + tail;
    }

    /** 文件清单由工具调用确定性提取并继承上一轮交接清单，不依赖模型记忆路径 */
    static String fileHistory(List<Message> messages, int from, int to, Function<String, Tool> toolLookup) {
        Set<String> read = new LinkedHashSet<>();
        Set<String> modified = new LinkedHashSet<>();
        collectTouchedFiles(messages, from, to, read, modified, null, toolLookup);
        read.removeAll(modified);
        if (read.isEmpty() && modified.isEmpty()) {
            return "";
        }
        int sectionMax = FILE_LIST_MAX_CHARS / 2;
        StringBuilder output = new StringBuilder("\n\n");
        appendPaths(output, READ_FILES_START, READ_FILES_END, read, sectionMax);
        appendPaths(output, MODIFIED_FILES_START, MODIFIED_FILES_END, modified, sectionMax);
        return output.toString().stripTrailing();
    }

    /** 确定性拼装并渲染 <state_snapshot>：合并实时运行时快照与消息元数据回退提取 */
    static String renderStateSnapshot(List<Message> messages, int from, int to, String pins,
        Function<String, Tool> toolLookup, Supplier<CompactionStateSnapshot> stateSnapshotSupplier) {
        // 先取实时运行态快照，再从被折叠消息与 pins 里拼出历史回退快照
        CompactionStateSnapshot runtime = safeRuntimeSnapshot(stateSnapshotSupplier);
        Set<String> historyModified = new LinkedHashSet<>();
        String[] inheritedPlanPath = {""};
        collectTouchedFiles(messages, from, to, new LinkedHashSet<>(), historyModified, inheritedPlanPath, toolLookup);
        CompactionStateSnapshot fallback = CompactionStateSnapshot.fromPinsJson(ContextPins.parsedMetadata(pins),
            historyModified, inheritedPlanPath[0]);

        // 把被折叠区间里最近的工具错误并进回退快照，合并后渲染为 XML 块
        List<String> foldedFailures = collectRecentToolFailures(messages, from, to);
        if (!foldedFailures.isEmpty()) {
            fallback = new CompactionStateSnapshot(fallback.objective(), fallback.planPath(), fallback.nonGoals(),
                fallback.modifiedFiles(), fallback.activeServices(), fallback.latestVerification(), foldedFailures);
        }
        String xml = runtime.merge(fallback).renderXml();
        return xml.isEmpty() ? "" : "\n\n" + xml;
    }

    /** 保留用户原话中涉及控件、命名、路径、接口或错误码的唯一线索，防止被摘要遗漏 */
    static String userClues(List<Message> messages, int from, int to, String summary) {
        StringBuilder output = new StringBuilder();
        int kept = 0;

        // 最多捞 6 条高价值用户原话；跳过交接消息、内部提示和摘要里已经写过的线索
        for (int index = from; index < to && index < messages.size() && kept < 6; index++) {
            Message message = messages.get(index);
            if (!"user".equals(message.role()) || message.content() == null) {
                continue;
            }
            String text = message.content().replaceAll("\\s+", " ").strip();
            if (text.isEmpty() || ContextPins.isHandoff(text) || Message.isInternalUserText(text)
                || !matchesUserClue(text)) {
                continue;
            }
            String clue = escapeHandoffTags(text.length() > 180 ? text.substring(0, 180) + "…" : text);
            if (summary.contains(clue)) {
                continue;
            }
            output.append("\n用户原话线索：").append(clue);
            kept++;
        }
        return output.toString();
    }

    /** 按落盘路径去重提取被折叠范围内的用户附件；工具截图属一次性观察，不随摘要无限累积 */
    static List<Attachment> attachments(List<Message> messages, int from, int to) {
        Map<String, Attachment> unique = new LinkedHashMap<>();
        for (int index = from; index < to; index++) {
            if (messages.get(index).isToolImages()) {
                continue;
            }
            for (Attachment attachment : messages.get(index).attachments()) {
                unique.putIfAbsent(attachment.path(), attachment);
            }
        }
        return List.copyOf(unique.values());
    }

    /** 最多永久钉住最近几张用户原图，更早原图在正文里保留文件名与路径引用 */
    static PinnedAttachments boundedAttachments(List<Attachment> all) {
        if (all.size() <= ContextCompactor.MAX_PINNED_USER_IMAGES) {
            return new PinnedAttachments(all, "");
        }
        int split = all.size() - ContextCompactor.MAX_PINNED_USER_IMAGES;
        List<Attachment> omitted = all.subList(0, split);
        List<Attachment> kept = List.copyOf(all.subList(split, all.size()));
        String names = omitted.stream().map(a -> a.name() + " (" + a.mimeType() + ", " + a.path() + ")")
            .collect(Collectors.joining(", "));
        return new PinnedAttachments(kept,
            "\n[更早的用户附件已转为路径引用，需要时可用 read_attachment（会话附件）或 read_file（工作区文件）查看：" + names + "]");
    }

    /** 计算消息列表内容指纹，用于在远端摘要返回后检测历史是否被并发改写 */
    static String sourceFingerprint(List<Message> messages) {
        // 把角色、正文、工具调用指纹、图片位置和附件路径依次喂进 SHA-256，中间塞 0 字节防拼接碰撞
        var digest = Sha256.newDigest();
        for (Message message : messages) {
            digest.update(message.role().getBytes(StandardCharsets.UTF_8));
            digest.update((byte)0);
            digest.update(message.content().getBytes(StandardCharsets.UTF_8));
            digest.update(String.valueOf(message.toolCallId()).getBytes(StandardCharsets.UTF_8));
            digest.update(message.imagePositions().toString().getBytes(StandardCharsets.UTF_8));
            digest.update((byte)0);
            for (ToolCall call : message.toolCalls()) {
                digest.update(call.callId().getBytes(StandardCharsets.UTF_8));
                digest.update(ToolCallJournal.fingerprint(call).getBytes(StandardCharsets.UTF_8));
            }
            for (Attachment attachment : message.attachments()) {
                digest.update(attachment.path().getBytes(StandardCharsets.UTF_8));
            }
        }
        return Sha256.finishHex(digest);
    }

    static int chars(List<Message> messages, int[] group) {
        return chars(messages, group[0], group[1]);
    }

    // 统计区间 [from, to) 内消息正文总字符数
    static int chars(List<Message> messages, int from, int to) {
        int total = 0;
        for (int i = from; i < to; i++) {
            total += messages.get(i).content().length();
        }
        return total;
    }

    static int tokens(List<Message> messages, int[] group) {
        return tokens(messages, group[0], group[1]);
    }

    // 统计区间 [from, to) 的估算 token 数
    static int tokens(List<Message> messages, int from, int to) {
        // 与超窗判断采用相同口径：补丁参数、思考内容和图像附件都可能远大于文本回执
        return ContextCompactor.estimateTokens(messages.subList(from, to));
    }

    // 统计整段消息列表正文总字符数
    static int totalChars(List<Message> messages) {
        int total = 0;
        for (Message message : messages) {
            total += message.content().length();
        }
        return total;
    }

    // 粗判工具输出是否像报错或非零退出码，决定要不要走高亮报错截取逻辑
    private static boolean looksLikeFailedToolOutput(String content) {
        if (ToolResults.isError(content) || content.contains("状态: FAILED") || content.contains("BUILD FAILURE")
            || content.contains("<<< FAILURE") || content.contains("<<< ERROR") || content.contains("AssertionError")
            || content.contains("AssertionFailedError") || content.contains("Tests failed")) {
            return true;
        }
        int exitIdx = content.indexOf("退出码:");
        if (exitIdx < 0) return false;
        String rest = content.substring(exitIdx + "退出码:".length()).stripLeading();
        return !rest.isEmpty() && !rest.startsWith("0\n") && !rest.startsWith("0\r") && !rest.equals("0")
            && !rest.startsWith("0 ");
    }

    // 从被折叠区间汇总已读与已改文件：同时继承旧交接清单和成功执行的工具调用
    private static void collectTouchedFiles(List<Message> messages, int from, int to, Set<String> read,
        Set<String> modified, String[] planPathHolder, Function<String, Tool> toolLookup) {
        // 先索引所有 tool 回执，方便下一步判断某次工具调用到底成没成功
        Map<String, String> results = new HashMap<>();
        for (int index = from; index < to; index++) {
            Message message = messages.get(index);
            if ("tool".equals(message.role())) results.put(message.toolCallId(), message.content());
        }

        // 再顺序扫一遍：遇到旧交接消息就继承历史清单，遇到工具调用就提取真实碰过的文件
        for (int index = from; index < to; index++) {
            Message message = messages.get(index);
            if ("user".equals(message.role()) && ContextPins.isHandoff(message.content())) {
                inheritedFiles(message.content(), read, modified);
                ContextPins.extractModifiedFiles(message.content(), modified);
                CompactionStateSnapshot.inheritFromHandoff(message.content(), modified, planPathHolder);
            }
            collectMessageToolPaths(message.toolCalls(), results, read, modified, toolLookup);
        }
    }

    // 过滤掉没结果、报错或被跳过的工具调用，只记录真正生效的文件读写
    private static void collectMessageToolPaths(List<ToolCall> calls, Map<String, String> results, Set<String> read,
        Set<String> modified, Function<String, Tool> toolLookup) {
        for (ToolCall call : calls) {
            String result = results.get(call.callId());
            if (result == null || result.isBlank() || ToolResults.isError(result) || ToolResults.isSkipped(result)) {
                continue;
            }
            ToolCallPaths.collectTouched(call, read, modified, toolLookup);
        }
    }

    /** 从被折叠历史中确定性提取最近 5 条去重工具错误摘要，避免压缩后重复走已知死路 */
    private static List<String> collectRecentToolFailures(List<Message> messages, int from, int to) {
        int start = Math.max(0, from);
        int end = Math.min(messages.size(), to);
        Map<String, String> toolByCallId = indexAssistantToolNames(messages, start, end);

        // 倒着扫最近 5 条工具报错，顺手剥掉已经占位符化截断的后缀提示
        Set<String> failures = new LinkedHashSet<>();
        for (int i = end - 1; i >= start && failures.size() < 5; i--) {
            Message msg = messages.get(i);
            if (!"tool".equals(msg.role()) || !ToolResults.isError(msg.content())) continue;
            String toolName = msg.toolCallId() == null ? "tool" : toolByCallId.getOrDefault(msg.toolCallId(), "tool");
            String rawContent = msg.content();
            int prunedAt = rawContent.indexOf(ContextCompactorPruner.PRUNED_PREFIX);
            String effective = prunedAt >= 0 ? rawContent.substring(0, prunedAt) : rawContent;
            String firstLine = Texts.oneLine(effective, 120);
            if (!firstLine.isBlank()) failures.add(toolName + ": " + firstLine);
        }
        return failures.isEmpty() ? List.of() : List.copyOf(failures);
    }

    // 建立 callId -> 工具名映射，方便给错误摘要标出是哪个工具挂的
    private static Map<String, String> indexAssistantToolNames(List<Message> messages, int start, int end) {
        Map<String, String> toolByCallId = new HashMap<>();
        for (int i = start; i < end; i++) {
            Message msg = messages.get(i);
            if (!"assistant".equals(msg.role()) || msg.toolCalls() == null) continue;
            indexToolCallNames(msg.toolCalls(), toolByCallId);
        }
        return toolByCallId;
    }

    // 收集单条助手消息里所有工具调用的 callId 与名称
    private static void indexToolCallNames(List<ToolCall> calls, Map<String, String> toolByCallId) {
        for (ToolCall call : calls) {
            if (call != null && call.callId() != null && call.name() != null) {
                toolByCallId.put(call.callId(), call.name());
            }
        }
    }

    // 安全调用外部快照供应器，采集异常时降级为空快照，绝不拖垮主压缩流程
    private static CompactionStateSnapshot safeRuntimeSnapshot(Supplier<CompactionStateSnapshot> stateSnapshotSupplier) {
        try {
            CompactionStateSnapshot snapshot = stateSnapshotSupplier.get();
            return snapshot == null ? CompactionStateSnapshot.empty() : snapshot;
        } catch (RuntimeException failure) {
            log.debug("采集压缩运行态快照失败，回退历史元数据提取", failure);
            return CompactionStateSnapshot.empty();
        }
    }

    // 判断用户原话是否含界面控件、命名或路径/错误码等容易被摘要抹掉的硬线索
    private static boolean matchesUserClue(String text) {
        return text.contains("点击") || text.contains("控件") || text.contains("命名") || text.contains("名字")
            || USER_CLUE_TECHNICAL_PATTERN.matcher(text).find();
    }

    // 解析旧交接文本里的 <read_files> 与 <modified_files> 段落，把合法路径续传下来
    private static void inheritedFiles(String summary, Set<String> read, Set<String> modified) {
        // 用 active 指向当前正在读的集合，遇到闭合标签就置空，防止标签外的杂文混进来
        Set<String> active = null;
        for (String line : summary.lines().toList()) {
            String value = line.strip();
            if (READ_FILES_START.equals(value)) {
                active = read;
            } else if (MODIFIED_FILES_START.equals(value)) {
                active = modified;
            } else if (READ_FILES_END.equals(value) || MODIFIED_FILES_END.equals(value)) {
                active = null;
            } else if (active != null && ToolCallPaths.validTrackedPath(value)) {
                active.add(value);
            }
        }
    }

    // 在预算内输出一组文件路径标签块，装不下的统计省略条数挂在结尾
    private static void appendPaths(StringBuilder output, String start, String end, Set<String> paths, int maxChars) {
        if (paths.isEmpty()) {
            return;
        }
        int sectionStart = output.length();
        output.append(start).append('\n');

        // 逐条追加并预留闭合标签长度，超预算的只计数不写入
        int omitted = 0;
        for (String path : paths) {
            if (output.length() - sectionStart + path.length() + end.length() + 2 > maxChars) {
                omitted++;
                continue;
            }
            output.append(path).append('\n');
        }
        output.append(end);
        if (omitted > 0) {
            output.append("\n[还有 ").append(omitted).append(" 条文件路径因长度限制省略]");
        }
        output.append('\n');
    }
}
