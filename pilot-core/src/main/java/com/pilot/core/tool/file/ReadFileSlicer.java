package com.pilot.core.tool.file;

import com.pilot.core.edit.LineFingerprint;
import com.pilot.core.util.Texts;
import lombok.Getter;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.Charset;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * {@link ReadFileTool} 的文本切片、编码回退、单行截断扫描与带行号/行指纹格式化渲染工具
 */
final class ReadFileSlicer {

    private static final int MAX_LINE_CHARS = 2_000; // 单行最大保留字符数
    private static final int MAX_TAIL_BUFFER = 10_000; // 负向起点单趟环形缓存最大行数
    private static final long LARGE_FILE_FAST_COUNT_BYTES = 1024L * 1024; // 大文件走字节流快速计行阈值

    /**
     * 单次文本切片读取及渲染结果
     */
    @Getter
    static class ReadResult {

        private final String text; // 格式化后的输出文本
        private final boolean hasLines; // 是否返回了至少一行正文
        private final int startLine; // 实际返回的起始行号（1-based）
        private final int endLine; // 实际返回的结束行号（1-based）
        private final int totalLines; // 文件总行数
        private final boolean charCapped; // 是否触发了单次字符预算截断

        ReadResult(String text, boolean hasLines, int startLine, int endLine, int totalLines, boolean charCapped) {
            this.text = text;
            this.hasLines = hasLines;
            this.startLine = startLine;
            this.endLine = endLine;
            this.totalLines = totalLines;
            this.charCapped = charCapped;
        }
    }

    @Getter
    private static class Slice {

        private final List<String> lines; // 本窗口采集到的行文本
        private final int total; // 文件总行数
        private final boolean charCapped; // 是否触发字符预算截断

        private Slice(List<String> lines, int total, boolean charCapped) {
            this.lines = lines;
            this.total = total;
            this.charCapped = charCapped;
        }
    }

    @Getter
    private static class LineChunk {

        private final String text; // 单行截断后的文本
        private final boolean truncated; // 该行是否超过单行字符上限

        private LineChunk(String text, boolean truncated) {
            this.text = text;
            this.truncated = truncated;
        }

        private String display() {
            return truncated ? text + "…（此行已截断）" : text;
        }
    }

    /**
     * 有界按行扫描器：每行仅保留前 2000 字符并丢弃超长尾部，兼容 LF/CRLF/CR 换行
     */
    private static class LineScanner {

        private final BufferedReader reader; // 底层字符读取流

        private LineScanner(BufferedReader reader) {
            this.reader = reader;
        }

        /** 逐字符读完一行，超长行只留前 2000 字符以免压缩后的单行 JS/JSON 撑爆内存。 */
        private LineChunk readLine() throws IOException {
            StringBuilder text = new StringBuilder();
            boolean any = false;
            boolean truncated = false;

            // 兼容 LF / CRLF / CR 三种换行，超过单行上限后继续把剩余字符读完丢弃
            while (true) {
                int ch = reader.read();
                if (ch < 0) {
                    return any ? new LineChunk(text.toString(), truncated) : null;
                }
                any = true;
                if (ch == '\n') {
                    return new LineChunk(text.toString(), truncated);
                }
                if (ch == '\r') {
                    consumeOptionalLf();
                    return new LineChunk(text.toString(), truncated);
                }
                if (text.length() < MAX_LINE_CHARS) {
                    text.append((char) ch);
                } else {
                    truncated = true;
                }
            }
        }

        private void consumeOptionalLf() throws IOException {
            reader.mark(1);
            int next = reader.read();
            if (next != '\n' && next >= 0) reader.reset();
        }
    }

    /**
     * 按行数与字符预算累积文本窗口的有界缓冲
     */
    private static class WindowBuffer {

        private final List<String> lines = new ArrayList<>(); // 已采集的行文本
        private final int lineCount; // 目标采集行数上限
        private final int lineOverhead; // 单行格式开销字符数
        private int chars; // 已累计字符数
        private boolean charCapped; // 是否触发字符预算截断

        private WindowBuffer(int lineCount, int lineOverhead) {
            this.lineCount = lineCount;
            this.lineOverhead = lineOverhead;
        }

        private boolean isFull() {
            return lines.size() >= lineCount || charCapped;
        }

        private void tryAppend(int lineNumber, LineChunk chunk) {
            if (isFull()) return;
            String line = lineNumber == 1 ? stripLeadingBom(chunk.display()) : chunk.display();
            int cost = line.length() + lineOverhead;
            if (!lines.isEmpty() && chars + cost > ReadFileTool.MAX_SLICE_CHARS) {
                charCapped = true;
                return;
            }
            lines.add(line);
            chars += cost;
        }
    }

    private ReadFileSlicer() {
    }

    /** 抽样检查文件头部字节，判断是否像二进制文件。 */
    static boolean looksBinary(Path file) throws IOException {
        try (InputStream in = Files.newInputStream(file)) {
            return EditableText.isBinary(in.readNBytes(Texts.BINARY_SAMPLE_BYTES));
        }
    }

    /** 自动探测文件编码并读取指定行区间；主编码解码出错时自动轮询备选编码重试。 */
    static ReadResult readSlice(Path file, int startLine, int lineCount, boolean showAnchors) throws IOException {
        Charset detected = EditableText.detectCharset(file);
        try {
            return readSliceWithCharset(file, detected, startLine, lineCount, showAnchors);
        } catch (CharacterCodingException initialFailure) {
            return readSliceWithFallbacks(file, detected, initialFailure, startLine, lineCount, showAnchors);
        }
    }

    /** 依次尝试备选字符集重新解码切片，全都失败则把最后一次编码异常抛回上层。 */
    private static ReadResult readSliceWithFallbacks(Path file, Charset detected,
                                                     CharacterCodingException initialFailure,
                                                     int startLine, int lineCount, boolean showAnchors)
            throws IOException {
        CharacterCodingException lastFailure = initialFailure;
        for (Charset fallback : EditableText.fallbackCharsets(detected)) {
            try {
                return readSliceWithCharset(file, fallback, startLine, lineCount, showAnchors);
            } catch (CharacterCodingException nextFailure) {
                lastFailure = nextFailure;
            }
        }
        throw lastFailure;
    }

    /** 按确定字符集读取文本切片：负向起点走尾部读取，正向起点扫描目标窗口并拼装渲染结果。 */
    private static ReadResult readSliceWithCharset(Path file, Charset charset, int startLine, int lineCount,
                                                   boolean showAnchors) throws IOException {
        int lineOverhead = showAnchors ? 18 : 12;
        if (startLine < 0) {
            return readTailSlice(file, charset, startLine, lineCount, lineOverhead, showAnchors);
        }

        // 正向扫描并处理空文件、起点越界与正常窗口三种情况
        Slice slice = scanSlice(file, charset, startLine, lineCount, lineOverhead);
        if (slice.getTotal() == 0) {
            return new ReadResult("(空文件，共 0 行)", false, 0, 0, 0, false);
        }
        if (slice.getLines().isEmpty()) {
            return new ReadResult("请求范围从第 " + startLine + " 行开始，但文件共 " + slice.getTotal() + " 行（无内容返回）",
                    false, 0, 0, slice.getTotal(), false);
        }
        int end = startLine + slice.getLines().size() - 1;
        String blockNote = slice.isCharCapped() ? "（已达单次读取字符上限）" : "";
        return new ReadResult(render(startLine, slice.getLines(), slice.getTotal(), blockNote, "", showAnchors),
                true, startLine, end, slice.getTotal(), slice.isCharCapped());
    }

    /** 处理负向起始行（如 -50）：倒数行数不大时单趟环形队列完成，过大则先快数总行数再二次定位。 */
    private static ReadResult readTailSlice(Path file, Charset charset, int startLine, int lineCount,
                                            int lineOverhead, boolean showAnchors) throws IOException {
        // 倒数行数在 10000 以内直接单趟环形缓冲扫完，省去两次读盘
        long tailKeep = -(long) startLine;
        if (tailKeep <= MAX_TAIL_BUFFER) {
            Slice tailSlice = scanTailSlice(file, charset, (int) tailKeep, lineCount, lineOverhead);
            return buildTailReadResult(tailSlice, startLine, showAnchors);
        }

        // 倒数跨度过大时先按字节流快速统计总行数，算出正向起点再精准采集目标窗口
        int total = EditableText.countLinesFast(file, charset);
        if (total == 0) {
            return new ReadResult("(空文件，共 0 行)", false, 0, 0, 0, false);
        }
        long resolved = (long) total + startLine + 1;
        int start = resolved < 1 ? 1 : (int) resolved;
        Slice collected = collect(file, charset, start, lineCount, total, lineOverhead);
        return buildTailReadResult(collected, startLine, showAnchors);
    }

    /** 换算负向起点对应的真实起始行，越界回到第 1 行时补一句友好提示。 */
    private static ReadResult buildTailReadResult(Slice slice, int startLine, boolean showAnchors) {
        if (slice.getTotal() == 0) {
            return new ReadResult("(空文件，共 0 行)", false, 0, 0, 0, false);
        }
        long resolved = (long) slice.getTotal() + startLine + 1;
        boolean clamped = resolved < 1;
        int start = clamped ? 1 : (int) resolved;
        String clampNote = clamped ? "（负向起点超出文件开头，已从第 1 行读起）" : "";
        String blockNote = slice.isCharCapped() ? "（已达单次读取字符上限）" : "";
        int end = slice.getLines().isEmpty() ? 0 : start + slice.getLines().size() - 1;
        return new ReadResult(render(start, slice.getLines(), slice.getTotal(), blockNote, clampNote, showAnchors),
                !slice.getLines().isEmpty(), start, end, slice.getTotal(), slice.isCharCapped());
    }

    /** 用固定容量双端队列单趟扫完文件留住末尾 tailKeep 行，再在字符预算内取出前 lineCount 行。 */
    private static Slice scanTailSlice(Path file, Charset charset, int tailKeep, int lineCount, int lineOverhead)
            throws IOException {
        ArrayDeque<String> ring = new ArrayDeque<>(Math.min(tailKeep, 256));
        int seen;
        try (BufferedReader reader = Files.newBufferedReader(file, charset)) {
            seen = readTailRing(reader, tailKeep, ring);
        }

        // 从环形队列头部依次取行，确保至少返回一行并在达到字符上限时及时截断
        int take = Math.min(lineCount, ring.size());
        List<String> window = new ArrayList<>(take);
        int chars = 0;
        boolean charCapped = false;
        for (String line : ring) {
            if (window.size() >= take) break;
            int cost = line.length() + lineOverhead;
            if (!window.isEmpty() && chars + cost > ReadFileTool.MAX_SLICE_CHARS) {
                charCapped = true;
                break;
            }
            window.add(line);
            chars += cost;
        }
        return new Slice(window, seen, charCapped);
    }

    private static int readTailRing(BufferedReader reader, int tailKeep, ArrayDeque<String> ring) throws IOException {
        LineScanner scanner = new LineScanner(reader);
        int seen = 0;
        for (LineChunk chunk = scanner.readLine(); chunk != null; chunk = scanner.readLine()) {
            seen++;
            String line = seen == 1 ? stripLeadingBom(chunk.display()) : chunk.display();
            if (ring.size() == tailKeep) ring.removeFirst();
            ring.addLast(line);
        }
        return seen;
    }

    /** 正向读取切片；超过 1 MB 的大文件采满窗口后提前停读，改由字节流快速统计剩余总行数。 */
    private static Slice scanSlice(Path file, Charset charset, int startLine, int lineCount, int lineOverhead)
            throws IOException {
        long fileSize = Files.size(file);
        WindowBuffer buffer = new WindowBuffer(lineCount, lineOverhead);
        int seen;
        try (BufferedReader reader = Files.newBufferedReader(file, charset)) {
            seen = scanForwardWindow(reader, startLine, fileSize > LARGE_FILE_FAST_COUNT_BYTES, buffer);
        }
        int total = seen < 0 ? EditableText.countLinesFast(file, charset) : seen;
        return new Slice(buffer.lines, total, buffer.charCapped);
    }

    private static int scanForwardWindow(BufferedReader reader, int startLine, boolean allowFastCount,
                                         WindowBuffer buffer) throws IOException {
        LineScanner scanner = new LineScanner(reader);
        int seen = 0;
        for (LineChunk chunk = scanner.readLine(); chunk != null; chunk = scanner.readLine()) {
            seen++;
            if (seen >= startLine) buffer.tryAppend(seen, chunk);
            if (buffer.isFull() && allowFastCount) return -1;
        }
        return seen;
    }

    private static Slice collect(Path file, Charset charset, int startLine, int lineCount, int total, int lineOverhead)
            throws IOException {
        WindowBuffer buffer = new WindowBuffer(lineCount, lineOverhead);
        try (BufferedReader reader = Files.newBufferedReader(file, charset)) {
            collectWindow(reader, startLine, buffer);
        }
        return new Slice(buffer.lines, total, buffer.charCapped);
    }

    private static void collectWindow(BufferedReader reader, int startLine, WindowBuffer buffer) throws IOException {
        LineScanner scanner = new LineScanner(reader);
        int seen = 0;
        while (!buffer.isFull()) {
            LineChunk chunk = scanner.readLine();
            if (chunk == null) break;
            seen++;
            if (seen < startLine) continue;
            buffer.tryAppend(seen, chunk);
        }
    }

    private static String stripLeadingBom(String line) {
        return line.startsWith("\uFEFF") ? line.substring(1) : line;
    }

    /** 把切出的行格式化成右对齐行号（或 line:hash| 行指纹），末尾附总行数与续读起点提示。 */
    private static String render(int startLine, List<String> lines, int total, String blockNote, String afterTotal,
                                 boolean showAnchors) {
        // 逐行输出带行号或行指纹锚点的源码正文
        int endLine = startLine + lines.size() - 1;
        int width = String.valueOf(endLine).length();
        StringBuilder out = new StringBuilder();
        for (int i = 0; i < lines.size(); i++) {
            if (i > 0) {
                out.append('\n');
            }
            int lineNumber = startLine + i;
            String text = lines.get(i);
            out.append(showAnchors
                    ? LineFingerprint.formatLine(lineNumber, text)
                    : String.format(Locale.ROOT, "%" + width + "d | %s", lineNumber, text));
        }

        // 末尾拼接本次展示区间、截断说明以及下一次续读的 start_line 建议
        out.append("\n… 显示第 ").append(startLine).append(" 到第 ").append(endLine).append(" 行");
        out.append(blockNote);
        out.append("，文件共 ").append(total).append(" 行");
        out.append(afterTotal);
        if (endLine < total) {
            out.append("，后续内容未显示，从第 ").append(endLine + 1).append(" 行继续");
        }
        out.append(" …");
        return out.toString();
    }
}
