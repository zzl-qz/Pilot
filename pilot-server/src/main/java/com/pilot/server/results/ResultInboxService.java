package com.pilot.server.results;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import org.springframework.stereotype.Service;

import com.pilot.core.event.EventEnvelope;
import com.pilot.core.event.RunCancelled;
import com.pilot.core.event.RunCompleted;
import com.pilot.core.event.RunEnded;
import com.pilot.core.event.RunFailed;
import com.pilot.core.message.ToolNames;
import com.pilot.core.session.SessionService;
import com.pilot.core.session.model.Session;
import com.pilot.core.util.WireEnum;
import com.pilot.kit.util.Checks;
import com.pilot.server.run.EvidenceStatus;
import com.pilot.server.run.ExecutionPhase;
import com.pilot.server.run.TaskControlService;
import com.pilot.server.schedule.ScheduleService;
import com.pilot.server.schedule.ScheduleState;
import com.pilot.server.schedule.ScheduledTask;
import com.pilot.server.session.lookup.SessionLookup;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import lombok.extern.slf4j.Slf4j;

/**
 * 结果收件箱聚合服务：汇总对话运行与计划任务交付结果，关联核验结论、调研证据与用户回执。
 */
@Slf4j
@Service
public class ResultInboxService {

    private static final int DEFAULT_PAGE_LIMIT = 500; // 默认收件箱列表最大返回条目数
    private static final String UNKNOWN_VERIFICATION = "UNKNOWN"; // 无执行记录时详情里的核验阶段
    private static final Pattern DOC_FILE_PATTERN = Pattern.compile("(?i).*\\.(md|txt|rst|adoc)$"); // 无需代码验证的文档扩展名

    private final ResultInboxRepository repository; // 结束事件与用户回执仓储
    private final SessionService sessions; // 会话索引与归属查询服务
    private final ScheduleService schedules; // 定时计划任务查询服务
    private final TaskControlService tasks; // 任务契约与历史验证快照服务
    private final ObjectMapper mapper; // 调研证据 JSON 解析器

    /** 条目来源，枚举名即接口中的 source 字段值。 */
    private enum Source {
        SCHEDULE, CHAT
    }

    /** 对话结果状态，枚举名即接口中的 state 字段值；计划条目沿用计划状态。 */
    private enum ChatState {
        COMPLETED, NEEDS_ATTENTION, AWAITING_REVIEW
    }

    public record Item(String id, String revision, String sessionId, String title, String source, String state,
        String summary, Instant at, String runId, String scheduleId, boolean read, boolean handled,
        List<String> changedFiles, List<String> checks, List<String> openSteps, ScheduledTask.Workspace workspace) {
    }

    public record Page(List<Item> items, boolean truncated) {
    }

    public record Research(String id, List<String> sources, String decision, String license,
        List<String> sourceEvidence, long observedAt, boolean structured, String raw) {
    }

    public record Detail(Item item, List<Research> research, String verification,
        List<TaskControlService.Acceptance> acceptance, String verificationDetail) {
    }

    public ResultInboxService(ResultInboxRepository repository, SessionService sessions, ScheduleService schedules,
        TaskControlService tasks, ObjectMapper mapper) {
        this.repository = Checks.isNotNull(repository, "ResultInboxRepository 不能为空");
        this.sessions = Checks.isNotNull(sessions, "SessionService 不能为空");
        this.schedules = Checks.isNotNull(schedules, "ScheduleService 不能为空");
        this.tasks = Checks.isNotNull(tasks, "TaskControlService 不能为空");
        this.mapper = Checks.isNotNull(mapper, "ObjectMapper 不能为空");
    }

    /** 条目是否需要人工处理；计划条目和对话条目共用同一状态名。 */
    public static boolean needsAttention(Item item) {
        return ChatState.NEEDS_ATTENTION.name().equals(item.state());
    }

    public Page list() {
        return page(DEFAULT_PAGE_LIMIT, Instant.EPOCH);
    }

    /** 通知投递拉取全量离线结果，不受前端 500 条列表窗口限制。 */
    public List<Item> deliveryItems(Instant since) {
        return page(Integer.MAX_VALUE, since).items();
    }

    public Item get(String id) {
        return list().items().stream().filter(item -> item.id().equals(id)).findFirst()
            .orElseThrow(() -> new IllegalArgumentException("结果不存在或不在最近结果窗口，请打开原对话查看"));
    }

    public Item mark(String id, String revision, String action) {
        Item item = get(id);
        Checks.isTrue(item.revision().equals(revision), () -> new IllegalStateException("结果已更新，请刷新后操作"));
        repository.mark(id, revision, action);
        return get(id);
    }

    public Detail detail(String id) {
        Item item = get(id);
        TaskControlService.TaskContract task = resolveDetailTask(item);
        return new Detail(item, research(task),
            task == null || task.execution() == null ? UNKNOWN_VERIFICATION : task.execution().phase(),
            task == null ? List.of() : task.acceptance(),
            task == null || task.execution() == null ? "" : task.execution().gap());
    }

    private TaskControlService.TaskContract resolveDetailTask(Item item) {
        TaskControlService.TaskContract task = item.runId() == null ? null : tasks.result(item.runId());
        if (task != null || item.scheduleId() == null) return task;
        ScheduledTask job = schedules.get(item.scheduleId());
        TaskControlService.TaskContract current = tasks.load(item.sessionId());
        return current != null && Objects.equals(current.taskId(), job.taskId()) ? current : null;
    }

    public List<Research> sessionResearch(String sessionId) {
        Checks.isTrue(sessions.find(sessionId).isPresent(), SessionLookup.MISSING);
        return research(tasks.load(sessionId));
    }

    private Page page(int limit, Instant since) {
        List<EventEnvelope> endings = repository.endings(limit == Integer.MAX_VALUE ? limit : limit + 1, since);
        Map<String, EventEnvelope> byRun = new HashMap<>();
        endings.forEach(e -> byRun.put(e.runId(), e));
        List<ScheduledTask> jobs = schedules.list();

        // 计划结果的版本与摘要不能随通知渠道启用时间漂移：按 runId 单独补齐结束事件
        Map<String, EventEnvelope> scheduledEnds = new HashMap<>();
        if (!jobs.isEmpty()) {
            for (EventEnvelope event : repository.endingsForRuns(jobs.stream().map(ScheduledTask::runId).toList())) {
                scheduledEnds.put(event.runId(), event);
            }
        }

        Map<String, Session> sessionIndex = new HashMap<>();
        sessions.list().forEach(session -> sessionIndex.put(session.id(), session));
        List<String> receiptIds = new ArrayList<>(byRun.keySet());
        jobs.forEach(job -> receiptIds.add(job.id()));
        Map<String, ResultInboxRepository.Receipt> receipts = limit == Integer.MAX_VALUE ? Map.of()
            : repository.receipts(receiptIds);

        Set<String> scheduledSessions = new HashSet<>();
        List<Item> items = new ArrayList<>();
        for (ScheduledTask job : jobs) {
            scheduledSessions.add(job.sessionId());
            if (!WireEnum.in(job.state(), ScheduleState.COMPLETED, ScheduleState.NEEDS_ATTENTION)
                || !sessionIndex.containsKey(job.sessionId())) {
                continue;
            }
            items.add(buildScheduleItem(job, byRun, scheduledEnds, receipts));
        }

        for (EventEnvelope end : endings) {
            if (scheduledSessions.contains(end.sessionId()) || ResultInboxRepository.stillPending(end.payload())
                || end.payload() instanceof RunCancelled) {
                continue;
            }
            Session session = sessionIndex.get(end.sessionId());
            if (session == null) {
                continue;
            }
            items.add(buildChatItem(end, session, receipts));
        }

        items.sort(Comparator.comparing(Item::at).reversed().thenComparing(Item::id));
        return new Page(items.stream().filter(item -> !item.at().isBefore(since)).limit(limit).toList(),
            endings.size() > limit || items.size() > limit);
    }

    private Item buildScheduleItem(ScheduledTask job, Map<String, EventEnvelope> byRun,
        Map<String, EventEnvelope> scheduledEnds, Map<String, ResultInboxRepository.Receipt> receipts) {
        EventEnvelope end = byRun.get(job.runId());
        if (end == null && job.runId() != null) {
            end = scheduledEnds.get(job.runId());
        }
        RunCompleted completed = end != null && end.payload() instanceof RunCompleted c ? c : null;
        String revision =
            job.state() + ":" + job.runId() + ":" + job.attempts() + ":" + (end == null ? 0 : end.sequence());
        ResultInboxRepository.Receipt receipt = receipt(receipts, job.id(), revision);
        Instant at = job.endedAt() != null ? job.endedAt() : end == null ? job.runAt() : end.timestamp();
        return new Item(job.id(), revision, job.sessionId(), job.name(), Source.SCHEDULE.name(), job.state(),
            scheduleSummary(job, end), at, job.runId(), job.id(), receipt.isSeen(), receipt.isHandled(),
            completed == null ? List.of() : completed.changedFiles(), completed == null ? List.of() : completed.checks(),
            completed == null ? List.of() : completed.openSteps(), job.workspace());
    }

    private Item buildChatItem(EventEnvelope end, Session session, Map<String, ResultInboxRepository.Receipt> receipts) {
        RunCompleted completed = end.payload() instanceof RunCompleted c ? c : null;
        RunEnded ended = end.payload() instanceof RunEnded e ? e : null;
        TaskControlService.TaskContract resultTask = tasks.result(end.runId());
        ChatState state = completed != null
            ? (verificationNeedsAttention(resultTask, completed) ? ChatState.NEEDS_ATTENTION
                : completed.openSteps().isEmpty() ? ChatState.COMPLETED : ChatState.AWAITING_REVIEW)
            : ended != null ? ChatState.AWAITING_REVIEW : ChatState.NEEDS_ATTENTION;
        String summary = completed != null ? completed.summary()
            : ended != null ? ended.summary() : ((RunFailed)end.payload()).message();
        String revision = end.sessionId() + ":" + end.sequence();
        ResultInboxRepository.Receipt receipt = receipt(receipts, end.runId(), revision);
        List<String> changedFiles =
            completed != null ? completed.changedFiles() : ended != null ? ended.changedFiles() : List.of();
        List<String> checks = completed != null ? completed.checks() : ended != null ? ended.checks() : List.of();
        List<String> openSteps =
            completed != null ? completed.openSteps() : ended != null ? ended.openSteps() : List.of();
        return new Item(end.runId(), revision, session.id(), session.title(), Source.CHAT.name(), state.name(), summary,
            end.timestamp(), end.runId(), null, receipt.isSeen(), receipt.isHandled(), changedFiles, checks, openSteps,
            null);
    }

    private List<Research> research(TaskControlService.TaskContract task) {
        if (task == null || task.execution() == null) return List.of();
        List<Research> result = new ArrayList<>();
        for (TaskControlService.Evidence evidenceItem : task.execution().evidence()) {
            if (!ToolNames.RECORD_RESEARCH.equals(evidenceItem.tool())
                || !EvidenceStatus.SUCCESS.is(evidenceItem.status())) {
                continue;
            }
            result.add(parseResearch(evidenceItem));
        }
        return List.copyOf(result);
    }

    private Research parseResearch(TaskControlService.Evidence evidenceItem) {
        try {
            JsonNode json = mapper.readTree(evidenceItem.result());
            return new Research(evidenceItem.id(), readTextList(json, "sources"), json.path("decision").asText(""),
                json.path("license").asText(""), readTextList(json, "sourceEvidence"),
                evidenceItem.observedAtEpochMillis(), true, "");
        } catch (RuntimeException ex) {
            log.debug("调研证据 JSON 解析失败，回退原始文本展示：evidenceId={}", evidenceItem.id(), ex);
            return new Research(evidenceItem.id(), List.of(), "", "", List.of(),
                evidenceItem.observedAtEpochMillis(), false, evidenceItem.result());
        }
    }

    private static List<String> readTextList(JsonNode json, String field) {
        List<String> values = new ArrayList<>();
        if (!json.has(field)) return values;
        json.get(field).forEach(value -> values.add(value.asText()));
        return values;
    }

    private static boolean verificationNeedsAttention(TaskControlService.TaskContract task, RunCompleted completed) {
        if (task == null || task.execution() == null) {
            return false;
        }
        TaskControlService.Execution execution = task.execution();
        if (WireEnum.in(execution.phase(), ExecutionPhase.CHECKS_FAILED, ExecutionPhase.CHECKS_STALE)) {
            return true;
        }
        if (!ExecutionPhase.UNVERIFIED.is(execution.phase())) {
            return false;
        }
        // 问答与文档修改可以正常交付；代码改动缺少验证证据则需要人工关注
        return Stream.concat(execution.changedPaths().stream(), completed.changedFiles().stream())
            .anyMatch(path -> path != null && !path.isBlank() && !DOC_FILE_PATTERN.matcher(path).matches())
            || execution.evidence().stream().anyMatch(e -> EvidenceStatus.RUNNING.is(e.status()) && e.check() != null);
    }

    private static String scheduleSummary(ScheduledTask job, EventEnvelope end) {
        String result = end == null ? ""
            : end.payload() instanceof RunCompleted c ? c.summary() : end.payload() instanceof RunEnded e ? e.summary()
                : end.payload() instanceof RunFailed f ? f.message() : "";
        if (result == null || result.isBlank()) {
            return job.message();
        }
        return ScheduleState.NEEDS_ATTENTION.is(job.state()) ? job.message() + "\n\n最近运行：" + result : result;
    }

    private static ResultInboxRepository.Receipt receipt(Map<String, ResultInboxRepository.Receipt> receipts, String id,
        String revision) {
        ResultInboxRepository.Receipt saved = receipts.get(id);
        return saved != null && Objects.equals(saved.getRevision(), revision) ? saved
            : new ResultInboxRepository.Receipt(revision, false, false);
    }
}
