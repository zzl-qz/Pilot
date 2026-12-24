package com.pilot.core.tool.command;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.Reader;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.Charset;
import java.nio.charset.CharsetDecoder;
import java.nio.charset.CoderResult;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.function.BiConsumer;

import com.pilot.core.util.SecretScrubber;
import com.pilot.kit.util.Checks;

import lombok.extern.slf4j.Slf4j;

/**
 * 受管命令日志读写器：负责增量读取子进程输出、UTF-8/GBK 自适应解码、流式密钥脱敏、滚动/上限写入与按码点分页读取
 */
@Slf4j
class CommandTaskLogStore {

    private static final Charset GBK = Charset.forName("GBK"); // Windows 中文控制台回退编码
    private static final String REDACTED = "[REDACTED]"; // 敏感环境变量替换标记
    private static final int READ_BUFFER_BYTES = 4096; // 管道增量读取缓冲大小
    private static final int MAX_READ_LIMIT = 65_536; // 单次分页读取最大码点数
    private static final int ROLLING_COMPACT_CAP = 256 * 1024; // 滚动尾部缓冲区压缩阈值
    private static final long ROLLING_FLUSH_INTERVAL_NANOS = TimeUnit.MILLISECONDS.toNanos(200); // 滚动日志落盘节流周期

    private final CommandTaskStore store; // 路径解析与任务存储
    private final long outputLimit; // 单日志磁盘字节上限
    private final boolean rollingLogs; // 是否启用滚动保留模式

    CommandTaskLogStore(CommandTaskStore store, long outputLimit, boolean rollingLogs) {
        this.store = Checks.isNotNull(store, "任务仓储不能为空");
        this.outputLimit = outputLimit;
        this.rollingLogs = rollingLogs;
    }

    // 按码点偏移分页读取任务日志，单次长度上限卡在 64K 码点
    CommandTaskManager.LogChunk readLogs(CommandTaskEntry entry, String taskId, long offset, int limit) {
        if (entry == null) {
            return null;
        }
        Checks.isTrue(offset >= 0 && limit >= 1, "日志 offset 必须非负，limit 必须大于零");
        int boundedLimit = Math.min(limit, MAX_READ_LIMIT);
        synchronized (entry.getLogLock()) {
            return readLogsLocked(entry, taskId, offset, boundedLimit);
        }
    }

    // 读取任务日志末尾最新 limit 个码点（给失败诊断和完成事件附尾日志用）
    CommandTaskManager.LogChunk readTail(CommandTaskEntry entry, String taskId, int limit) {
        if (entry == null) {
            return null;
        }
        int boundedLimit = Math.min(Math.max(1, limit), MAX_READ_LIMIT);
        synchronized (entry.getLogLock()) {
            long offset = Math.max(0L, entry.getLogPoints() - boundedLimit);
            return readLogsLocked(entry, taskId, offset, boundedLimit);
        }
    }

    /** 增量消费进程输出流：读到即脱敏落盘，不等换行也不等退出；非法 UTF-8 出现后自动切 GBK 解码 */
    void drainProcessOutput(CommandTaskEntry entry, BiConsumer<CommandTaskStatus, String> stopRequester) {
        StreamingRedactor redactor = new StreamingRedactor(entry.getSecrets());
        OutputDecoder decoder = new OutputDecoder();
        try (InputStream in = entry.getProcess().getInputStream()) { // 先持续抽干管道，EOF 后再把解码器/脱敏器缓冲刷净
            drainInputStream(in, entry, redactor, decoder, stopRequester);
            flushTailOutput(entry, redactor, decoder, stopRequester);
        } catch (IOException e) {
            if (entry.getStopStatus() == null) stopRequester.accept(CommandTaskStatus.FAILED, "读取命令输出失败");
        } catch (RuntimeException e) {
            log.warn("读取命令输出异常：{}", e.toString());
            if (entry.getStopStatus() == null) {
                stopRequester.accept(CommandTaskStatus.FAILED, "读取命令输出异常：" + e);
            }
        }
    }

    // 循环读管道字节并实时解码脱敏；非滚动模式下一旦超过输出上限就立刻叫停进程树
    private void drainInputStream(InputStream in, CommandTaskEntry entry, StreamingRedactor redactor,
        OutputDecoder decoder, BiConsumer<CommandTaskStatus, String> stopRequester) throws IOException {
        long inputChars = 0L;
        byte[] buffer = new byte[READ_BUFFER_BYTES];
        int count;
        while ((count = in.read(buffer)) >= 0) { // 每读到一批字节立刻解码脱敏写入，不等攒满换行
            String decoded = decoder.decode(buffer, count, false);
            if (rollingLogs) {
                append(entry, SecretScrubber.scrub(redactor.accept(decoded, false)), stopRequester);
                continue;
            }
            int accepted = (int) Math.min(decoded.length(), outputLimit - inputChars); // 非滚动模式硬卡上限，超了马上停进程
            inputChars += accepted;
            String chunk = decoded.substring(0, Math.max(0, accepted));
            append(entry, SecretScrubber.scrub(redactor.accept(chunk, false)), stopRequester);
            if (accepted < decoded.length()) {
                stopRequester.accept(CommandTaskStatus.OUTPUT_LIMIT,
                    "命令输出达到上限 " + outputLimit + " 字节，已终止进程树");
                break;
            }
        }
    }

    // 管道关闭后刷出残留在解码器和流式脱敏器里的最后几字节，滚动模式顺手强制落盘
    private void flushTailOutput(CommandTaskEntry entry, StreamingRedactor redactor, OutputDecoder decoder,
        BiConsumer<CommandTaskStatus, String> stopRequester) throws IOException {
        if (entry.getStopStatus() == CommandTaskStatus.OUTPUT_LIMIT) return;
        append(entry, SecretScrubber.scrub(redactor.accept(decoder.decode(new byte[0], 0, true), false)),
            stopRequester);
        // 上限截断可能恰好把凭据劈成两半，仅在未触发 OUTPUT_LIMIT 时刷新挂起尾缀
        append(entry, SecretScrubber.scrub(redactor.accept("", true)), stopRequester);
        if (rollingLogs) flushRolledLog(entry, true);
    }

    static String redact(String text, List<String> secrets) {
        return SecretScrubber.scrub(new StreamingRedactor(secrets).accept(text, true));
    }

    // 读取单个完整 Unicode 码点（遇到代理对自动合并，落单半代理替换为 U+FFFD 避免乱码切坏字符）
    static int readCodePoint(Reader reader) throws IOException {
        int first = reader.read();
        if (first < 0 || !Character.isHighSurrogate((char) first)) {
            return first;
        }
        int second = reader.read();
        return second >= 0 && Character.isLowSurrogate((char) second)
            ? Character.toCodePoint((char) first, (char) second)
            : 0xfffd;
    }

    // 锁内按码点切一段日志，并结合任务存活态算出 eof 和 truncated 标志
    private CommandTaskManager.LogChunk readLogsLocked(CommandTaskEntry entry, String taskId, long offset, int limit) {
        long actual;
        StringBuilder text = new StringBuilder();
        try {
            actual = readLogSlice(store.logFile(entry.getTask()), offset, limit, text);
        } catch (IOException e) {
            throw new UncheckedIOException("读取命令日志失败", e);
        }
        long next = actual + text.codePointCount(0, text.length());
        boolean eof = !CommandTaskStatus.active(entry.getTask().status()) && next >= entry.getLogPoints();
        boolean truncated = entry.isLogRolled() || CommandTaskStatus.OUTPUT_LIMIT.is(entry.getTask().status());
        return new CommandTaskManager.LogChunk(taskId, actual, next, text.toString(), eof, truncated);
    }

    private static long readLogSlice(Path logPath, long offset, int limit, StringBuilder text) throws IOException {
        if (!Files.exists(logPath)) return 0L;
        try (Reader reader = Files.newBufferedReader(logPath, StandardCharsets.UTF_8)) {
            return readCodePoints(reader, offset, limit, text);
        }
    }

    // 先跳过前 offset 个码点，再顺读最多 limit 个码点进缓冲
    private static long readCodePoints(Reader reader, long offset, int limit, StringBuilder text) throws IOException {
        long actual = 0L;
        while (actual < offset && readCodePoint(reader) >= 0) {
            actual++;
        }
        for (int count = 0; count < limit; count++) {
            int point = readCodePoint(reader);
            if (point < 0) break;
            text.appendCodePoint(point);
        }
        return actual;
    }

    // 把脱敏后的输出追加到日志文件：滚动模式走头尾保留，非滚动模式按完整 UTF-8 码点截断并触发超限停机
    private void append(CommandTaskEntry entry, String output, BiConsumer<CommandTaskStatus, String> stopRequester)
        throws IOException {
        if (output.isEmpty()) {
            return;
        }
        synchronized (entry.getLogLock()) {
            if (rollingLogs) {
                appendRollingLocked(entry, output);
                return;
            }
            // 按码点逐个累加 UTF-8 字节数，确保截断处不会劈坏多字节中文或 emoji
            long available = outputLimit - entry.getLogBytes();
            int end = 0;
            long bytes = 0L;
            while (end < output.length()) {
                int point = output.codePointAt(end);
                int size = utf8Size(point);
                if (bytes + size > available) {
                    break;
                }
                bytes += size;
                end += Character.charCount(point);
            }
            // 把放得下的前缀落盘；如果有剩余没放下，说明爆上限了，立刻请求停止进程
            String kept = output.substring(0, end);
            if (!kept.isEmpty()) {
                Files.writeString(store.logFile(entry.getTask()), kept, StandardCharsets.UTF_8,
                    StandardOpenOption.CREATE, StandardOpenOption.APPEND);
                entry.addLogUsage(bytes, kept.codePointCount(0, kept.length()), System.nanoTime());
            }
            if (end < output.length()) {
                stopRequester.accept(CommandTaskStatus.OUTPUT_LIMIT,
                    "命令输出达到上限 " + outputLimit + " 字节，已终止进程树");
            }
        }
    }

    /** 滚动日志模式：超上限时不杀进程，按 1/3 开头 + 截断标记 + 2/3 最新尾部保留，磁盘占用不超过 outputLimit */
    private void appendRollingLocked(CommandTaskEntry entry, String output) throws IOException {
        long outputBytes = utf8Bytes(output); // 未超上限前直接顺序追加，零重写成本
        if (!entry.isLogRolled() && entry.getLogBytes() + outputBytes <= outputLimit) {
            Files.writeString(store.logFile(entry.getTask()), output, StandardCharsets.UTF_8,
                StandardOpenOption.CREATE, StandardOpenOption.APPEND);
            entry.addLogUsage(outputBytes, output.codePointCount(0, output.length()), System.nanoTime());
            return;
        }
        if (!entry.isLogRolled()) { // 首次触顶时切入滚动状态：锁住前 1/3 开头，剩余预算全留给动态滑动尾部
            entry.setLogRolled(true);
            Path logPath = store.logFile(entry.getTask());
            String existing = Files.exists(logPath) ? Files.readString(logPath, StandardCharsets.UTF_8) : "";
            String combinedInitial = existing + output;
            String marker = "\n…（日志超过 " + outputLimit + " 字节上限，已滚动保留开头与最新尾部，命令继续运行）…\n";
            long usable = Math.max(0L, outputLimit - utf8Bytes(marker));
            long headBudget = Math.max(0L, usable / 3);
            long tailBudget = Math.max(0L, usable - headBudget);
            entry.setRolledMarker(marker);
            entry.setRolledHead(headPrefixByBytes(combinedInitial, headBudget));
            entry.setRolledTailBudget(tailBudget);
            entry.setRolledTail(new StringBuilder());
            appendBoundedTail(entry, combinedInitial, entry.getLogBytes() + outputBytes);
            entry.setLastOutputNanos(System.nanoTime());
            flushRolledLogLocked(entry, false);
            return;
        }
        // 已在滚动状态：只推进内存尾部窗口，并按 200ms 节流覆盖写回磁盘
        appendBoundedTail(entry, output, outputBytes);
        entry.setLastOutputNanos(System.nanoTime());
        flushRolledLogLocked(entry, false);
    }

    private void flushRolledLog(CommandTaskEntry entry, boolean force) throws IOException {
        synchronized (entry.getLogLock()) {
            flushRolledLogLocked(entry, force);
        }
    }

    // 把滚动内存窗口（开头 + 截断说明 + 最新尾部）按节流周期覆写回日志文件并更新字节/码点计数
    private void flushRolledLogLocked(CommandTaskEntry entry, boolean force) throws IOException {
        if (!entry.isLogRolled()) {
            return;
        }
        long now = System.nanoTime(); // 非强制刷盘时按 200ms 节流，防止高频日志把磁盘 IO 打满
        if (!force && now - entry.getLastRolledFlushNanos() < ROLLING_FLUSH_INTERVAL_NANOS) {
            return;
        }
        entry.setLastRolledFlushNanos(now); // 拼接头尾并做最终字节上限兜底，然后覆盖落盘
        String combined = entry.getRolledHead() + entry.getRolledMarker()
            + entry.getRolledTail().substring(entry.getRolledTailStart());
        byte[] encoded = combined.getBytes(StandardCharsets.UTF_8);
        if (encoded.length > outputLimit) {
            combined = headPrefixByBytes(combined, outputLimit);
            encoded = combined.getBytes(StandardCharsets.UTF_8);
        }
        Files.write(store.logFile(entry.getTask()), encoded, StandardOpenOption.CREATE,
            StandardOpenOption.TRUNCATE_EXISTING);
        entry.setLogBytes(encoded.length);
        entry.setLogPoints(combined.codePointCount(0, combined.length()));
    }

    private static int utf8Size(int codePoint) {
        return codePoint <= 0x7f ? 1 : codePoint <= 0x7ff ? 2 : codePoint <= 0xffff ? 3 : 4;
    }

    // 累加字符串的 UTF-8 精确字节数（避免每次分配 byte[]）
    private static long utf8Bytes(String text) {
        long bytes = 0L;
        for (int i = 0; i < text.length();) {
            int cp = text.codePointAt(i);
            bytes += utf8Size(cp);
            i += Character.charCount(cp);
        }
        return bytes;
    }

    // 按 UTF-8 字节预算切取前缀，保证不在多字节字符中间截断
    private static String headPrefixByBytes(String text, long maxBytes) {
        if (maxBytes <= 0 || text.isEmpty()) {
            return "";
        }
        int end = 0; // 按码点累加字节数，超预算立刻停
        long bytes = 0L;
        while (end < text.length()) {
            int cp = text.codePointAt(end);
            int size = utf8Size(cp);
            if (bytes + size > maxBytes) {
                break;
            }
            bytes += size;
            end += Character.charCount(cp);
        }
        return text.substring(0, end);
    }

    /** 按新增和移出码点增量维护尾部 UTF-8 字节数，仅移动起点延迟压缩，避免每批输出整段重扫 */
    private static void appendBoundedTail(CommandTaskEntry entry, String chunk, long chunkBytes) {
        if (entry.getRolledTailBudget() <= 0 || chunk.isEmpty()) {
            return;
        }
        StringBuilder tail = entry.getRolledTail(); // 追加新内容后，从逻辑起点往后滑，把超预算的最老字符丢掉
        tail.append(chunk);
        entry.addRolledTailBytes(chunkBytes);
        while (entry.getRolledTailBytes() > entry.getRolledTailBudget() && entry.getRolledTailStart() < tail.length()) {
            int cp = tail.codePointAt(entry.getRolledTailStart());
            entry.advanceRolledTailStart(Character.charCount(cp), utf8Size(cp));
        }
        if (entry.getRolledTailStart() >= Math.min(ROLLING_COMPACT_CAP, entry.getRolledTailBudget())) { // 废弃前缀攒够了再一次性物理删掉
            tail.delete(0, entry.getRolledTailStart());
            entry.setRolledTailStart(0);
        }
    }

    /** 自适应字节流解码器：默认严格 UTF-8，遇到非法字节立刻切 GBK（兼容 Windows 中文输出），跨批半个字符暂存 carry */
    private static class OutputDecoder {
        private final ByteArrayOutputStream carry = new ByteArrayOutputStream();
        private final CharsetDecoder utf8 = StandardCharsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT);
        private final CharsetDecoder gbk = GBK.newDecoder().onMalformedInput(CodingErrorAction.REPLACE)
            .onUnmappableCharacter(CodingErrorAction.REPLACE);
        private boolean gbkMode;

        // 合并上次残留半字符与本批字节：先试严格 UTF-8，报错则永久切到 GBK 重解本批
        String decode(byte[] chunk, int length, boolean endOfInput) {
            carry.write(chunk, 0, length); // 拼上跨批残留字节，清空 carry 准备本次解码
            byte[] bytes = carry.toByteArray();
            carry.reset();
            if (gbkMode) return decodeGbk(bytes, endOfInput);
            CharBuffer out = CharBuffer.allocate(bytes.length + 1);
            ByteBuffer in = ByteBuffer.wrap(bytes);
            CoderResult result = utf8.decode(in, out, endOfInput);
            if (result.isUnderflow()) { // 合法 UTF-8（末尾半个字符留进 carry 等下一批）
                saveCarry(bytes, in, false);
                out.flip();
                return out.toString();
            }
            gbkMode = true;
            return decodeGbk(bytes, endOfInput);
        }

        // 用 GBK 解码并按需循环排空输出缓冲，非 EOF 时的不完整尾部字节继续留进 carry
        private String decodeGbk(byte[] bytes, boolean endOfInput) {
            StringBuilder text = new StringBuilder(bytes.length);
            ByteBuffer in = ByteBuffer.wrap(bytes);
            CharBuffer out = CharBuffer.allocate(Math.max(64, bytes.length + 1));
            while (in.hasRemaining()) { // 循环解码直到缓冲耗尽，末尾残字节留在 carry 等下一批拼接
                CoderResult result = gbk.decode(in, out, endOfInput);
                out.flip();
                text.append(out);
                out.clear();
                if (result.isUnderflow()) {
                    saveCarry(bytes, in, endOfInput);
                    break;
                }
                if (!result.isOverflow()) break;
            }
            return text.toString();
        }

        private void saveCarry(byte[] bytes, ByteBuffer in, boolean endOfInput) {
            if (endOfInput || in.remaining() <= 0) return;
            carry.write(bytes, bytes.length - in.remaining(), in.remaining());
        }
    }

    /** 流式脱敏器：只扣留刚好撞上敏感值前缀的尾巴，其余普通文本立刻输出不等换行 */
    private static class StreamingRedactor {
        private final Map<Character, List<String>> byFirst = new HashMap<>();
        private final StringBuilder pending = new StringBuilder();

        StreamingRedactor(List<String> secrets) {
            for (String secret : secrets) {
                byFirst.computeIfAbsent(secret.charAt(0), ignored -> new ArrayList<>()).add(secret);
            }
        }

        // 逐字符推进缓冲：完全命中就换成 [REDACTED]，部分前缀命中且未到 EOF 就先停住等后续字节
        String accept(String input, boolean end) {
            pending.append(input);
            StringBuilder output = new StringBuilder();
            int offset = 0;
            while (offset < pending.length()) { // -1 表示可能是某个密钥的前缀，先停在这等下批数据
                int match = matchSecretAt(offset, end);
                if (match < 0) break;
                if (match > 0) {
                    output.append(REDACTED);
                    offset += match;
                    continue;
                }
                char value = pending.charAt(offset); // 末尾落单高代理也先等下一批低代理，防止劈断 emoji
                if (Character.isHighSurrogate(value) && offset + 1 == pending.length() && !end) break;
                output.append(value);
                offset++;
            }
            pending.delete(0, offset);
            return output.toString();
        }

        // 返回 >0 表示最长完全命中长度，-1 表示末尾部分命中需等待，0 表示安全可直出
        private int matchSecretAt(int offset, boolean end) {
            int match = 0;
            boolean partial = false;
            for (String secret : byFirst.getOrDefault(pending.charAt(offset), List.of())) {
                int length = Math.min(secret.length(), pending.length() - offset);
                if (!matchesPrefix(secret, offset, length)) continue;
                if (length < secret.length()) {
                    partial = true;
                } else {
                    match = Math.max(match, length);
                }
            }
            return partial && !end ? -1 : match;
        }

        private boolean matchesPrefix(String secret, int offset, int length) {
            for (int i = 0; i < length; i++) {
                if (secret.charAt(i) != pending.charAt(offset + i)) {
                    return false;
                }
            }
            return true;
        }
    }
}
