package com.pilot.server.memory;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;

import org.springframework.stereotype.Service;

import com.pilot.core.message.Message;
import com.pilot.core.message.ToolCall;
import com.pilot.core.message.ToolNames;
import com.pilot.core.util.FileTrees;
import com.pilot.core.util.SecretScrubber;
import com.pilot.core.util.Sha256;
import com.pilot.kit.util.Checks;

import lombok.Getter;
import lombok.extern.slf4j.Slf4j;

/**
 * 重复流程自动沉淀器：统计跨会话反复出现的工具+命令工作流模式，达到阈值后自动生成或增量更新
 * {@code <workspace>/.pilot/skills/<slug>/SKILL.md}，并严格保留用户手写技能不被覆盖。
 */
@Service
@Slf4j
public class WorkflowSkillSynthesizer {

    static final int DEFAULT_REPEAT_THRESHOLD = 2; // 默认触发自动沉淀的跨会话重复次数阈值

    private static final String AUTO_MARKER_PREFIX = "<!-- pilot-auto-skill: "; // 自动沉淀技能标识前缀
    private static final int MAX_SLUG_LENGTH = 64; // 技能目录名 slug 最大字符数
    private static final int MAX_RENDERED_PITFALLS = 8; // 技能文档最多展示的历史踩坑条数
    private static final int MAX_WORKFLOW_STEPS = 8; // 流程骨架保留的最大步骤数
    private static final int MAX_COMMAND_LENGTH = 100; // 命令样例最大字符数
    private static final Set<String> YAML_KEYWORDS = Set.of("true", "false", "null", "yes", "no", "on", "off");

    private static final Pattern WHITESPACE = Pattern.compile("\\s+"); // 空白切分与压缩
    private static final Pattern LINE_BREAKS = Pattern.compile("[\\r\\n]+"); // 换行压平正则
    private static final Pattern NON_ASCII_ALNUM = Pattern.compile("[^a-z0-9]+"); // slug 非法字符清洗
    private static final Pattern EDGE_DASHES = Pattern.compile("^-+|-+$"); // slug 首尾连字符清理
    private static final Pattern TRAILING_DASHES = Pattern.compile("-+$"); // slug 尾随连字符清理

    @Getter
    private static class ExtractedWorkflow {
        private final String fingerprint; // 工具骨架与主命令哈希指纹
        private final String slug; // 自动技能目录名
        private final String title; // 自动技能标题
        private final List<String> toolSequence; // 合并连续调用后的工具骨架
        private final List<String> commands; // 脱敏归一化后的命令样例

        ExtractedWorkflow(String fingerprint, String slug, String title, List<String> toolSequence,
            List<String> commands) {
            this.fingerprint = fingerprint;
            this.slug = slug;
            this.title = title;
            this.toolSequence = toolSequence;
            this.commands = commands;
        }
    }

    private final MemoryIndexStore indexStore; // 工作流模式持久化仓库

    public WorkflowSkillSynthesizer(MemoryIndexStore indexStore) {
        this.indexStore = Checks.isNotNull(indexStore, "MemoryIndexStore 不能为空");
    }

    public Optional<Path> observeAndSynthesize(Path workspace, String sessionId, String goal,
        List<Message> conversation, List<String> pitfalls) {
        return observeAndSynthesize(workspace, sessionId, goal, conversation, pitfalls, DEFAULT_REPEAT_THRESHOLD);
    }

    /** 观察本轮会话流程并在跨会话重复次数达标时生成或增量更新自动技能文件。 */
    public Optional<Path> observeAndSynthesize(Path workspace, String sessionId, String goal,
        List<Message> conversation, List<String> pitfalls, int threshold) {
        if (workspace == null || !Files.isDirectory(workspace) || conversation == null || conversation.isEmpty()) {
            return Optional.empty();
        }
        ExtractedWorkflow extracted = extractWorkflow(conversation);
        if (extracted == null) {
            return Optional.empty();
        }
        // 会话目标和报错里可能带凭据，记为样本之前先遮掉。
        String safeGoal = SecretScrubber.scrub(goal);
        List<String> safePitfalls = scrubList(pitfalls);
        MemoryIndexStore.WorkflowPattern pattern = indexStore.upsertWorkflow(workspace,
            new MemoryIndexStore.WorkflowObservation(extracted.getFingerprint(), extracted.getSlug(),
                extracted.getTitle(), extracted.getToolSequence(), extracted.getCommands(), safeGoal, sessionId,
                safePitfalls));
        // 要看不同会话有多少次用到这个流程，同一次任务重试不算重复需求。
        if (pattern.sessionIds().size() < Math.max(DEFAULT_REPEAT_THRESHOLD, threshold)) {
            return Optional.empty();
        }
        return writeOrUpdateAutoSkill(workspace, pattern);
    }

    /** 把重复出现的做法写成项目技能，不覆盖用户自己维护的同名文件。 */
    private Optional<Path> writeOrUpdateAutoSkill(Path workspace, MemoryIndexStore.WorkflowPattern pattern) {
        Path skillDir = workspace.resolve(".pilot").resolve("skills").resolve(pattern.slug());
        Path skillFile = skillDir.resolve("SKILL.md");
        String marker = AUTO_MARKER_PREFIX + pattern.fingerprint() + " -->";
        try {
            // 目录和技能文件都要看，任意一处是链接都可能把内容写到别处。
            if (Files.isSymbolicLink(skillDir) || Files.isSymbolicLink(skillFile)) {
                log.warn("跳过写入符号链接技能路径: {}", skillFile);
                return Optional.empty();
            }
            if (!canOverwriteSkillFile(skillFile)) return Optional.empty();
            FileTrees.writeAtomic(skillFile, renderSkillMarkdown(pattern, marker));
            // 文件写成功后再记路径，后续才能从记录里找到它。
            indexStore.markWorkflowSkill(pattern, workspace.relativize(skillFile).toString().replace('\\', '/'));
            log.info("已根据跨会话重复流程（{} 次）自动沉淀/更新技能：{}", pattern.sessionIds().size(), skillFile);
            return Optional.of(skillFile);
        } catch (IOException e) {
            log.warn("自动写入重复流程技能 {} 失败: {}", skillFile, e.getMessage());
            return Optional.empty();
        }
    }

    private static boolean canOverwriteSkillFile(Path skillFile) throws IOException {
        if (!Files.isRegularFile(skillFile)) return true;
        // 绝不覆盖用户手工编写的同名 SKILL.md
        return Files.readString(skillFile, StandardCharsets.UTF_8).contains(AUTO_MARKER_PREFIX);
    }

    /** 用真实做过的任务说明何时用这份技能，再列出步骤、命令和容易出错的地方。 */
    static String renderSkillMarkdown(MemoryIndexStore.WorkflowPattern pattern, String marker) {
        String cmdSummary = pattern.sampleCommands().isEmpty() ? String.join(" -> ", pattern.toolSequence())
            : String.join(" / ", pattern.sampleCommands().stream().limit(2).map(SecretScrubber::scrub).toList());
        String description = SecretScrubber
            .scrub("复现并执行本仓库高频研发流程（" + sanitizeOneLine(cmdSummary, 80) + "）；当任务涉及同类开发、构建或回归验证时启用。");
        String title = SecretScrubber.scrub(sanitizeOneLine(pattern.title(), 140));
        StringBuilder body = new StringBuilder();
        body.append("---\n");
        body.append("name: ").append(yamlScalar(pattern.slug())).append('\n');
        body.append("description: ").append(yamlScalar(description)).append('\n');
        body.append("---\n\n");
        // 留下自动生成的标记，下次更新前能和用户手写的技能区分开。
        body.append(marker).append('\n');
        body.append("# ").append(title).append("\n\n");
        body.append("> 该技能由 Pilot 持久记忆层根据 ").append(pattern.sessionIds().size()).append(" 次跨会话重复执行自动沉淀并持续更新。\n\n");
        body.append("## 适用场景\n");
        for (String sampleGoal : pattern.sampleGoals()) {
            body.append("- ").append(sanitizeOneLine(SecretScrubber.scrub(sampleGoal), 160)).append('\n');
        }
        body.append("\n## 标准执行步骤\n");
        for (int i = 0; i < pattern.toolSequence().size(); i++) {
            body.append(i + 1).append(". 调用 `").append(pattern.toolSequence().get(i)).append("` 完成对应阶段操作。\n");
        }
        // 例子和踩坑记录放在步骤后面，方便执行时对照。
        appendVerifiedCommands(body, pattern.sampleCommands());
        appendHistoricalPitfalls(body, pattern.pitfalls());
        return body.toString();
    }

    /** 命令会写入后续任务能读到的技能文件，先遮掉密钥再限制长度。 */
    private static void appendVerifiedCommands(StringBuilder body, List<String> commands) {
        if (commands.isEmpty()) return;
        body.append("\n## 已验证常用命令\n");
        for (String cmd : commands) {
            body.append("- `").append(sanitizeOneLine(SecretScrubber.scrub(cmd), 140)).append("`\n");
        }
    }

    private static void appendHistoricalPitfalls(StringBuilder body, List<String> pitfalls) {
        if (pitfalls.isEmpty()) return;
        body.append("\n## 历史踩坑与避坑要点\n");
        for (String pitfall : pitfalls.stream().limit(MAX_RENDERED_PITFALLS).toList()) {
            body.append("- ").append(sanitizeOneLine(SecretScrubber.scrub(pitfall), 180)).append('\n');
        }
    }

    /** 从实际工具调用中提取步骤，用步骤顺序和首个命令认出同类流程。 */
    private static ExtractedWorkflow extractWorkflow(List<Message> conversation) {
        WorkflowAccumulator draft = new WorkflowAccumulator();
        for (Message msg : conversation) {
            if (!"assistant".equals(msg.role()) || msg.toolCalls() == null) continue;
            for (ToolCall call : msg.toolCalls()) {
                draft.record(call);
            }
        }
        // 过滤掉只有零散查询或步骤太少的会话。
        if (!draft.substantive || draft.steps.size() < 3) return null;
        List<String> boundedSteps = draft.steps.size() > MAX_WORKFLOW_STEPS
            ? List.copyOf(draft.steps.subList(0, MAX_WORKFLOW_STEPS)) : List.copyOf(draft.steps);
        List<String> cmdList = List.copyOf(draft.commands);
        // 只取命令的第一个词，路径或参数不同也可以认成同一种做法。
        String primaryVerb = cmdList.isEmpty() ? boundedSteps.getFirst() : WHITESPACE.split(cmdList.getFirst())[0];
        String signatureSource = String.join(">", boundedSteps) + "|" + primaryVerb.toLowerCase(Locale.ROOT);
        String fp = Sha256.hex(signatureSource).substring(0, 12);
        String slug = buildSlug(primaryVerb, fp);
        String title = "自动沉淀工作流："
            + (cmdList.isEmpty() ? String.join(" → ", boundedSteps) : SecretScrubber.scrub(cmdList.getFirst()));
        return new ExtractedWorkflow(fp, slug, title, boundedSteps, cmdList);
    }

    private static class WorkflowAccumulator {
        private final List<String> steps = new ArrayList<>(); // 合并连续调用后的工具骨架
        private final LinkedHashSet<String> commands = new LinkedHashSet<>(); // 脱敏归一化后的命令样例
        private boolean substantive; // 是否包含写文件或命令执行等实质操作
        private String lastTool = ""; // 上一次记录的工具名

        void record(ToolCall call) {
            String tool = call.name();
            if (ToolNames.FILE_EDITS.contains(tool) || ToolNames.RUN_COMMAND.equals(tool)) substantive = true;
            recordCommand(call, tool);
            // 合并连续重复工具调用，抽取高层流程骨架
            if (tool.equals(lastTool)) return;
            steps.add(tool);
            lastTool = tool;
        }

        private void recordCommand(ToolCall call, String tool) {
            if (!ToolNames.RUN_COMMAND.equals(tool) || call.args() == null) return;
            Object cmd = call.args().get("command");
            if (cmd == null || cmd.toString().isBlank()) return;
            commands.add(normalizeCommand(SecretScrubber.scrub(cmd.toString())));
        }
    }

    /** 把命令名改成能用作技能目录名的短名，末尾加一段指纹区分同名流程。 */
    static String buildSlug(String primaryVerb, String fingerprint) {
        String prefix = "auto-";
        String suffix = "-" + fingerprint.substring(0, 6);
        // 先给前后缀留位置，截断时只缩短中间的命令名。
        int maxVerbLen = MAX_SLUG_LENGTH - prefix.length() - suffix.length();
        String scrubbedVerb = SecretScrubber.scrub(primaryVerb == null ? "" : primaryVerb);
        String cleanVerb = EDGE_DASHES
            .matcher(NON_ASCII_ALNUM.matcher(scrubbedVerb.toLowerCase(Locale.ROOT)).replaceAll("-")).replaceAll("");
        if (cleanVerb.length() > maxVerbLen) {
            cleanVerb = TRAILING_DASHES.matcher(cleanVerb.substring(0, maxVerbLen)).replaceAll("");
        }
        // 例如全中文的命令名清理后可能一个字符都不剩。
        if (cleanVerb.isEmpty()) {
            cleanVerb = "workflow";
        }
        String slug = prefix + cleanVerb + suffix;
        return slug.length() <= MAX_SLUG_LENGTH ? slug
            : TRAILING_DASHES.matcher(slug.substring(0, MAX_SLUG_LENGTH)).replaceAll("");
    }

    /** 描述可能包含冒号、引号或换行，必要时按 YAML 字符串的写法转义。 */
    static String yamlScalar(String value) {
        String text = value == null ? "" : value;
        if (isSafePlainYamlScalar(text)) {
            return text;
        }
        StringBuilder out = new StringBuilder(text.length() + 4);
        out.append('"');
        for (int i = 0; i < text.length(); i++) {
            appendYamlChar(out, text.charAt(i));
        }
        out.append('"');
        return out.toString();
    }

    /** 把特殊字符写成转义形式，别让它们把技能头部拆成多行。 */
    private static void appendYamlChar(StringBuilder out, char ch) {
        switch (ch) {
            case '\\' -> out.append("\\\\");
            case '"' -> out.append("\\\"");
            case '\n' -> out.append("\\n");
            case '\r' -> out.append("\\r");
            case '\t' -> out.append("\\t");
            default -> {
                // 除了常见换行符，还要处理 Unicode 里的换行和分段符。
                if (ch < 0x20 || ch == 0x7f || ch == '\u0085' || ch == '\u2028' || ch == '\u2029') {
                    out.append(String.format(Locale.ROOT, "\\u%04x", (int)ch));
                } else {
                    out.append(ch);
                }
            }
        }
    }

    /** 只让不会改变含义的简单单词省略引号。 */
    private static boolean isSafePlainYamlScalar(String text) {
        // 像 true 这样的词不加引号会被读成布尔值。
        if (text.isEmpty() || YAML_KEYWORDS.contains(text.toLowerCase(Locale.ROOT))) {
            return false;
        }
        char first = text.charAt(0);
        if (!((first >= 'a' && first <= 'z') || (first >= 'A' && first <= 'Z'))) {
            return false;
        }
        // 含空格或特殊符号时交给带引号的写法处理。
        for (int i = 1; i < text.length(); i++) {
            char ch = text.charAt(i);
            boolean allowed = (ch >= 'a' && ch <= 'z') || (ch >= 'A' && ch <= 'Z') || (ch >= '0' && ch <= '9')
                || ch == '-' || ch == '_';
            if (!allowed) {
                return false;
            }
        }
        return true;
    }

    /** 跳过空样本，其他内容逐条遮掉凭据再用于技能示例。 */
    private static List<String> scrubList(List<String> items) {
        if (items == null || items.isEmpty()) {
            return List.of();
        }
        List<String> out = new ArrayList<>(items.size());
        for (String item : items) {
            if (item != null && !item.isBlank()) {
                out.add(SecretScrubber.scrub(item));
            }
        }
        return List.copyOf(out);
    }

    private static String normalizeCommand(String raw) {
        String clean = WHITESPACE.matcher(raw.strip()).replaceAll(" ");
        return clean.length() <= MAX_COMMAND_LENGTH ? clean : clean.substring(0, MAX_COMMAND_LENGTH);
    }

    private static String sanitizeOneLine(String text, int max) {
        String clean = text == null ? "" : LINE_BREAKS.matcher(text).replaceAll(" ").strip();
        return clean.length() <= max ? clean : clean.substring(0, max) + "…";
    }
}
