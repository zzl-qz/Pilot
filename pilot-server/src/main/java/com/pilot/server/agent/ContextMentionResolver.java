package com.pilot.server.agent;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import com.pilot.core.message.Message;
import com.pilot.core.permission.SensitiveFileGuard;
import com.pilot.core.session.SessionService;
import com.pilot.core.session.model.Session;
import com.pilot.core.session.repository.ConversationRepository;
import com.pilot.core.workspace.PathValidator;
import com.pilot.server.session.library.MessageLibrary;
import com.pilot.server.workspace.ChangeService;

import lombok.extern.slf4j.Slf4j;

/**
 * 服务端统一 {@code @} 上下文引用解析器（Web / Desktop / CLI / 定时任务一致生效）。
 *
 * <p>支持：
 * <ul>
 *   <li>{@code @file:<path>} 或 {@code @<workspace-file>}：安全校验后附加有界带行号内容；</li>
 *   <li>{@code @folder:<dir>} 或 {@code @<dir>/}：附加目录结构与核心文件清单；</li>
 *   <li>{@code @rules}：显式加载当前工作区 {@code AGENTS.md} / {@code CLAUDE.md} / {@code .pilot/rules/*.md}；</li>
 *   <li>{@code @history} / {@code @history:<id-or-query>} / {@code @session:<id>}：按 ID 或标题/全文检索历史对话精炼摘要；</li>
 *   <li>{@code @diff}：若前端未展开，由服务端直接附加当前工作区 Git 改动摘要。</li>
 * </ul>
 */
@Service
@Slf4j
public class ContextMentionResolver {
    /** 支持中文与 Unicode 路径/关键词（如 @history:登录、@文档/设计.md），同时排除邮箱地址（foo@bar.com）。 */
    private static final Pattern MENTION_PATTERN =
        Pattern.compile("(?<![\\p{L}\\p{N}_./\\\\@-])@([^\\s,;，；。！？()\\[\\]{}\"'<>`]{1,160})");
    private static final Set<String> SKIPPED_DIRS = Set.of(".git", "node_modules", "target", "dist", "build", ".idea");
    private static final int MAX_MENTIONS_PER_TURN = 6;
    private static final int MAX_FILE_LINES = 100;
    private static final int MAX_SECTION_CHARS = 3_600;
    private static final int MAX_TOTAL_CHARS = 12_000;
    private static final int MAX_FOLDER_ENTRIES = 40;

    private final SessionService sessions;
    private final ConversationRepository conversations;
    private MessageLibrary library;
    private ChangeService changes;

    public ContextMentionResolver(SessionService sessions, ConversationRepository conversations) {
        this.sessions = sessions;
        this.conversations = conversations;
    }

    @Autowired(required = false)
    public void setLibrary(MessageLibrary library) {
        this.library = library;
    }

    @Autowired(required = false)
    public void setChanges(ChangeService changes) {
        this.changes = changes;
    }

    public String resolve(String currentSessionId, Path workspace, PathValidator validator, String rawInput) {
        if (rawInput == null || rawInput.isBlank() || !rawInput.contains("@")) {
            return rawInput;
        }
        Set<String> tokens = extractTokens(rawInput);
        if (tokens.isEmpty()) {
            return rawInput;
        }
        boolean hasFrontendContext = rawInput.contains("[已附加实时上下文]");
        List<String> blocks = new ArrayList<>();
        int totalChars = 0;
        for (String token : tokens) {
            if (blocks.size() >= MAX_MENTIONS_PER_TURN || totalChars >= MAX_TOTAL_CHARS) {
                break;
            }
            String resolved = resolveToken(token, currentSessionId, workspace, validator, hasFrontendContext);
            if (resolved == null || resolved.isBlank()) {
                continue;
            }
            String clipped = clip(resolved, Math.min(MAX_SECTION_CHARS, MAX_TOTAL_CHARS - totalChars));
            blocks.add(clipped);
            totalChars += clipped.length();
        }
        if (blocks.isEmpty()) {
            return rawInput;
        }
        return rawInput + "\n\n[已解析 @ 引用上下文]\n" + String.join("\n\n", blocks);
    }

    private String resolveToken(String token, String currentSessionId, Path workspace, PathValidator validator,
        boolean hasFrontendContext) {
        String lower = token.toLowerCase(Locale.ROOT);
        if ("rules".equals(lower)) {
            return resolveRules(workspace);
        }
        if ("history".equals(lower)) {
            return resolveRecentHistory(currentSessionId, "");
        }
        if (lower.startsWith("history:") || lower.startsWith("session:")) {
            String target = token.substring(token.indexOf(':') + 1).strip();
            return resolveRecentHistory(currentSessionId, target);
        }
        if ("diff".equals(lower)) {
            return hasFrontendContext ? null : resolveDiff(workspace);
        }
        if (lower.startsWith("folder:")) {
            return resolveFolder(token.substring("folder:".length()), workspace, validator);
        }
        if (lower.startsWith("file:")) {
            return resolveFile(token.substring("file:".length()), workspace, validator);
        }
        if (token.endsWith("/") || token.endsWith("\\")) {
            return resolveFolder(token.substring(0, token.length() - 1), workspace, validator);
        }
        if (validator != null && workspace != null) {
            Path candidate = safeResolve(validator, token);
            if (candidate != null) {
                if (Files.isDirectory(candidate)) {
                    return resolveFolder(token, workspace, validator);
                }
                if (Files.isRegularFile(candidate)) {
                    return resolveFile(token, workspace, validator);
                }
            }
        }
        return null;
    }

    private String resolveFile(String relPath, Path workspace, PathValidator validator) {
        if (validator == null || relPath == null || relPath.isBlank()) {
            return null;
        }
        String trimmed = relPath.strip();
        if (SensitiveFileGuard.isSensitivePath(trimmed)) {
            return "### @file:" + trimmed + "\n（检测到疑似敏感凭据或密钥文件，已拒绝自动内联；如确需查看请改用 read_file 并人工确认）";
        }
        Path file = safeResolve(validator, trimmed);
        if (file == null || !Files.isRegularFile(file)) {
            return null;
        }
        String display = validator.display(file);
        if (SensitiveFileGuard.isSensitivePath(display)) {
            return "### @file:" + display + "\n（检测到疑似敏感凭据或密钥文件，已拒绝自动内联；如确需查看请改用 read_file 并人工确认）";
        }
        try {
            byte[] bytes = Files.readAllBytes(file);
            if (bytes.length > 512 * 1024 || looksBinary(bytes)) {
                return "### @file:" + display + "\n（二进制或大文件，已跳过正文内联）";
            }
            List<String> lines = new String(bytes, StandardCharsets.UTF_8).lines().toList();
            StringBuilder out = new StringBuilder("### @file:").append(display).append('\n');
            int max = Math.min(lines.size(), MAX_FILE_LINES);
            for (int i = 0; i < max; i++) {
                out.append(i + 1).append(": ").append(lines.get(i)).append('\n');
            }
            if (lines.size() > max) {
                out.append("…（共 ").append(lines.size()).append(" 行，仅展示前 ").append(max).append(" 行）");
            }
            return out.toString().strip();
        } catch (IOException e) {
            return null;
        }
    }

    private String resolveFolder(String relPath, Path workspace, PathValidator validator) {
        if (validator == null || relPath == null || relPath.isBlank()) {
            return null;
        }
        Path dir = safeResolve(validator, relPath.strip());
        if (dir == null || !Files.isDirectory(dir)) {
            return null;
        }
        List<String> entries = new ArrayList<>();
        collectTree(dir, dir, validator, 0, entries);
        StringBuilder out = new StringBuilder("### @folder:").append(validator.display(dir)).append('\n');
        if (entries.isEmpty()) {
            out.append("（空目录）");
        } else {
            for (String item : entries) {
                out.append("- ").append(item).append('\n');
            }
            if (entries.size() >= MAX_FOLDER_ENTRIES) {
                out.append("…（已按上限展示前 ").append(MAX_FOLDER_ENTRIES).append(" 项）");
            }
        }
        return out.toString().strip();
    }

    private void collectTree(Path root, Path current, PathValidator validator, int depth, List<String> out) {
        if (depth > 3 || out.size() >= MAX_FOLDER_ENTRIES) {
            return;
        }
        try (Stream<Path> stream = Files.list(current)) {
            List<Path> children = stream.sorted().toList();
            for (Path child : children) {
                if (out.size() >= MAX_FOLDER_ENTRIES) {
                    return;
                }
                String name = child.getFileName().toString();
                if (SKIPPED_DIRS.contains(name) || Files.isSymbolicLink(child)) {
                    continue;
                }
                if (safeResolve(validator, child.toString()) == null) {
                    continue;
                }
                String rel = root.relativize(child).toString().replace('\\', '/');
                boolean isDir = Files.isDirectory(child, LinkOption.NOFOLLOW_LINKS);
                out.add(isDir ? rel + "/" : rel);
                if (isDir && depth < 2) {
                    collectTree(root, child, validator, depth + 1, out);
                }
            }
        } catch (IOException e) {
            log.debug("跳过不可读目录 {}: {}", current, e.getMessage());
        }
    }

    private String resolveRules(Path workspace) {
        if (workspace == null) {
            return null;
        }
        List<Path> ruleFiles = new ArrayList<>();
        for (String name : List.of("AGENTS.md", "CLAUDE.md")) {
            Path candidate = workspace.resolve(name);
            if (Files.isRegularFile(candidate)) {
                ruleFiles.add(candidate);
            }
        }
        Path rulesDir = workspace.resolve(".pilot").resolve("rules");
        if (Files.isDirectory(rulesDir)) {
            try (Stream<Path> stream = Files.list(rulesDir)) {
                stream.filter(Files::isRegularFile).sorted().forEach(ruleFiles::add);
            } catch (IOException e) {
                log.debug("读取规则目录 {} 失败: {}", rulesDir, e.getMessage());
            }
        }
        if (ruleFiles.isEmpty()) {
            return "### @rules\n（当前工作区未配置 AGENTS.md / CLAUDE.md / .pilot/rules）";
        }
        StringBuilder out = new StringBuilder("### @rules（工作区规则文件）\n");
        for (Path file : ruleFiles) {
            try {
                String text = Files.readString(file, StandardCharsets.UTF_8).strip();
                out.append("\n#### ").append(workspace.relativize(file).toString().replace('\\', '/')).append('\n')
                    .append(clip(text, 1_500)).append('\n');
            } catch (IOException e) {
                log.debug("读取规则文件 {} 失败: {}", file, e.getMessage());
            }
        }
        return out.toString().strip();
    }

    private String resolveRecentHistory(String currentSessionId, String queryOrId) {
        if (sessions == null) {
            return null;
        }
        if (queryOrId != null && !queryOrId.isBlank()) {
            Session exact = sessions.find(queryOrId).orElse(null);
            if (exact != null) {
                return formatSessionSummary(exact);
            }
        }
        List<Session> matches = library != null && queryOrId != null && !queryOrId.isBlank()
            ? library.searchSessions(queryOrId, null, 3)
            : sessions.list().stream().filter(s -> !s.isSide() && !s.id().equals(currentSessionId)).limit(3).toList();
        if (matches.isEmpty()) {
            return "### @history\n（未找到匹配的历史对话：" + (queryOrId == null ? "" : queryOrId) + "）";
        }
        StringBuilder out = new StringBuilder("### @history（历史对话精炼摘要）\n");
        for (Session matched : matches) {
            out.append('\n').append(formatSessionSummary(matched)).append('\n');
        }
        return out.toString().strip();
    }

    public String formatSessionSummary(Session session) {
        StringBuilder out = new StringBuilder();
        out.append("- 会话 `").append(session.id()).append("`《").append(session.title()).append("》");
        if (session.workspace() != null && !session.workspace().isBlank()) {
            out.append("（工作区：").append(session.workspace()).append("）");
        }
        out.append('\n');
        if (conversations == null) {
            return out.toString().strip();
        }
        List<Message> msgs = conversations.load(session.id());
        List<Message> dialog = msgs.stream().filter(m -> ("user".equals(m.role()) || "assistant".equals(m.role()))
            && m.content() != null && !m.content().isBlank()).toList();
        int from = Math.max(0, dialog.size() - 4);
        for (int i = from; i < dialog.size(); i++) {
            Message m = dialog.get(i);
            out.append("  - ").append("user".equals(m.role()) ? "用户" : "助手").append("：")
                .append(clip(m.content().replaceAll("\\s+", " ").strip(), 260)).append('\n');
        }
        return out.toString().strip();
    }

    private String resolveDiff(Path workspace) {
        if (changes == null || workspace == null) {
            return null;
        }
        ChangeService.ChangeReport report = changes.inspect(workspace);
        if (!report.gitRepository() || report.files().isEmpty()) {
            return "### @diff\n（当前工作区暂无未提交改动）";
        }
        StringBuilder out = new StringBuilder("### @diff（当前未提交改动）\n");
        for (ChangeService.FileChange file : report.files().stream().limit(25).toList()) {
            out.append("- ").append(file.status()).append(' ').append(file.path()).append(" (+").append(file.added())
                .append(" -").append(file.removed()).append(")\n");
        }
        return out.toString().strip();
    }

    private static Set<String> extractTokens(String raw) {
        Set<String> tokens = new LinkedHashSet<>();
        Matcher matcher = MENTION_PATTERN.matcher(raw);
        while (matcher.find()) {
            String candidate = matcher.group(1).replaceAll("[.,;:!?，。；：！？)]+$", "");
            if (!candidate.isEmpty()) {
                tokens.add(candidate);
            }
        }
        return tokens;
    }

    private static Path safeResolve(PathValidator validator, String relPath) {
        try {
            return validator.resolve(relPath);
        } catch (RuntimeException ignored) {
            return null;
        }
    }

    private static boolean looksBinary(byte[] bytes) {
        int limit = Math.min(bytes.length, 4096);
        for (int i = 0; i < limit; i++) {
            if (bytes[i] == 0) {
                return true;
            }
        }
        return false;
    }

    private static String clip(String text, int max) {
        if (text == null || text.length() <= max) {
            return text == null ? "" : text;
        }
        return text.substring(0, Math.max(1, max - 1)) + "…";
    }
}
