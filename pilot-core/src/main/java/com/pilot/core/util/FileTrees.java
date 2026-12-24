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

    /**
     * 把会话 ID 清洗成安全的目录名：只留字母数字和 ._-，防止路径穿越和跨平台非法字符
     */
    private static String sanitizeWorkflowSessionId(String sessionId) {
        if (sessionId == null || sessionId.isBlank()) {
            return "default";
        }

        // 逐字符过白名单，不在白名单里的一律换成下划线
        String stripped = sessionId.strip();
        StringBuilder cleaned = new StringBuilder(stripped.length());
        for (int i = 0; i < stripped.length(); i++) {
            char c = stripped.charAt(i);
            boolean safe = (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9')
                    || c == '.' || c == '_' || c == '-';
            cleaned.append(safe ? c : '_');
        }

        // 防清洗后退化成 "." 或 ".." 这种相对目录段，统一转小写兼容大小写不敏感文件系统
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

    /**
     * 原子落盘核心流程：在目标同目录创建临时文件 -> 写入并按需 fsync -> 同步权限 -> 原子替换，finally 清理残留临时文件
     */
    private static void writeAtomicInternal(Path target, byte[] bytes, boolean sync, boolean preservePermissions,
                                            Set<PosixFilePermission> explicitPermissions, MoveMode mode,
                                            String nonAtomicError) throws IOException {
        requireNotNull(target, "target 不能为空");
        requireNotNull(bytes, "bytes 不能为空");

        // 临时文件必须建在目标同目录（同一挂载点），否则 ATOMIC_MOVE 跨文件系统必失败
        Path absolute = target.toAbsolutePath();
        Path parent = absolute.getParent();
        if (parent != null) {
            Files.createDirectories(parent);
        } else {
            parent = Path.of(".").toAbsolutePath();
        }

        // 写内容、套权限、替换目标；中途任一步抛错都在 finally 里把孤儿临时文件清掉
        Path tmp = Files.createTempFile(parent, ".pilot-", ".tmp");
        try {
            writeTempFile(tmp, bytes, sync);
            applyPermissions(tmp, absolute, preservePermissions, explicitPermissions);
            moveTempIntoPlace(tmp, absolute, mode, nonAtomicError);
        } finally {
            Files.deleteIfExists(tmp);
        }
    }

    /**
     * 写临时文件；开启 sync 时用 FileChannel 循环写完并 force(true) 刷盘保证崩溃不丢数据
     */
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

    /**
     * 按需给临时文件设置显式 POSIX 权限或继承旧文件权限（Windows 等非 POSIX 系统静默跳过）
     */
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

    /**
     * 将写好的临时文件移到目标路径：优先 ATOMIC_MOVE，不支持时按 MoveMode 决定降级替换或拒覆盖
     */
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

    /**
     * 底层文件系统不支持原子替换时的降级移动策略
     */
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

        // 先遍历收集全部路径再按字典逆序排，确保子文件/子目录先于父目录被删除
        List<Path> entries = new ArrayList<>();
        walkBestEffort(root, onFailure, entries::add);
        entries.sort(Comparator.reverseOrder());

        // 逐个尝试删除并分类计数，单条删不掉只回调 onFailure 不中断其余清理
        int files = 0;
        int directories = 0;
        for (Path entry : entries) {
            DeleteOutcome outcome = deleteSingleEntry(entry, onFailure);
            if (outcome == DeleteOutcome.DIRECTORY) directories++;
            else if (outcome == DeleteOutcome.FILE) files++;
        }
        return new Deletion(files, directories);
    }

    /**
     * 删除单个路径并返回它原本是文件还是目录，用于删除统计
     */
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

    /**
     * 遍历目录树并对每个条目执行动作，根路径级别异常统一交给 onFailure
     */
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

        // 先解除 Windows 只读属性再执行删除动作，避免 .git 对象等只读文件删不掉
        private FileVisitResult process(Path path) throws IOException {
            try {
                makeWritable(path);
                action.accept(path);
                return FileVisitResult.CONTINUE;
            } catch (IOException error) {
                return handleFailure(path, error);
            }
        }

        // 摘掉只读标记（跳过软链本身，防止顺着软链改到外部目标文件属性）
        private static void makeWritable(Path path) {
            if (Files.isSymbolicLink(path)) {
                return;
            }

            // 优先通过 NIO DosFileAttributeView 清只读位，失败时在 Windows 上退回 File.setWritable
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

        // 无失败回调时直接上抛中断删除，有回调则记下错误继续清理其余条目
        private FileVisitResult handleFailure(Path path, IOException error) throws IOException {
            if (onFailure == null) {
                throw error;
            }
            onFailure.accept(path, error);
            return FileVisitResult.CONTINUE;
        }
    }
}
