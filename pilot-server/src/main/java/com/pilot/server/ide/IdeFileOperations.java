package com.pilot.server.ide;

import java.io.IOException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.concurrent.atomic.AtomicInteger;

import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

import com.pilot.core.workspace.PathValidator;
import com.pilot.core.workspace.WorkspaceViolationException;
import com.pilot.kit.util.Checks;

/**
 * IDE 文件树安全文件操作：新建文件/目录、重命名/移动与受限删除；
 * 严格受 {@link PathValidator} 工作区越界保护，禁止触碰工作区根目录、{@code .git} 与 {@code .pilot} 内部目录。
 */
final class IdeFileOperations {
    private static final int MAX_DELETE_ENTRIES = 2_000;

    private IdeFileOperations() {
    }

    public record FsMutationResult(String path, boolean directory, String action) {
    }

    static FsMutationResult create(PathValidator validator, String rawPath, boolean directory) {
        Path target = resolveMutableTarget(validator, rawPath, "path");
        if (Files.exists(target)) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "目标已存在: " + validator.display(target));
        }
        try {
            if (directory) {
                Files.createDirectories(target);
            } else {
                Path parent = target.getParent();
                if (parent != null) {
                    Files.createDirectories(parent);
                }
                Files.createFile(target);
            }
            return new FsMutationResult(validator.display(target).replace('\\', '/'), directory, "created");
        } catch (IOException error) {
            throw new ResponseStatusException(HttpStatus.INTERNAL_SERVER_ERROR, "创建失败: " + error.getMessage());
        }
    }

    static FsMutationResult rename(PathValidator validator, String rawFrom, String rawTo) {
        Path source = resolveMutableTarget(validator, rawFrom, "fromPath");
        Path target = resolveMutableTarget(validator, rawTo, "toPath");
        if (!Files.exists(source)) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "源路径不存在: " + rawFrom);
        }
        if (source.equals(target)) {
            return new FsMutationResult(validator.display(target).replace('\\', '/'), Files.isDirectory(source),
                "renamed");
        }
        if (Files.exists(target)) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "目标路径已存在: " + rawTo);
        }
        if (Files.isDirectory(source) && target.startsWith(source)) {
            throw new IllegalArgumentException("不能将目录移动到其自身子目录内");
        }
        boolean isDir = Files.isDirectory(source);
        try {
            Path parent = target.getParent();
            if (parent != null) {
                Files.createDirectories(parent);
            }
            Files.move(source, target);
            return new FsMutationResult(validator.display(target).replace('\\', '/'), isDir, "renamed");
        } catch (IOException error) {
            throw new ResponseStatusException(HttpStatus.INTERNAL_SERVER_ERROR, "重命名失败: " + error.getMessage());
        }
    }

    static FsMutationResult delete(PathValidator validator, String rawPath) {
        Path target = resolveMutableTarget(validator, rawPath, "path");
        if (!Files.exists(target)) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "路径不存在: " + rawPath);
        }
        boolean isDir = Files.isDirectory(target);
        String display = validator.display(target).replace('\\', '/');
        try {
            if (!isDir || Files.isSymbolicLink(target)) {
                Files.delete(target);
            } else {
                deleteBoundedDirectory(target);
            }
            return new FsMutationResult(display, isDir, "deleted");
        } catch (IOException error) {
            throw new ResponseStatusException(HttpStatus.INTERNAL_SERVER_ERROR, "删除失败: " + error.getMessage());
        }
    }

    private static Path resolveMutableTarget(PathValidator validator, String rawPath, String fieldName) {
        String trimmed = Checks.isNotBlank(rawPath, () -> new IllegalArgumentException("缺少路径参数 " + fieldName));
        String normalized = trimmed.replace('\\', '/');
        Path target = validator.resolve(normalized);
        Path root = validator.root();
        if (target.equals(root)) {
            throw new WorkspaceViolationException("禁止修改或删除工作区根目录");
        }
        IdeIntelligenceService.rejectProtectedPilotPath(root, target);
        Path relative = root.relativize(target);
        for (int i = 0; i < relative.getNameCount(); i++) {
            String segment = relative.getName(i).toString();
            if (".git".equalsIgnoreCase(segment)) {
                throw new WorkspaceViolationException("禁止直接修改或删除 .git 目录");
            }
        }
        return target;
    }

    private static void deleteBoundedDirectory(Path rootDir) throws IOException {
        AtomicInteger count = new AtomicInteger();
        Files.walkFileTree(rootDir, new SimpleFileVisitor<>() {
            @Override
            public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) {
                if (count.incrementAndGet() > MAX_DELETE_ENTRIES) {
                    throw new IllegalArgumentException("目录内条目超过安全删除上限 " + MAX_DELETE_ENTRIES);
                }
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) {
                if (count.incrementAndGet() > MAX_DELETE_ENTRIES) {
                    throw new IllegalArgumentException("目录内条目超过安全删除上限 " + MAX_DELETE_ENTRIES);
                }
                return FileVisitResult.CONTINUE;
            }
        });
        Files.walkFileTree(rootDir, new SimpleFileVisitor<>() {
            @Override
            public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
                Files.deleteIfExists(file);
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult postVisitDirectory(Path dir, IOException exc) throws IOException {
                if (exc != null) {
                    throw exc;
                }
                Files.deleteIfExists(dir);
                return FileVisitResult.CONTINUE;
            }
        });
    }
}
