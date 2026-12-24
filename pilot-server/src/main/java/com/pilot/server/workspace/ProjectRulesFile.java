package com.pilot.server.workspace;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import com.pilot.core.plugin.PluginBundle;
import com.pilot.core.prompt.PromptLibrary;

import lombok.Getter;
import lombok.extern.slf4j.Slf4j;

/**
 * 项目约定文件读取与分层规则加载共享契约（用户全局 -> 祖先 .git 根 -> 工作区根 -> 递归 rules 与插件规则）。
 */
@Slf4j
public final class ProjectRulesFile {

    public static final int MAX_CHARS = 16_000; // 单个主约定文件读取字符上限

    private static final String NAME = "AGENTS.md"; // 默认工作区约定文件名
    private static final int MAX_TOTAL_SCOPED_CHARS = 24_000; // 按路径触发规则总字符上限
    private static final int MAX_BASE_COMBINED_CHARS = 36_000; // 基础分层约定合并总字符上限

    private ProjectRulesFile() {
    }

    public static Path path(Path workspace) {
        return workspace.toAbsolutePath().normalize().resolve(NAME);
    }

    public static Preview read(Path file) throws IOException {
        return read(file, MAX_CHARS);
    }

    /** 读取约定文件，最多返回 maxChars 个字符（自动剥离 UTF-8 BOM 并避免截断代理对）。 */
    public static Preview read(Path file, int maxChars) throws IOException {
        if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) {
            return new Preview("", false);
        }
        try (var reader = new BufferedReader(new InputStreamReader(Files.newInputStream(file, LinkOption.NOFOLLOW_LINKS),
            StandardCharsets.UTF_8.newDecoder()))) {
            // 有些编辑器会在文件开头写入 BOM，没读到它就退回去保留首字。
            reader.mark(1);
            if (reader.read() != '\uFEFF') {
                reader.reset();
            }
            // 多读一个字符，区分恰好读完和后面还有内容。
            char[] buffer = new char[maxChars + 1];
            int length = 0;
            int count;
            while (length < buffer.length && (count = reader.read(buffer, length, buffer.length - length)) >= 0) {
                length += count;
            }
            int end = Math.min(length, maxChars);
            // 截断点落在同一个字符的两半之间时，宁可少取一个。
            if (length > end && Character.isSurrogatePair(buffer[end - 1], buffer[end])) {
                end--;
            }
            return new Preview(new String(buffer, 0, end), length > maxChars);
        }
    }

    public static String loadLayered(Path workspace, PromptLibrary prompts) {
        return loadLayered(workspace, ProjectRulesSupport.defaultUserPilotDir(), prompts, List.of());
    }

    public static String loadLayered(Path workspace, PromptLibrary prompts, List<Path> extraRuleFiles) {
        return loadLayered(workspace, ProjectRulesSupport.defaultUserPilotDir(), prompts, extraRuleFiles);
    }

    /** 按用户全局、祖先 Git 仓库、工作区根与无 glob 规则文件顺序分级加载并拼装系统提示。 */
    public static String loadLayered(Path workspace, Path userPilotDir, PromptLibrary prompts,
        List<Path> extraRuleFiles) {
        if (workspace == null) {
            return "";
        }
        Path ws = workspace.toAbsolutePath().normalize();
        Path userDir = userPilotDir == null ? null : userPilotDir.toAbsolutePath().normalize();
        Set<Path> seen = new LinkedHashSet<>();
        List<LoadedSection> sections = new ArrayList<>();
        int[] totalChars = {0};

        // 先放用户自己的通用约定，再从上层目录一路读到当前工作区。
        if (userDir != null) {
            appendInstructionFile(sections, seen, userDir, ProjectRulesSupport.findPrimaryInstruction(userDir),
                totalChars);
            appendRuleList(sections, seen, userDir,
                ProjectRulesSupport.collectRuleFiles(userDir, ws, PluginBundle.SCOPE_USER, List.of()), totalChars);
        }
        for (Path ancestor : ProjectRulesSupport.findGitAncestorChain(ws)) {
            appendInstructionFile(sections, seen, ancestor, ProjectRulesSupport.findPrimaryInstruction(ancestor),
                totalChars);
        }
        // 工作区的主文件、本地补充和规则文件共用前面的总字数限制。
        appendInstructionFile(sections, seen, ws, ProjectRulesSupport.findPrimaryInstruction(ws), totalChars);
        appendInstructionFile(sections, seen, ws, ws.resolve(ProjectRulesSupport.LOCAL_INSTRUCTION_NAME), totalChars);
        appendRuleList(sections, seen, ws,
            ProjectRulesSupport.collectRuleFiles(userDir, ws, PluginBundle.SCOPE_WORKSPACE, extraRuleFiles), totalChars);

        if (sections.isEmpty()) {
            return "";
        }
        List<LoadedSection> primaries = sections.stream().filter(LoadedSection::isPrimaryInstruction).toList();
        // 只找到附加规则时直接拼正文，不给它们套上主约定的来源说明。
        if (primaries.isEmpty()) {
            return sections.stream().map(LoadedSection::getContent).reduce((a, b) -> a + "\n\n" + b).orElse("").strip();
        }
        String source = primaries.stream().map(s -> s.getSource().toString()).reduce((a, b) -> a + ", " + b).orElse("");
        boolean multi = sections.size() > 1;
        // 多份约定拼在一起时标出各自来自哪个文件，方便看出哪一层在起作用。
        String merged = sections.stream()
            .map(s -> (multi && s.isPrimaryInstruction() ? "<!-- " + s.getSource() + " -->\n" : "") + s.getContent())
            .reduce((a, b) -> a + "\n\n" + b).orElse("");
        return prompts.render("system/project-rules", Map.of("source", source, "rules", merged)).strip();
    }

    /** 有 globs 的规则及触及路径对应的 Monorepo 子目录约定只在本次碰到匹配路径时返回。 */
    public static String scoped(Path workspace, List<String> touched, PromptLibrary prompts) {
        return scoped(workspace, ProjectRulesSupport.defaultUserPilotDir(), touched, prompts, List.of());
    }

    public static String scoped(Path workspace, List<String> touched, PromptLibrary prompts,
        List<Path> extraRuleFiles) {
        return scoped(workspace, ProjectRulesSupport.defaultUserPilotDir(), touched, prompts, extraRuleFiles);
    }

    /** 只在知道这次碰了哪些路径后，才补上匹配的规则和子目录约定。 */
    public static String scoped(Path workspace, Path userPilotDir, List<String> touched, PromptLibrary prompts,
        List<Path> extraRuleFiles) {
        if (workspace == null || touched == null || touched.isEmpty()) {
            return "";
        }
        Path ws = workspace.toAbsolutePath().normalize();
        Path userDir = userPilotDir == null ? null : userPilotDir.toAbsolutePath().normalize();
        StringBuilder out = new StringBuilder();
        Set<Path> seen = new LinkedHashSet<>();
        int total = appendScopedRules(out, seen, ws, userDir, touched, extraRuleFiles);
        appendSubdirAgents(out, seen, ws, touched, total);
        return out.toString().strip();
    }

    /** 解析规则文件的路径作用域：支持 YAML frontmatter globs/paths 与顶行 globs: ...。 */
    public static List<String> parseGlobs(String content) {
        return ProjectRulesSupport.parseGlobs(content);
    }

    /** 从用户和项目两处找规则，只追加本次涉及文件能命中的内容。 */
    private static int appendScopedRules(StringBuilder out, Set<Path> seen, Path ws, Path userDir, List<String> touched,
        List<Path> extraRuleFiles) {
        List<Path> candidates = new ArrayList<>();
        if (userDir != null) {
            candidates.addAll(ProjectRulesSupport.collectRuleFiles(userDir, ws, PluginBundle.SCOPE_USER, List.of()));
        }
        candidates.addAll(ProjectRulesSupport.collectRuleFiles(userDir, ws, PluginBundle.SCOPE_WORKSPACE, extraRuleFiles));
        int total = 0;
        for (Path file : candidates) {
            Path norm = file.toAbsolutePath().normalize();
            // 同一文件可能由多个地方列出，读过一次就够了。
            ProjectRulesSupport.CachedRule rule = seen.add(norm) ? ProjectRulesSupport.loadScopedRule(norm) : null;
            if (rule == null || rule.getContent().isEmpty() || rule.getGlobs().isEmpty()
                || !ProjectRulesSupport.matches(rule.getGlobs(), touched)) {
                continue;
            }
            // 引用其他文件时不能越过这份规则所属的目录。
            Path boundary = userDir != null && norm.startsWith(userDir) ? userDir : ws;
            total = appendRuleBody(out, boundary, norm, rule.getContent(), total, MAX_TOTAL_SCOPED_CHARS);
            if (total >= MAX_TOTAL_SCOPED_CHARS) {
                break;
            }
        }
        return total;
    }

    /** 子目录约定和按路径匹配的规则共用一份字数上限。 */
    private static void appendSubdirAgents(StringBuilder out, Set<Path> seen, Path ws, List<String> touched,
        int startTotal) {
        int total = startTotal;
        List<Path> subAgentsList = total < MAX_TOTAL_SCOPED_CHARS
            ? ProjectRulesSupport.discoverSubdirAgents(ws, touched) : List.of();
        for (Path subAgents : subAgentsList) {
            Path norm = subAgents.toAbsolutePath().normalize();
            ProjectRulesSupport.CachedRule rule = seen.add(norm) ? ProjectRulesSupport.loadScopedRule(norm) : null;
            if (rule == null || rule.getContent().isEmpty()) continue;
            String rel = ws.relativize(norm).toString().replace('\\', '/');
            total = appendRuleBody(out, ws, norm, "<!-- " + rel + " -->\n" + rule.getContent(), total,
                MAX_TOTAL_SCOPED_CHARS);
            if (total >= MAX_TOTAL_SCOPED_CHARS) break;
        }
    }

    /** 把当前层的约定放入提示，后续文件只能用剩下的篇幅。 */
    private static void appendInstructionFile(List<LoadedSection> sections, Set<Path> seenFiles, Path boundaryRoot,
        Path file, int[] totalChars) {
        // 同时看单文件上限和前面几层已经用掉的字数。
        int allowed = Math.min(MAX_CHARS, MAX_BASE_COMBINED_CHARS - totalChars[0]);
        Path norm = file == null || allowed <= 0 ? null : file.toAbsolutePath().normalize();
        if (norm == null || !ProjectRulesSupport.isRegularNonSymlink(norm) || !seenFiles.add(norm)) {
            return;
        }
        try {
            Preview preview = read(norm, allowed);
            String text = preview.text().strip();
            if (text.isEmpty()) {
                return;
            }
            // 先登记自己，避免引用的文件又把这份约定引回来。
            Set<Path> visited = new LinkedHashSet<>();
            visited.add(norm);
            text = ProjectRulesSupport.expandImports(boundaryRoot, norm.getParent(), text, allowed, 0, visited)
                + (preview.truncated() ? "\n…（约定文件过长，已截断）" : "");
            sections.add(new LoadedSection(norm, text, true));
            totalChars[0] += text.length();
        } catch (IOException e) {
            log.debug("读取项目约定文件 {} 失败：{}", norm, e.getMessage());
        }
    }

    /** 启动时只带上对所有路径都生效的规则。 */
    private static void appendRuleList(List<LoadedSection> sections, Set<Path> seenFiles, Path boundaryRoot,
        List<Path> files, int[] totalChars) {
        for (Path file : files) {
            int room = Math.min(ProjectRulesSupport.MAX_SCOPED_RULE_CHARS, MAX_BASE_COMBINED_CHARS - totalChars[0]);
            if (room <= 0) {
                break;
            }
            Path norm = file.toAbsolutePath().normalize();
            ProjectRulesSupport.CachedRule rule = seenFiles.add(norm) ? ProjectRulesSupport.loadScopedRule(norm) : null;
            // 带匹配条件的规则要等任务涉及对应路径时再加。
            if (rule == null || rule.getContent().isEmpty() || !rule.getGlobs().isEmpty()) {
                continue;
            }
            String body = ProjectRulesSupport.expandBounded(boundaryRoot, norm, rule.getContent(), room);
            sections.add(new LoadedSection(norm, body, false));
            totalChars[0] += body.length();
        }
    }

    /** 引用展开后再计入总字数，免得一行引用带进来整篇长文。 */
    private static int appendRuleBody(StringBuilder out, Path boundaryRoot, Path file, String rawContent, int total,
        int maxTotal) {
        if (total >= maxTotal) {
            out.append("\n…（规则总长度已截断）");
            return total;
        }
        String body = ProjectRulesSupport.expandBounded(boundaryRoot, file, rawContent,
            Math.min(ProjectRulesSupport.MAX_SCOPED_RULE_CHARS, maxTotal - total));
        out.append("\n\n").append(body);
        return total + body.length();
    }

    @Getter
    private static class LoadedSection {
        private final Path source; // 约定文件绝对路径
        private final String content; // 展开后的文本内容
        private final boolean primaryInstruction; // 是否主约定文件（AGENTS.md 等）

        LoadedSection(Path source, String content, boolean primaryInstruction) {
            this.source = source;
            this.content = content;
            this.primaryInstruction = primaryInstruction;
        }
    }

    public record Preview(String text, boolean truncated) {
    }
}
