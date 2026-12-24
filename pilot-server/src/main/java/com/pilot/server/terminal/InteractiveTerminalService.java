package com.pilot.server.terminal;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.NoSuchElementException;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import jakarta.annotation.PreDestroy;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.event.ContextClosedEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Service;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import com.pilot.core.exec.ProcessSupport;
import com.pilot.kit.util.Checks;

import lombok.extern.slf4j.Slf4j;

/**
 * 跨平台常驻交互式 PTY 终端服务：负责会话生命周期、并发配额、stdin/stdout 读写、resize 与 SSE 心跳流管理。
 */
@Service
@Slf4j
public class InteractiveTerminalService {

    public static final String GLOBAL_SESSION_ID = "global"; // 未绑定具体对话会话时的全局分组键
    public static final int MAX_PER_SESSION = 8; // 单会话允许同时打开的终端数上限
    public static final int MAX_GLOBAL = 20; // 全局允许同时打开的终端数上限
    public static final int DEFAULT_COLS = 100; // 默认终端列数
    public static final int DEFAULT_ROWS = 30; // 默认终端行数
    public static final int MIN_COLS = 20; // 最小允许列数
    public static final int MAX_COLS = 300; // 最大允许列数
    public static final int MIN_ROWS = 5; // 最小允许行数
    public static final int MAX_ROWS = 120; // 最大允许行数

    private static final int READ_CHUNK_SIZE = 4096; // 单次进程输出读取缓冲区字节数
    private static final long SSE_HEARTBEAT_SECONDS = 15L; // SSE 连接保活心跳周期（秒）

    private final TerminalPtyLauncher launcher; // 跨平台 PTY/管道进程启动器
    private final ConcurrentHashMap<String, TerminalSession> terminals = new ConcurrentHashMap<>(); // 活跃终端会话表
    private final Object lifecycleLock = new Object(); // 创建阶段配额校验与注册互斥锁
    private final ScheduledExecutorService heartbeat = Executors.newSingleThreadScheduledExecutor(task -> {
        Thread thread = new Thread(task, "pilot-terminal-sse-heartbeat");
        thread.setDaemon(true);
        return thread;
    }); // SSE 周期心跳调度器

    @Autowired
    public InteractiveTerminalService() {
        this(new TerminalPtyLauncher());
    }

    InteractiveTerminalService(TerminalPtyLauncher launcher) {
        this.launcher = Checks.isNotNull(launcher, "launcher 不能为空");
    }

    public record TerminalInfo(String id, String sessionId, String workspace, String shell, String ptyMode,
        String title, int cols, int rows, boolean alive, Integer exitCode, long createdAt, long lastSeq) {
    }

    public record OutputChunk(long seq, String data) {
    }

    /** 列出指定会话下的全部终端（按创建时间升序） */
    public List<TerminalInfo> list(String sessionId) {
        String key = normalizeSessionId(sessionId);
        return terminals.values().stream().filter(session -> key.equals(session.getSessionId()))
            .sorted(Comparator.comparingLong(TerminalSession::getCreatedAt)).map(TerminalSession::snapshot).toList();
    }

    /** 查询单个终端快照 */
    public Optional<TerminalInfo> get(String termId) {
        TerminalSession session = termId == null ? null : terminals.get(termId);
        return session == null ? Optional.empty() : Optional.of(session.snapshot());
    }

    /** 创建并启动一个新的交互式终端，受单会话 8 个、全局 20 个上限约束 */
    public TerminalInfo create(String sessionId, Path workspace, Integer cols, Integer rows, String title)
        throws IOException {
        String key = normalizeSessionId(sessionId);
        int clampedCols = Math.clamp(cols == null ? DEFAULT_COLS : cols, MIN_COLS, MAX_COLS);
        int clampedRows = Math.clamp(rows == null ? DEFAULT_ROWS : rows, MIN_ROWS, MAX_ROWS);
        Path resolved =
            (workspace != null ? workspace : Path.of(System.getProperty("user.dir", "."))).toAbsolutePath().normalize();

        // 检查名额和登记新终端得放在同一把锁里，免得两个窗口同时抢到最后一个名额。
        synchronized (lifecycleLock) {
            if (terminals.size() >= MAX_GLOBAL) {
                throw new IllegalStateException("全局交互式终端数量已达上限（" + MAX_GLOBAL + " 个），请先关闭闲置终端");
            }
            if (terminals.values().stream().filter(session -> key.equals(session.getSessionId())).count()
                >= MAX_PER_SESSION) {
                throw new IllegalStateException("当前会话交互式终端数量已达上限（" + MAX_PER_SESSION + " 个），请先关闭闲置终端");
            }

            TerminalPtyLauncher.LaunchResult launched = launcher.launch(resolved, clampedCols, clampedRows);
            String id = "term-" + UUID.randomUUID().toString().substring(0, 8);
            String cleanTitle = TerminalOutputParser.sanitizeTitle(title);
            String initialTitle =
                cleanTitle.isEmpty() ? TerminalOutputParser.defaultTitle(launched.shell()) : cleanTitle;
            TerminalSession session =
                new TerminalSession(id, key, resolved.toString(), initialTitle, clampedCols, clampedRows, launched);
            terminals.put(id, session);
            Thread.ofVirtual().name("pilot-pty-read-" + id).start(() -> readLoop(session));

            // 通过管道启动 PowerShell 时，先把编码设成 UTF-8，再接收用户输入。
            writeInitInputQuietly(id, launched.initInput());
            return session.snapshot();
        }
    }

    private void writeInitInputQuietly(String id, String initInput) {
        if (initInput == null || initInput.isEmpty()) return;
        try {
            writeInput(id, initInput);
        } catch (IOException | RuntimeException e) {
            log.debug("写入终端初始化指令失败 {}: {}", id, e.getMessage());
        }
    }

    /** 向运行中终端的 stdin 写入 UTF-8 原始字节并立即刷新 */
    public void writeInput(String termId, String data) throws IOException {
        TerminalSession session = requireTerminal(termId);
        if (!session.isAlive()) {
            throw new IllegalStateException("终端进程已退出，无法继续写入输入");
        }
        if (data == null || data.isEmpty()) {
            return;
        }
        // 普通管道不会替我们把 Ctrl+C 变成中断信号，先试着直接通知进程。
        if ("\u0003".equals(data) && TerminalPtyLauncher.MODE_PIPE.equals(session.getLaunched().ptyMode())
            && ProcessSupport.sendInterrupt(session.getLaunched().process())) {
            return;
        }
        // 一次写完这批按键，避免其他窗口的输入插进来。
        synchronized (session.getWriteLock()) {
            OutputStream out = session.getLaunched().process().getOutputStream();
            out.write(data.getBytes(StandardCharsets.UTF_8));
            out.flush();
        }
    }

    /** 调整终端窗口尺寸（列 20..300、行 5..120）并通知底层 PTY 桥接层 */
    public TerminalInfo resize(String termId, int cols, int rows) {
        TerminalSession session = requireTerminal(termId);
        int clampedCols = Math.clamp(cols, MIN_COLS, MAX_COLS);
        int clampedRows = Math.clamp(rows, MIN_ROWS, MAX_ROWS);
        session.updateSize(clampedCols, clampedRows);
        if (session.isAlive()) {
            launcher.resize(session.getLaunched(), clampedCols, clampedRows);
        }
        return session.snapshot();
    }

    /** 读取指定序号之后的缓存输出片段 */
    public List<OutputChunk> readBuffer(String termId, long afterSeq) {
        return requireTerminal(termId).initSnapshot(afterSeq).getChunks();
    }

    /** 订阅终端实时 SSE 流：先下发 init 回放快照，随后推送输出、标题变更、退出事件与 15 秒心跳 */
    public SseEmitter stream(String termId, long afterSeq) {
        TerminalSession session = requireTerminal(termId);
        SseEmitter emitter = new SseEmitter(0L);
        TerminalSession.SseClient client = new TerminalSession.SseClient(emitter);
        AtomicBoolean closed = new AtomicBoolean(false);
        AtomicReference<ScheduledFuture<?>> pingRef = new AtomicReference<>();

        // 断网时出错和关闭可能接连触发，只清理一次。
        Runnable cleanup = () -> {
            if (!closed.compareAndSet(false, true)) {
                return;
            }
            Optional.ofNullable(pingRef.get()).ifPresent(future -> future.cancel(false));
            session.removeClient(client);
            client.complete();
        };
        emitter.onCompletion(cleanup);
        emitter.onTimeout(cleanup);
        emitter.onError(err -> cleanup.run());

        client.sendInitial(session, afterSeq, cleanup);
        if (closed.get()) return emitter;
        ScheduledFuture<?> scheduled = heartbeat.scheduleAtFixedRate(() -> {
            if (closed.get() || !client.send(SseEmitter.event().comment("ping"))) cleanup.run();
        }, SSE_HEARTBEAT_SECONDS, SSE_HEARTBEAT_SECONDS, TimeUnit.SECONDS);
        pingRef.set(scheduled);
        // 安排心跳到记下任务之间也可能断开，这时前面的清理还拿不到任务。
        if (closed.get()) scheduled.cancel(false);
        return emitter;
    }

    /** 终止并移除指定终端，清理进程树与临时尺寸控制文件 */
    public boolean close(String termId) {
        TerminalSession session = termId == null ? null : terminals.remove(termId);
        if (session == null) {
            return false;
        }
        finishProcess(session, true);
        return true;
    }

    /** 服务关闭时释放活跃终端 SSE 流与进程树，避免 Tomcat 优雅停机空等 */
    @EventListener(ContextClosedEvent.class)
    @PreDestroy
    public void shutdown() {
        heartbeat.shutdownNow();
        List.copyOf(terminals.values()).forEach(session -> finishProcess(session, true));
        terminals.clear();
    }

    static List<String> extractOscTitles(String chunk, StringBuilder carry) {
        return TerminalOutputParser.extractOscTitles(chunk, carry);
    }

    /** 标题指令可能分几次读到，等整条读完再改窗口标题。 */
    private void readLoop(TerminalSession session) {
        StringBuilder oscCarry = new StringBuilder();
        try (InputStream in = session.getLaunched().process().getInputStream()) {
            pumpOutputStream(session, in, oscCarry);
        } catch (IOException e) {
            log.debug("终端 {} 输出读取结束: {}", session.getId(), e.getMessage());
        } finally {
            finishProcess(session, false);
        }
    }

    /** 一个汉字可能刚好被分成两次读到，把末尾不完整的字节留到下次一起解码。 */
    private void pumpOutputStream(TerminalSession session, InputStream in, StringBuilder oscCarry) throws IOException {
        byte[] buf = new byte[READ_CHUNK_SIZE];
        byte[] carry = new byte[0];
        int read;
        while ((read = in.read(buf)) != -1) {
            byte[] combined = Arrays.copyOf(carry, carry.length + read);
            System.arraycopy(buf, 0, combined, carry.length, read);
            int validLen = combined.length - TerminalOutputParser.trailingIncompleteUtf8(combined);
            carry =
                validLen < combined.length ? Arrays.copyOfRange(combined, validLen, combined.length) : new byte[0];
            if (validLen > 0) onOutput(session, ProcessSupport.decode(Arrays.copyOf(combined, validLen)), oscCarry);
        }
        if (carry.length > 0) onOutput(session, ProcessSupport.decode(carry), oscCarry);
    }

    /** 同一段输出里改了几次标题，只通知最后一次。 */
    private void onOutput(TerminalSession session, String text, StringBuilder oscCarry) {
        if (text == null || text.isEmpty()) {
            return;
        }
        OutputChunk chunk = session.appendOutput(text);
        List<String> titles = TerminalOutputParser.extractOscTitles(text, oscCarry);
        if (!titles.isEmpty()) {
            session.updateAndBroadcastTitle(titles.getLast());
        }
        session.broadcastOutput(chunk);
    }

    /** 主动关闭和读完输出都会走到这里，先处理进程，再断开页面连接。 */
    private void finishProcess(TerminalSession session, boolean terminated) {
        Integer code;
        if (terminated) {
            ProcessSupport.terminate(session.getLaunched().process());
            code = session.getExitCode() == null ? -1 : session.getExitCode();
        } else {
            code = waitForExitCode(session.getLaunched().process());
        }
        // 两边可能同时结束，只有先读到自然退出的一方需要通知页面。
        boolean firstExit = session.markExited(code);
        launcher.cleanup(session.getLaunched().resizeFile());
        if (!terminated && firstExit) {
            session.broadcastExit(code);
        }
        session.closeAllClients();
    }

    private TerminalSession requireTerminal(String termId) {
        TerminalSession session = termId == null ? null : terminals.get(termId);
        if (session == null) {
            throw new NoSuchElementException("交互式终端不存在：" + termId);
        }
        return session;
    }

    /** 输出读完时进程可能还没退出，稍等片刻再终止它，拿不到退出码就记为 -1。 */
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
}
