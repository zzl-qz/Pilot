package com.pilot.server.agent;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeoutException;
import java.util.function.BooleanSupplier;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import com.pilot.core.exec.ProcessSupport;
import com.pilot.core.lint.ProjectLint;
import com.pilot.core.message.Message;
import com.pilot.core.nativebridge.PilotNativeGit;
import com.pilot.core.prompt.PromptLibrary;
import com.pilot.core.tool.code.RepoMapBuilder;
import com.pilot.core.util.Sha256;
import com.pilot.core.workspace.PathValidator;
import com.pilot.kit.util.Checks;
import com.pilot.server.config.AgentProperties;
import com.pilot.server.tool.WorkspaceToolFactory;

import lombok.Getter;
import lombok.extern.slf4j.Slf4j;

/**
 * 采集工作区状态，并在状态实质变化时把仓库快照注入运行历史。
 * 快照以 user 消息保存以避免动态 Git 状态破坏 system 前缀缓存，正文按工作区指纹落盘复用。
 */
@Slf4j
class RepositoryContext {

    private static final PromptLibrary PROMPTS = PromptLibrary.standard(); // 标准仓库摘要模板库
    private static final int MAX_TREE_ENTRIES = 30; // 详细模式下顶层目录展示上限
    private static final int MAX_GIT_CHANGES = 12; // 详细模式下未提交改动展示上限
    private static final int COMPACT_REPO_MAP_CHARS = 2_000; // 紧凑 Repo Map 字符上限
    private static final long GIT_TIMEOUT_MS = 2_000L; // 单次 git 探测超时（毫秒）
    private static final int MAX_GIT_OUTPUT_BYTES = 256 * 1024; // git 输出截断上限
    private static final String NON_GIT = "<no-git>"; // 非 Git 工作区指纹标记
    private static final String BRIEF_HEADER_PREFIX = "## 仓库现状"; // 历史摘要识别前缀
    private static final String REPO_MAP_HEADER_PREFIX = "# Repo Map ("; // 紧凑 Repo Map 标题前缀
    private static final Pattern VOLATILE_GIT_COUNT =
        Pattern.compile("，(?:工作区干净|(?:有 )?\\d+ 个文件未提交[：:]?(?:\\n- [^\\n]*+)*+)");
    private static final Set<String> IGNORED_ENTRIES = Set.of(".git", ".pilot", ".idea", ".vscode", ".gradle", ".venv",
        "__pycache__", "node_modules", "target", "build", "dist", "out");

    private final AgentProperties properties; // Agent 配置项（控制摘要开关与详略程度）
    private final WorkspaceToolFactory toolFactory; // 工作区路径解析器
    private final RepositoryBriefCache repositoryBriefs; // 跨会话仓库摘要磁盘缓存
    private final BooleanSupplier lintGateEnabled; // 规范收尾门禁实时开关读取器
    private final Function<Path, String> compactRepoMapProvider; // 确定性紧凑 Repo Map 生成函数
    private final Map<String, String> sessionBriefs = new ConcurrentHashMap<>(); // 会话级已注入指纹表

    RepositoryContext(AgentProperties properties, WorkspaceToolFactory toolFactory,
        RepositoryBriefCache repositoryBriefs) {
        this(properties, toolFactory, repositoryBriefs,
            Checks.isNotNull(properties, "properties 不能为空")::lintGateEnabledValue,
            RepositoryContext::compactRepoMap);
    }

    RepositoryContext(AgentProperties properties, WorkspaceToolFactory toolFactory,
        RepositoryBriefCache repositoryBriefs, BooleanSupplier lintGateEnabled) {
        this(properties, toolFactory, repositoryBriefs, lintGateEnabled, RepositoryContext::compactRepoMap);
    }

    RepositoryContext(AgentProperties properties, WorkspaceToolFactory toolFactory,
        RepositoryBriefCache repositoryBriefs, BooleanSupplier lintGateEnabled,
        Function<Path, String> compactRepoMapProvider) {
        this.properties = Checks.isNotNull(properties, "properties 不能为空");
        this.toolFactory = Checks.isNotNull(toolFactory, "toolFactory 不能为空");
        this.repositoryBriefs = Checks.isNotNull(repositoryBriefs, "repositoryBriefs 不能为空");
        this.lintGateEnabled = lintGateEnabled == null ? this.properties::lintGateEnabledValue : lintGateEnabled;
        this.compactRepoMapProvider =
            compactRepoMapProvider == null ? RepositoryContext::compactRepoMap : compactRepoMapProvider;
    }

    List<Message> withRepositoryBrief(List<Message> history, String workspace, String sessionId) {
        if (!properties.repositoryBriefEnabled()) {
            return history;
        }
        Path root;
        try {
            root = toolFactory.resolve(workspace);
        } catch (RuntimeException e) {
            return history;
        }
        if (!Files.isDirectory(root)) {
            return history;
        }

        // 1. 先比对会话内稳定指纹（不含易变的未提交文件数），未变化直接复用原历史
        boolean lintEnabled = lintGateEnabled.getAsBoolean();
        RepoState state = repoState(root);
        String fingerprint = sessionFingerprint(root, state, lintEnabled);
        if (fingerprint.equals(sessionBriefs.get(sessionId))) {
            return history;
        }

        // 2. 生成或从磁盘缓存读取最新仓库现状
        String brief = repositoryBrief(root, state, lintEnabled);
        if (brief.isEmpty()) {
            return history;
        }

        // 3. 服务重启后内存指纹为空：检查历史中是否已有结构等价快照，避免重复追加破坏 KV 前缀缓存
        String latestExisting = latestBriefInHistory(history);
        if (latestExisting != null && sameStructuralBrief(latestExisting, brief)) {
            sessionBriefs.put(sessionId, fingerprint);
            return history;
        }
        sessionBriefs.put(sessionId, fingerprint);
        List<Message> seeded = new ArrayList<>(history);
        seeded.add(Message.user(brief));
        return List.copyOf(seeded);
    }

    static String buildHint(Path root, boolean windows, Predicate<String> commandExists) {
        return RepositoryContextBuildHints.buildHint(root, windows, commandExists);
    }

    static List<Path> discoverNodeSubprojects(Path root) {
        return MonorepoWorkspaceScanner.discoverNodeSubprojects(root);
    }

    static List<String> extractKeyPackageScripts(Path packageJson) {
        return MonorepoWorkspaceScanner.extractKeyPackageScripts(packageJson);
    }

    static List<String> extractKeyPackageScripts(Path packageJson, int maxCount) {
        return MonorepoWorkspaceScanner.extractKeyPackageScripts(packageJson, maxCount);
    }

    static boolean isCommandOnPath(String command, String pathEnv, String homeDir, boolean windows) {
        return RepositoryContextBuildHints.isCommandOnPath(command, pathEnv, homeDir, windows);
    }

    private static String latestBriefInHistory(List<Message> history) {
        if (history == null || history.isEmpty()) {
            return null;
        }
        for (int i = history.size() - 1; i >= 0; i--) {
            Message msg = history.get(i);
            if ("user".equals(msg.role()) && msg.content() != null
                && msg.content().stripLeading().startsWith(BRIEF_HEADER_PREFIX)) {
                return msg.content().strip();
            }
        }
        return null;
    }

    /** 忽略未提交文件数与代码骨架增量漂移，仅在分支、构建方式或规范门禁实质变化时重注。 */
    private static boolean sameStructuralBrief(String existing, String candidate) {
        if (existing.equals(candidate)) {
            return true;
        }
        return normalizeVolatileGitCount(stripCompactRepoMap(existing))
            .equals(normalizeVolatileGitCount(stripCompactRepoMap(candidate)));
    }

    private static String stripCompactRepoMap(String brief) {
        int idx = brief.indexOf("\n\n" + REPO_MAP_HEADER_PREFIX);
        return idx < 0 ? brief : brief.substring(0, idx);
    }

    private static String normalizeVolatileGitCount(String brief) {
        return VOLATILE_GIT_COUNT.matcher(brief).replaceAll("");
    }

    /** 按轻量元数据指纹先查磁盘缓存，命中时直接跳过目录遍历与 Repo Map 扫描。 */
    private String repositoryBrief(Path root, RepoState state, boolean lintEnabled) {
        boolean detailed = properties.repositoryBriefDetailed();
        String key = RepositoryBriefCache.key(root);
        String manifestSig = MonorepoWorkspaceScanner.manifestMtimeSignature(root, detailed);
        String fingerprint = Sha256.hex(state.getBranch() + "\u0000" + state.getHead() + "\u0000" + state.getStatus()
            + "\u0000" + detailed + "\u0000" + lintEnabled + "\u0000" + manifestSig);
        String cached = repositoryBriefs.cached(key, fingerprint);
        if (cached != null) {
            return cached;
        }
        String tree = detailed ? workspaceTree(root) : "";
        String build = RepositoryContextBuildHints.buildHint(root);
        String repoMap = compactRepoMapProvider.apply(root);
        try {
            String base = PROMPTS.render(detailed ? "context/repository" : "context/repository-brief", Map.of("tree",
                tree, "git", gitState(state, detailed), "build", build, "lint", lintNote(root, lintEnabled))).strip();
            String text = repoMap.isEmpty() ? base : base + "\n\n" + repoMap;
            repositoryBriefs.store(key, fingerprint, text);
            return text;
        } catch (RuntimeException e) {
            log.debug("生成仓库摘要失败", e);
            return "";
        }
    }

    private static String compactRepoMap(Path root) {
        try {
            String map = new RepoMapBuilder(new PathValidator(root)).buildCompactMap(COMPACT_REPO_MAP_CHARS);
            if (map == null || map.isBlank() || map.startsWith("ERROR:")) {
                return "";
            }
            return hasSubstantialRepoMap(map) ? map.strip() : "";
        } catch (RuntimeException e) {
            log.debug("生成紧凑 Repo Map 失败", e);
            return "";
        }
    }

    /** 单文件/空仓库保持极简，仅在具备多模块/入口/路由/前端信号或至少 2 个核心符号文件时附带 Repo Map。 */
    private static boolean hasSubstantialRepoMap(String map) {
        if (map.contains("\nModules:") || map.contains("\nEntrypoints:") || map.contains("\nRoutes:")
            || map.contains("\nFrontend:")) {
            return true;
        }
        int coreIdx = map.indexOf("\nCore Symbols:");
        if (coreIdx < 0) {
            return false;
        }
        int lines = 0;
        int pos = coreIdx + "\nCore Symbols:".length();
        while (pos < map.length()) {
            int nl = map.indexOf('\n', pos);
            int end = nl < 0 ? map.length() : nl;
            if (end > pos && !map.substring(pos, end).isBlank()) {
                lines++;
                if (lines >= 2) {
                    return true;
                }
            }
            if (nl < 0) {
                break;
            }
            pos = nl + 1;
        }
        return false;
    }

    private static RepoState repoState(Path root) {
        if (!Files.exists(root.resolve(".git"), LinkOption.NOFOLLOW_LINKS)) {
            return new RepoState(false, NON_GIT, null, "");
        }
        String status = runGit(root, "status", "--porcelain=v1", "-uall");
        var nativeRepo = PilotNativeGit.repoInfo(root).filter(PilotNativeGit.RepoInfo::gitRepo);
        if (nativeRepo.isPresent()) {
            PilotNativeGit.RepoInfo info = nativeRepo.get();
            String head = info.headSha() == null ? "" : info.headSha().strip();
            return new RepoState(true, formatNativeBranch(info), status, head);
        }
        String head = runGit(root, "rev-parse", "HEAD");
        return new RepoState(true, branchName(root), status, head == null ? "" : head.strip());
    }

    private static String formatNativeBranch(PilotNativeGit.RepoInfo info) {
        if (!info.detached() && info.branch() != null && !info.branch().isBlank()) {
            return info.branch().strip();
        }
        if (info.detached()) {
            String sha = info.headSha() == null ? "" : info.headSha().strip();
            if (!sha.isEmpty()) {
                return "detached@" + sha.substring(0, Math.min(7, sha.length()));
            }
            return "detached";
        }
        return "unknown";
    }

    private static String sessionFingerprint(Path root, RepoState state, boolean lintEnabled) {
        String manifestSig = MonorepoWorkspaceScanner.manifestMtimeSignature(root, false);
        if (!state.isGit()) {
            return NON_GIT + "\u0000" + manifestSig + "\u0000" + lintEnabled;
        }
        // 不把易变的 dirty 文件数纳入会话指纹，仅在分支、HEAD、门禁或清单变更时刷新
        return state.getBranch() + "\u0000" + state.getHead() + "\u0000" + manifestSig + "\u0000" + lintEnabled;
    }

    private String lintNote(Path root, boolean lintEnabled) {
        if (!lintEnabled) {
            try {
                ProjectLint lint = ProjectLint.discover(root);
                if (lint.ready()) {
                    if (lint.isMutating()) {
                        return lint.source() + "：`" + lint.command() + "`（含自动写入参数，勿对未改文件全仓执行，仅按需做只读检查）";
                    }
                    return lint.source() + "：`" + lint.command() + "`（自动收尾门禁默认关闭，改代码后按需自跑）";
                }
            } catch (RuntimeException ignored) {
                // 探测失败时简明降级，不影响主流程
            }
            return "未开启自动收尾门禁";
        }
        try {
            ProjectLint lint = ProjectLint.discover(root);
            if (!lint.ready()) {
                return properties.shallowLintEnabledValue() ? "未发现仓库自己的 lint。将使用内置通用检查，只看裸数字和重复字符串"
                    : "未发现仓库自己的 lint（已开启严格收尾门禁，改代码后请跑测试或构建验证）";
            }
            if (lint.isMutating()) {
                return lint.source() + "：`" + lint.command() + "`（含自动写入参数，自动门禁不执行改写，请仅做只读 lint/类型检查）";
            }
            return lint.source() + "：`" + lint.command() + "`。运行开始后命令和规则文件会被锁定，模型不能关闭或改掉。";
        } catch (RuntimeException e) {
            return "lint 发现失败，收尾时会再试一次";
        }
    }

    private static String workspaceTree(Path root) {
        List<String> names;
        try {
            names = topEntries(root);
        } catch (IOException e) {
            return "（读取目录失败）";
        }
        if (names.isEmpty()) {
            return "（空目录）";
        }
        boolean truncated = names.size() > MAX_TREE_ENTRIES;
        String listed =
            names.stream().limit(MAX_TREE_ENTRIES).map(name -> "- " + name).collect(Collectors.joining("\n"));
        return truncated ? listed + "\n- …（其余条目省略）" : listed;
    }

    private static List<String> topEntries(Path root) throws IOException {
        try (Stream<Path> entries = Files.list(root)) {
            return entries.map(path -> {
                String name = path.getFileName().toString();
                return Files.isDirectory(path) ? name + "/" : name;
            }).filter(
                name -> !IGNORED_ENTRIES.contains(name.endsWith("/") ? name.substring(0, name.length() - 1) : name))
                .sorted().toList();
        }
    }

    private static String gitState(RepoState state, boolean detailed) {
        if (state.getStatus() == null) {
            return state.isGit() ? "分支 `" + state.getBranch() + "`（无法读取未提交改动）" : "不是 git 仓库";
        }
        List<String> lines = state.getStatus().lines().filter(line -> !line.isBlank()).toList();
        if (lines.isEmpty()) {
            return "分支 `" + state.getBranch() + "`，工作区干净";
        }
        if (!detailed) {
            return "分支 `" + state.getBranch() + "`，" + lines.size() + " 个文件未提交";
        }
        String listed =
            lines.stream().limit(MAX_GIT_CHANGES).map(line -> "- " + line.strip()).collect(Collectors.joining("\n"));
        String more = lines.size() > MAX_GIT_CHANGES ? "\n- …（还有 " + (lines.size() - MAX_GIT_CHANGES) + " 个）" : "";
        return "分支 `" + state.getBranch() + "`，有 " + lines.size() + " 个文件未提交：\n" + listed + more;
    }

    private static String branchName(Path root) {
        Path gitDir = resolveGitDir(root.resolve(".git"));
        if (gitDir != null) {
            try {
                String head = Files.readString(gitDir.resolve("HEAD"), StandardCharsets.UTF_8).strip();
                String prefix = "ref: refs/heads/";
                if (head.startsWith(prefix)) {
                    return head.substring(prefix.length());
                }
                return head.isEmpty() ? "unknown" : "detached@" + head.substring(0, Math.min(7, head.length()));
            } catch (IOException ignored) {
                // 回退到 git rev-parse
            }
        }
        String ref = runGit(root, "rev-parse", "--abbrev-ref", "HEAD");
        if (ref == null || ref.isBlank()) {
            return "unknown";
        }
        String trimmed = ref.strip();
        if ("HEAD".equals(trimmed)) {
            String sha = runGit(root, "rev-parse", "--short=7", "HEAD");
            return sha == null || sha.isBlank() ? "detached" : "detached@" + sha.strip();
        }
        return trimmed;
    }

    private static Path resolveGitDir(Path dotGit) {
        if (Files.isDirectory(dotGit, LinkOption.NOFOLLOW_LINKS)) {
            return dotGit;
        }
        if (!Files.isRegularFile(dotGit, LinkOption.NOFOLLOW_LINKS)) {
            return null;
        }
        try {
            String content = Files.readString(dotGit, StandardCharsets.UTF_8).strip();
            if (!content.startsWith("gitdir:")) {
                return null;
            }
            String raw = content.substring("gitdir:".length()).strip();
            if (raw.isEmpty()) {
                return null;
            }
            Path target = Path.of(raw);
            return (target.isAbsolute() ? target : dotGit.getParent().resolve(target)).normalize();
        } catch (IOException | RuntimeException ignored) {
            return null;
        }
    }

    private static String runGit(Path root, String... args) {
        List<String> command = new ArrayList<>();
        command.add("git");
        command.add("-c");
        command.add("core.quotepath=false");
        command.add("--no-pager");
        command.addAll(List.of(args));
        ProcessBuilder builder = new ProcessBuilder(command);
        builder.directory(root.toFile());
        builder.environment().put("GIT_OPTIONAL_LOCKS", "0");
        try {
            var captured = ProcessSupport.captureUtf8(builder, Duration.ofMillis(GIT_TIMEOUT_MS), MAX_GIT_OUTPUT_BYTES);
            return captured.exitCode() == 0 ? captured.output() : null;
        } catch (IOException | TimeoutException e) {
            return null;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return null;
        }
    }

    @Getter
    private static class RepoState {

        private final boolean git; // 是否为 Git 仓库
        private final String branch; // 当前分支名或 detached 短提交号
        private final String status; // porcelain 未提交状态原文（读取失败时为 null）
        private final String head; // 当前 HEAD 提交 SHA

        private RepoState(boolean git, String branch, String status, String head) {
            this.git = git;
            this.branch = branch;
            this.status = status;
            this.head = head;
        }
    }
}
