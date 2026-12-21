package com.pilot.core.tool.runtime;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import com.pilot.core.util.Sha256;

/**
 * {@link ReadGuard} 的进程内实现：一次 Agent 运行一份。
 *
 * <p>读过的文件记下修改时间、大小和内容指纹，外部改过就拒绝盲写；
 * 同时按规范化路径与内容指纹维护已交付闭区间表，只拦截高重叠重复读取，不误伤大文件顺次分页。
 */
public final class ReadTracker implements ReadGuard {
    private static final org.slf4j.Logger LOGGER = org.slf4j.LoggerFactory.getLogger(ReadTracker.class);

    private record FileStamp(long modifiedMillis, long sizeBytes, String digest) {
        String token() {
            return modifiedMillis < 0 ? "" : modifiedMillis + ":" + sizeBytes + ":" + digest;
        }
    }

    private record DeliveredSlice(LineRange range, long seq, int writeEpoch) {
    }

    private record DeliveredState(String stamp, int totalLines, List<LineRange> ranges, int tinyReads,
        List<DeliveredSlice> recentSlices) {
    }

    /** 同一未变文件请求区间覆盖率达到该阈值即视为重复读取。 */
    public static final double OVERLAP_DEDUP_RATIO = 0.80;
    /** 仅在最近若干次观察活动内且未发生写操作时才对高重叠重读去重，避免长会话中永久阻断重读导致盲改。 */
    public static final int DEDUP_RECENT_ACTIVITY_WINDOW = 3;
    /** 单次读取不超过该行数且未到文件末尾视为小窗微读，用于给出增大 line_count 建议。 */
    public static final int TINY_READ_LINES = 100;
    /** 同一未变文件非重叠小窗微读累计达到该次数时附带软提示。 */
    public static final int TINY_READ_HINT_AT = 2;
    /** 已读区间紧邻边缘的柔化容差行数：文件哈希未漂移且未跨越中间未读空洞时，边缘 ±3 行内免强迫补读 1 行。 */
    public static final int BOUNDARY_TOLERANCE_LINES = 3;
    /** 未读拦截合并相近缺失区间的最大行距，避免多 hunk 补丁逐个报错。 */
    private static final int MISSING_MERGE_GAP_LINES = 150;
    /** 未读拦截建议单次补读的最小行数与前后上下文余量，避免反向诱导 line_count=1 微读。 */
    private static final int MIN_SUGGESTED_READ_LINES = 80;
    private static final int SUGGESTED_CONTEXT_PADDING = 10;

    private final ConcurrentMap<Path, FileStamp> observed = new ConcurrentHashMap<>();
    private final ConcurrentMap<Path, FileStamp> snippetObserved = new ConcurrentHashMap<>();
    // 失配重读和上下文压缩可以清除去重视图，但不能授予未读区域编辑权限。
    private final ConcurrentMap<Path, List<LineRange>> observedLines = new ConcurrentHashMap<>();
    private final ConcurrentMap<Path, DeliveredState> deliveredViews = new ConcurrentHashMap<>();
    private final AtomicInteger revision = new AtomicInteger();
    private final AtomicInteger viewEpoch = new AtomicInteger();
    private final AtomicLong activitySeq = new AtomicLong();
    private final AtomicInteger writeEpoch = new AtomicInteger();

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
        Path key = normalize(file);
        FileStamp next = stamp(key);
        if (expectedStamp.isEmpty() || !expectedStamp.equals(next.token())) {
            return false;
        }
        remember(key, next);
        recordDelivered(key, expectedStamp, startLine, endLine, totalLines);
        return true;
    }

    private void remember(Path key, FileStamp next) {
        snippetObserved.remove(key);
        FileStamp previous = observed.put(key, next);
        if (previous != null && !previous.equals(next)) {
            deliveredViews.remove(key);
            observedLines.remove(key);
        }
        if (previous == null || !previous.equals(next)) {
            revision.incrementAndGet();
        }
    }

    @Override
    public String checkEdit(Path file, List<LineChange> changes) {
        if (file == null || changes == null || changes.isEmpty()) {
            return "";
        }
        Path key = normalize(file);
        List<LineRange> ranges = observedLines.get(key);
        if (ranges == null) {
            if (!observed.containsKey(key) && !snippetObserved.containsKey(key)) {
                return file.getFileName() + " 尚未读取，请先 read_file(start_line=1, line_count=" + MIN_SUGGESTED_READ_LINES
                    + ") 核对，再提交修改。";
            }
            return "";
        }
        boolean allowBoundaryGrace = isUnmodifiedOnDisk(key);
        List<LineRange> missingSpans = collectMissingSpans(ranges, changes, allowBoundaryGrace);
        if (missingSpans.isEmpty()) {
            return "";
        }
        List<LineRange> merged = mergeNearbySpans(missingSpans);
        List<String> reads = new ArrayList<>(merged.size());
        for (LineRange span : merged) {
            int start = span.start();
            int count = Math.max(MIN_SUGGESTED_READ_LINES, span.end() - start + 1 + SUGGESTED_CONTEXT_PADDING);
            reads.add("read_file(start_line=" + start + ", line_count=" + count + ")");
        }
        String hint = reads.size() == 1 ? "请先 " + reads.getFirst() + " 核对，再提交修改。"
            : "涉及 " + reads.size() + " 处未读区间，请并行调用 " + String.join("、", reads) + " 一次核对，再提交修改。";
        return file.getFileName() + " 的替换涉及尚未读取的原文，" + hint;
    }

    private boolean isUnmodifiedOnDisk(Path key) {
        FileStamp seen = observed.get(key);
        if (seen != null) {
            return seen.equals(stamp(key));
        }
        DeliveredState delivered = deliveredViews.get(key);
        if (delivered != null) {
            return delivered.stamp().equals(stamp(key).token());
        }
        FileStamp snippet = snippetObserved.get(key);
        return snippet == null || snippet.equals(stamp(key));
    }

    private static List<LineRange> collectMissingSpans(List<LineRange> observed, List<LineChange> changes,
        boolean allowBoundaryGrace) {
        List<LineRange> missing = new ArrayList<>();
        for (LineChange change : changes) {
            for (LineRange uncovered : collectUncoveredSubSpans(observed, change)) {
                if (!allowBoundaryGrace || !isWithinAdjacentBoundary(observed, change, uncovered)) {
                    missing.add(uncovered);
                }
            }
        }
        missing.sort((a, b) -> Integer.compare(a.start(), b.start()));
        return missing;
    }

    private static List<LineRange> collectUncoveredSubSpans(List<LineRange> observed, LineChange change) {
        List<LineRange> uncovered = new ArrayList<>();
        int cursor = change.start();
        for (LineRange range : observed) {
            if (range.end() < cursor) {
                continue;
            }
            if (range.start() > change.end()) {
                break;
            }
            if (range.start() > cursor) {
                uncovered.add(new LineRange(cursor, range.start() - 1));
            }
            cursor = Math.max(cursor, range.end() + 1);
            if (cursor > change.end()) {
                break;
            }
        }
        if (cursor <= change.end()) {
            uncovered.add(new LineRange(cursor, change.end()));
        }
        return uncovered;
    }

    private static boolean isWithinAdjacentBoundary(List<LineRange> observed, LineChange change, LineRange uncovered) {
        // 严禁跨过两段已读区间之间的未读中段（例如只读 L1 与 L3 却替换 L1..L3）
        if (uncovered.start() > change.start() && uncovered.end() < change.end()) {
            return false;
        }
        for (LineRange range : observed) {
            if (uncovered.start() > range.end() && uncovered.end() <= range.end() + BOUNDARY_TOLERANCE_LINES) {
                return true;
            }
            if (uncovered.end() < range.start() && uncovered.start() >= range.start() - BOUNDARY_TOLERANCE_LINES) {
                return true;
            }
        }
        return false;
    }

    private static List<LineRange> mergeNearbySpans(List<LineRange> spans) {
        List<LineRange> merged = new ArrayList<>();
        for (LineRange span : spans) {
            if (merged.isEmpty()) {
                merged.add(span);
                continue;
            }
            LineRange last = merged.getLast();
            if (span.start() <= last.end() + MISSING_MERGE_GAP_LINES) {
                merged.set(merged.size() - 1, new LineRange(last.start(), Math.max(last.end(), span.end())));
            } else {
                merged.add(span);
            }
        }
        return merged;
    }

    @Override
    public void observedEdit(Path file, List<LineChange> changes) {
        Path key = normalize(file);
        List<LineRange> before = observedLines.get(key);
        observed(file);
        if (before == null) {
            return;
        }
        List<LineRange> shifted = new ArrayList<>();
        for (LineRange range : before) {
            int start = range.start();
            int end = range.end();
            for (LineChange change : changes) {
                if (change.start() > range.end()) {
                    break;
                }
                if (change.end() < range.start()) {
                    start += change.lineDelta();
                }
                end += change.lineDelta();
            }
            if (end >= start) {
                shifted.add(new LineRange(start, end));
            }
        }
        observedLines.put(key, List.copyOf(shifted));
    }

    @Override
    public ReadCoverage checkDelivered(Path file, String stamp, int startLine, int lineCount) {
        if (file == null || stamp == null || stamp.isBlank() || lineCount < 1) {
            return ReadCoverage.NONE;
        }
        DeliveredState state = deliveredViews.get(normalize(file));
        if (state == null || !stamp.equals(state.stamp()) || state.ranges().isEmpty() || state.totalLines() < 1) {
            return ReadCoverage.NONE;
        }
        int total = state.totalLines();
        long requestedStart = startLine < 0 ? (long)total + startLine + 1 : startLine;
        if (requestedStart > total) {
            return new ReadCoverage(0.0, 0, 0, state.ranges(), state.tinyReads());
        }
        int resolvedStart = (int)Math.max(1L, requestedStart);
        int resolvedEnd = (int)Math.min(total, (long)resolvedStart + lineCount - 1);
        if (resolvedEnd < resolvedStart) {
            return new ReadCoverage(0.0, 0, 0, state.ranges(), state.tinyReads());
        }
        List<LineRange> recent = freshRanges(state);
        if (recent.isEmpty()) {
            return new ReadCoverage(0.0, resolvedStart, resolvedEnd, List.of(), state.tinyReads());
        }
        double ratio = LineRange.overlapRatio(recent, resolvedStart, resolvedEnd);
        return new ReadCoverage(ratio, resolvedStart, resolvedEnd, recent, state.tinyReads());
    }

    /**
     * 判断显式指定起止行号的读取是否为「编辑前聚焦重读」：
     * 请求区间被某个近期已交付区间完整包含、长度不超过其一半，且与刚交付的上一片段不完全相同。
     */
    public boolean isTargetedNarrowSlice(Path file, String stamp, int resolvedStart, int resolvedEnd) {
        if (file == null || stamp == null || stamp.isBlank() || resolvedStart < 1 || resolvedEnd < resolvedStart) {
            return false;
        }
        DeliveredState state = deliveredViews.get(normalize(file));
        if (state == null || !stamp.equals(state.stamp()) || state.recentSlices().isEmpty()) {
            return false;
        }
        LineRange last = state.recentSlices().getLast().range();
        if (last.start() == resolvedStart && last.end() == resolvedEnd) {
            return false;
        }
        int requestedLen = resolvedEnd - resolvedStart + 1;
        for (LineRange range : freshRanges(state)) {
            if (range.start() <= resolvedStart && range.end() >= resolvedEnd) {
                return requestedLen * 2 <= range.length();
            }
        }
        return false;
    }

    private List<LineRange> freshRanges(DeliveredState state) {
        long nowSeq = activitySeq.get();
        int nowWriteEpoch = writeEpoch.get();
        List<LineRange> merged = List.of();
        for (DeliveredSlice slice : state.recentSlices()) {
            if (slice.writeEpoch() == nowWriteEpoch && nowSeq - slice.seq() < DEDUP_RECENT_ACTIVITY_WINDOW) {
                merged = LineRange.merge(merged, slice.range());
            }
        }
        return merged;
    }

    @Override
    public void recordDelivered(Path file, String stamp, int startLine, int endLine, int totalLines) {
        if (file == null || stamp == null || stamp.isBlank() || startLine < 1 || endLine < startLine
            || totalLines < 1) {
            return;
        }
        LineRange added = new LineRange(startLine, endLine);
        boolean tiny = added.length() <= TINY_READ_LINES && endLine < totalLines;
        long seq = activitySeq.incrementAndGet();
        int currentWriteEpoch = writeEpoch.get();
        DeliveredSlice nextSlice = new DeliveredSlice(added, seq, currentWriteEpoch);
        Path key = normalize(file);
        observedLines.compute(key, (ignored, current) -> LineRange.merge(current, added));
        deliveredViews.compute(key, (ignored, current) -> {
            if (current == null || !stamp.equals(current.stamp())) {
                return new DeliveredState(stamp, totalLines, List.of(added), tiny ? 1 : 0, List.of(nextSlice));
            }
            List<LineRange> merged = LineRange.merge(current.ranges(), added);
            int nextTiny = tiny ? current.tinyReads() + 1 : current.tinyReads();
            List<DeliveredSlice> recent = new ArrayList<>(current.recentSlices().size() + 1);
            for (DeliveredSlice existing : current.recentSlices()) {
                if (existing.writeEpoch() == currentWriteEpoch && seq - existing.seq() < DEDUP_RECENT_ACTIVITY_WINDOW) {
                    recent.add(existing);
                }
            }
            recent.add(nextSlice);
            return new DeliveredState(stamp, totalLines, merged, nextTiny, List.copyOf(recent));
        });
    }

    @Override
    public List<LineRange> deliveredRanges(Path file, String stamp) {
        if (file == null || stamp == null || stamp.isBlank()) {
            return List.of();
        }
        DeliveredState state = deliveredViews.get(normalize(file));
        if (state == null || !stamp.equals(state.stamp())) {
            return List.of();
        }
        return state.ranges();
    }

    @Override
    public boolean isFullyDelivered(Path file, String stamp) {
        if (file == null || stamp == null || stamp.isBlank()) {
            return false;
        }
        DeliveredState state = deliveredViews.get(normalize(file));
        if (state == null || !stamp.equals(state.stamp()) || state.totalLines() < 1 || state.ranges().size() != 1) {
            return false;
        }
        LineRange only = state.ranges().getFirst();
        return only.start() == 1 && only.end() >= state.totalLines();
    }

    @Override
    public void invalidateDeliveredViews() {
        deliveredViews.clear();
        viewEpoch.incrementAndGet();
    }

    @Override
    public void invalidateDeliveredView(Path file) {
        if (file == null) {
            return;
        }
        activitySeq.incrementAndGet();
        if (deliveredViews.remove(normalize(file)) != null) {
            viewEpoch.incrementAndGet();
        }
    }

    @Override
    public void noteWrite() {
        writeEpoch.incrementAndGet();
        activitySeq.incrementAndGet();
    }

    @Override
    public int viewEpoch() {
        return viewEpoch.get();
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
        return seen == null ? "" : seen.digest();
    }

    @Override
    public void observedSnippet(Path file) {
        if (file == null) {
            return;
        }
        activitySeq.incrementAndGet();
        Path key = normalize(file);
        if (observed.containsKey(key)) {
            return;
        }
        FileStamp current = stamp(key);
        if (current.modifiedMillis() >= 0) {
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

    private static Path normalize(Path file) {
        Path abs = file.toAbsolutePath().normalize();
        try {
            if (!Files.isSymbolicLink(abs) && Files.exists(abs)) {
                return abs.toRealPath();
            }
            Path cursor = abs.getParent();
            java.util.ArrayDeque<Path> tail = new java.util.ArrayDeque<>();
            if (abs.getFileName() != null) {
                tail.addFirst(abs.getFileName());
            }
            while (cursor != null && !Files.exists(cursor)) {
                if (cursor.getFileName() != null) {
                    tail.addFirst(cursor.getFileName());
                }
                cursor = cursor.getParent();
            }
            if (cursor != null) {
                Path resolved = cursor.toRealPath();
                for (Path segment : tail) {
                    resolved = resolved.resolve(segment);
                }
                return resolved.normalize();
            }
        } catch (IOException error) {
            LOGGER.debug("解析真实目录失败，回退规范路径: {}", file, error);
        }
        return abs;
    }

    private static FileStamp stamp(Path file) {
        try {
            BasicFileAttributes attributes =
                Files.readAttributes(file, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            return new FileStamp(attributes.lastModifiedTime().toMillis(), attributes.size(), Sha256.hex(file));
        } catch (IOException e) {
            return new FileStamp(-1, -1, "");
        }
    }
}
