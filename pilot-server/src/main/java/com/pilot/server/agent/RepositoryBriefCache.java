package com.pilot.server.agent;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;

import com.pilot.core.util.Sha256;
import com.pilot.kit.util.Checks;

import lombok.extern.slf4j.Slf4j;

/**
 * 仓库快照的跨会话磁盘缓存：按工作区存放「指纹 + 快照正文」，指纹未变时跳过重复扫描。
 * 缓存读失败一律按未命中处理，不影响正常注入。
 */
@Slf4j
class RepositoryBriefCache {

    private static final int KEY_LENGTH = 16; // 工作区路径摘要前缀长度

    private final Path dir; // 缓存落盘目录（允许为 null，表示禁用磁盘缓存）

    RepositoryBriefCache(Path dir) {
        this.dir = dir;
    }

    /** 计算工作区绝对路径的短摘要，避免直接把长路径当作文件名。 */
    static String key(Path workspace) {
        Path checked = Checks.isNotNull(workspace, "workspace 不能为空");
        return Sha256.hex(checked.toAbsolutePath().normalize().toString()).substring(0, KEY_LENGTH);
    }

    /** 指纹一致时返回上次的快照正文；文件缺失、损坏或不一致都返回 null。 */
    String cached(String key, String fingerprint) {
        if (dir == null || key == null || fingerprint == null) {
            return null;
        }
        Path file = file(key);
        try {
            String content = Files.readString(file, StandardCharsets.UTF_8);
            // 第一行记录生成摘要时的仓库状态。当前状态不同就不能复用后面的正文。
            int firstLineEnd = content.indexOf('\n');
            if (firstLineEnd < 0 || !content.substring(0, firstLineEnd).equals(fingerprint)) {
                return null;
            }
            String text = content.substring(firstLineEnd + 1).strip();
            return text.isEmpty() ? null : text;
        } catch (IOException e) {
            return null;
        }
    }

    /** 先在同目录把新内容写完整，再替换旧缓存，写失败也别留下临时文件。 */
    void store(String key, String fingerprint, String text) {
        if (dir == null || key == null || fingerprint == null || text == null) {
            return;
        }
        Path file = file(key);
        Path staging = null;
        try {
            Files.createDirectories(dir);
            staging = Files.createTempFile(dir, key, ".tmp");
            Files.writeString(staging, fingerprint + "\n" + text, StandardCharsets.UTF_8);
            Files.move(staging, file, StandardCopyOption.REPLACE_EXISTING);
            staging = null;
        } catch (IOException e) {
            // 缓存写失败不影响本轮注入，下一轮会重新生成
            log.debug("仓库快照缓存写入失败", e);
        } finally {
            deleteQuietly(staging);
        }
    }

    private static void deleteQuietly(Path file) {
        if (file == null) return;
        try {
            Files.deleteIfExists(file);
        } catch (IOException ignored) {
            // 临时文件清理失败不阻断主流程
        }
    }

    private Path file(String key) {
        return dir.resolve(key + ".txt");
    }
}
