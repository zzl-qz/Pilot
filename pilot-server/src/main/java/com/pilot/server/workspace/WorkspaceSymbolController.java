package com.pilot.server.workspace;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import com.pilot.core.session.SessionService;
import com.pilot.core.session.model.Session;
import com.pilot.core.util.FileNames;
import com.pilot.kit.util.Checks;
import com.pilot.server.config.AgentProperties;
import com.pilot.server.session.lookup.SessionLookup;

import lombok.extern.slf4j.Slf4j;

/**
 * 工作区代码符号索引与规则文件清单接口，为输入框 @symbol: 与 @rules: 子选择器提供异步数据源。
 */
@RestController
@RequestMapping("/api/sessions/{id}")
@Slf4j
public class WorkspaceSymbolController {

    private static final Set<String> SOURCE_EXTENSIONS =
        Set.of("java", "ts", "tsx", "js", "jsx", "py", "go", "rs", "kt");
    private static final int MAX_FILES_SCANNED = 600; // 单次符号检索最多扫描的源文件数
    private static final long MAX_FILE_BYTES = 256L * 1024L; // 单文件最大读取字节数
    private static final int MAX_SYMBOLS_LIMIT = 50; // 返回符号条数上限

    private static final Pattern TYPE_DECL = Pattern.compile(
        "^\\s*(?:export\\s+)?(?:default\\s+)?(?:public|private|protected|internal|open|sealed|abstract|final|static|data|pub)?\\s*"
            + "(?:(?:abstract|final|static|sealed|non-sealed|data|open|pub(?:\\([^)]*\\))?)\\s++)*+"
            + "(class|interface|record|enum|struct|trait)\\s+([A-Za-z_$][A-Za-z0-9_$]*)");
    private static final Pattern FUNC_DECL =
        Pattern.compile("^\\s*(?:export\\s+)?(?:default\\s+)?(?:async\\s+)?(?:pub(?:\\([^)]*\\))?\\s+)?(?:suspend\\s+)?"
            + "(function|def|func|fn|fun)\\s+(?:\\([^)]*\\)\\s+)?([A-Za-z_$][A-Za-z0-9_$]*)\\s*(?:<[^>]*>)?\\s*\\(");
    private static final Pattern ARROW_DECL = Pattern.compile(
        "^\\s*(?:export\\s+)?const\\s+([A-Za-z_$][A-Za-z0-9_$]*)\\s*(?::[^=]+)?=\\s*(?:async\\s+)?\\([^)]*\\)\\s*=>");
    private static final Pattern MD_HEADING = Pattern.compile("^(#{1,3})\\s+(.+?)\\s*$");

    private final SessionService sessions; // 会话查询服务
    private final AgentProperties properties; // 默认工作区配置

    public WorkspaceSymbolController(SessionService sessions, AgentProperties properties) {
        this.sessions = Checks.isNotNull(sessions, "sessions 不能为空");
        this.properties = Checks.isNotNull(properties, "properties 不能为空");
    }

    public record SymbolEntry(String name, String kind, String path, int line) {
    }

    public record RuleEntry(String id, String path, String label, String kind, int line, String excerpt) {
    }

    /** 给输入框提供代码名称候选，优先列出开头就匹配的名称。 */
    @GetMapping("/files/symbols")
    public List<SymbolEntry> symbols(@PathVariable String id, @RequestParam(defaultValue = "") String q,
        @RequestParam(defaultValue = "20") int limit) {
        Path root = resolveWorkspace(id);
        if (root == null || !Files.isDirectory(root)) {
            return List.of();
        }
        int max = Math.max(1, Math.min(MAX_SYMBOLS_LIMIT, limit));
        String needle = q == null ? "" : q.strip().toLowerCase(Locale.ROOT);
        List<SymbolEntry> prefixHits = new ArrayList<>();
        List<SymbolEntry> subHits = new ArrayList<>();
        List<String> flatFiles = SessionFilesController.flatWorkspace(root, MAX_FILES_SCANNED).files();
        for (String rel : flatFiles) {
            Path file = root.resolve(rel);
            // 目录里不只有源文件，跳过不支持的文件和软链接。
            if (!SOURCE_EXTENSIONS.contains(FileNames.extension(file)) || Files.isSymbolicLink(file)) {
                continue;
            }
            scanFileSymbols(file, rel, needle, prefixHits, subHits, max * 2);
            // 开头匹配的已经够用就不用继续找，最后再用部分匹配的结果补空位。
            if (prefixHits.size() >= max) {
                break;
            }
        }
        List<SymbolEntry> merged = new ArrayList<>(prefixHits);
        merged.addAll(subHits);
        return List.copyOf(merged.subList(0, Math.min(max, merged.size())));
    }

    /** 规则可以按路径、标题或摘录查找，没输入关键词时返回整个候选列表。 */
    @GetMapping("/rules/list")
    public List<RuleEntry> rules(@PathVariable String id, @RequestParam(defaultValue = "") String q) {
        Path root = resolveWorkspace(id);
        if (root == null || !Files.isDirectory(root)) {
            return List.of();
        }
        String needle = q == null ? "" : q.strip().toLowerCase(Locale.ROOT);
        List<RuleEntry> entries = new ArrayList<>();
        // 先看项目根目录的约定，再列两个规则目录下的文件。
        for (String name : List.of("AGENTS.md", "CLAUDE.md")) {
            Path file = root.resolve(name);
            if (Files.isRegularFile(file) && !Files.isSymbolicLink(file)) {
                // 主约定还可以按章节引用，其他文件只列文件名。
                addRuleFile(root, file, "AGENTS.md".equals(name), entries);
            }
        }
        collectRuleDirectory(root, root.resolve(".pilot").resolve("rules"), entries);
        collectRuleDirectory(root, root.resolve(".cursor").resolve("rules"), entries);
        if (needle.isEmpty()) {
            return List.copyOf(entries);
        }
        return entries.stream()
            .filter(entry -> entry.path().toLowerCase(Locale.ROOT).contains(needle)
                || entry.label().toLowerCase(Locale.ROOT).contains(needle)
                || entry.excerpt().toLowerCase(Locale.ROOT).contains(needle))
            .toList();
    }

    /** 单个规则目录不可读时仍允许查看其他来源的规则。 */
    private static void collectRuleDirectory(Path root, Path dir, List<RuleEntry> out) {
        if (!Files.isDirectory(dir) || Files.isSymbolicLink(dir)) {
            return;
        }
        try (Stream<Path> stream = Files.list(dir)) {
            List<Path> files = stream.filter(p -> Files.isRegularFile(p) && !Files.isSymbolicLink(p))
                .sorted(Comparator.comparing(p -> p.getFileName().toString().toLowerCase(Locale.ROOT))).toList();
            for (Path file : files) {
                addRuleFile(root, file, false, out);
            }
        } catch (IOException e) {
            log.debug("读取规则目录 {} 跳过: {}", dir, e.getMessage());
        }
    }

    /** 把文件名和第一行有效文字放进候选列表，方便辨认要引用哪条规则。 */
    private static void addRuleFile(Path root, Path file, boolean extractHeadings, List<RuleEntry> out) {
        String rel = root.relativize(file).toString().replace('\\', '/');
        String fileName = file.getFileName().toString();
        try {
            // 大文件也保留入口，但不为生成一段摘录读完整个文件。
            if (Files.size(file) > MAX_FILE_BYTES) {
                out.add(new RuleEntry(rel, rel, fileName, "file", 1, "规则文件"));
                return;
            }
            List<String> lines = Files.readAllLines(file, StandardCharsets.UTF_8);
            String excerpt = lines.stream().map(String::strip).filter(l -> !l.isEmpty()).findFirst().orElse("规则文件");
            out.add(new RuleEntry(rel, rel, fileName, "file", 1, clip(excerpt, 90)));
            if (!extractHeadings) return;
            appendMarkdownHeadings(rel, lines, out);
        } catch (IOException e) {
            log.debug("读取规则文件 {} 跳过: {}", file, e.getMessage());
        }
    }

    /** 把标题和实际行号一起记下，选中章节时能直接跳到对应位置。 */
    private static void appendMarkdownHeadings(String rel, List<String> lines, List<RuleEntry> out) {
        for (int i = 0; i < lines.size(); i++) {
            Matcher heading = MD_HEADING.matcher(lines.get(i));
            if (!heading.matches()) continue;
            String title = heading.group(2).strip();
            out.add(new RuleEntry(rel + "#" + title, rel, title, "heading", i + 1, "AGENTS.md 章节"));
        }
    }

    /** 逐行找代码声明，区分名称开头匹配和中间包含关键词。 */
    private static void scanFileSymbols(Path file, String relPath, String needle, List<SymbolEntry> prefixHits,
        List<SymbolEntry> subHits, int cap) {
        List<String> lines;
        try {
            // 大文件或临时读不到的文件直接略过，继续找下一个文件。
            if (Files.size(file) > MAX_FILE_BYTES) return;
            lines = Files.readAllLines(file, StandardCharsets.UTF_8);
        } catch (IOException e) {
            log.debug("扫描文件符号 {} 跳过: {}", relPath, e.getMessage());
            return;
        }
        for (int i = 0; i < lines.size() && prefixHits.size() + subHits.size() < cap; i++) {
            // 编辑器显示的行号从 1 开始，不能直接用列表下标。
            SymbolEntry symbol = matchSymbol(lines.get(i), relPath, i + 1);
            if (symbol == null) continue;
            if (needle.isEmpty() || symbol.name().toLowerCase(Locale.ROOT).startsWith(needle)) {
                prefixHits.add(symbol);
            } else if (symbol.name().toLowerCase(Locale.ROOT).contains(needle)) {
                subHits.add(symbol);
            }
        }
    }

    /** 每行只取第一个识别出的声明，保留对应的源码位置。 */
    private static SymbolEntry matchSymbol(String line, String relPath, int lineNo) {
        Matcher type = TYPE_DECL.matcher(line);
        if (type.find()) {
            return new SymbolEntry(type.group(2), type.group(1), relPath, lineNo);
        }
        Matcher func = FUNC_DECL.matcher(line);
        if (func.find()) {
            return new SymbolEntry(func.group(2), func.group(1), relPath, lineNo);
        }
        // 箭头函数的名称在赋值号前面，得和普通函数声明分开找。
        Matcher arrow = ARROW_DECL.matcher(line);
        if (arrow.find()) {
            return new SymbolEntry(arrow.group(1), "const", relPath, lineNo);
        }
        return null;
    }

    private Path resolveWorkspace(String sessionId) {
        Session session = SessionLookup.require(sessions, sessionId);
        String ws =
            session.workspace() == null || session.workspace().isBlank() ? properties.workspace() : session.workspace();
        return ws == null || ws.isBlank() ? null : Path.of(ws).toAbsolutePath().normalize();
    }

    private static String clip(String text, int max) {
        return text.length() <= max ? text : text.substring(0, Math.max(1, max - 1)) + "…";
    }
}
