package com.pilot.core.tool.file;

import com.pilot.core.workspace.WorkspaceViolationException;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.LinkOption;
import java.nio.file.Path;

/**
 * 会话只读附件路径解析器：仅接受绝对路径，显式禁止 {@code ..} 穿越、符号链接逃逸与跨会话目录越界
 */
final class ReadOnlyAttachmentPathResolver {

    private ReadOnlyAttachmentPathResolver() {
    }

    /** 校验并解析会话只读附件的真实路径，确保路径落在当前会话附件目录下且全程不含符号链接。 */
    static Path resolve(String rawPath, Path attachmentRoot, WorkspaceViolationException fallbackError) {
        String trimmed = rawPath == null ? "" : rawPath.strip();
        Path given = parseAbsoluteAttachmentPath(trimmed, attachmentRoot, fallbackError);
        Path realRoot = resolveAttachmentRealRoot(attachmentRoot, fallbackError);
        Path relative = relativizeUnderAttachmentRoot(given.normalize(), attachmentRoot, realRoot, fallbackError);
        if (relative.getNameCount() == 0 || relative.toString().isEmpty()) {
            return realRoot;
        }

        // 逐段步进校验，拒绝任意中间或末级符号链接
        Path cursor = walkWithoutSymlinks(realRoot, relative, trimmed);
        if (!Files.exists(cursor, LinkOption.NOFOLLOW_LINKS)) {
            return cursor;
        }
        try {
            Path realTarget = cursor.toRealPath();
            if (!realTarget.startsWith(realRoot)) {
                throw new WorkspaceViolationException("路径超出当前会话附件目录: " + trimmed);
            }
            return realTarget;
        } catch (IOException e) {
            throw new WorkspaceViolationException("无法验证会话附件路径: " + trimmed);
        }
    }

    /** 解析附件绝对路径并在规范化前先拦住任意 ".." 段，防止靠目录穿越绕过前缀判断。 */
    private static Path parseAbsoluteAttachmentPath(String trimmed, Path attachmentRoot,
                                                    WorkspaceViolationException fallbackError) {
        if (trimmed.isEmpty()) {
            throw fallbackError;
        }

        // 用附件根目录所属 FileSystem 构造 Path（兼容自定义文件系统单测），只放行绝对路径
        Path given;
        try {
            given = attachmentRoot.getFileSystem().getPath(trimmed);
        } catch (InvalidPathException e) {
            throw fallbackError;
        }
        if (!given.isAbsolute()) {
            throw fallbackError;
        }

        // 在 normalize() 消解之前逐段检查原始路径，禁止出现任何父目录穿越段
        for (int i = 0; i < given.getNameCount(); i++) {
            if ("..".equals(given.getName(i).toString())) {
                throw new WorkspaceViolationException("路径超出工作区或包含禁止的父目录穿越: " + trimmed);
            }
        }
        return given;
    }

    private static Path resolveAttachmentRealRoot(Path attachmentRoot, WorkspaceViolationException fallbackError) {
        if (!Files.isDirectory(attachmentRoot, LinkOption.NOFOLLOW_LINKS)) {
            throw fallbackError;
        }
        try {
            return attachmentRoot.toRealPath();
        } catch (IOException e) {
            throw fallbackError;
        }
    }

    private static Path relativizeUnderAttachmentRoot(Path normalized, Path attachmentRoot, Path realRoot,
                                                      WorkspaceViolationException fallbackError) {
        if (normalized.startsWith(realRoot)) {
            return realRoot.relativize(normalized);
        }
        if (normalized.startsWith(attachmentRoot)) {
            return attachmentRoot.relativize(normalized);
        }
        throw fallbackError;
    }

    /** 从真实附件根目录起逐段向下拼接，任意一级碰到符号链接就立刻拒绝，防软链逃逸。 */
    private static Path walkWithoutSymlinks(Path realRoot, Path relative, String trimmed) {
        Path cursor = realRoot;
        for (int i = 0; i < relative.getNameCount(); i++) {
            String segment = relative.getName(i).toString();
            if (segment.isEmpty() || ".".equals(segment) || "..".equals(segment)) {
                throw new WorkspaceViolationException("路径超出工作区或包含禁止的父目录穿越: " + trimmed);
            }
            cursor = cursor.resolve(segment);
            if (Files.exists(cursor, LinkOption.NOFOLLOW_LINKS) && Files.isSymbolicLink(cursor)) {
                throw new WorkspaceViolationException("拒绝通过符号链接读取会话附件: " + trimmed);
            }
        }
        return cursor;
    }
}
