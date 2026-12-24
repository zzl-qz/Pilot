package com.pilot.server.session.history;

import java.io.IOException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicReference;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.pilot.core.block.AssistantBlockKind;
import com.pilot.core.event.AssistantBlockEvent;
import com.pilot.core.event.EventEnvelope;
import com.pilot.core.event.EventType;
import com.pilot.core.event.ToolCompleted;
import com.pilot.core.session.EventStreamLimits;
import com.pilot.core.session.EventSubscription;
import com.pilot.core.session.SessionService;
import com.pilot.kit.util.Checks;
import com.pilot.server.session.events.AsyncEventStream;
import com.pilot.server.session.events.SseStreamTransport;
import com.pilot.server.session.lookup.SessionLookup;
import com.pilot.server.workspace.ChangeService;
import com.pilot.server.workspace.RunSnapshotService;

import tools.jackson.databind.ObjectMapper;

import lombok.extern.slf4j.Slf4j;

/**
 * 会话历史分页与实时事件流接口：支持首屏尾页加载、锚点上下文窗口直达、单条大事件按需拉取与 SSE 断线重连。
 */
@Slf4j
@RestController
@RequestMapping("/api/sessions")
public class SessionHistoryController {

    private static final int MAX_PAGE_LIMIT = 500; // 单页历史事件数量上限
    private static final int MAX_MIN_TURNS = 20; // 首屏最少轮次扩张上限
    private static final int MAX_TURN_ALIGN_EXTRA = 120; // 对齐轮次边界的最多向前补查条数
    private static final int MAX_MIN_TURNS_EVENTS = 320; // 凑齐最少轮次时的总事件数安全上限
    private static final int MAX_EMBEDDED_RUN_CHANGES = 20; // 单页随附运行改动摘要的轮次上限
    private static final int MAX_EVENT_BYTES = 8 * 1024 * 1024; // 单条事件按需拉取的序列化字节上限
    private static final int COMPACT_PREVIEW_CODE_POINTS = 80; // 紧凑工具摘要预览字符上限
    private static final Set<String> TURN_BOUNDARY_TYPES = Set.of(EventType.RUN_STARTED.wireName(), "user.message"); // 轮次边界事件类型
    private static final Set<String> RUN_END_TYPES = Set.of(EventType.RUN_COMPLETED.wireName(),
        EventType.RUN_ENDED.wireName(), EventType.RUN_FAILED.wireName(), EventType.RUN_CANCELLED.wireName()); // 轮次结束事件类型

    private final SessionService sessions; // 会话事件与订阅服务
    private final ObjectMapper objectMapper; // 事件与控制帧 JSON 序列化器
    private final SseStreamTransport eventTransport; // SSE 底层异步传输管理
    private final EventStreamLimits eventLimits; // 事件流发送队列与超时限额
    private final ObjectProvider<RunSnapshotService> snapshotsProvider; // 可选运行改动快照提供器

    public SessionHistoryController(SessionService sessions, ObjectMapper objectMapper,
        SseStreamTransport eventTransport, EventStreamLimits eventLimits,
        ObjectProvider<RunSnapshotService> snapshotsProvider) {
        this.sessions = Checks.isNotNull(sessions, "sessions 不能为空");
        this.objectMapper = Checks.isNotNull(objectMapper, "objectMapper 不能为空");
        this.eventTransport = Checks.isNotNull(eventTransport, "eventTransport 不能为空");
        this.eventLimits = Checks.isNotNull(eventLimits, "eventLimits 不能为空");
        this.snapshotsProvider = Checks.isNotNull(snapshotsProvider, "snapshotsProvider 不能为空");
    }

    /** 历史事件分页查询，支持 before/after 翻页、around 锚点上下文、轮次对齐及随页改动摘要。 */
    @GetMapping("/{id}/history")
    public HistoryResponse history(@PathVariable String id,
        @RequestParam(name = "limit", defaultValue = "60") int limit,
        @RequestParam(name = "before", required = false) Long before,
        @RequestParam(name = "after", required = false) Long after,
        @RequestParam(name = "around", required = false) Long around,
        @RequestParam(name = "compactTools", defaultValue = "false") boolean compactTools,
        @RequestParam(name = "alignTurns", defaultValue = "false") boolean alignTurns,
        @RequestParam(name = "minTurns", defaultValue = "0") int minTurns,
        @RequestParam(name = "includeRunChanges", defaultValue = "false") boolean includeRunChanges) {
        SessionLookup.require(sessions, id);
        int cursorParams = (before != null ? 1 : 0) + (after != null ? 1 : 0) + (around != null ? 1 : 0);
        Checks.isTrue(cursorParams <= 1,
            () -> new ResponseStatusException(HttpStatus.BAD_REQUEST, "before、after 和 around 不能同时使用"));
        Checks.isTrue(around == null || around >= 1,
            () -> new ResponseStatusException(HttpStatus.BAD_REQUEST, "around 必须大于等于 1"));
        Checks.isTrue(around == null || around != Long.MAX_VALUE,
            () -> new ResponseStatusException(HttpStatus.BAD_REQUEST, "around 超出有效范围"));

        int capped = Math.max(1, Math.min(limit, MAX_PAGE_LIMIT));
        long revision = sessions.historyRevision(id);

        // 1. 按游标模式拉取基础事件窗口，并在需要时扩展至最少轮次与轮次起始边界
        List<EventEnvelope> page;
        if (around != null) {
            page = fetchAroundPage(id, around, capped);
        } else if (after != null) {
            page = sessions.eventsPageAfter(id, after, capped);
        } else {
            page = sessions.eventsPage(id, before, capped);
            if (minTurns > 0 && !page.isEmpty()) {
                page = expandToMinTurns(id, page, Math.min(minTurns, MAX_MIN_TURNS), capped);
            }
        }
        if (alignTurns && after == null && !page.isEmpty() && page.getFirst().sequence() > 1
            && !TURN_BOUNDARY_TYPES.contains(page.getFirst().type())) {
            page = alignToTurnStart(id, page);
        }

        // 2. 计算翻页标记、紧凑工具视图与运行改动摘要，并二次核对历史版本一致性
        long latestSequence = sessions.latestSequence(id);
        boolean hasNewer = !page.isEmpty() && page.getLast().sequence() < latestSequence;
        boolean hasMore = after != null ? hasNewer : !page.isEmpty() && page.getFirst().sequence() > 1;
        int total = (int)Math.min(sessions.eventCount(id), Integer.MAX_VALUE);
        List<?> responseEvents = compactTools ? page.stream().map(this::compactToolEvent).toList() : page;
        Map<String, ChangeService.RunChangeReport> runChanges =
            includeRunChanges ? collectRunChangeSummaries(page) : null;
        Checks.isTrue(revision == sessions.historyRevision(id),
            () -> new ResponseStatusException(HttpStatus.CONFLICT, "会话历史已变化，请重新加载"));
        return new HistoryResponse(responseEvents, hasMore, hasNewer, total, revision, runChanges);
    }

    /** 查询事件流投递与传输层的运行时指标。 */
    @GetMapping("/stream-metrics")
    public Map<String, Object> streamMetrics() {
        Map<String, Object> metrics = new LinkedHashMap<>();
        metrics.put("delivery", sessions.streamMetrics());
        metrics.put("transport", eventTransport.metrics());
        return metrics;
    }

    /** 按序号与历史版本拉取单条完整事件（供前端对大事件引用按需加载）。 */
    @GetMapping("/{id}/events/{sequence}")
    public Map<String, Object> referencedEvent(@PathVariable String id, @PathVariable long sequence,
        @RequestParam long revision) {
        SessionLookup.require(sessions, id);
        Checks.isTrue(sessions.historyRevision(id) == revision, SessionService.HistoryChangedException::new);
        List<EventEnvelope> page = sessions.replayPage(id, sequence - 1, sequence, 1);
        Checks.isTrue(!page.isEmpty() && page.getFirst().sequence() == sequence,
            () -> new ResponseStatusException(HttpStatus.NOT_FOUND, "事件已不存在"));
        EventEnvelope event = page.getFirst();
        Checks.isTrue(objectMapper.writeValueAsBytes(event).length <= MAX_EVENT_BYTES,
            () -> new ResponseStatusException(HttpStatus.PAYLOAD_TOO_LARGE, "单条事件超过 8 MiB，请检查事件数据"));
        Checks.isTrue(sessions.historyRevision(id) == revision, SessionService.HistoryChangedException::new);
        return Map.of("event", event, "historyRevision", revision);
    }

    /** SSE 事件流（服务端单向推送），支持 Last-Event-ID 请求头或 after 查询参数断线重连。 */
    @GetMapping(value = "/{id}/events", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public void events(@PathVariable String id, @RequestParam(name = "after", required = false) Long after,
        @RequestHeader(name = "Last-Event-ID", required = false) String lastEventId,
        @RequestParam(name = "revision", required = false) Long expectedRevision, HttpServletRequest request,
        HttpServletResponse response) throws IOException {
        SessionLookup.require(sessions, id);
        // 页面传了起点就从那里接着读，否则沿用浏览器断线前收到的事件号。
        long parsedLastId = parseLastEventId(lastEventId);
        long cursor = Math.max(0L, after != null ? after : parsedLastId);
        long revision = sessions.historyRevision(id);
        AtomicReference<EventSubscription> subscription = new AtomicReference<>();
        CompletableFuture<Void> registered = new CompletableFuture<>();
        AtomicReference<AsyncEventStream> transport = new AtomicReference<>();
        Runnable finish = () -> finishStream(transport.get(), id, revision, subscription.get());

        AsyncEventStream stream = new AsyncEventStream(eventTransport, request, response, eventLimits.queueBytes(),
            Duration.ofMillis(eventLimits.sendMillis()), () -> {
                EventSubscription current = subscription.get();
                if (current != null) {
                    current.close();
                }
            }, () -> {
                // 没有新消息时也要检查历史版本，用户可能在另一个页面做过回退。
                if (sessions.historyRevision(id) != revision) {
                    finish.run();
                }
            });
        transport.set(stream);
        // 旧版本里的序号在新历史里可能指向别的消息，让页面先重新加载。
        if (expectedRevision != null && expectedRevision != revision) {
            sendControl(stream, "stream.reset", id, Map.of("historyRevision", revision));
            stream.finish();
            return;
        }
        sendControl(stream, "stream.ready", id, Map.of("historyRevision", revision));
        try {
            EventSubscription handle = sessions.subscribe(id, cursor, revision,
                envelope -> Checks.isTrue(stream.send(envelope.type(), Long.toString(envelope.sequence()),
                    objectMapper.writeValueAsString(envelope)), () -> new IllegalStateException("事件流已关闭")),
                reference -> Checks.isTrue(
                    sendControl(stream, "stream.event", id,
                        Map.of("sequence", reference.sequence(), "historyRevision", revision)),
                    () -> new IllegalStateException("事件流已关闭")),
                snapshot -> Checks.isTrue(sendControl(stream, "stream.preview", id, snapshot),
                    () -> new IllegalStateException("事件流已关闭")),
                () -> registered.thenRun(finish));
            // 注册过程中浏览器可能已经断开，先交出订阅句柄，再检查两端是否还在。
            subscription.set(handle);
            registered.complete(null);
            if (stream.isClosed()) {
                handle.close();
            }
            if (handle.isClosed()) {
                finish.run();
            }
        } catch (SessionService.HistoryChangedException failure) {
            finish.run();
        } catch (RuntimeException failure) {
            log.debug("建立事件订阅失败，sessionId={}: {}", id, failure.getMessage());
            sendControl(stream, "stream.error", id, Map.of("message", "无法建立事件订阅，请稍后刷新"));
            stream.finish();
        } finally {
            registered.complete(null);
        }
    }

    /** 以指定消息为中心取一页，某一侧不够就从另一侧补齐。 */
    private List<EventEnvelope> fetchAroundPage(String sessionId, long around, int capped) {
        int beforeQuota = Math.max(1, capped / 2);
        int afterQuota = Math.max(0, capped - beforeQuota);
        // 前半页包含目标本身，后半页从它的下一条开始。
        List<EventEnvelope> head = sessions.eventsPage(sessionId, around + 1, beforeQuota);
        List<EventEnvelope> tail = afterQuota > 0 ? sessions.eventsPageAfter(sessionId, around, afterQuota) : List.of();
        // 靠近最新消息时后面没那么多条，剩下的名额向前取。
        if (tail.size() < afterQuota && !head.isEmpty() && head.getFirst().sequence() > 1) {
            int extra = afterQuota - tail.size();
            List<EventEnvelope> moreHead = sessions.eventsPage(sessionId, head.getFirst().sequence(), extra);
            List<EventEnvelope> combined = new ArrayList<>(moreHead.size() + head.size() + tail.size());
            combined.addAll(moreHead);
            combined.addAll(head);
            combined.addAll(tail);
            return combined;
        }
        // 靠近会话开头时反过来向后取，避免第一页只显示半屏。
        if (head.size() < beforeQuota && !tail.isEmpty()) {
            int extra = beforeQuota - head.size();
            List<EventEnvelope> moreTail = sessions.eventsPageAfter(sessionId, tail.getLast().sequence(), extra);
            List<EventEnvelope> combined = new ArrayList<>(head.size() + tail.size() + moreTail.size());
            combined.addAll(head);
            combined.addAll(tail);
            combined.addAll(moreTail);
            return combined;
        }
        List<EventEnvelope> combined = new ArrayList<>(head.size() + tail.size());
        combined.addAll(head);
        combined.addAll(tail);
        return combined;
    }

    /** 一次工具调用可能产生很多事件，按事件数取一页未必能看到完整的几轮对话。 */
    private List<EventEnvelope> expandToMinTurns(String sessionId, List<EventEnvelope> initial, int targetTurns,
        int chunkLimit) {
        List<EventEnvelope> current = initial;
        int boundaries = countTurnBoundaries(current);
        // 往前补消息也要有上限，避免为了凑够轮数把整段历史都读出来。
        int maxEvents = Math.max(current.size(), MAX_MIN_TURNS_EVENTS);
        while (boundaries < targetTurns && !current.isEmpty() && current.getFirst().sequence() > 1
            && current.size() < maxEvents) {
            int fetch = Math.min(chunkLimit, maxEvents - current.size());
            List<EventEnvelope> older = sessions.eventsPage(sessionId, current.getFirst().sequence(), fetch);
            if (older.isEmpty()) {
                break;
            }
            // 旧事件放在当前列表前面，轮数只用补算新取的这一段。
            List<EventEnvelope> merged = new ArrayList<>(older.size() + current.size());
            merged.addAll(older);
            merged.addAll(current);
            current = merged;
            boundaries += countTurnBoundaries(older);
        }
        return current;
    }

    /** 只数用户发言和运行开始这两类事件，中间的工具结果不算新一轮。 */
    private static int countTurnBoundaries(List<EventEnvelope> events) {
        int count = 0;
        for (EventEnvelope event : events) {
            if (TURN_BOUNDARY_TYPES.contains(event.type())) {
                count++;
            }
        }
        return count;
    }

    /** 页面开头落在一轮对话中间时，往前找到最近的起点一并返回。 */
    private List<EventEnvelope> alignToTurnStart(String sessionId, List<EventEnvelope> page) {
        List<EventEnvelope> lookback = sessions.eventsPage(sessionId, page.getFirst().sequence(), MAX_TURN_ALIGN_EXTRA);
        for (int i = lookback.size() - 1; i >= 0; i--) {
            if (!TURN_BOUNDARY_TYPES.contains(lookback.get(i).type())) continue;
            List<EventEnvelope> aligned = new ArrayList<>((lookback.size() - i) + page.size());
            aligned.addAll(lookback.subList(i, lookback.size()));
            aligned.addAll(page);
            return aligned;
        }
        return page;
    }

    /** 历史页只附上部分已结束运行的文件摘要，完整差异等用户点开再看。 */
    private Map<String, ChangeService.RunChangeReport> collectRunChangeSummaries(List<EventEnvelope> page) {
        RunSnapshotService snapshots = snapshotsProvider.getIfAvailable();
        if (snapshots == null || page.isEmpty()) return Map.of();
        Set<String> runIds = new LinkedHashSet<>();
        // 同一轮可能留了多条结束事件，只查一次快照。
        for (EventEnvelope event : page) {
            if (event.runId() == null || event.runId().isBlank() || !RUN_END_TYPES.contains(event.type())) continue;
            runIds.add(event.runId());
            if (runIds.size() >= MAX_EMBEDDED_RUN_CHANGES) break;
        }
        if (runIds.isEmpty()) return Map.of();
        Map<String, ChangeService.RunChangeReport> summaries = new LinkedHashMap<>();
        // 单独读每轮摘要，缺了快照的那一轮可以跳过。
        for (String runId : runIds) {
            ChangeService.RunChangeReport summary = loadSummaryWithoutDiff(snapshots, runId);
            if (summary != null) summaries.put(runId, summary);
        }
        return summaries;
    }

    /** 保留文件名和增删行数，去掉可能很长的逐行差异。 */
    private ChangeService.RunChangeReport loadSummaryWithoutDiff(RunSnapshotService snapshots, String runId) {
        try {
            ChangeService.RunChangeReport report = snapshots.changes(runId);
            if (report == null) return null;
            List<ChangeService.RunFileChange> files = report.files().stream()
                .map(file -> file.diff() == null || file.diff().isEmpty() ? file
                    : new ChangeService.RunFileChange(file.path(), file.status(), file.added(), file.removed(), null,
                        file.note(), file.countsKnown()))
                .toList();
            return new ChangeService.RunChangeReport(report.runId(), report.workspace(), report.gitRepository(), files,
                report.added(), report.removed(), report.truncated(), report.error(), report.snapshot());
        } catch (RuntimeException e) {
            // 单轮快照损坏不影响整页历史读取；前端会按需回退单轮查询
            log.debug("读取单轮运行改动摘要失败，跳过，runId={}: {}", runId, e.getMessage());
            return null;
        }
    }

    /** 关闭连接前告诉页面是历史已变还是事件无法送达，避免无休止地重连。 */
    private void finishStream(AsyncEventStream stream, String id, long revision, EventSubscription subscription) {
        if (stream == null || stream.isClosed()) {
            return;
        }
        try {
            // 先查历史版本，回退后的旧订阅即使正常结束也要让页面重新加载。
            if (sessions.find(id).isPresent() && sessions.historyRevision(id) != revision) {
                sendControl(stream, "stream.reset", id, Map.of("historyRevision", sessions.historyRevision(id)));
            } else if (subscription != null && "event_too_large".equals(subscription.closeReason())) {
                sendControl(stream, "stream.error", id, Map.of("message", "单条历史事件超过 8 MiB，已停止自动恢复，请检查事件数据"));
            } else if (subscription != null && "delivery_error".equals(subscription.closeReason())) {
                sendControl(stream, "stream.error", id, Map.of("message", "历史事件交付失败，已停止自动恢复，请刷新或检查服务端记录"));
            }
        } finally {
            stream.finish();
        }
    }

    private boolean sendControl(AsyncEventStream stream, String type, String id, Object payload) {
        return stream.send(type, null,
            objectMapper.writeValueAsString(Map.of("type", type, "sessionId", id, "payload", payload)));
    }

    /** 历史列表只展示工具输出的简短预览，原始事件留给详情接口。 */
    private Object compactToolEvent(EventEnvelope event) {
        // 工具结果可能单独成一条事件，也可能包在助手消息块里。
        if (event.payload() instanceof ToolCompleted completed) return compactToolCompleted(event, completed);
        if (!(event.payload() instanceof AssistantBlockEvent block) || block.kind() != AssistantBlockKind.TOOL
            || block.toolCall() == null) {
            return event;
        }
        String preview = compactPreviewLine(block.toolCall().body());
        if (preview == null) return event;
        AssistantBlockEvent compactBlock = new AssistantBlockEvent(block.blockId(), block.ordinal(), block.kind(),
            block.revision(), block.delta(), block.text(), block.toolCall().compactBody(preview), block.settled(),
            block.aborted(), block.phase());
        // 只换掉展示的内容，序号和版本都保持原样，方便后面按原事件取详情。
        EventEnvelope compact = new EventEnvelope(event.sequence(), event.timestamp(), event.type(), event.sessionId(),
            event.runId(), compactBlock, event.version(), event.previewId(), event.previewOffset());
        return objectMapper.valueToTree(compact).asObject().put("detailAvailable", true);
    }

    /** 给工具完成事件保留耗时和调用编号，缩短结果时标明还能查看详情。 */
    private Object compactToolCompleted(EventEnvelope event, ToolCompleted completed) {
        String preview = compactPreviewLine(completed.resultSummary());
        if (preview == null) return event;
        EventEnvelope compact = new EventEnvelope(event.sequence(), event.timestamp(), event.type(), event.sessionId(),
            event.runId(), new ToolCompleted(completed.callId(), preview, completed.latencyMs()), event.version(),
            event.previewId(), event.previewOffset());
        return objectMapper.valueToTree(compact).asObject().put("detailAvailable", true);
    }

    /** 浏览器没带合法的事件号时从头接收，不因为请求头写错拒绝连接。 */
    private static long parseLastEventId(String raw) {
        if (raw == null || raw.isBlank()) {
            return 0L;
        }
        try {
            return Math.max(0L, Long.parseLong(raw.strip()));
        } catch (NumberFormatException e) {
            log.debug("忽略非法 Last-Event-ID 头: {}", raw);
            return 0L;
        }
    }

    /** 按字符数截取第一行预览，避免把表情等字符切成两半。 */
    private static String compactPreviewLine(String summary) {
        if (summary == null || summary.isEmpty()) {
            return null;
        }
        int end = summary.offsetByCodePoints(0,
            Math.min(COMPACT_PREVIEW_CODE_POINTS, summary.codePointCount(0, summary.length())));
        return summary.substring(0, end).lines().findFirst().orElse("");
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record HistoryResponse(List<?> events, boolean hasMore, boolean hasNewer, int total, long historyRevision,
        Map<String, ChangeService.RunChangeReport> runChanges) {
        public HistoryResponse(List<?> events, boolean hasMore, int total, long historyRevision) {
            this(events, hasMore, false, total, historyRevision, null);
        }
    }
}
