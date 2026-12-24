package com.pilot.core.tool.runtime;

import com.pilot.kit.util.Checks;
import com.pilot.kit.util.Copies;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * 「先读后改」与行区间视图的运行级记录：read_file 成功后登记路径与已交付行区间，
 * edit_file 执行前校验——本运行未读过或被外部改过的文件直接拒绝并返回补救指引
 * <p>
 * 本运行刚创建或编辑过的文件视为已读，连续编辑不会被误伤；
 * 当上下文压缩或裁剪丢弃旧读取结果时，{@link #invalidateDeliveredViews()} 仅清视图、不破坏编辑安全记录。
 */
public interface ReadGuard {

    /**
     * 1-based 闭区间 [start, end]
     */
    record LineRange(int start, int end) {

        public LineRange {
            Checks.isTrue(start >= 1 && end >= start, "无效行区间：" + start + ".." + end);
        }

        public int length() {
            return end - start + 1;
        }

        public String format() {
            return start == end ? Integer.toString(start) : start + "-" + end;
        }

        public static String formatAll(List<LineRange> ranges) {
            if (ranges == null || ranges.isEmpty()) {
                return "";
            }
            return ranges.stream().map(LineRange::format).collect(Collectors.joining(", "));
        }

        /**
         * 将新区间合并进按起点升序排列、互不重叠的区间列表，自动合并重叠或相邻闭区间
         */
        public static List<LineRange> merge(List<LineRange> existing, LineRange added) {
            if (added == null) {
                return Copies.list(existing);
            }
            if (existing == null || existing.isEmpty()) {
                return List.of(added);
            }

            // 一次线性扫描：完全在左侧的直接保留，完全在右侧的先刷出待合并区间，重叠或紧挨的扩大边界合并
            List<LineRange> result = new ArrayList<>(existing.size() + 1);
            int start = added.start();
            int end = added.end();
            boolean inserted = false;
            for (LineRange range : existing) {
                if (range.end() + 1 < start) {
                    result.add(range);
                    continue;
                }
                if (end + 1 < range.start()) {
                    inserted = flushPendingRange(result, start, end, inserted);
                    result.add(range);
                    continue;
                }
                start = Math.min(start, range.start());
                end = Math.max(end, range.end());
            }
            if (!inserted) result.add(new LineRange(start, end));
            return List.copyOf(result);
        }

        // 把待插入区间一次性刷进结果表
        private static boolean flushPendingRange(List<LineRange> result, int start, int end, boolean inserted) {
            if (!inserted) result.add(new LineRange(start, end));
            return true;
        }

        /**
         * 计算升序不重叠区间列表对闭区间 [start, end] 的覆盖行数
         */
        public static int coveredLines(List<LineRange> ranges, int start, int end) {
            if (ranges == null || ranges.isEmpty() || end < start) {
                return 0;
            }

            // 累加每个区间与 [start, end] 的交集长度，越过右边界立刻提前结束
            int total = 0;
            for (LineRange range : ranges) {
                if (range.end() < start) {
                    continue;
                }
                if (range.start() > end) {
                    break;
                }
                int lo = Math.max(start, range.start());
                int hi = Math.min(end, range.end());
                if (hi >= lo) {
                    total += hi - lo + 1;
                }
            }
            return total;
        }

        /**
         * 计算升序不重叠区间列表对闭区间 [start, end] 的覆盖比例（0.0–1.0）
         */
        public static double overlapRatio(List<LineRange> ranges, int start, int end) {
            if (end < start) {
                return 0.0;
            }
            return coveredLines(ranges, start, end) / (double) (end - start + 1);
        }
    }

    /**
     * 某次读取请求在当前文件指纹下的已交付覆盖情况
     */
    record ReadCoverage(
            double overlapRatio,
            int resolvedStart,
            int resolvedEnd,
            List<LineRange> delivered,
            int tinyReadCount) {
        public static final ReadCoverage NONE = new ReadCoverage(0.0, 0, 0, List.of(), 0);

        public ReadCoverage {
            delivered = Copies.list(delivered);
        }
    }

    /**
     * 精确替换的原文件行号范围及替换带来的行数变化量
     */
    record LineChange(int start, int end, int lineDelta) {
    }

    /**
     * 非文本二进制产物或运行态临时/锁/PID 文件后缀集合：删除前无需强制 read_file
     */
    Set<String> DELETE_WITHOUT_READ_EXTENSIONS = Set.of(
            ".pid", ".lock", ".lck", ".tmp", ".temp", ".bak", ".swp", ".swo", ".orig", ".log", ".sock", ".cache",
            ".png", ".jpg", ".jpeg", ".gif", ".webp", ".bmp", ".ico", ".icns", ".tif", ".tiff", ".pdf",
            ".zip", ".tar", ".gz", ".tgz", ".bz2", ".xz", ".7z", ".rar", ".jar", ".war", ".class", ".wasm",
            ".o", ".obj", ".a", ".so", ".dylib", ".dll", ".exe", ".bin", ".dat",
            ".db", ".sqlite", ".sqlite3", ".wal", ".shm",
            ".mp3", ".mp4", ".wav", ".webm", ".mov", ".avi",
            ".ttf", ".otf", ".woff", ".woff2");

    /**
     * 记录一个已被本运行观察过（读取 / 创建 / 编辑）的文件
     */
    void observed(Path file);

    /**
     * 仅在读取前后的文件版本相同时，登记本次实际交付的范围
     */
    default boolean observedRead(Path file, String expectedStamp, int startLine, int endLine, int totalLines) {
        if (!expectedStamp.equals(observationStamp(file))) {
            return false;
        }
        observed(file);
        recordDelivered(file, expectedStamp, startLine, endLine, totalLines);
        return true;
    }

    /**
     * 已知只读了部分行时，仅允许替换这些行；返回空字符串表示通过
     */
    default String checkEdit(Path file, List<LineChange> changes) {
        return "";
    }

    /**
     * 精确编辑后，未读区域仍然未读，后续行号随替换结果移动
     */
    default void observedEdit(Path file, List<LineChange> changes) {
        observed(file);
    }

    /**
     * 该文件是否已在本运行观察过（用于 write_file / delete_file 等整文件操作）
     */
    boolean isObserved(Path file);

    /**
     * 记录一次来自 search_text / code_symbol 的内容片段观察，不授予整文件盲覆盖权限，但允许唯一锚点局部修改
     */
    default void observedSnippet(Path file) {
    }

    /**
     * 该文件是否已通过完整读取或内容片段搜索被观察过（供带唯一上下文锚点的 apply_patch / edit_file 校验）
     */
    default boolean isObservedForTargetedEdit(Path file) {
        return isObserved(file);
    }

    /**
     * 上次实际观察时保存的内容摘要（仅查询已有记录，不重新读盘）
     */
    default String observedDigest(Path file) {
        return "";
    }

    /**
     * 文件此刻的内容指纹，读不到文件时返回空字符串；与上次指纹相同即可复用已交付区间
     */
    default String observationStamp(Path file) {
        return "";
    }

    /**
     * 工作区观察修订号：读过新文件或写入后递增，供命令缓存判定是否失效
     */
    default int revision() {
        return 0;
    }

    /**
     * 检查同一未变文件的读取请求是否已被已交付行区间高比例覆盖（startLine 支持负数从末尾倒数）
     */
    default ReadCoverage checkDelivered(Path file, String stamp, int startLine, int lineCount) {
        return ReadCoverage.NONE;
    }

    /**
     * 登记本次实际向模型交付的行区间，自动合并重叠或相邻闭区间
     */
    default void recordDelivered(Path file, String stamp, int startLine, int endLine, int totalLines) {
    }

    /**
     * 当前指纹下已交付的合并行区间；指纹不匹配或已失效时返回空列表
     */
    default List<LineRange> deliveredRanges(Path file, String stamp) {
        return List.of();
    }

    /**
     * 当前指纹下该文件的全部行（1..totalLines）是否均已交付且未因压缩失效
     */
    default boolean isFullyDelivered(Path file, String stamp) {
        return false;
    }

    /**
     * 上下文裁剪或摘要压缩后清空已交付读取视图，保留 {@link #isObserved} 与 {@link #isFresh}
     */
    default void invalidateDeliveredViews() {
    }

    /**
     * 清空单个文件的已交付读取视图，保留 {@link #isObserved} 与 {@link #isFresh}
     */
    default void invalidateDeliveredView(Path file) {
    }

    /**
     * 视图失效纪元：每次 {@link #invalidateDeliveredViews()} 或有效单文件清理时递增
     */
    default int viewEpoch() {
        return 0;
    }

    /**
     * 已经写出新内容时的通知钩子
     */
    default void noteWrite() {
    }

    /**
     * 观察之后文件有没有被外部进程改过；默认视为未变
     */
    default boolean isFresh(Path file) {
        return true;
    }

    /**
     * 非文本或运行态临时产物允许直接删除，避免强制对二进制或临时文件执行无意义的 read_file
     */
    static boolean isExemptFromReadBeforeDelete(Path file) {
        if (file == null || file.getFileName() == null) {
            return false;
        }
        String name = file.getFileName().toString().toLowerCase(Locale.ROOT);
        if (".ds_store".equals(name) || "thumbs.db".equals(name)) {
            return true;
        }
        int dot = name.lastIndexOf('.');
        if (dot >= 0 && DELETE_WITHOUT_READ_EXTENSIONS.contains(name.substring(dot))) {
            return true;
        }
        if (!Files.isRegularFile(file)) {
            return false;
        }
        // 抽样探测前 1KB 是否包含 NUL 字节以识别未列举扩展名的二进制文件
        try (InputStream in = Files.newInputStream(file)) {
            byte[] buf = new byte[1024];
            return containsNulByte(buf, in.read(buf));
        } catch (IOException ignored) {
            return false;
        }
    }

    // 检查采样字节前段是否存在 0x00（NUL 字节是常见二进制文件特征）
    private static boolean containsNulByte(byte[] buf, int length) {
        for (int i = 0; i < length; i++) {
            if (buf[i] == 0) return true;
        }
        return false;
    }

    /**
     * 全放行实现：用于测试与未装配场景的默认值
     */
    static ReadGuard allowAll() {
        return new ReadGuard() {
            @Override
            public void observed(Path file) {
            }

            @Override
            public boolean isObserved(Path file) {
                return true;
            }
        };
    }
}
