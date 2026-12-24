package com.pilot.server.workspace;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.function.Supplier;
import java.util.stream.Stream;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import com.pilot.core.session.SessionService;
import com.pilot.core.session.model.Session;
import com.pilot.core.util.Texts;
import com.pilot.kit.util.Checks;
import com.pilot.server.config.AgentProperties;
import com.pilot.server.session.lookup.SessionLookup;

/**
 * 会话与工作区项目说明接口：读写工作区根目录 AGENTS.md，并只读汇总 .pilot/rules/*.md。
 */
@RestController
@RequestMapping("/api")
public class ProjectInstructionsController {

    private static final int MAX_RULES_FILES = 50; // 面板最多展示的规则文件数量
    private static final int MAX_RULES_DEPTH = 4; // 规则目录扫描最大深度
    private static final int RULE_PREVIEW_READ_CHARS = 240; // 单条规则摘要最大预读字符数
    private static final int RULE_PREVIEW_CHARS = 120; // 单条规则摘要展示最大字符数

    private final SessionService sessions; // 会话查询服务
    private final WorkspaceService workspaceService; // 工作区路径校验服务
    private final AgentProperties properties; // 默认工作区配置
    private WorkspaceLockPort runs; // 可选工作区写锁端口

    @Autowired
    public ProjectInstructionsController(SessionService sessions, WorkspaceService workspaceService,
        AgentProperties properties) {
        this.sessions = Checks.isNotNull(sessions, "sessions 不能为空");
        this.workspaceService = Checks.isNotNull(workspaceService, "workspaceService 不能为空");
        this.properties = Checks.isNotNull(properties, "properties 不能为空");
    }

    @Autowired(required = false)
    void setRuns(WorkspaceLockPort runs) {
        this.runs = runs;
    }

    /** 读取指定会话工作区的 AGENTS.md 与 .pilot/rules 摘要。 */
    @GetMapping("/sessions/{id}/instructions")
    public InstructionsPayload sessionInstructions(@PathVariable String id) {
        return readPayload(resolveSessionWorkspace(id));
    }

    /** 保存或清空指定会话工作区根目录的 AGENTS.md。 */
    @PutMapping("/sessions/{id}/instructions")
    public InstructionsPayload saveSessionInstructions(@PathVariable String id,
        @RequestBody(required = false) SaveInstructionsRequest request) {
        return writePayload(resolveSessionWorkspace(id), request == null ? "" : request.content());
    }

    /** 读取显式工作区目录的 AGENTS.md 与 .pilot/rules 摘要。 */
    @GetMapping("/workspaces/instructions")
    public InstructionsPayload workspaceInstructions(@RequestParam String workspace) {
        return readPayload(resolveExplicitWorkspace(workspace));
    }

    /** 保存或清空显式工作区根目录的 AGENTS.md。 */
    @PutMapping("/workspaces/instructions")
    public InstructionsPayload saveWorkspaceInstructions(@RequestParam String workspace,
        @RequestBody(required = false) SaveInstructionsRequest request) {
        return writePayload(resolveExplicitWorkspace(workspace), request == null ? "" : request.content());
    }

    /** 单独告诉页面文件是否存在，别把空文件和还没创建混为一谈。 */
    private InstructionsPayload readPayload(Path workspaceRoot) {
        Path agentsPath = ProjectRulesFile.path(workspaceRoot);
        boolean exists = Files.isRegularFile(agentsPath, LinkOption.NOFOLLOW_LINKS);
        ProjectRulesFile.Preview preview;
        try {
            preview = ProjectRulesFile.read(agentsPath);
        } catch (IOException e) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "读取 AGENTS.md 失败：" + e.getMessage());
        }
        List<RuleFileSummary> rules = collectRuleSummaries(workspaceRoot);
        return new InstructionsPayload(workspaceRoot.toString(), "AGENTS.md", exists, preview.text(),
            preview.truncated(), ProjectRulesFile.MAX_CHARS, rules);
    }

    /** 保存工作区根目录的 AGENTS.md，清空内容表示删除这份约定。 */
    private InstructionsPayload writePayload(Path workspaceRoot, String content) {
        return withWorkspaceLock(workspaceRoot, () -> {
            Path agentsPath = ProjectRulesFile.path(workspaceRoot);
            // 不要沿着软链接写到用户没选中的文件里。
            Checks.isTrue(!Files.isSymbolicLink(agentsPath),
                () -> new ResponseStatusException(HttpStatus.BAD_REQUEST, "AGENTS.md 是符号链接，请在仓库中直接修改"));
            try {
                Path realRoot = workspaceRoot.toRealPath();
                if (Files.exists(agentsPath, LinkOption.NOFOLLOW_LINKS)) {
                    Checks.isTrue(agentsPath.toRealPath().startsWith(realRoot),
                        () -> new ResponseStatusException(HttpStatus.BAD_REQUEST, "AGENTS.md 路径越界工作区"));
                }
            } catch (IOException e) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "校验 AGENTS.md 路径失败：" + e.getMessage());
            }

            // 不同系统传来的换行先统一，只有空白的内容按清空处理。
            String body = content == null ? "" : content.replace("\r\n", "\n").replace('\r', '\n');
            if (body.strip().isEmpty()) {
                try {
                    Files.deleteIfExists(agentsPath);
                } catch (IOException e) {
                    throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "删除 AGENTS.md 失败：" + e.getMessage());
                }
                return readPayload(workspaceRoot);
            }
            // 保存上限和模型能读到的长度保持一致，免得用户以为后半段也生效了。
            Checks.isTrue(body.length() <= ProjectRulesFile.MAX_CHARS,
                () -> new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "AGENTS.md 最多 " + ProjectRulesFile.MAX_CHARS + " 字，这和模型读到的上限一致"));
            try {
                Files.writeString(agentsPath, body, StandardCharsets.UTF_8, StandardOpenOption.CREATE,
                    StandardOpenOption.TRUNCATE_EXISTING, LinkOption.NOFOLLOW_LINKS);
            } catch (IOException e) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "写入 AGENTS.md 失败：" + e.getMessage());
            }
            // 写完重新读取，把磁盘上实际生效的内容返回给编辑器。
            return readPayload(workspaceRoot);
        });
    }

    /** 列出工作区的附加规则，规则目录不可用时仍能编辑主文件。 */
    private List<RuleFileSummary> collectRuleSummaries(Path workspaceRoot) {
        Path rulesDir = workspaceRoot.resolve(".pilot").resolve("rules");
        if (!Files.isDirectory(rulesDir, LinkOption.NOFOLLOW_LINKS)) {
            return List.of();
        }
        Path realRoot;
        Path realRulesDir;
        try {
            // 即使规则目录本身不是链接，上层目录也可能把它带到项目外。
            realRoot = workspaceRoot.toRealPath();
            realRulesDir = rulesDir.toRealPath();
        } catch (IOException ignored) {
            return List.of();
        }
        if (!realRulesDir.startsWith(realRoot)) {
            return List.of();
        }
        List<RuleFileSummary> summaries = new ArrayList<>();
        for (Path candidate : listRuleCandidates(workspaceRoot, rulesDir)) {
            // 限制的是成功读出的规则数，读不了的文件不占名额。
            if (summaries.size() >= MAX_RULES_FILES) break;
            RuleFileSummary summary = readRuleSummary(workspaceRoot, rulesDir, realRulesDir, candidate);
            if (summary != null) summaries.add(summary);
        }
        return List.copyOf(summaries);
    }

    /** 按固定顺序列出规定深度内的候选文件，避免面板刷新后顺序变化。 */
    private static List<Path> listRuleCandidates(Path workspaceRoot, Path rulesDir) {
        try (Stream<Path> walk = Files.walk(rulesDir, MAX_RULES_DEPTH)) {
            return walk.filter(p -> !Files.isSymbolicLink(p) && Files.isRegularFile(p, LinkOption.NOFOLLOW_LINKS))
                .filter(p -> p.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".md"))
                .sorted(Comparator.comparing(p -> workspaceRoot.relativize(p).toString().replace('\\', '/'))).toList();
        } catch (IOException ignored) {
            return List.of();
        }
    }

    /** 逐个确认实际路径还在规则目录里，单个文件异常不影响其他规则。 */
    private static RuleFileSummary readRuleSummary(Path workspaceRoot, Path rulesDir, Path realRulesDir,
        Path candidate) {
        try {
            if (!candidate.toRealPath().startsWith(realRulesDir)) return null;
            String relPath = workspaceRoot.relativize(candidate).toString().replace('\\', '/');
            String ruleName = rulesDir.relativize(candidate).toString().replace('\\', '/');
            long size = Files.size(candidate);
            String preview =
                Texts.oneLine(ProjectRulesFile.read(candidate, RULE_PREVIEW_READ_CHARS).text(), RULE_PREVIEW_CHARS);
            return new RuleFileSummary(ruleName, relPath, size, preview);
        } catch (IOException ignored) {
            // 单条规则文件不可读时不阻断面板加载
            return null;
        }
    }

    /** 从会话里找要编辑的工作区，没绑目录时再用默认设置。 */
    private Path resolveSessionWorkspace(String id) {
        Session session = SessionLookup.require(sessions, id);
        String raw =
            session.workspace() == null || session.workspace().isBlank() ? properties.workspace() : session.workspace();
        return resolveExplicitWorkspace(raw);
    }

    private Path resolveExplicitWorkspace(String workspace) {
        try {
            return workspaceService.requireDirectory(workspace);
        } catch (IllegalArgumentException e) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, e.getMessage());
        }
    }

    /** 把检查、保存和重新读取放在同一次工作区占用里，失败也要放开。 */
    private <T> T withWorkspaceLock(Path root, Supplier<T> action) {
        if (runs == null) {
            return action.get();
        }
        String op = "instructions_" + UUID.randomUUID();
        Checks.isTrue(runs.lockWorkspace(op, root), () -> new ResponseStatusException(HttpStatus.CONFLICT,
            "工作区有任务正在运行，请等待结束后再修改项目说明" + runs.workspaceOccupant(root).map(owner -> "（当前占用：" + owner + "）").orElse("")));
        try {
            return action.get();
        } finally {
            runs.abandon(op);
        }
    }

    public record RuleFileSummary(String name, String path, long size, String preview) {
    }

    public record InstructionsPayload(String workspace, String path, boolean exists, String content, boolean truncated,
        int maxChars, List<RuleFileSummary> rules) {
    }

    public record SaveInstructionsRequest(String content) {
    }
}
