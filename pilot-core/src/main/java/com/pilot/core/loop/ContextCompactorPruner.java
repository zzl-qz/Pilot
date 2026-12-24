package com.pilot.core.loop;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import com.pilot.core.message.Attachment;
import com.pilot.core.message.Message;
import com.pilot.core.message.ToolCall;
import com.pilot.core.message.ToolNames;
import com.pilot.core.tool.ToolResults;
import com.pilot.core.tool.runtime.ToolOutputArchiveReference;
import com.pilot.core.util.Texts;

/**
 * 上下文非模型收缩与分组工具：负责第一层工具输出占位符化与旧图降级、第二层超长输出首尾截断、
 * 第四层硬裁剪最旧消息组，以及原子消息组切分与已观察前缀边界计算
 */
final class ContextCompactorPruner {

    static final String PRUNED_PREFIX = "[旧工具输出已清理"; // 第一层占位符化统一前缀
    private static final int HARD_DROP_MIN_KEEP_GROUPS = 2; // 硬裁剪保底留存的最少消息组数
    private static final double PRUNE_KEEP_RATIO = 0.45; // 占位符化时保留近期工具输出的预算比例
    private static final int DROP_PIN_MAX_CHARS = 16_000; // 硬裁剪允许钉住的最大元数据字符数
    private static final int PRUNE_MIN_CHARS = 4_000; // 低于该长度的工具输出不值得替换成占位符
    private static final int UNARCHIVED_KEEP_MAX_CHARS = 32_000; // 未归档工具输出完整保留上限
    private static final String UNARCHIVED_TRUNCATED_NOTE = "[超大工具输出未能归档，已因上下文压力只保留头尾；需要原文请重新执行只读操作]";
    private static final int TRUNCATE_TRIGGER_CHARS = 8_192; // 首尾截断触发阈值
    private static final int TRUNCATE_HEAD_CHARS = 4_096; // 首尾截断保留头部字符数
    private static final int TRUNCATE_TAIL_CHARS = 1_024; // 首尾截断保留尾部字符数
    private static final String TRUNCATE_MARK = "…（中间已省略，需要时重新读取）…";

    private ContextCompactorPruner() {
    }

    /**
     * 第一层：把窗口外且早于 observedThroughIndex 的大块工具输出换成短占位符，保留工具目标与归档引用
     */
    static int pruneToolOutputs(List<Message> messages, int tokenBudget, int charBudget, int observedThroughIndex) {
        int keepChars = Math.max(1, (int)(Math.max(1, charBudget) * PRUNE_KEEP_RATIO));
        int keepTokens = Math.max(1, (int)(Math.max(1, tokenBudget) * PRUNE_KEEP_RATIO));
        Map<String, String> calls = callIndex(messages);
        Map<String, String> toolNames = callNameIndex(messages);
        int seenChars = 0;
        int seenTokens = 0;
        int pruned = 0;
        for (int i = messages.size() - 1; i >= 0; i--) {
            Message message = messages.get(i);
            if (!"tool".equals(message.role())) {
                continue;
            }
            int length = message.content().length();
            int tokens = ContextCompactor.estimateTokens(message.content());
            seenChars += length;
            seenTokens += tokens;
            // 只清理模型已经看过的旧观察，并保活 use_skill 指引与中小尺寸未归档输出
            if (i >= Math.min(observedThroughIndex, messages.size())
                || (seenChars <= keepChars && seenTokens <= keepTokens) || length < PRUNE_MIN_CHARS
                || message.content().startsWith(PRUNED_PREFIX) || keepUnarchived(message)
                || ToolNames.USE_SKILL.equals(toolNames.get(message.toolCallId()))) {
                continue;
            }
            String target = Texts.oneLine(calls.getOrDefault(message.toolCallId(), "工具"), 240);
            String toolName = toolNames.get(message.toolCallId());
            String hookTail = extractHookFeedback(message.content(), 1_200);
            String outcome = prunedOutcome(toolName, message.content());
            if (ToolNames.READ_FILE.equals(toolName)) {
                // read_file 清理后引导按行段局部重读，避免整段回灌触发连续清缓存死循环
                messages.set(i, Message.tool(message.toolCallId(), outcome + PRUNED_PREFIX + "：" + target + "，约 "
                    + length + " 字符；如需核对请用 read_file 指定 start_line 与较小 line_count 局部读取]"
                    + (hookTail.isEmpty() ? "" : "\n" + hookTail)));
            } else {
                String spilloverHandle = ToolOutputSpillover.extractHandle(message.content());
                messages.set(i, Message.tool(message.toolCallId(), outcome + PRUNED_PREFIX + "：" + target + "，约 "
                    + length + " 字符]" + (hookTail.isEmpty() ? "" : "\n" + hookTail)
                    + (spilloverHandle.isEmpty() ? "" : "\n" + spilloverHandle)
                    + archiveReference(message.content())));
            }
            pruned++;
        }
        return pruned;
    }

    /**
     * 保留尾部整批未观察的调用、结果和工具图片，而不只是最后一条消息
     */
    static int observedPrefix(List<Message> messages) {
        int end = messages.size();
        while (end > 1 && messages.get(end - 1).isToolImages()) {
            end--;
        }
        if (end <= 1 || !"tool".equals(messages.get(end - 1).role())) return end;
        while (end > 1 && "tool".equals(messages.get(end - 1).role())) {
            end--;
        }
        if (end > 1 && messages.get(end - 1).hasToolCalls()) end--;
        return end;
    }

    /**
     * 工具截图只保留最近 keep 条，更早且已观察的截图转为文字路径说明
     */
    static int dropStaleToolImages(List<Message> messages, int keep, int observedThrough) {
        int kept = 0;
        int dropped = 0;

        // 倒序数最近的工具截图：前 keep 条或模型还没看过的原样保留，更早的替换成路径提示省图像 token
        for (int i = messages.size() - 1; i >= 0; i--) {
            Message message = messages.get(i);
            if (!message.isToolImages() || message.attachments().isEmpty()) {
                continue;
            }
            if (++kept <= Math.max(0, keep) || i >= observedThrough) {
                continue;
            }
            String refs = message.attachments().stream().map(a -> a.name() + " (" + a.path() + ")")
                .collect(Collectors.joining(", "));
            messages.set(i, new Message("user", Message.TOOL_IMAGE_MARKER + " 较早的图片已省略（" + refs
                + "）；需要再查看请按路径用 read_file / read_attachment 读取或重新截图。"));
            dropped++;
        }
        return dropped;
    }

    /**
     * 用户附件图片仅内联保留最近 keepImages 张（且只降级已观察轮次），更早的转为路径引用
     */
    static int dropStaleUserImages(List<Message> messages, int keepImages, int observedThrough) {
        if (messages == null || messages.size() <= 1) {
            return 0;
        }
        int keepBudget = Math.max(0, keepImages);
        int kept = 0;
        int updated = 0;

        // 倒序扫描用户消息：未观察到的图计入配额但绝不动它，超配额的旧图只拆出图片附件、非图附件照常保留
        for (int i = messages.size() - 1; i >= 1; i--) {
            Message message = messages.get(i);
            if (message == null || message.isToolImages() || message.attachments().isEmpty()) {
                continue;
            }
            List<Attachment> images = message.attachments().stream().filter(Attachment::image).toList();
            if (images.isEmpty()) {
                continue;
            }
            if (i >= observedThrough) {
                kept += images.size();
                continue;
            }
            int allow = Math.max(0, keepBudget - kept);
            if (images.size() <= allow) {
                kept += images.size();
                continue;
            }

            // 同一条消息里有多张图时保留靠后的 allow 张，较早的图改成路径提示附在正文末尾（元数据块之前）
            int split = images.size() - allow;
            List<Attachment> omitted = images.subList(0, split);
            List<Attachment> retainedImages = images.subList(split, images.size());
            kept += retainedImages.size();
            List<Attachment> remaining =
                new ArrayList<>(message.attachments().stream().filter(a -> !a.image()).toList());
            remaining.addAll(retainedImages);
            String refs = omitted.stream().map(a -> a.name() + " (" + a.mimeType() + ", " + a.path() + ")")
                .collect(Collectors.joining(", "));
            String updatedContent = ContextPins.appendBodyNote(message.content(),
                "\n[较早的用户图片已转为路径引用，需要复看请用 read_attachment 读取：" + refs + "]");
            messages.set(i, new Message(message.role(), updatedContent, message.toolCalls(), message.toolCallId(),
                List.copyOf(remaining), List.of(), message.reasoningContent()));
            updated++;
        }
        return updated;
    }

    /**
     * 第二层：窗口内仍超过 8,192 字符的工具输出只保留头尾，并保留命令否决结论、钩子反馈与归档引用
     */
    static int truncateLongToolOutputs(List<Message> messages, int observedThroughIndex) {
        Map<String, String> toolNames = callNameIndex(messages);
        int changed = 0;

        // 只动模型已经看过的超长工具输出；已清理过、已压缩过、未归档小输出和 use_skill 指引全部跳过
        for (int i = 0; i < Math.min(messages.size(), observedThroughIndex); i++) {
            Message message = messages.get(i);
            if (!"tool".equals(message.role())) {
                continue;
            }
            String content = message.content();
            if (content.length() <= TRUNCATE_TRIGGER_CHARS || content.startsWith(PRUNED_PREFIX)
                || ToolOutputPresenter.isAlreadyCompacted(content) || keepUnarchived(message)
                || ToolNames.USE_SKILL.equals(toolNames.get(message.toolCallId()))) {
                continue;
            }

            // 先把末尾归档引用剥出来单独保留，再掐头去尾拼回钩子反馈、溢出句柄与归档引用
            boolean unarchivedTruncated = isUnarchivedToolOutput(message);
            String ref = ToolOutputArchiveReference.trailingReference(content);
            if (ref != null) content = content.substring(0, content.lastIndexOf(ref)).stripTrailing();
            if (content.length() <= TRUNCATE_TRIGGER_CHARS) continue;
            String head = prepareTruncatedHead(toolNames.get(message.toolCallId()), content);
            String tail = content.substring(content.length() - TRUNCATE_TAIL_CHARS);
            String hookTail = extractHookFeedback(content, 1_600);
            String spilloverHandle = ToolOutputSpillover.extractHandle(content);
            String trimmed = head + "\n" + TRUNCATE_MARK + "\n" + tail
                + (!hookTail.isEmpty() && !tail.contains(hookTail) ? "\n" + hookTail : "")
                + (!spilloverHandle.isEmpty() && !tail.contains(spilloverHandle) ? "\n" + spilloverHandle : "")
                + (ref == null ? "" : "\n" + ref) + (unarchivedTruncated ? "\n" + UNARCHIVED_TRUNCATED_NOTE : "");
            messages.set(i, Message.tool(message.toolCallId(), trimmed));
            changed++;
        }
        return changed;
    }

    // 截断工具输出头部时，若是命令工具顺手把“测试报告否决零退出码”的结论钉进命令头，防中间被砍后误判通过
    private static String prepareTruncatedHead(String toolName, String content) {
        String head = content.substring(0, TRUNCATE_HEAD_CHARS);
        if (!ContextPins.commandTool(toolName)) return head;
        head = ToolOutputPresenter.normalizeLineEndings(head);
        String header = ContextPins.commandHeader(head);
        return header.length() < head.length()
            ? commandHeaderWithVerdict(header, content) + head.substring(header.length()) : head;
    }

    /**
     * 第四层：双目标滞回硬裁剪，强制限制钉住元数据长度并整组丢弃最早的已观察消息
     */
    static int dropOldestGroups(List<Message> messages, int targetChars, int targetTokens, int observedThrough) {
        int charCap = Math.max(1, targetChars);
        int tokenCap = Math.max(1, targetTokens);
        if (observedThrough <= 1
            || (ContextCompactorArtifacts.totalChars(messages) <= charCap
                && ContextCompactor.estimateTokens(messages) <= tokenCap)) {
            return 0;
        }

        // 先记下还没处理过的消息有几条，后面删旧内容时不能碰到它们
        int pending = messages.size() - observedThrough;
        List<Message> snapshot = List.copyOf(messages);

        // 保留关键进展也要占空间，先估出这部分需要给文字和附件说明留多少位置
        String pinnedState =
            ContextPins.capture(snapshot, snapshot.size(), ContextCompactorArtifacts.sourceFingerprint(snapshot));
        int pinCap = Math.min(DROP_PIN_MAX_CHARS, Math.max(256, charCap / 3));
        if (charCap < 256) {
            pinCap = Math.max(0, charCap - 80);
        }
        pinnedState = ContextPins.limit(pinnedState, pinCap);
        if (pinnedState.length() >= charCap) {
            return 0;
        }
        int pinnedTokens = ContextCompactor.estimateTokens(pinnedState);
        int dropped = 0;
        boolean droppedUnarchived = false;
        LinkedHashMap<String, Attachment> pinnedAttachments = new LinkedHashMap<>();

        // 按消息组从最旧开始丢弃，直到整体回到字符与 token 目标以内
        int guard = messages.size() + 1;
        while ((ContextCompactorArtifacts.totalChars(messages) + pinnedState.length() + 80 > charCap
            || ContextCompactor.estimateTokens(messages) + pinnedTokens + 40 > tokenCap) && guard-- > 0) {
            List<int[]> groups = groups(messages);
            if (groups.size() <= HARD_DROP_MIN_KEEP_GROUPS) {
                break;
            }
            int end = groups.get(0)[1];
            if (end > messages.size() - pending) {
                break;
            }

            // 删掉前先把附件单独收好。工具输出如果还没存过，稍后要明确提醒模型
            if (messages.subList(1, end).stream().anyMatch(ContextCompactorPruner::isUnarchivedToolOutput)) {
                droppedUnarchived = true;
            }
            for (Attachment attachment : ContextCompactorArtifacts.attachments(messages, 1, end)) {
                pinnedAttachments.putIfAbsent(attachment.path(), attachment);
            }
            dropped += end - 1;
            messages.subList(1, end).clear();
        }
        if (dropped <= 0) return 0;

        // 按实际丢掉的范围重新提取进展，别把还在对话里的内容又重复写一遍
        int droppedEnd = Math.min(snapshot.size(), 1 + dropped);
        String droppedPins = ContextPins.capture(snapshot, droppedEnd,
            ContextCompactorArtifacts.sourceFingerprint(snapshot.subList(0, droppedEnd)));
        int effectivePinCap = Math.min(pinCap, Math.max(256, pinnedState.length()));
        droppedPins = ContextPins.limit(droppedPins, effectivePinCap);
        ContextCompactorArtifacts.PinnedAttachments pinned =
            ContextCompactorArtifacts.boundedAttachments(List.copyOf(pinnedAttachments.values()));
        String unarchivedNote = droppedUnarchived ? "（其中包含未归档的工具输出）" : "";
        messages.add(1, Message.user("[更早的 " + dropped + " 条消息已因上下文超限丢弃" + unarchivedNote + "] "
            + ContextCompactor.CONTINUATION_NOTICE + "。" + pinned.getOmittedNote() + droppedPins,
            pinned.getKept()));
        return dropped;
    }

    /**
     * 把消息切成原子组：assistant(tool_calls) 与其后的 tool 结果及紧随的工具图片为一组，index 0 的 system 不参与分组
     */
    static List<int[]> groups(List<Message> messages) {
        List<int[]> result = new ArrayList<>();
        int i = 1;
        while (i < messages.size()) {
            int start = i;
            i = advanceGroupEnd(messages, start);
            result.add(new int[] {start, i});
        }
        return result;
    }

    // 从 start 往后吃掉一整组：带 tool_calls 的助手消息必须把紧随的 tool 结果和工具图片一起绑成原子组
    private static int advanceGroupEnd(List<Message> messages, int start) {
        int i = start + 1;
        if (!messages.get(start).hasToolCalls()) return i;
        while (i < messages.size() && "tool".equals(messages.get(i).role())) {
            i++;
        }
        while (i < messages.size() && messages.get(i).isToolImages()) {
            i++;
        }
        return i;
    }

    /** callId → 工具名，用于判断 use_skill 等需保活的指令型工具输出 */
    static Map<String, String> callNameIndex(List<Message> messages) {
        Map<String, String> index = new HashMap<>();
        for (Message message : messages) {
            for (ToolCall call : message.toolCalls()) {
                index.put(call.callId(), call.name());
            }
        }
        return index;
    }

    /** callId → 「工具名 目标」，用于占位符里告知模型原始调用目标 */
    static Map<String, String> callIndex(List<Message> messages) {
        Map<String, String> index = new HashMap<>();
        for (Message message : messages) {
            for (ToolCall call : message.toolCalls()) {
                index.put(call.callId(), ToolCallPaths.describe(call));
            }
        }
        return index;
    }

    // 提取占位符前要保留的关键结果摘要：命令工具保留命令头+测试否决，普通工具出错/跳过保留首行
    private static String prunedOutcome(String toolName, String content) {
        String commandHeader = commandPrunedHeader(toolName, content);
        if (commandHeader != null) return commandHeader;
        if (ToolResults.isError(content) || ToolResults.isSkipped(content)) {
            return Texts.oneLine(content.lines().findFirst().orElse(""), 160) + "\n";
        }
        return "";
    }

    // 给被清理的命令工具输出拼上保留头部（命令、退出码、测试否决），头部太长则放弃保留
    private static String commandPrunedHeader(String toolName, String content) {
        if (!ContextPins.commandTool(toolName)) return null;
        String header = ContextPins.commandHeader(content);
        if (header.length() > ContextCompactorArtifacts.TOOL_SNIPPET_CHARS) return null;
        return commandHeaderWithVerdict(header, content) + "\n输出:\n";
    }

    // 若退出码为 0 但测试报告里报了失败，把测试否决标记追加到命令头，避免清理正文后丢掉失败事实
    private static String commandHeaderWithVerdict(String header, String content) {
        String veto = ContextPins.testVeto(header, content);
        if (veto.isEmpty() || header.endsWith(ContextPins.TEST_VETO_PREFIX + veto)) {
            return header;
        }
        return header + ContextPins.TEST_VETO_PREFIX + veto;
    }

    // 判断是否为未落盘归档的工具输出（一旦清掉就找不回原文）
    private static boolean isUnarchivedToolOutput(Message message) {
        return message != null && "tool".equals(message.role())
            && ToolOutputArchiveReference.isUnarchived(message.content());
    }

    // 中小体积的未归档输出尽量保活，避免模型丢失唯一一份不可复读的结果
    private static boolean keepUnarchived(Message message) {
        return isUnarchivedToolOutput(message) && message.content().length() <= UNARCHIVED_KEEP_MAX_CHARS;
    }

    // 提取末尾存档引用；没有存档引用时明确提醒模型别重放有副作用的操作
    private static String archiveReference(String text) {
        String ref = ToolOutputArchiveReference.trailingReference(text);
        return ref == null ? "（旧记录没有存档引用；不得重放有副作用的操作）" : "\n" + ref;
    }

    /** 截断或清理工具输出时保留尾部 [PostToolUse] / [PostToolUseFailure] 钩子反馈 */
    private static String extractHookFeedback(String content, int maxChars) {
        if (content == null || content.isEmpty()) {
            return "";
        }
        int idx = Math.max(content.lastIndexOf("\n[PostToolUse]"), content.lastIndexOf("\n[PostToolUseFailure]"));
        if (idx < 0 && (content.startsWith("[PostToolUse]") || content.startsWith("[PostToolUseFailure]"))) idx = 0;
        if (idx < 0) return "";
        String section = content.substring(idx).strip();
        return section.length() <= maxChars ? section : section.substring(0, maxChars) + "…";
    }
}
