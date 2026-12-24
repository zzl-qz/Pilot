package com.pilot.core.quality;

import com.pilot.core.util.Texts;
import com.pilot.core.workspace.PathValidator;

import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;

/**
 * 安全有界的工作区源码读取器：
 * 拒绝符号链接、超大文件、二进制与非 UTF-8 编码，使用有界流读取防止并发膨胀导致 OOM
 */
public final class WorkspaceTexts {

    public static final int MAX_BYTES = 8 * 1024 * 1024; // 单文件最大读取上限（与运行快照对齐）

    private WorkspaceTexts() {
    }

    public static String read(Path workspace, String relativePath) {
        return readBounded(workspace, relativePath, MAX_BYTES);
    }

    /** 校验工作区路径安全后，在字节上限内读取纯 UTF-8 文本；越界、二进制或超限时返回 null */
    static String readBounded(Path workspace, String relativePath, int maxBytes) {
        if (workspace == null || relativePath == null || relativePath.isBlank()) {
            return null;
        }
        try {
            Path file = new PathValidator(workspace).resolve(relativePath);
            return readRegularFile(file, maxBytes);
        } catch (RuntimeException e) {
            return null;
        }
    }

    /** 不跟随符号链接有界读取普通文件：多读 1 字节判断超限，遇二进制或非法 UTF-8 均返回 null */
    static String readRegularFile(Path file, int maxBytes) {
        if (file == null || maxBytes <= 0 || !Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) {
            return null;
        }
        try (InputStream in = Files.newInputStream(file, LinkOption.NOFOLLOW_LINKS)) {
            byte[] bytes = in.readNBytes(maxBytes + 1);
            if (bytes.length > maxBytes || Texts.isBinary(bytes)) {
                return null;
            }
            return decodeUtf8(bytes);
        } catch (IOException | RuntimeException e) {
            return null;
        }
    }

    /** 严格 UTF-8 解码，遇到损坏字节或不可映射字符立即抛错而不是静默替换成问号 */
    private static String decodeUtf8(byte[] bytes) throws CharacterCodingException {
        return StandardCharsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(bytes))
                .toString();
    }
}
