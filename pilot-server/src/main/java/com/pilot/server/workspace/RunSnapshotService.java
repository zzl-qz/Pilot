package com.pilot.server.workspace;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.function.Supplier;
import java.util.stream.Stream;

import org.springframework.stereotype.Component;

import com.pilot.core.exec.ProcessSupport;
import com.pilot.core.message.Message;
import com.pilot.core.multi.UnifiedDiff;
import com.pilot.core.plan.PlanItem;
import com.pilot.core.tool.SnapshotSink;
import com.pilot.core.tool.command.CommandChangeTracker;
import com.pilot.core.util.FileTrees;
import com.pilot.core.util.Sha256;
import com.pilot.core.util.Texts;
import com.pilot.kit.util.Checks;
import com.pilot.kit.util.Copies;
import com.pilot.server.store.PilotDataDir;
import com.pilot.server.workspace.ChangeService.RunChangeReport;

import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.ObjectMapper;

import lombok.extern.slf4j.Slf4j;

/**
 * 运行级文件快照：写工具落盘前备份原文件，支持按 runId 回滚。
 *
 * <p>快照保存在 {@code .pilot/snapshots/{runId}/}，不污染用户仓库。
 * 运行上下文通过 ThreadLocal 绑定，因为工具实例按工作区缓存、跨运行复用。
 */
@Component
@Slf4j
public class RunSnapshotService
    implements SnapshotSink, CommandChangeTracker, com.pilot.server.attachment.AttachmentReferences.Checkpoints {
    private static final String META_FILE = "meta.json";
    private static final String CHANGES_FILE = "changes.json";
    /** 轮末另存一份完成态内容，之后磁盘再被改动也能算出这一轮到底改了什么。 */
    private static final String COMPLETED_DIR = "completed";
    /**
     * 超过这个大小的文件不做备份。整文件复制的代价是「每次运行 × 文件大小」，
     * 十几 GB 的日志/产物备份一遍就能把磁盘吃满；跳过时仍记录条目，
     * 回滚会把该文件报进 failed，而不是悄悄删掉它。
     */
    private static final long MAX_SNAPSHOT_BYTES = 8L * 1024 * 1024;
    private static final int MAX_COMMAND_FILES = 100_000;
    private static final long MAX_COMMAND_HASH_BYTES = 64L * 1024 * 1024;
    private static final long MAX_COMMAND_BACKUP_BYTES = 128L * 1024 * 1024;
    /**
     * 命令前基线是 best-effort：超过这个时间就降级为“大小+修改时间”指纹，
     * 不能再把整个基线（连带本轮所有改动）弄没。
     */
    private static final long COMMAND_BASELINE_BUDGET_NANOS = TimeUnit.SECONDS.toNanos(3);
    private static final long GIT_IGNORE_TIMEOUT_MILLIS = 2_000L;
    private static final long GIT_STATUS_PRE_TIMEOUT_MILLIS = 500L;
    private static final long GIT_STATUS_TIMEOUT_MILLIS = 3_000L;
    private static final int FALLBACK_LIGHTWEIGHT_MAX_FILES = 4_000;
    private static final long FALLBACK_LIGHTWEIGHT_TIMEOUT_NANOS = TimeUnit.MILLISECONDS.toNanos(1_500L);
    private static final long FALLBACK_MTIME_SKEW_MILLIS = 2_000L;
    private static final long MAX_FALLBACK_FILE_BYTES = 8L * 1024 * 1024;
    private static final Set<String> COMMAND_IGNORED_DIRECTORIES = Set.of(".git", ".pilot", ".gradle", ".idea",
        ".vscode", ".next", ".nuxt", ".turbo", ".cache", "coverage", "node_modules", "target", "build", "dist", "out",
        "__pycache__", ".pytest_cache", ".mypy_cache", ".ruff_cache", ".venv", "venv", ".analysis", ".parcel-cache",
        ".pnpm-store", ".yarn", "profiles", ".pilot-eval", ".pilot-maintenance");

    /** 运行前基线的后台捕获线程：有界线程池+CallerRunsPolicy，避免突发并发创建过多线程且不拖住进程退出。 */
    private static final java.util.concurrent.ExecutorService BASELINE_EXECUTOR =
        new java.util.concurrent.ThreadPoolExecutor(0, 4, 60L, TimeUnit.SECONDS,
            new java.util.concurrent.LinkedBlockingQueue<>(64), task -> {
                Thread thread = new Thread(task, "pilot-run-baseline");
                thread.setDaemon(true);
                return thread;
            }, new java.util.concurrent.ThreadPoolExecutor.CallerRunsPolicy());

    private static final String UNDO_DIR = "_undo";
    private static final String GREEN_CHECKPOINTS_DIR = "_green-checkpoints";
    private static final String TREE_HANDLE_PREFIX = "tree:";
    private static final String DIR_HANDLE_PREFIX = "dir:";
    private static final int MAX_GREEN_CHECKPOINT_DIRS = 24;
    private static final String INTERNAL_SHADOW_DIR = "_shadow-git";
    private static final int MAX_PREVIEW_DIFF_CHARS = 64 * 1024;
    private static final int MAX_PREVIEW_DIFF_FILES = 40;
    private static final long COMMAND_BASELINE_MAX_AGE_SECONDS = 24L * 3600L;

    private final ObjectMapper mapper;
    private final Path root;
    private final ShadowGitSnapshotStore shadowGit;
    private volatile Function<Path, Optional<String>> shadowPostCaptureOverride;
    private volatile Function<Path, Optional<List<String>>> gitStatusOverride;
    private final ThreadLocal<Context> current = new ThreadLocal<>();
    private final Map<String, Context> activeContexts = new ConcurrentHashMap<>();
    private final Object[] commandFinishLocks = createLockStripe(32);

    @org.springframework.beans.factory.annotation.Autowired
    public RunSnapshotService(ObjectMapper mapper, PilotDataDir dataDir) {
        this(mapper, dataDir.file("snapshots"),
            new ShadowGitSnapshotStore(dataDir.file("shadow-git"), dataDir.file("snapshots")));
    }

    RunSnapshotService(ObjectMapper mapper, Path root) {
        this(mapper, root, new ShadowGitSnapshotStore(root.resolve(INTERNAL_SHADOW_DIR), root));
    }

    RunSnapshotService(ObjectMapper mapper, Path root, ShadowGitSnapshotStore shadowGit) {
        this.mapper = mapper;
        this.root = root.toAbsolutePath().normalize();
        this.shadowGit = shadowGit;
    }

    /** 仅测试使用：注入 Shadow Git 后置捕获与 git status 降级桩。 */
    RunSnapshotService withShadowFallbackOverrides(Function<Path, Optional<String>> shadowPostCapture,
        Function<Path, Optional<List<String>>> gitStatus) {
        this.shadowPostCaptureOverride = shadowPostCapture;
        this.gitStatusOverride = gitStatus;
        return this;
    }

    public record SnapshotEntry(String path, boolean existed, String originalHash, String completedHash, String root) {
        public SnapshotEntry {
            root = root == null || root.isBlank() ? null : root;
        }

        public SnapshotEntry(String path, boolean existed) {
            this(path, existed, null, null, null);
        }

        public SnapshotEntry(String path, boolean existed, String originalHash) {
            this(path, existed, originalHash, null, null);
        }

        public SnapshotEntry(String path, boolean existed, String originalHash, String completedHash) {
            this(path, existed, originalHash, completedHash, null);
        }
    }

    static Path entryRoot(Path primaryWorkspace, SnapshotEntry entry) {
        return entry.root() == null ? primaryWorkspace : Path.of(entry.root()).toAbsolutePath().normalize();
    }

    static Path entryTarget(Path primaryWorkspace, SnapshotEntry entry) {
        return entry.root() == null ? primaryWorkspace.resolve(entry.path()).normalize()
            : Path.of(entry.path()).toAbsolutePath().normalize();
    }

    static Path storagePath(Path baseDir, SnapshotEntry entry) {
        Path normalizedBase = baseDir.toAbsolutePath().normalize();
        if (entry.root() == null) {
            return normalizedBase.resolve(entry.path()).normalize();
        }
        Path extraRoot = Path.of(entry.root()).toAbsolutePath().normalize();
        Path target = Path.of(entry.path()).toAbsolutePath().normalize();
        if (!target.startsWith(extraRoot) || target.equals(extraRoot)) {
            return normalizedBase;
        }
        String rel = extraRoot.relativize(target).toString().replace('\\', '/');
        String bucket = Sha256.hex(extraRoot.toString().getBytes(StandardCharsets.UTF_8)).substring(0, 16);
        return normalizedBase.resolve("_extra").resolve(bucket).resolve(rel).normalize();
    }

    public record SnapshotMeta(String runId, String workspace, List<SnapshotEntry> files, boolean completed,
        List<String> conflicts, String beforeTree, String afterTree, boolean recovered) {
        public SnapshotMeta {
            conflicts = Copies.list(conflicts);
            beforeTree = beforeTree == null || beforeTree.isBlank() ? null : beforeTree;
            afterTree = afterTree == null || afterTree.isBlank() ? null : afterTree;
        }

        public SnapshotMeta(String runId, String workspace, List<SnapshotEntry> files, boolean completed,
            List<String> conflicts) {
            this(runId, workspace, files, completed, conflicts, null, null, false);
        }
    }

    /** 只保留本轮用户选择，凭证与端点始终在执行时从预设解析。 */
    public record RunSelection(String sessionId, String reasoningEffort, String modelProfileId, boolean boost) {
    }

    /** 独立保存每轮开始时的模型记忆与执行模式，压缩、重复输入和进程重启都不影响定位。 */
    public record ConversationCheckpoint(List<Message> messages, List<PlanItem> plan, String mode, String skill,
        RunSelection selection) {
        public ConversationCheckpoint(List<Message> messages, List<PlanItem> plan, String mode, String skill) {
            this(messages, plan, mode, skill, null);
        }

        public ConversationCheckpoint(List<Message> messages, List<PlanItem> plan) {
            this(messages, plan, null, null);
        }
    }

    public void saveConversation(String runId, List<Message> messages, List<PlanItem> plan) {
        saveConversation(runId, messages, plan, null, null);
    }

    public void saveConversation(String runId, List<Message> messages, List<PlanItem> plan, String mode, String skill) {
        saveConversation(runId, messages, plan, mode, skill, null);
    }

    public void saveConversation(String runId, List<Message> messages, List<PlanItem> plan, String mode, String skill,
        RunSelection selection) {
        Path directory = root.resolve(sanitize(runId));
        try {
            Files.createDirectories(directory);
            String normalizedMode = mode == null || mode.isBlank() ? null : mode.strip();
            String normalizedSkill = skill == null || skill.isBlank() ? null : skill.strip();
            Files.writeString(directory.resolve("conversation.json"),
                mapper.writeValueAsString(new ConversationCheckpoint(List.copyOf(messages), List.copyOf(plan),
                    normalizedMode, normalizedSkill, selection)));
        } catch (IOException e) {
            throw new UncheckedIOException("保存消息检查点失败", e);
        }
    }

    public ConversationCheckpoint conversation(String runId) {
        Path file = root.resolve(sanitize(runId)).resolve("conversation.json");
        if (!Files.isRegularFile(file)) {
            return null;
        }
        try {
            return mapper.readValue(Files.readString(file), ConversationCheckpoint.class);
        } catch (IOException e) {
            throw new UncheckedIOException("读取消息检查点失败", e);
        }
    }

    @Override
    public com.pilot.server.attachment.AttachmentReferences.RunCheckpoint load(String runId) {
        ConversationCheckpoint checkpoint = conversation(runId);
        return checkpoint == null ? null
            : new com.pilot.server.attachment.AttachmentReferences.RunCheckpoint(checkpoint.messages());
    }

    public record RollbackReport(String runId, String workspace, List<String> restored, List<String> deleted,
        List<String> failed, List<String> conflicts) {
    }

    public void bind(String runId, Path workspace) {
        bind(runId, workspace, List.of());
    }

    public void bind(String runId, Path workspace, List<Path> extraRoots) {
        Path directory = root.resolve(sanitize(runId));
        Path normalizedWorkspace = workspace.toAbsolutePath().normalize();
        Path canonicalWorkspace = canonicalizeRoot(workspace);
        List<ExtraRoot> normalizedExtra = new ArrayList<>();
        if (extraRoots != null) {
            Set<Path> seen = new LinkedHashSet<>();
            seen.add(canonicalWorkspace);
            for (Path raw : extraRoots) {
                if (raw == null) {
                    continue;
                }
                Path normalized = raw.toAbsolutePath().normalize();
                Path canonical = canonicalizeRoot(raw);
                if (seen.add(canonical)) {
                    normalizedExtra.add(new ExtraRoot(normalized, canonical));
                }
            }
        }
        Context context = new Context(runId, normalizedWorkspace, canonicalWorkspace, directory, normalizedExtra);
        if (shadowGit != null && shadowGit.isAvailable() && Files.isDirectory(normalizedWorkspace)) {
            // 大仓库上捕获基线要 1 秒以上，同步做会让模型请求白等。改为后台并行，
            // 并在任何可能改动工作区的入口之前 settleBaseline 等它完成并落盘，回滚语义不变。
            context.baseline =
                CompletableFuture.supplyAsync(() -> shadowGit.captureTree(normalizedWorkspace), BASELINE_EXECUTOR);
        }
        current.set(context);
        activeContexts.put(runId, context);
    }

    /**
     * 等后台基线捕获完成，写入 Context 并落盘。幂等；等待发生在全局锁之外，
     * 不会因为一个大仓库的快照拖住其他会话的快照入口。
     */
    private void settleBaseline(Context context) {
        if (context == null) {
            return;
        }
        CompletableFuture<Optional<String>> pending = context.baseline;
        if (pending == null) {
            return;
        }
        String tree = null;
        try {
            tree = pending.get(5, TimeUnit.SECONDS).orElse(null);
        } catch (TimeoutException e) {
            log.warn("等待运行前 Shadow Git 基线超时，先继续执行，避免命令入口被快照卡死 {}", context.runId);
            return;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return;
        } catch (java.util.concurrent.ExecutionException e) {
            log.debug("捕获运行前 Shadow Git 基线失败 {}", context.runId, e);
        }
        synchronized (context) {
            if (context.baseline != pending) {
                return;
            }
            context.baseline = null;
            context.beforeTree = tree;
            if (tree != null) {
                try {
                    persist(context);
                } catch (RuntimeException e) {
                    log.debug("写入运行前 Shadow Git 基线失败 {}", context.runId, e);
                }
            }
        }
    }

    private Context resolveContext(String runId) {
        if (runId != null && !runId.isBlank()) {
            Context active = activeContexts.get(runId);
            if (active != null) {
                return active;
            }
        }
        return current.get();
    }

    private static Path canonicalizeRoot(Path path) {
        Path normalized = path.toAbsolutePath().normalize();
        try {
            return normalized.toRealPath();
        } catch (IOException e) {
            return normalized;
        }
    }

    private static Path canonicalizeFile(Path path) {
        Path normalized = path.toAbsolutePath().normalize();
        try {
            return normalized.toRealPath(LinkOption.NOFOLLOW_LINKS);
        } catch (IOException e) {
            Path parent = normalized.getParent();
            Path name = normalized.getFileName();
            if (parent != null && name != null) {
                return canonicalizeRoot(parent).resolve(name).normalize();
            }
            return normalized;
        }
    }

    private static Path relativeWithinWorkspace(Context context, Path absolute) {
        if (absolute.startsWith(context.workspace)) {
            return context.workspace.relativize(absolute);
        }
        Path canonical = canonicalizeFile(absolute);
        if (canonical.startsWith(context.canonicalWorkspace)) {
            return context.canonicalWorkspace.relativize(canonical);
        }
        return null;
    }

    private static ResolvedTarget resolveTarget(Context context, Path absolute) {
        Path relative = relativeWithinWorkspace(context, absolute);
        if (relative != null && !relative.toString().isEmpty()) {
            String key = relative.toString().replace('\\', '/');
            return new ResolvedTarget(key, null);
        }
        if (context.extraRoots.isEmpty()) {
            return null;
        }
        Path canonical = canonicalizeFile(absolute);
        for (ExtraRoot extra : context.extraRoots) {
            Path extraRel = null;
            if (absolute.startsWith(extra.root)) {
                extraRel = extra.root.relativize(absolute);
            } else if (canonical.startsWith(extra.canonical)) {
                extraRel = extra.canonical.relativize(canonical);
            }
            if (extraRel != null && !extraRel.toString().isEmpty()) {
                Path target = extra.root.resolve(extraRel).normalize();
                String key = target.toString().replace('\\', '/');
                return new ResolvedTarget(key, extra.root.toString());
            }
        }
        return null;
    }

    public void finish() {
        settleBaseline(current.get());
        finishRun();
    }

    private void finishRun() {
        Context context = current.get();
        if (context == null) {
            return;
        }
        synchronized (context) {
            if (context.finished) {
                return;
            }
            Set<String> unavailable = new LinkedHashSet<>();
            for (int i = 0; i < context.entries.size(); i++) {
                SnapshotEntry entry = context.entries.get(i);
                try {
                    Path rootDir = entryRoot(context.workspace, entry);
                    Path file = entryTarget(context.workspace, entry);
                    String completedHash =
                        context.writtenHashes.containsKey(entry.path()) ? context.writtenHashes.get(entry.path())
                            : file.startsWith(rootDir) ? hashIfRegularFile(file) : null;
                    SnapshotEntry updated = new SnapshotEntry(entry.path(), entry.existed(), entry.originalHash(),
                        completedHash, entry.root());
                    context.entries.set(i, updated);
                    keepCompletedContent(context, updated, completedHash, false);
                } catch (IOException e) {
                    unavailable.add(entry.path());
                    log.warn("读取 {} 的完成态指纹失败", entry.path(), e);
                }
            }
            context.completed = unavailable.isEmpty();
            if (shadowGit != null && shadowGit.isAvailable() && Files.isDirectory(context.workspace)) {
                if (context.entries.isEmpty() && !context.trackedCommand) {
                    // 本轮既无文件写入也未执行命令，直接沿用运行前基线，省去收尾阶段整仓 git add/write-tree 阻塞。
                    context.afterTree = context.beforeTree;
                } else if (!Thread.currentThread().isInterrupted()) {
                    context.afterTree = shadowGit.captureTree(context.workspace).orElse(null);
                }
            }
            SnapshotMeta meta = persist(context);
            context.finished = true;
            activeContexts.remove(context.runId, context);
            try {
                RunChangeReport changes = RunSnapshotDiff.capture(meta, context.directory().resolve("files"),
                    context.directory().resolve(COMPLETED_DIR), unavailable);
                writeContent(context.directory().resolve(CHANGES_FILE), mapper.writeValueAsBytes(changes));
            } catch (Throwable e) {
                // 快照差异是事后审计，不能因为一个缺失类/编码错误把已完成的运行判失败。
                log.warn("保存本轮差异失败 {}", context.runId, e);
            }
            cleanupCommandSnapshots(context);
        }
    }

    /**
     * 崩溃收敛：当进程在运行中途异常退出（{@code completed=false}）后重启时，
     * 结合启动前捕获的 Shadow Git {@code beforeTree} 与已落盘的 {@code files/} 备份，
     * 把中途写入或命令产生的改动补齐为可回退、可审阅的完整检查点，避免整条历史回退链锁死。
     */
    public synchronized boolean recoverInterruptedRun(String runId) {
        if (runId == null || runId.isBlank() || activeContexts.containsKey(runId)) {
            return false;
        }
        SnapshotMeta meta = meta(runId);
        if (meta == null || meta.completed()) {
            return false;
        }
        boolean hasBeforeTree = shadowGit != null && ShadowGitSnapshotStore.isValidTree(meta.beforeTree());
        if (!hasBeforeTree && meta.files().isEmpty()) {
            return false;
        }
        Path workspace = Path.of(meta.workspace()).toAbsolutePath().normalize();
        if (!Files.isDirectory(workspace)) {
            return false;
        }
        Path directory = root.resolve(sanitize(runId));
        Path filesDir = directory.resolve("files").normalize();
        Path completedDir = directory.resolve(COMPLETED_DIR).normalize();
        Map<String, SnapshotEntry> entries = new LinkedHashMap<>();
        for (SnapshotEntry existing : meta.files()) {
            entries.put(existing.path(), existing);
        }
        String afterTree = null;
        Set<String> unavailable = new LinkedHashSet<>();
        if (hasBeforeTree && shadowGit.isAvailable()) {
            afterTree = shadowGit.captureTree(workspace).orElse(null);
            if (afterTree != null) {
                List<String> diffPaths = shadowGit.diffNames(workspace, meta.beforeTree(), afterTree).orElse(List.of());
                Set<String> ignored = gitIgnoredUntracked(workspace, diffPaths);
                for (String rel : diffPaths) {
                    if (ignored.contains(rel) || entries.containsKey(rel)) {
                        continue;
                    }
                    Path target = workspace.resolve(rel).normalize();
                    try {
                        if (!safePath(workspace, target)) {
                            continue;
                        }
                        Optional<byte[]> beforeBytes = shadowGit.readBlob(workspace, meta.beforeTree(), rel);
                        boolean existed = beforeBytes.isPresent();
                        String originalHash = null;
                        if (existed) {
                            Path backup = filesDir.resolve(rel).normalize();
                            if (!backup.startsWith(filesDir)) {
                                continue;
                            }
                            writeContent(backup, beforeBytes.get());
                            originalHash = hash(beforeBytes.get());
                        }
                        String completedHash = hashIfRegularFile(target);
                        SnapshotEntry added = new SnapshotEntry(rel, existed, originalHash, completedHash);
                        entries.put(rel, added);
                        copyCompletedSnapshot(workspace, completedDir, added, completedHash);
                    } catch (IOException e) {
                        unavailable.add(rel);
                        log.warn("崩溃恢复补齐 {} 快照失败", rel, e);
                    }
                }
            }
        }
        List<SnapshotEntry> finalized = new ArrayList<>(entries.size());
        for (SnapshotEntry entry : entries.values()) {
            if (entry.completedHash() != null) {
                finalized.add(entry);
                continue;
            }
            try {
                Path rootDir = entryRoot(workspace, entry);
                Path target = entryTarget(workspace, entry);
                String completedHash = target.startsWith(rootDir) ? hashIfRegularFile(target) : null;
                SnapshotEntry done =
                    new SnapshotEntry(entry.path(), entry.existed(), entry.originalHash(), completedHash, entry.root());
                finalized.add(done);
                copyCompletedSnapshot(workspace, completedDir, done, completedHash);
            } catch (IOException e) {
                unavailable.add(entry.path());
                finalized.add(entry);
                log.warn("崩溃恢复读取 {} 完成态指纹失败", entry.path(), e);
            }
        }
        SnapshotMeta updated = new SnapshotMeta(meta.runId(), meta.workspace(), finalized, unavailable.isEmpty(),
            meta.conflicts(), meta.beforeTree(), afterTree, true);
        try {
            writeContent(directory.resolve(META_FILE), mapper.writeValueAsBytes(updated));
            RunChangeReport changes = RunSnapshotDiff.capture(updated, filesDir, completedDir, unavailable);
            writeContent(directory.resolve(CHANGES_FILE), mapper.writeValueAsBytes(changes));
        } catch (IOException | RuntimeException e) {
            log.warn("保存崩溃恢复快照失败 {}", runId, e);
            return false;
        }
        Path commands = directory.resolve("commands");
        if (Files.isDirectory(commands)) {
            try {
                FileTrees.delete(commands);
            } catch (IOException e) {
                log.warn("收敛崩溃恢复快照时清理命令目录失败 {}", commands, e);
            }
        }
        log.info("已收敛崩溃中断运行的快照 {}（{} 个文件，ShadowGit={}）", runId, finalized.size(), hasBeforeTree);
        return true;
    }

    /** 批量收敛一组崩溃中断运行的快照，返回成功收敛的数量。 */
    public synchronized int recoverAllInterruptedRuns(Collection<String> runIds) {
        if (runIds == null || runIds.isEmpty()) {
            return 0;
        }
        int recovered = 0;
        for (String runId : runIds) {
            if (recoverInterruptedRun(runId)) {
                recovered++;
            }
        }
        return recovered;
    }

    private void copyCompletedSnapshot(Path workspace, Path completedDir, SnapshotEntry entry, String completedHash) {
        Path normalizedCompleted = completedDir.toAbsolutePath().normalize();
        Path target = storagePath(normalizedCompleted, entry);
        if (target.equals(normalizedCompleted) || !target.startsWith(normalizedCompleted)) {
            return;
        }
        try {
            if (completedHash == null) {
                Files.deleteIfExists(target);
                return;
            }
            Path rootDir = entryRoot(workspace, entry);
            Path source = entryTarget(workspace, entry);
            if (!source.startsWith(rootDir) || !Files.isRegularFile(source, LinkOption.NOFOLLOW_LINKS)
                || Files.size(source) > MAX_SNAPSHOT_BYTES) {
                return;
            }
            Files.createDirectories(target.getParent());
            Files.copy(source, target, StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException e) {
            log.debug("保存恢复完成态副本失败 {}", entry.path(), e);
        }
    }

    @Override
    public AutoCloseable attachToRun(String runId) {
        if (runId == null || runId.isBlank()) {
            return () -> {
            };
        }
        Context target = activeContexts.get(runId);
        if (target == null) {
            log.warn("No active snapshot context found for runId \"{}\": background writes will not be snapshotted",
                runId);
            return () -> {
            };
        }
        Context previous = current.get();
        current.set(target);
        return () -> {
            if (previous == null) {
                current.remove();
            } else {
                current.set(previous);
            }
        };
    }

    public void clear() {
        // 正常收尾时也要让后台基线落盘，避免只读轮次丢失基线。
        Context context = current.get();
        if (context != null) {
            try {
                settleBaseline(context);
            } finally {
                activeContexts.remove(context.runId, context);
            }
        }
        current.remove();
    }

    /** 仅返回本轮写前快照与当前原始字节一致的文件；缺失或越界基线不能证明还原。 */
    public Set<String> restoredPaths() {
        Context context = current.get();
        if (context == null) {
            return Set.of();
        }
        synchronized (context) {
            Set<String> restored = new LinkedHashSet<>();
            for (SnapshotEntry entry : context.entries) {
                try {
                    Path rootDir = entryRoot(context.workspace, entry);
                    Path file = entryTarget(context.workspace, entry);
                    if (!file.startsWith(rootDir) || Files.isSymbolicLink(file)) {
                        continue;
                    }
                    if (!entry.existed()) {
                        if (Files.notExists(file, LinkOption.NOFOLLOW_LINKS)) {
                            restored.add(entry.path());
                        }
                    } else if (entry.originalHash() != null && Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)
                        && file.toRealPath().startsWith(rootDir.toRealPath())
                        && entry.originalHash().equals(hashIfRegularFile(file))) {
                        restored.add(entry.path());
                    }
                } catch (IOException | RuntimeException ignored) {
                    // 检查失败的路径继续视为已改动。
                }
            }
            return Set.copyOf(restored);
        }
    }

    @Override
    public CommandChangeTracker.Handle begin(Path workspace) {
        return begin(workspace, COMMAND_BASELINE_BUDGET_NANOS);
    }

    CommandChangeTracker.Handle begin(Path workspace, long budgetNanos) {
        settleBaseline(current.get());
        return beginTracked(workspace, budgetNanos);
    }

    private CommandChangeTracker.Handle beginTracked(Path workspace, long budgetNanos) {
        Context context = current.get();
        if (context == null) {
            return CommandChangeTracker.Handle.none();
        }
        synchronized (context) {
            Path requested = workspace.toAbsolutePath().normalize();
            Checks.isTrue(sameWorkspace(requested, context.workspace),
                () -> new IllegalStateException("命令工作区与当前运行快照不一致"));
            context.trackedCommand = true;
            // Keep the lexical root captured by bind(). Snapshot entries may already use that spelling
            // (for example /var on macOS), even when PathValidator resolved the same directory as /private/var.
            Path normalized = context.workspace;
            String id = "command_" + UUID.randomUUID();
            Path directory = commandTrackingDirectory(context.runId, id);
            try {
                Files.createDirectories(directory);
                if (shadowGit != null && shadowGit.isAvailable() && budgetNanos > 0
                    && getClass() == RunSnapshotService.class) {
                    Optional<String> tree = shadowGit.captureTree(normalized);
                    if (tree.isPresent()) {
                        List<String> preGitStatus = WorkspaceGit.insideGitRepo(normalized)
                            ? gitStatusPorcelainPaths(normalized, GIT_STATUS_PRE_TIMEOUT_MILLIS).orElse(List.of())
                            : List.of();
                        CommandBaseline baseline = new CommandBaseline(normalized.toString(), Map.of(), List.of(),
                            tree.get(), preGitStatus, System.currentTimeMillis());
                        Files.writeString(directory.resolve("baseline.json"), mapper.writeValueAsString(baseline));
                        return new CommandChangeTracker.Handle(context.runId, id);
                    }
                }
                long deadline = System.nanoTime() + budgetNanos;
                CommandBaseline baseline = commandInventory(normalized, directory.resolve("files"), deadline, Map.of());
                Files.writeString(directory.resolve("baseline.json"), mapper.writeValueAsString(baseline));
                return new CommandChangeTracker.Handle(context.runId, id);
            } catch (IOException | RuntimeException e) {
                try {
                    FileTrees.delete(directory);
                } catch (IOException cleanupFailure) {
                    log.warn("建立命令前文件基线失败后清理目录失败 {}", directory, cleanupFailure);
                }
                if (e instanceof RuntimeException runtime) {
                    throw runtime;
                }
                throw new UncheckedIOException("建立命令前文件基线失败：" + describe(e), (IOException)e);
            }
        }
    }

    /** 错误信息必须带异常类型与消息，否则调用方只能看到一句“失败”，无法定位是锁文件、超时还是路径。 */
    private static String describe(Exception error) {
        String message = error.getMessage();
        return error.getClass().getSimpleName() + (message == null || message.isBlank() ? "" : ": " + message);
    }

    /** Recognize platform path aliases without rewriting the snapshot's lexical workspace root. */
    private static boolean sameWorkspace(Path left, Path right) {
        if (left.equals(right)) {
            return true;
        }
        try {
            return Files.isSameFile(left, right);
        } catch (IOException e) {
            return false;
        }
    }

    private void cleanupCommandSnapshots(Context context) {
        Path commands = context.directory.resolve("commands");
        if (!Files.isDirectory(commands)) {
            return;
        }
        try (Stream<Path> entries = Files.list(commands)) {
            Instant staleBefore = Instant.now().minusSeconds(COMMAND_BASELINE_MAX_AGE_SECONDS);
            for (Path entry : entries.toList()) {
                Path baseline = entry.resolve("baseline.json");
                if (!Files.exists(baseline) || Files.getLastModifiedTime(baseline).toInstant().isBefore(staleBefore)) {
                    FileTrees.delete(entry);
                }
            }
            try (Stream<Path> remaining = Files.list(commands)) {
                if (remaining.findAny().isEmpty()) {
                    Files.deleteIfExists(commands);
                }
            }
        } catch (IOException e) {
            log.warn("清理命令快照失败 {}", context.runId, e);
        }
    }

    @Override
    public CommandChangeTracker.Result finish(CommandChangeTracker.Handle handle) {
        if (handle == null || !handle.active()) {
            return CommandChangeTracker.Result.empty();
        }
        Context active = activeContexts.get(handle.runId());
        Object finishLock = active != null ? active : commandFinishLock(handle.runId(), handle.id());
        synchronized (finishLock) {
            Path directory = commandTrackingDirectory(handle.runId(), handle.id());
            Path resultFile = directory.resolve("result.json");
            if (Files.isRegularFile(resultFile)) {
                try {
                    return mapper.readValue(Files.readString(resultFile), CommandChangeTracker.Result.class);
                } catch (IOException e) {
                    return new CommandChangeTracker.Result(List.of(), false, "命令变更结果损坏");
                } finally {
                    pruneCommandBaseline(directory);
                }
            }
            Path baselineFile = directory.resolve("baseline.json");
            if (!Files.isRegularFile(baselineFile)) {
                pruneCommandBaseline(directory);
                return new CommandChangeTracker.Result(List.of(), false, "命令前文件基线不存在或已过期");
            }
            try {
                CommandBaseline baseline = mapper.readValue(Files.readString(baselineFile), CommandBaseline.class);
                Path workspace = Path.of(baseline.workspace()).toAbsolutePath().normalize();
                if (ShadowGitSnapshotStore.isValidTree(baseline.shadowTree()) && shadowGit != null) {
                    CommandChangeTracker.Result shadowResult = finishShadowCommand(handle, workspace, baseline);
                    Files.writeString(resultFile, mapper.writeValueAsString(shadowResult));
                    return shadowResult;
                }
                CommandBaseline after = commandInventory(workspace, null, 0, baseline.files());
                Set<String> untracked = new LinkedHashSet<>(baseline.skipped());
                untracked.addAll(after.skipped());
                Set<String> names = new LinkedHashSet<>(baseline.files().keySet());
                names.addAll(after.files().keySet());
                names.removeAll(untracked);
                List<String> changed = names.stream()
                    .filter(name -> !Objects.equals(
                        baseline.files().get(name) == null ? null : baseline.files().get(name).hash(),
                        after.files().get(name) == null ? null : after.files().get(name).hash()))
                    .sorted().toList();
                Set<String> ignoredOutputs = gitIgnoredUntracked(workspace, changed);
                if (!ignoredOutputs.isEmpty()) {
                    changed = changed.stream().filter(name -> !ignoredOutputs.contains(name)).toList();
                }
                for (String name : changed) {
                    CommandFile before = baseline.files().get(name);
                    byte[] content = null;
                    if (before != null && before.backedUp()) {
                        Path backup = directory.resolve("files").resolve(name).normalize();
                        Checks.isTrue(
                            backup.startsWith(directory.resolve("files").normalize()) && Files.isRegularFile(backup),
                            () -> new IOException("命令基线备份缺失: " + name));
                        content = Files.readAllBytes(backup);
                    }
                    externalChangeForRun(handle.runId(), workspace.resolve(name),
                        new SnapshotSink.FileSnapshot(before != null, content, before == null ? "" : before.hash()));
                }
                String warning = skippedWarning(untracked);
                long metadataOnlyFiles = baseline.files().values().stream().filter(CommandFile::metadataOnly).count();
                if (metadataOnlyFiles > 0) {
                    if (!warning.isBlank()) {
                        warning += "；";
                    }
                    warning += metadataOnlyFiles + " 个文件仅按大小和修改时间检测变化，未保存原内容，可能漏报同大小、同修改时间的改动。";
                }
                CommandChangeTracker.Result result = new CommandChangeTracker.Result(changed, true, warning);
                Files.writeString(resultFile, mapper.writeValueAsString(result));
                return result;
            } catch (IOException | RuntimeException e) {
                CommandChangeTracker.Result result = new CommandChangeTracker.Result(List.of(), false,
                    e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage());
                try {
                    Files.writeString(resultFile, mapper.writeValueAsString(result));
                } catch (IOException writeFailure) {
                    log.warn("写入命令差异结果文件失败 {}", resultFile, writeFailure);
                }
                return result;
            } finally {
                pruneCommandBaseline(directory);
            }
        }
    }

    private CommandChangeTracker.Result finishShadowCommand(CommandChangeTracker.Handle handle, Path workspace,
        CommandBaseline baseline) {
        String beforeTree = baseline.shadowTree();
        Optional<String> afterTreeOpt = captureShadowPostTree(workspace);
        if (afterTreeOpt.isEmpty()) {
            // 进程刚退出时 Windows/构建工具可能仍在短时释放句柄或刷盘；短暂退避后重试一次，避免把 exit 0 误判为快照失败。
            try {
                Thread.sleep(150L);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            }
            afterTreeOpt = captureShadowPostTree(workspace);
        }
        if (afterTreeOpt.isEmpty()) {
            log.warn("Shadow Git 命令后置快照连续两次捕获失败，尝试降级核对变更 runId={} commandId={} workspace={} beforeTree={}",
                handle.runId(), handle.id(), workspace, beforeTree);
            return fallbackAfterShadowCaptureFailure(handle, workspace, baseline);
        }
        Optional<List<String>> diffOpt = shadowGit.diffNames(workspace, beforeTree, afterTreeOpt.get());
        if (diffOpt.isEmpty()) {
            log.warn("Shadow Git diff-tree 失败，尝试降级核对变更 runId={} commandId={} workspace={} beforeTree={}",
                handle.runId(), handle.id(), workspace, beforeTree);
            return fallbackAfterShadowCaptureFailure(handle, workspace, baseline);
        }
        List<String> changed = filterGitIgnored(workspace, diffOpt.get());
        recordExternalChangesFromTree(handle.runId(), workspace, beforeTree, changed);
        return new CommandChangeTracker.Result(changed, true, "");
    }

    private Optional<String> captureShadowPostTree(Path workspace) {
        Function<Path, Optional<String>> override = this.shadowPostCaptureOverride;
        return override != null ? override.apply(workspace) : shadowGit.captureTree(workspace);
    }

    private CommandChangeTracker.Result fallbackAfterShadowCaptureFailure(CommandChangeTracker.Handle handle,
        Path workspace, CommandBaseline baseline) {
        if (workspace == null || !Files.isDirectory(workspace)) {
            log.warn("Shadow Git 后置快照降级失败：工作区不存在 runId={} workspace={}", handle.runId(), workspace);
            return new CommandChangeTracker.Result(List.of(), false, "命令执行后捕获 Shadow Git 快照失败，且工作区不可访问无法降级核对");
        }
        if (WorkspaceGit.insideGitRepo(workspace)) {
            return fallbackViaGitStatus(handle, workspace, baseline);
        }
        return fallbackViaLightweightScan(handle, workspace, baseline);
    }

    private CommandChangeTracker.Result fallbackViaGitStatus(CommandChangeTracker.Handle handle, Path workspace,
        CommandBaseline baseline) {
        Function<Path, Optional<List<String>>> override = this.gitStatusOverride;
        Optional<List<String>> afterStatusOpt = override != null ? override.apply(workspace)
            : gitStatusPorcelainPaths(workspace, GIT_STATUS_TIMEOUT_MILLIS);
        if (afterStatusOpt.isEmpty()) {
            log.warn("Shadow Git 后置快照降级失败：git status 不可用 runId={} workspace={}", handle.runId(), workspace);
            return new CommandChangeTracker.Result(List.of(), false,
                "命令执行后捕获 Shadow Git 快照失败，且工作区 git status --porcelain 降级核对失败");
        }
        Set<String> candidates = new LinkedHashSet<>(baseline.beforeGitStatusPaths());
        candidates.addAll(afterStatusOpt.get());
        List<String> visible = filterGitIgnored(workspace, new ArrayList<>(candidates));
        List<String> changed =
            verifyChangedCandidatesAgainstTree(handle.runId(), workspace, baseline.shadowTree(), visible);
        log.warn("Shadow Git 后置快照已降级完成变更核对 mode=git-status runId={} commandId={} changedCount={}", handle.runId(),
            handle.id(), changed.size());
        return new CommandChangeTracker.Result(changed, true, "Shadow Git 后置快照捕获失败，已降级通过工作区 git status 完成变更核对");
    }

    private CommandChangeTracker.Result fallbackViaLightweightScan(CommandChangeTracker.Handle handle, Path workspace,
        CommandBaseline baseline) {
        long minMtime = baseline.startedAtMillis() > 0L
            ? Math.max(0L, baseline.startedAtMillis() - FALLBACK_MTIME_SKEW_MILLIS) : 0L;
        long deadline = System.nanoTime() + FALLBACK_LIGHTWEIGHT_TIMEOUT_NANOS;
        List<String> recentlyTouched = new ArrayList<>();
        int[] visited = {0};
        String[] abortReason = {null};
        try {
            Files.walkFileTree(workspace, new SimpleFileVisitor<>() {
                @Override
                public FileVisitResult preVisitDirectory(Path directory, BasicFileAttributes attributes) {
                    if (System.nanoTime() >= deadline) {
                        abortReason[0] = "扫描超时";
                        return FileVisitResult.TERMINATE;
                    }
                    if (!directory.equals(workspace)
                        && (directory.toAbsolutePath().normalize().startsWith(RunSnapshotService.this.root)
                            || COMMAND_IGNORED_DIRECTORIES.contains(directory.getFileName().toString()))) {
                        return FileVisitResult.SKIP_SUBTREE;
                    }
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult visitFile(Path file, BasicFileAttributes attributes) {
                    if (!attributes.isRegularFile() || Files.isSymbolicLink(file)) {
                        return FileVisitResult.CONTINUE;
                    }
                    visited[0]++;
                    if (visited[0] > FALLBACK_LIGHTWEIGHT_MAX_FILES) {
                        abortReason[0] = "文件数超过轻量核对上限 " + FALLBACK_LIGHTWEIGHT_MAX_FILES;
                        return FileVisitResult.TERMINATE;
                    }
                    if ((visited[0] & 0x3F) == 0 && System.nanoTime() >= deadline) {
                        abortReason[0] = "扫描超时";
                        return FileVisitResult.TERMINATE;
                    }
                    if (minMtime == 0L || attributes.lastModifiedTime().toMillis() >= minMtime) {
                        recentlyTouched.add(workspace.relativize(file).toString().replace('\\', '/'));
                    }
                    return FileVisitResult.CONTINUE;
                }
            });
        } catch (IOException | RuntimeException failure) {
            log.warn("Shadow Git 后置快照轻量降级扫描失败 runId={} workspace={}", handle.runId(), workspace, failure);
            return new CommandChangeTracker.Result(List.of(), false,
                "命令执行后捕获 Shadow Git 快照失败，且轻量文件核对失败：" + describe(failure));
        }
        if (abortReason[0] != null) {
            log.warn("Shadow Git 后置快照轻量降级中止 runId={} workspace={} reason={}", handle.runId(), workspace,
                abortReason[0]);
            return new CommandChangeTracker.Result(List.of(), false,
                "命令执行后捕获 Shadow Git 快照失败，且轻量文件核对中止（" + abortReason[0] + "）");
        }
        List<String> changed =
            verifyChangedCandidatesAgainstTree(handle.runId(), workspace, baseline.shadowTree(), recentlyTouched);
        log.warn("Shadow Git 后置快照已降级完成变更核对 mode=lightweight-scan runId={} commandId={} changedCount={}", handle.runId(),
            handle.id(), changed.size());
        return new CommandChangeTracker.Result(changed, true, "Shadow Git 后置快照捕获失败，已降级通过轻量文件变更核对");
    }

    private List<String> verifyChangedCandidatesAgainstTree(String runId, Path workspace, String beforeTree,
        List<String> candidates) {
        List<String> changed = new ArrayList<>();
        for (String name : candidates) {
            Path resolved = workspace.resolve(name).normalize();
            if (!resolved.startsWith(workspace)) {
                continue;
            }
            Optional<byte[]> beforeBytesOpt = shadowGit.readBlob(workspace, beforeTree, name);
            boolean existsNow = Files.isRegularFile(resolved);
            if (beforeBytesOpt.isPresent()) {
                byte[] beforeBytes = beforeBytesOpt.get();
                if (!existsNow || isDiskFileDifferent(resolved, beforeBytes)) {
                    changed.add(name);
                    externalChangeForRun(runId, resolved,
                        new SnapshotSink.FileSnapshot(true, beforeBytes, hash(beforeBytes)));
                }
            } else if (existsNow) {
                changed.add(name);
                externalChangeForRun(runId, resolved, new SnapshotSink.FileSnapshot(false, null, ""));
            }
        }
        return changed.stream().distinct().sorted().toList();
    }

    private static boolean isDiskFileDifferent(Path file, byte[] beforeBytes) {
        try {
            long size = Files.size(file);
            if (size != beforeBytes.length) {
                return true;
            }
            if (size > MAX_FALLBACK_FILE_BYTES) {
                return true;
            }
            return !Arrays.equals(beforeBytes, Files.readAllBytes(file));
        } catch (IOException unreadable) {
            return true;
        }
    }

    private List<String> filterGitIgnored(Path workspace, List<String> paths) {
        if (paths.isEmpty()) {
            return List.of();
        }
        Set<String> ignoredOutputs = gitIgnoredUntracked(workspace, paths);
        if (ignoredOutputs.isEmpty()) {
            return paths;
        }
        return paths.stream().filter(name -> !ignoredOutputs.contains(name)).toList();
    }

    private void recordExternalChangesFromTree(String runId, Path workspace, String beforeTree, List<String> changed) {
        for (String name : changed) {
            Optional<byte[]> beforeBytes = shadowGit.readBlob(workspace, beforeTree, name);
            boolean existed = beforeBytes.isPresent();
            byte[] content = beforeBytes.orElse(null);
            String beforeHash = existed ? hash(content) : "";
            externalChangeForRun(runId, workspace.resolve(name),
                new SnapshotSink.FileSnapshot(existed, content, beforeHash));
        }
    }

    /** 跨平台调用 {@code git status --porcelain=v1 -z --untracked-files=all} 提取变更与未跟踪相对路径。 */
    static Optional<List<String>> gitStatusPorcelainPaths(Path workspace, long timeoutMillis) {
        if (workspace == null || !Files.isDirectory(workspace)) {
            return Optional.empty();
        }
        var builder = new ProcessBuilder("git", "status", "--porcelain=v1", "-z", "--untracked-files=all")
            .directory(workspace.toFile());
        try {
            var captured = ProcessSupport.captureStdoutUtf8WithStdin(builder, new byte[0],
                Duration.ofMillis(timeoutMillis), 4 * 1024 * 1024);
            if (captured.exitCode() != 0) {
                return Optional.empty();
            }
            return Optional.of(parseGitStatusPorcelainZ(captured.output()));
        } catch (IOException | TimeoutException | RuntimeException failure) {
            log.debug("读取工作区 git status 失败 workspace={}", workspace, failure);
            return Optional.empty();
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return Optional.empty();
        }
    }

    static List<String> parseGitStatusPorcelainZ(String raw) {
        if (raw == null || raw.isEmpty()) {
            return List.of();
        }
        String[] tokens = raw.split("\0", -1);
        Set<String> paths = new LinkedHashSet<>();
        for (int i = 0; i < tokens.length; i++) {
            String entry = tokens[i];
            if (entry.length() < 4) {
                continue;
            }
            char statusX = entry.charAt(0);
            char statusY = entry.charAt(1);
            String path = entry.substring(3).replace('\\', '/');
            if (!path.isEmpty() && !path.endsWith("/")) {
                paths.add(path);
            }
            if ((statusX == 'R' || statusX == 'C' || statusY == 'R' || statusY == 'C') && i + 1 < tokens.length) {
                String oldPath = tokens[++i].replace('\\', '/');
                if (!oldPath.isEmpty() && !oldPath.endsWith("/")) {
                    paths.add(oldPath);
                }
            }
        }
        return paths.stream().sorted().toList();
    }

    /** 释放占磁盘的整仓 files/ 副本与 baseline.json，保留轻量的 result.json 供同轮幂等重复查询。 */
    private void pruneCommandBaseline(Path directory) {
        try {
            Path files = directory.resolve("files");
            if (Files.exists(files)) {
                FileTrees.delete(files);
            }
            Files.deleteIfExists(directory.resolve("baseline.json"));
        } catch (IOException e) {
            log.warn("清理命令临时快照副本失败 {}", directory, e);
        }
    }

    /**
     * 过滤构建/编译命令生成的 Git 忽略产物（如 Maven/Vite 写出的静态资源），避免它们污染 changedFiles 并把先前通过的检查标成 CHECKS_STALE。
     * {@code git check-ignore} 默认不命中已跟踪文件；非 Git 目录、git 不可用或超时一律回退保留原清单。
     */
    static Set<String> gitIgnoredUntracked(Path workspace, List<String> relativePaths) {
        if (workspace == null || relativePaths == null || relativePaths.isEmpty()
            || !WorkspaceGit.insideGitRepo(workspace)) {
            return Set.of();
        }
        ByteArrayOutputStream stdin = new ByteArrayOutputStream();
        for (String path : relativePaths) {
            stdin.writeBytes(path.getBytes(StandardCharsets.UTF_8));
            stdin.write(0);
        }
        var builder = new ProcessBuilder("git", "check-ignore", "--stdin", "-z").directory(workspace.toFile());
        try {
            var captured = ProcessSupport.captureStdoutUtf8WithStdin(builder, stdin.toByteArray(),
                Duration.ofMillis(GIT_IGNORE_TIMEOUT_MILLIS), 4 * 1024 * 1024);
            if (captured.exitCode() != 0 || captured.output().isEmpty()) {
                return Set.of();
            }
            return parseNullSeparatedPaths(captured.output());
        } catch (IOException | TimeoutException | RuntimeException ignored) {
            return Set.of();
        } catch (InterruptedException ignored) {
            Thread.currentThread().interrupt();
            return Set.of();
        }
    }

    private static Set<String> parseNullSeparatedPaths(String raw) {
        Set<String> ignored = new HashSet<>();
        for (String token : raw.split("\0", -1)) {
            if (!token.isEmpty()) {
                ignored.add(token.replace('\\', '/'));
            }
        }
        return ignored;
    }

    private CommandBaseline commandInventory(Path workspace, Path backupRoot, long deadlineNanos,
        Map<String, CommandFile> beforeFiles) throws IOException {
        LinkedHashMap<String, CommandFile> files = new LinkedHashMap<>();
        LinkedHashSet<String> skipped = new LinkedHashSet<>();
        int[] count = {0};
        long[] backedUpBytes = {0L};
        boolean[] degraded = {false};
        Files.walkFileTree(workspace, new SimpleFileVisitor<>() {
            @Override
            public FileVisitResult preVisitDirectory(Path directory, BasicFileAttributes attributes) {
                if (!directory.equals(workspace)
                    && (directory.toAbsolutePath().normalize().startsWith(RunSnapshotService.this.root)
                        || COMMAND_IGNORED_DIRECTORIES.contains(directory.getFileName().toString()))) {
                    return FileVisitResult.SKIP_SUBTREE;
                }
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult visitFile(Path file, BasicFileAttributes attributes) throws IOException {
                if (!attributes.isRegularFile() || Files.isSymbolicLink(file)) {
                    return FileVisitResult.CONTINUE;
                }
                count[0]++;
                Checks.isTrue(count[0] <= MAX_COMMAND_FILES,
                    () -> new IOException("工作区可跟踪文件超过上限 " + MAX_COMMAND_FILES));
                String relative = workspace.relativize(file).toString().replace('\\', '/');
                if (!degraded[0] && backupRoot != null && ((count[0] - 1) & 0x1F) == 0
                    && System.nanoTime() - deadlineNanos >= 0) {
                    // 超时后不再读内容：改用大小+修改时间指纹，基线仍然完整，只是精度降低。
                    degraded[0] = true;
                }
                CommandFile before = beforeFiles.get(relative);
                // 降级过的路径在命令后也要用元数据；异种指纹比较会把未改动的文件判成改动。
                if (degraded[0] || (before != null && before.metadataOnly())) {
                    files.put(relative, new CommandFile(
                        "stat:" + attributes.size() + ":" + attributes.lastModifiedTime().toMillis(), false));
                    return FileVisitResult.CONTINUE;
                }
                Path target = backupRoot == null ? null : backupRoot.resolve(relative).normalize();
                Checks.isTrue(target == null || target.startsWith(backupRoot.normalize()),
                    () -> new IOException("非法命令基线路径"));
                try {
                    files.put(relative, recordCommandFile(file, attributes, target, backedUpBytes));
                } catch (IOException e) {
                    // 被占用、无权限或临时消失的文件不能拖垮整份基线：跳过它，由 finish 明确报告。
                    skipped.add(relative);
                }
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult visitFileFailed(Path file, IOException error) throws IOException {
                if (workspace.equals(file)) {
                    throw error;
                }
                skipped.add(workspace.relativize(file).toString().replace('\\', '/'));
                return FileVisitResult.CONTINUE;
            }
        });
        return new CommandBaseline(workspace.toString(), Map.copyOf(files), List.copyOf(skipped));
    }

    /** 读取单个文件的基线指纹与备份；读不了就抛 IOException，由调用方跳过而不是放弃整份基线。 */
    CommandFile recordCommandFile(Path file, BasicFileAttributes attributes, Path backupTarget, long[] backedUpBytes)
        throws IOException {
        long size = attributes.size();
        String hash = size <= MAX_COMMAND_HASH_BYTES ? hashIfRegularFile(file)
            : "large:" + size + ":" + attributes.lastModifiedTime().toMillis();
        boolean copied = false;
        if (backupTarget != null && size <= MAX_SNAPSHOT_BYTES && backedUpBytes[0] + size <= MAX_COMMAND_BACKUP_BYTES) {
            Files.createDirectories(backupTarget.getParent());
            Files.copy(file, backupTarget, StandardCopyOption.REPLACE_EXISTING);
            backedUpBytes[0] += size;
            copied = true;
        }
        return new CommandFile(hash, copied);
    }

    /** 读不了的文件既不能被当成“没有改动”，也不该让整份基线失败；单独说明它们没进追踪。 */
    private static String skippedWarning(Set<String> untracked) {
        if (untracked.isEmpty()) {
            return "";
        }
        List<String> names = untracked.stream().sorted().toList();
        String sample = String.join("、", names.subList(0, Math.min(5, names.size())));
        return untracked.size() + " 个文件读不了（被占用、无权限或临时消失），没有进入命令前文件基线，" + "这些文件的改动不在本轮差异/回滚追踪内，不能据此认为它们没有改动：" + sample
            + (names.size() > 5 ? " 等" : "");
    }

    private Path commandTrackingDirectory(String runId, String id) {
        Checks.isTrue(id != null && id.matches("command_[A-Za-z0-9-]{1,160}"),
            () -> new IllegalArgumentException("非法命令基线标识符"));
        return root.resolve(sanitize(runId)).resolve("commands").resolve(id).normalize();
    }

    record CommandBaseline(String workspace, Map<String, CommandFile> files, List<String> skipped, String shadowTree,
        List<String> beforeGitStatusPaths, long startedAtMillis) {
        CommandBaseline {
            files = Copies.map(files);
            skipped = Copies.list(skipped);
            shadowTree = shadowTree == null || shadowTree.isBlank() ? null : shadowTree;
            beforeGitStatusPaths = Copies.list(beforeGitStatusPaths);
        }

        CommandBaseline(String workspace, Map<String, CommandFile> files, List<String> skipped) {
            this(workspace, files, skipped, null, List.of(), 0L);
        }

        CommandBaseline(String workspace, Map<String, CommandFile> files, List<String> skipped, String shadowTree) {
            this(workspace, files, skipped, shadowTree, List.of(), 0L);
        }
    }

    record CommandFile(String hash, boolean backedUp) {
        boolean metadataOnly() {
            return hash != null && hash.startsWith("stat:");
        }
    }

    /**
     * 返回本轮首次写入前的文本。新建文件返回 {@code null}；快照缺失或内容不是可检查文本时抛异常。
     */
    public String originalText(String relativePath) {
        Context context = current.get();
        Checks.isTrue(context != null && relativePath != null && !relativePath.isBlank(),
            () -> new IllegalStateException("当前运行没有可用的写前快照"));
        synchronized (context) {
            String key = relativePath.replace('\\', '/');
            SnapshotEntry entry =
                Checks.isNotNull(findEntry(context, key), () -> new IllegalStateException("缺少写前快照: " + key));
            if (!entry.existed()) {
                return null;
            }
            Path filesDir = context.directory().resolve("files").toAbsolutePath().normalize();
            Path backup = storagePath(filesDir, entry);
            Checks.isTrue(!backup.equals(filesDir) && backup.startsWith(filesDir) && Files.isRegularFile(backup),
                () -> new IllegalStateException("写前快照不可读: " + key));
            try {
                Checks.isTrue(Files.size(backup) <= MAX_SNAPSHOT_BYTES,
                    () -> new IllegalStateException("写前快照超过文本检查上限: " + key));
                byte[] bytes = Files.readAllBytes(backup);
                Checks.isTrue(!Texts.isBinary(bytes), () -> new IllegalStateException("写前快照不是文本: " + key));
                return new String(bytes, StandardCharsets.UTF_8);
            } catch (IOException e) {
                throw new UncheckedIOException("读取写前快照失败: " + key, e);
            }
        }
    }

    @Override
    public void beforeWrite(Path file) {
        settleBaseline(current.get());
        recordBeforeWrite(file);
    }

    private void recordBeforeWrite(Path file) {
        Context context = current.get();
        if (context == null) {
            return;
        }
        synchronized (context) {
            if (context.finished) {
                return;
            }
            Path absolute = file.toAbsolutePath().normalize();
            ResolvedTarget resolved = Checks.isNotNull(resolveTarget(context, absolute),
                () -> new IllegalStateException("拒绝快照工作区之外的路径: " + absolute));
            String key = resolved.key;
            if (!context.recorded.add(key)) {
                try {
                    if (context.writtenHashes.containsKey(key)
                        && !Objects.equals(context.writtenHashes.get(key), hashIfRegularFile(absolute))) {
                        context.conflicts.add(key);
                    }
                } catch (IOException e) {
                    throw new UncheckedIOException("检查外部修改失败: " + key, e);
                }
                return;
            }

            boolean existed = Files.isRegularFile(absolute);
            String originalHash;
            try {
                originalHash = hashIfRegularFile(absolute);
            } catch (IOException e) {
                context.recorded.remove(key);
                throw new UncheckedIOException("读取文件指纹失败: " + key, e);
            }
            SnapshotEntry entry = new SnapshotEntry(key, existed, originalHash, null, resolved.root);
            if (existed) {
                try {
                    long size = Files.size(absolute);
                    if (size > MAX_SNAPSHOT_BYTES) {
                        log.warn("{} 有 {} 字节，超过快照上限，跳过备份；本次运行无法回滚这个文件", key, size);
                    } else {
                        Path filesDir = context.directory().resolve("files").toAbsolutePath().normalize();
                        Path target = storagePath(filesDir, entry);
                        Checks.isTrue(!target.equals(filesDir) && target.startsWith(filesDir),
                            () -> new IllegalStateException("非法快照备份路径: " + key));
                        Files.createDirectories(target.getParent());
                        Files.copy(absolute, target, StandardCopyOption.REPLACE_EXISTING);
                    }
                } catch (IOException e) {
                    context.recorded.remove(key);
                    throw new UncheckedIOException("备份 " + key + " 失败", e);
                }
            }
            context.entries.add(entry);
            persist(context);
        }
    }

    @Override
    public void afterWrite(Path file) {
        Context context = current.get();
        if (context == null) {
            return;
        }
        synchronized (context) {
            if (context.finished) {
                return;
            }
            Path absolute = file.toAbsolutePath().normalize();
            ResolvedTarget resolved = resolveTarget(context, absolute);
            if (resolved == null) {
                return;
            }
            String key = resolved.key;
            if (!context.recorded.contains(key)) {
                return;
            }
            SnapshotEntry entry = findEntry(context, key);
            if (entry == null) {
                return;
            }
            try {
                context.writtenHashes.put(key, hashIfRegularFile(file));
            } catch (IOException e) {
                context.conflicts.add(key);
                throw new UncheckedIOException("记录工具写入指纹失败: " + key, e);
            }
            keepCompletedContent(context, entry, context.writtenHashes.get(key), true);
        }
    }

    private static SnapshotEntry findEntry(Context context, String key) {
        for (SnapshotEntry candidate : context.entries) {
            if (candidate.path().equals(key)) {
                return candidate;
            }
        }
        return null;
    }

    /** Import a command-discovered change using the pre-command bytes, never the already changed file. */
    @Override
    public void externalChange(Path file, SnapshotSink.FileSnapshot original) {
        externalChangeForRun(null, file, original);
    }

    private void externalChangeForRun(String runId, Path file, SnapshotSink.FileSnapshot original) {
        settleBaseline(resolveContext(runId));
        recordExternalChange(runId, file, original);
    }

    private void recordExternalChange(String runId, Path file, SnapshotSink.FileSnapshot original) {
        Context context = resolveContext(runId);
        if (context == null) {
            return;
        }
        synchronized (context) {
            if (context.finished) {
                return;
            }
            Path absolute = file.toAbsolutePath().normalize();
            ResolvedTarget resolved = Checks.isNotNull(resolveTarget(context, absolute),
                () -> new IllegalStateException("拒绝记录工作区之外的命令变更: " + absolute));
            String key = resolved.key;
            try {
                String currentHash = hashIfRegularFile(absolute);
                if (!context.recorded.add(key)) {
                    updateExistingExternalChange(context, key, original, currentHash);
                    return;
                }

                boolean existed = original != null && original.existed();
                byte[] content = original == null ? null : original.content();
                String originalHash = original == null ? null : original.hash();
                if (existed && content != null && (originalHash == null || originalHash.isBlank())) {
                    originalHash = hash(content);
                }
                SnapshotEntry entry = new SnapshotEntry(key, existed, originalHash, currentHash, resolved.root);
                if (existed && content != null) {
                    Path filesDir = context.directory().resolve("files").toAbsolutePath().normalize();
                    Path target = storagePath(filesDir, entry);
                    Checks.isTrue(!target.equals(filesDir) && target.startsWith(filesDir),
                        () -> new IllegalStateException("非法命令快照路径: " + key));
                    Files.createDirectories(target.getParent());
                    Files.write(target, content);
                }
                context.entries.add(entry);
                context.writtenHashes.put(key, currentHash);
                keepCompletedContent(context, entry, currentHash, true);
                persist(context);
            } catch (IOException e) {
                throw new UncheckedIOException("记录命令变更失败: " + key, e);
            }
        }
    }

    private void updateExistingExternalChange(Context context, String key, SnapshotSink.FileSnapshot original,
        String currentHash) {
        String expected = context.writtenHashes.get(key);
        if (expected != null && original != null && original.hash() != null && !original.hash().isBlank()
            && !Objects.equals(expected, original.hash())) {
            context.conflicts.add(key);
        }
        context.writtenHashes.put(key, currentHash);
        SnapshotEntry existing = findEntry(context, key);
        if (existing != null) {
            keepCompletedContent(context, existing, currentHash, true);
        }
        persist(context);
    }

    /**
     * 把本轮完成时的文件内容另存一份，供之后生成改动卡使用。
     *
     * <p>改动卡要回答的是「这一轮改了什么」，不是「磁盘现在和记录还能不能对上」。
     * 写完就把内容留在手里，事后手工改动、{@code git stash}、删掉文件都不会把这一轮的数字变成 0。
     * 超过备份上限的文件不复制，差异回退到读当前磁盘；副本坏了由读取端按指纹识别。
     *
     * @param replace 写完之后立刻存的是最新内容，要覆盖旧副本；轮末补存时不能覆盖写的时候留下的那一份
     */
    private void keepCompletedContent(Context context, SnapshotEntry entry, String completedHash, boolean replace) {
        Path directory = context.directory().resolve(COMPLETED_DIR).toAbsolutePath().normalize();
        Path target = storagePath(directory, entry);
        if (target.equals(directory) || !target.startsWith(directory)) {
            return;
        }
        try {
            if (completedHash == null) {
                Files.deleteIfExists(target);
                return;
            }
            if (!replace && Files.isRegularFile(target, LinkOption.NOFOLLOW_LINKS)) {
                return;
            }
            Path rootDir = entryRoot(context.workspace, entry);
            Path source = entryTarget(context.workspace, entry);
            if (!source.startsWith(rootDir) || !Files.isRegularFile(source, LinkOption.NOFOLLOW_LINKS)
                || Files.size(source) > MAX_SNAPSHOT_BYTES) {
                return;
            }
            Files.createDirectories(target.getParent());
            Files.copy(source, target, StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException e) {
            log.debug("保存 {} 的完成态副本失败", entry.path(), e);
        }
    }

    /** 读取某次运行的文件清单；旧运行或快照已清理时返回 {@code null}。 */
    public SnapshotMeta meta(String runId) {
        Path metaFile = root.resolve(sanitize(runId)).resolve(META_FILE);
        if (!Files.isRegularFile(metaFile)) {
            return null;
        }
        try {
            return readMeta(metaFile);
        } catch (IOException e) {
            throw new UncheckedIOException("读取快照元数据失败", e);
        }
    }

    /** 旧快照没有 recovered 字段；按事件回放同样的兼容口径，把缺失的原始布尔读成 false。 */
    private SnapshotMeta readMeta(Path metaFile) throws IOException {
        return mapper.readerFor(SnapshotMeta.class).without(DeserializationFeature.FAIL_ON_NULL_FOR_PRIMITIVES)
            .readValue(Files.readString(metaFile));
    }

    /** 按完成时的内容读取审阅补丁，旧快照没有这份记录。 */
    public RunChangeReport changes(String runId) {
        Path file = root.resolve(sanitize(runId)).resolve(CHANGES_FILE);
        if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) {
            return null;
        }
        try {
            RunChangeReport report = mapper.readValue(Files.readString(file), RunChangeReport.class);
            return runId.equals(report.runId()) ? report : null;
        } catch (IOException e) {
            throw new UncheckedIOException("读取本轮差异失败", e);
        }
    }

    /** 回退预览的单文件 Unified Diff 详情（展示从「当前磁盘」回退到「目标检查点」的变化）。 */
    public record FileDiff(String path, String status, int added, int removed, String diff, String note) {
    }

    public record RestorePreview(List<String> files, List<String> conflicts, List<String> unavailable, boolean ready,
        boolean canForce, List<FileDiff> diffs) {
        public RestorePreview {
            files = Copies.list(files);
            conflicts = Copies.list(conflicts);
            unavailable = Copies.list(unavailable);
            diffs = Copies.list(diffs);
        }

        public RestorePreview(List<String> files, List<String> conflicts, List<String> unavailable) {
            this(files, conflicts, unavailable, conflicts.isEmpty() && unavailable.isEmpty(),
                !conflicts.isEmpty() && unavailable.isEmpty(), List.of());
        }

        public RestorePreview(List<String> files, List<String> conflicts, List<String> unavailable, boolean ready) {
            this(files, conflicts, unavailable, ready, !conflicts.isEmpty() && unavailable.isEmpty(), List.of());
        }
    }

    /** 回退前自动创建的撤销点：用于「撤销本次回退」。 */
    public record UndoFile(String path, byte[] beforeRestore, byte[] afterRestore, String beforeHash, String afterHash,
        String root) {
        public UndoFile {
            root = root == null || root.isBlank() ? null : root;
        }

        public UndoFile(String path, byte[] beforeRestore, byte[] afterRestore, String beforeHash, String afterHash) {
            this(path, beforeRestore, afterRestore, beforeHash, afterHash, null);
        }
    }

    public record UndoRecord(String token, String sessionId, String workspace, String preRestoreTree, String createdAt,
        List<UndoFile> files) {
        public UndoRecord {
            files = Copies.list(files);
        }
    }

    /** runIds 按时间升序。先合成最终恢复目标，再检查整个链，避免逐轮回滚误判或部分覆盖。 */
    public synchronized RestorePreview preview(List<String> runIds) {
        RestorePlan plan = prepare(runIds);
        boolean ready = plan.conflicts.isEmpty() && plan.unavailable.isEmpty();
        boolean canForce = !plan.conflicts.isEmpty() && plan.unavailable.isEmpty() && plan.unsafePaths.isEmpty()
            && !plan.actions.isEmpty();
        List<FileDiff> diffs = buildPreviewDiffs(plan.actions.values());
        return new RestorePreview(List.copyOf(plan.actions.keySet()), List.copyOf(plan.conflicts),
            List.copyOf(plan.unavailable), ready, canForce, diffs);
    }

    /** 仅准备文件前后像，由历史操作日志统一应用和恢复。 */
    public synchronized List<HistoryFileChange> historyChanges(List<String> runIds) {
        return historyChanges(runIds, false);
    }

    /**
     * 准备文件前后像。{@code force=true} 时允许覆盖外部修改（前提是目标路径均通过安全校验且快照完好），
     * 调用方应在应用前调用 {@link #saveUndoPoint} 保存回退前安全点。
     */
    public synchronized List<HistoryFileChange> historyChanges(List<String> runIds, boolean force) {
        RestorePlan plan = prepare(runIds);
        Checks.isTrue(plan.unavailable.isEmpty() && plan.unsafePaths.isEmpty(),
            () -> new IllegalStateException("检查点文件不可用或路径不安全，无法回退，请重新预览"));
        Checks.isTrue(force || plan.conflicts.isEmpty(), () -> new IllegalStateException("检查点文件已变化或不可用，请重新预览"));
        return plan.actions.values().stream()
            .map(action -> new HistoryFileChange(action.workspace, action.target, action.previous, action.content))
            .toList();
    }

    /** 在执行代码回退前落盘一份安全撤销点（同时记录 Shadow Git preRestoreTree 与精确前后字节）。 */
    public synchronized String saveUndoPoint(String sessionId, List<HistoryFileChange> appliedChanges) {
        if (sessionId == null || sessionId.isBlank() || appliedChanges == null || appliedChanges.isEmpty()) {
            return null;
        }
        Path workspace = appliedChanges.getFirst().root().toAbsolutePath().normalize();
        String preRestoreTree =
            shadowGit != null && shadowGit.isAvailable() ? shadowGit.captureTree(workspace).orElse(null) : null;
        String token = "undo_" + UUID.randomUUID().toString().substring(0, 12);
        List<UndoFile> files = new ArrayList<>(appliedChanges.size());
        for (HistoryFileChange change : appliedChanges) {
            Path entryRoot = change.root().toAbsolutePath().normalize();
            String rel = entryRoot.relativize(change.target()).toString().replace('\\', '/');
            String rootValue = entryRoot.equals(workspace) ? null : entryRoot.toString();
            files.add(new UndoFile(rel, change.before(), change.after(), hash(change.before()), hash(change.after()),
                rootValue));
        }
        UndoRecord record =
            new UndoRecord(token, sessionId, workspace.toString(), preRestoreTree, Instant.now().toString(), files);
        try {
            Path file = undoFile(sessionId);
            writeContent(file, mapper.writeValueAsBytes(record));
            return token;
        } catch (IOException e) {
            log.warn("保存回退撤销点失败 {}", sessionId, e);
            return null;
        }
    }

    /** 读取指定会话最近一次代码回退自动创建的撤销点。 */
    public synchronized Optional<UndoRecord> undoPoint(String sessionId) {
        if (sessionId == null || sessionId.isBlank()) {
            return Optional.empty();
        }
        Path file = undoFile(sessionId);
        if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) {
            return Optional.empty();
        }
        try {
            return Optional.of(mapper.readValue(Files.readString(file), UndoRecord.class));
        } catch (IOException e) {
            log.warn("读取回退撤销点失败 {}", sessionId, e);
            return Optional.empty();
        }
    }

    /** 为「撤销本次回退」构造反向文件变更列表；若期间被外部再次修改且未强制则拒绝覆盖。 */
    public synchronized List<HistoryFileChange> undoHistoryChanges(String sessionId, String expectedToken,
        boolean force) {
        UndoRecord record = undoPoint(sessionId).orElseThrow(() -> new IllegalStateException("没有可撤销的代码回退记录"));
        Checks.isTrue(expectedToken == null || expectedToken.isBlank() || expectedToken.equals(record.token()),
            () -> new IllegalStateException("撤销点已过期，请刷新后重试"));
        Path workspace = Path.of(record.workspace()).toAbsolutePath().normalize();
        List<HistoryFileChange> changes = new ArrayList<>(record.files().size());
        for (UndoFile file : record.files()) {
            Path entryRoot = file.root() == null ? workspace : Path.of(file.root()).toAbsolutePath().normalize();
            Path target = entryRoot.resolve(file.path()).normalize();
            try {
                Checks.isTrue(safePath(entryRoot, target), () -> new IllegalStateException("撤销目标路径不安全：" + file.path()));
                String currentHash = hashIfRegularFile(target);
                Checks.isTrue(force || Objects.equals(currentHash, file.afterHash()),
                    () -> new IllegalStateException("文件 " + file.path() + " 在回退后已被再次修改，拒绝自动覆盖"));
                byte[] currentBytes = currentHash == null ? null : Files.readAllBytes(target);
                changes.add(new HistoryFileChange(entryRoot, target, currentBytes, file.beforeRestore()));
            } catch (IOException e) {
                throw new UncheckedIOException("准备撤销回退文件失败: " + file.path(), e);
            }
        }
        return List.copyOf(changes);
    }

    /** 清理指定会话的撤销点。 */
    public synchronized void clearUndoPoint(String sessionId) {
        if (sessionId == null || sessionId.isBlank()) {
            return;
        }
        try {
            Files.deleteIfExists(undoFile(sessionId));
        } catch (IOException e) {
            log.warn("清理回退撤销点失败 {}", sessionId, e);
        }
    }

    private Path undoFile(String sessionId) {
        return root.resolve(UNDO_DIR).resolve(sanitize(sessionId) + ".json").normalize();
    }

    private List<FileDiff> buildPreviewDiffs(Collection<RestoreAction> actions) {
        if (actions == null || actions.isEmpty()) {
            return List.of();
        }
        List<FileDiff> diffs = new ArrayList<>();
        int remainingChars = MAX_PREVIEW_DIFF_CHARS;
        for (RestoreAction action : actions) {
            if (diffs.size() >= MAX_PREVIEW_DIFF_FILES) {
                break;
            }
            String status = action.content == null ? "delete" : action.previous == null ? "recreate" : "restore";
            String currentText = decodePreviewText(action.previous);
            String targetText = decodePreviewText(action.content);
            boolean currentBinary = action.previous != null && currentText == null;
            boolean targetBinary = action.content != null && targetText == null;
            if (currentBinary || targetBinary) {
                diffs.add(new FileDiff(action.path, status, 0, 0, "", "二进制或超出预览上限文件"));
                continue;
            }
            String patch = action.content == null ? UnifiedDiff.deleteFile(action.path, currentText)
                : UnifiedDiff.create(action.path, currentText, targetText);
            if (patch.isEmpty()) {
                diffs.add(new FileDiff(action.path, status, 0, 0, "", "内容与检查点一致"));
                continue;
            }
            int[] stats = UnifiedDiff.countChanges(patch);
            String note = null;
            if (patch.length() > remainingChars) {
                if (remainingChars > 256) {
                    patch = patch.substring(0, remainingChars) + "\n...（差异过长已截断）";
                    remainingChars = 0;
                    note = "预览差异已截断";
                } else {
                    patch = "";
                    note = "预览总长度已达上限，省略逐行补丁";
                }
            } else {
                remainingChars -= patch.length();
            }
            diffs.add(new FileDiff(action.path, status, stats[0], stats[1], patch, note));
        }
        return List.copyOf(diffs);
    }

    private static String decodePreviewText(byte[] bytes) {
        if (bytes == null) {
            return null;
        }
        if (bytes.length > ChangeService.MAX_TEXT_PREVIEW_BYTES || Texts.isBinary(bytes)) {
            return null;
        }
        try {
            return StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString();
        } catch (CharacterCodingException e) {
            return null;
        }
    }

    /**
     * 捕获运行中全绿检查点（Green Checkpoint）的工作区快照句柄。
     * 优先使用私有 Shadow Git 树快照；若 git 不可用则降级到受限目录副本快照。任何异常均安全降级返回空。
     */
    public synchronized Optional<String> captureCheckpoint(Path workspace) {
        if (workspace == null || !Files.isDirectory(workspace)) {
            return Optional.empty();
        }
        Path normalized = workspace.toAbsolutePath().normalize();
        try {
            if (shadowGit != null && shadowGit.isAvailable()) {
                Optional<String> tree = shadowGit.captureTree(normalized);
                if (tree.isPresent()) {
                    return Optional.of(TREE_HANDLE_PREFIX + tree.get());
                }
            }
            String id = "cp_" + UUID.randomUUID().toString().replace("-", "").substring(0, 16);
            Path dir = root.resolve(GREEN_CHECKPOINTS_DIR).resolve(id).normalize();
            Files.createDirectories(dir);
            CommandBaseline baseline = commandInventory(normalized, dir.resolve("files"),
                System.nanoTime() + COMMAND_BASELINE_BUDGET_NANOS, Map.of());
            Files.writeString(dir.resolve("baseline.json"), mapper.writeValueAsString(baseline));
            pruneGreenCheckpoints();
            return Optional.of(DIR_HANDLE_PREFIX + id);
        } catch (IOException | RuntimeException e) {
            log.debug("捕获全绿检查点快照失败 workspace={}: {}", normalized, e.getMessage());
            return Optional.empty();
        }
    }

    /**
     * 将工作区恢复至 {@link #captureCheckpoint(Path)} 记录的全绿检查点，并同步刷新活跃运行快照状态。
     * 句柄缺失、失效或发生 I/O 异常时安全降级返回 {@code false}，绝不抛异常阻断主流程。
     */
    public synchronized boolean restoreCheckpoint(Path workspace, String handle) {
        if (workspace == null || !Files.isDirectory(workspace) || handle == null || handle.isBlank()) {
            return false;
        }
        Path normalized = workspace.toAbsolutePath().normalize();
        try {
            if (handle.startsWith(TREE_HANDLE_PREFIX)) {
                return restoreTreeCheckpoint(normalized, handle.substring(TREE_HANDLE_PREFIX.length()));
            }
            if (handle.startsWith(DIR_HANDLE_PREFIX)) {
                return restoreDirectoryCheckpoint(normalized, handle.substring(DIR_HANDLE_PREFIX.length()));
            }
            return false;
        } catch (IOException | RuntimeException e) {
            log.warn("恢复全绿检查点 {} 失败: {}", handle, e.getMessage());
            return false;
        }
    }

    private boolean restoreTreeCheckpoint(Path workspace, String targetTree) throws IOException {
        if (!ShadowGitSnapshotStore.isValidTree(targetTree) || shadowGit == null || !shadowGit.isAvailable()) {
            return false;
        }
        Optional<String> currentTree = shadowGit.captureTree(workspace);
        if (currentTree.isEmpty()) {
            return false;
        }
        if (targetTree.equals(currentTree.get())) {
            return true;
        }
        Optional<List<String>> diffOpt = shadowGit.diffNames(workspace, targetTree, currentTree.get());
        if (diffOpt.isEmpty()) {
            return false;
        }
        for (String rel : diffOpt.get()) {
            Path target = workspace.resolve(rel).normalize();
            if (!safePath(workspace, target)) {
                log.warn("全绿检查点回滚拒绝不安全路径: {}", rel);
                return false;
            }
            Optional<byte[]> blob = shadowGit.readBlob(workspace, targetTree, rel);
            beforeWrite(target);
            writeContent(target, blob.orElse(null));
            afterWrite(target);
        }
        return true;
    }

    private boolean restoreDirectoryCheckpoint(Path workspace, String rawId) throws IOException {
        String id = sanitize(rawId);
        Path dir = root.resolve(GREEN_CHECKPOINTS_DIR).resolve(id).normalize();
        Path baselineFile = dir.resolve("baseline.json");
        if (!Files.isRegularFile(baselineFile)) {
            return false;
        }
        CommandBaseline saved = mapper.readValue(Files.readString(baselineFile), CommandBaseline.class);
        CommandBaseline currentInv = commandInventory(workspace, null, 0, saved.files());
        Set<String> skipped = new LinkedHashSet<>(saved.skipped());
        skipped.addAll(currentInv.skipped());
        Set<String> allPaths = new LinkedHashSet<>(saved.files().keySet());
        allPaths.addAll(currentInv.files().keySet());
        allPaths.removeAll(skipped);
        Path filesDir = dir.resolve("files").normalize();
        for (String rel : allPaths) {
            if (Objects.equals(saved.files().get(rel), currentInv.files().get(rel))) {
                continue;
            }
            Path target = workspace.resolve(rel).normalize();
            if (!safePath(workspace, target)) {
                return false;
            }
            byte[] content = null;
            if (saved.files().containsKey(rel)) {
                Path backup = filesDir.resolve(rel).normalize();
                if (!backup.startsWith(filesDir) || !Files.isRegularFile(backup)) {
                    return false;
                }
                content = Files.readAllBytes(backup);
            }
            beforeWrite(target);
            writeContent(target, content);
            afterWrite(target);
        }
        return true;
    }

    private void pruneGreenCheckpoints() {
        Path base = root.resolve(GREEN_CHECKPOINTS_DIR);
        if (!Files.isDirectory(base)) {
            return;
        }
        try (Stream<Path> entries = Files.list(base)) {
            List<Path> sorted = entries.filter(Files::isDirectory).sorted(Comparator.comparing(path -> {
                try {
                    return Files.getLastModifiedTime(path).toInstant();
                } catch (IOException e) {
                    return Instant.EPOCH;
                }
            })).toList();
            int excess = sorted.size() - MAX_GREEN_CHECKPOINT_DIRS;
            for (int i = 0; i < excess; i++) {
                FileTrees.delete(sorted.get(i));
            }
        } catch (IOException e) {
            log.debug("清理旧全绿检查点目录失败: {}", e.getMessage());
        }
    }

    public synchronized RollbackReport rollback(String runId) {
        Checks.isTrue(meta(runId) != null, () -> new IllegalArgumentException("没有该运行的回滚快照: " + runId));
        return rollback(List.of(runId));
    }

    public synchronized RollbackReport rollback(List<String> runIds) {
        RestorePlan plan = prepare(runIds);
        String runId = runIds.isEmpty() ? null : runIds.getFirst();
        List<String> restored = new ArrayList<>();
        List<String> deleted = new ArrayList<>();
        List<String> failed = new ArrayList<>(plan.unavailable);
        if (!plan.conflicts.isEmpty() || !failed.isEmpty()) {
            return new RollbackReport(runId, plan.workspace, restored, deleted, failed, List.copyOf(plan.conflicts));
        }
        List<RestoreAction> applied = new ArrayList<>();
        for (RestoreAction action : plan.actions.values()) {
            try {
                // 预览后仍重新校验；每次实际写入前再检查，避免覆盖预览期间的手工修改。
                if (!safePath(action.workspace, action.target)
                    || !Objects.equals(hashIfRegularFile(action.target), action.currentHash)) {
                    plan.conflicts.add(action.path);
                    break;
                }
                writeContent(action.target, action.content);
                applied.add(action);
                (action.content == null ? deleted : restored).add(action.path);
            } catch (IOException e) {
                log.warn("回滚 {} 失败", action.path, e);
                failed.add(action.path);
                break;
            }
        }
        if (!plan.conflicts.isEmpty() || !failed.isEmpty()) {
            // I/O 失败时补偿已经完成的文件；不覆盖此期间其他编辑器刚写入的内容。
            for (RestoreAction action : applied.reversed()) {
                try {
                    if (safePath(action.workspace, action.target)
                        && Objects.equals(hashIfRegularFile(action.target), hash(action.content))) {
                        writeContent(action.target, action.previous);
                    } else {
                        failed.add(action.path);
                    }
                } catch (IOException e) {
                    failed.add(action.path);
                }
            }
            restored.clear();
            deleted.clear();
        }
        return new RollbackReport(runId, plan.workspace, restored, deleted, failed, List.copyOf(plan.conflicts));
    }

    private RestorePlan prepare(List<String> runIds) {
        RestorePlan plan = new RestorePlan();
        Map<String, String> lastHash = new LinkedHashMap<>();
        Path workspace = null;
        for (String runId : runIds) {
            SnapshotMeta meta = meta(runId);
            if (meta == null || !meta.completed()) {
                plan.unavailable.add("检查点不完整或已过期: " + runId);
                continue;
            }
            plan.conflicts.addAll(meta.conflicts());
            Path runWorkspace = Path.of(meta.workspace()).toAbsolutePath().normalize();
            if (workspace == null) {
                workspace = runWorkspace;
                plan.workspace = workspace.toString();
            } else if (!workspace.equals(runWorkspace)) {
                plan.unavailable.add("所选消息之后切换过工作区，无法一起回退代码");
                continue;
            }
            for (SnapshotEntry entry : meta.files()) {
                Path entryRoot = entryRoot(workspace, entry);
                Path target = entryTarget(workspace, entry);
                try {
                    if (!safePath(entryRoot, target)) {
                        plan.conflicts.add(entry.path());
                        plan.unsafePaths.add(entry.path());
                        continue;
                    }
                    if (lastHash.containsKey(entry.path())
                        && !Objects.equals(lastHash.get(entry.path()), entry.originalHash())) {
                        // 两轮之间有人改过同一个文件，恢复首轮快照会丢掉这些修改。
                        plan.conflicts.add(entry.path());
                    }
                    lastHash.put(entry.path(), entry.completedHash());
                    if (!plan.actions.containsKey(entry.path())) {
                        Path backup = storagePath(root.resolve(sanitize(runId)).resolve("files"), entry);
                        byte[] content =
                            entry.existed() && Files.isRegularFile(backup) ? Files.readAllBytes(backup) : null;
                        if (entry.existed()
                            && (content == null || !Objects.equals(hash(content), entry.originalHash()))) {
                            plan.unavailable.add(entry.path());
                            continue;
                        }
                        if (Files.exists(target) && Files.size(target) > MAX_SNAPSHOT_BYTES) {
                            plan.unavailable.add(entry.path() + "（当前文件超过 8MB）");
                            continue;
                        }
                        String currentHash = hashIfRegularFile(target);
                        byte[] previous = currentHash == null ? null : Files.readAllBytes(target);
                        plan.actions.put(entry.path(),
                            new RestoreAction(entry.path(), entryRoot, target, content, currentHash, previous));
                    }
                } catch (IOException e) {
                    plan.unavailable.add(entry.path());
                }
            }
        }
        for (RestoreAction action : plan.actions.values()) {
            if (!Objects.equals(action.currentHash, lastHash.get(action.path))) {
                plan.conflicts.add(action.path);
            }
        }
        return plan;
    }

    public static boolean safePath(Path workspace, Path target) throws IOException {
        if (!target.startsWith(workspace) || target.equals(workspace)) {
            return false;
        }
        Path part = workspace;
        if (Files.isSymbolicLink(part)) {
            return false;
        }
        for (Path segment : workspace.relativize(target)) {
            part = part.resolve(segment);
            if (Files.isSymbolicLink(part)) {
                return false;
            }
        }
        if (!Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
            return true;
        }
        if (!Files.isRegularFile(target, LinkOption.NOFOLLOW_LINKS)) {
            return false;
        }
        try {
            if (((Number)Files.getAttribute(target, "unix:nlink", LinkOption.NOFOLLOW_LINKS)).intValue() > 1) {
                return false;
            }
        } catch (UnsupportedOperationException | IllegalArgumentException ignored) {
            // Windows 文件系统没有 unix:nlink 属性。
        }
        return true;
    }

    public static void writeContent(Path target, byte[] content) throws IOException {
        if (content == null) {
            Files.deleteIfExists(target);
            return;
        }
        boolean interrupted = Thread.interrupted();
        try {
            FileTrees.writeAtomicSync(target, content, true);
        } finally {
            if (interrupted) {
                Thread.currentThread().interrupt();
            }
        }
    }

    private record RestoreAction(String path, Path workspace, Path target, byte[] content, String currentHash,
        byte[] previous) {
    }

    private static final class RestorePlan {
        String workspace;
        final Map<String, RestoreAction> actions = new LinkedHashMap<>();
        final Set<String> conflicts = new LinkedHashSet<>();
        final Set<String> unavailable = new LinkedHashSet<>();
        final Set<String> unsafePaths = new LinkedHashSet<>();
    }

    private static String hashIfRegularFile(Path file) throws IOException {
        return Files.isRegularFile(file) ? Sha256.hex(file) : null;
    }

    static String hash(byte[] content) {
        return content == null ? null : Sha256.hex(content);
    }

    private static Object[] createLockStripe(int size) {
        Object[] locks = new Object[size];
        for (int i = 0; i < size; i++) {
            locks[i] = new Object();
        }
        return locks;
    }

    private Object commandFinishLock(String runId, String commandId) {
        int slot = Math.floorMod(Objects.hash(runId, commandId), commandFinishLocks.length);
        return commandFinishLocks[slot];
    }

    /** 删除指定已结束运行的快照目录（跳过当前仍在运行中的上下文），返回实际删除数。 */
    public int deleteRuns(Collection<String> runIds) {
        if (runIds == null || runIds.isEmpty() || !Files.isDirectory(root)) {
            return 0;
        }
        int removed = 0;
        for (String runId : runIds) {
            if (runId == null || runId.isBlank() || activeContexts.containsKey(runId)) {
                continue;
            }
            String safeName = sanitize(runId);
            if (UNDO_DIR.equals(safeName) || INTERNAL_SHADOW_DIR.equals(safeName)) {
                continue;
            }
            Path directory = root.resolve(safeName).normalize();
            if (!directory.startsWith(root) || directory.equals(root) || !Files.isDirectory(directory)) {
                continue;
            }
            try {
                FileTrees.delete(directory);
                removed++;
            } catch (IOException | RuntimeException e) {
                log.warn("删除运行快照失败 {}", directory, e);
            }
        }
        return removed;
    }

    /** 删除最后修改时间早于 {@code cutoff} 的运行快照，返回删掉的运行数。 */
    public int purgeOlderThan(java.time.Instant cutoff) {
        return purgeOlderThan(cutoff, Set.of());
    }

    public int purgeOlderThan(java.time.Instant cutoff, Set<String> protectedRunIds) {
        if (!Files.isDirectory(root)) {
            return 0;
        }
        int removed = 0;
        try (Stream<Path> entries = Files.list(root)) {
            for (Path directory : entries.filter(Files::isDirectory).toList()) {
                String dirName = directory.getFileName().toString();
                if (UNDO_DIR.equals(dirName) || INTERNAL_SHADOW_DIR.equals(dirName)) {
                    continue;
                }
                try {
                    Path metaFile = directory.resolve(META_FILE);
                    String runId =
                        Files.isRegularFile(metaFile) ? readMeta(metaFile).runId() : directory.getFileName().toString();
                    if (!protectedRunIds.contains(runId)
                        && Files.getLastModifiedTime(directory).toInstant().isBefore(cutoff)) {
                        FileTrees.delete(directory);
                        removed++;
                    }
                } catch (IOException | RuntimeException e) {
                    log.warn("清理快照 {} 失败", directory, e);
                }
            }
        } catch (IOException e) {
            log.warn("遍历快照目录失败: {}", root, e);
        }
        return removed;
    }

    /** 按最旧优先清理已完成运行快照，把目录总占用压到 {@code maxBytes} 以内；始终跳过受保护运行与最新一条快照。 */
    public QuotaPurgeResult purgeToMaxBytes(long maxBytes, Set<String> protectedRunIds) {
        Set<String> protectedSet = protectedRunIds == null ? Set.of() : protectedRunIds;
        return purgeToMaxBytes(maxBytes, protectedSet::contains, () -> () -> {
        });
    }

    /**
     * 支持动态复查受保护运行与逐目录作用域守卫的配额清理，允许在无全局写锁状态下安全回收旧快照。
     */
    public QuotaPurgeResult purgeToMaxBytes(long maxBytes, Predicate<String> isProtectedRun,
        Supplier<AutoCloseable> deleteScope) {
        if (maxBytes <= 0 || !Files.isDirectory(root)) {
            return new QuotaPurgeResult(0, 0L, 0L);
        }
        Predicate<String> protectedCheck = isProtectedRun == null ? runId -> false : isProtectedRun;
        Supplier<AutoCloseable> scopeSupplier = deleteScope == null ? () -> () -> {
        } : deleteScope;
        List<SnapshotDirEntry> candidates = new ArrayList<>();
        long totalBytes = 0L;
        try (Stream<Path> entries = Files.list(root)) {
            for (Path directory : entries.filter(Files::isDirectory).toList()) {
                String dirName = directory.getFileName().toString();
                if (UNDO_DIR.equals(dirName) || INTERNAL_SHADOW_DIR.equals(dirName)) {
                    continue;
                }
                try {
                    Path metaFile = directory.resolve(META_FILE);
                    String runId = Files.isRegularFile(metaFile) ? readMeta(metaFile).runId() : dirName;
                    Instant modified = Files.getLastModifiedTime(directory).toInstant();
                    long bytes = directorySize(directory);
                    totalBytes += bytes;
                    candidates.add(new SnapshotDirEntry(directory, runId, modified, bytes));
                } catch (IOException | RuntimeException e) {
                    log.warn("统计快照 {} 占用失败", directory, e);
                }
            }
        } catch (IOException e) {
            log.warn("遍历快照目录失败: {}", root, e);
            return new QuotaPurgeResult(0, 0L, 0L);
        }
        if (totalBytes <= maxBytes || candidates.size() <= 1) {
            return new QuotaPurgeResult(0, 0L, totalBytes);
        }
        candidates.sort(Comparator.comparing(SnapshotDirEntry::modified)
            .thenComparing(entry -> entry.directory().getFileName().toString()));
        // 至少保留最新一条已完成快照，确保用户刚跑完的一轮仍可撤销。
        Path newestDirectory = candidates.get(candidates.size() - 1).directory();
        int removed = 0;
        long reclaimed = 0L;
        for (SnapshotDirEntry entry : candidates) {
            if (totalBytes <= maxBytes) {
                break;
            }
            if (entry.directory().equals(newestDirectory)) {
                continue;
            }
            AutoCloseable guard = scopeSupplier.get();
            if (guard == null) {
                break;
            }
            try (guard) {
                if (protectedCheck.test(entry.runId())) {
                    continue;
                }
                FileTrees.delete(entry.directory());
                totalBytes = Math.max(0L, totalBytes - entry.bytes());
                reclaimed += entry.bytes();
                removed++;
            } catch (Exception e) {
                log.warn("按容量配额清理快照 {} 失败", entry.directory(), e);
            }
        }
        return new QuotaPurgeResult(removed, reclaimed, totalBytes);
    }

    private static long directorySize(Path directory) throws IOException {
        final long[] total = {0L};
        Files.walkFileTree(directory, new SimpleFileVisitor<>() {
            @Override
            public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) {
                if (attrs.isRegularFile() && !attrs.isSymbolicLink()) {
                    total[0] += Math.max(0L, attrs.size());
                }
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult visitFileFailed(Path file, IOException exc) {
                return FileVisitResult.CONTINUE;
            }
        });
        return total[0];
    }

    /** 统计当前快照目录的总占用字节数与运行目录数，用于诊断页展示配额使用情况。 */
    public SnapshotUsage snapshotUsage() {
        if (!Files.isDirectory(root)) {
            return new SnapshotUsage(0L, 0);
        }
        long totalBytes = 0L;
        int runs = 0;
        try (Stream<Path> entries = Files.list(root)) {
            for (Path dir : entries.toList()) {
                if (!Files.isDirectory(dir, LinkOption.NOFOLLOW_LINKS)) {
                    continue;
                }
                runs++;
                totalBytes += directorySize(dir);
            }
        } catch (IOException e) {
            log.debug("统计快照占用失败: {}", root, e);
        }
        return new SnapshotUsage(totalBytes, runs);
    }

    public record SnapshotUsage(long bytes, int runCount) {
    }

    private record SnapshotDirEntry(Path directory, String runId, Instant modified, long bytes) {
    }

    public record QuotaPurgeResult(int removedRuns, long reclaimedBytes, long remainingBytes) {
    }

    private SnapshotMeta persist(Context context) {
        Path directory = context.directory();
        try {
            SnapshotMeta meta =
                new SnapshotMeta(context.runId, context.workspace.toString(), List.copyOf(context.entries),
                    context.completed, List.copyOf(context.conflicts), context.beforeTree, context.afterTree, false);
            writeContent(directory.resolve(META_FILE), mapper.writeValueAsBytes(meta));
            return meta;
        } catch (IOException e) {
            throw new UncheckedIOException("写入快照元数据失败", e);
        }
    }

    private static String sanitize(String runId) {
        return runId.replaceAll("[^A-Za-z0-9._-]", "_").toLowerCase(Locale.ROOT);
    }

    private record ExtraRoot(Path root, Path canonical) {
    }

    private record ResolvedTarget(String key, String root) {
    }

    private static final class Context {
        private final String runId;
        private final Path workspace;
        private final Path canonicalWorkspace;
        private final Path directory;
        private final List<ExtraRoot> extraRoots;
        private final Set<String> recorded = new LinkedHashSet<>();
        private final List<SnapshotEntry> entries = new ArrayList<>();
        private boolean completed;
        private boolean finished;
        private boolean trackedCommand;
        private String beforeTree;
        /** 后台捕获中的运行前基线；settleBaseline 之后为 null。 */
        private volatile CompletableFuture<Optional<String>> baseline;
        private String afterTree;
        private final Map<String, String> writtenHashes = new LinkedHashMap<>();
        private final Set<String> conflicts = new LinkedHashSet<>();

        private Context(String runId, Path workspace, Path canonicalWorkspace, Path directory,
            List<ExtraRoot> extraRoots) {
            this.runId = runId;
            this.workspace = workspace;
            this.canonicalWorkspace = canonicalWorkspace;
            this.directory = directory;
            this.extraRoots = List.copyOf(extraRoots);
        }

        private Path directory() {
            return directory;
        }
    }
}
