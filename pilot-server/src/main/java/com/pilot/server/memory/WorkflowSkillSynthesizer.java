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

import org.springframework.stereotype.Service;

import com.pilot.core.message.Message;
import com.pilot.core.message.ToolCall;
import com.pilot.core.message.ToolNames;
import com.pilot.core.util.Sha256;

import lombok.extern.slf4j.Slf4j;

/**
 * 重复流程自动沉淀器：统计跨会话反复出现的工具+命令工作流模式，达到阈值后自动生成或增量更新
 * {@code <workspace>/.pilot/skills/<slug>/SKILL.md}，并严格保留手写技能不被覆盖。
 */
@Service
@Slf4j
public class WorkflowSkillSynthesizer {
    static final int DEFAULT_REPEAT_THRESHOLD = 2;
    private static final String AUTO_MARKER_PREFIX = "<!-- pilot-auto-skill: ";

    private final MemoryIndexStore indexStore;

    public WorkflowSkillSynthesizer(MemoryIndexStore indexStore) {
        this.indexStore = indexStore;
    }

    public Optional<Path> observeAndSynthesize(Path workspace, String sessionId, String goal,
        List<Message> conversation, List<String> pitfalls) {
        return observeAndSynthesize(workspace, sessionId, goal, conversation, pitfalls, DEFAULT_REPEAT_THRESHOLD);
    }

    public Optional<Path> observeAndSynthesize(Path workspace, String sessionId, String goal,
        List<Message> conversation, List<String> pitfalls, int threshold) {
        if (workspace == null || !Files.isDirectory(workspace) || conversation == null || conversation.isEmpty()) {
            return Optional.empty();
        }
        ExtractedWorkflow extracted = extractWorkflow(conversation);
        if (extracted == null) {
            return Optional.empty();
        }
        MemoryIndexStore.WorkflowPattern pattern =
            indexStore.upsertWorkflow(workspace, new MemoryIndexStore.WorkflowObservation(extracted.fingerprint(),
                extracted.slug(), extracted.title(), extracted.toolSequence(), extracted.commands(), goal, sessionId));
        if (pattern.sessionIds().size() < Math.max(2, threshold)) {
            return Optional.empty();
        }
        return writeOrUpdateAutoSkill(workspace, pattern, pitfalls);
    }

    private Optional<Path> writeOrUpdateAutoSkill(Path workspace, MemoryIndexStore.WorkflowPattern pattern,
        List<String> pitfalls) {
        Path skillDir = workspace.resolve(".pilot").resolve("skills").resolve(pattern.slug());
        Path skillFile = skillDir.resolve("SKILL.md");
        String marker = AUTO_MARKER_PREFIX + pattern.fingerprint() + " -->";
        try {
            if (Files.isRegularFile(skillFile)) {
                String existing = Files.readString(skillFile, StandardCharsets.UTF_8);
                // 绝不覆盖用户手工编写的同名 SKILL.md
                if (!existing.contains(AUTO_MARKER_PREFIX)) {
                    return Optional.empty();
                }
            }
            Files.createDirectories(skillDir);
            Files.writeString(skillFile, renderSkillMarkdown(pattern, pitfalls, marker), StandardCharsets.UTF_8);
            indexStore.markWorkflowSkill(pattern, workspace.relativize(skillFile).toString().replace('\\', '/'));
            log.info("已根据跨会话重复流程（{} 次）自动沉淀/更新技能：{}", pattern.sessionIds().size(), skillFile);
            return Optional.of(skillFile);
        } catch (IOException e) {
            log.warn("自动写入重复流程技能 {} 失败: {}", skillFile, e.getMessage());
            return Optional.empty();
        }
    }

    private static String renderSkillMarkdown(MemoryIndexStore.WorkflowPattern pattern, List<String> pitfalls,
        String marker) {
        String cmdSummary = pattern.sampleCommands().isEmpty() ? String.join(" -> ", pattern.toolSequence())
            : String.join(" / ", pattern.sampleCommands().stream().limit(2).toList());
        String description = "复现并执行本仓库高频研发流程（" + sanitizeOneLine(cmdSummary, 80) + "）；当任务涉及同类开发、构建或回归验证时启用。";
        StringBuilder body = new StringBuilder();
        body.append("---\n");
        body.append("name: ").append(pattern.slug()).append('\n');
        body.append("description: ").append(description).append('\n');
        body.append("---\n\n");
        body.append(marker).append('\n');
        body.append("# ").append(pattern.title()).append("\n\n");
        body.append("> 该技能由 Pilot 持久记忆层根据 ").append(pattern.sessionIds().size()).append(" 次跨会话重复执行自动沉淀并持续更新。\n\n");
        body.append("## 适用场景\n");
        for (String sampleGoal : pattern.sampleGoals()) {
            body.append("- ").append(sampleGoal).append('\n');
        }
        body.append("\n## 标准执行步骤\n");
        for (int i = 0; i < pattern.toolSequence().size(); i++) {
            body.append(i + 1).append(". 调用 `").append(pattern.toolSequence().get(i)).append("` 完成对应阶段操作。\n");
        }
        if (!pattern.sampleCommands().isEmpty()) {
            body.append("\n## 已验证常用命令\n");
            for (String cmd : pattern.sampleCommands()) {
                body.append("- `").append(cmd).append("`\n");
            }
        }
        if (pitfalls != null && !pitfalls.isEmpty()) {
            body.append("\n## 历史踩坑与避坑要点\n");
            for (String pitfall : pitfalls.stream().limit(5).toList()) {
                body.append("- ").append(sanitizeOneLine(pitfall, 180)).append('\n');
            }
        }
        return body.toString();
    }

    private record ExtractedWorkflow(String fingerprint, String slug, String title, List<String> toolSequence,
        List<String> commands) {
    }

    private static ExtractedWorkflow extractWorkflow(List<Message> conversation) {
        List<String> normalizedSteps = new ArrayList<>();
        LinkedHashSet<String> commands = new LinkedHashSet<>();
        boolean hasSubstantiveWork = false;
        String lastTool = "";
        for (Message msg : conversation) {
            if (!"assistant".equals(msg.role()) || msg.toolCalls() == null) {
                continue;
            }
            for (ToolCall call : msg.toolCalls()) {
                String tool = call.name();
                if (ToolNames.FILE_EDITS.contains(tool) || ToolNames.RUN_COMMAND.equals(tool)) {
                    hasSubstantiveWork = true;
                }
                if (ToolNames.RUN_COMMAND.equals(tool) && call.args() != null) {
                    Object cmd = call.args().get("command");
                    if (cmd != null && !cmd.toString().isBlank()) {
                        commands.add(normalizeCommand(cmd.toString()));
                    }
                }
                // 合并连续重复工具调用，抽取高层流程骨架
                if (!tool.equals(lastTool)) {
                    normalizedSteps.add(tool);
                    lastTool = tool;
                }
            }
        }
        if (!hasSubstantiveWork || normalizedSteps.size() < 3) {
            return null;
        }
        List<String> boundedSteps =
            normalizedSteps.size() > 8 ? List.copyOf(normalizedSteps.subList(0, 8)) : List.copyOf(normalizedSteps);
        List<String> cmdList = List.copyOf(commands);
        String primaryVerb = cmdList.isEmpty() ? boundedSteps.getFirst() : cmdList.getFirst().split("\\s+")[0];
        String signatureSource = String.join(">", boundedSteps) + "|" + primaryVerb.toLowerCase(Locale.ROOT);
        String fp = Sha256.hex(signatureSource).substring(0, 12);
        String cleanVerb = primaryVerb.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]+", "-").replaceAll("^-|-$", "");
        String slug = "auto-" + (cleanVerb.isEmpty() ? "workflow" : cleanVerb) + "-" + fp.substring(0, 6);
        String title = "自动沉淀工作流：" + (cmdList.isEmpty() ? String.join(" → ", boundedSteps) : cmdList.getFirst());
        return new ExtractedWorkflow(fp, slug, title, boundedSteps, cmdList);
    }

    private static String normalizeCommand(String raw) {
        String clean = raw.strip().replaceAll("\\s+", " ");
        return clean.length() <= 100 ? clean : clean.substring(0, 100);
    }

    private static String sanitizeOneLine(String text, int max) {
        String clean = text == null ? "" : text.replaceAll("[\\r\\n]+", " ").strip();
        return clean.length() <= max ? clean : clean.substring(0, max) + "…";
    }
}
