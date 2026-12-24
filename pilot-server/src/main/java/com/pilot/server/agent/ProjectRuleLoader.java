package com.pilot.server.agent;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;

import com.pilot.core.memory.MemoryStore;
import com.pilot.core.prompt.PromptLibrary;
import com.pilot.server.workspace.ProjectRulesFile;

import lombok.Getter;

/**
 * 项目约定与独立记忆加载工具：约定委托 {@link ProjectRulesFile} 分级加载，记忆走独立通道与独立预算，不互相挤占。
 */
final class ProjectRuleLoader {

    private static final List<String> MEMORY_NAMES = List.of("MEMORY.md"); // 向下兼容的手写记忆文件名
    private static final int MAX_MEMORY_CHARS = 4_000; // 记忆通道独立字符预算
    private static final String MEMORY_TRUNCATED_NOTICE = "记忆文件过长，已截断"; // 记忆截断提示语
    private static final String TRUNCATED_SUFFIX = "已截断）"; // 截断标记后缀

    private ProjectRuleLoader() {
    }

    static String load(Path workspace, PromptLibrary prompts) {
        return ProjectRulesFile.loadLayered(workspace, prompts, List.of());
    }

    static String load(Path workspace, PromptLibrary prompts, List<Path> extraRuleFiles) {
        return ProjectRulesFile.loadLayered(workspace, prompts, extraRuleFiles);
    }

    static String load(Path workspace, Path userPilotDir, PromptLibrary prompts, List<Path> extraRuleFiles) {
        return ProjectRulesFile.loadLayered(workspace, userPilotDir, prompts, extraRuleFiles);
    }

    static String scoped(Path workspace, List<String> touched, PromptLibrary prompts) {
        return ProjectRulesFile.scoped(workspace, touched, prompts, List.of());
    }

    static String scoped(Path workspace, List<String> touched, PromptLibrary prompts, List<Path> extraRuleFiles) {
        return ProjectRulesFile.scoped(workspace, touched, prompts, extraRuleFiles);
    }

    static String scoped(Path workspace, Path userPilotDir, List<String> touched, PromptLibrary prompts,
        List<Path> extraRuleFiles) {
        return ProjectRulesFile.scoped(workspace, userPilotDir, touched, prompts, extraRuleFiles);
    }

    static List<String> parseGlobs(String content) {
        return ProjectRulesFile.parseGlobs(content);
    }

    static String loadMemory(Path workspace, PromptLibrary prompts) {
        return loadMemory(workspace, null, prompts);
    }

    /** 独立加载人工审阅后的 MemoryStore 索引与兼容手写 MEMORY.md（候选草稿不注入，独立 4,000 字符 / 200 行预算）。 */
    static String loadMemory(Path workspace, Path dataMemoryRoot, PromptLibrary prompts) {
        if (workspace == null) {
            return "";
        }
        MemoryBudget budget = new MemoryBudget(MAX_MEMORY_CHARS, MemoryStore.MAX_INDEX_LINES);
        List<String> rendered = new ArrayList<>();
        MemoryStore store = dataMemoryRoot == null ? null : new MemoryStore(dataMemoryRoot);

        // 同一份空间先留给项目记忆，再沿目录往上找，最后再放用户的通用记忆。
        if (store != null) {
            MemoryStore.IndexView projectIndex = store.loadIndex(workspace, MemoryStore.SCOPE_PROJECT);
            appendBoundedMemory(rendered, store.projectDir(workspace).resolve(MemoryStore.INDEX_FILE),
                projectIndex.text(), prompts, budget);
        }
        appendAncestorMemories(workspace, rendered, prompts, budget);
        if (store != null) {
            MemoryStore.IndexView userIndex = store.loadIndex(workspace, MemoryStore.SCOPE_USER);
            appendBoundedMemory(rendered, store.userDir().resolve(MemoryStore.INDEX_FILE), userIndex.text(), prompts,
                budget);
        }
        // 剩余空间足够才去用户目录找旧格式的记忆文件。
        if (!budget.hasCapacity()) return String.join("\n\n", rendered);
        Rule user = firstRule(userHome(), MEMORY_NAMES, budget.remainingChars(), MEMORY_TRUNCATED_NOTICE);
        if (user != null) appendBoundedMemory(rendered, user.getPath(), user.getContent(), prompts, budget);
        return String.join("\n\n", rendered);
    }

    private static void appendAncestorMemories(Path workspace, List<String> rendered, PromptLibrary prompts,
        MemoryBudget budget) {
        if (!budget.hasCapacity()) return;
        for (Rule rule : collectAncestors(workspace, MEMORY_NAMES, budget.remainingChars(), MEMORY_TRUNCATED_NOTICE)) {
            appendBoundedMemory(rendered, rule.getPath(), rule.getContent(), prompts, budget);
        }
    }

    /** 每加一份记忆就扣掉实际用掉的行数和字符数，下一份共用这两个上限。 */
    private static void appendBoundedMemory(List<String> rendered, Path source, String rawText, PromptLibrary prompts,
        MemoryBudget budget) {
        if (!budget.hasCapacity() || rawText == null || rawText.isBlank()) {
            return;
        }
        String bounded = fitMemoryBudget(rawText, budget.remainingChars(), budget.remainingLines());
        if (bounded.isEmpty()) {
            return;
        }
        rendered.add(renderMemory(prompts, source.toString(), bounded));
        budget.consume(bounded.length(), countLines(bounded));
    }

    /** 从最近的目录往上找，优先保住本项目的规则。交给模型时再按从外到内的顺序排列。 */
    private static List<Rule> collectAncestors(Path workspace, List<String> names, int totalLimit, String truncated) {
        List<Rule> nearestFirst = new ArrayList<>();
        int remaining = totalLimit;
        for (Path dir = workspace.toAbsolutePath().normalize(); dir != null && remaining > 0; dir = dir.getParent()) {
            Rule rule = firstRule(dir, names, remaining, truncated);
            if (rule != null) {
                nearestFirst.add(rule);
                remaining -= rule.getContent().length();
            }
        }
        Collections.reverse(nearestFirst);
        return nearestFirst;
    }

    private static String renderMemory(PromptLibrary prompts, String source, String content) {
        return prompts.render("system/memory", Map.of("source", source, "memory", content)).strip();
    }

    /** 同时限制行数和文字长度，哪一项先装不下都要提醒还有内容没显示。 */
    private static String fitMemoryBudget(String raw, int maxChars, int maxLines) {
        if (raw == null || raw.isBlank() || maxChars <= 0 || maxLines <= 0) return "";
        // 先统一不同系统的换行，再按整行截取。
        String text = raw.replace("\r\n", "\n").replace('\r', '\n').strip();
        String lineTrimmed = truncateByLines(text, maxLines);
        boolean truncated = lineTrimmed.length() != text.length();
        text = lineTrimmed;
        String charTrimmed = truncateByChars(text, maxChars);
        if (charTrimmed.length() != text.length()) {
            text = charTrimmed;
            truncated = true;
        }
        // 前面读到的内容可能本来就带着截断提示，不用重复加。
        if (truncated && !text.endsWith(TRUNCATED_SUFFIX)) {
            text = text.stripTrailing() + "\n…（" + MEMORY_TRUNCATED_NOTICE + "）";
        }
        return text;
    }

    private static String truncateByLines(String text, int maxLines) {
        String[] lines = text.split("\n", -1);
        if (lines.length <= maxLines) return text;
        return String.join("\n", List.of(lines).subList(0, maxLines));
    }

    /** 截断位置如果落在一个字符的两个编码单元中间，就往前退一位。 */
    private static String truncateByChars(String text, int maxChars) {
        if (text.length() <= maxChars || text.endsWith(TRUNCATED_SUFFIX)) return text;
        int end = maxChars;
        if (Character.isHighSurrogate(text.charAt(end - 1))) end--;
        return text.substring(0, end);
    }

    private static int countLines(String text) {
        if (text == null || text.isEmpty()) {
            return 0;
        }
        return text.split("\n", -1).length;
    }

    private static Path userHome() {
        return Path.of(System.getProperty("user.home", "."), ".pilot");
    }

    /** 每个目录只用第一份可读且有内容的规则，按候选文件名顺序选择。 */
    private static Rule firstRule(Path dir, List<String> names, int limit, String truncated) {
        for (String name : names) {
            Path file = dir.resolve(name);
            if (Files.isSymbolicLink(file) || !Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) {
                continue;
            }
            ProjectRulesFile.Preview preview;
            try {
                preview = ProjectRulesFile.read(file, limit);
            } catch (IOException ignored) {
                // 一份文件不可读时继续尝试当前目录的下一个候选及上层目录
                continue;
            }
            String content = preview.text().strip();
            if (content.isEmpty()) {
                continue;
            }
            if (preview.truncated()) {
                content += "\n…（" + truncated + "）";
            }
            return new Rule(file, content);
        }
        return null;
    }

    private static class MemoryBudget {

        private int remainingChars; // 剩余字符预算
        private int remainingLines; // 剩余行数预算

        private MemoryBudget(int remainingChars, int remainingLines) {
            this.remainingChars = remainingChars;
            this.remainingLines = remainingLines;
        }

        private boolean hasCapacity() {
            return remainingChars > 0 && remainingLines > 0;
        }

        private int remainingChars() {
            return remainingChars;
        }

        private int remainingLines() {
            return remainingLines;
        }

        private void consume(int chars, int lines) {
            remainingChars -= chars;
            remainingLines -= lines;
        }
    }

    @Getter
    private static class Rule {

        private final Path path; // 命中的记忆文件路径
        private final String content; // 截断后的记忆正文

        private Rule(Path path, String content) {
            this.path = path;
            this.content = content;
        }
    }
}
