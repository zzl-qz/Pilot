package com.pilot.core.workspace;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

import com.pilot.kit.util.Checks;

/**
 * 工作区路径校验：把模型给出的路径规范化为工作区内的绝对路径。
 *
 * <p>拒绝两类越界：{@code ../} 归一化后落在根目录之外，以及符号链接指向根目录之外。
 * 所有工具都必须经由本类解析路径，不能直接使用模型传入的字符串。
 *
 * <p>根目录在构造时取 real path，避免 Windows 8.3 短路径与长路径混用导致的前缀比较失败。
 *
 * <p>可选绑定 {@link AgentScope}：子 Agent 使用带白名单的校验器，越界路径在解析阶段就被拒绝，
 * 而不是「能看见但不能读」——隔离必须由后端硬校验保证，提示词只是辅助。
 */
public final class PathValidator {
    /** 写文件落盘前的动态守卫（例如跨会话协同模式下的原子文件认领校验）；拒绝时抛出 {@link WorkspaceViolationException}。 */
    @FunctionalInterface
    public interface WriteGuard {
        void checkWrite(Path resolved);
    }

    private final Path root;
    private final List<Path> roots;
    private final List<Path> readOnlyRoots;
    private final AgentScope scope;
    private final WriteGuard writeGuard;

    public PathValidator(Path root) {
        this(root, List.of(), null, null);
    }

    /** @param extraRoots 同一项目关联的其他目录：绝对路径可读写，相对路径仍以默认根为起点 */
    public PathValidator(Path root, List<Path> extraRoots) {
        this(root, extraRoots, null, null);
    }

    /** @param scope 子 Agent 的文件白名单；{@code null} 表示不额外限制（仍受工作区根目录约束） */
    public PathValidator(Path root, AgentScope scope) {
        this(root, List.of(), scope, null);
    }

    public PathValidator(Path root, List<Path> extraRoots, AgentScope scope) {
        this(root, extraRoots, scope, null);
    }

    private PathValidator(Path root, List<Path> extraRoots, AgentScope scope, WriteGuard writeGuard) {
        Objects.requireNonNull(root, "root must not be null");
        Path absolute = root.toAbsolutePath().normalize();
        Checks.isTrue(Files.isDirectory(absolute),
            () -> new IllegalArgumentException("workspace root is not a directory: " + absolute));
        try {
            this.root = absolute.toRealPath();
        } catch (IOException e) {
            throw new UncheckedIOException("cannot resolve workspace root: " + absolute, e);
        }
        this.scope = scope;
        this.roots = RealPaths.visible(this.root, extraRoots, true);
        this.readOnlyRoots = List.of();
        this.writeGuard = writeGuard;
    }

    private PathValidator(Path root, List<Path> roots, List<Path> readOnlyRoots, AgentScope scope,
        WriteGuard writeGuard, boolean resolved) {
        this.root = root;
        this.roots = roots;
        this.readOnlyRoots = readOnlyRoots;
        this.scope = scope;
        this.writeGuard = writeGuard;
    }

    /** 附加写前动态守卫，返回共享同一根边界的新校验器。 */
    public PathValidator withWriteGuard(WriteGuard guard) {
        return new PathValidator(this.root, this.roots, this.readOnlyRoots, this.scope, guard, true);
    }

    /**
     * 附加受控的外部只读参考目录：允许绝对路径读取/搜索，但 {@link #resolveWritable} 严格拒绝写入且不计入 {@link #roots()}。
     *
     * <p>示例：{@code PathValidator validator = new PathValidator(workspace).withReadOnlyRoots(List.of(referenceDir));}
     */
    public PathValidator withReadOnlyRoots(List<Path> extraReadOnlyRoots) {
        if (extraReadOnlyRoots == null || extraReadOnlyRoots.isEmpty()) {
            return this;
        }
        List<Path> resolved = new ArrayList<>(this.readOnlyRoots);
        for (Path candidate : extraReadOnlyRoots) {
            Path real = candidate == null ? null : RealPaths.directory(candidate);
            if (real == null || isUnderAny(real, this.roots) || isUnderAny(real, resolved)) {
                continue;
            }
            resolved.add(real);
        }
        return new PathValidator(this.root, this.roots, List.copyOf(resolved), this.scope, this.writeGuard, true);
    }

    public Path root() {
        return root;
    }

    /** 本次运行可见可写的全部根：默认工作区在前，其余项目文件夹在后。 */
    public List<Path> roots() {
        return roots;
    }

    /** 受控的外部只读参考目录（仅允许读/搜，严禁写入）。 */
    public List<Path> readOnlyRoots() {
        return readOnlyRoots;
    }

    public AgentScope scope() {
        return scope;
    }

    /** 路径是否在当前视图内，供目录列举、搜索这类批量读取工具过滤结果。 */
    public boolean allows(Path path) {
        if (scope == null) {
            return true;
        }
        return scope.allowsPath(display(path));
    }

    /** 目录是否可见；白名单里有它的子路径时仍然允许列出，具体文件再逐条过滤。 */
    public boolean allowsDirectory(Path path) {
        if (scope == null) {
            return true;
        }
        return scope.allowsDirectory(display(path));
    }

    /**
     * @throws WorkspaceViolationException 路径越界
     * @throws IllegalArgumentException    路径为空或格式非法
     */
    public Path resolve(String rawPath) {
        ParsedCandidate candidate = parseCandidate(rawPath);
        Path resolved = canonical(candidate.path(), candidate.value());
        Checks.isTrue(resolved.startsWith(boundFor(resolved, true)),
            () -> new WorkspaceViolationException("路径超出工作区: " + candidate.value()));
        // 额外目录的展示形式是绝对路径，子 Agent 白名单里没有它，等于继续对子 Agent 关闭。
        enforceScope(resolved);
        return resolved;
    }

    /** 写入路径不能指向 Pilot 的仓库元数据或本地数据目录。 */
    public Path resolveWritable(String rawPath) {
        Path resolved = resolve(rawPath);
        return checkWritable(resolved);
    }

    /**
     * 校验写入路径但保留末段叶子节点不解引用符号链接，供 {@code delete_file}/{@code move_file} 准确拦截软链。
     * 父目录仍按真实路径做边界检查，防止经目录软链逃逸。
     */
    public Path resolveWritableLeaf(String rawPath) {
        ParsedCandidate candidate = parseCandidate(rawPath);
        Path leaf = candidate.path().getFileName();
        Path parent = candidate.path().getParent();
        if (leaf == null || parent == null) {
            return resolveWritable(candidate.value());
        }
        Path realParent = canonical(parent, candidate.value());
        Path leafPath = realParent.resolve(leaf).normalize();
        Checks.isTrue(
            realParent.startsWith(boundFor(realParent, true)) && leafPath.startsWith(boundFor(leafPath, true)),
            () -> new WorkspaceViolationException("路径超出工作区: " + candidate.value()));
        enforceScope(leafPath);
        return checkWritable(leafPath);
    }

    private record ParsedCandidate(String value, Path path) {
    }

    private ParsedCandidate parseCandidate(String rawPath) {
        String value = Checks.isNotBlank(rawPath, () -> new IllegalArgumentException("path must not be blank"));
        Path given;
        try {
            given = root.getFileSystem().getPath(value);
        } catch (InvalidPathException e) {
            throw new WorkspaceViolationException("非法路径: " + value);
        }
        return new ParsedCandidate(value, (given.isAbsolute() ? given : root.resolve(given)).normalize());
    }

    private void enforceScope(Path resolved) {
        String relative = display(resolved);
        Checks.isTrue(scope == null || ".".equals(relative) || scope.allowsPath(relative),
            () -> new WorkspaceViolationException(scope.denialHint(relative)));
    }

    private Path checkWritable(Path resolved) {
        Path owningBound = boundFor(resolved, false);
        Checks.isTrue(resolved.startsWith(owningBound),
            () -> new WorkspaceViolationException("路径位于只读参考目录，禁止写入: " + display(resolved)));
        Path relative = owningBound.relativize(resolved);
        for (int i = 0; i < relative.getNameCount(); i++) {
            String segment = relative.getName(i).toString();
            Checks.isTrue(!segment.equalsIgnoreCase(".git") && !segment.equalsIgnoreCase(".pilot"),
                () -> new WorkspaceViolationException("禁止写入工作区的 .git 或 .pilot 受保护目录"));
        }
        String displayRelative = display(resolved);
        Checks.isTrue(scope == null || ".".equals(displayRelative) || scope.allowsWritePath(displayRelative),
            () -> new WorkspaceViolationException(scope.writeDenialHint(displayRelative)));
        if (writeGuard != null) {
            writeGuard.checkWrite(resolved);
        }
        return resolved;
    }

    /** 候选路径落在哪个可见根上：命中多个时取更具体的那个，都不命中时交给默认根统一报越界。 */
    private Path boundFor(Path candidate, boolean includeReadOnly) {
        Path match = root;
        int best = -1;
        for (Path bound : roots) {
            if (candidate.startsWith(bound) && bound.getNameCount() > best) {
                match = bound;
                best = bound.getNameCount();
            }
        }
        if (includeReadOnly) {
            for (Path bound : readOnlyRoots) {
                if (candidate.startsWith(bound) && bound.getNameCount() > best) {
                    match = bound;
                    best = bound.getNameCount();
                }
            }
        }
        return match;
    }

    private static boolean isUnderAny(Path candidate, List<Path> bases) {
        return bases.stream().anyMatch(candidate::startsWith);
    }

    /**
     * 把候选路径换成真实路径：取最近现存祖先的 real path，再拼回尚未创建的后缀。
     *
     * <p>这一步必须发生在比较边界之前：Windows 临时目录等路径可能以 8.3 短名出现，
     * 而可见根都是 real path，直接比较前缀会把合法路径误判成越界。
     * 从现存祖先开始解析还避免通过“工作区内符号链接/新建子路径”越界：
     * workspace/link 指向外部目录时，workspace/link/new.txt 本身尚不存在，仍须拒绝。
     *
     * @throws WorkspaceViolationException 无法解析路径（含悬空链接）
     */
    private Path canonical(Path candidate, String value) {
        Path existing = candidate;
        while (existing != null && !Files.exists(existing, LinkOption.NOFOLLOW_LINKS)) {
            existing = existing.getParent();
        }
        Checks.isNotNull(existing, () -> new WorkspaceViolationException("无法验证工作区路径: " + value));
        try {
            return existing.toRealPath().resolve(existing.relativize(candidate)).normalize();
        } catch (IOException e) {
            // 悬空链接也属于现存节点；无法解析时必须拒绝，不能退回父目录后继续写入。
            throw new WorkspaceViolationException("无法验证工作区路径: " + value + "（" + e.getMessage() + "）");
        }
    }

    /** 用于事件的展示形式：工作区内返回相对路径，统一使用 {@code /}。 */
    public String display(Path path) {
        Path absolute = path.toAbsolutePath().normalize();
        if (!absolute.startsWith(root)) {
            return absolute.toString();
        }
        String relative = root.relativize(absolute).toString().replace('\\', '/');
        return relative.isEmpty() ? "." : relative;
    }
}
