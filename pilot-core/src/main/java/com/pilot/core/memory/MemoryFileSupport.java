package com.pilot.core.memory;

import com.pilot.core.memory.MemoryStore.Draft;
import com.pilot.core.util.FileTrees;
import com.pilot.core.util.HostOs;
import com.pilot.core.util.Sha256;
import com.pilot.core.workspace.RealPaths;
import com.pilot.kit.util.Checks;
import com.pilot.kit.util.Copies;
import com.pilot.kit.wire.Jsons;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.UUID;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * 记忆存储的文件路径、工作区归属解析、条纹锁与安全落盘协作者
 * <p>
 * 负责将 Git 仓库与 worktree 映射到同一项目槽位，隔离符号链接逃逸，并提供草稿与主题文件的原子读写。
 */
class MemoryFileSupport {

    private static final int KEY_LENGTH = 16; // 项目槽位哈希前缀长度
    private static final int LOCK_STRIPES = 256; // 固定条纹锁槽位数，避免历史路径无限累积锁对象
    private static final Object[] ROOT_LOCK_STRIPES = createLockStripes(LOCK_STRIPES); // 按根目录哈希分片的进程内锁表
    private static final ObjectMapper MAPPER = Jsons.mapper(); // 草稿 JSON 序列化器
    private static final TypeReference<List<Draft>> DRAFT_LIST = new TypeReference<>() {}; // 草稿列表类型引用
    private static final Pattern TRAILING_DASHES = Pattern.compile("-+$"); // slug 截断后尾随连字符清理

    private final Path root; // 规范化后的外置记忆根目录

    MemoryFileSupport(Path root) {
        this.root = root;
    }

    Path root() {
        return root;
    }

    Object lock() {
        return ROOT_LOCK_STRIPES[(root.hashCode() & 0x7fffffff) % LOCK_STRIPES];
    }

    Path projectDir(Path workspace) {
        return root.resolve("projects").resolve(projectKey(workspace));
    }

    Path userDir() {
        return root.resolve("user");
    }

    Path scopeDir(Path workspace, String scope) {
        return MemoryStore.SCOPE_USER.equals(scope) ? userDir() : projectDir(workspace);
    }

    /**
     * 解析工作区归属的项目根目录：普通 Git 仓库返回仓根，worktree 回溯到主仓根目录，非 Git 目录返回规范化路径
     */
    static Path resolveProjectRoot(Path workspace) {
        Path base = workspace == null ? Path.of(".") : workspace;
        Path normalized = base.toAbsolutePath().normalize();
        Path realStart = RealPaths.directory(normalized);
        Path start = realStart != null ? realStart : normalized;

        // 沿目录树向上查找首个非符号链接 .git 入口
        for (Path dir = start; dir != null; dir = dir.getParent()) {
            Path dotGit = dir.resolve(".git");
            if (Files.isSymbolicLink(dotGit)) {
                continue;
            }
            if (Files.isDirectory(dotGit, LinkOption.NOFOLLOW_LINKS)) {
                return realOrNormalized(dir);
            }
            if (!Files.isRegularFile(dotGit, LinkOption.NOFOLLOW_LINKS)) continue;
            Path resolved = resolveWorktreeRoot(dir, dotGit);
            if (resolved != null) return resolved;
        }
        return realOrNormalized(start);
    }

    /**
     * 计算项目槽位唯一键（Windows 下先归一为小写，屏蔽大小写不敏感路径差异）
     */
    static String projectKey(Path workspace) {
        String path = resolveProjectRoot(workspace).toString();
        if (HostOs.isWindows()) {
            path = path.toLowerCase(Locale.ROOT);
        }
        return Sha256.hex(path).substring(0, KEY_LENGTH);
    }

    /**
     * 在主题目录下分配不冲突的唯一 slug（重名时追加数字后缀，极端碰撞回落随机 ID）
     */
    String allocateUniqueSlug(Path topicsDir, String title, String note) {
        // 先拿标题/正文派生基准 slug；如果同名文件还没占位，直接用就行
        String base = MemoryMarkdownCodec.slugOf(title, note);
        MemoryMarkdownCodec.validateSlug(base);
        if (!Files.exists(topicsDir.resolve(base + ".md"), LinkOption.NOFOLLOW_LINKS)) {
            return base;
        }

        // 重名就依次试 -2、-3 ... 最多试到 999，注意总长别超 64 且别以连字符开头
        for (int suffix = 2; suffix < 1_000; suffix++) {
            String tag = "-" + suffix;
            int prefixLen = Math.min(base.length(), 64 - tag.length());
            String candidate = TRAILING_DASHES.matcher(base.substring(0, prefixLen)).replaceAll("") + tag;
            if (candidate.startsWith("-")) {
                candidate = "m" + candidate;
            }
            MemoryMarkdownCodec.validateSlug(candidate);
            if (!Files.exists(topicsDir.resolve(candidate + ".md"), LinkOption.NOFOLLOW_LINKS)) {
                return candidate;
            }
        }

        // 按原来的名字一直找不到空位，最后换个随机编号再试
        return "mem-" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
    }

    /**
     * 读取候选区草稿列表，文件不存在或为空时返回空列表
     */
    List<Draft> readDrafts(Path file) {
        // 先防符号链接逃逸，没建过草稿文件或内容为空就直接当空列表
        ensureNotSymlink(file);
        if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) {
            return List.of();
        }

        // 反序列化 JSON 数组为不可变草稿列表
        try {
            String raw = Files.readString(file, StandardCharsets.UTF_8);
            if (raw.isBlank()) {
                return List.of();
            }
            return Copies.list(MAPPER.readValue(raw, DRAFT_LIST));
        } catch (IOException | RuntimeException e) {
            throw new IllegalStateException("读取记忆候选区失败: " + e.getMessage(), e);
        }
    }

    /**
     * 写回候选区草稿列表；列表为空时自动删除草稿文件
     */
    void writeDrafts(Path file, List<Draft> drafts) {
        if (drafts.isEmpty()) {
            deleteIfRegular(file);
            return;
        }
        String json = MAPPER.writerWithDefaultPrettyPrinter().writeValueAsString(drafts) + "\n";
        writeAtomicText(file, json, "保存记忆候选区失败");
    }

    /**
     * 扫描主题目录下的全部非符号链接 Markdown 文件（按文件名排序）
     */
    List<Path> listTopicFiles(Path topicsDir) {
        if (hasSymlinkUnderRoot(topicsDir) || !Files.isDirectory(topicsDir, LinkOption.NOFOLLOW_LINKS)) {
            return List.of();
        }

        // 只收普通 .md 文件并跳过符号链接，排序保证索引和遍历顺序稳定
        try (Stream<Path> stream = Files.list(topicsDir)) {
            return stream
                    .filter(path -> !Files.isSymbolicLink(path))
                    .filter(path -> Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS))
                    .filter(path -> path.getFileName().toString().endsWith(".md"))
                    .sorted()
                    .toList();
        } catch (IOException e) {
            throw new UncheckedIOException("扫描记忆条目失败: " + e.getMessage(), e);
        }
    }

    /**
     * 安全读取记忆根目录下的普通文本文件，遇到符号链接、缺失或 IO 错误返回空
     */
    Optional<String> readRegularText(Path file) {
        if (hasSymlinkUnderRoot(file) || !Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) {
            return Optional.empty();
        }
        try {
            return Optional.of(Files.readString(file, StandardCharsets.UTF_8));
        } catch (IOException e) {
            return Optional.empty();
        }
    }

    /**
     * 校验符号链接后原子写入文本内容
     */
    void writeAtomicText(Path file, String content, String errorPrefix) {
        ensureNotSymlink(file);
        try {
            FileTrees.writeAtomic(file, content);
        } catch (IOException e) {
            throw new UncheckedIOException(errorPrefix + ": " + e.getMessage(), e);
        }
    }

    /**
     * 检查目标路径及至记忆根目录之间的祖先链是否包含符号链接
     */
    boolean hasSymlinkUnderRoot(Path target) {
        for (Path current = target; current != null; current = current.getParent()) {
            if (Files.isSymbolicLink(current)) {
                return true;
            }
            if (current.equals(root)) {
                break;
            }
        }
        return false;
    }

    /**
     * 断言目标路径及至记忆根目录之间的祖先链不含符号链接
     */
    void ensureNotSymlink(Path target) {
        for (Path current = target; current != null; current = current.getParent()) {
            Checks.isTrue(!Files.isSymbolicLink(current), "拒绝访问符号链接记忆路径：" + current.getFileName());
            if (current.equals(root)) {
                break;
            }
        }
    }

    /**
     * 安全删除非符号链接文件
     */
    void deleteIfRegular(Path file) {
        Checks.isTrue(!Files.isSymbolicLink(file), "拒绝删除符号链接：" + file.getFileName());
        try {
            Files.deleteIfExists(file);
        } catch (IOException e) {
            throw new UncheckedIOException("删除记忆文件失败: " + e.getMessage(), e);
        }
    }

    // 预创建固定数量的条纹锁对象，避免按工作区路径建 Map 导致锁对象越攒越多
    private static Object[] createLockStripes(int count) {
        Object[] stripes = new Object[count];
        for (int i = 0; i < count; i++) {
            stripes[i] = new Object();
        }
        return stripes;
    }

    // 尝试从 .git 文件反查 worktree 所属的主仓根目录，读失败时安静返回 null
    private static Path resolveWorktreeRoot(Path worktreeDir, Path dotGit) {
        try {
            return resolveWorktreeRootOrNull(worktreeDir, dotGit);
        } catch (IOException | RuntimeException e) {
            return null;
        }
    }

    // 读取 .git 文件首行 gitdir: 指针，优先按 commondir 回溯主仓，其次按 .git/worktrees/<name> 结构反推
    private static Path resolveWorktreeRootOrNull(Path worktreeDir, Path dotGit) throws IOException {
        List<String> lines = Files.readAllLines(dotGit, StandardCharsets.UTF_8);
        if (lines.isEmpty()) return null;
        String first = lines.getFirst().strip();
        if (!first.startsWith("gitdir:")) return null;
        String rawGitDir = first.substring("gitdir:".length()).strip();
        if (rawGitDir.isEmpty()) return null;

        // 1. 解析 worktree 的 gitdir 路径并优先读取 commondir 回溯主仓
        Path gitDir = Path.of(rawGitDir);
        gitDir = (gitDir.isAbsolute() ? gitDir : worktreeDir.resolve(gitDir)).normalize();
        Path fromCommon = resolveCommonDirRoot(gitDir);
        if (fromCommon != null) return fromCommon;

        // 2. 兼容未写 commondir 的标准 .git/worktrees/<name> 目录结构
        Path fromWorktrees = resolveStandardWorktreesRoot(gitDir);
        return fromWorktrees != null ? fromWorktrees : realOrNormalized(worktreeDir);
    }

    // 读取 worktree 下的 commondir 文件定位共享 .git 目录，再取其父目录作为主仓根
    private static Path resolveCommonDirRoot(Path gitDir) throws IOException {
        Path commonDirFile = gitDir.resolve("commondir");
        if (!Files.isRegularFile(commonDirFile, LinkOption.NOFOLLOW_LINKS)) return null;
        String common = Files.readString(commonDirFile, StandardCharsets.UTF_8).strip();
        if (common.isEmpty()) return null;
        Path commonPath = Path.of(common);
        Path resolvedCommon = (commonPath.isAbsolute() ? commonPath : gitDir.resolve(commonPath)).normalize();
        if (".git".equals(fileName(resolvedCommon)) && resolvedCommon.getParent() != null) {
            return realOrNormalized(resolvedCommon.getParent());
        }
        return realOrNormalized(resolvedCommon);
    }

    // 识别标准 .git/worktrees/<name> 路径布局并向上跳两级拿到主仓根目录
    private static Path resolveStandardWorktreesRoot(Path gitDir) {
        Path parent = gitDir.getParent();
        if (parent == null || !"worktrees".equals(fileName(parent)) || parent.getParent() == null) return null;
        Path maybeDotGit = parent.getParent();
        if (!".git".equals(fileName(maybeDotGit)) || maybeDotGit.getParent() == null) return null;
        return realOrNormalized(maybeDotGit.getParent());
    }

    private static String fileName(Path path) {
        Path name = path.getFileName();
        return name == null ? "" : name.toString();
    }

    // 优先取真实规范路径（消解软链），目录尚不存在时退回绝对规范化路径
    private static Path realOrNormalized(Path path) {
        Path real = RealPaths.directory(path);
        return real != null ? real : path.toAbsolutePath().normalize();
    }
}
