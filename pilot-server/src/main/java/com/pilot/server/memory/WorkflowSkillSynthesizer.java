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
        String safeGoal = SecretScrubber.scrub(goal);
        List<String> safePitfalls = scrubList(pitfalls);
        MemoryIndexStore.WorkflowPattern pattern = indexStore.upsertWorkflow(workspace,
            new MemoryIndexStore.WorkflowObservation(extracted.getFingerprint(), extracted.getSlug(),
                extracted.getTitle(), extracted.getToolSequence(), extracted.getCommands(), safeGoal, sessionId,
                safePitfalls));
        if (pattern.sessionIds().size() < Math.max(DEFAULT_REPEAT_THRESHOLD, threshold)) {
            return Optional.empty();
        }
        return writeOrUpdateAutoSkill(workspace, pattern);
    }

    private Optional<Path> writeOrUpdateAutoSkill(Path workspace, MemoryIndexStore.WorkflowPattern pattern) {
        Path skillDir = workspace.resolve(".pilot").resolve("skills").resolve(pattern.slug());
        Path skillFile = skillDir.resolve("SKILL.md");
        String marker = AUTO_MARKER_PREFIX + pattern.fingerprint() + " -->";
        try {
            if (Files.isSymbolicLink(skillDir) || Files.isSymbolicLink(skillFile)) {
                log.warn("跳过写入符号链接技能路径: {}", skillFile);
                return Optional.empty();
            }
            if (!canOverwriteSkillFile(skillFile)) return Optional.empty();
            FileTrees.writeAtomic(skillFile, renderSkillMarkdown(pattern, marker));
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
        appendVerifiedCommands(body, pattern.sampleCommands());
        appendHistoricalPitfalls(body, pattern.pitfalls());
        return body.toString();
    }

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

    private static ExtractedWorkflow extractWorkflow(List<Message> conversation) {
        WorkflowAccumulator draft = new WorkflowAccumulator();
        for (Message msg : conversation) {
            if (!"assistant".equals(msg.role()) || msg.toolCalls() == null) continue;
            for (ToolCall call : msg.toolCalls()) {
                draft.record(call);
            }
        }
        if (!draft.substantive || draft.steps.size() < 3) return null;
        List<String> boundedSteps = draft.steps.size() > MAX_WORKFLOW_STEPS
            ? List.copyOf(draft.steps.subList(0, MAX_WORKFLOW_STEPS)) : List.copyOf(draft.steps);
        List<String> cmdList = List.copyOf(draft.commands);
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

    static String buildSlug(String primaryVerb, String fingerprint) {
        String prefix = "auto-";
        String suffix = "-" + fingerprint.substring(0, 6);
        int maxVerbLen = MAX_SLUG_LENGTH - prefix.length() - suffix.length();
        String scrubbedVerb = SecretScrubber.scrub(primaryVerb == null ? "" : primaryVerb);
        String cleanVerb = EDGE_DASHES
            .matcher(NON_ASCII_ALNUM.matcher(scrubbedVerb.toLowerCase(Locale.ROOT)).replaceAll("-")).replaceAll("");
        if (cleanVerb.length() > maxVerbLen) {
            cleanVerb = TRAILING_DASHES.matcher(cleanVerb.substring(0, maxVerbLen)).replaceAll("");
        }
        if (cleanVerb.isEmpty()) {
            cleanVerb = "workflow";
        }
        String slug = prefix + cleanVerb + suffix;
        return slug.length() <= MAX_SLUG_LENGTH ? slug
            : TRAILING_DASHES.matcher(slug.substring(0, MAX_SLUG_LENGTH)).replaceAll("");
    }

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

    private static void appendYamlChar(StringBuilder out, char ch) {
        switch (ch) {
            case '\\' -> out.append("\\\\");
            case '"' -> out.append("\\\"");
            case '\n' -> out.append("\\n");
            case '\r' -> out.append("\\r");
            case '\t' -> out.append("\\t");
            default -> {
                if (ch < 0x20 || ch == 0x7f || ch == '\u0085' || ch == '\u2028' || ch == '\u2029') {
                    out.append(String.format(Locale.ROOT, "\\u%04x", (int)ch));
                } else {
                    out.append(ch);
                }
            }
        }
    }

    private static boolean isSafePlainYamlScalar(String text) {
        if (text.isEmpty() || YAML_KEYWORDS.contains(text.toLowerCase(Locale.ROOT))) {
            return false;
        }
        char first = text.charAt(0);
        if (!((first >= 'a' && first <= 'z') || (first >= 'A' && first <= 'Z'))) {
            return false;
        }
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
