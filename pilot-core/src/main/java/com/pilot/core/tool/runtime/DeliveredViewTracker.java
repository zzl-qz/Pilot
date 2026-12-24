package com.pilot.core.tool.runtime;

import com.pilot.core.tool.runtime.ReadGuard.LineRange;
import com.pilot.core.tool.runtime.ReadGuard.ReadCoverage;
import lombok.Getter;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 已交付行视图去重追踪器：按规范化路径与内容指纹维护近期已向模型交付的行区间，
 * 拦截同一未变文件的高重叠重复读取，同时放行大文件顺次分页与编辑前聚焦重读
 */
class DeliveredViewTracker {

    private final ConcurrentMap<Path, DeliveredState> views = new ConcurrentHashMap<>(); // 规范化路径 -> 当前指纹的已交付行视图
    private final AtomicInteger viewEpoch = new AtomicInteger(); // 视图失效纪元，清视图时递增
    private final AtomicLong activitySeq = new AtomicLong(); // 观察与写入活动单调序号
    private final AtomicInteger writeEpoch = new AtomicInteger(); // 写操作纪元，写入后令旧去重窗失效

    @Getter
    private static class DeliveredSlice {
        private final LineRange range; // 单次实际交付的闭区间
        private final long seq; // 交付时的活动序号
        private final int writeEpoch; // 交付时所处的写纪元

        DeliveredSlice(LineRange range, long seq, int writeEpoch) {
            this.range = range;
            this.seq = seq;
            this.writeEpoch = writeEpoch;
        }
    }

    @Getter
    private static class DeliveredState {
        private final String stamp; // 对应的文件内容指纹
        private final int totalLines; // 文件总行数
        private final List<LineRange> ranges; // 当前指纹下累计已交付的合并区间
        private final int tinyReads; // 当前指纹下非重叠小窗微读累计次数
        private final List<DeliveredSlice> recentSlices; // 仍在去重窗口内的近期交付片段

        DeliveredState(String stamp, int totalLines, List<LineRange> ranges, int tinyReads,
                       List<DeliveredSlice> recentSlices) {
            this.stamp = stamp;
            this.totalLines = totalLines;
            this.ranges = ranges;
            this.tinyReads = tinyReads;
            this.recentSlices = recentSlices;
        }
    }

    /**
     * 检查当前读取请求是否已被近期交付行区间覆盖
     */
    ReadCoverage check(Path key, String stamp, int startLine, int lineCount) {
        DeliveredState state = views.get(key);
        if (state == null || !stamp.equals(state.getStamp()) || state.getRanges().isEmpty()
                || state.getTotalLines() < 1) {
            return ReadCoverage.NONE;
        }

        // 将可能为负数的倒数起始行折算为有效闭区间
        int total = state.getTotalLines();
        long requestedStart = startLine < 0 ? (long) total + startLine + 1 : startLine;
        if (requestedStart > total) {
            return new ReadCoverage(0.0, 0, 0, state.getRanges(), state.getTinyReads());
        }
        int resolvedStart = (int) Math.max(1L, requestedStart);
        int resolvedEnd = (int) Math.min(total, (long) resolvedStart + lineCount - 1);
        if (resolvedEnd < resolvedStart) {
            return new ReadCoverage(0.0, 0, 0, state.getRanges(), state.getTinyReads());
        }

        List<LineRange> recent = freshRanges(state);
        if (recent.isEmpty()) {
            return new ReadCoverage(0.0, resolvedStart, resolvedEnd, List.of(), state.getTinyReads());
        }
        double ratio = LineRange.overlapRatio(recent, resolvedStart, resolvedEnd);
        return new ReadCoverage(ratio, resolvedStart, resolvedEnd, recent, state.getTinyReads());
    }

    /**
     * 判断显式起止行号的读取是否为编辑前聚焦重读：被近期交付区间完整包含、长度不超过一半且不等同于上一片段
     */
    boolean isTargetedNarrowSlice(Path key, String stamp, int resolvedStart, int resolvedEnd) {
        // 先核对同指纹且不是原封不动再读一遍刚才那一段
        DeliveredState state = views.get(key);
        if (state == null || !stamp.equals(state.getStamp()) || state.getRecentSlices().isEmpty()) {
            return false;
        }
        LineRange last = state.getRecentSlices().getLast().getRange();
        if (last.start() == resolvedStart && last.end() == resolvedEnd) {
            return false;
        }

        // 只要本次请求落在某段近期已交付窗口内、且长度不超过该窗口一半，就视为编辑前聚焦重读并放行
        int requestedLen = resolvedEnd - resolvedStart + 1;
        for (LineRange range : freshRanges(state)) {
            if (range.start() <= resolvedStart && range.end() >= resolvedEnd) {
                return requestedLen * 2 <= range.length();
            }
        }
        return false;
    }

    /**
     * 分开记两件事，这个版本的文件总共读过哪些行，以及最近几次每次读的是哪一段。
     */
    void record(Path key, String stamp, LineRange added, int totalLines) {
        // 已经读到文件末尾时，最后只剩一两行很正常，不算刻意拆成小段反复读
        boolean tiny = added.length() <= ReadTracker.TINY_READ_LINES && added.end() < totalLines;
        long seq = activitySeq.incrementAndGet();
        int currentWriteEpoch = writeEpoch.get();
        DeliveredSlice nextSlice = new DeliveredSlice(added, seq, currentWriteEpoch);

        views.compute(key, (ignored, current) -> {
            // 文件换过版本，原来的行号可能已经对不上，从这次读取重新算
            if (current == null || !stamp.equals(current.getStamp())) {
                return new DeliveredState(stamp, totalLines, List.of(added), tiny ? 1 : 0, List.of(nextSlice));
            }
            List<LineRange> merged = LineRange.merge(current.getRanges(), added);
            int nextTiny = tiny ? current.getTinyReads() + 1 : current.getTinyReads();

            // 判断是否刚刚读过时，只看上次写入之后的近期片段。合并后的范围仍留给全文检查
            List<DeliveredSlice> recent = new ArrayList<>(current.getRecentSlices().size() + 1);
            for (DeliveredSlice existing : current.getRecentSlices()) {
                if (existing.getWriteEpoch() == currentWriteEpoch
                        && seq - existing.getSeq() < ReadTracker.DEDUP_RECENT_ACTIVITY_WINDOW) {
                    recent.add(existing);
                }
            }
            recent.add(nextSlice);
            return new DeliveredState(stamp, totalLines, merged, nextTiny, List.copyOf(recent));
        });
    }

    List<LineRange> ranges(Path key, String stamp) {
        DeliveredState state = views.get(key);
        if (state == null || !stamp.equals(state.getStamp())) {
            return List.of();
        }
        return state.getRanges();
    }

    // 判断当前指纹下的合并区间是否已经完整覆盖第 1 行到末行
    boolean isFullyDelivered(Path key, String stamp) {
        DeliveredState state = views.get(key);
        if (state == null || !stamp.equals(state.getStamp()) || state.getTotalLines() < 1
                || state.getRanges().size() != 1) {
            return false;
        }
        LineRange only = state.getRanges().getFirst();
        return only.start() == 1 && only.end() >= state.getTotalLines();
    }

    String stampOf(Path key) {
        DeliveredState state = views.get(key);
        return state == null ? null : state.getStamp();
    }

    void remove(Path key) {
        views.remove(key);
    }

    void invalidateAll() {
        views.clear();
        viewEpoch.incrementAndGet();
    }

    void invalidate(Path key) {
        activitySeq.incrementAndGet();
        if (views.remove(key) != null) {
            viewEpoch.incrementAndGet();
        }
    }

    void noteWrite() {
        writeEpoch.incrementAndGet();
        activitySeq.incrementAndGet();
    }

    void noteActivity() {
        activitySeq.incrementAndGet();
    }

    int viewEpoch() {
        return viewEpoch.get();
    }

    // 只合并仍在当前写纪元且未超出近期活动去重窗口的片段，写文件或隔了几步后旧去重自然过期
    private List<LineRange> freshRanges(DeliveredState state) {
        long nowSeq = activitySeq.get();
        int nowWriteEpoch = writeEpoch.get();
        List<LineRange> merged = List.of();
        for (DeliveredSlice slice : state.getRecentSlices()) {
            if (slice.getWriteEpoch() == nowWriteEpoch
                    && nowSeq - slice.getSeq() < ReadTracker.DEDUP_RECENT_ACTIVITY_WINDOW) {
                merged = LineRange.merge(merged, slice.getRange());
            }
        }
        return merged;
    }
}
