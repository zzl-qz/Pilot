package com.pilot.server.agent;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeoutException;
import java.util.function.BooleanSupplier;
import java.util.function.Predicate;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import com.pilot.core.exec.ProcessSupport;
import com.pilot.core.exec.ProjectToolchainResolver;
import com.pilot.core.lint.ProjectLint;
import com.pilot.core.message.Message;
import com.pilot.core.nativebridge.PilotNativeGit;
import com.pilot.core.prompt.PromptLibrary;
import com.pilot.core.runtime.ExecutablePath;
import com.pilot.core.tool.code.RepoMapBuilder;
import com.pilot.core.util.HostOs;
import com.pilot.core.util.Sha256;
import com.pilot.core.workspace.PathValidator;
import com.pilot.server.config.AgentProperties;
import com.pilot.server.tool.WorkspaceToolFactory;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import lombok.extern.slf4j.Slf4j;

/**
 * 采集工作区状态，并在状态变化时把仓库快照注入运行历史。
 *
 * <p>快照以 user 消息保存，避免动态 Git 状态破坏 system 前缀缓存；正文按工作区指纹缓存，
 * 会话内只在分支、提交或改动数量变化后追加。
 */
@Slf4j
final class RepositoryContext {
    private static final PromptLibrary PROMPTS = PromptLibrary.standard();
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final int MAX_TREE_ENTRIES = 30;
    private static final int MAX_GIT_CHANGES = 12;
    private static final int MAX_PACKAGE_SCRIPTS = 10;
    private static final int MAX_CHILD_NODE_PROJECTS = 6;
    private static final int MAX_SUBPROJECT_SCRIPTS = 6;
    private static final int MAX_OTHER_SUBPROJECTS = 4;
    private static final int MAX_PACKAGE_JSON_BYTES = 64 * 1024;
    private static final int COMPACT_REPO_MAP_CHARS = 2_000;
    private static final Set<String> MONOREPO_CONTAINER_DIRS =
        Set.of("apps", "packages", "services", "libs", "modules", "workspaces", "frontend", "backend", "web", "server");
    private static final List<String> KEY_SCRIPT_PREFIXES =
        List.of("test", "lint", "tsc", "typecheck", "type-check", "biome", "check", "build", "verify");
    private static final long GIT_TIMEOUT_MS = 2_000L;
    private static final String NON_GIT = "<no-git>";
    private static final String REPO_MAP_HEADER_PREFIX = "# Repo Map (";
    private static final Set<String> IGNORED_ENTRIES = Set.of(".git", ".pilot", ".idea", ".vscode", ".gradle", ".venv",
        "__pycache__", "node_modules", "target", "build", "dist", "out");

    private final AgentProperties properties;
    private final WorkspaceToolFactory toolFactory;
    private final RepositoryBriefCache repositoryBriefs;
    private final BooleanSupplier lintGateEnabled;
    private final Map<String, String> sessionBriefs = new ConcurrentHashMap<>();

    RepositoryContext(AgentProperties properties, WorkspaceToolFactory toolFactory,
        RepositoryBriefCache repositoryBriefs) {
        this(properties, toolFactory, repositoryBriefs, properties::lintGateEnabledValue);
    }

    RepositoryContext(AgentProperties properties, WorkspaceToolFactory toolFactory,
        RepositoryBriefCache repositoryBriefs, BooleanSupplier lintGateEnabled) {
        this.properties = properties;
        this.toolFactory = toolFactory;
        this.repositoryBriefs = repositoryBriefs;
        this.lintGateEnabled = lintGateEnabled == null ? properties::lintGateEnabledValue : lintGateEnabled;
    }

    private static final String BRIEF_HEADER_PREFIX = "## 仓库现状";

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
        boolean lintEnabled = lintGateEnabled.getAsBoolean();
        RepoState state = repoState(root);
        String fingerprint = sessionFingerprint(root, state, lintEnabled);
        if (fingerprint.equals(sessionBriefs.get(sessionId))) {
            return history;
        }
        String brief = repositoryBrief(root, state, lintEnabled);
        if (brief.isEmpty()) {
            return history;
        }
        // 服务重启后内存 sessionBriefs 为空：检查历史中是否已注入结构等价的仓库现状，避免跨重启/多轮重复追加破坏 KV 前缀缓存。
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

    /** 忽略未提交文件数量与代码骨架增量漂移，仅在分支、构建方式或规范门禁状态实质变化时才视为需要重新注入。 */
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
        return brief.replaceAll("，(?:工作区干净|(?:有 )?\\d+ 个文件未提交[：:]?(?:\\n- [^\\n]*+)*+)", "");
    }

    /** 仓库现状包括 Git、构建方式、规范检查与确定性紧凑 Repo Map；full 模式还包含顶层目录结构。 */
    private String repositoryBrief(Path root, RepoState state, boolean lintEnabled) {
        boolean detailed = properties.repositoryBriefDetailed();
        String tree = detailed ? workspaceTree(root) : "";
        String build = buildHint(root);
        String repoMap = compactRepoMap(root);
        String key = RepositoryBriefCache.key(root);
        String fingerprint = Sha256.hex(state.branch() + "\u0000" + state.status() + "\u0000" + detailed + "\u0000"
            + lintEnabled + "\u0000" + tree + "\u0000" + build + "\u0000" + repoMap);
        String cached = repositoryBriefs.cached(key, fingerprint);
        if (cached != null) {
            return cached;
        }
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

    /** 单文件/空仓库保持极简，仅在具备多模块/入口/路由/前端信号或至少 2 个核心符号文件时附带确定性 Repo Map。 */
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

    private record RepoState(boolean git, String branch, String status, String head) {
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
        if (!state.git()) {
            return NON_GIT + "\u0000" + buildHint(root) + "\u0000" + lintEnabled;
        }
        // 不把易变的 dirty 文件数纳入会话指纹，防止每次编辑或运行写盘都在下一轮重复追加「## 仓库现状」。
        return state.branch() + "\u0000" + state.head() + "\u0000" + lintEnabled;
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
        if (state.status() == null) {
            return state.git() ? "分支 `" + state.branch() + "`（无法读取未提交改动）" : "不是 git 仓库";
        }
        List<String> lines = state.status().lines().filter(line -> !line.isBlank()).toList();
        if (lines.isEmpty()) {
            return "分支 `" + state.branch() + "`，工作区干净";
        }
        if (!detailed) {
            return "分支 `" + state.branch() + "`，" + lines.size() + " 个文件未提交";
        }
        String listed =
            lines.stream().limit(MAX_GIT_CHANGES).map(line -> "- " + line.strip()).collect(Collectors.joining("\n"));
        String more = lines.size() > MAX_GIT_CHANGES ? "\n- …（还有 " + (lines.size() - MAX_GIT_CHANGES) + " 个）" : "";
        return "分支 `" + state.branch() + "`，有 " + lines.size() + " 个文件未提交：\n" + listed + more;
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
            var captured = ProcessSupport.captureUtf8(builder, Duration.ofMillis(GIT_TIMEOUT_MS), 256 * 1024);
            return captured.exitCode() == 0 ? captured.output() : null;
        } catch (IOException | TimeoutException e) {
            return null;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return null;
        }
    }

    private static String buildHint(Path root) {
        return buildHint(root, HostOs.isWindows(), RepositoryContext::isCommandInstalled);
    }

    static String buildHint(Path root, boolean windows, Predicate<String> commandExists) {
        List<String> rootHints = new ArrayList<>();
        boolean hasRootMaven = Files.isRegularFile(root.resolve("pom.xml"));
        if (hasRootMaven) {
            boolean hasWrapper =
                Files.isRegularFile(root.resolve("mvnw")) || Files.isRegularFile(root.resolve("mvnw.cmd"));
            rootHints.add(hasWrapper ? "Maven 项目：优先用工作区的 `mvnw`" : "Maven 项目：工作区无 `mvnw`，直接使用系统 `mvn`");
        }
        boolean hasRootGradle =
            Files.isRegularFile(root.resolve("build.gradle")) || Files.isRegularFile(root.resolve("build.gradle.kts"));
        if (hasRootGradle) {
            boolean hasWrapper =
                Files.isRegularFile(root.resolve("gradlew")) || Files.isRegularFile(root.resolve("gradlew.bat"));
            rootHints.add(hasWrapper ? "Gradle 项目：优先用工作区的 `gradlew`" : "Gradle 项目：工作区无 `gradlew`，直接使用系统 `gradle`");
        }
        boolean hasRootNode = Files.isRegularFile(root.resolve("package.json"));
        if (hasRootNode) {
            rootHints.add(buildNodeHint(root));
        }
        boolean hasRootPython = Files.isRegularFile(root.resolve("pyproject.toml"))
            || Files.isRegularFile(root.resolve("requirements.txt"));
        if (hasRootPython) {
            rootHints.add(buildPythonHint(root, windows, commandExists));
        }
        boolean hasRootRust = Files.isRegularFile(root.resolve(CargoProjectHint.MANIFEST));
        if (hasRootRust) {
            rootHints.add(CargoProjectHint.describe(root));
        }
        boolean hasRootGo = Files.isRegularFile(root.resolve("go.mod"));
        if (hasRootGo) {
            rootHints.add("Go 项目：`go build ./...` / `go test ./...`");
        }
        if (Files.isRegularFile(root.resolve("pubspec.yaml"))) {
            rootHints.add("Flutter/Dart 项目：`flutter test` / `dart test`");
        }
        if (Files.isRegularFile(root.resolve("Package.swift"))) {
            rootHints.add("Swift 项目：`swift test` / `swift build`");
        }
        if (Files.isRegularFile(root.resolve("BUILD.bazel")) || Files.isRegularFile(root.resolve("WORKSPACE"))
            || Files.isRegularFile(root.resolve("MODULE.bazel"))) {
            rootHints.add("Bazel 项目：`bazel test //...` / `bazel build //...`");
        }
        if (rootHints.isEmpty()
            && (Files.isRegularFile(root.resolve("CMakeLists.txt")) || Files.isRegularFile(root.resolve("Makefile")))) {
            rootHints.add("C/C++ / Make 项目：先检查 Makefile / CMakeLists.txt 目标后构建测试");
        }
        String primary = rootHints.isEmpty() ? "未识别到根目录构建文件，改动后按项目实际情况验证" : String.join("；", rootHints);
        String toolchainSuffix = detectToolchainAndRuleHint(root);
        String nodeHint = formatChildNodeProjectsHint(root);
        String otherSubHint =
            formatOtherSubprojectsHint(root, hasRootMaven, hasRootGradle, hasRootPython, hasRootRust, hasRootGo);
        return primary + toolchainSuffix + nodeHint + otherSubHint;
    }

    private static String buildNodeHint(Path root) {
        String pm = Files.isRegularFile(root.resolve("pnpm-lock.yaml")) ? "pnpm"
            : Files.isRegularFile(root.resolve("yarn.lock")) ? "yarn"
                : (Files.isRegularFile(root.resolve("bun.lock")) || Files.isRegularFile(root.resolve("bun.lockb")))
                    ? "bun" : "npm";
        List<String> scripts = extractKeyPackageScripts(root.resolve("package.json"));
        boolean hasTsOrBiome = Files.isRegularFile(root.resolve("tsconfig.json"))
            || Files.isRegularFile(root.resolve("biome.json")) || Files.isRegularFile(root.resolve("biome.jsonc"))
            || scripts.stream().anyMatch(s -> s.contains("tsc") || s.contains("typecheck") || s.contains("biome"));
        String safetyNote = hasTsOrBiome ? "；`tsc` 勿传文件路径参数以免忽略 tsconfig.json，勿对未改文件跑 `--write` 格式化" : "";
        if (!scripts.isEmpty()) {
            String listed = scripts.stream().map(s -> "`" + s + "`").collect(Collectors.joining("、"));
            return "Node 项目（" + pm + "）：关键 scripts（" + listed + "），优先用 `" + pm
                + " run <script>` 或 `npm run <script>`（避免盲跑 `" + pm + " exec`" + safetyNote + "）";
        }
        return "Node 项目（" + pm + "）：先看 package.json 的 scripts，再跑 `" + pm + " test` / `" + pm + " run build`"
            + (safetyNote.isEmpty() ? "" : "（" + safetyNote.substring(1) + "）");
    }

    /** 发现 monorepo（pnpm-workspace.yaml / package.json#workspaces）及浅层子目录中的 Node 子包并附带关键验证脚本。 */
    static List<Path> discoverNodeSubprojects(Path root) {
        Path normalizedRoot = root.toAbsolutePath().normalize();
        Set<String> relPaths = new TreeSet<>();
        for (String pattern : readPnpmWorkspacePatterns(normalizedRoot)) {
            collectMatchingNodePackages(normalizedRoot, pattern, relPaths);
        }
        for (String pattern : readPackageJsonWorkspaces(normalizedRoot)) {
            collectMatchingNodePackages(normalizedRoot, pattern, relPaths);
        }
        scanBoundedNodeSubdirs(normalizedRoot, relPaths);
        return relPaths.stream().limit(MAX_CHILD_NODE_PROJECTS).map(normalizedRoot::resolve).toList();
    }

    private static String formatChildNodeProjectsHint(Path root) {
        Path normalizedRoot = root.toAbsolutePath().normalize();
        List<Path> subprojects = discoverNodeSubprojects(normalizedRoot);
        if (subprojects.isEmpty()) {
            return "";
        }
        List<String> entries = new ArrayList<>(subprojects.size());
        for (Path sub : subprojects) {
            String rel = normalizedRoot.relativize(sub).toString().replace('\\', '/');
            List<String> scripts = extractKeyPackageScripts(sub.resolve("package.json"), MAX_SUBPROJECT_SCRIPTS);
            if (scripts.isEmpty()) {
                entries.add(rel);
            } else {
                String joined = scripts.stream().map(s -> "`" + s + "`").collect(Collectors.joining("、"));
                entries.add(rel + "（" + joined + "）");
            }
        }
        return "；Node 子项目：" + String.join("、", entries)
            + "（在子项目 workdir 运行脚本；`tsc` 勿传文件路径参数以免忽略 tsconfig.json，勿对未改文件跑 `--write` 格式化）";
    }

    private static String formatOtherSubprojectsHint(Path root, boolean hasRootMaven, boolean hasRootGradle,
        boolean hasRootPython, boolean hasRootRust, boolean hasRootGo) {
        Map<String, String> found = new LinkedHashMap<>();
        try (Stream<Path> children = Files.list(root)) {
            for (Path child : children.filter(Files::isDirectory).filter(p -> !Files.isSymbolicLink(p)).sorted()
                .toList()) {
                if (found.size() >= MAX_OTHER_SUBPROJECTS) {
                    break;
                }
                String name = child.getFileName().toString();
                if (IGNORED_ENTRIES.contains(name) || name.startsWith(".")) {
                    continue;
                }
                if (!hasRootPython && (Files.isRegularFile(child.resolve("pyproject.toml"))
                    || Files.isRegularFile(child.resolve("requirements.txt")))) {
                    found.put(name, "Python");
                } else if (!hasRootRust && Files.isRegularFile(child.resolve(CargoProjectHint.MANIFEST))) {
                    found.put(name, "Rust");
                } else if (!hasRootGo && Files.isRegularFile(child.resolve("go.mod"))) {
                    found.put(name, "Go");
                } else if (!hasRootMaven && Files.isRegularFile(child.resolve("pom.xml"))) {
                    found.put(name, "Maven");
                } else if (!hasRootGradle && (Files.isRegularFile(child.resolve("build.gradle"))
                    || Files.isRegularFile(child.resolve("build.gradle.kts")))) {
                    found.put(name, "Gradle");
                }
            }
        } catch (IOException ignored) {
            return "";
        }
        if (found.isEmpty()) {
            return "";
        }
        String listed =
            found.entrySet().stream().map(e -> e.getKey() + "(" + e.getValue() + ")").collect(Collectors.joining("、"));
        return "；其他语言子项目：" + listed;
    }

    private static List<String> readPnpmWorkspacePatterns(Path root) {
        Path yaml = root.resolve("pnpm-workspace.yaml");
        if (!Files.isRegularFile(yaml, LinkOption.NOFOLLOW_LINKS)) {
            return List.of();
        }
        List<String> patterns = new ArrayList<>();
        try {
            byte[] all = Files.readAllBytes(yaml);
            String text = new String(all, 0, Math.min(all.length, MAX_PACKAGE_JSON_BYTES), StandardCharsets.UTF_8);
            boolean inPackages = false;
            for (String rawLine : text.replace("\r\n", "\n").replace('\r', '\n').split("\n", -1)) {
                String stripped = rawLine.strip();
                if (stripped.isEmpty() || stripped.startsWith("#")) {
                    continue;
                }
                int indent = leadingSpaces(rawLine);
                if (indent == 0) {
                    inPackages = stripped.equals("packages:") || stripped.startsWith("packages:");
                    continue;
                }
                if (!inPackages || !stripped.startsWith("-")) {
                    continue;
                }
                String item = stripYamlValue(stripped.substring(1));
                if (!item.isEmpty() && !item.startsWith("!")) {
                    patterns.add(item);
                }
            }
        } catch (IOException ignored) {
            return List.of();
        }
        return patterns;
    }

    private static List<String> readPackageJsonWorkspaces(Path root) {
        Path manifest = root.resolve("package.json");
        if (!Files.isRegularFile(manifest, LinkOption.NOFOLLOW_LINKS)) {
            return List.of();
        }
        try {
            byte[] all = Files.readAllBytes(manifest);
            String raw = new String(all, 0, Math.min(all.length, MAX_PACKAGE_JSON_BYTES), StandardCharsets.UTF_8);
            JsonNode workspaces = JSON.readTree(raw).path("workspaces");
            JsonNode array =
                workspaces.isArray() ? workspaces : (workspaces.isObject() ? workspaces.path("packages") : null);
            if (array == null || !array.isArray()) {
                return List.of();
            }
            List<String> patterns = new ArrayList<>();
            for (JsonNode item : array) {
                String val = item.asString("").strip();
                if (!val.isEmpty() && !val.startsWith("!")) {
                    patterns.add(val);
                }
            }
            return patterns;
        } catch (IOException | RuntimeException ignored) {
            return List.of();
        }
    }

    private static void collectMatchingNodePackages(Path root, String rawPattern, Set<String> out) {
        String pattern = rawPattern.replace('\\', '/').strip();
        while (pattern.startsWith("./")) {
            pattern = pattern.substring(2);
        }
        while (pattern.endsWith("/")) {
            pattern = pattern.substring(0, pattern.length() - 1);
        }
        if (pattern.isEmpty() || pattern.contains("..")) {
            return;
        }
        if (!pattern.contains("*")) {
            addIfNodePackage(root, root.resolve(pattern), out);
            return;
        }
        if (pattern.endsWith("/**")) {
            String base = pattern.substring(0, pattern.length() - 3);
            Path baseDir = base.isEmpty() ? root : root.resolve(base);
            scanNodePackagesDepthTwo(root, baseDir, out);
            return;
        }
        if (pattern.endsWith("/*")) {
            String base = pattern.substring(0, pattern.length() - 2);
            Path baseDir = base.isEmpty() ? root : root.resolve(base);
            scanDirectChildNodePackages(root, baseDir, out);
            return;
        }
        int starIdx = pattern.indexOf("/*/");
        if (starIdx >= 0) {
            String prefix = pattern.substring(0, starIdx);
            String suffix = pattern.substring(starIdx + 3);
            Path baseDir = prefix.isEmpty() ? root : root.resolve(prefix);
            if (!Files.isDirectory(baseDir) || Files.isSymbolicLink(baseDir)) {
                return;
            }
            try (Stream<Path> children = Files.list(baseDir)) {
                for (Path child : children.filter(Files::isDirectory).filter(p -> !Files.isSymbolicLink(p)).sorted()
                    .toList()) {
                    if (!isSkippedSubdir(child)) {
                        addIfNodePackage(root, child.resolve(suffix), out);
                    }
                }
            } catch (IOException ignored) {
                // 忽略不可读目录
            }
        }
    }

    private static void scanBoundedNodeSubdirs(Path root, Set<String> out) {
        try (Stream<Path> children = Files.list(root)) {
            for (Path child : children.filter(Files::isDirectory).filter(p -> !Files.isSymbolicLink(p)).sorted()
                .toList()) {
                if (isSkippedSubdir(child)) {
                    continue;
                }
                addIfNodePackage(root, child, out);
                if (MONOREPO_CONTAINER_DIRS.contains(child.getFileName().toString().toLowerCase(Locale.ROOT))) {
                    scanDirectChildNodePackages(root, child, out);
                }
            }
        } catch (IOException ignored) {
            // 忽略不可读目录
        }
    }

    private static void scanNodePackagesDepthTwo(Path root, Path baseDir, Set<String> out) {
        if (!Files.isDirectory(baseDir) || Files.isSymbolicLink(baseDir)) {
            return;
        }
        try (Stream<Path> level1 = Files.list(baseDir)) {
            for (Path child : level1.filter(Files::isDirectory).filter(p -> !Files.isSymbolicLink(p)).sorted()
                .toList()) {
                if (isSkippedSubdir(child)) {
                    continue;
                }
                addIfNodePackage(root, child, out);
                scanDirectChildNodePackages(root, child, out);
            }
        } catch (IOException ignored) {
            // 忽略不可读目录
        }
    }

    private static void scanDirectChildNodePackages(Path root, Path baseDir, Set<String> out) {
        if (!Files.isDirectory(baseDir) || Files.isSymbolicLink(baseDir)) {
            return;
        }
        try (Stream<Path> children = Files.list(baseDir)) {
            for (Path child : children.filter(Files::isDirectory).filter(p -> !Files.isSymbolicLink(p)).sorted()
                .toList()) {
                if (!isSkippedSubdir(child)) {
                    addIfNodePackage(root, child, out);
                }
            }
        } catch (IOException ignored) {
            // 忽略不可读目录
        }
    }

    private static void addIfNodePackage(Path root, Path candidate, Set<String> out) {
        Path normalized = candidate.toAbsolutePath().normalize();
        if (normalized.equals(root) || !normalized.startsWith(root) || Files.isSymbolicLink(normalized)) {
            return;
        }
        if (Files.isRegularFile(normalized.resolve("package.json"), LinkOption.NOFOLLOW_LINKS)) {
            out.add(root.relativize(normalized).toString().replace('\\', '/'));
        }
    }

    private static boolean isSkippedSubdir(Path dir) {
        String name = dir.getFileName() == null ? "" : dir.getFileName().toString();
        return name.isEmpty() || name.startsWith(".") || IGNORED_ENTRIES.contains(name);
    }

    private static int leadingSpaces(String line) {
        int i = 0;
        while (i < line.length() && (line.charAt(i) == ' ' || line.charAt(i) == '\t')) {
            i++;
        }
        return i;
    }

    private static String stripYamlValue(String raw) {
        String s = raw.strip();
        if (s.isEmpty()) {
            return "";
        }
        char first = s.charAt(0);
        if (first == '\'' || first == '"') {
            int end = s.indexOf(first, 1);
            return end > 0 ? s.substring(1, end).strip() : s.substring(1).strip();
        }
        int comment = s.indexOf(" #");
        return (comment >= 0 ? s.substring(0, comment) : s).strip();
    }

    static List<String> extractKeyPackageScripts(Path packageJson) {
        return extractKeyPackageScripts(packageJson, MAX_PACKAGE_SCRIPTS);
    }

    static List<String> extractKeyPackageScripts(Path packageJson, int maxCount) {
        if (packageJson == null || !Files.isRegularFile(packageJson) || maxCount <= 0) {
            return List.of();
        }
        try {
            byte[] all = Files.readAllBytes(packageJson);
            String raw = new String(all, 0, Math.min(all.length, MAX_PACKAGE_JSON_BYTES), StandardCharsets.UTF_8);
            JsonNode scripts = JSON.readTree(raw).path("scripts");
            if (!scripts.isObject()) {
                return List.of();
            }
            List<String> matched = new ArrayList<>();
            for (String name : scripts.propertyNames()) {
                if (isKeyNodeScript(name)) {
                    matched.add(name);
                    if (matched.size() >= maxCount) {
                        break;
                    }
                }
            }
            return List.copyOf(matched);
        } catch (IOException | RuntimeException e) {
            log.debug("解析 package.json scripts 失败 ({}): {}", packageJson, e.getMessage());
            return List.of();
        }
    }

    private static boolean isKeyNodeScript(String name) {
        if (name == null || name.isBlank()) {
            return false;
        }
        String lower = name.strip().toLowerCase(Locale.ROOT);
        for (String prefix : KEY_SCRIPT_PREFIXES) {
            if (lower.equals(prefix) || lower.startsWith(prefix + ":") || lower.startsWith(prefix + "-")
                || lower.startsWith(prefix + "_")) {
                return true;
            }
        }
        return false;
    }

    private static String buildPythonHint(Path root, boolean windows, Predicate<String> commandExists) {
        boolean hasUvLock = Files.isRegularFile(root.resolve("uv.lock"));
        boolean uvInstalled = hasUvLock && commandExists.test("uv");
        boolean poetryInstalled = Files.isRegularFile(root.resolve("poetry.lock")) && commandExists.test("poetry");
        Optional<Path> venv = ProjectToolchainResolver.detectLocalPythonVenv(root, windows);
        String venvPytest = null;
        String venvPython = null;
        List<String> venvBins = new ArrayList<>();
        if (venv.isPresent()) {
            String sep = windows ? "\\" : "/";
            String binName = windows ? "Scripts" : "bin";
            String venvRel =
                root.toAbsolutePath().normalize().relativize(venv.get()).toString().replace('/', windows ? '\\' : '/');
            Path binDir = venv.get().resolve(binName);
            String pytestExe = windows ? "pytest.exe" : "pytest";
            if (Files.isRegularFile(binDir.resolve(pytestExe))) {
                venvPytest = venvRel + sep + binName + sep + pytestExe;
                venvBins.add("`" + venvPytest + "`");
            }
            String pyExe =
                windows ? "python.exe" : (Files.isRegularFile(binDir.resolve("python")) ? "python" : "python3");
            if (Files.isRegularFile(binDir.resolve(pyExe))) {
                venvPython = venvRel + sep + binName + sep + pyExe;
                venvBins.add("`" + venvPython + "`");
            }
        }
        String primary = uvInstalled ? "uv run pytest" : venvPytest != null ? venvPytest
            : venvPython != null ? venvPython + " -m pytest" : poetryInstalled ? "poetry run pytest" : "pytest";
        List<String> notes = new ArrayList<>();
        if (hasUvLock && !uvInstalled) {
            notes.add("检测到 uv.lock 但本机未安装 uv，勿执行 uv run");
        }
        if (!venvBins.isEmpty()) {
            notes.add("已检测到虚拟环境：" + String.join("、", venvBins));
        }
        String noteText = notes.isEmpty() ? "" : "（" + String.join("；", notes) + "）";
        return "Python 项目：优先用 `" + primary + "` 或项目声明的测试命令" + noteText;
    }

    private static boolean isCommandInstalled(String command) {
        return isCommandOnPath(command, System.getenv("PATH"), System.getProperty("user.home", ""), HostOs.isWindows());
    }

    static boolean isCommandOnPath(String command, String pathEnv, String homeDir, boolean windows) {
        if (command == null || command.isBlank()) {
            return false;
        }
        String augmented = ExecutablePath.augmentDeveloperPath(pathEnv, homeDir, windows);
        List<Path> dirs = new ArrayList<>();
        for (String entry : augmented.split(Pattern.quote(windows ? ";" : ":"))) {
            String clean = entry.strip();
            if (clean.length() >= 2 && clean.startsWith("\"") && clean.endsWith("\"")) {
                clean = clean.substring(1, clean.length() - 1);
            }
            if (!clean.isEmpty()) {
                try {
                    dirs.add(Path.of(clean));
                } catch (RuntimeException e) {
                    log.debug("忽略非法 PATH 条目 ({}): {}", clean, e.getMessage());
                }
            }
        }
        return ExecutablePath.executableCandidates(dirs.stream(), command, windows).anyMatch(Files::isRegularFile);
    }

    private static String detectToolchainAndRuleHint(Path root) {
        StringBuilder sb = new StringBuilder();
        var requiredJava = ProjectToolchainResolver.detectRequiredJavaMajor(root);
        if (requiredJava.isPresent()) {
            sb.append("；声明目标 JDK ").append(requiredJava.getAsInt()).append("（命令运行期自动匹配本机同版本 JDK）");
        }
        String constraints = ProjectToolchainResolver.detectQualityConstraints(root);
        if (!constraints.isEmpty()) {
            sb.append("；静态约束：").append(constraints);
        }
        return sb.toString();
    }
}
