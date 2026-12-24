package com.pilot.core.tool.runtime;

import com.pilot.core.util.Sha256;
import lombok.EqualsAndHashCode;
import lombok.Getter;
import lombok.extern.slf4j.Slf4j;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * {@link ReadGuard} 的进程内实现：一次 Agent 运行一份
 * <p>
 * 读过的文件记下修改时间、大小和内容指纹，外部改过就拒绝盲写；
 * 同时委托 {@link DeliveredViewTracker} 维护已交付行区间表，只拦截高重叠重复读取，不误伤大文件顺次分页。
 */
@Slf4j
public class ReadTracker implements ReadGuard {

    /**
     * 同一未变文件请求区间覆盖率达到该阈值即视为重复读取
     */
    public static final double OVERLAP_DEDUP_RATIO = 0.80;
    /**
     * 仅在最近若干次观察活动内且未发生写操作时才对高重叠重读去重，避免长会话中永久阻断重读导致盲改
     */
    public static final int DEDUP_RECENT_ACTIVITY_WINDOW = 3;
    /**
     * 单次读取不超过该行数且未到文件末尾视为小窗微读，用于给出增大 line_count 建议
     */
    public static final int TINY_READ_LINES = 100;
    /**
     * 同一未变文件非重叠小窗微读累计达到该次数时附带软提示
     */
    public static final int TINY_READ_HINT_AT = 2;
    /**
     * 已读区间紧邻边缘的柔化容差行数：文件哈希未漂移且未跨越中间未读空洞时，边缘 ±3 行内免强迫补读 1 行
     */
    public static final int BOUNDARY_TOLERANCE_LINES = 3;

    private final ConcurrentMap<Path, FileStamp> observed = new ConcurrentHashMap<>(); // 完整读取或写入观察到的文件指纹
    private final ConcurrentMap<Path, FileStamp> snippetObserved = new ConcurrentHashMap<>(); // 仅通过搜索片段观察到的文件指纹
    private final ConcurrentMap<Path, List<LineRange>> observedLines = new ConcurrentHashMap<>(); // 独立于去重视图的已读行安全区间
    private final DeliveredViewTracker delivered = new DeliveredViewTracker(); // 已交付行视图与去重窗口追踪器
    private final AtomicInteger revision = new AtomicInteger(); // 工作区观察修订号

    @Getter
    @EqualsAndHashCode
    private static class FileStamp {
        private final long modifiedMillis; // 最近修改时间（毫秒），不存在时为 -1
        private final long sizeBytes; // 文件字节大小，不存在时为 -1
        private final String digest; // 内容 SHA-256 摘要

        FileStamp(long modifiedMillis, long sizeBytes, String digest) {
            this.modifiedMillis = modifiedMillis;
            this.sizeBytes = sizeBytes;
            this.digest = digest;
        }

        String token() {
            return modifiedMillis < 0 ? "" : modifiedMillis + ":" + sizeBytes + ":" + digest;
        }
    }

    @Override
    public void observed(Path file) {
        if (file == null) {
            return;
        }
        Path key = normalize(file);
        remember(key, stamp(key));
    }

    @Override
    public synchronized boolean observedRead(Path file, String expectedStamp, int startLine, int endLine,
                                             int totalLines) {
        if (file == null || expectedStamp == null || expectedStamp.isEmpty()) {
            return false;
        }
        Path key = normalize(file);
        FileStamp next = stamp(key);
        if (!expectedStamp.equals(next.token())) {
            return false;
        }
        remember(key, next);
        recordDeliveredNormalized(key, expectedStamp, startLine, endLine, totalLines);
        return true;
    }

    @Override
    public String checkEdit(Path file, List<LineChange> changes) {
        if (file == null || changes == null || changes.isEmpty()) {
            return "";
        }
        Path key = normalize(file);
        List<LineRange> ranges = observedLines.get(key);
        if (ranges != null) return ReadEditRangeChecker.checkRanges(file, ranges, changes, isUnmodifiedOnDisk(key));
        if (!observed.containsKey(key) && !snippetObserved.containsKey(key)) {
            return ReadEditRangeChecker.formatUnreadFileMessage(file);
        }
        return "";
    }

    @Override
    public void observedEdit(Path file, List<LineChange> changes) {
        if (file == null) {
            return;
        }
        Path key = normalize(file);
        List<LineRange> before = observedLines.get(key);
        observed(file);
        if (before == null) {
            return;
        }
        observedLines.put(key, ReadEditRangeChecker.shiftObserved(before, changes));
    }

    @Override
    public ReadCoverage checkDelivered(Path file, String stamp, int startLine, int lineCount) {
        if (file == null || stamp == null || stamp.isBlank() || lineCount < 1) {
            return ReadCoverage.NONE;
        }
        return delivered.check(normalize(file), stamp, startLine, lineCount);
    }

    /**
     * 判断显式指定起止行号的读取是否为编辑前聚焦重读：
     * 请求区间被某个近期已交付区间完整包含、长度不超过其一半，且与刚交付的上一片段不完全相同
     */
    public boolean isTargetedNarrowSlice(Path file, String stamp, int resolvedStart, int resolvedEnd) {
        if (file == null || stamp == null || stamp.isBlank() || resolvedStart < 1 || resolvedEnd < resolvedStart) {
            return false;
        }
        return delivered.isTargetedNarrowSlice(normalize(file), stamp, resolvedStart, resolvedEnd);
    }

    @Override
    public void recordDelivered(Path file, String stamp, int startLine, int endLine, int totalLines) {
        if (file == null || stamp == null || stamp.isBlank() || startLine < 1 || endLine < startLine
                || totalLines < 1) {
            return;
        }
        recordDeliveredNormalized(normalize(file), stamp, startLine, endLine, totalLines);
    }

    @Override
    public List<LineRange> deliveredRanges(Path file, String stamp) {
        if (file == null || stamp == null || stamp.isBlank()) {
            return List.of();
        }
        return delivered.ranges(normalize(file), stamp);
    }

    @Override
    public boolean isFullyDelivered(Path file, String stamp) {
        if (file == null || stamp == null || stamp.isBlank()) {
            return false;
        }
        return delivered.isFullyDelivered(normalize(file), stamp);
    }

    @Override
    public void invalidateDeliveredViews() {
        delivered.invalidateAll();
    }

    @Override
    public void invalidateDeliveredView(Path file) {
        if (file == null) {
            return;
        }
        delivered.invalidate(normalize(file));
    }

    @Override
    public void noteWrite() {
        delivered.noteWrite();
    }

    @Override
    public int viewEpoch() {
        return delivered.viewEpoch();
    }

    @Override
    public String observationStamp(Path file) {
        if (file == null) {
            return "";
        }
        return stamp(normalize(file)).token();
    }

    @Override
    public int revision() {
        return revision.get();
    }

    @Override
    public boolean isObserved(Path file) {
        return file == null || observed.containsKey(normalize(file));
    }

    @Override
    public String observedDigest(Path file) {
        FileStamp seen = file == null ? null : observed.get(normalize(file));
        return seen == null ? "" : seen.getDigest();
    }

    @Override
    public void observedSnippet(Path file) {
        if (file == null) {
            return;
        }
        delivered.noteActivity();
        Path key = normalize(file);
        if (observed.containsKey(key)) {
            return;
        }
        FileStamp current = stamp(key);
        if (current.getModifiedMillis() >= 0) {
            snippetObserved.put(key, current);
        }
    }

    @Override
    public boolean isObservedForTargetedEdit(Path file) {
        if (file == null) {
            return false;
        }
        Path key = normalize(file);
        return observed.containsKey(key) || snippetObserved.containsKey(key);
    }

    @Override
    public boolean isFresh(Path file) {
        if (file == null) {
            return true;
        }
        Path key = normalize(file);
        FileStamp seen = observed.get(key);
        if (seen == null) {
            seen = snippetObserved.get(key);
        }
        return seen == null || seen.equals(stamp(key));
    }

    // 记录文件最新指纹；若指纹相对上次变了，清空旧去重视图与旧已读行区间并递增修订号
    private void remember(Path key, FileStamp next) {
        snippetObserved.remove(key);
        FileStamp previous = observed.put(key, next);
        if (previous != null && !previous.equals(next)) {
            delivered.remove(key);
            observedLines.remove(key);
        }
        if (previous == null || !previous.equals(next)) {
            revision.incrementAndGet();
        }
    }

    // 同时写入「安全已读区间表」和「近期交付去重视图」，两张表生命周期彼此独立
    private void recordDeliveredNormalized(Path key, String stamp, int startLine, int endLine, int totalLines) {
        if (stamp == null || stamp.isBlank() || startLine < 1 || endLine < startLine || totalLines < 1) {
            return;
        }
        LineRange added = new LineRange(startLine, endLine);
        // 失配重读和上下文压缩可以清除去重视图，但不能授予未读区域编辑权限
        observedLines.compute(key, (ignored, current) -> LineRange.merge(current, added));
        delivered.record(key, stamp, added, totalLines);
    }

    // 核对文件在磁盘上有没有被外部进程改过，决定是否允许边缘 ±3 行柔化容差
    private boolean isUnmodifiedOnDisk(Path key) {
        FileStamp seen = observed.get(key);
        if (seen != null) {
            return seen.equals(stamp(key));
        }
        String deliveredStamp = delivered.stampOf(key);
        if (deliveredStamp != null) {
            return deliveredStamp.equals(stamp(key).token());
        }
        FileStamp snippet = snippetObserved.get(key);
        return snippet == null || snippet.equals(stamp(key));
    }

    // 归一化文件路径（展开已有真实目录的软链），避免 macOS /var 与 /private/var 被当成两个文件
    private static Path normalize(Path file) {
        Path abs = file.toAbsolutePath().normalize();
        try {
            if (!Files.isSymbolicLink(abs) && Files.exists(abs)) return abs.toRealPath();
            return resolveThroughExistingAncestor(abs);
        } catch (IOException error) {
            log.debug("解析真实目录失败，回退规范路径: {}", file, error);
            return abs;
        }
    }

    // 文件尚未落盘或自身是软链时，沿父目录向上找到最近存在的真实目录再拼回后缀
    private static Path resolveThroughExistingAncestor(Path abs) throws IOException {
        // 目标尚未创建或为符号链接时，回溯到最近存在的祖先目录解析真实路径
        Path cursor = abs.getParent();
        Deque<Path> tail = new ArrayDeque<>();
        if (abs.getFileName() != null) tail.addFirst(abs.getFileName());
        while (cursor != null && !Files.exists(cursor)) {
            if (cursor.getFileName() != null) tail.addFirst(cursor.getFileName());
            cursor = cursor.getParent();
        }
        if (cursor == null) return abs;
        Path resolved = cursor.toRealPath();
        for (Path segment : tail) {
            resolved = resolved.resolve(segment);
        }
        return resolved.normalize();
    }

    // 采样文件 mtime、字节大小与内容 SHA-256 组成三元组指纹，读不到时返回无效占位指纹
    private static FileStamp stamp(Path file) {
        try {
            BasicFileAttributes attributes = Files.readAttributes(
                    file, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            return new FileStamp(attributes.lastModifiedTime().toMillis(), attributes.size(), Sha256.hex(file));
        } catch (IOException e) {
            return new FileStamp(-1, -1, "");
        }
    }
}
