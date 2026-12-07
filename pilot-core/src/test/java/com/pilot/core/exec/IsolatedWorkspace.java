package com.pilot.core.exec;

import java.io.IOException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import com.pilot.core.util.FileTrees;
import com.pilot.core.util.Sha256;
import com.pilot.core.workspace.PathValidator;
import com.pilot.kit.util.Checks;

/** 物化可见文件与提案；不挂载真实工作区、Git 管理目录或 Pilot 数据目录。 */
public final class IsolatedWorkspace implements AutoCloseable {
    private static final long MAX_FILE = 32L * 1024 * 1024;
    private static final long MAX_TOTAL = 256L * 1024 * 1024;
    private final Path root;
    private final List<String> excluded = new ArrayList<>();

    public List<String> excludedDirectories() {
        return List.copyOf(excluded);
    }

    private final Map<String, byte[]> baseline = new LinkedHashMap<>();

    private IsolatedWorkspace(Path root) {
        this.root = root;
    }

    public Path root() {
        return root;
    }

    public static IsolatedWorkspace create(PathValidator source, Map<String, String> proposals) throws IOException {
        return create(source, proposals, false);
    }

    public static IsolatedWorkspace createForBuild(PathValidator source, Map<String, String> proposals)
        throws IOException {
        return create(source, proposals, true);
    }

    private static IsolatedWorkspace create(PathValidator source, Map<String, String> proposals, boolean build)
        throws IOException {
        IsolatedWorkspace copy = new IsolatedWorkspace(Files.createTempDirectory("pilot-isolated-").toRealPath());
        long[] total = {0};
        try {
            copy.copySource(source, build, total);
            copy.applyProposals(source, proposals, total);
            return copy;
        } catch (IOException | RuntimeException e) {
            try {
                copy.close();
            } catch (IOException cleanup) {
                e.addSuppressed(cleanup);
            }
            throw e;
        }
    }

    /** 按 scope 复制可见文件，跳过受保护路径；构建模式下把产物目录记入 excluded。 */
    private void copySource(PathValidator source, boolean build, long[] total) throws IOException {
        Files.walkFileTree(source.root(), new SimpleFileVisitor<>() {
            @Override
            public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) throws IOException {
                if (dir.equals(source.root())) {
                    return FileVisitResult.CONTINUE;
                }
                if (build && generated(dir)) {
                    excluded.add(source.display(dir));
                    return FileVisitResult.SKIP_SUBTREE;
                }
                if (reserved(source.display(dir)) || !source.allowsDirectory(dir)) {
                    return FileVisitResult.SKIP_SUBTREE;
                }
                Files.createDirectories(root.resolve(source.display(dir)));
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
                String name = source.display(file);
                if (build && generated(file)) {
                    excluded.add(name);
                    return FileVisitResult.CONTINUE;
                }
                if (reserved(name) || !source.allows(file)) {
                    return FileVisitResult.CONTINUE;
                }
                Checks.isTrue(attrs.isRegularFile() && !attrs.isSymbolicLink(),
                    () -> new IOException("隔离副本不支持链接或特殊文件：" + name));
                long size = attrs.size();
                Checks.isTrue(size <= MAX_FILE && baseline.size() < 50000,
                    () -> new IOException("隔离副本超过文件或总大小上限，命令未执行：" + name));
                total[0] += size;
                Checks.isTrue(total[0] <= MAX_TOTAL, () -> new IOException("隔离副本超过文件或总大小上限，命令未执行：" + name));
                source.resolve(name); // 复制前再检查祖先路径，不能沿已换成外部链接的目录读取。
                Path target = root.resolve(name);
                Files.createDirectories(target.getParent());
                Files.copy(file, target, StandardCopyOption.COPY_ATTRIBUTES, LinkOption.NOFOLLOW_LINKS);
                Checks.isTrue(Files.isRegularFile(target, LinkOption.NOFOLLOW_LINKS) && Files.size(target) <= MAX_FILE,
                    () -> new IOException("快照期间文件发生变化：" + name));
                baseline.put(name, hash(target));
                return FileVisitResult.CONTINUE;
            }
        });
    }

    /** 把提案覆盖到副本上并登记基线；受保护路径与被排除的产物目录一律拒绝。 */
    private void applyProposals(PathValidator source, Map<String, String> proposals, long[] total) throws IOException {
        PathValidator targetPaths = new PathValidator(root, source.scope());
        for (var entry : proposals.entrySet()) {
            Checks.isTrue(!reserved(entry.getKey()), () -> new IOException("提案包含受保护路径：" + entry.getKey()));
            Path target = targetPaths.resolve(entry.getKey());
            String normalized = targetPaths.display(target);
            Checks.isTrue(
                !excluded.stream().anyMatch(dir -> normalized.equals(dir) || normalized.startsWith(dir + "/")),
                () -> new IOException("提案修改了被排除的构建产物，不能校验：" + normalized));
            byte[] content = entry.getValue().getBytes(java.nio.charset.StandardCharsets.UTF_8);
            Checks.isTrue(content.length <= MAX_FILE, () -> new IOException("提案超过隔离副本大小上限"));
            total[0] += content.length;
            Checks.isTrue(total[0] <= MAX_TOTAL, () -> new IOException("提案超过隔离副本大小上限"));
            Checks.isTrue(baseline.containsKey(normalized) || baseline.size() < 50000,
                () -> new IOException("提案超过隔离副本文件数量上限"));
            Files.createDirectories(target.getParent());
            Files.write(target, content);
            baseline.put(normalized, hash(target));
        }
    }

    private static boolean generated(Path path) {
        String name = path.getFileName().toString();
        Path parent = path.getParent();
        return name.equals("node_modules") || name.equals(".gradle")
            || name.equals("target") && Files.isRegularFile(parent.resolve("pom.xml"))
            || name.equals("build") && (Files.isRegularFile(parent.resolve("build.gradle"))
                || Files.isRegularFile(parent.resolve("build.gradle.kts")));
    }

    private static boolean reserved(String path) {
        for (String part : path.replace('\\', '/').split("/")) {
            if (part.equalsIgnoreCase(".git") || part.equalsIgnoreCase(".pilot")) {
                return true;
            }
        }
        return false;
    }

    /** 构建输出可以留在临时目录；被校验的源文件若遭命令改写，不能报告原候选通过。 */
    public void verifySourceUnchanged() throws IOException {
        for (var entry : baseline.entrySet()) {
            for (Path part = root.resolve(entry.getKey()); !part.equals(root); part = part.getParent()) {
                Checks.isTrue(!Files.isSymbolicLink(part), () -> new IOException("校验命令把候选文件替换成了链接：" + entry.getKey()));
            }
            Path file = new PathValidator(root).resolve(entry.getKey());
            Checks.isTrue(
                Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS) && Files.size(file) <= MAX_FILE
                    && Arrays.equals(entry.getValue(), hash(file)),
                () -> new IOException("校验命令改写了候选文件，结果无效：" + entry.getKey()));
        }
    }

    private static byte[] hash(Path file) throws IOException {
        try (var input = Files.newInputStream(file, LinkOption.NOFOLLOW_LINKS)) {
            var digest = Sha256.newDigest();
            byte[] buffer = new byte[8192];
            int count;
            long bytes = 0;
            while ((count = input.read(buffer)) >= 0) {
                bytes += count;
                Checks.isTrue(bytes <= MAX_FILE, () -> new IOException("快照文件超过大小上限"));
                digest.update(buffer, 0, count);
            }
            return digest.digest();
        }
    }

    @Override
    public void close() throws IOException {
        FileTrees.delete(root);
    }
}
