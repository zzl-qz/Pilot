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

/**
 * 项目约定与独立记忆加载器：
 * 约定统一委托 {@link ProjectRulesFile} 按「用户全局 → 祖先 .git 根 → 工作区（AGENTS.override.md > AGENTS.md > CLAUDE.md + AGENTS.local.md）→ 递归 .pilot/rules」分级加载；
 * 记忆仍走独立通道与预算，不与约定互相挤占。
 */
final class ProjectRuleLoader {
    /** 记忆与约定是两种内容：记忆是沉淀事实，预算独立，避免互相挤占。 */
    private static final List<String> MEMORY_NAMES = List.of("MEMORY.md");
    private static final int MAX_MEMORY_CHARS = 4_000;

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

    /** 有 globs 的规则及触及路径对应的 Monorepo 子目录约定只在本次碰到匹配路径时返回。无 globs 的规则由 {@link #load} 放入基础约定。 */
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

    /**
     * 记忆注入：与约定分开的独立通道——优先加载数据目录下经过人工审阅的 {@link MemoryStore} 索引
     * （同一 Git 仓库的 worktree 共享），再向下兼容加载手写 {@code MEMORY.md}；
     * 候选区均不注入提示词。总预算独立（4,000 字符 / 200 行）。
     */
    static String loadMemory(Path workspace, PromptLibrary prompts) {
        return loadMemory(workspace, null, prompts);
    }

    static String loadMemory(Path workspace, Path dataMemoryRoot, PromptLibrary prompts) {
        if (workspace == null) {
            return "";
        }
        int[] remaining = {MAX_MEMORY_CHARS, MemoryStore.MAX_INDEX_LINES};
        List<String> rendered = new ArrayList<>();
        MemoryStore store = dataMemoryRoot == null ? null : new MemoryStore(dataMemoryRoot);

        if (store != null) {
            MemoryStore.IndexView projectIndex = store.loadIndex(workspace, MemoryStore.SCOPE_PROJECT);
            appendBoundedMemory(rendered, store.projectDir(workspace).resolve(MemoryStore.INDEX_FILE),
                projectIndex.text(), prompts, remaining);
        }
        if (remaining[0] > 0 && remaining[1] > 0) {
            for (Rule rule : collectAncestors(workspace, MEMORY_NAMES, remaining[0], "记忆文件过长，已截断")) {
                appendBoundedMemory(rendered, rule.path(), rule.content(), prompts, remaining);
            }
        }
        if (store != null) {
            MemoryStore.IndexView userIndex = store.loadIndex(workspace, MemoryStore.SCOPE_USER);
            appendBoundedMemory(rendered, store.userDir().resolve(MemoryStore.INDEX_FILE), userIndex.text(), prompts,
                remaining);
        }
        if (remaining[0] > 0 && remaining[1] > 0) {
            Rule user = firstRule(userHome(), MEMORY_NAMES, remaining[0], "记忆文件过长，已截断");
            if (user != null) {
                appendBoundedMemory(rendered, user.path(), user.content(), prompts, remaining);
            }
        }
        return String.join("\n\n", rendered);
    }

    private static void appendBoundedMemory(List<String> rendered, Path source, String rawText, PromptLibrary prompts,
        int[] remaining) {
        if (remaining[0] <= 0 || remaining[1] <= 0 || rawText == null || rawText.isBlank()) {
            return;
        }
        String bounded = fitMemoryBudget(rawText, remaining[0], remaining[1]);
        if (bounded.isEmpty()) {
            return;
        }
        rendered.add(renderMemory(prompts, source.toString(), bounded));
        remaining[0] -= bounded.length();
        remaining[1] -= countLines(bounded);
    }

    private static List<Rule> collectAncestors(Path workspace, List<String> names, int totalLimit, String truncated) {
        List<Rule> nearestFirst = new ArrayList<>();
        int remaining = totalLimit;
        for (Path dir = workspace.toAbsolutePath().normalize(); dir != null && remaining > 0; dir = dir.getParent()) {
            Rule rule = firstRule(dir, names, remaining, truncated);
            if (rule != null) {
                nearestFirst.add(rule);
                remaining -= rule.content().length();
            }
        }
        Collections.reverse(nearestFirst);
        return nearestFirst;
    }

    private static String renderMemory(PromptLibrary prompts, String source, String content) {
        return prompts.render("system/memory", Map.of("source", source, "memory", content)).strip();
    }

    private static String fitMemoryBudget(String raw, int maxChars, int maxLines) {
        if (raw == null || raw.isBlank() || maxChars <= 0 || maxLines <= 0) {
            return "";
        }
        String text = raw.replace("\r\n", "\n").replace('\r', '\n').strip();
        boolean truncated = false;
        String[] lines = text.split("\n", -1);
        if (lines.length > maxLines) {
            StringBuilder out = new StringBuilder();
            for (int i = 0; i < maxLines; i++) {
                if (i > 0) {
                    out.append('\n');
                }
                out.append(lines[i]);
            }
            text = out.toString();
            truncated = true;
        }
        if (text.length() > maxChars && !text.endsWith("已截断）")) {
            int end = maxChars;
            if (Character.isHighSurrogate(text.charAt(end - 1))) {
                end--;
            }
            text = text.substring(0, end);
            truncated = true;
        }
        if (truncated && !text.endsWith("已截断）")) {
            text = text.stripTrailing() + "\n…（记忆文件过长，已截断）";
        }
        return text;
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
                // 一份文件不可读时继续尝试当前目录的下一个候选及上层目录。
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

    private record Rule(Path path, String content) {
    }
}
