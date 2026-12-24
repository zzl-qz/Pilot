package com.pilot.server.terminal;

import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import com.pilot.kit.wire.Jsons;
import com.pilot.server.terminal.InteractiveTerminalService.OutputChunk;
import com.pilot.server.terminal.InteractiveTerminalService.TerminalInfo;

import lombok.Getter;
import lombok.extern.slf4j.Slf4j;

/**
 * 单个交互式终端会话状态容器：维护 128 KB 有界回放缓冲、动态标题、退出态与 SSE 订阅客户端广播。
 */
@Slf4j
class TerminalSession {

    private static final int MAX_BUFFER_BYTES = 128 * 1024; // 单终端回放缓冲区最大 UTF-8 字节数

    @Getter
    private final String id; // 终端唯一标识
    @Getter
    private final String sessionId; // 归属对话会话标识
    private final String workspace; // 终端工作目录绝对路径
    @Getter
    private final TerminalPtyLauncher.LaunchResult launched; // 底层进程与 PTY 启动上下文
    @Getter
    private final long createdAt = System.currentTimeMillis(); // 创建时间戳（毫秒）
    @Getter
    private final Object writeLock = new Object(); // stdin 并发写入互斥锁
    private final CopyOnWriteArrayList<SseClient> clients = new CopyOnWriteArrayList<>(); // 活跃 SSE 订阅连接表
    private final Deque<OutputChunk> chunks = new ArrayDeque<>(); // 有界输出回放队列
    private int bufferedBytes; // 当前缓存输出占用的 UTF-8 字节总数
    private long lastSeq; // 已分配的最新输出序号
    @Getter
    private volatile String title; // 当前终端标签标题
    @Getter
    private volatile int cols; // 当前列数
    @Getter
    private volatile int rows; // 当前行数
    @Getter
    private volatile boolean alive = true; // 子进程是否仍在运行
    @Getter
    private volatile Integer exitCode; // 进程退出码（运行中为 null）

    TerminalSession(String id, String sessionId, String workspace, String title, int cols, int rows,
        TerminalPtyLauncher.LaunchResult launched) {
        this.id = id;
        this.sessionId = sessionId;
        this.workspace = workspace;
        this.title = title;
        this.cols = cols;
        this.rows = rows;
        this.launched = launched;
    }

    /** 追加一段输出并按 128 KB 上限淘汰最旧分片（至少保留最新一块） */
    synchronized OutputChunk appendOutput(String text) {
        OutputChunk chunk = new OutputChunk(++lastSeq, text);
        chunks.addLast(chunk);
        bufferedBytes += text.getBytes(StandardCharsets.UTF_8).length;
        while (bufferedBytes > MAX_BUFFER_BYTES && chunks.size() > 1) {
            bufferedBytes -= chunks.removeFirst().data().getBytes(StandardCharsets.UTF_8).length;
        }
        return chunk;
    }

    /** 生成指定序号之后的初始化回放事件载荷 */
    synchronized InitEvent initSnapshot(long afterSeq) {
        TerminalInfo info = snapshot();
        return new InitEvent(info, chunks.stream().filter(chunk -> chunk.seq() > afterSeq).toList(), info.lastSeq());
    }

    /** 生成当前终端状态快照 */
    synchronized TerminalInfo snapshot() {
        return new TerminalInfo(id, sessionId, workspace, launched.shell(), launched.ptyMode(), title, cols, rows,
            alive, exitCode, createdAt, lastSeq);
    }

    /** 更新窗口行列尺寸 */
    void updateSize(int nextCols, int nextRows) {
        this.cols = nextCols;
        this.rows = nextRows;
    }

    /** 幂等标记终端已退出并记录退出码；仅首次退出返回 true */
    synchronized boolean markExited(Integer code) {
        if (!alive) {
            return false;
        }
        alive = false;
        exitCode = code;
        return true;
    }

    /** 标题变更时更新并向所有在线 SSE 客户端广播 title 事件 */
    void updateAndBroadcastTitle(String latest) {
        if (latest == null || latest.equals(title)) {
            return;
        }
        title = latest;
        String titleJson = Jsons.toJson(Map.of("id", id, "title", latest));
        clients.removeIf(client -> !client.send(SseEmitter.event().name("title").data(titleJson)));
    }

    /** 向所有在线 SSE 客户端广播新增输出片段 */
    void broadcastOutput(OutputChunk chunk) {
        String outJson = Jsons.toJson(Map.of("id", id, "seq", chunk.seq(), "data", chunk.data()));
        clients.removeIf(client -> !client.sendOutput(chunk.seq(), outJson));
    }

    /** 向所有在线 SSE 客户端广播进程退出事件 */
    void broadcastExit(Integer code) {
        String exitJson = Jsons.toJson(new ExitEvent(id, code, false));
        clients.removeIf(client -> !client.send(SseEmitter.event().name("exit").data(exitJson)));
    }

    /** 注册与移除 SSE 订阅客户端 */
    void addClient(SseClient client) {
        clients.add(client);
    }

    void removeClient(SseClient client) {
        clients.remove(client);
    }

    /** 结束并清空当前终端挂载的全部 SSE 客户端连接 */
    void closeAllClients() {
        clients.forEach(SseClient::complete);
        clients.clear();
    }

    /** 单个 SSE 订阅连接封装：串行化推送并按 lastSentSeq 去重，保证 init 回放与实时输出无缝衔接 */
    static class SseClient {

        private final SseEmitter emitter; // Spring SSE 发射器
        private long lastSentSeq; // 已下发给该客户端的最新输出序号

        SseClient(SseEmitter emitter) {
            this.emitter = emitter;
        }

        synchronized void sendInitial(TerminalSession session, long afterSeq, Runnable cleanup) {
            // 先订阅再读历史，防止漏掉中间的输出。新输出等这次发送结束后才能拿到锁。
            session.addClient(this);
            InitEvent init = session.initSnapshot(afterSeq);
            if (!send(SseEmitter.event().name("init").data(Jsons.toJson(init)))) {
                cleanup.run();
                return;
            }
            lastSentSeq = init.getLastSeq();
            if (!init.getTerminal().alive()) {
                send(SseEmitter.event().name("exit")
                    .data(Jsons.toJson(new ExitEvent(session.getId(), init.getTerminal().exitCode(), false))));
                cleanup.run();
            }
        }

        // 刚订阅时，一段输出可能同时在历史记录和实时推送里，按序号只发一次。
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
                log.debug("推送终端 SSE 消息失败: {}", e.getMessage());
                return false;
            }
        }

        synchronized void complete() {
            try {
                emitter.complete();
            } catch (IllegalStateException e) {
                log.debug("关闭终端 SSE 连接时已完成: {}", e.getMessage());
            }
        }
    }

    /** SSE init 事件载荷（保持 terminal/chunks/lastSeq 协议字段名） */
    @Getter
    static class InitEvent {

        private final TerminalInfo terminal; // 终端状态快照
        private final List<OutputChunk> chunks; // 增量回放输出片段
        private final long lastSeq; // 快照覆盖的最新序号

        InitEvent(TerminalInfo terminal, List<OutputChunk> chunks, long lastSeq) {
            this.terminal = terminal;
            this.chunks = chunks;
            this.lastSeq = lastSeq;
        }
    }

    /** SSE exit 事件载荷（保持 id/exitCode/alive 协议字段名） */
    @Getter
    static class ExitEvent {

        private final String id; // 终端标识
        private final Integer exitCode; // 进程退出码
        private final boolean alive; // 存活标记（恒为 false）

        ExitEvent(String id, Integer exitCode, boolean alive) {
            this.id = id;
            this.exitCode = exitCode;
            this.alive = alive;
        }
    }
}
