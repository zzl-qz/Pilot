package com.pilot.core.workspace;

import com.pilot.kit.util.Checks;
import lombok.Getter;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * 工作区路径校验器：将输入路径规范化为工作区边界内的真实绝对路径
 * 拦截 ../ 越界、符号链接逃逸、受保护元数据目录写入以及子 Agent 权限视图越权。
 */
public class PathValidator {

    /**
     * 写文件落盘前的动态守卫（例如跨会话原子文件认领校验），拒绝时抛出 WorkspaceViolationException
     */
    @FunctionalInterface
    public interface WriteGuard {
        void checkWrite(Path resolved);
    }

    @Getter
    private static class ParsedCandidate {
        private final String value; // 去空白后的原始路径文本
        private final Path path; // 基于工作区根目录归一化后的候选路径

        private ParsedCandidate(String value, Path path) {
            this.value = value;
            this.path = path;
        }
    }

    private final Path root; // 默认工作区真实根目录（构造时取 realPath 规避 Windows 8.3 短名偏差）
    private final List<Path> roots; // 本次运行可见可写的全部根目录（默认根在前）
    private final List<Path> readOnlyRoots; // 受控外部只读参考根目录（仅允许读与搜索）
    private final AgentScope scope; // 可选子 Agent 文件权限视图
    private final WriteGuard writeGuard; // 可选写前动态守卫

    public PathValidator(Path root) {
        this(root, List.of(), null, null);
    }

    public PathValidator(Path root, List<Path> extraRoots) {
        this(root, extraRoots, null, null);
    }

    public PathValidator(Path root, AgentScope scope) {
        this(root, List.of(), scope, null);
    }

    public PathValidator(Path root, List<Path> extraRoots, AgentScope scope) {
        this(root, extraRoots, scope, null);
    }

    /**
     * 核心构造：先把默认根解析成 realPath（规避 macOS /var 与 Windows 8.3 短名偏差），再整理全部可见根
     */
    private PathValidator(Path root, List<Path> extraRoots, AgentScope scope, WriteGuard writeGuard) {
        Checks.isNotNull(root, "root 不能为空");

        // 必须校验默认根是真实存在的目录并取 realPath，防止后续 startsWith 边界判定因软链失准
        Path absolute = root.toAbsolutePath().normalize();
        Checks.isTrue(Files.isDirectory(absolute), "工作区根目录不是有效目录：" + absolute);
        try {
            this.root = absolute.toRealPath();
        } catch (IOException e) {
            throw new UncheckedIOException("无法解析工作区根目录：" + absolute, e);
        }

        // 过滤并去重额外根目录，剔除与主根重叠或不存在的无效路径
        this.scope = scope;
        this.roots = RealPaths.visible(this.root, extraRoots, true);
        this.readOnlyRoots = List.of();
        this.writeGuard = writeGuard;
    }

    /** 内部快路径构造：复用已解析好的真实路径集合，避免 with* 派生时重复走磁盘 realPath */
    private PathValidator(Path root, List<Path> roots, List<Path> readOnlyRoots, AgentScope scope,
                          WriteGuard writeGuard, boolean resolved) {
        this.root = root;
        this.roots = roots;
        this.readOnlyRoots = readOnlyRoots;
        this.scope = scope;
        this.writeGuard = writeGuard;
    }

    /**
     * 附加写前动态守卫，返回共享同一根边界的新校验器
     */
    public PathValidator withWriteGuard(WriteGuard guard) {
        return new PathValidator(root, roots, readOnlyRoots, scope, guard, true);
    }

    /**
     * 附加受控的外部只读参考目录：允许绝对路径读/搜，但禁止写入且不计入可写根目录
     */
    public PathValidator withReadOnlyRoots(List<Path> extraReadOnlyRoots) {
        if (extraReadOnlyRoots == null || extraReadOnlyRoots.isEmpty()) {
            return this;
        }

        // 逐个转为真实目录，已经归属可写根或重复被其他只读根覆盖的直接跳过
        List<Path> resolved = new ArrayList<>(readOnlyRoots);
        for (Path candidate : extraReadOnlyRoots) {
            Path real = candidate == null ? null : RealPaths.directory(candidate);
            if (real == null || isUnderAny(real, roots) || isUnderAny(real, resolved)) {
                continue;
            }
            resolved.add(real);
        }
        return new PathValidator(root, roots, List.copyOf(resolved), scope, writeGuard, true);
    }

    public Path root() {
        return root;
    }

    /**
     * 返回本次运行可见可写的全部根目录（默认工作区在前）
     */
    public List<Path> roots() {
        return roots;
    }

    /**
     * 返回受控外部只读参考根目录（仅允许读/搜，禁止写入）
     */
    public List<Path> readOnlyRoots() {
        return readOnlyRoots;
    }

    public AgentScope scope() {
        return scope;
    }

    /**
     * 判断路径是否在当前权限视图内，供目录列举与搜索过滤结果
     */
    public boolean allows(Path path) {
        if (scope == null) {
            return true;
        }
        return scope.allowsPath(display(path));
    }

    /**
     * 判断目录是否可见（白名单覆盖其子路径时仍允许列出）
     */
    public boolean allowsDirectory(Path path) {
        if (scope == null) {
            return true;
        }
        return scope.allowsDirectory(display(path));
    }

    /**
     * 解析并校验可读路径，越界抛出 WorkspaceViolationException，空串抛出 IllegalArgumentException
     */
    public Path resolve(String rawPath) {
        ParsedCandidate candidate = parseCandidate(rawPath);
        Path resolved = canonical(candidate.getPath(), candidate.getValue());
        Checks.isTrue(resolved.startsWith(boundFor(resolved, true)),
                () -> new WorkspaceViolationException("路径超出工作区: " + candidate.getValue()));

        // 额外目录的展示形式是绝对路径，不在子 Agent 白名单内时仍保持隔离
        enforceScope(resolved);
        return resolved;
    }

    /**
     * 解析并校验可写路径（禁止写入只读参考目录以及 .git/.pilot 受保护目录）
     */
    public Path resolveWritable(String rawPath) {
        Path resolved = resolve(rawPath);
        return checkWritable(resolved);
    }

    /**
     * 校验写入路径但保留末段叶子节点不解引用符号链接，供删除/移动工具准确拦截软链
     */
    public Path resolveWritableLeaf(String rawPath) {
        ParsedCandidate candidate = parseCandidate(rawPath);
        Path leaf = candidate.getPath().getFileName();
        Path parent = candidate.getPath().getParent();
        if (leaf == null || parent == null) {
            return resolveWritable(candidate.getValue());
        }

        // 父目录按真实路径校验，防止经目录软链逃逸工作区
        Path realParent = canonical(parent, candidate.getValue());
        Path leafPath = realParent.resolve(leaf).normalize();
        Checks.isTrue(
                realParent.startsWith(boundFor(realParent, true)) && leafPath.startsWith(boundFor(leafPath, true)),
                () -> new WorkspaceViolationException("路径超出工作区: " + candidate.getValue()));

        enforceScope(leafPath);
        return checkWritable(leafPath);
    }

    /**
     * 生成事件展示路径：工作区内返回相对路径并统一使用 / 分隔
     */
    public String display(Path path) {
        Path absolute = path.toAbsolutePath().normalize();
        if (!absolute.startsWith(root)) {
            return absolute.toString();
        }
        String relative = root.relativize(absolute).toString().replace('\\', '/');
        return relative.isEmpty() ? "." : relative;
    }

    /**
     * 解析原始路径字符串，相对路径默认挂到主工作区根下并做语法归一化
     */
    private ParsedCandidate parseCandidate(String rawPath) {
        String value = Checks.isNotBlank(rawPath, "path 不能为空");
        Path given;
        try {
            given = root.getFileSystem().getPath(value);
        } catch (InvalidPathException e) {
            throw new WorkspaceViolationException("非法路径: " + value);
        }
        return new ParsedCandidate(value, (given.isAbsolute() ? given : root.resolve(given)).normalize());
    }

    /**
     * 校验已解析路径是否落在子 Agent 的可读白名单内（工作区根 "." 放行）
     */
    private void enforceScope(Path resolved) {
        String relative = display(resolved);
        Checks.isTrue(scope == null || ".".equals(relative) || scope.allowsPath(relative),
                () -> new WorkspaceViolationException(scope.denialHint(relative)));
    }

    /**
     * 写前三重拦截：禁止写只读参考目录、禁止写 .git/.pilot 元数据目录、校验子 Agent 写范围与动态守卫
     */
    private Path checkWritable(Path resolved) {
        // 1. 必须归属于可写根目录，而非只读参考目录
        Path owningBound = boundFor(resolved, false);
        Checks.isTrue(resolved.startsWith(owningBound),
                () -> new WorkspaceViolationException("路径位于只读参考目录，禁止写入: " + display(resolved)));

        // 2. 禁止写入 .git 或 .pilot 受保护目录（跨平台不区分大小写）
        Path relative = owningBound.relativize(resolved);
        for (int i = 0; i < relative.getNameCount(); i++) {
            String segment = relative.getName(i).toString();
            Checks.isTrue(!segment.equalsIgnoreCase(".git") && !segment.equalsIgnoreCase(".pilot"),
                    () -> new WorkspaceViolationException("禁止写入工作区的 .git 或 .pilot 受保护目录"));
        }

        // 3. 校验子 Agent 写范围与动态写守卫
        String displayRelative = display(resolved);
        Checks.isTrue(scope == null || ".".equals(displayRelative) || scope.allowsWritePath(displayRelative),
                () -> new WorkspaceViolationException(scope.writeDenialHint(displayRelative)));
        if (writeGuard != null) {
            writeGuard.checkWrite(resolved);
        }
        return resolved;
    }

    /**
     * 定位候选路径命中的最具体可见根，均不命中时回退默认根由上层统一报越界
     */
    private Path boundFor(Path candidate, boolean includeReadOnly) {
        Path match = root;
        int best = -1;

        // 先在可写根目录里找层级最深（最具体）的命中根，防止嵌套目录匹配错归属
        for (Path bound : roots) {
            if (!candidate.startsWith(bound) || bound.getNameCount() <= best) continue;
            match = bound;
            best = bound.getNameCount();
        }
        if (!includeReadOnly) return match;

        // 读场景再扫外部只读参考根，同样优先取最具体的那个根
        for (Path bound : readOnlyRoots) {
            if (!candidate.startsWith(bound) || bound.getNameCount() <= best) continue;
            match = bound;
            best = bound.getNameCount();
        }
        return match;
    }

    private static boolean isUnderAny(Path candidate, List<Path> bases) {
        return bases.stream().anyMatch(candidate::startsWith);
    }

    /**
     * 取最近现存祖先的真实路径再拼回待创建后缀，防止短路径误判或借软链新建逃逸文件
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
            // 悬空链接也属于现存节点，无法解析时必须拒绝，不能回退父目录继续写入
            throw new WorkspaceViolationException("无法验证工作区路径: " + value + "（" + e.getMessage() + "）");
        }
    }
}
