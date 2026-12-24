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
 * 服务端统一 {@code @} 上下文引用解析器（Web / Desktop / CLI / 定时任务一致生效），
 * 支持 {@code @file}、{@code @folder}、{@code @rules}、{@code @history}/{@code @session} 与 {@code @diff}。
 */
@Service
@Slf4j
public class ContextMentionResolver {

    // 支持中文与 Unicode 路径/关键词（如 @history:登录、@文档/设计.md），同时排除邮箱地址（foo@bar.com）
    private static final Pattern MENTION_PATTERN =
        Pattern.compile("(?<![\\p{L}\\p{N}_./\\\\@-])@([^\\s,;，；。！？()\\[\\]{}\"'<>`]{1,160})");
    private static final Pattern TRAILING_PUNCTUATION = Pattern.compile("[.,;:!?，。；：！？)]+$"); // 剔除引用尾部标点
    private static final Pattern WHITESPACE = Pattern.compile("\\s+"); // 折叠对话摘要连续空白
    private static final Set<String> SKIPPED_DIRS = Set.of(".git", "node_modules", "target", "dist", "build", ".idea");
    private static final String FRONTEND_CONTEXT_MARKER = "[已附加实时上下文]"; // 前端已展开实时上下文的标记
    private static final String SENSITIVE_FILE_NOTICE =
        "（检测到疑似敏感凭据或密钥文件，已拒绝自动内联；如确需查看请改用 read_file 并人工确认）"; // 敏感文件内联拦截提示
    private static final int MAX_MENTIONS_PER_TURN = 6; // 单轮最多解析引用条数
    private static final int MAX_FILE_LINES = 100; // 单文件最多内联行数
    private static final long MAX_FILE_BYTES = 512L * 1024; // 单文件最大内联字节数（512 KB）
    private static final int BINARY_PROBE_BYTES = 4_096; // 二进制空字节探测前缀长度
    private static final int MAX_SECTION_CHARS = 3_600; // 单条引用段落最大字符数
    private static final int MAX_TOTAL_CHARS = 12_000; // 单轮全部引用总字符上限
    private static final int MAX_FOLDER_ENTRIES = 40; // 目录树最大条目数
    private static final int MAX_TREE_DEPTH = 3; // 目录扫描最大递归深度
    private static final int MAX_RULE_FILE_CHARS = 1_500; // 单份规则文件截断上限
    private static final int MAX_HISTORY_MATCHES = 3; // 历史会话最大匹配条数
    private static final int MAX_DIALOG_TURNS = 4; // 单会话摘要最多保留最近对话轮数
    private static final int MAX_DIALOG_SNIPPET_CHARS = 260; // 单轮对话摘要截断字符数
    private static final int MAX_DIFF_FILES = 25; // Git 改动摘要最大展示文件数

    private final SessionService sessions; // 会话元数据查询服务
    private final ConversationRepository conversations; // 会话对话历史仓储
    private MessageLibrary library; // 可选历史全文检索引擎
    private ChangeService changes; // 可选 Git 改动摘要服务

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

    /** 在用户原话后面补上能找到的引用内容，找不到时保留原话。 */
    public String resolve(String currentSessionId, Path workspace, PathValidator validator, String rawInput) {
        if (rawInput == null || rawInput.isBlank() || !rawInput.contains("@")) {
            return rawInput;
        }
        Set<String> tokens = extractTokens(rawInput);
        if (tokens.isEmpty()) {
            return rawInput;
        }
        // 前端可能已经附上部分上下文，同一份改动不要再拼一次。
        boolean hasFrontendContext = rawInput.contains(FRONTEND_CONTEXT_MARKER);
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
            // 单个引用和整条消息都有长度上限，剩下多少就最多补多少。
            String clipped = clip(resolved, Math.min(MAX_SECTION_CHARS, MAX_TOTAL_CHARS - totalChars));
            blocks.add(clipped);
            totalChars += clipped.length();
        }
        if (blocks.isEmpty()) {
            return rawInput;
        }
        return rawInput + "\n\n[已解析 @ 引用上下文]\n" + String.join("\n\n", blocks);
    }

    /** 引用另一个会话时，只带它的基本信息和最近几条对话。 */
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
        // 先去掉工具输出等消息，再取最后几轮，免得挤掉用户的问题。
        List<Message> dialog = msgs.stream().filter(m -> ("user".equals(m.role()) || "assistant".equals(m.role()))
            && m.content() != null && !m.content().isBlank()).toList();
        int from = Math.max(0, dialog.size() - MAX_DIALOG_TURNS);
        for (int i = from; i < dialog.size(); i++) {
            Message m = dialog.get(i);
            String snippet = WHITESPACE.matcher(m.content()).replaceAll(" ").strip();
            out.append("  - ").append("user".equals(m.role()) ? "用户" : "助手").append("：")
                .append(clip(snippet, MAX_DIALOG_SNIPPET_CHARS)).append('\n');
        }
        return out.toString().strip();
    }

    /** 先认 @rules 等约定写法，剩下的再试着当成项目路径。 */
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
        // 前端已附上改动时跳过这份，避免同一段差异出现两次。
        if ("diff".equals(lower)) {
            return hasFrontendContext ? null : resolveDiff(workspace);
        }
        if (lower.startsWith("folder:")) {
            return resolveFolder(token.substring("folder:".length()), validator);
        }
        if (lower.startsWith("file:")) {
            return resolveFile(token.substring("file:".length()), validator);
        }
        // 目录结尾两种斜杠都认，没写结尾斜杠就查实际文件类型。
        if (token.endsWith("/") || token.endsWith("\\")) {
            return resolveFolder(token.substring(0, token.length() - 1), validator);
        }
        if (validator == null || workspace == null) return null;
        Path candidate = safeResolve(validator, token);
        if (candidate == null) return null;
        if (Files.isDirectory(candidate)) return resolveFolder(token, validator);
        if (Files.isRegularFile(candidate)) return resolveFile(token, validator);
        return null;
    }

    /** 把文本文件前几行连同行号放进对话，敏感文件只给提示。 */
    private String resolveFile(String relPath, PathValidator validator) {
        if (validator == null || relPath == null || relPath.isBlank()) {
            return null;
        }
        String trimmed = relPath.strip();
        if (SensitiveFileGuard.isSensitivePath(trimmed)) {
            return "### @file:" + trimmed + "\n" + SENSITIVE_FILE_NOTICE;
        }
        Path file = safeResolve(validator, trimmed);
        if (file == null || !Files.isRegularFile(file)) {
            return null;
        }
        // 用户输入的路径和实际解析后的路径都要检查。
        String display = validator.display(file);
        if (SensitiveFileGuard.isSensitivePath(display)) {
            return "### @file:" + display + "\n" + SENSITIVE_FILE_NOTICE;
        }
        try {
            // 先查文件大小再读盘，防止超大二进制文件直接进入堆内存
            if (Files.size(file) > MAX_FILE_BYTES) {
                return "### @file:" + display + "\n（二进制或大文件，已跳过正文内联）";
            }
            byte[] bytes = Files.readAllBytes(file);
            if (bytes.length > MAX_FILE_BYTES || looksBinary(bytes)) {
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

    /** 引用目录只展开有限层级的文件名，避免把整个仓库塞进对话。 */
    private String resolveFolder(String relPath, PathValidator validator) {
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
        // 空目录和只展示了部分内容要分开提示。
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

    /** 递归时共用一个总条数限制，跳过链接和超出工作区的路径。 */
    private void collectTree(Path root, Path current, PathValidator validator, int depth, List<String> out) {
        if (depth > MAX_TREE_DEPTH || out.size() >= MAX_FOLDER_ENTRIES) return;
        for (Path child : listSortedChildren(current)) {
            if (out.size() >= MAX_FOLDER_ENTRIES) return;
            String name = child.getFileName().toString();
            if (SKIPPED_DIRS.contains(name) || Files.isSymbolicLink(child)) continue;
            if (safeResolve(validator, child.toString()) == null) continue;
            String rel = root.relativize(child).toString().replace('\\', '/');
            boolean isDir = Files.isDirectory(child, LinkOption.NOFOLLOW_LINKS);
            out.add(isDir ? rel + "/" : rel);
            if (isDir && depth < MAX_TREE_DEPTH - 1) collectTree(root, child, validator, depth + 1, out);
        }
    }

    private List<Path> listSortedChildren(Path current) {
        try (Stream<Path> stream = Files.list(current)) {
            return stream.sorted().toList();
        } catch (IOException e) {
            log.debug("跳过不可读目录 {}: {}", current, e.getMessage());
            return List.of();
        }
    }

    /** 把工作区入口处和规则目录里的说明按文件分开列出来。 */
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
        // 除了项目根目录的约定文件，还要看用户另存的规则。
        collectRuleDirectoryFiles(workspace.resolve(".pilot").resolve("rules"), ruleFiles);
        if (ruleFiles.isEmpty()) {
            return "### @rules\n（当前工作区未配置 AGENTS.md / CLAUDE.md / .pilot/rules）";
        }
        StringBuilder out = new StringBuilder("### @rules（工作区规则文件）\n");
        // 按文件单独读，某一份打不开也不妨碍引用其他规则。
        for (Path file : ruleFiles) {
            try {
                String text = Files.readString(file, StandardCharsets.UTF_8).strip();
                out.append("\n#### ").append(workspace.relativize(file).toString().replace('\\', '/')).append('\n')
                    .append(clip(text, MAX_RULE_FILE_CHARS)).append('\n');
            } catch (IOException e) {
                log.debug("读取规则文件 {} 失败: {}", file, e.getMessage());
            }
        }
        return out.toString().strip();
    }

    private void collectRuleDirectoryFiles(Path rulesDir, List<Path> target) {
        if (!Files.isDirectory(rulesDir)) return;
        try (Stream<Path> stream = Files.list(rulesDir)) {
            stream.filter(Files::isRegularFile).sorted().forEach(target::add);
        } catch (IOException e) {
            log.debug("读取规则目录 {} 失败: {}", rulesDir, e.getMessage());
        }
    }

    /** 先按会话编号精确找，找不到再搜索或列出其他最近的会话。 */
    private String resolveRecentHistory(String currentSessionId, String queryOrId) {
        if (sessions == null) return null;
        Session exact = (queryOrId != null && !queryOrId.isBlank()) ? sessions.find(queryOrId).orElse(null) : null;
        if (exact != null) return formatSessionSummary(exact);
        // 没给搜索词时排除当前会话和旁路问答，避免把眼前的对话又引回来。
        List<Session> matches = library != null && queryOrId != null && !queryOrId.isBlank()
            ? library.searchSessions(queryOrId, null, MAX_HISTORY_MATCHES)
            : sessions.list().stream().filter(s -> !s.isSide() && !s.id().equals(currentSessionId))
                .limit(MAX_HISTORY_MATCHES).toList();
        if (matches.isEmpty()) {
            return "### @history\n（未找到匹配的历史对话：" + (queryOrId == null ? "" : queryOrId) + "）";
        }
        StringBuilder out = new StringBuilder("### @history（历史对话精炼摘要）\n");
        for (Session matched : matches) {
            out.append('\n').append(formatSessionSummary(matched)).append('\n');
        }
        return out.toString().strip();
    }

    /** 给 @diff 提供按文件汇总的未提交改动，方便模型按需再看具体内容。 */
    private String resolveDiff(Path workspace) {
        if (changes == null || workspace == null) {
            return null;
        }
        ChangeService.ChangeReport report = changes.inspect(workspace);
        if (!report.gitRepository() || report.files().isEmpty()) {
            return "### @diff\n（当前工作区暂无未提交改动）";
        }
        StringBuilder out = new StringBuilder("### @diff（当前未提交改动）\n");
        // 大批修改只取前面一部分，保留每个文件增删了多少行。
        for (ChangeService.FileChange file : report.files().stream().limit(MAX_DIFF_FILES).toList()) {
            out.append("- ").append(file.status()).append(' ').append(file.path()).append(" (+").append(file.added())
                .append(" -").append(file.removed()).append(")\n");
        }
        return out.toString().strip();
    }

    /** 按出现顺序去重，句末标点不算在引用名里。 */
    private static Set<String> extractTokens(String raw) {
        Set<String> tokens = new LinkedHashSet<>();
        Matcher matcher = MENTION_PATTERN.matcher(raw);
        while (matcher.find()) {
            String candidate = TRAILING_PUNCTUATION.matcher(matcher.group(1)).replaceAll("");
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

    /** 只检查文件开头有没有零字节，尽早跳过疑似二进制内容。 */
    private static boolean looksBinary(byte[] bytes) {
        int limit = Math.min(bytes.length, BINARY_PROBE_BYTES);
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
