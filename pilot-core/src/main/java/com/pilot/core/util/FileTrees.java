package com.pilot.core.util;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.DosFileAttributeView;
import java.nio.file.attribute.PosixFilePermission;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.function.BiConsumer;

/**
 * 原子写盘与目录树删除工具：先删除子项再删除根路径，符号链接仅删除链接本身
 * <p>
 * 供启动引导（JEP 458 源码直启）直接编译复用，须保持仅依赖 JDK 与 pilot-core。
 */
public final class FileTrees {

    /**
     * 尽力删除统计结果：实际删除的文件数与目录数
     */
    public record Deletion(int files, int directories) {
    }

    private enum MoveMode {
        FALLBACK_REPLACE, STRICT, FAIL_IF_EXISTS
    }

    private enum DeleteOutcome {
        NONE, FILE, DIRECTORY
    }

    private FileTrees() {
    }

    /**
     * 返回工作区下会话级工作流记录目录（<workspace>/.pilot/workflows/<sessionId>），避免 verify 与 flow 产生包循环依赖
     */
    public static Path workflowDir(Path workspace, String sessionId) {
        return workspace.toAbsolutePath().normalize()
                .resolve(".pilot")
                .resolve("workflows")
                .resolve(sanitizeWorkflowSessionId(sessionId));
    }

    private static String sanitizeWorkflowSessionId(String sessionId) {
        if (sessionId == null || sessionId.isBlank()) {
            return "default";
        }
        String stripped = sessionId.strip();
        StringBuilder cleaned = new StringBuilder(stripped.length());
        for (int i = 0; i < stripped.length(); i++) {
            char c = stripped.charAt(i);
            boolean safe = (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9')
                    || c == '.' || c == '_' || c == '-';
            cleaned.append(safe ? c : '_');
        }
        String result = cleaned.toString();
        if (result.isEmpty() || ".".equals(result) || "..".equals(result)) {
            return "default";
        }
        return result.toLowerCase(Locale.ROOT);
    }

    /**
     * 原子写文件（UTF-8）：父目录不存在时自动创建，写同目录临时文件后再尽量原子替换目标
     */
    public static void writeAtomic(Path target, String content) throws IOException {
        requireNotNull(content, "content 不能为空");
        writeAtomic(target, content.getBytes(StandardCharsets.UTF_8));
    }

    /**
     * 原子写文件：父目录不存在时自动创建，保留已有文件权限，移动失败时清理临时文件
     */
    public static void writeAtomic(Path target, byte[] bytes) throws IOException {
        writeAtomicInternal(target, bytes, false, true, null, MoveMode.FALLBACK_REPLACE, null);
    }

    /**
     * 原子写文件并在替换前 fsync 临时文件，供需要崩溃一致性的状态落盘使用
     */
    public static void writeAtomicSync(Path target, byte[] bytes) throws IOException {
        writeAtomicInternal(target, bytes, true, false, null, MoveMode.FALLBACK_REPLACE, null);
    }

    /**
     * 原子写文件、fsync 并可选保留目标文件原有 POSIX 权限（Windows 上自动忽略不支持的 POSIX 视图）
     */
    public static void writeAtomicSync(Path target, byte[] bytes, boolean preservePermissions) throws IOException {
        writeAtomicInternal(target, bytes, true, preservePermissions, null, MoveMode.FALLBACK_REPLACE, null);
    }

    /**
     * 原子写入并 fsync；遇到不支持原子替换的磁盘时，仅在目标尚不存在时退回普通移动，
     * 已存在目标则抛出指定中文错误以保留旧文件
     */
    public static void writeAtomicSyncNewOrFail(Path target, byte[] bytes, String nonAtomicError) throws IOException {
        writeAtomicInternal(target, bytes, true, false, null, MoveMode.FAIL_IF_EXISTS, nonAtomicError);
    }

    private static void writeAtomicInternal(Path target, byte[] bytes, boolean sync, boolean preservePermissions,
                                            Set<PosixFilePermission> explicitPermissions, MoveMode mode,
                                            String nonAtomicError) throws IOException {
        requireNotNull(target, "target 不能为空");
        requireNotNull(bytes, "bytes 不能为空");
        Path absolute = target.toAbsolutePath();
        Path parent = absolute.getParent();
        if (parent != null) {
            Files.createDirectories(parent);
        } else {
            parent = Path.of(".").toAbsolutePath();
        }

        Path tmp = Files.createTempFile(parent, ".pilot-", ".tmp");
        try {
            writeTempFile(tmp, bytes, sync);
            applyPermissions(tmp, absolute, preservePermissions, explicitPermissions);
            moveTempIntoPlace(tmp, absolute, mode, nonAtomicError);
        } finally {
            Files.deleteIfExists(tmp);
        }
    }

    private static void writeTempFile(Path tmp, byte[] bytes, boolean sync) throws IOException {
        if (!sync) {
            Files.write(tmp, bytes);
            return;
        }
        try (FileChannel channel = FileChannel.open(
                tmp, StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING)) {
            ByteBuffer buffer = ByteBuffer.wrap(bytes);
            while (buffer.hasRemaining()) {
                channel.write(buffer);
            }
            channel.force(true);
        }
    }

    private static void applyPermissions(Path tmp, Path target, boolean preserveExisting,
                                         Set<PosixFilePermission> explicit) throws IOException {
        if (explicit != null && !explicit.isEmpty()) {
            try {
                Files.setPosixFilePermissions(tmp, explicit);
            } catch (UnsupportedOperationException ignored) {
                // Windows 等非 POSIX 文件系统自动跳过
            }
            return;
        }
        if (!preserveExisting || !Files.exists(target)) return;
        try {
            Files.setPosixFilePermissions(tmp, Files.getPosixFilePermissions(target));
        } catch (UnsupportedOperationException ignored) {
            // Windows 等非 POSIX 文件系统自动跳过
        }
    }

    private static void moveTempIntoPlace(Path tmp, Path target, MoveMode mode, String nonAtomicError)
            throws IOException {
        if (mode == MoveMode.STRICT) {
            Files.move(tmp, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            return;
        }
        try {
            Files.move(tmp, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } catch (AtomicMoveNotSupportedException e) {
            fallbackMoveOnNonAtomic(tmp, target, mode, nonAtomicError, e);
        } catch (FileAlreadyExistsException e) {
            // Windows 某些驱动上 ATOMIC_MOVE + REPLACE_EXISTING 可能仍抛 FileAlreadyExistsException
            if (mode == MoveMode.FAIL_IF_EXISTS) {
                throw new IOException(nonAtomicError == null ? "目标磁盘不支持原子替换" : nonAtomicError, e);
            }
            Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    private static void fallbackMoveOnNonAtomic(Path tmp, Path target, MoveMode mode, String nonAtomicError,
                                                AtomicMoveNotSupportedException cause) throws IOException {
        if (mode != MoveMode.FAIL_IF_EXISTS) {
            Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING);
            return;
        }
        if (Files.exists(target)) {
            throw new IOException(nonAtomicError == null ? "目标磁盘不支持原子替换" : nonAtomicError, cause);
        }
        Files.move(tmp, target);
    }

    public static void delete(Path root) throws IOException {
        Files.walkFileTree(root, new DeleteVisitor(root, false, null, Files::deleteIfExists));
    }

    public static void deleteIfExists(Path root) throws IOException {
        Files.walkFileTree(root, new DeleteVisitor(root, true, null, Files::deleteIfExists));
    }

    public static void deleteBestEffort(Path root) {
        walkBestEffort(root, (path, error) -> {
        }, Files::deleteIfExists);
    }

    /**
     * 按逆序尽力删除并统计实际删除的条目；符号链接按删除时的目标类型计数
     */
    public static Deletion deleteBestEffort(Path root, BiConsumer<Path, IOException> onFailure) {
        requireNotNull(onFailure, "onFailure 不能为空");
        List<Path> entries = new ArrayList<>();
        walkBestEffort(root, onFailure, entries::add);
        entries.sort(Comparator.reverseOrder());

        int files = 0;
        int directories = 0;
        for (Path entry : entries) {
            DeleteOutcome outcome = deleteSingleEntry(entry, onFailure);
            if (outcome == DeleteOutcome.DIRECTORY) directories++;
            else if (outcome == DeleteOutcome.FILE) files++;
        }
        return new Deletion(files, directories);
    }

    private static DeleteOutcome deleteSingleEntry(Path entry, BiConsumer<Path, IOException> onFailure) {
        try {
            boolean directory = Files.isDirectory(entry);
            if (!Files.deleteIfExists(entry)) return DeleteOutcome.NONE;
            return directory ? DeleteOutcome.DIRECTORY : DeleteOutcome.FILE;
        } catch (IOException error) {
            onFailure.accept(entry, error);
            return DeleteOutcome.NONE;
        }
    }

    private static void walkBestEffort(Path root, BiConsumer<Path, IOException> onFailure, PathAction action) {
        try {
            Files.walkFileTree(root, new DeleteVisitor(root, true, onFailure, action));
        } catch (IOException error) {
            onFailure.accept(root, error);
        }
    }

    // 本类供 JEP 458 源码直启（无外部 classpath），内置空值校验避免引入 pilot-kit 依赖
    private static void requireNotNull(Object value, String message) {
        if (value == null) {
            throw new IllegalArgumentException(message);
        }
    }

    @FunctionalInterface
    private interface PathAction {
        void accept(Path path) throws IOException;
    }

    private static class DeleteVisitor extends SimpleFileVisitor<Path> {

        private final Path root;
        private final boolean allowMissingRoot;
        private final BiConsumer<Path, IOException> onFailure;
        private final PathAction action;

        private DeleteVisitor(Path root, boolean allowMissingRoot, BiConsumer<Path, IOException> onFailure,
                              PathAction action) {
            this.root = root;
            this.allowMissingRoot = allowMissingRoot;
            this.onFailure = onFailure;
            this.action = action;
        }

        @Override
        public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
            return process(file);
        }

        @Override
        public FileVisitResult visitFileFailed(Path file, IOException error) throws IOException {
            if (error instanceof NoSuchFileException && (allowMissingRoot || !file.equals(root))) {
                return FileVisitResult.CONTINUE;
            }
            return handleFailure(file, error);
        }

        @Override
        public FileVisitResult postVisitDirectory(Path dir, IOException error) throws IOException {
            return error == null ? process(dir) : handleFailure(dir, error);
        }

        private FileVisitResult process(Path path) throws IOException {
            try {
                makeWritable(path);
                action.accept(path);
                return FileVisitResult.CONTINUE;
            } catch (IOException error) {
                return handleFailure(path, error);
            }
        }

        private static void makeWritable(Path path) {
            if (Files.isSymbolicLink(path)) {
                return;
            }
            try {
                DosFileAttributeView dos = Files.getFileAttributeView(
                        path, DosFileAttributeView.class, LinkOption.NOFOLLOW_LINKS);
                if (dos != null) {
                    dos.setReadOnly(false);
                } else if (HostOs.isWindows()) {
                    path.toFile().setWritable(true);
                }
            } catch (IOException | UnsupportedOperationException ignored) {
                if (HostOs.isWindows()) {
                    path.toFile().setWritable(true);
                }
            }
        }

        private FileVisitResult handleFailure(Path path, IOException error) throws IOException {
            if (onFailure == null) {
                throw error;
            }
            onFailure.accept(path, error);
            return FileVisitResult.CONTINUE;
        }
    }
}
