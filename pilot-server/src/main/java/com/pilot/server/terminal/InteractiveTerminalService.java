package com.pilot.server.terminal;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import jakarta.annotation.PreDestroy;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.event.ContextClosedEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Service;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import com.pilot.core.exec.ProcessSupport;
import com.pilot.kit.wire.Jsons;

/** 跨平台常驻交互式 PTY 终端服务：会话生命周期、OSC 0/2 动态标题、128 KB 回放缓冲与 SSE 流推送。 */
@Service
public class InteractiveTerminalService {
    public static final String GLOBAL_SESSION_ID = "global";
    public static final int MAX_PER_SESSION = 8;
    public static final int MAX_GLOBAL = 20;
    public static final int DEFAULT_COLS = 100;
    public static final int DEFAULT_ROWS = 30;
    public static final int MIN_COLS = 20;
    public static final int MAX_COLS = 300;
    public static final int MIN_ROWS = 5;
    public static final int MAX_ROWS = 120;

    private static final Logger LOG = LoggerFactory.getLogger(InteractiveTerminalService.class);
    private static final int MAX_BUFFER_BYTES = 128 * 1024;
    private static final int READ_CHUNK_SIZE = 4096;
    private static final int MAX_OSC_CARRY = 512;
    private static final int MAX_TITLE_LENGTH = 120;
    private static final long SSE_HEARTBEAT_SECONDS = 15L;
    private static final Pattern CTRL_CHARS = Pattern.compile("[\\x00-\\x1F\\x7F]");
    private static final Pattern OSC_TITLE = Pattern.compile("\u001b\\][02];([^\u0007\u001b]*)(?:\u0007|\u001b\\\\)");
    private static final Pattern OSC_PARTIAL =
        Pattern.compile("\u001b(?:\\](?:[02](?:;[^\u0007\u001b]*(?:\u001b)?)?)?)?$");

    private final TerminalPtyLauncher launcher;
    private final ConcurrentHashMap<String, TerminalInstance> terminals = new ConcurrentHashMap<>();
    private final Object lifecycleLock = new Object();
    private final ScheduledExecutorService heartbeat = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread thread = new Thread(r, "pilot-terminal-sse-heartbeat");
        thread.setDaemon(true);
        return thread;
    });

    @Autowired
    public InteractiveTerminalService() {
        this(new TerminalPtyLauncher());
    }

    InteractiveTerminalService(TerminalPtyLauncher launcher) {
        this.launcher = launcher;
    }

    public record TerminalInfo(String id, String sessionId, String workspace, String shell, String ptyMode,
        String title, int cols, int rows, boolean alive, Integer exitCode, long createdAt, long lastSeq) {
    }

    public record OutputChunk(long seq, String data) {
    }

    private record InitEvent(TerminalInfo terminal, List<OutputChunk> chunks, long lastSeq) {
    }

    private record ExitEvent(String id, Integer exitCode, boolean alive) {
    }

    /** 列出指定会话下的全部终端（按创建时间升序）。 */
    public List<TerminalInfo> list(String sessionId) {
        String key = normalizeSessionId(sessionId);
        return terminals.values().stream().filter(t -> key.equals(t.sessionId))
            .sorted(Comparator.comparingLong(t -> t.createdAt)).map(TerminalInstance::snapshot).toList();
    }

    /** 查询单个终端快照。 */
    public Optional<TerminalInfo> get(String termId) {
        TerminalInstance term = termId == null ? null : terminals.get(termId);
        return term == null ? Optional.empty() : Optional.of(term.snapshot());
    }

    /** 创建并启动一个新的交互式终端，受单会话 8 个、全局 20 个上限约束。 */
    public TerminalInfo create(String sessionId, Path workspace, Integer cols, Integer rows, String title)
        throws IOException {
        String key = normalizeSessionId(sessionId);
        int c = Math.clamp(cols == null ? DEFAULT_COLS : cols, MIN_COLS, MAX_COLS);
        int r = Math.clamp(rows == null ? DEFAULT_ROWS : rows, MIN_ROWS, MAX_ROWS);
        Path resolved =
            (workspace != null ? workspace : Path.of(System.getProperty("user.dir", "."))).toAbsolutePath().normalize();
        synchronized (lifecycleLock) {
            if (terminals.size() >= MAX_GLOBAL) {
                throw new IllegalStateException("全局交互式终端数量已达上限（" + MAX_GLOBAL + " 个），请先关闭闲置终端");
            }
            if (terminals.values().stream().filter(t -> key.equals(t.sessionId)).count() >= MAX_PER_SESSION) {
                throw new IllegalStateException("当前会话交互式终端数量已达上限（" + MAX_PER_SESSION + " 个），请先关闭闲置终端");
            }
            TerminalPtyLauncher.LaunchResult launched = launcher.launch(resolved, c, r);
            String id = "term-" + UUID.randomUUID().toString().substring(0, 8);
            String cleanTitle = sanitizeTitle(title);
            String initialTitle = cleanTitle.isEmpty() ? defaultTitle(launched.shell()) : cleanTitle;
            TerminalInstance term = new TerminalInstance(id, key, resolved.toString(), initialTitle, c, r, launched);
            terminals.put(id, term);
            Thread.ofVirtual().name("pilot-pty-read-" + id).start(() -> readLoop(term));
            if (launched.initInput() != null && !launched.initInput().isEmpty()) {
                try {
                    writeInput(id, launched.initInput());
                } catch (IOException | RuntimeException e) {
                    LOG.debug("写入终端初始化指令失败 {}: {}", id, e.getMessage());
                }
            }
            return term.snapshot();
        }
    }

    /** 向运行中终端的 stdin 写入 UTF-8 原始字节并立即刷新。 */
    public void writeInput(String termId, String data) throws IOException {
        TerminalInstance term = requireTerminal(termId);
        if (!term.alive) {
            throw new IllegalStateException("终端进程已退出，无法继续写入输入");
        }
        if (data == null || data.isEmpty()) {
            return;
        }
        if ("\u0003".equals(data) && TerminalPtyLauncher.MODE_PIPE.equals(term.launched.ptyMode())
            && ProcessSupport.sendInterrupt(term.launched.process())) {
            return;
        }
        synchronized (term.writeLock) {
            OutputStream out = term.launched.process().getOutputStream();
            out.write(data.getBytes(StandardCharsets.UTF_8));
            out.flush();
        }
    }

    /** 调整终端窗口尺寸（列 20..300、行 5..120）并通知 PTY 桥接层。 */
    public TerminalInfo resize(String termId, int cols, int rows) {
        TerminalInstance term = requireTerminal(termId);
        term.cols = Math.clamp(cols, MIN_COLS, MAX_COLS);
        term.rows = Math.clamp(rows, MIN_ROWS, MAX_ROWS);
        if (term.alive) {
            launcher.resize(term.launched, term.cols, term.rows);
        }
        return term.snapshot();
    }

    /** 读取指定序号之后的缓存输出片段。 */
    public List<OutputChunk> readBuffer(String termId, long afterSeq) {
        return requireTerminal(termId).initSnapshot(afterSeq).chunks();
    }

    /** 订阅终端实时 SSE 流：先下发 {@code init} 回放快照，随后推送输出、标题变更、退出事件与 15 秒心跳。 */
    public SseEmitter stream(String termId, long afterSeq) {
        TerminalInstance term = requireTerminal(termId);
        SseEmitter emitter = new SseEmitter(0L);
        EmitterClient client = new EmitterClient(emitter);
        AtomicBoolean closed = new AtomicBoolean(false);
        AtomicReference<ScheduledFuture<?>> pingRef = new AtomicReference<>();
        Runnable cleanup = () -> {
            if (!closed.compareAndSet(false, true)) {
                return;
            }
            Optional.ofNullable(pingRef.get()).ifPresent(f -> f.cancel(false));
            term.clients.remove(client);
            client.complete();
        };
        emitter.onCompletion(cleanup);
        emitter.onTimeout(cleanup);
        emitter.onError(err -> cleanup.run());
        client.sendInitial(term, afterSeq, cleanup);
        if (!closed.get()) {
            ScheduledFuture<?> scheduled = heartbeat.scheduleAtFixedRate(() -> {
                if (closed.get() || !client.send(SseEmitter.event().comment("ping"))) {
                    cleanup.run();
                }
            }, SSE_HEARTBEAT_SECONDS, SSE_HEARTBEAT_SECONDS, TimeUnit.SECONDS);
            pingRef.set(scheduled);
            if (closed.get()) {
                scheduled.cancel(false);
            }
        }
        return emitter;
    }

    /** 终止并移除指定终端，清理进程树与临时尺寸控制文件。 */
    public boolean close(String termId) {
        TerminalInstance term = termId == null ? null : terminals.remove(termId);
        if (term == null) {
            return false;
        }
        finishProcess(term, true);
        return true;
    }

    /** 服务关闭时先释放活跃终端 SSE 流与进程树，避免 Tomcat 优雅停机空等。 */
    @EventListener(ContextClosedEvent.class)
    @PreDestroy
    public void shutdown() {
        heartbeat.shutdownNow();
        List.copyOf(terminals.values()).forEach(t -> finishProcess(t, true));
        terminals.clear();
    }

    /** 解析输出中的 {@code OSC 0/2} 标题序列（兼容 BEL 与 ST 终止符），跨块未闭合片段存入 {@code carry}。 */
    static List<String> extractOscTitles(String chunk, StringBuilder carry) {
        List<String> titles = new ArrayList<>();
        String input = (carry.isEmpty() ? "" : carry.toString()) + (chunk == null ? "" : chunk);
        carry.setLength(0);
        if (input.isEmpty()) {
            return titles;
        }
        Matcher matcher = OSC_TITLE.matcher(input);
        int lastEnd = 0;
        while (matcher.find()) {
            String title = sanitizeTitle(matcher.group(1));
            if (!title.isEmpty()) {
                titles.add(title);
            }
            lastEnd = matcher.end();
        }
        if (lastEnd < input.length()) {
            Matcher partial = OSC_PARTIAL.matcher(input.substring(lastEnd));
            if (partial.find() && !partial.group().isEmpty() && partial.group().length() <= MAX_OSC_CARRY) {
                carry.append(partial.group());
            }
        }
        return titles;
    }

    private void readLoop(TerminalInstance term) {
        byte[] buf = new byte[READ_CHUNK_SIZE];
        byte[] carry = new byte[0];
        StringBuilder oscCarry = new StringBuilder();
        try (InputStream in = term.launched.process().getInputStream()) {
            int read;
            while ((read = in.read(buf)) != -1) {
                byte[] combined = Arrays.copyOf(carry, carry.length + read);
                System.arraycopy(buf, 0, combined, carry.length, read);
                int validLen = combined.length - trailingIncompleteUtf8(combined);
                carry =
                    validLen < combined.length ? Arrays.copyOfRange(combined, validLen, combined.length) : new byte[0];
                if (validLen > 0) {
                    onOutput(term, ProcessSupport.decode(Arrays.copyOf(combined, validLen)), oscCarry);
                }
            }
            if (carry.length > 0) {
                onOutput(term, ProcessSupport.decode(carry), oscCarry);
            }
        } catch (IOException e) {
            LOG.debug("终端 {} 输出读取结束: {}", term.id, e.getMessage());
        } finally {
            finishProcess(term, false);
        }
    }

    private void onOutput(TerminalInstance term, String text, StringBuilder oscCarry) {
        if (text == null || text.isEmpty()) {
            return;
        }
        OutputChunk chunk = term.appendOutput(text);
        List<String> titles = extractOscTitles(text, oscCarry);
        String latest = titles.isEmpty() ? null : titles.get(titles.size() - 1);
        if (latest != null && !latest.equals(term.title)) {
            term.title = latest;
            String titleJson = Jsons.toJson(Map.of("id", term.id, "title", latest));
            term.clients.removeIf(c -> !c.send(SseEmitter.event().name("title").data(titleJson)));
        }
        String outJson = Jsons.toJson(Map.of("id", term.id, "seq", chunk.seq(), "data", chunk.data()));
        term.clients.removeIf(c -> !c.sendOutput(chunk.seq(), outJson));
    }

    private void finishProcess(TerminalInstance term, boolean terminated) {
        Integer code;
        if (terminated) {
            ProcessSupport.terminate(term.launched.process());
            code = term.exitCode == null ? -1 : term.exitCode;
        } else {
            code = waitForExitCode(term.launched.process());
        }
        boolean firstExit = term.markExited(code);
        launcher.cleanup(term.launched.resizeFile());
        if (!terminated && firstExit) {
            String exitJson = Jsons.toJson(new ExitEvent(term.id, code, false));
            term.clients.removeIf(c -> !c.send(SseEmitter.event().name("exit").data(exitJson)));
        }
        term.clients.forEach(EmitterClient::complete);
        term.clients.clear();
    }

    private TerminalInstance requireTerminal(String termId) {
        TerminalInstance term = termId == null ? null : terminals.get(termId);
        if (term == null) {
            throw new NoSuchElementException("交互式终端不存在：" + termId);
        }
        return term;
    }

    private static Integer waitForExitCode(Process process) {
        try {
            if (process.waitFor(2, TimeUnit.SECONDS)) {
                return process.exitValue();
            }
            ProcessSupport.terminate(process);
            return process.waitFor(1, TimeUnit.SECONDS) ? process.exitValue() : -1;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return -1;
        }
    }

    private static String normalizeSessionId(String sessionId) {
        return sessionId == null || sessionId.isBlank() ? GLOBAL_SESSION_ID : sessionId.strip();
    }

    private static String defaultTitle(String shell) {
        if (shell == null || shell.isBlank()) {
            return "terminal";
        }
        String name = shell.replace('\\', '/').substring(shell.replace('\\', '/').lastIndexOf('/') + 1);
        return name.endsWith(".exe") ? name.substring(0, name.length() - 4) : name;
    }

    private static String sanitizeTitle(String raw) {
        String clean = raw == null ? "" : CTRL_CHARS.matcher(raw).replaceAll("").strip();
        return clean.length() > MAX_TITLE_LENGTH ? clean.substring(0, MAX_TITLE_LENGTH) : clean;
    }

    private static int trailingIncompleteUtf8(byte[] data) {
        int len = data.length;
        if (len == 0 || (data[len - 1] & 0x80) == 0) {
            return 0;
        }
        for (int back = 1, limit = Math.min(len, 4); back <= limit; back++) {
            int b = data[len - back] & 0xFF;
            if ((b & 0xC0) == 0x80) {
                continue;
            }
            int expected = Integer.numberOfLeadingZeros((~b) & 0xFF) - 24;
            return expected >= 2 && expected <= 4 && expected > back ? back : 0;
        }
        return 0;
    }

    private static final class TerminalInstance {
        final String id;
        final String sessionId;
        final String workspace;
        final TerminalPtyLauncher.LaunchResult launched;
        final long createdAt = System.currentTimeMillis();
        final Object writeLock = new Object();
        final CopyOnWriteArrayList<EmitterClient> clients = new CopyOnWriteArrayList<>();
        final Deque<OutputChunk> chunks = new ArrayDeque<>();
        int bufferedBytes;
        long lastSeq;
        volatile String title;
        volatile int cols;
        volatile int rows;
        volatile boolean alive = true;
        volatile Integer exitCode;

        TerminalInstance(String id, String sessionId, String workspace, String title, int cols, int rows,
            TerminalPtyLauncher.LaunchResult launched) {
            this.id = id;
            this.sessionId = sessionId;
            this.workspace = workspace;
            this.title = title;
            this.cols = cols;
            this.rows = rows;
            this.launched = launched;
        }

        synchronized OutputChunk appendOutput(String text) {
            OutputChunk chunk = new OutputChunk(++lastSeq, text);
            chunks.addLast(chunk);
            bufferedBytes += text.getBytes(StandardCharsets.UTF_8).length;
            while (bufferedBytes > MAX_BUFFER_BYTES && chunks.size() > 1) {
                bufferedBytes -= chunks.removeFirst().data().getBytes(StandardCharsets.UTF_8).length;
            }
            return chunk;
        }

        synchronized InitEvent initSnapshot(long afterSeq) {
            TerminalInfo info = snapshot();
            return new InitEvent(info, chunks.stream().filter(c -> c.seq() > afterSeq).toList(), info.lastSeq());
        }

        synchronized TerminalInfo snapshot() {
            return new TerminalInfo(id, sessionId, workspace, launched.shell(), launched.ptyMode(), title, cols, rows,
                alive, exitCode, createdAt, lastSeq);
        }

        synchronized boolean markExited(Integer code) {
            if (!alive) {
                return false;
            }
            alive = false;
            exitCode = code;
            return true;
        }
    }

    private static final class EmitterClient {
        final SseEmitter emitter;
        long lastSentSeq;

        EmitterClient(SseEmitter emitter) {
            this.emitter = emitter;
        }

        synchronized void sendInitial(TerminalInstance term, long afterSeq, Runnable cleanup) {
            term.clients.add(this);
            InitEvent init = term.initSnapshot(afterSeq);
            if (!send(SseEmitter.event().name("init").data(Jsons.toJson(init)))) {
                cleanup.run();
                return;
            }
            lastSentSeq = init.lastSeq();
            if (!init.terminal().alive()) {
                send(SseEmitter.event().name("exit")
                    .data(Jsons.toJson(new ExitEvent(term.id, init.terminal().exitCode(), false))));
                cleanup.run();
            }
        }

        synchronized boolean sendOutput(long seq, String json) {
            if (seq <= lastSentSeq) {
                return true;
            }
            if (!send(SseEmitter.event().name("output").data(json))) {
                return false;
            }
            lastSentSeq = seq;
            return true;
        }

        synchronized boolean send(SseEmitter.SseEventBuilder event) {
            try {
                emitter.send(event);
                return true;
            } catch (Exception e) {
                LOG.debug("推送终端 SSE 消息失败: {}", e.getMessage());
                return false;
            }
        }

        synchronized void complete() {
            try {
                emitter.complete();
            } catch (IllegalStateException e) {
                LOG.debug("关闭终端 SSE 连接时已完成: {}", e.getMessage());
            }
        }
    }
}
