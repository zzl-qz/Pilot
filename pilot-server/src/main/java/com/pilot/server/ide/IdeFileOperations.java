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
 * IDE 文件树安全文件操作工具：提供新建文件/目录、重命名/移动与受条目上限保护的删除；
 * 严格受 {@link PathValidator} 工作区越界保护，禁止触碰工作区根目录、{@code .git} 与 {@code .pilot} 内部目录。
 */
final class IdeFileOperations {

    private static final int MAX_DELETE_ENTRIES = 2_000; // 单次递归删除允许的最大文件与目录总数

    private IdeFileOperations() {
    }

    public record FsMutationResult(String path, boolean directory, String action) {
    }

    /** 在工作区内安全创建新文件或目录，目标已存在时返回 409 冲突 */
    static FsMutationResult create(PathValidator validator, String rawPath, boolean directory) {
        Path target = resolveMutableTarget(validator, rawPath, "path");
        if (Files.exists(target)) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "目标已存在: " + validator.display(target));
        }
        try {
            createTarget(target, directory);
            return new FsMutationResult(validator.display(target).replace('\\', '/'), directory, "created");
        } catch (IOException error) {
            throw new ResponseStatusException(HttpStatus.INTERNAL_SERVER_ERROR, "创建失败: " + error.getMessage());
        }
    }

    /** 新建文件时先补齐父目录，文件已存在则由创建操作报错，不能覆盖原文。 */
    private static void createTarget(Path target, boolean directory) throws IOException {
        if (directory) {
            Files.createDirectories(target);
            return;
        }
        Path parent = target.getParent();
        if (parent != null) Files.createDirectories(parent);
        Files.createFile(target);
    }

    /** 在工作区内安全重命名或移动文件与目录，禁止将目录移动到自身子目录内 */
    static FsMutationResult rename(PathValidator validator, String rawFrom, String rawTo) {
        Path source = resolveMutableTarget(validator, rawFrom, "fromPath");
        Path target = resolveMutableTarget(validator, rawTo, "toPath");
        if (!Files.exists(source)) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "源路径不存在: " + rawFrom);
        }
        // 两种路径写法可能指到同一个地方，这时直接按成功返回。
        if (source.equals(target)) {
            return new FsMutationResult(validator.display(target).replace('\\', '/'), Files.isDirectory(source),
                "renamed");
        }
        if (Files.exists(target)) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "目标路径已存在: " + rawTo);
        }
        // 先检查目标，再创建父目录，避免在待移动目录里建出自己的子目录。
        Checks.isTrue(!(Files.isDirectory(source) && target.startsWith(source)), "不能将目录移动到其自身子目录内");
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

    /** 在工作区内安全删除文件、符号链接或条目数受限的目录树 */
    static FsMutationResult delete(PathValidator validator, String rawPath) {
        Path target = resolveMutableTarget(validator, rawPath, "path");
        if (!Files.exists(target)) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "路径不存在: " + rawPath);
        }
        boolean isDir = Files.isDirectory(target);
        String display = validator.display(target).replace('\\', '/');
        try {
            // 目标是链接时只删链接本身，不能跟过去清空它指向的目录。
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

    /** 文件树允许改动普通文件，工作区根目录、内部数据和各层 .git 都要保护。 */
    private static Path resolveMutableTarget(PathValidator validator, String rawPath, String fieldName) {
        String trimmed = Checks.isNotBlank(rawPath, "缺少路径参数 " + fieldName);
        String normalized = trimmed.replace('\\', '/');
        Path target = validator.resolve(normalized);
        Path root = validator.root();
        Checks.isTrue(!target.equals(root), () -> new WorkspaceViolationException("禁止修改或删除工作区根目录"));
        IdeIntelligenceService.rejectProtectedPilotPath(root, target);
        Path relative = root.relativize(target);
        for (int i = 0; i < relative.getNameCount(); i++) {
            String segment = relative.getName(i).toString();
            Checks.isTrue(!".git".equalsIgnoreCase(segment), () -> new WorkspaceViolationException("禁止直接修改或删除 .git 目录"));
        }
        return target;
    }

    /** 目录要走两遍，先把数量查清楚，确认没有超过上限才开始删。 */
    private static void deleteBoundedDirectory(Path rootDir) throws IOException {
        AtomicInteger count = new AtomicInteger();
        // 连空目录也占一个名额。发现超限时这里还没删任何东西。
        Files.walkFileTree(rootDir, new SimpleFileVisitor<>() {
            @Override
            public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) {
                Checks.isTrue(count.incrementAndGet() <= MAX_DELETE_ENTRIES, "目录内条目超过安全删除上限 " + MAX_DELETE_ENTRIES);
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) {
                Checks.isTrue(count.incrementAndGet() <= MAX_DELETE_ENTRIES, "目录内条目超过安全删除上限 " + MAX_DELETE_ENTRIES);
                return FileVisitResult.CONTINUE;
            }
        });
        // 第二遍先删文件，等子项都处理完再删它们的父目录。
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
